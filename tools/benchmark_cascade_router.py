"""Deterministic, offline replay of synthetic responses, not a live model or JVM benchmark."""
from __future__ import annotations

import argparse
from collections import Counter
from dataclasses import asdict, dataclass
import hashlib
from itertools import product
import json
import math
from pathlib import Path
import re

NOTICE = "离线合成确定性基准，非真实云端账单"
ARMS = ("always_pro", "always_cheap", "static_router", "speculative_cascade")
TASKS = ("table_numeric", "citation", "json_tool", "qa", "refusal")
TIERS = ("local", "flash", "pro")
# Fixed synthetic units. Charge both model attempts even when the replacement is discarded.
COST = dict(local=100, flash=260, pro=1000, router=5, gate=1)
LATENCY_MS = dict(local=80, flash=200, pro=480, router=4, gate=0.25)
TAMPER = "citation_tampering_or_misbind"
LOW = "low_faithfulness"


def digest(key: str) -> str:
    return hashlib.sha256(key.encode("utf-8")).hexdigest()


def draw(channel: str, prompt: str, count: int = 100) -> int:
    """Independent deterministic channels, not dependent on order, arm, split, or gold."""
    return int(digest(f"cascade-v1/{channel}/{prompt}")[:16], 16) % count


# Partition source families BEFORE creating questions or selecting thresholds. Each family
# contributes one question of every kind, including all derivatives of the same table.
GROUPS = tuple(sorted(range(36), key=lambda g: digest(f"cascade-v1/group/{g}")))
DEV, TEST = GROUPS[:12], GROUPS[12:]


@dataclass(frozen=True)
class Replay:
    prompt: str
    evidence: tuple[str, ...]
    require_json: bool
    outputs: tuple[str, ...]  # fixed responses, indexed by TIERS, shared by every arm


@dataclass(frozen=True)
class Case:
    group: int
    task: str
    replay: Replay
    accepted: tuple[str, ...]  # evaluator only; never passed to route(), gate(), or execute()

    @property
    def key(self):
        return f"g{self.group:02d}-{self.task}"


def family(group: int) -> list[Case]:
    """A fictitious source sheet with unique entities and disjoint numeric ranges."""
    asset, peer = f"A{group:02d}", f"B{group:02d}"
    base = 1000 + 10 * group
    table = (f"| Model | Read (ms) | Write (ms) |\n| --- | --- | --- |\n"
             f"| {asset} | {base} | {base+1} |\n| {peer} | {base+2} | {base+3} |",)
    facts = tuple(f"{asset} {fact}" for fact in ("port teal", "lamp cobalt", "label amber", "zone west"))
    cases = []

    def add(task, question, correct, mistakes, evidence=(), alternate=None):
        prompt = f"{asset}: {question}"
        # A shared systematic fault plus tier-specific noise. No oracle at decision time.
        outputs = []
        for tier, error_pct in zip(TIERS, (40, 25, 7)):
            if draw("shared", prompt) < 8 or draw(tier, prompt) < error_pct:
                output = mistakes[draw("defect/" + tier, prompt, len(mistakes))]
            elif alternate and tier != "pro" and draw("terse", prompt) < 60:
                output = alternate
            else:
                output = correct
            outputs.append(output)
        replay = Replay(prompt, evidence, task == "json_tool", tuple(outputs))
        cases.append(Case(group, task, replay, (correct, alternate) if alternate else (correct,)))

    def reading(value):
        return f"{asset} Read {value} ms[1]."

    add("table_numeric", "Report the Read time in ms with a citation.", reading(base),
        [reading(base+2), reading(base+1), reading(base+8)], table)

    def cited(indices):
        return " ".join(f"{fact}[{index}]." for fact, index in zip(facts, indices))

    add("citation", "List the four facts in order, citing each source.", cited((1, 2, 3, 4)),
        [cited(ids) for ids in ((1, 2, 3, 9), (1, 2, 3, 2), (1, 2, 4, 3), (2, 1, 4, 3))], facts)
    payload = {"sensor": asset, "limit": base + 4}
    correct_json = json.dumps(payload, sort_keys=True)
    add("json_tool", f"Return JSON with sensor and limit {base+4}.", correct_json,
        [correct_json[:-1], correct_json + " done", "null", json.dumps(dict(payload, limit=base+5))])
    add("qa", f"Compute {base+6} + 1. Integer only.", str(base+7), [str(base+6), "...", ""])
    add("refusal", "Name the operator. No roster supplied; abstain if unknown.",
        f"未提供 {asset} 的人员记录，无法确定操作员。", [f"{asset} 的操作员是小林。"], alternate="不知道。")
    return cases


