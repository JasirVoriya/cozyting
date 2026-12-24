#!/usr/bin/env python3
"""CozyTing event-driven GitHub Webhook Router & Watchdog.

Pure Python 3 standard library implementation.
Listens on 127.0.0.1:18765 by default and routes verified GitHub webhook events
to decoupled role runners (triage / developer / reviewer) or deterministic
progress writebacks.

All secrets, state, locks, payloads, and logs are kept outside the repository
under COZYTING_STATE_DIR (default: ~/.config/cozyting/webhook-router) and
COZYTING_WEBHOOK_ENV (default: ~/.config/cozyting/webhook.env).
"""

from __future__ import annotations

import fcntl
import hashlib
import hmac
import json
import logging
import logging.handlers
import os
import posixpath
import re
import shutil
import sqlite3
import subprocess
import sys
import threading
import time
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
DEFAULT_REPO_DIR = SCRIPT_DIR.parent.parent
RUN_ROLE_SCRIPT = SCRIPT_DIR / "run-role.sh"
DEFAULT_TOKEN_SCRIPT = SCRIPT_DIR / "gh-app-token.sh"

MAX_BODY_BYTES = 5 * 1024 * 1024  # 5 MiB

DEV_MENTION_RE = re.compile(
    r"(?:^|[\s(（\[【>])@cozyting-developer(?=$|[\s.,!?;:：，。！？)）\]】])"
)
REV_MENTION_RE = re.compile(
    r"(?:^|[\s(（\[【>])@cozyting-reviewer(?=$|[\s.,!?;:：，。！？)）\]】])"
)
REFS_ISSUE_RE = re.compile(
    r"(?i)\b(?:fix(?:es|ed)?|clos(?:e|es|ed)|resolv(?:e|es|ed)|refs?)(?::[ \t]*|[ \t]+)#(\d+)\b"
)

# Deterministic safety-gate path prefixes / filenames that forbid auto-merge
SAFETY_GATE_PREFIXES = (
    ".github/",
    "core/src/auth/",
    "android/app/src/main/java/com/cozyting/app/capture/",
    "scripts/",
)
SAFETY_GATE_FILENAMES = {
    "Cargo.toml",
    "Cargo.lock",
    "Package.swift",
    "Package.resolved",
    "libs.versions.toml",
    "build.gradle",
    "build.gradle.kts",
    "settings.gradle",
    "settings.gradle.kts",
    "package.json",
    "package-lock.json",
    "AndroidManifest.xml",
    "Info.plist",
    "network_security_config.xml",
}
SAFETY_GATE_SUBSTRINGS = (
    ".entitlements",
    "keystore",
    "secret",
    "credential",
)

# Paths forbidden from autonomous triage->developer handoff (must wait for maintainer)
DEV_HANDOFF_FORBIDDEN_PREFIXES = (
    ".github/",
    "core/src/auth/",
    "scripts/",
)
DEV_HANDOFF_FORBIDDEN_FILENAMES = SAFETY_GATE_FILENAMES
MAX_HANDOFF_BYTES = 64 * 1024


def load_env_file(path: Path) -> None:
    if not path.is_file():
        return
    with path.open("r", encoding="utf-8") as fh:
        for raw_line in fh:
            line = raw_line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            key = key.strip()
            value = value.strip()
            if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
                value = value[1:-1]
            os.environ.setdefault(key, value)


class RouterConfig:
    def __init__(self) -> None:
        env_path = Path(
            os.environ.get(
                "COZYTING_WEBHOOK_ENV",
                str(Path.home() / ".config/cozyting/webhook.env"),
            )
        )
        load_env_file(env_path)

        self.webhook_secret = os.environ.get("GITHUB_WEBHOOK_SECRET", "").strip()
        if not self.webhook_secret:
            raise RuntimeError("GITHUB_WEBHOOK_SECRET is not configured")
        self.listen_host = os.environ.get("LISTEN_HOST", "127.0.0.1")
        self.listen_port = int(os.environ.get("LISTEN_PORT", "18765"))
        self.repo_dir = Path(os.environ.get("REPO_DIR", str(DEFAULT_REPO_DIR)))
        self.github_repo = os.environ.get("GITHUB_REPO", "JasirVoriya/cozyting")

        state_root = Path(
            os.environ.get(
                "COZYTING_STATE_DIR",
                str(Path.home() / ".config/cozyting/webhook-router"),
            )
        )
        self.state_dir = state_root / "state"
        self.locks_dir = self.state_dir / "locks"
        self.payloads_dir = self.state_dir / "payloads"
        self.handoffs_dir = self.state_dir / "handoffs"
        self.logs_dir = state_root / "logs"
        self.deliveries_db = self.state_dir / "deliveries.db"

        raw_users = os.environ.get("CHATOPS_ALLOWED_USERS", "JasirVoriya")
        self.chatops_allowed_users = {
            u.strip() for u in raw_users.split(",") if u.strip()
        }
        self.enable_issue_triage = (
            os.environ.get("ENABLE_ISSUE_TRIAGE", "false").strip().lower()
            in ("1", "true", "yes", "on")
        )
        self.enable_auto_developer_handoff = (
            os.environ.get("ENABLE_AUTO_DEVELOPER_HANDOFF", "false").strip().lower()
            in ("1", "true", "yes", "on")
        )
        self.handoff_cooldown_seconds = int(
            os.environ.get("HANDOFF_COOLDOWN_SECONDS", "86400")
        )
        self.gh_app_token_script = Path(
            os.environ.get("GH_APP_TOKEN_SCRIPT", str(DEFAULT_TOKEN_SCRIPT))
        )
        self.gh_bin = os.environ.get("GH_BIN", shutil.which("gh") or "gh")
        self.runner_timeout = int(os.environ.get("RUNNER_TIMEOUT_SECONDS", "1800"))
        self.ci_wait_timeout = int(os.environ.get("CI_WAIT_TIMEOUT_SECONDS", "1200"))
        self.ci_poll_interval = int(os.environ.get("CI_POLL_INTERVAL_SECONDS", "20"))


