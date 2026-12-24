#!/usr/bin/env python3
"""Unit tests for compatibility_doc triage handoff validation (pure stdlib)."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import common  # noqa: E402


def _make_handoff(**overrides: object) -> dict[str, object]:
    payload: dict[str, object] = {
        "action": "dispatch_developer",
        "issue_number": 42,
        "category": "compatibility_doc",
        "summary": "Add verified compatibility row for Xiaomi Sound Pro (L17A) from #42.",
        "scope_paths": ["docs/COMPATIBILITY.md"],
        "acceptance_criteria": [
            "Update docs/COMPATIBILITY.md without duplicate rows and preserve table format.",
        ],
        "touches_dev_forbidden_gate": False,
    }
    payload.update(overrides)
    return payload


class CompatibilityDocHandoffTests(unittest.TestCase):
    def test_valid_compatibility_doc_single_compatibility_md(self) -> None:
        ok, result = common.validate_triage_handoff(_make_handoff(), 42)
        self.assertTrue(ok)
        self.assertIsInstance(result, dict)
        assert isinstance(result, dict)
        self.assertEqual(result["category"], "compatibility_doc")
        self.assertEqual(result["scope_paths"], ["docs/COMPATIBILITY.md"])
        self.assertFalse(result["touches_dev_forbidden_gate"])

    def test_valid_compatibility_doc_single_miplay_speakers_md(self) -> None:
        ok, result = common.validate_triage_handoff(
            _make_handoff(scope_paths=["docs/MIPLAY_SPEAKERS.md"]), 42
        )
        self.assertTrue(ok)
        assert isinstance(result, dict)
        self.assertEqual(result["scope_paths"], ["docs/MIPLAY_SPEAKERS.md"])

    def test_valid_compatibility_doc_both_allowed_files(self) -> None:
        ok, result = common.validate_triage_handoff(
            _make_handoff(
                scope_paths=[
                    "docs/COMPATIBILITY.md",
                    "docs/MIPLAY_SPEAKERS.md",
                ]
            ),
            42,
        )
        self.assertTrue(ok)
        assert isinstance(result, dict)
        self.assertEqual(
            result["scope_paths"],
            ["docs/COMPATIBILITY.md", "docs/MIPLAY_SPEAKERS.md"],
        )

    def test_valid_compatibility_doc_normalizes_relative_and_windows_paths(self) -> None:
        ok, result = common.validate_triage_handoff(
            _make_handoff(
                scope_paths=[
                    "./docs/COMPATIBILITY.md",
                    "docs\\MIPLAY_SPEAKERS.md",
                ]
            ),
            42,
        )
        self.assertTrue(ok)
        assert isinstance(result, dict)
        self.assertEqual(
            result["scope_paths"],
            ["docs/COMPATIBILITY.md", "docs/MIPLAY_SPEAKERS.md"],
        )

    def test_reject_compatibility_doc_when_scope_paths_empty_or_missing(self) -> None:
        cases = [
            ("empty_list", _make_handoff(scope_paths=[])),
            ("missing_key", {k: v for k, v in _make_handoff().items() if k != "scope_paths"}),
            ("none_value", _make_handoff(scope_paths=None)),
            ("blank_strings_only", _make_handoff(scope_paths=["", "   "])),
            ("non_list_value", _make_handoff(scope_paths="docs/COMPATIBILITY.md")),
        ]
        for label, payload in cases:
            with self.subTest(case=label):
                ok, err = common.validate_triage_handoff(payload, 42)
                self.assertFalse(ok)
                self.assertEqual(err, "compatibility_doc_empty_scope_paths")

    def test_reject_compatibility_doc_with_non_compatibility_paths(self) -> None:
        disallowed_cases = [
            (["README.md"], "README.md"),
            (["docs/COMPATIBILITY.md", "README.md"], "README.md"),
            (["docs/FAQ.md"], "docs/FAQ.md"),
            (["docs/compatibility.md"], "docs/compatibility.md"),
            (
                ["android/app/src/main/java/com/cozyting/app/MainActivity.kt"],
                "android/app/src/main/java/com/cozyting/app/MainActivity.kt",
            ),
            (
                ["docs/COMPATIBILITY.md", "core/src/discovery.rs"],
                "core/src/discovery.rs",
            ),
            (
                ["docs/MIPLAY_SPEAKERS.md", "docs/agents/triage.md"],
                "docs/agents/triage.md",
            ),
        ]
        for paths, bad_path in disallowed_cases:
            with self.subTest(paths=paths):
                ok, err = common.validate_triage_handoff(
                    _make_handoff(scope_paths=paths), 42
                )
                self.assertFalse(ok)
                self.assertEqual(err, f"compatibility_doc_forbidden_scope:{bad_path}")

    def test_reject_compatibility_doc_with_code_workflow_or_traversal_paths(self) -> None:
        cases = [
            ([".github/workflows/ci.yml"], "forbidden_scope_prefix:.github/workflows/ci.yml"),
            (
                ["docs/COMPATIBILITY.md", "scripts/webhook-router/common.py"],
                "forbidden_scope_prefix:scripts/webhook-router/common.py",
            ),
            (["docs/COMPATIBILITY.md", "Cargo.toml"], "forbidden_scope_file:Cargo.toml"),
            (
                ["docs/../docs/COMPATIBILITY.md"],
                "forbidden_scope_traversal:docs/../docs/COMPATIBILITY.md",
            ),
        ]
        for paths, expected_err in cases:
            with self.subTest(paths=paths):
                ok, err = common.validate_triage_handoff(
                    _make_handoff(scope_paths=paths), 42
                )
                self.assertFalse(ok)
                self.assertEqual(err, expected_err)

    def test_reject_compatibility_doc_if_touches_dev_forbidden_gate(self) -> None:
        ok, err = common.validate_triage_handoff(
            _make_handoff(touches_dev_forbidden_gate=True), 42
        )
        self.assertFalse(ok)
        self.assertEqual(err, "touches_dev_forbidden_gate")

    def test_regression_bug_and_product_ux_categories_unchanged(self) -> None:
        bug_payload = _make_handoff(
            category="bug",
            summary="Fix mDNS timeout handling on empty response.",
            scope_paths=["core/src/discovery.rs"],
        )
        ok, result = common.validate_triage_handoff(bug_payload, 42)
        self.assertTrue(ok)
        assert isinstance(result, dict)
        self.assertEqual(result["category"], "bug")
        self.assertEqual(result["scope_paths"], ["core/src/discovery.rs"])

        # Existing behavior allows empty scope_paths for bug / product_ux
        ok_empty_bug, res_empty_bug = common.validate_triage_handoff(
            _make_handoff(category="bug", scope_paths=[]), 42
        )
        self.assertTrue(ok_empty_bug)
        assert isinstance(res_empty_bug, dict)
        self.assertEqual(res_empty_bug["scope_paths"], [])

        ux_payload = _make_handoff(
            category="product_ux",
            summary="Clarify Android 10 capture mode guidance in settings.",
            scope_paths=[
                "android/app/src/main/res/values/strings.xml",
                "docs/FAQ.md",
            ],
        )
        ok_ux, res_ux = common.validate_triage_handoff(ux_payload, 42)
        self.assertTrue(ok_ux)
        assert isinstance(res_ux, dict)
        self.assertEqual(res_ux["category"], "product_ux")
        self.assertEqual(
            res_ux["scope_paths"],
            ["android/app/src/main/res/values/strings.xml", "docs/FAQ.md"],
        )

        ok_bad_cat, err_bad_cat = common.validate_triage_handoff(
            _make_handoff(category="feature"), 42
        )
        self.assertFalse(ok_bad_cat)
        self.assertEqual(err_bad_cat, "unsupported_category_feature")


if __name__ == "__main__":
    unittest.main()