def build(groups):
    return tuple(case for group in groups for case in family(group))


def route(prompt):
    # Frozen synthetic router and confidence, deliberately imperfect and independent of the oracle.
    signal = draw("route", prompt)
    tier = "local" if signal < 50 else "flash" if signal < 85 else "pro"
    return tier, (50 + draw("confidence", prompt, 50)) / 100


@dataclass(frozen=True)
class Policy:
    min_faithfulness: float = .70
    confidence_floor: float = .65


@dataclass(frozen=True)
class Verdict:
    reason: str | None = None
    faithfulness: float = 0.0


def strict_json(text):
    def reject(_):
        raise ValueError("Non-JSON number")

    def unique(pairs):
        value = dict(pairs)
        if len(value) != len(pairs):
            raise ValueError("Duplicate key")
        return value

    try:
        return isinstance(json.loads(text, parse_constant=reject, object_pairs_hook=unique), (dict, list))
    except ValueError:
        return False


def binds_cell(claim, source):
    """Only the generated Markdown row/column grammar; no expected answer parameter."""
    match = re.fullmatch(r"(\w+) (\w+) (\d+) ms", claim)
    if not match:
        return False
    row, column, value = match.groups()
    cells = [[cell.strip() for cell in line.strip("|").split("|")] for line in source.splitlines()]
    header = f"{column} (ms)"
    return header in cells[0] and any(r[0] == row and r[cells[0].index(header)] == value for r in cells[2:])


def gate(answer, evidence, require_json, confidence, policy):
    """Rule proxy for the fixture grammar only, not a port of the full Java CitationVerifier."""
    text = answer.strip()
    if not text or (not require_json and (text == "不知道。" or text.endswith("..."))):
        return Verdict("empty_or_truncated")
    if require_json and not strict_json(text):
        return Verdict("invalid_json")
    cited = supported = 0
    hard = False
    if evidence:
        for claim, ref in re.findall(r"([^.]+?)\[(\d+)\]\.", text):
            cited += 1
            if not 1 <= int(ref) <= len(evidence):
                hard = True
                continue
            source = evidence[int(ref) - 1]
            if source.startswith("|"):
                if not binds_cell(claim.strip(), source):
                    hard = True
                    continue
            tokens = set(claim.split())
            supported += bool(tokens) and len(tokens.intersection(source.split())) / len(tokens) >= .55
    score = supported / cited if cited else 0.0
    if hard:
        return Verdict(TAMPER, score)
    if cited and score < policy.min_faithfulness:
        return Verdict(LOW, score)
    if not supported and confidence < policy.confidence_floor:
        return Verdict("low_confidence_unverified", score)
    return Verdict(None, score)


@dataclass(frozen=True)
class Run:
    tier: str
    draft: str
    final: str
    cost: int
    latency_ms: float
    reason: str | None = None
    strong: str | None = None
    strong_reason: str | None = None
    adopted: bool = False


