import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import compare


def verdict(engines, outcome, state=2, result=2):
    return dict(case="timer", engines=engines, variant="BLOOMOO", outcome=outcome,
                stateMatched=state, stateChecks=2, resultMatched=result, resultChecks=2)


class CrosscheckTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.report = Path(temp.name)
        self.directory = self.report / "dev" / "crosscheck"

    def run_report(self, rows, *args):
        (self.report / "summary.json").write_text(json.dumps(rows), encoding="utf-8")
        with patch.object(sys, "argv", ["compare", str(self.report), str(self.directory), *args]):
            compare.main()
        return json.loads((self.report / "changes.json").read_text(encoding="utf-8"))

    def test_bootstrap_read_only_regroup_and_rerun(self):
        rows = [verdict(["a", "b"], "PASS")]
        self.run_report(rows)
        self.assertFalse(self.directory.exists())
        self.run_report(rows, "--publish", "abc")
        self.assertEqual({}, self.run_report([verdict([e], "PASS") for e in "ba"]))
        self.run_report(rows, "--publish", "abc")
        history = json.loads((self.directory / "history.json").read_text(encoding="utf-8"))
        self.assertEqual(len(history), 1)
        self.assertEqual(history[0]["variants"]["BLOOMOO"]["PASS"], 2)

    def test_improvement_cannot_hide_regression_or_overwrite_history(self):
        self.run_report([verdict(["a"], "PASS"), verdict(["b"], "FAIL", 0, 0)], "--publish", "abc")
        files = {f: f.read_bytes() for f in self.directory.iterdir()}
        with self.assertRaises(SystemExit):
            self.run_report([verdict(["b"], "PASS"), verdict(["a"], "PARTIAL", 1)], "--publish", "def")
        self.assertEqual(files, {f: f.read_bytes() for f in self.directory.iterdir()})
        text = (self.report / "changes.md").read_text(encoding="utf-8")
        self.assertIn("Regressions (1)", text)
        self.assertIn("Improvements (1)", text)

    def test_missing_and_skipped_passes_are_regressions(self):
        for row in (None, verdict(["a"], "SKIPPED"), verdict(["a"], "FAIL", 0, 0)):
            self.assertEqual("Regressions", compare.classify(verdict(["a"], "PASS"), row))

    def test_lost_state_is_a_regression_even_when_partial(self):
        before = verdict(["a"], "PARTIAL", 2, 0)
        self.assertEqual("Regressions", compare.classify(before, verdict(["a"], "PARTIAL", 1, 1)))
        self.assertEqual("Regressions", compare.classify(before, verdict(["a"], "FAIL", 0, 0)))
        self.assertEqual("Warnings", compare.classify(verdict(["a"], "PARTIAL", 2, 1), verdict(["a"], "PARTIAL", 2, 0)))
        fewer = dict(verdict(["a"], "PARTIAL", 1, 0), stateChecks=1)
        self.assertEqual("Changed coverage", compare.classify(before, fewer))

    def test_partial_changes_and_new_cases(self):
        self.run_report([verdict(["a", "b", "c"], "PARTIAL", 0, 1)], "--publish", "abc")
        with patch("builtins.print") as warning:
            changes = self.run_report([verdict(["a"], "PARTIAL", 0, 0), verdict(["b"], "PARTIAL", 2, 1),
                                       verdict(["c"], "FAIL", 0, 0), verdict(["d"], "PASS")], "--publish", "def")
            warning.assert_called_once_with("::warning::2 weaker crosscheck results")
        self.assertEqual(len(changes["Warnings"]), 2)
        self.assertEqual(len(changes["Improvements"]), 1)
        self.assertEqual(len(changes["New"]), 1)
        self.assertEqual(len(json.loads((self.directory / "history.json").read_text(encoding="utf-8"))), 2)

    def test_invalid_report_is_fatal(self):
        for rows in ([], [verdict(["a", "a"], "PASS")]):
            with self.assertRaises(ValueError):
                self.run_report(rows, "--publish", "bad")
        self.assertFalse(self.directory.exists())
