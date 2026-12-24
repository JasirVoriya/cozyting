#!/usr/bin/env python3
"""Unit tests for scripts/webhook-router/common.py (pure Python stdlib)."""

from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import common  # noqa: E402


class EvaluateSafetyGateTests(unittest.TestCase):
    def test_safe_paths_pass_gate(self) -> None:
        needs_human, reasons = common.evaluate_safety_gate(
            [
                "core/src/discovery.rs",
                "core/src/rtsp.rs",
                "android/app/src/main/java/com/cozyting/app/ui/HomeScreen.kt",
                "android/app/src/main/res/values/strings.xml",
                "docs/FAQ.md",
                "README.md",
            ]
        )
        self.assertFalse(needs_human)
        self.assertEqual(reasons, [])

    def test_high_risk_prefixes_trigger_gate(self) -> None:
        cases = [
            ".github/workflows/ci.yml",
            "/.github/labeler.yml",
            "core/src/auth/pairing.rs",
            "android/app/src/main/java/com/cozyting/app/capture/AudioCapture.kt",
            "scripts/webhook-router/common.py",
        ]
        for path in cases:
            with self.subTest(path=path):
                needs_human, reasons = common.evaluate_safety_gate([path])
                self.assertTrue(needs_human)
                self.assertEqual(reasons, [f"high_risk_path:{path.lstrip('/')}"])

    def test_dependency_and_manifest_files_trigger_gate(self) -> None:
        cases = [
            "Cargo.toml",
            "Cargo.lock",
            "apple/CozyTingShared/Package.swift",
            "android/app/build.gradle.kts",
            "android/app/src/main/AndroidManifest.xml",
            "infra/cf/package.json",
            "infra/cf/package-lock.json",
            "apple/CozyTingMac/Info.plist",
            "android/app/src/main/res/xml/network_security_config.xml",
        ]
        for path in cases:
            with self.subTest(path=path):
                needs_human, reasons = common.evaluate_safety_gate([path])
                self.assertTrue(needs_human)
                self.assertEqual(reasons, [f"dependency_or_manifest:{path}"])

    def test_credential_and_entitlement_substrings_trigger_gate(self) -> None:
        cases = [
            "apple/CozyTingMac/CozyTingMac.entitlements",
            "android/app/release.keystore",
            "config/MySecret.txt",
            "docs/credential_helper.md",
        ]
        for path in cases:
            with self.subTest(path=path):
                needs_human, reasons = common.evaluate_safety_gate([path])
                self.assertTrue(needs_human)
                self.assertEqual(reasons, [f"credential_or_entitlement:{path}"])

    def test_collects_multiple_reasons(self) -> None:
        needs_human, reasons = common.evaluate_safety_gate(
            [
                "core/src/rtsp.rs",
                ".github/workflows/ci.yml",
                "Cargo.toml",
                "apple/App.entitlements",
            ]
        )
        self.assertTrue(needs_human)
        self.assertEqual(
            reasons,
            [
                "high_risk_path:.github/workflows/ci.yml",
                "dependency_or_manifest:Cargo.toml",
                "credential_or_entitlement:apple/App.entitlements",
            ],
        )


