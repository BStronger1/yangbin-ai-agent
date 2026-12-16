import json
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest.mock import patch

import run


class PairedEvaluationTest(unittest.TestCase):
    def test_interrupted_correction_keeps_first_delivery_and_partial_evidence(self):
        case = json.loads((run.HERE / "smoke.json").read_bytes())["cases"][0]
        controls = [{"status": "FAIL", "public": {"status": "FAILED", "testsRun": 1}},
                    {"status": "PASS", "public": {"status": "PASSED", "testsRun": 1}}]

        def fail_after_first(action, spec, timeout):
            self.assertEqual(action, "solve")
            self.assertEqual(set(spec), {"mode", "caseId", "limits", "workspace", "output", "prompt"})
            workspace = Path(spec["workspace"])
            first = Path(spec["output"]) / "first"
            shutil.copytree(workspace, first / "files")
            run.write_json(first / "receipt.json", {"calls": 1})
            (workspace / "subject.py").write_text("# interrupted edit", encoding="utf-8")
            raise RuntimeError("Disconnected during correction")

        with tempfile.TemporaryDirectory() as folder, patch.object(run, "calibrate", side_effect=controls), \
                patch.object(run, "node", side_effect=fail_after_first), \
                patch.object(run, "grade", return_value={"status": "FAIL"}):
            root = Path(folder)
            row = run.run_case(case, root, "live")
            self.assertEqual(row["arms"]["first"]["status"], "FAIL")
            self.assertEqual(row["arms"]["final"]["status"], "UNRESOLVED")
            self.assertEqual((root / case["id"] / "interrupted/subject.py").read_text(), "# interrupted edit")
            summary = run.summarize([row], [case["id"], "pending"], "live")
            self.assertFalse(summary["complete"])
            self.assertEqual(summary["scoredPairs"], 0)
            self.assertEqual(summary["notStarted"], ["pending"])

    def test_altering_public_tests_cannot_improve_the_hidden_score(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            files = root / "first/files"
            files.mkdir(parents=True)
            (files / "subject.py").write_text("def solve(): return 1")
            (files / "test_public.py").write_text("def test_public(): pass")
            run.write_json(root / "first/receipt.json", {"verification": {"status": "PASSED"}})
            with patch.object(run, "grade", side_effect=AssertionError("Do not run altered tests")):
                self.assertEqual(run.audit_arm(root, "first", {"publicTest": "original"})["status"], "FAIL")

    def test_existing_run_is_never_overwritten(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(run, "RUNS", Path(folder)):
            prior = Path(folder) / "same-id"
            prior.mkdir()
            (prior / "receipt").write_text("original")
            with self.assertRaises(FileExistsError):
                run.execute("replay", "same-id")
            self.assertEqual((prior / "receipt").read_text(), "original")

    def test_missing_token_usage_remains_unknown(self):
        first = {"status": "PASS", "calls": 1, "inputTokens": None, "outputTokens": 42, "elapsedMs": 20}
        final = {**first, "status": "FAIL", "calls": 3, "outputTokens": 60, "elapsedMs": 35}
        row = {"case": "example", "calibrated": True, "arms": {"first": first, "final": final}}
        summary = run.summarize([row], ["example"], "live")
        self.assertEqual(summary["regressed"], 1)
        self.assertIsNone(summary["inputTokensDelta"])
        self.assertEqual(summary["outputTokensDelta"], 18)
        self.assertEqual(summary["callsDelta"], 2)


if __name__ == "__main__":
    unittest.main()
