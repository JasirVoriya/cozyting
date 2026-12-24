#!/usr/bin/env python3
"""Shared deterministic helpers for CozyTing automation scripts.

Pure Python 3 standard library module used by orca-role-helper.py:
- Safety-gate path evaluation (high-risk paths, dependencies, credentials)
- Structured triage->developer handoff validation (schema, category, traversal)
- SQLite handoff cooldown store
- GitHub App-authenticated gh wrappers, CI check waiting, Open PR lookup
- Deterministic merged-PR progress writeback & fallback issue close
"""

from __future__ import annotations

import json
import logging
import os
import posixpath
import re
import sqlite3
import subprocess
import threading
import time
from pathlib import Path
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
DEFAULT_REPO_DIR = SCRIPT_DIR.parent.parent
DEFAULT_TOKEN_SCRIPT = SCRIPT_DIR / "gh-app-token.sh"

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
ALLOWED_HANDOFF_CATEGORIES = ("bug", "product_ux", "compatibility_doc")
COMPATIBILITY_DOC_ALLOWED_PATHS = frozenset(
    {
        "docs/COMPATIBILITY.md",
        "docs/MIPLAY_SPEAKERS.md",
    }
)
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


class DeliveryStore:
    def __init__(self, db_path: Path) -> None:
        self._db_path = db_path
        self._lock = threading.Lock()
        db_path.parent.mkdir(parents=True, exist_ok=True)
        with sqlite3.connect(self._db_path) as conn:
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
    if category not in ALLOWED_HANDOFF_CATEGORIES:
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

    if category == "compatibility_doc":
        if not scope_paths:
            return False, "compatibility_doc_empty_scope_paths"
        for norm in scope_paths:
            if norm not in COMPATIBILITY_DOC_ALLOWED_PATHS:
                return False, f"compatibility_doc_forbidden_scope:{norm}"

    return True, {
        "action": "dispatch_developer",
        "issue_number": issue_num,
        "category": category,
        "summary": summary[:500],
        "scope_paths": scope_paths[:20],
        "acceptance_criteria": criteria[:10],
        "touches_dev_forbidden_gate": False,
    }


def run_gh_as_role(
    cfg: Any, role: str, gh_args: list[str], timeout: int = 60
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


def find_open_pr_for_issue(
    cfg: Any, issue_number: int, logger: logging.Logger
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
    ref_re = re.compile(
        rf"(?i)(?:\b(?:refs|fixes|closes|resolves)\s+#{issue_number}\b|#{issue_number}\b)"
    )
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


def fetch_pr_files(cfg: Any, pr_number: int, logger: logging.Logger) -> list[str]:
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
            "Failed to fetch changed files for PR #%s (rc=%s)",
            pr_number,
            res.returncode,
        )
        return []
    return [line.strip() for line in res.stdout.splitlines() if line.strip()]


def wait_for_ci_checks(
    cfg: Any, head_sha: str, pr_number: int, logger: logging.Logger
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
                "Timed out waiting for CI on PR #%s sha=%s",
                pr_number,
                head_sha[:12],
            )
            return last_summary

        time.sleep(cfg.ci_poll_interval)


def handle_pr_merged_writeback(
    cfg: Any,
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

        if not isinstance(issue_data, dict) or "pull_request" in issue_data:
            logger.info(
                "Target #%s is not an issue; skipping writeback", issue_num
            )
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
