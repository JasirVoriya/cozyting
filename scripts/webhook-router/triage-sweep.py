#!/usr/bin/env python3
"""Read-only sweep detector for GitHub issues missed by triage webhook runs.

Pure Python 3 standard library script that queries open issues created in the
last N days via `scripts/webhook-router/gh-app-token.sh triage` (read-only API
calls, shell=False), filters out pull requests, issues authored by CozyTing's
own automation bots or repository owner/ignored authors, issues that already
have a `cozyting-triage[bot]` comment, and issues reported within the cooldown
window (default 6 hours, persisted in SQLite outside the repository under
`~/.config/cozyting/`).

Output (stdout):
  {"missed": [{"number": 123, "title": "...", "created_at": "...", "author": "..."}]}

Exit codes:
  0  Default mode succeeded, or `--exit-if-empty` found at least one missed issue.
  10 `--exit-if-empty` found no missed issues (for Orca `--precheck` skip).
  1  Configuration, authentication, GitHub API, or JSON parsing error.
"""

from __future__ import annotations

import argparse
from datetime import datetime, timedelta, timezone
import json
import logging
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
from types import SimpleNamespace
from typing import Any, Callable, Collection, Iterable
import urllib.parse

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import common  # noqa: E402

DEFAULT_DAYS = 7
DEFAULT_COOLDOWN_SECONDS = 6 * 3600
EXIT_OK = 0
EXIT_ERROR = 1
EXIT_EMPTY = 10

TRIAGE_BOT_LOGINS = frozenset(
    {
        "cozyting-triage[bot]",
        "app/cozyting-triage",
    }
)

# Bots owned/automated by this repository whose self-opened issues should not
# trigger missed-triage sweeps. `cozyting-feedback[bot]` is intentionally NOT
# listed here because it proxies real end-user issues from in-app feedback.
OWNED_BOT_LOGINS = frozenset(
    {
        "cozyting-triage[bot]",
        "app/cozyting-triage",
        "cozyting-developer[bot]",
        "app/cozyting-developer",
        "cozyting-reviewer[bot]",
        "app/cozyting-reviewer",
        "cozyting-ops[bot]",
        "app/cozyting-ops",
        "github-actions[bot]",
        "app/github-actions",
        "dependabot[bot]",
        "app/dependabot",
    }
)


class SweepApiError(RuntimeError):
    """Sanitized error raised when read-only GitHub API queries fail."""


def make_logger() -> logging.Logger:
    logger = logging.getLogger("cozyting.triage_sweep")
    if not logger.handlers:
        handler = logging.StreamHandler(sys.stderr)
        handler.setFormatter(logging.Formatter("[%(levelname)s] %(message)s"))
        logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    return logger


def extract_repo_owner(github_repo: str) -> str:
    owner, sep, _repo = str(github_repo or "").strip().partition("/")
    if not sep:
        return ""
    return owner.strip().lower()


def parse_author_list(raw: str | Iterable[str] | None) -> frozenset[str]:
    if raw is None:
        return frozenset()
    entries = [raw] if isinstance(raw, str) else list(raw)
    result: set[str] = set()
    for entry in entries:
        if not isinstance(entry, str):
            continue
        for part in entry.split(","):
            login = part.strip().lower()
            if login:
                result.add(login)
    return frozenset(result)


def resolve_ignored_authors(
    github_repo: str,
    extra_authors: str | Iterable[str] | None = None,
) -> frozenset[str]:
    ignored: set[str] = set()
    owner = extract_repo_owner(github_repo)
    if owner:
        ignored.add(owner)
    ignored.update(parse_author_list(extra_authors))
    return frozenset(ignored)


def build_sweep_config(state_db_override: str = "") -> Any:
    env_path = Path(
        os.environ.get(
            "COZYTING_WEBHOOK_ENV",
            str(Path.home() / ".config/cozyting/webhook.env"),
        )
    )
    common.load_env_file(env_path)

    state_root = Path(
        os.environ.get(
            "COZYTING_STATE_DIR",
            str(Path.home() / ".config/cozyting/webhook-router"),
        )
    )
    default_db = state_root / "state" / "triage_sweep.db"
    db_path = (
        Path(state_db_override).expanduser()
        if state_db_override.strip()
        else Path(os.environ.get("TRIAGE_SWEEP_DB", str(default_db))).expanduser()
    )
    cooldown_env = os.environ.get(
        "TRIAGE_SWEEP_COOLDOWN_SECONDS", str(DEFAULT_COOLDOWN_SECONDS)
    )
    try:
        default_cooldown = max(0, int(cooldown_env))
    except ValueError:
        default_cooldown = DEFAULT_COOLDOWN_SECONDS

    github_repo = os.environ.get("GITHUB_REPO", "JasirVoriya/cozyting")
    ignored_authors = resolve_ignored_authors(
        github_repo,
        os.environ.get("TRIAGE_SWEEP_IGNORE_AUTHORS", ""),
    )

    return SimpleNamespace(
        repo_dir=Path(os.environ.get("REPO_DIR", str(common.DEFAULT_REPO_DIR))),
        github_repo=github_repo,
        ignored_authors=ignored_authors,
        sweep_db=db_path,
        default_cooldown_seconds=default_cooldown,
        gh_app_token_script=Path(
            os.environ.get(
                "GH_APP_TOKEN_SCRIPT", str(common.DEFAULT_TOKEN_SCRIPT)
            )
        ),
        gh_bin=os.environ.get("GH_BIN", shutil.which("gh") or "gh"),
    )


