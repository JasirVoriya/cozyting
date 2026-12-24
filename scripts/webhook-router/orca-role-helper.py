#!/usr/bin/env python3
"""Deterministic local helper CLI for Orca-native CozyTing bots.

Reuses the shared pure validation, safety-gate, CI-wait, cooldown, and writeback
helpers from common.py without running a local HTTP listener or Tailscale Funnel.

Subcommands:
  check-pr-gate --pr <n> [--head-sha <sha>] [--wait-ci]
  dispatch-handoff --file <handoff.json> --issue <n> [--delivery <id>] [--dry-run]
  pr-merged-writeback --pr <n> --issues <id1,id2,...>

Secrets (ORCA_DEVELOPER_WEBHOOK_URL, GitHub App keys) are read only from
~/.config/cozyting/webhook.env and ~/.config/cozyting/github-apps/apps.env.
They are never accepted via CLI flags or printed to stdout/stderr.
"""

from __future__ import annotations

import argparse
import fcntl
import json
import logging
import os
import re
import shutil
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from types import SimpleNamespace
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import common as router_server  # noqa: E402


def build_helper_config() -> Any:
    env_path = Path(
        os.environ.get(
            "COZYTING_WEBHOOK_ENV",
            str(Path.home() / ".config/cozyting/webhook.env"),
        )
    )
    router_server.load_env_file(env_path)

    state_root = Path(
        os.environ.get(
            "COZYTING_STATE_DIR",
            str(Path.home() / ".config/cozyting/webhook-router"),
        )
    )
    return SimpleNamespace(
        repo_dir=Path(
            os.environ.get("REPO_DIR", str(router_server.DEFAULT_REPO_DIR))
        ),
        github_repo=os.environ.get("GITHUB_REPO", "JasirVoriya/cozyting"),
        state_dir=state_root / "state",
        locks_dir=state_root / "state" / "locks",
        deliveries_db=state_root / "state" / "deliveries.db",
        handoff_cooldown_seconds=int(
            os.environ.get("HANDOFF_COOLDOWN_SECONDS", "86400")
        ),
        enable_auto_developer_handoff=(
            os.environ.get("ENABLE_AUTO_DEVELOPER_HANDOFF", "true")
            .strip()
            .lower()
            in ("1", "true", "yes", "on")
        ),
        gh_app_token_script=Path(
            os.environ.get(
                "GH_APP_TOKEN_SCRIPT", str(router_server.DEFAULT_TOKEN_SCRIPT)
            )
        ),
        gh_bin=os.environ.get("GH_BIN", shutil.which("gh") or "gh"),
        ci_wait_timeout=int(os.environ.get("CI_WAIT_TIMEOUT_SECONDS", "1200")),
        ci_poll_interval=int(os.environ.get("CI_POLL_INTERVAL_SECONDS", "20")),
    )


def make_logger() -> logging.Logger:
    logger = logging.getLogger("cozyting.orca_role_helper")
    if not logger.handlers:
        handler = logging.StreamHandler(sys.stderr)
        handler.setFormatter(
            logging.Formatter("[%(levelname)s] %(message)s")
        )
        logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    return logger


def is_safe_https_url(raw: str) -> bool:
    if not raw or not raw.strip():
        return False
    parsed = urllib.parse.urlparse(raw.strip())
    return parsed.scheme == "https" and bool(parsed.netloc)


def cmd_check_pr_gate(args: argparse.Namespace) -> int:
    cfg = build_helper_config()
    logger = make_logger()
    pr_number = int(args.pr)
    head_sha = (args.head_sha or "").strip()

    pr_res = router_server.run_gh_as_role(
        cfg,
        "reviewer",
        ["api", f"repos/{cfg.github_repo}/pulls/{pr_number}"],
    )
    if pr_res.returncode != 0:
        print(
            json.dumps(
                {
                    "ok": False,
                    "error": "failed_to_fetch_pr",
                    "pr_number": pr_number,
                    "rc": pr_res.returncode,
                },
                ensure_ascii=False,
            )
        )
        return 1

    try:
        pr_info = json.loads(pr_res.stdout)
    except json.JSONDecodeError:
        print(json.dumps({"ok": False, "error": "invalid_pr_json"}))
        return 1
    if not isinstance(pr_info, dict):
        print(json.dumps({"ok": False, "error": "invalid_pr_json"}))
        return 1

    head_repo = ((pr_info.get("head") or {}).get("repo") or {}).get("full_name")
    base_repo = ((pr_info.get("base") or {}).get("repo") or {}).get("full_name")
    if head_repo != cfg.github_repo or base_repo != cfg.github_repo:
        print(
            json.dumps(
                {
                    "ok": False,
                    "error": "external_fork_pr",
                    "pr_number": pr_number,
                },
                ensure_ascii=False,
            )
        )
        return 2

    if not head_sha:
        head_sha = str(((pr_info.get("head") or {}).get("sha")) or "")

    if args.wait_ci and head_sha:
        ci_summary = router_server.wait_for_ci_checks(
            cfg, head_sha, pr_number, logger
        )
    else:
        ci_summary = {"status": "not_waited", "checks": []}

    changed_files = router_server.fetch_pr_files(cfg, pr_number, logger)
    needs_human, reasons = router_server.evaluate_safety_gate(changed_files)

    result = {
        "ok": True,
        "pr_number": pr_number,
        "head_sha": head_sha,
        "pr_author": ((pr_info.get("user") or {}).get("login")) or "",
        "ci_summary": ci_summary,
        "changed_files": changed_files,
        "safety_gate_needs_human": needs_human,
        "safety_gate_reasons": reasons,
    }
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


