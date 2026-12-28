#!/usr/bin/env python3
"""Non-LLM watchdog for failed Orca automation runs.

Pure Python 3 standard library script (shell=False, no model/LLM dependency)
intended to run from a `systemd --user` timer. It queries recent runs of a
target Orca automation via `orca automations runs --id <id> --limit <n> --json`,
detects `dispatch_failed` / `failed` runs not yet recorded in a mode-0600 JSON
seen-file outside the repository (`~/.config/cozyting/webhook-router/state/`),
posts a plain-text alert to the owner via `orca bot post`, and records the run
IDs as seen ONLY after the alert post succeeds.

Configuration (loaded from ~/.config/cozyting/webhook.env when present):
  ORCA_WATCHDOG_AUTOMATION_ID  Target Orca automation ID (or --automation-id)
  ORCA_WATCHDOG_BOT            Bot name for `orca bot post` (default: cozyting-bot)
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
FAILED_STATUSES = frozenset({"dispatch_failed", "failed"})
MAX_SEEN_IDS = 500
MAX_ERROR_CHARS = 240
SUBPROCESS_TIMEOUT_SECONDS = 30

EXIT_OK = 0
EXIT_ERROR = 1


class WatchdogError(RuntimeError):
    """Sanitized error raised when Orca CLI invocation or parsing fails."""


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


def load_seen_ids(path: Path) -> list[str]:
    if not path.is_file():
        return []
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise WatchdogError("failed_to_read_seen_file") from exc

    if isinstance(raw, list):
        items = raw
    elif isinstance(raw, dict) and isinstance(raw.get("seen_ids"), list):
        items = raw["seen_ids"]
    else:
        raise WatchdogError("invalid_seen_file_schema")

    seen: list[str] = []
    seen_set: set[str] = set()
    for entry in items:
        if isinstance(entry, str):
            cleaned = entry.strip()
            if cleaned and cleaned not in seen_set:
                seen.append(cleaned)
                seen_set.add(cleaned)
    return seen


def save_seen_ids(
    path: Path,
    seen_ids: list[str],
    *,
    now: datetime | None = None,
) -> None:
    deduped: list[str] = []
    seen_set: set[str] = set()
    for entry in seen_ids:
        cleaned = str(entry).strip()
        if cleaned and cleaned not in seen_set:
            deduped.append(cleaned)
            seen_set.add(cleaned)
    if len(deduped) > MAX_SEEN_IDS:
        deduped = deduped[-MAX_SEEN_IDS:]

    timestamp = (now or datetime.now(timezone.utc)).astimezone(timezone.utc)
    payload = json.dumps(
        {
            "seen_ids": deduped,
            "updated_at": timestamp.strftime("%Y-%m-%dT%H:%M:%SZ"),
        },
        ensure_ascii=False,
        indent=2,
    ) + "\n"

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
        matched.append(
            {
                "id": run_id,
                "run_number": run_number if sort_num > 0 else None,
                "status": status,
                "time": format_run_time(run),
                "error": sanitize_single_line(run.get("error")),
                "subject": sanitize_single_line(event.get("subject") or "n/a", 120),
                "_sort_key": (sort_num, sort_ts, run_id),
            }
        )
    matched.sort(key=lambda item: item["_sort_key"])
    for item in matched:
        item.pop("_sort_key", None)
    return matched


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
    cmd = [
        orca_cli,
        "bot",
        "post",
        "--to",
        "owner",
        "--bot",
        bot_name,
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

    if res.returncode != 0:
        logger.error("Orca bot post failed (rc=%s)", res.returncode)
        raise WatchdogError(f"orca_post_rc_{res.returncode}")

    if res.stdout.strip():
        try:
            data = json.loads(res.stdout)
        except json.JSONDecodeError as exc:
            logger.error("Failed to parse JSON from orca bot post")
            raise WatchdogError("orca_post_invalid_json") from exc
        if isinstance(data, dict) and data.get("ok") is False:
            logger.error("Orca bot post returned ok=false")
            raise WatchdogError("orca_post_not_ok")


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
            "Non-LLM watchdog for failed Orca automation runs; alerts owner via "
            "`orca bot post` and records seen run IDs only after a successful post."
        )
    )
    parser.add_argument(
        "--automation-id",
        default="",
        help=(
            "Target Orca automation ID "
            "(default: ORCA_WATCHDOG_AUTOMATION_ID from env / webhook.env)."
        ),
    )
    parser.add_argument(
        "--bot",
        default="",
        help=(
            f"Bot name passed to `orca bot post --bot` "
            f"(default: ORCA_WATCHDOG_BOT or '{DEFAULT_BOT}')."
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
        help=f"Maximum recent runs to inspect (default: {DEFAULT_LIMIT}).",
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

    automation_id = (
        args.automation_id.strip()
        or os.environ.get("ORCA_WATCHDOG_AUTOMATION_ID", "").strip()
    )
    if not automation_id:
        logger.error(
            "Missing automation ID: pass --automation-id or set ORCA_WATCHDOG_AUTOMATION_ID"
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
        seen_list = load_seen_ids(seen_path)
        runs = fetch_automation_runs(orca_cli, automation_id, args.limit, logger)
        unseen_failed = extract_unseen_failed_runs(runs, set(seen_list))

        if not unseen_failed:
            print(
                json.dumps(
                    {
                        "ok": True,
                        "alerted": 0,
                        "seeded": 0,
                        "failed_runs": [],
                    },
                    ensure_ascii=False,
                )
            )
            return EXIT_OK

        if args.seed:
            new_ids = [item["id"] for item in unseen_failed]
            if not args.dry_run:
                save_seen_ids(seen_path, seen_list + new_ids, now=now)
            print(
                json.dumps(
                    {
                        "ok": True,
                        "alerted": 0,
                        "seeded": len(new_ids),
                        "dry_run": args.dry_run,
                        "failed_runs": unseen_failed,
                    },
                    ensure_ascii=False,
                )
            )
            return EXIT_OK

        alert_text = format_alert_message(automation_id, unseen_failed)
        if args.dry_run:
            print(
                json.dumps(
                    {
                        "ok": True,
                        "alerted": 0,
                        "dry_run": True,
                        "message": alert_text,
                        "failed_runs": unseen_failed,
                    },
                    ensure_ascii=False,
                )
            )
            return EXIT_OK

        post_owner_alert(orca_cli, bot_name, alert_text, logger)
        save_seen_ids(
            seen_path,
            seen_list + [item["id"] for item in unseen_failed],
            now=now,
        )
    except (WatchdogError, OSError):
        return EXIT_ERROR

    print(
        json.dumps(
            {
                "ok": True,
                "alerted": len(unseen_failed),
                "failed_runs": unseen_failed,
            },
            ensure_ascii=False,
        )
    )
    return EXIT_OK


def main() -> None:
    raise SystemExit(run_cli())


if __name__ == "__main__":
    main()