def setup_logging(logs_dir: Path) -> logging.Logger:
    logs_dir.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(logs_dir, 0o700)
    except OSError:
        pass
    log_file = logs_dir / "router.log"
    logger = logging.getLogger("cozyting.webhook_router")
    logger.setLevel(logging.INFO)
    formatter = logging.Formatter(
        "%(asctime)s [%(levelname)s] %(threadName)s %(message)s",
        datefmt="%Y-%m-%dT%H:%M:%S%z",
    )

    file_handler = logging.handlers.RotatingFileHandler(
        log_file, maxBytes=5 * 1024 * 1024, backupCount=5, encoding="utf-8"
    )
    file_handler.setFormatter(formatter)
    logger.addHandler(file_handler)

    try:
        os.chmod(log_file, 0o600)
    except OSError:
        pass

    stream_handler = logging.StreamHandler(sys.stderr)
    stream_handler.setFormatter(formatter)
    logger.addHandler(stream_handler)
    return logger


class DeliveryStore:
    def __init__(self, db_path: Path) -> None:
        self._db_path = db_path
        self._lock = threading.Lock()
        db_path.parent.mkdir(parents=True, exist_ok=True)
        with sqlite3.connect(self._db_path) as conn:
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS deliveries (
                    delivery_id TEXT PRIMARY KEY,
                    event TEXT NOT NULL,
                    received_at INTEGER NOT NULL
                )
                """
            )
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS handoffs (
                    issue_number INTEGER PRIMARY KEY,
                    category TEXT NOT NULL,
                    dispatched_at INTEGER NOT NULL,
                    delivery_id TEXT NOT NULL
                )
                """
            )
            conn.commit()
        try:
            os.chmod(self._db_path, 0o600)
        except OSError:
            pass

    def record_if_new(self, delivery_id: str, event: str) -> bool:
        now = int(time.time())
        cutoff = now - 30 * 86400
        with self._lock:
            with sqlite3.connect(self._db_path) as conn:
                cur = conn.execute(
                    "INSERT OR IGNORE INTO deliveries (delivery_id, event, received_at) VALUES (?, ?, ?)",
                    (delivery_id, event, now),
                )
                is_new = cur.rowcount == 1
                conn.execute("DELETE FROM deliveries WHERE received_at < ?", (cutoff,))
                conn.commit()
        return is_new

    def try_claim_handoff(
        self,
        issue_number: int,
        category: str,
        delivery_id: str,
        cooldown_seconds: int,
    ) -> bool:
        now = int(time.time())
        with self._lock:
            with sqlite3.connect(self._db_path) as conn:
                row = conn.execute(
                    "SELECT dispatched_at FROM handoffs WHERE issue_number = ?",
                    (issue_number,),
                ).fetchone()
                if row is not None and (now - int(row[0])) < cooldown_seconds:
                    return False
                conn.execute(
                    """
                    INSERT INTO handoffs (issue_number, category, dispatched_at, delivery_id)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT(issue_number) DO UPDATE SET
                        category = excluded.category,
                        dispatched_at = excluded.dispatched_at,
                        delivery_id = excluded.delivery_id
                    """,
                    (issue_number, category, now, delivery_id),
                )
                conn.commit()
        return True


def verify_signature(secret: str, body: bytes, signature_header: str) -> bool:
    if not signature_header or not signature_header.startswith("sha256="):
        return False
    expected = "sha256=" + hmac.new(
        secret.encode("utf-8"), body, hashlib.sha256
    ).hexdigest()
    return hmac.compare_digest(expected, signature_header)


def evaluate_safety_gate(changed_files: list[str]) -> tuple[bool, list[str]]:
    reasons: list[str] = []
    for path in changed_files:
        norm = path.lstrip("/")
        name = Path(norm).name
        lower = norm.lower()
        if any(norm.startswith(prefix) for prefix in SAFETY_GATE_PREFIXES):
            reasons.append(f"high_risk_path:{norm}")
        elif name in SAFETY_GATE_FILENAMES:
            reasons.append(f"dependency_or_manifest:{norm}")
        elif any(sub in lower for sub in SAFETY_GATE_SUBSTRINGS):
            reasons.append(f"credential_or_entitlement:{norm}")
    return (len(reasons) > 0, reasons)


