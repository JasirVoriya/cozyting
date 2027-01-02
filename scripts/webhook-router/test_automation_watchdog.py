#!/usr/bin/env python3
"""Offline unit tests for scripts/webhook-router/automation-watchdog.py."""

from __future__ import annotations

from datetime import datetime, timezone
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
WATCHDOG_PATH = SCRIPT_DIR / "automation-watchdog.py"

OWNER_DM_UNBOUND_JSON = json.dumps(
    {
        "id": "00000000-0000-4000-8000-000000000099",
        "ok": False,
        "error": {
            "code": "invalid_argument",
            "message": (
                "No paired Feishu, Telegram or iMessage owner DM is connected "
                "for this bot on this host."
            ),
        },
    }
)


def _load_watchdog_module():
    spec = importlib.util.spec_from_file_location("automation_watchdog", WATCHDOG_PATH)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.modules["automation_watchdog"] = module
    spec.loader.exec_module(module)
    return module


watchdog = _load_watchdog_module()


def _make_run(
    run_id: str,
    run_number: int,
    status: str = "dispatch_failed",
    *,
    error: str | None = "The agent hit its usage limit.",
    created_at_ms: int = 1798290001000,
    subject: str | None = "issue-167",
) -> dict[str, object]:
    run: dict[str, object] = {
        "id": run_id,
        "runNumber": run_number,
        "status": status,
        "error": error,
        "createdAt": created_at_ms,
    }
    if subject is not None:
        run["event"] = {"subject": subject}
    return run