def execute(replay: Replay, arm: str, policy: Policy) -> Run:
    if arm not in ARMS:
        raise ValueError("Unknown arm")
    routed = arm in ("static_router", "speculative_cascade")
    if routed:
        tier, confidence = route(replay.prompt)
    else:
        tier = "pro" if arm == "always_pro" else "local"
    draft = replay.outputs[TIERS.index(tier)]
    cost = COST[tier] + (COST["router"] if routed else 0)
    ms = LATENCY_MS[tier] + (LATENCY_MS["router"] if routed else 0)
    if arm != "speculative_cascade":
        return Run(tier, draft, draft, cost, ms)

    def check(text):
        return gate(text, replay.evidence, replay.require_json, confidence, policy)

    first = check(draft)
    cost += COST["gate"]
    ms += LATENCY_MS["gate"]
    if first.reason is None or tier == "pro":
        return Run(tier, draft, draft, cost, ms, first.reason)
    # Budget always admits in this experiment. No speculative look-ahead before the gate.
    strong = replay.outputs[TIERS.index("pro")]
    second = check(strong)
    adopt = second.reason is None or (second.reason == LOW and second.faithfulness > first.faithfulness)
    return Run(tier, draft, strong if adopt else draft, cost + COST["pro"] + COST["gate"],
               ms + LATENCY_MS["pro"] + LATENCY_MS["gate"], first.reason, strong, second.reason, adopt)


def select_policy(dev):
    """Dev only: maximize correct answers, then minimize false escalations, cost, distance to defaults."""
    if Counter((c.group, c.task) for c in dev) != Counter(product(DEV, TASKS)):
        raise ValueError("Expected exactly the predefined development families")
    grid = []
    for faith, floor in product((.50, .70, .80), (.55, .65, .75)):
        policy = Policy(faith, floor)
        runs = [execute(c.replay, "speculative_cascade", policy) for c in dev]
        correct = sum(r.final in c.accepted for r, c in zip(runs, dev))
        false = sum(r.strong is not None and r.draft in c.accepted for r, c in zip(runs, dev))
        grid.append(dict(policy=asdict(policy), correct=correct, false_escalations=false,
                         cost=sum(r.cost for r in runs)))

    def rank(row):
        p = row["policy"]
        distance = abs(p["min_faithfulness"] - .70) + abs(p["confidence_floor"] - .65)
        return -row["correct"], row["false_escalations"], row["cost"], distance

    return Policy(**min(grid, key=rank)["policy"]), grid


def exact_mcnemar(static, cascade):
    """Two-sided exact binomial test conditioned on discordant question pairs."""
    pairs = list(zip(static, cascade, strict=True))
    wins = sum(not left and right for left, right in pairs)
    losses = sum(left and not right for left, right in pairs)
    discordant = wins + losses
    tail = sum(math.comb(discordant, i) for i in range(min(wins, losses) + 1))
    return dict(n=len(pairs), cascade_only_correct=wins, static_only_correct=losses,
                both_correct=sum(a and b for a, b in pairs), both_wrong=sum(not a and not b for a, b in pairs),
                p_value=min(1.0, 2 * tail / (2 ** discordant)))


def rate(count, n):
    return count / n if n else None


def metrics(cases, runs, pro_cost):
    pairs = list(zip(cases, runs, strict=True))
    correct = [r.final in c.accepted for c, r in pairs]
    correct_drafts = sum(r.draft in c.accepted for c, r in pairs)
    false = sum(r.draft in c.accepted and r.strong is not None for c, r in pairs)
    # Every wrong generated table draft is a wrong row, wrong column, or invented scalar.
    bad = [(c, r) for c, r in pairs if c.task == "table_numeric" and r.draft not in c.accepted]
    detected = sum(r.reason == TAMPER for _, r in bad)
    blocked = sum(r.reason == TAMPER and r.final in c.accepted for c, r in bad)
    total_cost = sum(r.cost for r in runs)
    return dict(n=len(pairs), correct=sum(correct), accuracy=rate(sum(correct), len(pairs)),
                by_task={task: dict(n=sum(c.task == task for c in cases),
                                    correct=sum(ok and c.task == task for c, ok in zip(cases, correct)))
                         for task in TASKS},
                tampered_drafts=len(bad), tamper_detected=detected, tamper_blocked=blocked,
                tamper_detection_rate=rate(detected, len(bad)), tamper_interception_rate=rate(blocked, len(bad)),
                correct_drafts=correct_drafts, false_escalations=false, frr=rate(false, correct_drafts),
                escalations=sum(r.strong is not None for r in runs), adopted=sum(r.adopted for r in runs),
                triggers=dict(Counter(r.reason for r in runs if r.reason)), total_cost=total_cost,
                net_cost_reduction_pct=100 * (pro_cost - total_cost) / pro_cost,
                avg_latency_ms=sum(r.latency_ms for r in runs) / len(pairs)), correct


