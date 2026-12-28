#!/usr/bin/env python3
"""Offline unit tests for scripts/webhook-router/triage-sweep.py (pure stdlib)."""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
import importlib.util
import io
import json
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

SCRIPT_DIR = Path(__file__).resolve().parent
SWEEP_PATH = SCRIPT_DIR / "triage-sweep.py"


def _load_triage_sweep_module():
    spec = importlib.util.spec_from_file_location("triage_sweep", SWEEP_PATH)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.modules["triage_sweep"] = module
    spec.loader.exec_module(module)
    return module


triage_sweep = _load_triage_sweep_module()


def _make_issue(
    number: int,
    *,
    title: str = "Sample bug report",
    author: str = "some-user",
    created_at: str = "2026-12-27T10:00:00Z",
    state: str = "open",
    comments: int = 0,
    is_pr: bool = False,
) -> dict[str, object]:
    issue: dict[str, object] = {
        "number": number,
        "title": title,
        "state": state,
        "created_at": created_at,
        "comments": comments,
        "user": {"login": author},
    }
    if is_pr:
        issue["pull_request"] = {
            "url": f"https://api.github.com/repos/JasirVoriya/cozyting/pulls/{number}"
        }
    return issue


class FilteringLogicTests(unittest.TestCase):
    NOW = datetime(2026, 12, 28, 1, 0, 0, tzinfo=timezone.utc)

    def test_includes_untriaged_user_and_feedback_bot_issues(self) -> None:
        issues = [
            _make_issue(166, title="Feedback bug", author="cozyting-feedback[bot]"),
            _make_issue(168, title="Human bug", author="community-user"),
        ]
        fetched: list[int] = []
        with tempfile.TemporaryDirectory() as tmpdir:
            store = triage_sweep.SweepCooldownStore(Path(tmpdir) / "sweep.db")
            missed = triage_sweep.find_missed_issues(
                issues,
                fetch_comments=lambda n: fetched.append(n) or [],
                cooldown_store=store,
                days=7,
                now=self.NOW,
            )

        self.assertEqual(fetched, [])
        self.assertEqual(
            missed,
            [
                {
                    "number": 166,
                    "title": "Feedback bug",
                    "created_at": "2026-12-27T10:00:00Z",
                    "author": "cozyting-feedback[bot]",
                },
                {
                    "number": 168,
                    "title": "Human bug",
                    "created_at": "2026-12-27T10:00:00Z",
                    "author": "community-user",
                },
            ],
        )

    def test_excludes_prs_closed_old_and_owned_bots(self) -> None:
        issues = [
            _make_issue(101, is_pr=True),
            _make_issue(102, state="closed"),
            _make_issue(103, created_at="2026-12-20T23:59:59Z"),  # > 7 days old
            _make_issue(104, author="cozyting-triage[bot]"),
            _make_issue(105, author="CozyTing-Developer[bot]"),
            _make_issue(106, author="cozyting-reviewer[bot]"),
            _make_issue(107, author="cozyting-ops[bot]"),
            _make_issue(108, author="github-actions[bot]"),
            _make_issue(109, author="dependabot[bot]"),
            _make_issue(110, created_at="2026-12-21T01:00:00Z", author="real-user"),  # exact cutoff
        ]
        with tempfile.TemporaryDirectory() as tmpdir:
            store = triage_sweep.SweepCooldownStore(Path(tmpdir) / "sweep.db")
            missed = triage_sweep.find_missed_issues(
                issues,
                fetch_comments=lambda _n: [],
                cooldown_store=store,
                days=7,
                now=self.NOW,
            )

        self.assertEqual([item["number"] for item in missed], [110])

    def test_checks_comments_and_excludes_issues_with_triage_bot_comment(self) -> None:
        issues = [
            _make_issue(201, comments=2, author="cozyting-feedback[bot]"),
            _make_issue(202, comments=1, author="alice"),
            _make_issue(203, comments=0, author="bob"),
            _make_issue(204, comments=1, author="carol"),
            _make_issue(203, comments=0, author="bob"),  # duplicate across pages
        ]
        comments_by_issue = {
            201: [
                {"user": {"login": "alice"}},
                {"user": {"login": "cozyting-triage[bot]"}},
            ],
            202: [
                {"user": {"login": "alice"}},
            ],
            204: [
                {"user": {"login": "app/cozyting-triage"}},
            ],
        }
        fetched: list[int] = []

        def fake_fetch(num: int) -> list[dict[str, object]]:
            fetched.append(num)
            return comments_by_issue[num]

        with tempfile.TemporaryDirectory() as tmpdir:
            store = triage_sweep.SweepCooldownStore(Path(tmpdir) / "sweep.db")
            missed = triage_sweep.find_missed_issues(
                issues,
                fetch_comments=fake_fetch,
                cooldown_store=store,
                days=7,
                now=self.NOW,
            )

        self.assertEqual(fetched, [201, 202, 204])
        self.assertEqual([item["number"] for item in missed], [202, 203])

    def test_flatten_paginated_json_handles_slurp_and_flat_lists(self) -> None:
        slurped = json.dumps([[{"number": 1}], [{"number": 2}, {"number": 3}]])
        self.assertEqual(
            triage_sweep.flatten_paginated_json(slurped),
            [{"number": 1}, {"number": 2}, {"number": 3}],
        )
        flat = json.dumps([{"number": 4}])
        self.assertEqual(triage_sweep.flatten_paginated_json(flat), [{"number": 4}])
        self.assertIsNone(triage_sweep.flatten_paginated_json("not json"))
        self.assertIsNone(triage_sweep.flatten_paginated_json('{"not": "list"}'))