class ValidateTriageHandoffTests(unittest.TestCase):
    @staticmethod
    def _base_payload(**overrides: object) -> dict[str, object]:
        payload: dict[str, object] = {
            "action": "dispatch_developer",
            "issue_number": 42,
            "category": "bug",
            "summary": "Fix mDNS socket timeout handling on retry.",
            "scope_paths": [
                "./core/src/discovery.rs",
                "/docs/COMPATIBILITY.md",
            ],
            "acceptance_criteria": [
                "Timeout recovers without leaking socket handles",
                "Unit tests pass",
            ],
            "touches_dev_forbidden_gate": False,
        }
        payload.update(overrides)
        return payload

    def test_accepts_valid_bug_handoff_and_normalizes_paths(self) -> None:
        ok, result = common.validate_triage_handoff(self._base_payload(), 42)
        self.assertTrue(ok)
        assert isinstance(result, dict)
        self.assertEqual(result["action"], "dispatch_developer")
        self.assertEqual(result["issue_number"], 42)
        self.assertEqual(result["category"], "bug")
        self.assertEqual(
            result["scope_paths"],
            ["core/src/discovery.rs", "docs/COMPATIBILITY.md"],
        )
        self.assertEqual(len(result["acceptance_criteria"]), 2)
        self.assertIs(result["touches_dev_forbidden_gate"], False)

    def test_accepts_valid_product_ux_handoff_with_string_criteria(self) -> None:
        ok, result = common.validate_triage_handoff(
            self._base_payload(
                category="product_ux",
                scope_paths=["android/app/src/main/res/values/strings.xml"],
                acceptance_criteria="Clarify wireless debugging Wi-Fi hint copy.",
            ),
            42,
        )
        self.assertTrue(ok)
        assert isinstance(result, dict)
        self.assertEqual(result["category"], "product_ux")
        self.assertEqual(
            result["acceptance_criteria"],
            ["Clarify wireless debugging Wi-Fi hint copy."],
        )

    def test_rejects_non_object_or_bad_action(self) -> None:
        self.assertEqual(
            common.validate_triage_handoff(["not", "dict"], 42),
            (False, "handoff_not_object"),
        )
        self.assertEqual(
            common.validate_triage_handoff(
                self._base_payload(action="close_issue"), 42
            ),
            (False, "handoff_action_close_issue"),
        )
        self.assertEqual(
            common.validate_triage_handoff(self._base_payload(action=""), 42),
            (False, "handoff_action_empty"),
        )

    def test_rejects_issue_number_type_and_mismatch(self) -> None:
        for bad_num in (True, False, "42", None, 42.0):
            with self.subTest(bad_num=bad_num):
                self.assertEqual(
                    common.validate_triage_handoff(
                        self._base_payload(issue_number=bad_num), 42
                    ),
                    (False, "invalid_issue_number"),
                )
        self.assertEqual(
            common.validate_triage_handoff(
                self._base_payload(issue_number=99), 42
            ),
            (False, "issue_number_mismatch"),
        )

    def test_rejects_unsupported_category_and_forbidden_gate_flag(self) -> None:
        self.assertEqual(
            common.validate_triage_handoff(
                self._base_payload(category="feature"), 42
            ),
            (False, "unsupported_category_feature"),
        )
        for bad_flag in (True, None, "false", 0):
            with self.subTest(bad_flag=bad_flag):
                self.assertEqual(
                    common.validate_triage_handoff(
                        self._base_payload(touches_dev_forbidden_gate=bad_flag),
                        42,
                    ),
                    (False, "touches_dev_forbidden_gate"),
                )

    def test_rejects_empty_summary_or_acceptance_criteria(self) -> None:
        self.assertEqual(
            common.validate_triage_handoff(self._base_payload(summary="   "), 42),
            (False, "empty_summary"),
        )
        for bad_criteria in ([], ["   "], "", None):
            with self.subTest(bad_criteria=bad_criteria):
                self.assertEqual(
                    common.validate_triage_handoff(
                        self._base_payload(acceptance_criteria=bad_criteria), 42
                    ),
                    (False, "empty_acceptance_criteria"),
                )

    def test_rejects_forbidden_scope_paths(self) -> None:
        cases = [
            (".github/workflows/ci.yml", "forbidden_scope_prefix:.github/workflows/ci.yml"),
            ("core/src/auth/pairing.rs", "forbidden_scope_prefix:core/src/auth/pairing.rs"),
            ("scripts/webhook-router/common.py", "forbidden_scope_prefix:scripts/webhook-router/common.py"),
            ("Cargo.toml", "forbidden_scope_file:Cargo.toml"),
            ("android/app/src/main/AndroidManifest.xml", "forbidden_scope_file:android/app/src/main/AndroidManifest.xml"),
            ("infra/cf/package.json", "forbidden_scope_file:infra/cf/package.json"),
            ("apple/CozyTingMac/App.entitlements", "forbidden_scope_credential:apple/CozyTingMac/App.entitlements"),
            ("android/app/upload.keystore", "forbidden_scope_credential:android/app/upload.keystore"),
            ("config/webhook_secret.env", "forbidden_scope_credential:config/webhook_secret.env"),
        ]
        for path, expected_reason in cases:
            with self.subTest(path=path):
                ok, reason = common.validate_triage_handoff(
                    self._base_payload(scope_paths=[path]), 42
                )
                self.assertFalse(ok)
                self.assertEqual(reason, expected_reason)

    def test_rejects_path_traversal_in_scope_paths(self) -> None:
        cases = [
            "../.github/workflows/ci.yml",
            "core/../../scripts/build-release.sh",
            r"core\..\..\Cargo.toml",
            ".",
            "/",
        ]
        for path in cases:
            with self.subTest(path=path):
                ok, reason = common.validate_triage_handoff(
                    self._base_payload(scope_paths=[path]), 42
                )
                self.assertFalse(ok)
                assert isinstance(reason, str)
                self.assertTrue(reason.startswith("forbidden_scope_traversal:"), reason)


class RefsAndCooldownTests(unittest.TestCase):
    def test_refs_issue_regex_matches_closing_and_refs_only(self) -> None:
        body = "Fixes #10\nCloses: #20\nResolves #30\nRefs #40\nRelated to #50"
        self.assertEqual(common.REFS_ISSUE_RE.findall(body), ["10", "20", "30", "40"])

    def test_delivery_store_enforces_handoff_cooldown(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            store = common.DeliveryStore(Path(tmpdir) / "deliveries.db")
            self.assertTrue(store.try_claim_handoff(42, "bug", "del-1", 3600))
            self.assertFalse(store.try_claim_handoff(42, "bug", "del-2", 3600))
            self.assertTrue(store.try_claim_handoff(42, "bug", "del-3", 0))


if __name__ == "__main__":
    unittest.main()
