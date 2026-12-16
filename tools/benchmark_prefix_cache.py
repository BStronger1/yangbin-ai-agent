"""Deterministic whole-prefix replay; no provider, tokenizer or wall-clock timings."""
import argparse
from collections import OrderedDict
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path


ROUNDS = 200
STEPS = ('plan', 'retrieve', 'verify')
START = datetime(2026, 12, 16, tzinfo=timezone.utc)
ASSUMPTIONS = dict(ttlSeconds=300, capacity=64, utf8BytesPerToken=4,
                   fixedMs=90, coldMsPerToken=.35, cachedMsPerToken=.05,
                   coldInputUnitsPerToken=1, cachedInputUnitsPerToken=.25)


def tokens(text):
    return (len(text.encode('utf8')) + 3) // 4


def fingerprint(text):
    return hashlib.sha256(text.encode('utf8')).hexdigest()[:16]


def stable_prefix(system, tools, skills, memory, *, ordered=True):
    # Same nonempty sections and separators as PromptPrefixPlanner.plan.
    names = sorted(tools) if ordered else tools
    return '\n'.join([system, *(f'[tool:{name}]\n{tools[name]}' for name in names),
                      '[skills]\n' + skills, '[memory]\n' + memory])


def workload():
    schemas = {}
    for domain in ('notes', 'calendar', 'documents', 'tasks'):
        for action in ('list', 'find', 'inspect'):
            name = domain + '_' + action
            schemas[name] = json.dumps({
                'name': name, 'description': f'{action} matching {domain} in the current authorized workspace.',
                'parameters': {'type': 'object', 'additionalProperties': False, 'required': ['query'],
                               'properties': {'query': {'type': 'string', 'maxLength': 512},
                                              'limit': {'type': 'integer', 'minimum': 1, 'maximum': 20},
                                              'cursor': {'type': 'string', 'description': 'Optional pagination cursor.'}}}
            }, sort_keys=True, separators=(',', ':'))
    names = list(schemas)
    for turn in range(ROUNDS):
        for step, stage in enumerate(STEPS):
            i = turn * len(STEPS) + step
            # Four bursts, three deliberate idle gaps longer than TTL.
            seconds = 2 * i + 360 * (turn // 50)
            timestamp = (START + timedelta(seconds=seconds)).strftime('%Y-%m-%dT%H:%M:%SZ')
            shift = i % len(names)
            tools = {name: schemas[name] for name in names[shift:] + names[:shift]}
            tail = (f'[session]\nturn-{turn}\n[history]\nprevious summary {turn-1}\n'
                    f'[user]\nReview case {turn}, step {stage}\n[retrieval]\n' +
                    'Evidence line with synthetic identifiers.\n' * (2 + i % 9))
            args = ('Review the case. Never invent evidence.', tools,
                    'Plan, gather evidence, then verify citations.', 'Use concise reports.')
            yield seconds, '[time]\n' + timestamp, args, tail


def replay(rows):
    seen = OrderedDict()
    hits = reused = total = count = churn = 0
    for at, prefix, suffix in rows:
        while seen and at - next(iter(seen.values())) >= ASSUMPTIONS['ttlSeconds']:
            seen.popitem(last=False)
        key = fingerprint(prefix)
        count += 1
        total += tokens(prefix + '\n' + suffix)
        if seen and next(reversed(seen)) != key:
            churn += 1
        if key in seen:
            hits += 1
            reused += tokens(prefix)
        seen[key] = at
        seen.move_to_end(key)
        if len(seen) > ASSUMPTIONS['capacity']:
            seen.popitem(last=False)
    cold = total - reused
    ms = ASSUMPTIONS['fixedMs'] + (cold * ASSUMPTIONS['coldMsPerToken'] +
                                   reused * ASSUMPTIONS['cachedMsPerToken']) / count
    units = cold * ASSUMPTIONS['coldInputUnitsPerToken'] + reused * ASSUMPTIONS['cachedInputUnitsPerToken']
    return dict(requests=count, hits=hits, prefixHitRate=round(hits/count, 6), prefixChurnCount=churn,
                estimatedInputTokens=total, estimatedSavedInputTokens=reused, reusedInputShare=round(reused/total, 6),
                estimatedMeanTtftMs=round(ms, 6), estimatedInputCostUnits=units)


def compare(before, after):
    if before['estimatedInputTokens'] != after['estimatedInputTokens']:
        raise AssertionError('unpaired workload')
    def reduction(field):
        return round(100 * (1 - after[field] / before[field]), 4)
    return dict(unstable=before, planned=after, estimatedTtftReductionPct=reduction('estimatedMeanTtftMs'),
                estimatedInputCostReductionPct=reduction('estimatedInputCostUnits'))


def benchmark():
    # Golden pair also asserted by PromptPrefixAndSlaTest (UTF-8, sorted tool names).
    fixture = stable_prefix('指令', {'z': '{}', 'a': '{"type":"string"}'}, 'skills', 'summary')
    assert fingerprint(fixture) == '8be558d5be4ab3b2'
    baseline, planned = [], []
    for at, timestamp, args, tail in workload():
        baseline.append((at, timestamp + '\n' + stable_prefix(*args, ordered=False), tail))
        planned.append((at, stable_prefix(*args), timestamp + '\n' + tail))
    paired = compare(replay(baseline), replay(planned))
    isolated = compare(replay([(0, '[time]\n12:00:00\nAnswer briefly.', '2+2?')]),
                       replay([(0, 'Answer briefly.', '[time]\n12:00:00\n2+2?')]))
    assert paired['unstable']['hits'] == 0 and paired['planned']['hits'] == len(planned) - 4
    assert isolated['estimatedInputCostReductionPct'] == isolated['estimatedTtftReductionPct'] == 0
    return dict(mode='synthetic-python-replay', rounds=ROUNDS, stepsPerRound=len(STEPS),
                assumptions=ASSUMPTIONS, multiStep=paired, isolatedShortQa=isolated,
                notice='Whole-prefix hash reuse only. TTFT and cost are estimates, not measured provider metrics.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--out', type=Path, default=Path('target/v100-iter03-prefix-benchmark.json'))
    output = parser.parse_args().out
    result = json.dumps(benchmark(), sort_keys=True, indent=2)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(result + '\n', encoding='utf8')
    print(result)