class CooldownStoreTests(unittest.TestCase):
    BASE_NOW = datetime(2026, 12, 28, 1, 0, 0, tzinfo=timezone.utc)

    def test_six_hour_cooldown_suppresses_and_expires(self) -> None:
        issues = [_make_issue(301, author="user-a")]
        with tempfile.TemporaryDirectory() as tmpdir:
            db_path = Path(tmpdir) / "triage_sweep.db"
            store = triage_sweep.SweepCooldownStore(db_path)

            first = triage_sweep.find_missed_issues(
                issues,
                fetch_comments=lambda _n: [],
                cooldown_store=store,
                cooldown_seconds=6 * 3600,
                now=self.BASE_NOW,
            )
            self.assertEqual([i["number"] for i in first], [301])

            # Permissions are restricted to owner-only (0600)
            mode = stat.S_IMODE(os.stat(db_path).st_mode)
            self.assertEqual(mode, 0o600)

            # 5h59m later -> still suppressed
            second = triage_sweep.find_missed_issues(
                issues,
                fetch_comments=lambda _n: [],
                cooldown_store=store,
                cooldown_seconds=6 * 3600,
                now=self.BASE_NOW + timedelta(hours=5, minutes=59),
            )
            self.assertEqual(second, [])

            # 6h00m later -> reported again
            third = triage_sweep.find_missed_issues(
                issues,
                fetch_comments=lambda _n: [],
                cooldown_store=store,
                cooldown_seconds=6 * 3600,
                now=self.BASE_NOW + timedelta(hours=6),
            )
            self.assertEqual([i["number"] for i in third], [301])

    def test_no_record_cooldown_reads_without_consuming(self) -> None:
        issues = [_make_issue(401, author="user-b")]
        with tempfile.TemporaryDirectory() as tmpdir:
            db_path = Path(tmpdir) / "triage_sweep.db"
            store = triage_sweep.SweepCooldownStore(db_path)

            # Precheck peek does not create DB or consume cooldown
            peek = triage_sweep.find_missed_issues(
                issues,
                fetch_comments=lambda _n: [],
                cooldown_store=store,
                record_cooldown=False,
                now=self.BASE_NOW,
            )
            self.assertEqual([i["number"] for i in peek], [401])
            self.assertFalse(db_path.exists())

            # Woken agent run receives the same issue and records cooldown
            agent_run = triage_sweep.find_missed_issues(
                issues,
                fetch_comments=lambda _n: [],
                cooldown_store=store,
                record_cooldown=True,
                now=self.BASE_NOW + timedelta(seconds=10),
            )
            self.assertEqual([i["number"] for i in agent_run], [401])

            # Subsequent precheck peek respects the recorded cooldown
            peek_after = triage_sweep.find_missed_issues(
                issues,
                fetch_comments=lambda _n: [],
                cooldown_store=store,
                record_cooldown=False,
                now=self.BASE_NOW + timedelta(minutes=30),
            )
            self.assertEqual(peek_after, [])


