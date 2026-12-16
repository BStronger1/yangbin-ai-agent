"""Exercise dev and made-up fixtures only. The CLI owns the single held-out replay."""
from collections import Counter
from dataclasses import replace
import json
import unittest
from unittest.mock import patch

from tools import benchmark_cascade_router as b


class BenchmarkTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.dev = b.build(b.DEV)
        # Dummy test rows for protocol checks; no held-out responses or labels are loaded.
        cls.dummy = tuple(b.Case(g, t, b.Replay(f"placeholder/{g}/{t}", (), False, ("ok",) * 3), ("ok",))
                          for g in b.TEST for t in b.TASKS)

    def test_families_are_disjoint_and_balanced_before_generation(self):
        self.assertEqual(set(b.DEV) | set(b.TEST), set(range(36)))
        self.assertTrue(set(b.DEV).isdisjoint(b.TEST))
        self.assertEqual((len(self.dev), len(self.dummy)), (60, 120))
        self.assertEqual(Counter(c.task for c in self.dev), {task: 12 for task in b.TASKS})
        self.assertEqual(self.dev, b.build(b.DEV))
        self.assertFalse(any(b.check_split(self.dev, self.dummy).values()))

    def test_overlap_or_duplicate_case_aborts(self):
        for change in (dict(prompt=self.dev[0].replay.prompt), dict(evidence=self.dev[0].replay.evidence)):
            row = replace(self.dummy[0], replay=replace(self.dummy[0].replay, **change))
            with self.assertRaisesRegex(ValueError, "leakage"):
                b.check_split(self.dev, (row, *self.dummy[1:]))
        with self.assertRaises(ValueError):
            b.check_split(self.dev, (self.dummy[1], *self.dummy[1:]))

    def test_threshold_selection_is_dev_only_and_order_independent(self):
        for bad_dev in (self.dev[:-1], (self.dummy[0], *self.dev[1:]), (self.dev[1], *self.dev[1:])):
            with self.assertRaises(ValueError):
                b.select_policy(bad_dev)
        policy, grid = b.select_policy(self.dev)
        self.assertEqual((policy, grid), b.select_policy(self.dev[::-1]))
        self.assertEqual(len(grid), 9)
        best = min((-x["correct"], x["false_escalations"], x["cost"]) for x in grid)
        chosen = next(x for x in grid if b.Policy(**x["policy"]) == policy)
        self.assertEqual((-chosen["correct"], chosen["false_escalations"], chosen["cost"]), best)

    def test_single_blind_pass_per_arm_after_freeze_on_placeholders(self):
        seen = Counter()
        frozen = []
        original_execute, original_select = b.execute, b.select_policy

        def select(dev):
            policy, rows = original_select(dev)
            frozen.append(policy)
            return policy, rows

        def build(groups):
            if groups == b.DEV:
                return self.dev
            self.assertEqual(groups, b.TEST)
            self.assertEqual(len(frozen), 1)
            return self.dummy

        def execute(replay, arm, policy):
            if replay.prompt.startswith("placeholder/"):
                self.assertIs(policy, frozen[0])
                seen[arm, replay.prompt] += 1
            return original_execute(replay, arm, policy)

        with patch.object(b, "build", build), patch.object(b, "select_policy", select), patch.object(b, "execute", execute):
            report = b.benchmark()
        self.assertEqual(len(seen), 480)
        self.assertEqual(set(seen.values()), {1})
        self.assertEqual(set(report["arms"]), set(b.ARMS))
        self.assertIn("离线合成确定性基准，非真实云端账单", report["notice"])
        self.assertEqual(report["mcnemar_vs_static"]["p_value"], 1.0)
        json.dumps(report, allow_nan=False)

    def test_same_draft_without_access_to_evaluator_or_future_answer(self):
        for c in self.dev:
            static = b.execute(c.replay, "static_router", b.Policy())
            cascade = b.execute(c.replay, "speculative_cascade", b.Policy())
            self.assertEqual((static.tier, static.draft), (cascade.tier, cascade.draft))
            if static.tier != "pro":
                alt = replace(c.replay, outputs=(*c.replay.outputs[:2], "unrelated"))
                changed = b.execute(alt, "speculative_cascade", b.Policy())
                self.assertEqual((changed.reason, changed.strong is None), (cascade.reason, cascade.strong is None))
        with patch.object(b, "route", side_effect=AssertionError), patch.object(b, "gate", side_effect=AssertionError):
            for arm, tier in (("always_pro", "pro"), ("always_cheap", "local")):
                self.assertEqual(b.execute(self.dev[0].replay, arm, b.Policy()).tier, tier)

    def test_evidence_checks_value_and_both_cell_coordinates(self):
        case = self.dev[0]
        source = case.replay.evidence
        valid = case.accepted[0]
        self.assertIsNone(b.gate(valid, source, False, .9, b.Policy()).reason)
        base = 1000 + 10 * case.group
        for offset in (1, 2, 8):
            forged = valid.replace(str(base), str(base + offset))
            self.assertEqual(b.gate(forged, source, False, .9, b.Policy()).reason, b.TAMPER)

    def test_citations_confidence_and_json_checks(self):
        case = self.dev[1]
        content = case.accepted[0]
        self.assertEqual(b.gate(content.replace("[4]", "[9]"), case.replay.evidence, False, .9, b.Policy()).reason, b.TAMPER)
        mixed = content.replace("[4]", "[1]")
        self.assertEqual(b.gate(mixed, case.replay.evidence, False, .4, b.Policy(.8)), b.Verdict(b.LOW, .75))
        self.assertIsNone(b.gate(mixed, case.replay.evidence, False, .4, b.Policy(.7)).reason)
        for bad in ('{}[]', '[NaN]', '{"a":1,"a":2}', 'null', '[] trailing', '"ok"'):
            self.assertEqual(b.gate(bad, (), True, .9, b.Policy()).reason, "invalid_json")
        self.assertIsNone(b.gate('[{}]', (), True, .65, b.Policy()).reason)
        self.assertEqual(b.gate("ok", (), False, .64, b.Policy()).reason, "low_confidence_unverified")

    def test_ties_bill_both_attempts_and_top_tier_does_not_retry(self):
        replay = b.Replay("sample", (), True, ("invalid", "invalid", "still invalid"))
        for tier in b.TIERS:
            with patch.object(b, "route", return_value=(tier, .9)):
                run = b.execute(replay, "speculative_cascade", b.Policy())
            calls = ["router", tier, "gate"] + (["pro", "gate"] if tier != "pro" else [])
            self.assertEqual(run.cost, sum(b.COST[k] for k in calls))
            self.assertEqual(run.latency_ms, sum(b.LATENCY_MS[k] for k in calls))
            self.assertEqual(run.strong is None, tier == "pro")
            self.assertEqual(run.final, run.draft)
            self.assertFalse(run.adopted)

    def test_detection_not_recovery_and_false_escalations_not_misses(self):
        cases = [replace(self.dev[i], accepted=("ok",)) for i in (0, 5, 4, 3)]
        runs = [b.Run("flash", "wrong", "ok", 1267, 10, b.TAMPER, "ok", adopted=True),
                b.Run("local", "wrong", "wrong", 1107, 20, b.TAMPER, "wrong", b.TAMPER),
                b.Run("local", "ok", "ok", 1107, 30, "low_confidence_unverified", "ok"),
                b.Run("local", "ok", "ok", 106, 40)]
        row, hits = b.metrics(cases, runs, 4000)
        self.assertEqual(hits, [True, False, True, True])
        self.assertEqual((row["tamper_detection_rate"], row["tamper_interception_rate"]), (1, .5))
        self.assertEqual((row["accuracy"], row["frr"], row["avg_latency_ms"]), (.75, .5, 25))
        self.assertAlmostEqual(row["net_cost_reduction_pct"], 10.325)
        neg = b.negatives(cases, runs)
        self.assertEqual([x["id"] for x in neg["strong_still_wrong"]], [cases[1].key])
        self.assertEqual(neg["correct_draft_escalated"][0]["extra_cost_vs_static"], 1002)
        self.assertIsNone(b.rate(0, 0))

    def test_exact_two_sided_mcnemar_is_paired_and_symmetric(self):
        self.assertEqual(b.exact_mcnemar([True], [True])["p_value"], 1)
        self.assertEqual(b.exact_mcnemar([False] * 6, [True] * 6)["p_value"], .03125)
        a = [True, True, False, False, False, False]
        z = [True, False, True, True, True, False]
        result = b.exact_mcnemar(a, z)
        self.assertEqual((result["cascade_only_correct"], result["static_only_correct"]), (3, 1))
        self.assertEqual(result["p_value"], .625)
        self.assertEqual(b.exact_mcnemar(z, a)["p_value"], .625)
        with self.assertRaises(ValueError):
            b.exact_mcnemar(a, z[:-1])


if __name__ == "__main__":
    unittest.main()