def cmd_dispatch_handoff(args: argparse.Namespace) -> int:
    cfg = build_helper_config()
    logger = make_logger()
    issue_number = int(args.issue)
    handoff_path = Path(args.file)
    delivery_id = (args.delivery or f"orca-handoff-{int(time.time())}").strip()

    if not cfg.enable_auto_developer_handoff:
        print(json.dumps({"ok": False, "reason": "auto_handoff_disabled"}))
        return 0

    if not handoff_path.is_file():
        print(json.dumps({"ok": False, "reason": "handoff_file_missing"}))
        return 1

    try:
        size = handoff_path.stat().st_size
        if size <= 0 or size > router_server.MAX_HANDOFF_BYTES:
            print(
                json.dumps(
                    {"ok": False, "reason": "invalid_handoff_size", "size": size}
                )
            )
            return 1
        raw = json.loads(handoff_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        print(json.dumps({"ok": False, "reason": "invalid_handoff_json"}))
        return 1
    finally:
        if not args.dry_run:
            try:
                handoff_path.unlink(missing_ok=True)
            except OSError:
                pass

    ok, validated = router_server.validate_triage_handoff(raw, issue_number)
    if not ok or not isinstance(validated, dict):
        print(
            json.dumps(
                {
                    "ok": False,
                    "dispatched": False,
                    "reason": str(validated),
                },
                ensure_ascii=False,
            )
        )
        return 0

    cfg.locks_dir.mkdir(parents=True, exist_ok=True)
    lock_file = cfg.locks_dir / f"issue-{issue_number}.lock"
    with lock_file.open("a+", encoding="utf-8") as lock_fh:
        fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX)
        try:
            open_pr = router_server.find_open_pr_for_issue(
                cfg, issue_number, logger
            )
            if open_pr is not None:
                print(
                    json.dumps(
                        {
                            "ok": False,
                            "dispatched": False,
                            "reason": f"open_pr_exists:{open_pr}",
                        }
                    )
                )
                return 0

            if args.dry_run:
                print(
                    json.dumps(
                        {
                            "ok": True,
                            "dispatched": False,
                            "dry_run": True,
                            "handoff": validated,
                        },
                        ensure_ascii=False,
                        indent=2,
                    )
                )
                return 0

            target_url = os.environ.get("ORCA_DEVELOPER_WEBHOOK_URL", "").strip()
            if not is_safe_https_url(target_url):
                print(
                    json.dumps(
                        {
                            "ok": False,
                            "dispatched": False,
                            "reason": "developer_webhook_not_configured",
                        }
                    )
                )
                return 1

            deliveries = router_server.DeliveryStore(cfg.deliveries_db)
            claimed = deliveries.try_claim_handoff(
                issue_number,
                validated["category"],
                delivery_id,
                cfg.handoff_cooldown_seconds,
            )
            if not claimed:
                print(
                    json.dumps(
                        {
                            "ok": False,
                            "dispatched": False,
                            "reason": f"cooldown_active:{cfg.handoff_cooldown_seconds}s",
                        }
                    )
                )
                return 0

            envelope = {
                "cozyting_route": {
                    "delivery_id": f"{delivery_id}-handoff-dev",
                    "event": "triage_handoff",
                    "route": "triage_handoff_developer",
                    "role": "developer",
                    "repo": cfg.github_repo,
                    "subject_key": f"issue-{issue_number}",
                    "number": issue_number,
                    "issue_number": issue_number,
                    "pr_number": None,
                    "is_pr": False,
                    "handoff": validated,
                },
                "untrusted_github_payload": {},
            }
            req = urllib.request.Request(
                target_url,
                data=json.dumps(envelope, ensure_ascii=False).encode("utf-8"),
                method="POST",
                headers={
                    "Content-Type": "application/json; charset=utf-8",
                    "User-Agent": "CozyTing-Orca-Handoff/1.0",
                },
            )
            try:
                with urllib.request.urlopen(req, timeout=20.0) as resp:
                    status = resp.status
            except urllib.error.HTTPError as exc:
                print(
                    json.dumps(
                        {
                            "ok": False,
                            "dispatched": False,
                            "reason": f"orca_webhook_http_{exc.code}",
                        }
                    )
                )
                return 1
            except OSError:
                print(
                    json.dumps(
                        {
                            "ok": False,
                            "dispatched": False,
                            "reason": "orca_webhook_request_failed",
                        }
                    )
                )
                return 1

            print(
                json.dumps(
                    {
                        "ok": True,
                        "dispatched": True,
                        "status": status,
                        "issue_number": issue_number,
                        "category": validated["category"],
                    },
                    ensure_ascii=False,
                )
            )
            return 0
        finally:
            fcntl.flock(lock_fh.fileno(), fcntl.LOCK_UN)


