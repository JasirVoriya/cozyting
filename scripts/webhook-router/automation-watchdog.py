#!/usr/bin/env python3
"""Non-LLM watchdog for failed Orca automation runs.

Pure Python 3 standard library script (shell=False, no model/LLM dependency)
intended to run from a `systemd --user` timer. It queries recent runs of one or
more target Orca automations via `orca automations runs --id <id> --limit <n> --json`,
detects `dispatch_failed` / `failed` runs not yet recorded in a mode-0600 JSON
seen-file outside the repository (`~/.config/cozyting/webhook-router/state/`),
delivers a plain-text alert via `orca bot post --to owner` (with automatic
fallback to native Orca mail `orca orchestration send` when no external IM
owner DM channel is bound in `auto` mode), and records run IDs as seen ONLY
after alert delivery succeeds.

Configuration (loaded from ~/.config/cozyting/webhook.env when present):
  ORCA_WATCHDOG_AUTOMATION_IDS Comma-separated target Orca automation IDs
  ORCA_WATCHDOG_AUTOMATION_ID  Single target Orca automation ID (backward-compat)
  ORCA_WATCHDOG_BOT            Bot name for alerts (default: cozyting-bot)
  ORCA_WATCHDOG_ALERT_MODE     Alert mode: auto | owner-dm | orca-mail (default: auto)
  ORCA_CLI_COMMAND             Orca CLI executable (default: orca)
  COZYTING_STATE_DIR           External state root (default: ~/.config/cozyting/webhook-router)
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import json
import logging
import os
from pathlib import Path
import subprocess
import sys
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import common  # noqa: E402

DEFAULT_LIMIT = 20
DEFAULT_BOT = "cozyting-bot"
DEFAULT_ORCA_CLI = "orca"
DEFAULT_ALERT_MODE = "auto"
ALERT_MODES = ("auto", "owner-dm", "orca-mail")
DEFAULT_WATCHDOG_SENDER = "watchdog"
ORCA_CALLER_SESSION_ENV_VARS = (
    "ORCA_AGENT_SESSION_ID",
    "ORCA_SESSION_ID",
    "ORCA_TERMINAL_HANDLE",
)
FAILED_STATUSES = frozenset({"dispatch_failed", "failed"})
MAX_SEEN_IDS = 500
MAX_ERROR_CHARS = 240
SUBPROCESS_TIMEOUT_SECONDS = 30

EXIT_OK = 0
EXIT_ERROR = 1


class WatchdogError(RuntimeError):
    """Sanitized error raised when Orca CLI invocation or parsing fails."""


class OwnerDmUnboundError(WatchdogError):
    """Raised when `orca bot post --to owner` fails due to an unbound owner DM channel."""


def make_logger() -> logging.Logger:
    logger = logging.getLogger("cozyting.automation_watchdog")
    if not logger.handlers:
        handler = logging.StreamHandler(sys.stderr)
        handler.setFormatter(logging.Formatter("[%(levelname)s] %(message)s"))
        logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    return logger


def resolve_default_seen_file() -> Path:
    state_root = Path(
        os.environ.get(
            "COZYTING_STATE_DIR",
            str(Path.home() / ".config/cozyting/webhook-router"),
        )
    )
    override = os.environ.get("ORCA_WATCHDOG_SEEN_FILE", "").strip()
    if override:
        return Path(override).expanduser()
    return state_root / "state" / "automation_watchdog_seen.json"


def _dedupe_clean_strings(items: list[Any], *, max_items: int | None = None) -> list[str]:
    deduped: list[str] = []
    seen_set: set[str] = set()
    for entry in items:
        if not isinstance(entry, str):
            continue
        cleaned = entry.strip()
        if cleaned and cleaned not in seen_set:
            deduped.append(cleaned)
            seen_set.add(cleaned)
    if max_items is not None and len(deduped) > max_items:
        deduped = deduped[-max_items:]
    return deduped


def parse_automation_ids(raw_values: list[str]) -> list[str]:
    result: list[str] = []
    seen: set[str] = set()
    for raw in raw_values:
        for token in str(raw or "").split(","):
            cleaned = token.strip()
            if cleaned and cleaned not in seen:
                result.append(cleaned)
                seen.add(cleaned)
    return result


def resolve_automation_ids(cli_values: list[str] | None) -> list[str]:
    if cli_values:
        parsed = parse_automation_ids(cli_values)
        if parsed:
            return parsed
    env_multi = os.environ.get("ORCA_WATCHDOG_AUTOMATION_IDS", "")
    parsed = parse_automation_ids([env_multi])
    if parsed:
        return parsed
    env_single = os.environ.get("ORCA_WATCHDOG_AUTOMATION_ID", "")
    return parse_automation_ids([env_single])


def load_seen_state(path: Path) -> tuple[list[str], dict[str, list[str]]]:
    """Load seen-file state, preserving backward compatibility with legacy formats.

    Returns `(legacy_seen_ids, seen_by_automation)`:
      - `legacy_seen_ids`: unscoped run IDs read from legacy list or `seen_ids` field.
      - `seen_by_automation`: per-automation run ID lists from `seen_by_automation`.
    """
    if not path.is_file():
        return [], {}
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise WatchdogError("failed_to_read_seen_file") from exc

    if isinstance(raw, list):
        return _dedupe_clean_strings(raw), {}

    if not isinstance(raw, dict):
        raise WatchdogError("invalid_seen_file_schema")

    has_legacy = "seen_ids" in raw
    has_scoped = "seen_by_automation" in raw
    if not has_legacy and not has_scoped:
        raise WatchdogError("invalid_seen_file_schema")

    legacy_seen: list[str] = []
    if has_legacy:
        raw_legacy = raw.get("seen_ids")
        if not isinstance(raw_legacy, list):
            raise WatchdogError("invalid_seen_file_schema")
        legacy_seen = _dedupe_clean_strings(raw_legacy)

    seen_by_automation: dict[str, list[str]] = {}
    if has_scoped:
        raw_scoped = raw.get("seen_by_automation")
        if not isinstance(raw_scoped, dict):
            raise WatchdogError("invalid_seen_file_schema")
        for key, value in raw_scoped.items():
            if not isinstance(key, str) or not isinstance(value, list):
                raise WatchdogError("invalid_seen_file_schema")
            auto_id = key.strip()
            if not auto_id:
                continue
            cleaned_ids = _dedupe_clean_strings(value)
            if cleaned_ids:
                seen_by_automation[auto_id] = cleaned_ids

    return legacy_seen, seen_by_automation


def load_seen_ids(path: Path) -> list[str]:
    """Backward-compatible wrapper returning unscoped legacy seen IDs."""
    legacy_seen, _ = load_seen_state(path)
    return legacy_seen


def save_seen_state(
    path: Path,
    legacy_seen_ids: list[str],
    seen_by_automation: dict[str, list[str]],
    *,
    now: datetime | None = None,
) -> None:
    deduped_legacy = _dedupe_clean_strings(
        [str(entry) for entry in legacy_seen_ids], max_items=MAX_SEEN_IDS
    )
    cleaned_scoped: dict[str, list[str]] = {}
    for auto_id, ids in seen_by_automation.items():
        cleaned_key = str(auto_id).strip()
        if not cleaned_key:
            continue
        cleaned_list = _dedupe_clean_strings(
            [str(entry) for entry in ids], max_items=MAX_SEEN_IDS
        )
        if cleaned_list:
            cleaned_scoped[cleaned_key] = cleaned_list

    timestamp = (now or datetime.now(timezone.utc)).astimezone(timezone.utc)
    payload = (
        json.dumps(
            {
                "seen_ids": deduped_legacy,
                "seen_by_automation": cleaned_scoped,
                "updated_at": timestamp.strftime("%Y-%m-%dT%H:%M:%SZ"),
            },
            ensure_ascii=False,
            indent=2,
        )
        + "\n"
    )

    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_name(f".{path.name}.tmp.{os.getpid()}")
    fd = os.open(tmp_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(payload)
            fh.flush()
            os.fsync(fh.fileno())
        os.chmod(tmp_path, 0o600)
        os.replace(tmp_path, path)
        os.chmod(path, 0o600)
    except OSError:
        try:
            tmp_path.unlink(missing_ok=True)
        except OSError:
            pass
        raise


def save_seen_ids(
    path: Path,
    seen_ids: list[str],
    *,
    now: datetime | None = None,
) -> None:
    """Backward-compatible helper saving unscoped legacy seen IDs."""
    save_seen_state(path, seen_ids, {}, now=now)


def format_run_time(run: dict[str, Any]) -> str:
    for key in ("createdAt", "scheduledFor", "startedAt"):
        raw = run.get(key)
        if isinstance(raw, (int, float)) and not isinstance(raw, bool) and raw > 0:
            seconds = float(raw) / 1000.0 if raw > 1e11 else float(raw)
            dt = datetime.fromtimestamp(seconds, tz=timezone.utc)
            return dt.strftime("%Y-%m-%d %H:%M:%S UTC")
        if isinstance(raw, str) and raw.strip():
            return raw.strip()
    return "unknown"


def sanitize_single_line(raw: Any, max_len: int = MAX_ERROR_CHARS) -> str:
    text = " ".join(str(raw or "").split())
    if not text:
        return "unknown"
    if len(text) > max_len:
        return text[: max_len - 3] + "..."
    return text


def extract_unseen_failed_runs(
    runs: list[dict[str, Any]],
    seen_ids: set[str],
    *,
    automation_id: str | None = None,
) -> list[dict[str, Any]]:
    matched: list[dict[str, Any]] = []
    local_seen: set[str] = set()
    for run in runs:
        if not isinstance(run, dict):
            continue
        status = str(run.get("status") or "").strip().lower()
        if status not in FAILED_STATUSES:
            continue
        run_id = str(run.get("id") or "").strip()
        if not run_id or run_id in seen_ids or run_id in local_seen:
            continue
        local_seen.add(run_id)
        event = run.get("event") if isinstance(run.get("event"), dict) else {}
        run_number = run.get("runNumber")
        sort_num = (
            run_number
            if isinstance(run_number, int) and not isinstance(run_number, bool)
            else 0
        )
        created_at = run.get("createdAt")
        sort_ts = (
            int(created_at)
            if isinstance(created_at, (int, float))
            and not isinstance(created_at, bool)
            else 0
        )
        entry: dict[str, Any] = {
            "id": run_id,
            "run_number": run_number if sort_num > 0 else None,
            "status": status,
            "time": format_run_time(run),
            "error": sanitize_single_line(run.get("error")),
            "subject": sanitize_single_line(event.get("subject") or "n/a", 120),
            "_sort_key": (sort_num, sort_ts, run_id),
        }
        if automation_id is not None:
            entry["automation_id"] = automation_id
        matched.append(entry)
    matched.sort(key=lambda item: item["_sort_key"])
    for item in matched:
        item.pop("_sort_key", None)
    return matched


def format_alert_subject(
    automation_id: str, failed_runs: list[dict[str, Any]]
) -> str:
    safe_id = sanitize_single_line(automation_id, 64)
    return f"[CozyTing Automation Watchdog] {len(failed_runs)} failed run(s) ({safe_id})"


def format_alert_message(
    automation_id: str, failed_runs: list[dict[str, Any]]
) -> str:
    lines = [
        f"[CozyTing Automation Watchdog] Detected {len(failed_runs)} failed run(s) "
        f"for automation {automation_id}:",
    ]
    for item in failed_runs:
        num_label = f"#{item['run_number']}" if item["run_number"] is not None else "#?"
        lines.append(
            f"- Run {num_label} ({item['status']}) | time: {item['time']} | "
            f"subject: {item['subject']} | error: {item['error']}"
        )
    return "\n".join(lines)


def is_owner_dm_unbound_error(
    error_code: str,
    error_message: str,
    raw_output: str = "",
) -> bool:
    """Detect Orca `bot post --to owner` failure caused by an unbound owner DM channel."""
    _ = error_code  # Reserved for future structured error codes; message carries specificity.
    combined = " ".join(f"{error_message} {raw_output}".lower().split())
    if not combined:
        return False
    has_unbound_phrase = any(
        phrase in combined
        for phrase in (
            "no paired",
            "not connected",
            "not bound",
            "not configured",
            "no connected",
            "unbound",
        )
    )
    if not has_unbound_phrase:
        return False
    if "owner dm" in combined:
        return True
    return any(ch in combined for ch in ("feishu", "telegram", "imessage")) and (
        "dm" in combined or "owner" in combined
    )


def fetch_automation_runs(
    orca_cli: str,
    automation_id: str,
    limit: int,
    logger: logging.Logger,
) -> list[dict[str, Any]]:
    cmd = [
        orca_cli,
        "automations",
        "runs",
        "--id",
        automation_id,
        "--limit",
        str(limit),
        "--json",
    ]
    try:
        res = subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            timeout=SUBPROCESS_TIMEOUT_SECONDS,
            shell=False,
            check=False,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        logger.error("Failed to execute Orca CLI for automations runs: %s", type(exc).__name__)
        raise WatchdogError("orca_runs_exec_failed") from exc

    if res.returncode != 0:
        logger.error("Orca automations runs failed (rc=%s)", res.returncode)
        raise WatchdogError(f"orca_runs_rc_{res.returncode}")

    try:
        data = json.loads(res.stdout)
    except json.JSONDecodeError as exc:
        logger.error("Failed to parse JSON from orca automations runs")
        raise WatchdogError("orca_runs_invalid_json") from exc

    if not isinstance(data, dict) or data.get("ok") is not True:
        logger.error("Orca automations runs returned ok!=true")
        raise WatchdogError("orca_runs_not_ok")

    result = data.get("result")
    runs = result.get("runs") if isinstance(result, dict) else None
    if not isinstance(runs, list):
        logger.error("Orca automations runs response missing result.runs list")
        raise WatchdogError("orca_runs_missing_list")

    return [r for r in runs if isinstance(r, dict)]


def post_owner_alert(
    orca_cli: str,
    bot_name: str,
    message: str,
    logger: logging.Logger,
) -> None:
    target_bot = bot_name.removeprefix("bot:")
    cmd = [
        orca_cli,
        "bot",
        "post",
        "--to",
        "owner",
        "--bot",
        target_bot,
        "--text-file",
        "-",
        "--json",
    ]
    try:
        res = subprocess.run(
            cmd,
            input=message,
            capture_output=True,
            text=True,
            timeout=SUBPROCESS_TIMEOUT_SECONDS,
            shell=False,
            check=False,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        logger.error("Failed to execute Orca CLI for bot post: %s", type(exc).__name__)
        raise WatchdogError("orca_post_exec_failed") from exc

    parsed_json: Any = None
    stdout_stripped = res.stdout.strip()
    if stdout_stripped:
        try:
            parsed_json = json.loads(stdout_stripped)
        except json.JSONDecodeError:
            parsed_json = None

    error_code = ""
    error_message = ""
    if isinstance(parsed_json, dict) and isinstance(parsed_json.get("error"), dict):
        error_code = str(parsed_json["error"].get("code") or "").strip()
        error_message = str(parsed_json["error"].get("message") or "").strip()

    failed_status = res.returncode != 0 or (
        isinstance(parsed_json, dict) and parsed_json.get("ok") is False
    )
    if failed_status:
        raw_fallback_text = res.stderr if isinstance(parsed_json, dict) else f"{res.stderr} {res.stdout}"
        if is_owner_dm_unbound_error(error_code, error_message, raw_fallback_text):
            raise OwnerDmUnboundError("orca_post_owner_dm_unbound")
        if res.returncode != 0:
            logger.error("Orca bot post failed (rc=%s)", res.returncode)
            raise WatchdogError(f"orca_post_rc_{res.returncode}")
        logger.error("Orca bot post returned ok=false")
        raise WatchdogError("orca_post_not_ok")

    if stdout_stripped and parsed_json is None:
        logger.error("Failed to parse JSON from orca bot post")
        raise WatchdogError("orca_post_invalid_json")


def send_orca_mail_alert(
    orca_cli: str,
    bot_name: str,
    subject: str,
    message: str,
    logger: logging.Logger,
) -> None:
    recipient = bot_name if bot_name.startswith("bot:") else f"bot:{bot_name}"
    cmd = [
        orca_cli,
        "orchestration",
        "send",
        "--to",
        recipient,
        "--type",
        "status",
    ]
    if not any(
        os.environ.get(var, "").strip() for var in ORCA_CALLER_SESSION_ENV_VARS
    ):
        cmd.extend(["--from", DEFAULT_WATCHDOG_SENDER])
    cmd.extend(
        [
            "--subject",
            subject,
            "--body-file",
            "-",
            "--json",
        ]
    )
    try:
        res = subprocess.run(
            cmd,
            input=message,
            capture_output=True,
            text=True,
            timeout=SUBPROCESS_TIMEOUT_SECONDS,
            shell=False,
            check=False,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        logger.error(
            "Failed to execute Orca CLI for orchestration send: %s",
            type(exc).__name__,
        )
        raise WatchdogError("orca_mail_exec_failed") from exc

    if res.returncode != 0:
        logger.error("Orca orchestration send failed (rc=%s)", res.returncode)
        raise WatchdogError(f"orca_mail_rc_{res.returncode}")

    stdout_stripped = res.stdout.strip()
    if stdout_stripped:
        try:
            data = json.loads(stdout_stripped)
        except json.JSONDecodeError as exc:
            logger.error("Failed to parse JSON from orca orchestration send")
            raise WatchdogError("orca_mail_invalid_json") from exc
        if not isinstance(data, dict) or data.get("ok") is not True:
            logger.error("Orca orchestration send returned ok!=true")
            raise WatchdogError("orca_mail_not_ok")


def deliver_alert(
    orca_cli: str,
    bot_name: str,
    subject: str,
    message: str,
    alert_mode: str,
    logger: logging.Logger,
) -> str:
    """Deliver alert according to alert_mode and return the channel that succeeded."""
    if alert_mode == "owner-dm":
        try:
            post_owner_alert(orca_cli, bot_name, message, logger)
        except OwnerDmUnboundError:
            logger.error("Orca bot post failed: owner DM channel is unbound")
            raise
        return "owner-dm"

    if alert_mode == "orca-mail":
        send_orca_mail_alert(orca_cli, bot_name, subject, message, logger)
        return "orca-mail"

    if alert_mode == "auto":
        try:
            post_owner_alert(orca_cli, bot_name, message, logger)
            return "owner-dm"
        except OwnerDmUnboundError:
            logger.warning(
                "Owner DM channel is unbound; falling back to native Orca mail channel"
            )
            send_orca_mail_alert(orca_cli, bot_name, subject, message, logger)
            return "orca-mail"

    raise WatchdogError("invalid_alert_mode")


def positive_int(raw: str) -> int:
    try:
        value = int(raw)
    except ValueError as exc:
        raise argparse.ArgumentTypeError("must be an integer") from exc
    if value <= 0:
        raise argparse.ArgumentTypeError("must be greater than 0")
    return value


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=(
            "Non-LLM watchdog for failed Orca automation runs; alerts via "
            "`orca bot post --to owner` (with automatic fallback to native Orca "
            "mail in `auto` mode) and records seen run IDs only after delivery succeeds."
        )
    )
    parser.add_argument(
        "--automation-id",
        action="append",
        default=None,
        help=(
            "Target Orca automation ID (repeatable, also accepts comma-separated IDs; "
            "default: ORCA_WATCHDOG_AUTOMATION_IDS or ORCA_WATCHDOG_AUTOMATION_ID "
            "from env / webhook.env)."
        ),
    )
    parser.add_argument(
        "--bot",
        default="",
        help=(
            f"Target bot name for alerts "
            f"(default: ORCA_WATCHDOG_BOT or '{DEFAULT_BOT}')."
        ),
    )
    parser.add_argument(
        "--alert-mode",
        default=None,
        choices=ALERT_MODES,
        help=(
            "Alert delivery mode: 'auto' (try owner DM, fall back to native Orca "
            "mail if owner DM is unbound), 'owner-dm' (`orca bot post --to owner` "
            "only), or 'orca-mail' (`orca orchestration send` directly). "
            f"(default: ORCA_WATCHDOG_ALERT_MODE or '{DEFAULT_ALERT_MODE}')."
        ),
    )
    parser.add_argument(
        "--orca-cli",
        default="",
        help=(
            f"Orca CLI binary path or command "
            f"(default: ORCA_CLI_COMMAND or '{DEFAULT_ORCA_CLI}')."
        ),
    )
    parser.add_argument(
        "--limit",
        type=positive_int,
        default=DEFAULT_LIMIT,
        help=f"Maximum recent runs to inspect per automation (default: {DEFAULT_LIMIT}).",
    )
    parser.add_argument(
        "--seen-file",
        default="",
        help=(
            "Override mode-0600 JSON seen-file path "
            "(default: ~/.config/cozyting/webhook-router/state/automation_watchdog_seen.json)."
        ),
    )
    parser.add_argument(
        "--seed",
        action="store_true",
        help=(
            "Record all current failed/dispatch_failed run IDs into the seen-file "
            "without posting an alert (useful for initial rollout)."
        ),
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Inspect and print detected unseen failures without posting or updating seen-file.",
    )
    return parser


def run_cli(
    argv: list[str] | None = None,
    *,
    now: datetime | None = None,
) -> int:
    env_path = Path(
        os.environ.get(
            "COZYTING_WEBHOOK_ENV",
            str(Path.home() / ".config/cozyting/webhook.env"),
        )
    )
    common.load_env_file(env_path)

    parser = build_parser()
    args = parser.parse_args(argv)
    logger = make_logger()

    automation_ids = resolve_automation_ids(args.automation_id)
    if not automation_ids:
        logger.error(
            "Missing automation ID: pass --automation-id or set "
            "ORCA_WATCHDOG_AUTOMATION_IDS / ORCA_WATCHDOG_AUTOMATION_ID"
        )
        return EXIT_ERROR

    alert_mode = (
        (args.alert_mode or "").strip()
        or os.environ.get("ORCA_WATCHDOG_ALERT_MODE", "").strip()
        or DEFAULT_ALERT_MODE
    ).lower()
    if alert_mode not in ALERT_MODES:
        logger.error(
            "Invalid alert mode %r: expected one of %s",
            alert_mode,
            ", ".join(ALERT_MODES),
        )
        return EXIT_ERROR

    bot_name = (
        args.bot.strip()
        or os.environ.get("ORCA_WATCHDOG_BOT", "").strip()
        or DEFAULT_BOT
    )
    orca_cli = (
        args.orca_cli.strip()
        or os.environ.get("ORCA_CLI_COMMAND", "").strip()
        or DEFAULT_ORCA_CLI
    )
    seen_path = (
        Path(args.seen_file).expanduser()
        if args.seen_file.strip()
        else resolve_default_seen_file()
    )

    try:
        legacy_seen_ids, seen_by_automation = load_seen_state(seen_path)
    except (WatchdogError, OSError):
        logger.error("Failed to load seen-file state")
        return EXIT_ERROR

    legacy_seen_set = set(legacy_seen_ids)
    total_alerted = 0
    total_seeded = 0
    all_failed_runs: list[dict[str, Any]] = []
    dry_run_messages: list[str] = []
    per_automation_results: list[dict[str, Any]] = []
    had_error = False

    for automation_id in automation_ids:
        try:
            runs = fetch_automation_runs(orca_cli, automation_id, args.limit, logger)
            seen_for_auto = legacy_seen_set | set(
                seen_by_automation.get(automation_id, [])
            )
            unseen_failed = extract_unseen_failed_runs(
                runs, seen_for_auto, automation_id=automation_id
            )

            if not unseen_failed:
                per_automation_results.append(
                    {
                        "automation_id": automation_id,
                        "ok": True,
                        "alerted": 0,
                        "seeded": 0,
                        "failed_runs": [],
                    }
                )
                continue

            new_ids = [item["id"] for item in unseen_failed]
            all_failed_runs.extend(unseen_failed)

            if args.seed:
                if not args.dry_run:
                    updated_auto_seen = list(
                        seen_by_automation.get(automation_id, [])
                    ) + new_ids
                    candidate_by_auto = dict(seen_by_automation)
                    candidate_by_auto[automation_id] = updated_auto_seen
                    save_seen_state(
                        seen_path, legacy_seen_ids, candidate_by_auto, now=now
                    )
                    seen_by_automation[automation_id] = updated_auto_seen
                total_seeded += len(new_ids)
                per_automation_results.append(
                    {
                        "automation_id": automation_id,
                        "ok": True,
                        "alerted": 0,
                        "seeded": len(new_ids),
                        "failed_runs": unseen_failed,
                    }
                )
                continue

            alert_subject = format_alert_subject(automation_id, unseen_failed)
            alert_text = format_alert_message(automation_id, unseen_failed)
            if args.dry_run:
                dry_run_messages.append(alert_text)
                per_automation_results.append(
                    {
                        "automation_id": automation_id,
                        "ok": True,
                        "alerted": 0,
                        "seeded": 0,
                        "dry_run": True,
                        "message": alert_text,
                        "failed_runs": unseen_failed,
                    }
                )
                continue

            channel = deliver_alert(
                orca_cli,
                bot_name,
                alert_subject,
                alert_text,
                alert_mode,
                logger,
            )
            updated_auto_seen = list(
                seen_by_automation.get(automation_id, [])
            ) + new_ids
            candidate_by_auto = dict(seen_by_automation)
            candidate_by_auto[automation_id] = updated_auto_seen
            save_seen_state(
                seen_path, legacy_seen_ids, candidate_by_auto, now=now
            )
            seen_by_automation[automation_id] = updated_auto_seen
            total_alerted += len(new_ids)
            per_automation_results.append(
                {
                    "automation_id": automation_id,
                    "ok": True,
                    "alerted": len(new_ids),
                    "seeded": 0,
                    "channel": channel,
                    "failed_runs": unseen_failed,
                }
            )
        except (WatchdogError, OSError) as exc:
            had_error = True
            err_code = str(exc) if isinstance(exc, WatchdogError) else type(exc).__name__
            logger.error(
                "Watchdog check/delivery failed for automation %s (%s)",
                sanitize_single_line(automation_id, 64),
                sanitize_single_line(err_code, 64),
            )
            per_automation_results.append(
                {
                    "automation_id": automation_id,
                    "ok": False,
                    "error": err_code,
                }
            )

    if had_error:
        return EXIT_ERROR

    output: dict[str, Any] = {
        "ok": True,
        "alert_mode": alert_mode,
        "alerted": total_alerted,
        "seeded": total_seeded,
        "failed_runs": all_failed_runs,
        "results": per_automation_results,
    }
    if args.dry_run:
        output["dry_run"] = True
        if dry_run_messages:
            output["message"] = "\n\n".join(dry_run_messages)
    print(json.dumps(output, ensure_ascii=False))
    return EXIT_OK


def main() -> None:
    raise SystemExit(run_cli())


if __name__ == "__main__":
    main()
