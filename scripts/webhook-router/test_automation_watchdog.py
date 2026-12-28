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
    TEST_AUTOMATION_ID = "00000000-0000-4000-8000-000000000001"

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
                    _make_run("run-10", 10, "skipped_precheck", error="Precheck exited with code 10."),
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
            self.assertEqual(summary["alerted"], 2)
            self.assertEqual(
                [r["id"] for r in summary["failed_runs"]],
                ["run-12", "run-13"],
            )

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

            # Verify seen-file permissions (0600) and contents
            self.assertEqual(stat.S_IMODE(os.stat(seen_path).st_mode), 0o600)
            saved = json.loads(seen_path.read_text(encoding="utf-8"))
            self.assertEqual(saved["seen_ids"], ["run-12", "run-13"])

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

    def test_does_not_record_seen_when_bot_post_fails(self) -> None:
        runs_payload = {
            "ok": True,
            "result": {"runs": [_make_run("run-20", 20, "dispatch_failed")]},
        }

        def failing_post(cmd, **_kwargs):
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
            self.assertFalse(seen_path.exists())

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
            self.assertEqual(saved["seen_ids"], ["run-10", "run-11"])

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