class CliAndGhWrapperTests(unittest.TestCase):
    NOW = datetime(2026, 12, 28, 1, 0, 0, tzinfo=timezone.utc)

    def test_cli_exit_codes_json_schema_and_readonly_triage_gh_calls(self) -> None:
        calls: list[tuple[str, list[str]]] = []

        def fake_run_gh_as_role(_cfg, role: str, gh_args: list[str], timeout: int = 60):
            calls.append((role, list(gh_args)))
            if "/comments" in gh_args[1]:
                return subprocess.CompletedProcess(
                    args=gh_args,
                    returncode=0,
                    stdout=json.dumps([[{"user": {"login": "reporter"}}]]),
                    stderr="",
                )
            return subprocess.CompletedProcess(
                args=gh_args,
                returncode=0,
                stdout=json.dumps(
                    [
                        [
                            _make_issue(
                                501,
                                title="Missing triage",
                                author="cozyting-feedback[bot]",
                                comments=1,
                            )
                        ]
                    ]
                ),
                stderr="",
            )

        with tempfile.TemporaryDirectory() as tmpdir:
            db_path = Path(tmpdir) / "sweep.db"

            # 1) Precheck with --exit-if-empty --no-record-cooldown -> rc=0, missed=[501]
            buf = io.StringIO()
            with (
                mock.patch.object(triage_sweep.common, "run_gh_as_role", side_effect=fake_run_gh_as_role),
                mock.patch("sys.stdout", buf),
            ):
                rc = triage_sweep.run_cli(
                    [
                        "--days",
                        "7",
                        "--state-db",
                        str(db_path),
                        "--exit-if-empty",
                        "--no-record-cooldown",
                    ],
                    now=self.NOW,
                )
            self.assertEqual(rc, triage_sweep.EXIT_OK)
            data = json.loads(buf.getvalue())
            self.assertEqual(list(data.keys()), ["missed"])
            self.assertEqual(len(data["missed"]), 1)
            self.assertEqual(
                set(data["missed"][0].keys()),
                {"number", "title", "created_at", "author"},
            )
            self.assertEqual(data["missed"][0]["number"], 501)

            # Verify strictly read-only triage role calls
            self.assertEqual(len(calls), 2)
            for role, gh_args in calls:
                self.assertEqual(role, "triage")
                self.assertEqual(gh_args[0], "api")
                self.assertNotIn("-X", gh_args)
                self.assertNotIn("--method", gh_args)

            # 2) Normal run records cooldown and exits 0
            buf2 = io.StringIO()
            with (
                mock.patch.object(triage_sweep.common, "run_gh_as_role", side_effect=fake_run_gh_as_role),
                mock.patch("sys.stdout", buf2),
            ):
                rc2 = triage_sweep.run_cli(
                    ["--days", "7", "--state-db", str(db_path)],
                    now=self.NOW + timedelta(seconds=5),
                )
            self.assertEqual(rc2, triage_sweep.EXIT_OK)
            self.assertEqual(len(json.loads(buf2.getvalue())["missed"]), 1)

            # 3) Default mode when empty still exits 0
            buf3 = io.StringIO()
            with (
                mock.patch.object(triage_sweep.common, "run_gh_as_role", side_effect=fake_run_gh_as_role),
                mock.patch("sys.stdout", buf3),
            ):
                rc3 = triage_sweep.run_cli(
                    ["--days", "7", "--state-db", str(db_path)],
                    now=self.NOW + timedelta(minutes=10),
                )
            self.assertEqual(rc3, triage_sweep.EXIT_OK)
            self.assertEqual(json.loads(buf3.getvalue()), {"missed": []})

            # 4) --exit-if-empty when empty exits 10 (precheck skip)
            buf4 = io.StringIO()
            with (
                mock.patch.object(triage_sweep.common, "run_gh_as_role", side_effect=fake_run_gh_as_role),
                mock.patch("sys.stdout", buf4),
            ):
                rc4 = triage_sweep.run_cli(
                    [
                        "--days",
                        "7",
                        "--state-db",
                        str(db_path),
                        "--exit-if-empty",
                        "--no-record-cooldown",
                    ],
                    now=self.NOW + timedelta(minutes=15),
                )
            self.assertEqual(rc4, triage_sweep.EXIT_EMPTY)
            self.assertEqual(json.loads(buf4.getvalue()), {"missed": []})

    def test_cli_returns_error_on_gh_failure_without_touching_cooldown(self) -> None:
        def failing_gh(_cfg, _role: str, gh_args: list[str], timeout: int = 60):
            return subprocess.CompletedProcess(
                args=gh_args, returncode=1, stdout="", stderr="simulated auth error"
            )

        with tempfile.TemporaryDirectory() as tmpdir:
            db_path = Path(tmpdir) / "sweep.db"
            buf = io.StringIO()
            with (
                mock.patch.object(triage_sweep.common, "run_gh_as_role", side_effect=failing_gh),
                mock.patch("sys.stdout", buf),
                self.assertLogs("cozyting.triage_sweep", level="ERROR"),
            ):
                rc = triage_sweep.run_cli(
                    ["--state-db", str(db_path), "--exit-if-empty"],
                    now=self.NOW,
                )
            self.assertEqual(rc, triage_sweep.EXIT_ERROR)
            self.assertEqual(buf.getvalue(), "")
            self.assertFalse(db_path.exists())

    def test_cli_fails_closed_when_comment_fetch_fails(self) -> None:
        def failing_comments_gh(_cfg, _role: str, gh_args: list[str], timeout: int = 60):
            if "/comments" in gh_args[1]:
                return subprocess.CompletedProcess(
                    args=gh_args, returncode=1, stdout="", stderr="rate limit"
                )
            return subprocess.CompletedProcess(
                args=gh_args,
                returncode=0,
                stdout=json.dumps([[_make_issue(601, comments=2, author="reporter")]]),
                stderr="",
            )

        with tempfile.TemporaryDirectory() as tmpdir:
            db_path = Path(tmpdir) / "sweep.db"
            buf = io.StringIO()
            with (
                mock.patch.object(
                    triage_sweep.common,
                    "run_gh_as_role",
                    side_effect=failing_comments_gh,
                ),
                mock.patch("sys.stdout", buf),
                self.assertLogs("cozyting.triage_sweep", level="ERROR"),
            ):
                rc = triage_sweep.run_cli(
                    ["--state-db", str(db_path), "--exit-if-empty"],
                    now=self.NOW,
                )
            self.assertEqual(rc, triage_sweep.EXIT_ERROR)
            self.assertEqual(buf.getvalue(), "")
            self.assertFalse(db_path.exists())

    def test_invalid_days_argument_rejected(self) -> None:
        with mock.patch("sys.stderr", io.StringIO()):
            with self.assertRaises(SystemExit) as ctx:
                triage_sweep.build_parser().parse_args(["--days", "0"])
        self.assertEqual(ctx.exception.code, 2)


if __name__ == "__main__":
    unittest.main()