def normalize_login(user_obj: Any) -> str:
    if not isinstance(user_obj, dict):
        return ""
    return str(user_obj.get("login") or "").strip().lower()


def extract_author_login(user_obj: Any) -> str:
    if not isinstance(user_obj, dict):
        return ""
    return str(user_obj.get("login") or "").strip()


def parse_github_timestamp(raw: Any) -> datetime | None:
    if not isinstance(raw, str):
        return None
    text = raw.strip()
    if not text:
        return None
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    try:
        dt = datetime.fromisoformat(text)
    except ValueError:
        return None
    if dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc)


def flatten_paginated_json(raw_stdout: str) -> list[dict[str, Any]] | None:
    try:
        parsed = json.loads(raw_stdout)
    except json.JSONDecodeError:
        return None
    if not isinstance(parsed, list):
        return None
    items: list[dict[str, Any]] = []
    for entry in parsed:
        if isinstance(entry, dict):
            items.append(entry)
        elif isinstance(entry, list):
            for sub in entry:
                if isinstance(sub, dict):
                    items.append(sub)
        else:
            return None
    return items


def has_triage_comment(comments: list[dict[str, Any]]) -> bool:
    for comment in comments:
        if not isinstance(comment, dict):
            continue
        if normalize_login(comment.get("user")) in TRIAGE_BOT_LOGINS:
            return True
    return False


def is_candidate_issue(
    issue: dict[str, Any],
    cutoff: datetime,
    ignored_authors: Collection[str] | None = None,
) -> bool:
    if not isinstance(issue, dict):
        return False
    if issue.get("pull_request"):
        return False
    if str(issue.get("state") or "").strip().lower() != "open":
        return False
    number = issue.get("number")
    if isinstance(number, bool) or not isinstance(number, int) or number <= 0:
        return False
    created_dt = parse_github_timestamp(issue.get("created_at"))
    if created_dt is None or created_dt < cutoff:
        return False
    author_norm = normalize_login(issue.get("user"))
    if author_norm in OWNED_BOT_LOGINS:
        return False
    if ignored_authors and author_norm in parse_author_list(ignored_authors):
        return False
    return True


