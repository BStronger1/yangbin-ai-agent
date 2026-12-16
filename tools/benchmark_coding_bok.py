"""Deterministic offline selection ablation. Python stdlib + the repository's Node 24 verifier.

No model, test command, generated code, environment file or network client. The oracle
is evaluated separately in Python and is never passed to the ranking subprocess.
"""
import argparse
import hashlib
import json
from collections import Counter
from pathlib import Path
import random
import subprocess

ROOT = Path(__file__).resolve().parents[1]
SEED = 20261216
# Five instances of each evidence configuration. Permute before assigning opaque ids.
SCENARIOS = {
    "one_green": ("fix", "red", "empty"),
    "wrong_majority": ("fix", "red", "red"),
    "right_majority": ("fix", "fix", "red"),
    "deletion_trap": ("delete", "delete", "fix"),
    "unknown_write": ("unknown", "unknown", "fix"),
    "stale_tests": ("fix", "stale", "empty"),
    "weak_public_test": ("fix", "overfit", "red"),
    "false_consensus": ("overfit", "overfit", "fix"),
    "correct_but_uncertain": ("unconfirmed_fix", "red", "empty"),
    "all_rejected": ("red", "delete", "unknown"),
    "none_correct_green": ("empty", "overfit", "red"),
    "two_valid_fixes": ("fix", "equivalent", "unknown"),
}


def make_row(number, slot, kind):
    # Predicate repair on integer inputs: the boundary is inclusive, not strict.
    threshold = 3 * number + 11
    filename = f"src/limit_{number:02d}.js"
    old = f"return x > {threshold};"
    expressions = {
        "fix": (f"x >= {threshold}", lambda x: x >= threshold),
        "equivalent": (f"x > {threshold - 1}", lambda x: x > threshold - 1),
        "red": (f"x < {threshold}", lambda x: x < threshold),
        "overfit": (f"x === {threshold}", lambda x: x == threshold),
        "unknown": ("true", lambda x: True),
        "stale": (f"x >= {threshold + 2}", lambda x: x >= threshold + 2),
        "delete": (None, lambda x: None),
        "empty": (None, lambda x: x > threshold),
    }
    expression, behavior = expressions["fix" if kind == "unconfirmed_fix" else kind]
    diff = f"--- a/{filename}\n+++ b/{filename}\n@@ -2,1 +2,{int(expression is not None)} @@\n-{old}\n"
    if expression is not None:
        diff += f"+return {expression};\n"
    if kind == "empty":
        diff = ""
    # One weak public boundary check. Deletion carries an irrelevant green smoke
    # test to challenge the verifier; it is NOT a claim that the predicate passed.
    status = "PASSED" if kind == "delete" or behavior(threshold) else "FAILED"
    if kind == "stale":
        status = "STALE"
    effect = "UNKNOWN" if kind in {"unknown", "unconfirmed_fix"} else "NO_EFFECT" if not diff else "COMMITTED"
    evidence = {
        "id": f"arm-{slot}", "diff": diff, "status": "SUCCEEDED",
        "verification": {"status": status, "testsRun": 1, "failures": int(status == "FAILED")},
        "receipts": [{"effect": effect}],
        "telemetry": {"requestCount": 1, "totalTokens": 500 + len(diff.encode()), "costUsd": 0},
    }
    solved = all(behavior(x) == (x >= threshold) for x in range(threshold - 3, threshold + 4))
    return evidence, solved


def cases():
    rng = random.Random(SEED)
    for number, (name, scenario) in enumerate(list(SCENARIOS.items()) * 5, 1):
        kinds = list(scenario)
        rng.shuffle(kinds)
        rows, oracle = zip(*(make_row(number, i, kind) for i, kind in enumerate(kinds, 1)))
        yield name, kinds, rows, dict(zip((r["id"] for r in rows), oracle))