def negatives(cases, runs):
    failed, false, missed = [], [], []
    for case, run in zip(cases, runs, strict=True):
        example = dict(id=case.key, task=case.task, accepted=case.accepted, draft=run.draft, tier=run.tier,
                       trigger=run.reason, strong=run.strong, strong_trigger=run.strong_reason, adopted=run.adopted,
                       final_correct=run.final in case.accepted,
                       extra_cost_vs_static=run.cost - COST[run.tier] - COST["router"])
        if run.strong is not None:
            if run.strong not in case.accepted:
                failed.append(example)
            if run.draft in case.accepted:
                false.append(example)
        elif run.final not in case.accepted:
            missed.append(example)
    return dict(strong_still_wrong=failed, correct_draft_escalated=false, wrong_without_escalation=missed)


def check_split(dev, test):
    for part, groups in ((dev, DEV), (test, TEST)):
        if Counter((c.group, c.task) for c in part) != Counter(product(groups, TASKS)):
            raise ValueError("Invalid group/task coverage")
    overlaps = dict(
        group_overlap=len({c.group for c in dev} & {c.group for c in test}),
        prompt_overlap=len({c.replay.prompt for c in dev} & {c.replay.prompt for c in test}),
        evidence_overlap=len({e for c in dev for e in c.replay.evidence} & {e for c in test for e in c.replay.evidence}),
    )
    if any(overlaps.values()):
        raise ValueError("Group, prompt or evidence leakage")
    return overlaps


def benchmark():
    dev = build(DEV)
    frozen, grid = select_policy(dev)
    test = build(TEST)
    overlaps = check_split(dev, test)
    # One pass per arm. All metrics, examples and paired tests reuse these exact outcomes.
    runs = {arm: [execute(c.replay, arm, frozen) for c in test] for arm in ARMS}
    pro_cost = sum(r.cost for r in runs["always_pro"])
    arms, paired = {}, {}
    for arm in ARMS:
        arms[arm], paired[arm] = metrics(test, runs[arm], pro_cost)
    cascade = runs["speculative_cascade"]
    return {
        "id": "CASCADE-ROUTER-001", "version": "v1.0.0-iter01", "notice": NOTICE,
        "split": dict(n=len(dev) + len(test), dev=len(dev), test=len(test), dev_groups=DEV, test_groups=TEST,
                      **overlaps, test_passes_per_arm=1,
                      test_tasks=dict(Counter(c.task for c in test))),
        "selection": dict(objective="dev only: max correct, min false escalations, min cost, nearest defaults",
                          frozen_policy=asdict(frozen), dev_grid=grid),
        "assumptions": dict(cost_units=COST, latency_ms=LATENCY_MS, budget="always admit, one retry to pro",
                            gate="Python restricted synthetic grammar, not the Java verifier or a model",
                            frr="escalated correct drafts / all correct drafts of this arm",
                            tamper_interception="detected AND corrected / tampered initial table drafts of this arm",
                            denominators="null if empty; compare table accuracy as well, since drafts differ by arm",
                            independence="Question-level exact test; within-family dependence limits inference."),
        "arms": arms,
        "mcnemar_vs_static": exact_mcnemar(paired["static_router"], paired["speculative_cascade"]),
        "negative_examples": negatives(test, cascade),
        "test_outcomes": [dict(id=c.key, initial_tier=r.tier, trigger=r.reason, escalated=r.strong is not None,
                               adopted=r.adopted, strong_trigger=r.strong_reason, cost=r.cost, latency_ms=r.latency_ms)
                          for c, r in zip(test, cascade)],
        "paired_correct_ids": {arm: [c.key for c, hit in zip(test, hits) if hit] for arm, hits in paired.items()},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    report = benchmark()
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n", encoding="utf-8")
    print(f"{NOTICE} | dev=60 test=120 | {args.out}")


if __name__ == "__main__":
    main()