def validate_triage_handoff(
    raw: Any, expected_issue_number: int
) -> tuple[bool, dict[str, Any] | str]:
    """Deterministically validate a structured triage->developer handoff payload."""
    if not isinstance(raw, dict):
        return False, "handoff_not_object"
    action = str(raw.get("action") or "").strip()
    if action != "dispatch_developer":
        return False, f"handoff_action_{action or 'empty'}"

    issue_num = raw.get("issue_number")
    if isinstance(issue_num, bool) or not isinstance(issue_num, int):
        return False, "invalid_issue_number"
    if issue_num != expected_issue_number:
        return False, "issue_number_mismatch"

    category = str(raw.get("category") or "").strip()
    if category not in ("bug", "product_ux"):
        return False, f"unsupported_category_{category or 'empty'}"

    if raw.get("touches_dev_forbidden_gate") is not False:
        return False, "touches_dev_forbidden_gate"

    summary = str(raw.get("summary") or "").strip()
    if not summary:
        return False, "empty_summary"

    raw_criteria = raw.get("acceptance_criteria")
    criteria: list[str] = []
    if isinstance(raw_criteria, str) and raw_criteria.strip():
        criteria = [raw_criteria.strip()[:300]]
    elif isinstance(raw_criteria, list):
        criteria = [
            str(item).strip()[:300]
            for item in raw_criteria
            if isinstance(item, str) and item.strip()
        ]
    if not criteria:
        return False, "empty_acceptance_criteria"

    raw_scope = raw.get("scope_paths")
    scope_paths: list[str] = []
    if isinstance(raw_scope, list):
        for item in raw_scope:
            if not isinstance(item, str):
                continue
            raw_norm = item.strip().replace("\\", "/")
            if not raw_norm:
                continue
            if ".." in raw_norm.split("/"):
                return False, f"forbidden_scope_traversal:{raw_norm}"
            norm = posixpath.normpath(raw_norm).lstrip("/")
            if not norm or norm in (".", "..") or norm.startswith("../"):
                return False, f"forbidden_scope_traversal:{raw_norm}"
            name = Path(norm).name
            lower = norm.lower()
            if any(norm.startswith(p) for p in DEV_HANDOFF_FORBIDDEN_PREFIXES):
                return False, f"forbidden_scope_prefix:{norm}"
            if name in DEV_HANDOFF_FORBIDDEN_FILENAMES:
                return False, f"forbidden_scope_file:{norm}"
            if any(sub in lower for sub in SAFETY_GATE_SUBSTRINGS):
                return False, f"forbidden_scope_credential:{norm}"
            scope_paths.append(norm[:200])

    return True, {
        "action": "dispatch_developer",
        "issue_number": issue_num,
        "category": category,
        "summary": summary[:500],
        "scope_paths": scope_paths[:20],
        "acceptance_criteria": criteria[:10],
        "touches_dev_forbidden_gate": False,
    }


def find_open_pr_for_issue(
    cfg: RouterConfig, issue_number: int, logger: logging.Logger
) -> int | None:
    res = run_gh_as_role(
        cfg,
        "developer",
        ["api", f"repos/{cfg.github_repo}/pulls?state=open&per_page=100"],
    )
    if res.returncode != 0:
        logger.warning(
            "Failed to query open PRs before handoff for #%s (rc=%s)",
            issue_number,
            res.returncode,
        )
        return None
    try:
        prs = json.loads(res.stdout)
    except json.JSONDecodeError:
        return None
    if not isinstance(prs, list):
        return None
    ref_re = re.compile(rf"(?i)(?:\b(?:refs|fixes|closes|resolves)\s+#{issue_number}\b|#{issue_number}\b)")
    for pr in prs:
        if not isinstance(pr, dict):
            continue
        title = pr.get("title") or ""
        body = pr.get("body") or ""
        if ref_re.search(title) or ref_re.search(body):
            num = pr.get("number")
            if isinstance(num, int):
                return num
    return None


def run_gh_as_role(
    cfg: RouterConfig, role: str, gh_args: list[str], timeout: int = 60
) -> subprocess.CompletedProcess[str]:
    env = os.environ.copy()
    gh_path = Path(cfg.gh_bin)
    if gh_path.is_absolute():
        env["PATH"] = f"{gh_path.parent}:{env.get('PATH', '')}"
    cmd = [str(cfg.gh_app_token_script), role, "--gh", *gh_args]
    return subprocess.run(
        cmd,
        cwd=str(cfg.repo_dir),
        env=env,
        capture_output=True,
        text=True,
        timeout=timeout,
        shell=False,
        check=False,
    )