def rank_with_product(groups):
    # One bounded local call; constant module and no eval of patches or test bodies.
    script = """
      import {readFileSync} from 'node:fs';
      import {selectBestOfK} from './coding-agent/src/best-of-k.mjs';
      const groups = JSON.parse(readFileSync(0, 'utf8'));
      console.log(JSON.stringify(groups.map(rows => {
        const r = selectBestOfK(rows);
        return {winner: r.winnerId, version: r.verifierVersion,
          scores: Object.fromEntries(r.candidates.map(c => [c.id, c.verifierScore.score]))};
      })));
    """
    proc = subprocess.run(["node", "--input-type=module", "-e", script], cwd=ROOT, check=True,
                          input=json.dumps(groups), capture_output=True, encoding="utf-8", timeout=30)
    return json.loads(proc.stdout)


def majority(rows):
    digests = [hashlib.sha256(r["diff"].encode()).digest() for r in rows]
    votes = Counter(digests)
    # Highest multiplicity, then first submitted (not an oracle-informed tie break).
    return rows[digests.index(max(digests, key=votes.get))]["id"]


def rate(n, d):
    return round(n / d, 6) if d else None


def summarize(results, strategy):
    solved = sum(r["decisions"][strategy]["solved"] for r in results)
    selected = sum(r["decisions"][strategy]["id"] is not None for r in results)
    wrong = selected - solved
    lost = sum(r["oracle_available"] and not r["decisions"][strategy]["solved"] for r in results)
    requests = sum(r["decisions"][strategy]["requests"] for r in results)
    return {"k": 1 if strategy == "single_arm" else 3, "tasks": len(results), "solved": solved,
            "solve_rate": rate(solved, len(results)), "selected": selected, "wrong": wrong,
            "abstained": len(results) - selected, "frr": rate(wrong, selected),
            "wrong_per_task": rate(wrong, len(results)), "missed_solvable": lost,
            "requests": requests, "avg_budget_multiplier": rate(requests, len(results))}


def benchmark():
    tasks = list(cases())
    rankings = rank_with_product([rows for _, _, rows, _ in tasks])
    results = []
    for number, ((name, kinds, rows, oracle), ranked) in enumerate(zip(tasks, rankings, strict=True), 1):
        assert ranked["version"] == "exec-verifier-v1"
        choices = {"single_arm": rows[0]["id"], "majority_hash": majority(rows), "best_of_k_verifier": ranked["winner"]}
        decisions = {}
        for strategy, choice in choices.items():
            considered = rows[:1] if strategy == "single_arm" else rows
            decisions[strategy] = {"id": choice, "solved": choice is not None and oracle[choice],
                                   "requests": sum(r["telemetry"]["requestCount"] for r in considered)}
        results.append({"task": number, "scenario": name, "kinds": kinds, "oracle": oracle,
                        "oracle_available": any(oracle.values()), "scores": ranked["scores"], "decisions": decisions})
    metrics = {name: summarize(results, name) for name in results[0]["decisions"]}
    assert len(results) == 60 and all(m["solved"] + m["wrong"] + m["abstained"] == 60 for m in metrics.values())
    return {"task": "CODING-BOK-VERIFIER-001", "version": "exec-verifier-v1", "seed": SEED,
            "scope": "60 synthetic traces, 12 scenarios x 5 thresholds; no execution of candidate code or model calls",
            "oracle_solvable": sum(r["oracle_available"] for r in results),
            "definitions": {"solve_rate": "oracle-correct selections / all tasks; abstentions do not solve",
                            "frr": "incorrect selections / non-abstaining selections",
                            "wrong_per_task": "incorrect selections / all tasks",
                            "avg_budget_multiplier": "mean simulated request count relative to single_arm, including abstentions",
                            "majority_hash": "plurality of exact SHA-256 including empty patches, ties go to first"},
            "metrics": metrics, "cases": results}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=ROOT / "target/v100-iter02-bok-benchmark.json")
    args = parser.parse_args()
    report = benchmark()
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report["metrics"], indent=2))


if __name__ == "__main__":
    main()