def cmd_pr_merged_writeback(args: argparse.Namespace) -> int:
    cfg = build_helper_config()
    logger = make_logger()
    pr_number = int(args.pr)
    refs_issues: list[int] = []

    raw_issues = (args.issues or "").strip()
    if raw_issues:
        for tok in re.split(r"[,\s]+", raw_issues):
            if tok.isdigit():
                num = int(tok)
                if num > 0 and num not in refs_issues:
                    refs_issues.append(num)
    else:
        pr_res = router_server.run_gh_as_role(
            cfg,
            "triage",
            ["api", f"repos/{cfg.github_repo}/pulls/{pr_number}"],
        )
        if pr_res.returncode != 0:
            print(json.dumps({"ok": False, "error": "failed_to_fetch_pr"}))
            return 1
        try:
            pr_info = json.loads(pr_res.stdout)
        except json.JSONDecodeError:
            print(json.dumps({"ok": False, "error": "invalid_pr_json"}))
            return 1
        if not isinstance(pr_info, dict):
            print(json.dumps({"ok": False, "error": "invalid_pr_json"}))
            return 1
        body = str(pr_info.get("body") or "")
        for m in router_server.REFS_ISSUE_RE.findall(body):
            num = int(m)
            if num not in refs_issues:
                refs_issues.append(num)

    if not refs_issues:
        print(
            json.dumps(
                {"ok": True, "pr_number": pr_number, "refs_issues": [], "skipped": True}
            )
        )
        return 0

    cfg.locks_dir.mkdir(parents=True, exist_ok=True)
    lock_file = cfg.locks_dir / f"pr-{pr_number}.lock"
    with lock_file.open("a+", encoding="utf-8") as lock_fh:
        fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX)
        try:
            router_server.handle_pr_merged_writeback(
                cfg, pr_number, refs_issues, logger
            )
        finally:
            fcntl.flock(lock_fh.fileno(), fcntl.LOCK_UN)

    print(
        json.dumps(
            {
                "ok": True,
                "pr_number": pr_number,
                "refs_issues": refs_issues,
            },
            ensure_ascii=False,
        )
    )
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Deterministic helper CLI for Orca-native CozyTing bots."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_gate = sub.add_parser(
        "check-pr-gate",
        help="Verify same-repo PR, optionally wait for CI, and evaluate safety gate.",
    )
    p_gate.add_argument("--pr", type=int, required=True)
    p_gate.add_argument("--head-sha", default="")
    p_gate.add_argument("--wait-ci", action="store_true")
    p_gate.set_defaults(func=cmd_check_pr_gate)

    p_handoff = sub.add_parser(
        "dispatch-handoff",
        help="Validate triage handoff JSON, enforce cooldown/Open PR guards, and POST to developer bot webhook.",
    )
    p_handoff.add_argument("--file", required=True)
    p_handoff.add_argument("--issue", type=int, required=True)
    p_handoff.add_argument("--delivery", default="")
    p_handoff.add_argument("--dry-run", action="store_true")
    p_handoff.set_defaults(func=cmd_dispatch_handoff)

    p_wb = sub.add_parser(
        "pr-merged-writeback",
        help="Post deterministic merge progress comment and close still-open linked issues via cozyting-triage[bot].",
    )
    p_wb.add_argument("--pr", type=int, required=True)
    p_wb.add_argument("--issues", default="")
    p_wb.set_defaults(func=cmd_pr_merged_writeback)

    return parser


def main() -> None:
    parser = build_parser()
    args = parser.parse_args()
    raise SystemExit(args.func(args))


if __name__ == "__main__":
    main()