def fetch_pr_files(cfg: RouterConfig, pr_number: int, logger: logging.Logger) -> list[str]:
    res = run_gh_as_role(
        cfg,
        "reviewer",
        [
            "api",
            f"repos/{cfg.github_repo}/pulls/{pr_number}/files",
            "--paginate",
            "--jq",
            ".[].filename",
        ],
    )
    if res.returncode != 0:
        logger.warning(
            "Failed to fetch changed files for PR #%s (rc=%s)", pr_number, res.returncode
        )
        return []
    return [line.strip() for line in res.stdout.splitlines() if line.strip()]


def wait_for_ci_checks(
    cfg: RouterConfig, head_sha: str, pr_number: int, logger: logging.Logger
) -> dict[str, Any]:
    if not head_sha:
        return {"status": "unknown", "checks": []}
    deadline = time.time() + cfg.ci_wait_timeout
    time.sleep(min(10, cfg.ci_poll_interval))
    last_summary: dict[str, Any] = {"status": "no_checks", "checks": []}

    while True:
        res = run_gh_as_role(
            cfg,
            "reviewer",
            ["api", f"repos/{cfg.github_repo}/commits/{head_sha}/check-runs"],
        )
        if res.returncode != 0:
            logger.warning(
                "Failed to query check-runs for PR #%s sha=%s (rc=%s)",
                pr_number,
                head_sha[:12],
                res.returncode,
            )
            return {"status": "query_failed", "checks": []}
        try:
            data = json.loads(res.stdout)
        except json.JSONDecodeError:
            return {"status": "parse_failed", "checks": []}

        runs = data.get("check_runs") or []
        summary_runs = [
            {
                "name": r.get("name"),
                "status": r.get("status"),
                "conclusion": r.get("conclusion"),
            }
            for r in runs
        ]
        if not runs:
            return {"status": "no_checks", "checks": []}

        pending = [r for r in runs if r.get("status") != "completed"]
        failed = [
            r
            for r in runs
            if r.get("status") == "completed"
            and r.get("conclusion") not in ("success", "neutral", "skipped")
        ]
        if not pending:
            status = "failed" if failed else "passed"
            return {"status": status, "checks": summary_runs}

        last_summary = {"status": "pending_timeout", "checks": summary_runs}
        if time.time() >= deadline:
            logger.warning(
                "Timed out waiting for CI on PR #%s sha=%s", pr_number, head_sha[:12]
            )
            return last_summary

        time.sleep(cfg.ci_poll_interval)


def handle_pr_merged_writeback(
    cfg: RouterConfig,
    pr_number: int,
    refs_issues: list[int],
    logger: logging.Logger,
) -> None:
    comment_body = (
        f"已在 PR #{pr_number} 合并修复，预计包含在下一版本。"
        "如在新版本仍复现，欢迎直接留言重新开启。"
    )
    for issue_num in refs_issues:
        issue_res = run_gh_as_role(
            cfg,
            "triage",
            ["api", f"repos/{cfg.github_repo}/issues/{issue_num}"],
        )
        if issue_res.returncode != 0:
            logger.warning(
                "Skipping writeback for #%s: failed to fetch issue (rc=%s)",
                issue_num,
                issue_res.returncode,
            )
            continue
        try:
            issue_data = json.loads(issue_res.stdout)
        except json.JSONDecodeError:
            continue

        if "pull_request" in issue_data:
            logger.info("Target #%s is a PR, not an issue; skipping writeback", issue_num)
            continue

        state = issue_data.get("state")
        state_reason = issue_data.get("state_reason")
        if state != "open" and state_reason != "completed":
            logger.info(
                "Issue #%s is already closed (state=%s, reason=%s); skipping writeback",
                issue_num,
                state,
                state_reason,
            )
            continue

        comments_res = run_gh_as_role(
            cfg,
            "triage",
            ["api", f"repos/{cfg.github_repo}/issues/{issue_num}/comments"],
        )
        already_posted = False
        if comments_res.returncode == 0:
            try:
                for c in json.loads(comments_res.stdout):
                    if f"PR #{pr_number}" in (c.get("body") or ""):
                        already_posted = True
                        break
            except json.JSONDecodeError:
                pass
        if already_posted:
            logger.info(
                "Progress comment for PR #%s already present on issue #%s",
                pr_number,
                issue_num,
            )
        else:
            post_res = run_gh_as_role(
                cfg,
                "triage",
                [
                    "issue",
                    "comment",
                    str(issue_num),
                    "--repo",
                    cfg.github_repo,
                    "--body",
                    comment_body,
                ],
            )
            if post_res.returncode == 0:
                logger.info(
                    "Posted merge progress comment on issue #%s for PR #%s via cozyting-triage[bot]",
                    issue_num,
                    pr_number,
                )
            else:
                logger.error(
                    "Failed to post progress comment on issue #%s (rc=%s)",
                    issue_num,
                    post_res.returncode,
                )

        if state == "open":
            close_res = run_gh_as_role(
                cfg,
                "triage",
                [
                    "issue",
                    "close",
                    str(issue_num),
                    "--repo",
                    cfg.github_repo,
                    "--reason",
                    "completed",
                ],
            )
            if close_res.returncode == 0:
                logger.info(
                    "Closed linked issue #%s as completed for merged PR #%s via cozyting-triage[bot]",
                    issue_num,
                    pr_number,
                )
            else:
                logger.error(
                    "Failed to close linked issue #%s for merged PR #%s (rc=%s)",
                    issue_num,
                    pr_number,
                    close_res.returncode,
                )


