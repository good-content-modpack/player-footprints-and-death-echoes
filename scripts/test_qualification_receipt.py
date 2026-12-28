"""Unrun no-overwrite/approval-gate regressions for qualification receipts."""
import json
from pathlib import Path
import subprocess
from types import SimpleNamespace
import tempfile
import unittest
from unittest.mock import patch

from qualification import receipt


class QualificationReceiptTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="traces-receipt-unit-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def test_receipt_is_append_only(self):
        target = self.root / "run/input.json"
        receipt.atomic_new_json(target, {"status": "FROZEN_UNRUN"})
        with self.assertRaises(FileExistsError):
            receipt.atomic_new_json(target, {"status": "passed"})
        self.assertEqual("FROZEN_UNRUN", json.loads(target.read_text())["status"])

    def test_failed_serialization_does_not_claim_the_final_name(self):
        target = self.root / "run/verdict.json"
        with self.assertRaises(TypeError):
            receipt.atomic_new_json(target, {"one": object()})
        self.assertFalse(target.exists())
        self.assertEqual([], list(target.parent.iterdir()))
        receipt.atomic_new_json(target, {"one": 1})
        self.assertEqual({"one": 1}, json.loads(target.read_text()))

    def test_candidate_must_be_the_real_checkout_root_before_inventory(self):
        checkout = self.root / "checkout"
        checkout.mkdir()
        subprocess.run(["git", "init", "-q"], cwd=checkout, check=True)
        first, second = checkout / "first", checkout / "second"
        first.mkdir(); second.mkdir()
        self.assertEqual(checkout.resolve(), receipt.checkout_root(checkout))
        with patch.object(receipt, "source_inventory") as inventory:
            for subdir in (first, second):
                with self.assertRaisesRegex(ValueError, "candidate must be the checkout root"):
                    receipt.candidate(subdir)
            inventory.assert_not_called()

    def test_negative_verdicts_also_require_evidence_and_review(self):
        for status in ("failed", "inconclusive"):
            attempt = self.root / "attempts" / status
            attempt.mkdir(parents=True)
            (attempt / "input.json").write_text(json.dumps({"runId": status, "tier": "verifyFast"}))
            evidence = attempt / "notes.txt"
            evidence.write_text("bounded failure evidence")
            values = SimpleNamespace(directory=attempt, status=status, evidence=[], reviewed=True,
                                     approval_reference="explicit tier approval", limitations=[])
            with patch.object(receipt, "OUTPUT", attempt.parent):
                with self.assertRaisesRegex(ValueError, "retained evidence"):
                    receipt.verdict(values)
                values.evidence, values.reviewed = [evidence], False
                with self.assertRaisesRegex(ValueError, "human review"):
                    receipt.verdict(values)
                self.assertFalse((attempt / "verdict.json").exists())
                values.reviewed = True
                receipt.verdict(values)
                self.assertEqual(status, json.loads((attempt / "verdict.json").read_text())["status"])

    def test_pass_requires_actual_evidence_and_human_approval_reference(self):
        attempt = self.root / "attempts/one"
        attempt.mkdir(parents=True)
        (attempt / "input.json").write_text(json.dumps({"runId": "one", "tier": "verifyFast"}))
        values = SimpleNamespace(directory=attempt, evidence=[], status="passed",
                                 approval_reference="explicit tier approval", reviewed=True, limitations=[])
        with patch.object(receipt, "OUTPUT", attempt.parent):
            with self.assertRaises(ValueError):
                receipt.verdict(values)
            evidence = attempt / "test-report.xml"
            evidence.write_text("<testsuite />")
            values.evidence = [evidence]
            for missing in ("", "   \t\n"):
                values.approval_reference = missing
                with self.assertRaises(ValueError):
                    receipt.verdict(values)
            self.assertFalse((attempt / "verdict.json").exists())
            values.approval_reference = "  explicit tier approval  "
            receipt.verdict(values)
            self.assertEqual("explicit tier approval", json.loads((attempt / "verdict.json").read_text())["approvalReference"])


if __name__ == "__main__":
    unittest.main()