class SweepCooldownStore:
    """SQLite cooldown store persisted outside the repo (mode 0600)."""

    def __init__(self, db_path: Path) -> None:
        self._db_path = db_path

    def _ensure_schema(self) -> None:
        self._db_path.parent.mkdir(parents=True, exist_ok=True)
        with sqlite3.connect(self._db_path) as conn:
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS sweep_reports (
                    issue_number INTEGER PRIMARY KEY,
                    reported_at INTEGER NOT NULL
                )
                """
            )
            conn.commit()
        try:
            os.chmod(self._db_path, 0o600)
        except OSError:
            pass

    def filter_cooled_down(
        self,
        issue_numbers: list[int],
        cooldown_seconds: int,
        now_ts: int,
    ) -> set[int]:
        if cooldown_seconds <= 0 or not issue_numbers or not self._db_path.is_file():
            return set()
        unique_nums = sorted(set(issue_numbers))
        placeholders = ",".join("?" for _ in unique_nums)
        cooled: set[int] = set()
        with sqlite3.connect(self._db_path) as conn:
            table_exists = conn.execute(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='sweep_reports'"
            ).fetchone()
            if table_exists is None:
                return set()
            rows = conn.execute(
                f"SELECT issue_number, reported_at FROM sweep_reports WHERE issue_number IN ({placeholders})",
                unique_nums,
            ).fetchall()
        for issue_num, reported_at in rows:
            if (now_ts - int(reported_at)) < cooldown_seconds:
                cooled.add(int(issue_num))
        return cooled

    def record_reported(
        self,
        issue_numbers: list[int],
        now_ts: int,
        retention_seconds: int = 30 * 86400,
    ) -> None:
        if not issue_numbers:
            return
        self._ensure_schema()
        prune_before = now_ts - max(retention_seconds, 0)
        with sqlite3.connect(self._db_path) as conn:
            conn.executemany(
                """
                INSERT INTO sweep_reports (issue_number, reported_at)
                VALUES (?, ?)
                ON CONFLICT(issue_number) DO UPDATE SET
                    reported_at = excluded.reported_at
                """,
                [(int(num), now_ts) for num in sorted(set(issue_numbers))],
            )
            conn.execute(
                "DELETE FROM sweep_reports WHERE reported_at < ?",
                (prune_before,),
            )
            conn.commit()


def fetch_open_issues_via_gh(
    cfg: Any, since_iso: str, logger: logging.Logger
) -> list[dict[str, Any]]:
    query = urllib.parse.urlencode(
        {
            "state": "open",
            "since": since_iso,
            "per_page": "100",
        }
    )
    endpoint = f"repos/{cfg.github_repo}/issues?{query}"
    try:
        res = common.run_gh_as_role(
            cfg,
            "triage",
            ["api", endpoint, "--paginate", "--slurp"],
        )
    except (OSError, subprocess.SubprocessError) as exc:
        logger.error(
            "Failed to execute triage gh wrapper while listing open issues (%s)",
            type(exc).__name__,
        )
        raise SweepApiError(f"list_issues_exec_{type(exc).__name__}") from exc
    if res.returncode != 0:
        logger.error("Failed to list open issues via triage app (rc=%s)", res.returncode)
        raise SweepApiError(f"list_issues_failed_rc_{res.returncode}")
    issues = flatten_paginated_json(res.stdout)
    if issues is None:
        logger.error("Failed to parse open issues JSON response")
        raise SweepApiError("list_issues_invalid_json")
    return issues


def fetch_issue_comments_via_gh(
    cfg: Any, issue_number: int, logger: logging.Logger
) -> list[dict[str, Any]]:
    endpoint = f"repos/{cfg.github_repo}/issues/{issue_number}/comments?per_page=100"
    try:
        res = common.run_gh_as_role(
            cfg,
            "triage",
            ["api", endpoint, "--paginate", "--slurp"],
        )
    except (OSError, subprocess.SubprocessError) as exc:
        logger.error(
            "Failed to execute triage gh wrapper for issue #%s comments (%s)",
            issue_number,
            type(exc).__name__,
        )
        raise SweepApiError(
            f"fetch_comments_exec_{issue_number}_{type(exc).__name__}"
        ) from exc
    if res.returncode != 0:
        logger.error(
            "Failed to fetch comments for issue #%s via triage app (rc=%s)",
            issue_number,
            res.returncode,
        )
        raise SweepApiError(f"fetch_comments_failed_{issue_number}_rc_{res.returncode}")
    comments = flatten_paginated_json(res.stdout)
    if comments is None:
        logger.error("Failed to parse comments JSON for issue #%s", issue_number)
        raise SweepApiError(f"fetch_comments_invalid_json_{issue_number}")
    return comments


def find_missed_issues(
    issues: list[dict[str, Any]],
    fetch_comments: Callable[[int], list[dict[str, Any]]],
    cooldown_store: SweepCooldownStore,
    *,
    days: int = DEFAULT_DAYS,
    cooldown_seconds: int = DEFAULT_COOLDOWN_SECONDS,
    record_cooldown: bool = True,
    ignored_authors: Collection[str] | None = None,
    now: datetime | None = None,
) -> list[dict[str, Any]]:
    current_time = (now or datetime.now(timezone.utc)).astimezone(timezone.utc)
    cutoff = current_time - timedelta(days=days)
    now_ts = int(current_time.timestamp())
    normalized_ignored = parse_author_list(ignored_authors)

    candidates: list[dict[str, Any]] = []
    seen_numbers: set[int] = set()
    for issue in issues:
        if not is_candidate_issue(issue, cutoff, ignored_authors=normalized_ignored):
            continue
        number = int(issue["number"])
        if number in seen_numbers:
            continue
        seen_numbers.add(number)
        candidates.append(issue)

    cooled_down = cooldown_store.filter_cooled_down(
        [int(item["number"]) for item in candidates],
        cooldown_seconds=cooldown_seconds,
        now_ts=now_ts,
    )

    missed: list[dict[str, Any]] = []
    for issue in sorted(candidates, key=lambda item: int(item["number"])):
        number = int(issue["number"])
        if number in cooled_down:
            continue

        comment_count = issue.get("comments")
        if (
            not isinstance(comment_count, bool)
            and isinstance(comment_count, int)
            and comment_count == 0
        ):
            triaged = False
        else:
            comments = fetch_comments(number)
            triaged = has_triage_comment(comments)

        if triaged:
            continue

        missed.append(
            {
                "number": number,
                "title": str(issue.get("title") or ""),
                "created_at": str(issue.get("created_at") or ""),
                "author": extract_author_login(issue.get("user")),
            }
        )

    if record_cooldown and missed:
        cooldown_store.record_reported(
            [item["number"] for item in missed],
            now_ts=now_ts,
            retention_seconds=max(cooldown_seconds * 4, 30 * 86400),
        )

    return missed


def positive_int(raw: str) -> int:
    try:
        value = int(raw)
    except ValueError as exc:
        raise argparse.ArgumentTypeError("must be an integer") from exc
    if value <= 0:
        raise argparse.ArgumentTypeError("must be greater than 0")
    return value


def non_negative_int(raw: str) -> int:
    try:
        value = int(raw)
    except ValueError as exc:
        raise argparse.ArgumentTypeError("must be an integer") from exc
    if value < 0:
        raise argparse.ArgumentTypeError("must be >= 0")
    return value


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=(
            "Read-only detector for recent open GitHub issues missing a "
            "cozyting-triage[bot] comment."
        )
    )
    parser.add_argument(
        "--days",
        type=positive_int,
        default=DEFAULT_DAYS,
        help=f"Look back N days for newly opened issues (default: {DEFAULT_DAYS}).",
    )
    parser.add_argument(
        "--cooldown-seconds",
        type=non_negative_int,
        default=None,
        help=(
            "Do not re-report the same issue within this many seconds "
            f"(default: {DEFAULT_COOLDOWN_SECONDS}, or TRIAGE_SWEEP_COOLDOWN_SECONDS)."
        ),
    )
    parser.add_argument(
        "--state-db",
        default="",
        help=(
            "Override cooldown SQLite path (default: "
            "~/.config/cozyting/webhook-router/state/triage_sweep.db)."
        ),
    )
    parser.add_argument(
        "--no-record-cooldown",
        action="store_true",
        help=(
            "Check cooldown read-only without recording newly reported issues "
            "(recommended for Orca --precheck so the woken agent still receives them)."
        ),
    )
    parser.add_argument(
        "--ignore-author",
        action="append",
        default=[],
        help=(
            "Additional GitHub login(s) to ignore (repeatable or comma-separated; "
            "case-insensitive). Repository owner from GITHUB_REPO is ignored by "
            "default; also supports TRIAGE_SWEEP_IGNORE_AUTHORS."
        ),
    )
    parser.add_argument(
        "--exit-if-empty",
        action="store_true",
        help=(
            f"Exit {EXIT_EMPTY} when missed is empty (still prints JSON); "
            f"exit {EXIT_OK} when at least one missed issue is found."
        ),
    )
    return parser


def run_cli(
    argv: list[str] | None = None,
    *,
    now: datetime | None = None,
) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    logger = make_logger()

    try:
        cfg = build_sweep_config(state_db_override=args.state_db)
        cooldown_seconds = (
            cfg.default_cooldown_seconds
            if args.cooldown_seconds is None
            else args.cooldown_seconds
        )
        current_time = (now or datetime.now(timezone.utc)).astimezone(timezone.utc)
        since_iso = (current_time - timedelta(days=args.days)).strftime(
            "%Y-%m-%dT%H:%M:%SZ"
        )
        ignored_authors = cfg.ignored_authors | parse_author_list(args.ignore_author)

        issues = fetch_open_issues_via_gh(cfg, since_iso, logger)
        store = SweepCooldownStore(cfg.sweep_db)
        missed = find_missed_issues(
            issues,
            fetch_comments=lambda issue_num: fetch_issue_comments_via_gh(
                cfg, issue_num, logger
            ),
            cooldown_store=store,
            days=args.days,
            cooldown_seconds=cooldown_seconds,
            record_cooldown=not args.no_record_cooldown,
            ignored_authors=ignored_authors,
            now=current_time,
        )
    except (SweepApiError, sqlite3.Error, OSError) as exc:
        if isinstance(exc, SweepApiError):
            logger.error("Triage sweep failed: %s", exc)
        else:
            logger.error("Triage sweep failed (%s)", type(exc).__name__)
        return EXIT_ERROR

    print(json.dumps({"missed": missed}, ensure_ascii=False))
    if args.exit_if_empty and not missed:
        return EXIT_EMPTY
    return EXIT_OK


def main() -> None:
    raise SystemExit(run_cli())


if __name__ == "__main__":
    main()