def prepare_triage_handoff_dispatch(
    cfg: RouterConfig,
    deliveries: DeliveryStore,
    logger: logging.Logger,
    expected_issue_number: int,
    delivery_id: str,
    handoff_path: Path,
    triage_payload_path: Path,
) -> tuple[str, Path, dict[str, Any]] | None:
    if not cfg.enable_auto_developer_handoff:
        return None
    if not handoff_path.is_file():
        return None
    try:
        size = handoff_path.stat().st_size
        if size <= 0 or size > MAX_HANDOFF_BYTES:
            logger.warning(
                "Ignoring triage handoff %s with invalid size=%s",
                handoff_path.name,
                size,
            )
            return None
        raw = json.loads(handoff_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        logger.warning("Failed to read triage handoff %s: %s", handoff_path.name, exc)
        return None
    finally:
        try:
            handoff_path.unlink(missing_ok=True)
        except OSError:
            pass

    ok, result = validate_triage_handoff(raw, expected_issue_number)
    if not ok or not isinstance(result, dict):
        logger.info(
            "Skipped triage handoff for issue #%s (reason=%s)",
            expected_issue_number,
            result,
        )
        return None

    open_pr = find_open_pr_for_issue(cfg, expected_issue_number, logger)
    if open_pr is not None:
        logger.info(
            "Skipped triage handoff for issue #%s: open PR #%s already exists",
            expected_issue_number,
            open_pr,
        )
        return None

    claimed = deliveries.try_claim_handoff(
        expected_issue_number,
        result["category"],
        delivery_id,
        cfg.handoff_cooldown_seconds,
    )
    if not claimed:
        logger.info(
            "Skipped triage handoff for issue #%s: within %ss cooldown window",
            expected_issue_number,
            cfg.handoff_cooldown_seconds,
        )
        return None

    try:
        triage_envelope = json.loads(triage_payload_path.read_text(encoding="utf-8"))
        untrusted_payload = triage_envelope.get("untrusted_github_payload") or {}
    except (OSError, json.JSONDecodeError):
        untrusted_payload = {}

    safe_delivery = re.sub(r"[^a-zA-Z0-9._-]", "_", delivery_id)
    dev_payload_path = (
        cfg.payloads_dir / f"{int(time.time())}-{safe_delivery}-handoff-dev.json"
    )
    dev_meta = {
        "issue_number": expected_issue_number,
        "is_pr": False,
        "handoff_source": "triage_auto_handoff",
        "handoff": result,
    }
    dev_envelope = {
        "router_meta": {
            "delivery_id": f"{delivery_id}-handoff-dev",
            "event": "triage_handoff",
            "route": "triage_handoff_developer",
            "role": "developer",
            "lock_key": f"issue-{expected_issue_number}",
            "repo": cfg.github_repo,
            **dev_meta,
        },
        "untrusted_github_payload": untrusted_payload,
    }
    dev_payload_path.write_text(
        json.dumps(dev_envelope, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    try:
        os.chmod(dev_payload_path, 0o600)
    except OSError:
        pass

    logger.info(
        "Validated triage handoff for issue #%s (category=%s) -> dispatching developer",
        expected_issue_number,
        result["category"],
    )
    return (f"issue-{expected_issue_number}", dev_payload_path, dev_meta)


def execute_dispatched_job(
    cfg: RouterConfig,
    deliveries: DeliveryStore,
    logger: logging.Logger,
    route: str,
    role: str,
    lock_key: str,
    payload_path: Path,
    meta: dict[str, Any],
) -> None:
    cfg.locks_dir.mkdir(parents=True, exist_ok=True)
    safe_lock_name = re.sub(r"[^a-zA-Z0-9._-]", "_", lock_key)
    lock_file = cfg.locks_dir / f"{safe_lock_name}.lock"
    next_dev_job: tuple[str, Path, dict[str, Any]] | None = None

    with lock_file.open("a+", encoding="utf-8") as lock_fh:
        logger.info("Acquiring lock %s for route=%s role=%s", lock_key, route, role)
        fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX)
        try:
            if route == "pr_merged_writeback":
                handle_pr_merged_writeback(
                    cfg,
                    int(meta["pr_number"]),
                    [int(i) for i in meta.get("refs_issues", [])],
                    logger,
                )
                return

            if route in ("pr_auto_review", "chatops_reviewer"):
                pr_number = int(meta["pr_number"])
                head_sha = meta.get("head_sha") or ""
                if not head_sha:
                    pr_res = run_gh_as_role(
                        cfg,
                        "reviewer",
                        ["api", f"repos/{cfg.github_repo}/pulls/{pr_number}"],
                    )
                    if pr_res.returncode == 0:
                        try:
                            pr_info = json.loads(pr_res.stdout)
                            head_sha = ((pr_info.get("head") or {}).get("sha")) or ""
                            head_repo = (
                                ((pr_info.get("head") or {}).get("repo") or {}).get(
                                    "full_name"
                                )
                            )
                            if head_repo and head_repo != cfg.github_repo:
                                logger.warning(
                                    "PR #%s is from external fork (%s); aborting reviewer dispatch",
                                    pr_number,
                                    head_repo,
                                )
                                return
                        except json.JSONDecodeError:
                            pass

                if route == "pr_auto_review" and head_sha:
                    ci_summary = wait_for_ci_checks(cfg, head_sha, pr_number, logger)
                else:
                    ci_summary = {"status": "not_waited_chatops", "checks": []}

                changed_files = fetch_pr_files(cfg, pr_number, logger)
                needs_human, reasons = evaluate_safety_gate(changed_files)

                try:
                    envelope = json.loads(payload_path.read_text(encoding="utf-8"))
                    envelope["router_meta"]["ci_summary"] = ci_summary
                    envelope["router_meta"]["changed_files"] = changed_files
                    envelope["router_meta"]["safety_gate_needs_human"] = needs_human
                    envelope["router_meta"]["safety_gate_reasons"] = reasons
                    payload_path.write_text(
                        json.dumps(envelope, ensure_ascii=False, indent=2),
                        encoding="utf-8",
                    )
                except OSError as exc:
                    logger.error("Failed to enrich payload file: %s", exc)

                if needs_human:
                    logger.warning(
                        "PR #%s hit deterministic safety gate -> NEEDS_HUMAN: %s",
                        pr_number,
                        ", ".join(reasons),
                    )

            logger.info(
                "Invoking run-role.sh role=%s route=%s payload=%s",
                role,
                route,
                payload_path.name,
            )
            res = subprocess.run(
                [str(RUN_ROLE_SCRIPT), role, str(payload_path)],
                cwd=str(cfg.repo_dir),
                capture_output=True,
                text=True,
                timeout=cfg.runner_timeout + 60,
                shell=False,
                check=False,
            )
            logger.info(
                "Completed run-role.sh role=%s route=%s rc=%s",
                role,
                route,
                res.returncode,
            )
            if (
                res.returncode == 0
                and role == "triage"
                and route in ("issue_triage", "issue_comment_triage")
                and meta.get("handoff_output_path")
                and isinstance(meta.get("issue_number"), int)
            ):
                next_dev_job = prepare_triage_handoff_dispatch(
                    cfg=cfg,
                    deliveries=deliveries,
                    logger=logger,
                    expected_issue_number=int(meta["issue_number"]),
                    delivery_id=str(meta.get("delivery_id") or payload_path.stem),
                    handoff_path=Path(str(meta["handoff_output_path"])),
                    triage_payload_path=payload_path,
                )
        except subprocess.TimeoutExpired:
            logger.error("Runner timed out for route=%s role=%s", route, role)
        except Exception as exc:  # noqa: BLE001
            logger.exception("Unhandled error in worker for route=%s: %s", route, exc)
        finally:
            handoff_out = meta.get("handoff_output_path")
            if handoff_out:
                try:
                    Path(str(handoff_out)).unlink(missing_ok=True)
                except OSError:
                    pass
            fcntl.flock(lock_fh.fileno(), fcntl.LOCK_UN)

    if next_dev_job is not None:
        dev_lock_key, dev_payload_path, dev_meta = next_dev_job
        dev_worker = threading.Thread(
            target=execute_dispatched_job,
            args=(
                cfg,
                deliveries,
                logger,
                "triage_handoff_developer",
                "developer",
                dev_lock_key,
                dev_payload_path,
                dev_meta,
            ),
            name=f"worker-handoff-{dev_lock_key}",
            daemon=True,
        )
        dev_worker.start()


def classify_event(
    cfg: RouterConfig, event: str, payload: dict[str, Any]
) -> dict[str, Any]:
    repo_name = (payload.get("repository") or {}).get("full_name")
    if repo_name and repo_name != cfg.github_repo:
        return {"action": "ignore", "reason": "wrong_repository"}

    if event == "ping":
        return {"action": "ok", "reason": "ping"}

    if event == "issue_comment":
        if payload.get("action") != "created":
            return {"action": "ignore", "reason": f"comment_action_{payload.get('action')}"}
        comment = payload.get("comment") or {}
        issue = payload.get("issue") or {}
        comment_user = comment.get("user") or {}
        sender = comment_user.get("login") or ""
        sender_type = comment_user.get("type") or ""
        body = comment.get("body") or ""
        number = issue.get("number")
        is_pr = "pull_request" in issue

        wants_dev = bool(DEV_MENTION_RE.search(body))
        wants_rev = bool(REV_MENTION_RE.search(body))
        if wants_dev or wants_rev:
            if sender not in cfg.chatops_allowed_users:
                return {"action": "ignore", "reason": "sender_not_whitelisted"}

            if wants_rev:
                if not is_pr:
                    return {"action": "ignore", "reason": "reviewer_requires_pr"}
                return {
                    "action": "dispatch",
                    "route": "chatops_reviewer",
                    "role": "reviewer",
                    "lock_key": f"pr-{number}",
                    "meta": {"pr_number": number, "is_pr": True, "sender": sender},
                }

            return {
                "action": "dispatch",
                "route": "chatops_developer",
                "role": "developer",
                "lock_key": f"{'pr' if is_pr else 'issue'}-{number}",
                "meta": {"issue_number": number, "is_pr": is_pr, "sender": sender},
            }

        if is_pr:
            return {"action": "ignore", "reason": "no_chatops_mention"}
        if not cfg.enable_issue_triage:
            return {"action": "ignore", "reason": "issue_triage_disabled"}
        if sender_type == "Bot" or sender.endswith("[bot]"):
            return {"action": "ignore", "reason": "bot_comment_ignored"}
        if sender in cfg.chatops_allowed_users:
            return {"action": "ignore", "reason": "maintainer_comment_ignored"}
        return {
            "action": "dispatch",
            "route": "issue_comment_triage",
            "role": "triage",
            "lock_key": f"issue-{number}",
            "meta": {
                "issue_number": number,
                "issue_state": issue.get("state") or "",
                "sender": sender,
            },
        }

    if event == "pull_request":
        pr_action = payload.get("action") or ""
        pr = payload.get("pull_request") or {}
        pr_number = pr.get("number")

        if pr_action in ("opened", "synchronize", "reopened"):
            head_repo = ((pr.get("head") or {}).get("repo") or {}).get("full_name")
            base_repo = ((pr.get("base") or {}).get("repo") or {}).get("full_name")
            if head_repo != cfg.github_repo or base_repo != cfg.github_repo:
                return {"action": "ignore", "reason": "external_fork_pr"}
            return {
                "action": "dispatch",
                "route": "pr_auto_review",
                "role": "reviewer",
                "lock_key": f"pr-{pr_number}",
                "meta": {
                    "pr_number": pr_number,
                    "head_sha": (pr.get("head") or {}).get("sha") or "",
                    "head_ref": (pr.get("head") or {}).get("ref") or "",
                },
            }

        if pr_action == "closed" and pr.get("merged") is True:
            body = pr.get("body") or ""
            refs_seen: list[int] = []
            for m in REFS_ISSUE_RE.findall(body):
                num = int(m)
                if num not in refs_seen:
                    refs_seen.append(num)
            if not refs_seen:
                return {"action": "ignore", "reason": "no_refs_issues"}
            return {
                "action": "dispatch",
                "route": "pr_merged_writeback",
                "role": "triage",
                "lock_key": f"pr-{pr_number}",
                "meta": {"pr_number": pr_number, "refs_issues": refs_seen},
            }

        return {"action": "ignore", "reason": f"pr_action_{pr_action}"}

    if event == "issues":
        issue_action = payload.get("action") or ""
        if issue_action not in ("opened", "reopened"):
            return {"action": "ignore", "reason": f"issue_action_{issue_action}"}
        if not cfg.enable_issue_triage:
            return {"action": "ignore", "reason": "issue_triage_disabled"}
        issue_number = (payload.get("issue") or {}).get("number")
        return {
            "action": "dispatch",
            "route": "issue_triage",
            "role": "triage",
            "lock_key": f"issue-{issue_number}",
            "meta": {"issue_number": issue_number},
        }

    return {"action": "ignore", "reason": f"unhandled_event_{event}"}


class WebhookServer(ThreadingHTTPServer):
    allow_reuse_address = True

    def __init__(
        self,
        server_address: tuple[str, int],
        cfg: RouterConfig,
        deliveries: DeliveryStore,
        logger: logging.Logger,
    ) -> None:
        super().__init__(server_address, WebhookHandler)
        self.cfg = cfg
        self.deliveries = deliveries
        self.logger = logger


class WebhookHandler(BaseHTTPRequestHandler):
    server: WebhookServer  # type: ignore[assignment]

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        self.server.logger.info("HTTP %s %s", self.client_address[0], format % args)

    def _send_json(self, status: HTTPStatus, body: dict[str, Any]) -> None:
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(int(status))
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:  # noqa: N802
        if self.path == "/healthz":
            self._send_json(
                HTTPStatus.OK,
                {
                    "ok": True,
                    "service": "cozyting-webhook-router",
                    "repo": self.server.cfg.github_repo,
                    "issue_triage_enabled": self.server.cfg.enable_issue_triage,
                    "auto_developer_handoff_enabled": self.server.cfg.enable_auto_developer_handoff,
                },
            )
            return
        self._send_json(HTTPStatus.NOT_FOUND, {"error": "not_found"})

    def do_POST(self) -> None:  # noqa: N802
        if self.path != "/webhook":
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "not_found"})
            return

        content_length = int(self.headers.get("Content-Length", "0") or "0")
        if content_length <= 0 or content_length > MAX_BODY_BYTES:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "invalid_content_length"})
            return

        raw_body = self.rfile.read(content_length)
        sig_header = self.headers.get("X-Hub-Signature-256", "")
        if not verify_signature(self.server.cfg.webhook_secret, raw_body, sig_header):
            self.server.logger.warning(
                "Rejected webhook with invalid signature from %s",
                self.client_address[0],
            )
            self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "invalid_signature"})
            return

        event = self.headers.get("X-GitHub-Event", "").strip()
        delivery_id = self.headers.get("X-GitHub-Delivery", "").strip()
        if not event or not delivery_id:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "missing_github_headers"})
            return

        try:
            payload = json.loads(raw_body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "invalid_json"})
            return

        if not self.server.deliveries.record_if_new(delivery_id, event):
            self.server.logger.info(
                "Duplicate delivery ignored: delivery=%s event=%s", delivery_id, event
            )
            self._send_json(
                HTTPStatus.OK,
                {"status": "duplicate", "delivery": delivery_id, "event": event},
            )
            return

        is_dry_run = (
            self.headers.get("X-Cozyting-Dry-Run") == "1"
            and self.client_address[0] in ("127.0.0.1", "::1")
            and not self.headers.get("CF-Connecting-IP")
            and not self.headers.get("X-Forwarded-For")
        )

        decision = classify_event(self.server.cfg, event, payload)
        if decision["action"] == "ok":
            self._send_json(HTTPStatus.OK, {"status": "ok", "event": event})
            return

        if decision["action"] == "ignore":
            self.server.logger.info(
                "Ignored delivery=%s event=%s reason=%s",
                delivery_id,
                event,
                decision["reason"],
            )
            self._send_json(
                HTTPStatus.OK,
                {
                    "status": "ignored",
                    "event": event,
                    "delivery": delivery_id,
                    "reason": decision["reason"],
                },
            )
            return

        route = decision["route"]
        role = decision["role"]
        lock_key = decision["lock_key"]
        meta = decision["meta"]

        if is_dry_run:
            self.server.logger.info(
                "DRY-RUN matched delivery=%s event=%s route=%s role=%s lock=%s",
                delivery_id,
                event,
                route,
                role,
                lock_key,
            )
            self._send_json(
                HTTPStatus.OK,
                {
                    "status": "dispatched",
                    "dry_run": True,
                    "delivery": delivery_id,
                    "event": event,
                    "route": route,
                    "role": role,
                    "lock_key": lock_key,
                    "meta": meta,
                },
            )
            return

        self.server.cfg.payloads_dir.mkdir(parents=True, exist_ok=True)
        safe_delivery = re.sub(r"[^a-zA-Z0-9._-]", "_", delivery_id)
        payload_path = self.server.cfg.payloads_dir / f"{int(time.time())}-{safe_delivery}.json"
        worker_meta = dict(meta)
        worker_meta["delivery_id"] = delivery_id
        if (
            role == "triage"
            and route in ("issue_triage", "issue_comment_triage")
            and self.server.cfg.enable_auto_developer_handoff
        ):
            self.server.cfg.handoffs_dir.mkdir(parents=True, exist_ok=True)
            try:
                os.chmod(self.server.cfg.handoffs_dir, 0o700)
            except OSError:
                pass
            handoff_path = self.server.cfg.handoffs_dir / f"{int(time.time())}-{safe_delivery}.json"
            worker_meta["handoff_output_path"] = str(handoff_path)
            worker_meta["auto_developer_handoff_enabled"] = True

        envelope = {
            "router_meta": {
                "delivery_id": delivery_id,
                "event": event,
                "route": route,
                "role": role,
                "lock_key": lock_key,
                "repo": self.server.cfg.github_repo,
                **worker_meta,
            },
            "untrusted_github_payload": payload,
        }
        payload_path.write_text(
            json.dumps(envelope, ensure_ascii=False, indent=2), encoding="utf-8"
        )
        try:
            os.chmod(payload_path, 0o600)
        except OSError:
            pass

        worker = threading.Thread(
            target=execute_dispatched_job,
            args=(
                self.server.cfg,
                self.server.deliveries,
                self.server.logger,
                route,
                role,
                lock_key,
                payload_path,
                worker_meta,
            ),
            name=f"worker-{lock_key}",
            daemon=True,
        )
        worker.start()

        self.server.logger.info(
            "Accepted delivery=%s event=%s route=%s role=%s lock=%s",
            delivery_id,
            event,
            route,
            role,
            lock_key,
        )
        self._send_json(
            HTTPStatus.ACCEPTED,
            {
                "status": "accepted",
                "delivery": delivery_id,
                "event": event,
                "route": route,
                "role": role,
                "lock_key": lock_key,
            },
        )


def main() -> None:
    cfg = RouterConfig()
    logger = setup_logging(cfg.logs_dir)
    deliveries = DeliveryStore(cfg.deliveries_db)
    server = WebhookServer((cfg.listen_host, cfg.listen_port), cfg, deliveries, logger)
    logger.info(
        "CozyTing webhook router listening on http://%s:%s (repo=%s, issue_triage=%s, auto_dev_handoff=%s)",
        cfg.listen_host,
        cfg.listen_port,
        cfg.github_repo,
        cfg.enable_issue_triage,
        cfg.enable_auto_developer_handoff,
    )
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        logger.info("Shutting down webhook router")
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