class WatchdogUnitTests(unittest.TestCase):
    NOW = datetime(2026, 12, 28, 1, 0, 0, tzinfo=timezone.utc)
    TEST_AUTOMATION_ID = "auto_test_1"
    TEST_AUTOMATION_ID_2 = "auto_test_2"
    TEST_AUTOMATION_ID_3 = "auto_test_3"

    def setUp(self) -> None:
        super().setUp()
        self._env_tmpdir = tempfile.TemporaryDirectory()
        self.addCleanup(self._env_tmpdir.cleanup)
        isolated_env = {
            k: v
            for k, v in os.environ.items()
            if not k.startswith(("ORCA_", "COZYTING_"))
        }
        isolated_env["COZYTING_WEBHOOK_ENV"] = str(
            Path(self._env_tmpdir.name) / "nonexistent-webhook.env"
        )
        env_patcher = mock.patch.dict(os.environ, isolated_env, clear=True)
        env_patcher.start()
        self.addCleanup(env_patcher.stop)

    def test_alerts_unseen_failures_and_records_seen_file_0600(self) -> None:
        runs_payload = {
            "ok": True,
            "result": {
                "runs": [
                    _make_run("run-13", 13, "dispatch_failed", subject="issue-167"),
                    _make_run("run-12", 12, "failed", error="Timeout", subject="issue-166"),
                    _make_run("run-11", 11, "completed", error=None, subject="pr-165"),
                    _make_run(
                        "run-10",
                        10,
                        "skipped_precheck",
                        error="Precheck exited with code 10.",
                    ),
                ]
            },
        }
        invocations: list[tuple[list[str], str | None, bool]] = []

        def fake_run(cmd, **kwargs):
            invocations.append((list(cmd), kwargs.get("input"), kwargs.get("shell")))
            if cmd[1:3] == ["automations", "runs"]:
                return subprocess.CompletedProcess(
                    args=cmd, returncode=0, stdout=json.dumps(runs_payload), stderr=""
                )
            if cmd[1:3] == ["bot", "post"]:
                return subprocess.CompletedProcess(
                    args=cmd, returncode=0, stdout=json.dumps({"ok": True}), stderr=""
                )
            raise AssertionError(f"Unexpected command: {cmd}")

        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            buf = io.StringIO()
            with (
                mock.patch.dict(os.environ, {"ORCA_CLI_COMMAND": "orca-custom"}, clear=False),
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                mock.patch("sys.stdout", buf),
            ):
                rc = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--bot",
                        "cozyting-bot",
                        "--seen-file",
                        str(seen_path),
                    ],
                    now=self.NOW,
                )

            self.assertEqual(rc, watchdog.EXIT_OK)
            summary = json.loads(buf.getvalue())
            self.assertEqual(summary["alert_mode"], "auto")
            self.assertEqual(summary["alerted"], 2)
            self.assertEqual(
                [r["id"] for r in summary["failed_runs"]],
                ["run-12", "run-13"],
            )
            self.assertEqual(summary["results"][0]["channel"], "owner-dm")

            # Verify exact CLI commands and shell=False
            self.assertEqual(len(invocations), 2)
            runs_cmd, runs_input, runs_shell = invocations[0]
            self.assertEqual(
                runs_cmd,
                [
                    "orca-custom",
                    "automations",
                    "runs",
                    "--id",
                    self.TEST_AUTOMATION_ID,
                    "--limit",
                    "20",
                    "--json",
                ],
            )
            self.assertIsNone(runs_input)
            self.assertIs(runs_shell, False)

            post_cmd, post_input, post_shell = invocations[1]
            self.assertEqual(
                post_cmd,
                [
                    "orca-custom",
                    "bot",
                    "post",
                    "--to",
                    "owner",
                    "--bot",
                    "cozyting-bot",
                    "--text-file",
                    "-",
                    "--json",
                ],
            )
            self.assertIs(post_shell, False)
            assert post_input is not None
            self.assertIn("Run #12 (failed)", post_input)
            self.assertIn("subject: issue-166", post_input)
            self.assertIn("error: Timeout", post_input)
            self.assertIn("Run #13 (dispatch_failed)", post_input)
            self.assertIn("subject: issue-167", post_input)
            self.assertIn("The agent hit its usage limit.", post_input)
            self.assertIn("UTC", post_input)

            # Verify seen-file permissions (0600) and scoped contents
            self.assertEqual(stat.S_IMODE(os.stat(seen_path).st_mode), 0o600)
            saved = json.loads(seen_path.read_text(encoding="utf-8"))
            self.assertEqual(
                saved["seen_by_automation"][self.TEST_AUTOMATION_ID],
                ["run-12", "run-13"],
            )

            # Second run with same payloads must not post again
            invocations.clear()
            buf2 = io.StringIO()
            with (
                mock.patch.dict(os.environ, {"ORCA_CLI_COMMAND": "orca-custom"}, clear=False),
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                mock.patch("sys.stdout", buf2),
            ):
                rc2 = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--seen-file",
                        str(seen_path),
                    ],
                    now=self.NOW,
                )
            self.assertEqual(rc2, watchdog.EXIT_OK)
            self.assertEqual(json.loads(buf2.getvalue())["alerted"], 0)
            self.assertEqual(len(invocations), 1)  # only runs query, no post

    def test_auto_mode_falls_back_to_orca_mail_when_owner_dm_unbound(self) -> None:
        runs_payload = {
            "ok": True,
            "result": {"runs": [_make_run("run-30", 30, "dispatch_failed", subject="issue-190")]},
        }
        invocations: list[tuple[list[str], str | None, bool]] = []

        def fake_run(cmd, **kwargs):
            invocations.append((list(cmd), kwargs.get("input"), kwargs.get("shell")))
            if cmd[1:3] == ["automations", "runs"]:
                return subprocess.CompletedProcess(
                    args=cmd, returncode=0, stdout=json.dumps(runs_payload), stderr=""
                )
            if cmd[1:3] == ["bot", "post"]:
                return subprocess.CompletedProcess(
                    args=cmd, returncode=1, stdout=OWNER_DM_UNBOUND_JSON, stderr=""
                )
            if cmd[1:3] == ["orchestration", "send"]:
                return subprocess.CompletedProcess(
                    args=cmd,
                    returncode=0,
                    stdout=json.dumps(
                        {
                            "ok": True,
                            "result": {
                                "messageId": "msg_test_1",
                                "next": "cozyting-bot has this as information; nothing comes back.",
                            },
                        }
                    ),
                    stderr="",
                )
            raise AssertionError(f"Unexpected command: {cmd}")

        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            buf = io.StringIO()
            with (
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                mock.patch("sys.stdout", buf),
                self.assertLogs("cozyting.automation_watchdog", level="WARNING") as logs,
            ):
                rc = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--bot",
                        "cozyting-bot",
                        "--seen-file",
                        str(seen_path),
                    ],
                    now=self.NOW,
                )

            self.assertEqual(rc, watchdog.EXIT_OK)
            self.assertTrue(any("falling back" in line.lower() for line in logs.output))
            summary = json.loads(buf.getvalue())
            self.assertEqual(summary["alerted"], 1)
            self.assertEqual(summary["results"][0]["channel"], "orca-mail")

            # Verify fallback command structure and shell=False
            self.assertEqual(len(invocations), 3)
            mail_cmd, mail_input, mail_shell = invocations[2]
            self.assertEqual(
                mail_cmd,
                [
                    "orca",
                    "orchestration",
                    "send",
                    "--to",
                    "bot:cozyting-bot",
                    "--type",
                    "status",
                    "--from",
                    "watchdog",
                    "--subject",
                    f"[CozyTing Automation Watchdog] 1 failed run(s) ({self.TEST_AUTOMATION_ID})",
                    "--body-file",
                    "-",
                    "--json",
                ],
            )
            self.assertIs(mail_shell, False)
            assert mail_input is not None
            self.assertIn("Run #30 (dispatch_failed)", mail_input)
            self.assertIn(self.TEST_AUTOMATION_ID, mail_input)

            # Verify seen-file persisted with 0600 permissions
            self.assertEqual(stat.S_IMODE(os.stat(seen_path).st_mode), 0o600)
            saved = json.loads(seen_path.read_text(encoding="utf-8"))
            self.assertEqual(
                saved["seen_by_automation"][self.TEST_AUTOMATION_ID],
                ["run-30"],
            )

            # Re-run must not re-alert
            invocations.clear()
            buf2 = io.StringIO()
            with (
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                mock.patch("sys.stdout", buf2),
            ):
                rc2 = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--seen-file",
                        str(seen_path),
                    ],
                    now=self.NOW,
                )
            self.assertEqual(rc2, watchdog.EXIT_OK)
            self.assertEqual(json.loads(buf2.getvalue())["alerted"], 0)
            self.assertEqual(len(invocations), 1)

    def test_auto_mode_both_primary_and_fallback_fail_is_fail_closed(self) -> None:
        runs_payload = {
            "ok": True,
            "result": {"runs": [_make_run("run-31", 31, "dispatch_failed")]},
        }
        called: list[list[str]] = []

        def fake_run(cmd, **_kwargs):
            called.append(list(cmd))
            if cmd[1:3] == ["automations", "runs"]:
                return subprocess.CompletedProcess(
                    args=cmd, returncode=0, stdout=json.dumps(runs_payload), stderr=""
                )
            if cmd[1:3] == ["bot", "post"]:
                return subprocess.CompletedProcess(
                    args=cmd, returncode=1, stdout=OWNER_DM_UNBOUND_JSON, stderr=""
                )
            if cmd[1:3] == ["orchestration", "send"]:
                return subprocess.CompletedProcess(
                    args=cmd,
                    returncode=1,
                    stdout=json.dumps({"ok": False, "error": {"code": "runtime_error"}}),
                    stderr="runtime error",
                )
            raise AssertionError(f"Unexpected command: {cmd}")

        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            with (
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                self.assertLogs("cozyting.automation_watchdog", level="WARNING"),
            ):
                rc = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--seen-file",
                        str(seen_path),
                    ],
                    now=self.NOW,
                )

            self.assertEqual(rc, watchdog.EXIT_ERROR)
            self.assertEqual(len(called), 3)
            self.assertFalse(seen_path.exists())

    def test_does_not_record_seen_when_bot_post_fails(self) -> None:
        runs_payload = {
            "ok": True,
            "result": {"runs": [_make_run("run-20", 20, "dispatch_failed")]},
        }
        called: list[list[str]] = []

        def failing_post(cmd, **_kwargs):
            called.append(list(cmd))
            if cmd[1:3] == ["automations", "runs"]:
                return subprocess.CompletedProcess(
                    args=cmd, returncode=0, stdout=json.dumps(runs_payload), stderr=""
                )
            return subprocess.CompletedProcess(
                args=cmd, returncode=1, stdout="", stderr="runtime unavailable"
            )

        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            with (
                mock.patch.object(watchdog.subprocess, "run", side_effect=failing_post),
                self.assertLogs("cozyting.automation_watchdog", level="ERROR"),
            ):
                rc = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--seen-file",
                        str(seen_path),
                    ],
                    now=self.NOW,
                )
            self.assertEqual(rc, watchdog.EXIT_ERROR)
            # Non-unbound failure must not fall back to orchestration send
            self.assertEqual(len(called), 2)
            self.assertFalse(seen_path.exists())

    def test_auto_mode_does_not_fallback_on_nonexistent_bot_error(self) -> None:
        runs_payload = {
            "ok": True,
            "result": {"runs": [_make_run("run-21", 21, "dispatch_failed")]},
        }
        called: list[list[str]] = []

        def fake_run(cmd, **_kwargs):
            called.append(list(cmd))
            if cmd[1:3] == ["automations", "runs"]:
                return subprocess.CompletedProcess(
                    args=cmd, returncode=0, stdout=json.dumps(runs_payload), stderr=""
                )
            return subprocess.CompletedProcess(
                args=cmd,
                returncode=1,
                stdout=json.dumps(
                    {
                        "id": "local",
                        "ok": False,
                        "error": {
                            "code": "invalid_argument",
                            "message": "No bot named nonexistent-bot",
                        },
                    }
                ),
                stderr="",
            )

        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            with (
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                self.assertLogs("cozyting.automation_watchdog", level="ERROR"),
            ):
                rc = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--bot",
                        "nonexistent-bot",
                        "--seen-file",
                        str(seen_path),
                    ],
                    now=self.NOW,
                )
            self.assertEqual(rc, watchdog.EXIT_ERROR)
            self.assertEqual(len(called), 2)
            self.assertFalse(seen_path.exists())

    def test_explicit_owner_dm_mode_does_not_fallback_when_unbound(self) -> None:
        runs_payload = {
            "ok": True,
            "result": {"runs": [_make_run("run-40", 40, "dispatch_failed")]},
        }
        called: list[list[str]] = []

        def fake_run(cmd, **_kwargs):
            called.append(list(cmd))
            if cmd[1:3] == ["automations", "runs"]:
                return subprocess.CompletedProcess(
                    args=cmd, returncode=0, stdout=json.dumps(runs_payload), stderr=""
                )
            if cmd[1:3] == ["bot", "post"]:
                return subprocess.CompletedProcess(
                    args=cmd, returncode=1, stdout=OWNER_DM_UNBOUND_JSON, stderr=""
                )
            raise AssertionError(f"Should not invoke fallback in owner-dm mode: {cmd}")

        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            with (
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                self.assertLogs("cozyting.automation_watchdog", level="ERROR"),
            ):
                rc = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--alert-mode",
                        "owner-dm",
                        "--seen-file",
                        str(seen_path),
                    ],
                    now=self.NOW,
                )
            self.assertEqual(rc, watchdog.EXIT_ERROR)
            self.assertEqual(len(called), 2)
            self.assertFalse(seen_path.exists())

    def test_explicit_orca_mail_mode_via_cli_and_env_and_session_var(self) -> None:
        runs_payload = {
            "ok": True,
            "result": {"runs": [_make_run("run-50", 50, "failed", error="Crash")]},
        }
        called: list[list[str]] = []

        def fake_run(cmd, **_kwargs):
            called.append(list(cmd))
            if cmd[1:3] == ["automations", "runs"]:
                return subprocess.CompletedProcess(
                    args=cmd, returncode=0, stdout=json.dumps(runs_payload), stderr=""
                )
            if cmd[1:3] == ["orchestration", "send"]:
                return subprocess.CompletedProcess(
                    args=cmd,
                    returncode=0,
                    stdout=json.dumps({"ok": True, "result": {"messageId": "msg_50"}}),
                    stderr="",
                )
            raise AssertionError(f"Should not invoke bot post in orca-mail mode: {cmd}")

        # 1. Explicit CLI --alert-mode orca-mail in headless env -> passes --from watchdog
        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            buf = io.StringIO()
            with (
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                mock.patch("sys.stdout", buf),
            ):
                rc = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--alert-mode",
                        "orca-mail",
                        "--seen-file",
                        str(seen_path),
                    ],
                    now=self.NOW,
                )
            self.assertEqual(rc, watchdog.EXIT_OK)
            self.assertEqual(len(called), 2)
            self.assertIn("--from", called[1])
            self.assertEqual(json.loads(buf.getvalue())["alert_mode"], "orca-mail")

        # 2. Via env var ORCA_WATCHDOG_ALERT_MODE=orca-mail inside an Orca session -> omits --from
        called.clear()
        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen2.json"
            buf2 = io.StringIO()
            with (
                mock.patch.dict(
                    os.environ,
                    {
                        "ORCA_WATCHDOG_ALERT_MODE": "orca-mail",
                        "ORCA_AGENT_SESSION_ID": "test-session-id",
                    },
                    clear=False,
                ),
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                mock.patch("sys.stdout", buf2),
            ):
                rc2 = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--seen-file",
                        str(seen_path),
                    ],
                    now=self.NOW,
                )
            self.assertEqual(rc2, watchdog.EXIT_OK)
            self.assertEqual(len(called), 2)
            self.assertNotIn("--from", called[1])

    def test_invalid_alert_mode_env_fails_closed(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            with (
                mock.patch.dict(
                    os.environ,
                    {"ORCA_WATCHDOG_ALERT_MODE": "invalid-channel"},
                    clear=False,
                ),
                self.assertLogs("cozyting.automation_watchdog", level="ERROR"),
            ):
                rc = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--seen-file",
                        str(seen_path),
                    ]
                )
            self.assertEqual(rc, watchdog.EXIT_ERROR)

    def test_multi_automation_id_parsing_env_and_cli_precedence(self) -> None:
        # Comma-separated env var trims whitespace, skips empty tokens, dedupes preserving order
        with mock.patch.dict(
            os.environ,
            {
                "ORCA_WATCHDOG_AUTOMATION_IDS": " auto_test_1 , , auto_test_2, auto_test_1 , auto_test_3 ",
                "ORCA_WATCHDOG_AUTOMATION_ID": "auto_legacy",
            },
            clear=False,
        ):
            self.assertEqual(
                watchdog.resolve_automation_ids(None),
                ["auto_test_1", "auto_test_2", "auto_test_3"],
            )
            # CLI --automation-id overrides env vars and supports repeatable + comma-separated
            self.assertEqual(
                watchdog.resolve_automation_ids(
                    [" auto_cli_1 , auto_cli_2 ", "auto_cli_2", "auto_cli_3"]
                ),
                ["auto_cli_1", "auto_cli_2", "auto_cli_3"],
            )

        # Backward-compat single ORCA_WATCHDOG_AUTOMATION_ID when plural env is empty
        with mock.patch.dict(
            os.environ,
            {
                "ORCA_WATCHDOG_AUTOMATION_IDS": " , ",
                "ORCA_WATCHDOG_AUTOMATION_ID": "auto_legacy",
            },
            clear=False,
        ):
            self.assertEqual(watchdog.resolve_automation_ids(None), ["auto_legacy"])

    def test_multi_automation_alerts_collision_free_and_legacy_seen_compat(self) -> None:
        # Both automations have a failure with identical run id "shared-run-1"
        # plus a legacy pre-existing seen run id "legacy-run-0".
        runs_by_auto = {
            self.TEST_AUTOMATION_ID: [
                _make_run("legacy-run-0", 1, "dispatch_failed", subject="old"),
                _make_run("shared-run-1", 2, "dispatch_failed", subject="auto1-fail"),
            ],
            self.TEST_AUTOMATION_ID_2: [
                _make_run("shared-run-1", 1, "failed", error="Timeout", subject="auto2-fail"),
            ],
        }
        sent_subjects: list[str] = []

        def fake_run(cmd, **_kwargs):
            if cmd[1:3] == ["automations", "runs"]:
                auto_id = cmd[cmd.index("--id") + 1]
                return subprocess.CompletedProcess(
                    args=cmd,
                    returncode=0,
                    stdout=json.dumps({"ok": True, "result": {"runs": runs_by_auto[auto_id]}}),
                    stderr="",
                )
            if cmd[1:3] == ["orchestration", "send"]:
                sent_subjects.append(cmd[cmd.index("--subject") + 1])
                return subprocess.CompletedProcess(
                    args=cmd,
                    returncode=0,
                    stdout=json.dumps({"ok": True, "result": {"messageId": "msg_ok"}}),
                    stderr="",
                )
            raise AssertionError(f"Unexpected command: {cmd}")

        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            # Pre-seed legacy single-list seen-file format
            seen_path.write_text(
                json.dumps({"seen_ids": ["legacy-run-0"], "updated_at": "2026-12-01T00:00:00Z"}),
                encoding="utf-8",
            )
            buf = io.StringIO()
            with (
                mock.patch.dict(
                    os.environ,
                    {
                        "ORCA_WATCHDOG_AUTOMATION_IDS": (
                            f" {self.TEST_AUTOMATION_ID} , {self.TEST_AUTOMATION_ID_2}, "
                            f"{self.TEST_AUTOMATION_ID} "
                        ),
                        "ORCA_WATCHDOG_ALERT_MODE": "orca-mail",
                    },
                    clear=False,
                ),
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                mock.patch("sys.stdout", buf),
            ):
                rc = watchdog.run_cli(["--seen-file", str(seen_path)], now=self.NOW)

            self.assertEqual(rc, watchdog.EXIT_OK)
            summary = json.loads(buf.getvalue())
            self.assertEqual(summary["alerted"], 2)
            self.assertEqual(len(sent_subjects), 2)
            self.assertIn(self.TEST_AUTOMATION_ID, sent_subjects[0])
            self.assertIn(self.TEST_AUTOMATION_ID_2, sent_subjects[1])

            saved = json.loads(seen_path.read_text(encoding="utf-8"))
            self.assertEqual(saved["seen_ids"], ["legacy-run-0"])
            self.assertEqual(saved["seen_by_automation"][self.TEST_AUTOMATION_ID], ["shared-run-1"])
            self.assertEqual(
                saved["seen_by_automation"][self.TEST_AUTOMATION_ID_2], ["shared-run-1"]
            )

            # Re-run must suppress both automations without re-alerting
            sent_subjects.clear()
            buf2 = io.StringIO()
            with (
                mock.patch.dict(
                    os.environ,
                    {
                        "ORCA_WATCHDOG_AUTOMATION_IDS": (
                            f"{self.TEST_AUTOMATION_ID},{self.TEST_AUTOMATION_ID_2}"
                        ),
                        "ORCA_WATCHDOG_ALERT_MODE": "orca-mail",
                    },
                    clear=False,
                ),
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                mock.patch("sys.stdout", buf2),
            ):
                rc2 = watchdog.run_cli(["--seen-file", str(seen_path)], now=self.NOW)
            self.assertEqual(rc2, watchdog.EXIT_OK)
            self.assertEqual(json.loads(buf2.getvalue())["alerted"], 0)
            self.assertEqual(sent_subjects, [])

    def test_multi_automation_partial_failure_inspects_all_persists_succeeded_and_exits_error(
        self,
    ) -> None:
        inspected: list[str] = []

        def fake_run(cmd, **kwargs):
            if cmd[1:3] == ["automations", "runs"]:
                auto_id = cmd[cmd.index("--id") + 1]
                inspected.append(auto_id)
                if auto_id == self.TEST_AUTOMATION_ID:
                    # Automation 1 fails during fetch
                    return subprocess.CompletedProcess(
                        args=cmd, returncode=1, stdout="", stderr="fetch failed"
                    )
                if auto_id == self.TEST_AUTOMATION_ID_2:
                    return subprocess.CompletedProcess(
                        args=cmd,
                        returncode=0,
                        stdout=json.dumps(
                            {
                                "ok": True,
                                "result": {
                                    "runs": [_make_run("run-ok-2", 2, "dispatch_failed")]
                                },
                            }
                        ),
                        stderr="",
                    )
                if auto_id == self.TEST_AUTOMATION_ID_3:
                    return subprocess.CompletedProcess(
                        args=cmd,
                        returncode=0,
                        stdout=json.dumps(
                            {
                                "ok": True,
                                "result": {
                                    "runs": [_make_run("run-fail-3", 3, "failed")]
                                },
                            }
                        ),
                        stderr="",
                    )
            if cmd[1:3] == ["bot", "post"]:
                return subprocess.CompletedProcess(
                    args=cmd, returncode=1, stdout=OWNER_DM_UNBOUND_JSON, stderr=""
                )
            if cmd[1:3] == ["orchestration", "send"]:
                body = kwargs.get("input") or ""
                if self.TEST_AUTOMATION_ID_2 in body:
                    return subprocess.CompletedProcess(
                        args=cmd,
                        returncode=0,
                        stdout=json.dumps({"ok": True, "result": {"messageId": "msg_2"}}),
                        stderr="",
                    )
                # Automation 3 fallback fails
                return subprocess.CompletedProcess(
                    args=cmd, returncode=1, stdout="", stderr="send failed"
                )
            raise AssertionError(f"Unexpected command: {cmd}")

        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            with (
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                self.assertLogs("cozyting.automation_watchdog", level="WARNING"),
            ):
                rc = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--automation-id",
                        self.TEST_AUTOMATION_ID_2,
                        "--automation-id",
                        self.TEST_AUTOMATION_ID_3,
                        "--seen-file",
                        str(seen_path),
                    ],
                    now=self.NOW,
                )

            # All three automations were inspected
            self.assertEqual(
                inspected,
                [self.TEST_AUTOMATION_ID, self.TEST_AUTOMATION_ID_2, self.TEST_AUTOMATION_ID_3],
            )
            # Overall exit code is non-zero (Fail-Closed)
            self.assertEqual(rc, watchdog.EXIT_ERROR)
            # Succeeded automation 2 was persisted; failed automation 3 was NOT
            self.assertTrue(seen_path.is_file())
            saved = json.loads(seen_path.read_text(encoding="utf-8"))
            self.assertEqual(
                saved["seen_by_automation"],
                {self.TEST_AUTOMATION_ID_2: ["run-ok-2"]},
            )

    def test_seed_records_existing_failures_without_posting(self) -> None:
        runs_payload = {
            "ok": True,
            "result": {
                "runs": [
                    _make_run("run-10", 10, "dispatch_failed"),
                    _make_run("run-11", 11, "dispatch_failed"),
                ]
            },
        }
        called_cmds: list[list[str]] = []

        def fake_run(cmd, **_kwargs):
            called_cmds.append(list(cmd))
            return subprocess.CompletedProcess(
                args=cmd, returncode=0, stdout=json.dumps(runs_payload), stderr=""
            )

        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            buf = io.StringIO()
            with (
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                mock.patch("sys.stdout", buf),
            ):
                rc = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--seen-file",
                        str(seen_path),
                        "--seed",
                    ],
                    now=self.NOW,
                )
            self.assertEqual(rc, watchdog.EXIT_OK)
            data = json.loads(buf.getvalue())
            self.assertEqual(data["seeded"], 2)
            self.assertEqual(data["alerted"], 0)
            self.assertEqual(len(called_cmds), 1)
            self.assertEqual(stat.S_IMODE(os.stat(seen_path).st_mode), 0o600)
            saved = json.loads(seen_path.read_text(encoding="utf-8"))
            self.assertEqual(
                saved["seen_by_automation"][self.TEST_AUTOMATION_ID],
                ["run-10", "run-11"],
            )

    def test_dry_run_multi_automation_does_not_post_or_write_seen(self) -> None:
        called: list[list[str]] = []

        def fake_run(cmd, **_kwargs):
            called.append(list(cmd))
            auto_id = cmd[cmd.index("--id") + 1]
            return subprocess.CompletedProcess(
                args=cmd,
                returncode=0,
                stdout=json.dumps(
                    {
                        "ok": True,
                        "result": {"runs": [_make_run(f"run-{auto_id}", 1, "failed")]},
                    }
                ),
                stderr="",
            )

        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            buf = io.StringIO()
            with (
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                mock.patch("sys.stdout", buf),
            ):
                rc = watchdog.run_cli(
                    [
                        "--automation-id",
                        f"{self.TEST_AUTOMATION_ID},{self.TEST_AUTOMATION_ID_2}",
                        "--seen-file",
                        str(seen_path),
                        "--dry-run",
                    ],
                    now=self.NOW,
                )
            self.assertEqual(rc, watchdog.EXIT_OK)
            self.assertEqual(len(called), 2)
            self.assertFalse(seen_path.exists())
            summary = json.loads(buf.getvalue())
            self.assertTrue(summary["dry_run"])
            self.assertEqual(summary["alerted"], 0)
            self.assertIn(self.TEST_AUTOMATION_ID, summary["message"])
            self.assertIn(self.TEST_AUTOMATION_ID_2, summary["message"])

    def test_defaults_to_orca_cli_when_env_unset_and_errors_without_id(self) -> None:
        seen_cmds: list[list[str]] = []

        def fake_run(cmd, **_kwargs):
            seen_cmds.append(list(cmd))
            return subprocess.CompletedProcess(
                args=cmd,
                returncode=0,
                stdout=json.dumps({"ok": True, "result": {"runs": []}}),
                stderr="",
            )

        with tempfile.TemporaryDirectory() as tmpdir:
            seen_path = Path(tmpdir) / "seen.json"
            buf = io.StringIO()
            with (
                mock.patch.object(watchdog.subprocess, "run", side_effect=fake_run),
                mock.patch("sys.stdout", buf),
            ):
                rc = watchdog.run_cli(
                    [
                        "--automation-id",
                        self.TEST_AUTOMATION_ID,
                        "--seen-file",
                        str(seen_path),
                    ]
                )
            self.assertEqual(rc, watchdog.EXIT_OK)
            self.assertEqual(seen_cmds[0][0], "orca")

            # Missing automation ID fails cleanly
            with self.assertLogs("cozyting.automation_watchdog", level="ERROR"):
                rc_err = watchdog.run_cli(["--seen-file", str(seen_path)])
            self.assertEqual(rc_err, watchdog.EXIT_ERROR)

    def test_systemd_service_omits_private_tmp_and_retains_no_new_privileges(
        self,
    ) -> None:
        service_path = (
            SCRIPT_DIR / "systemd" / "cozyting-automation-watchdog.service"
        )
        content = service_path.read_text(encoding="utf-8")
        active_lines = [
            line.strip()
            for line in content.splitlines()
            if line.strip() and not line.strip().startswith("#")
        ]
        self.assertIn("NoNewPrivileges=true", active_lines)
        self.assertNotIn("PrivateTmp=true", content)
        self.assertFalse(
            any(line.startswith("PrivateTmp=") for line in active_lines),
            f"Unexpected PrivateTmp directive in {service_path}",
        )


if __name__ == "__main__":
    unittest.main()
