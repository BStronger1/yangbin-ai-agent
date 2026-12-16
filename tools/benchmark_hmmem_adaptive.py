"""Iter 07: standard library driver for the actual warm Java rankers (run scoped Maven tests first)."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import random
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
PROBE = 'com.yangbin.yangbinaiagent.memory.HmmemAdaptiveProbe'
ARMS = ('flat_bm25', 'static_two_hop', 'hmmem_adaptive_gate')
SCENARIOS = ('directLookup', 'causalMultiHop', 'temporalUpdate')
SEED = 70127
# Different entity vocabularies and prompt families. No case or corpus is reused between folds.
ROOTS = {
    'dev': 'Cedar Maple Fir Birch Alder Ash Palm Oak Coral Reef Shell Shore Tide Sail Lake Brook Ember Flint Coal Iron Tin Silver Brass Steel',
    'test': ('Onyx Quartz Agate Beryl Jade Opal Ruby Garnet Pearl Topaz Amber Jasper Emerald Coralite Zircon Sapphire '
             'Panda Tiger Zebra Fox Otter Lynx Wolf Mole Seal Yak Koala Badger Rabbit Moose Marten Beaver '
             'Paris Oslo Riga Kyoto Lima Boston Rome Austin Quito Milan Hanoi Tokyo Busan London Lisbon Delhi')
}
PROMPTS = {
    'dev': (['{}', 'lookup {}'], ['why {}', '{} 依赖', 'impact of {}', '{} 因果'],
            ['latest {}', 'current {}', '{} 目前', '{} 最新']),
    'test': (['{}', '`{}`', 'find {}', '{} 配置'],
             ['{} 的原因', 'chain behind {}', '为什么 {}', 'trace {}', '{} 导致什么', '{} 影响', '{} depends on what', 'because of {}'],
             ['现在 {}', '{} changed', '{} 之前', 'history of {}', '{} migrated', '{} 变更', 'active {}', '{} 更新'])
}
OLD, MID, NEW = ('2025-01-01T00:00:00Z', '2025-11-01T00:00:00Z', '2026-01-01T00:00:00Z')


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, ensure_ascii=False).encode()).hexdigest()


def make_case(split, scenario, name, index):
    rng = random.Random(f'{SEED}:{name}')
    root = name + rng.choice(['Console', 'Engine', 'Portal', 'Service'])
    # Opaque alternatives and endpoints; never encode rank, role or answers in row IDs.
    def token():
        return 'X' + rng.randbytes(5).hex()

    relay, end, answer, stale, decoy, conflict = [token() for _ in range(6)]
    rows, supports, obsolete = [], [], []

    def add(key, body, time=NEW):
        row_id = rng.randbytes(8).hex()
        rows.append([row_id, key, body, time])
        return row_id

    prompt = PROMPTS[split][scenario]
    query = prompt[index % len(prompt)].format(root)
    pieces = ' '.join(re.findall('[A-Z][a-z]+', root)).lower()
    if scenario == 0:
        gold = add(root, f'uses {answer} via {relay}')
        add('backup', f'{relay} depends on {end}')
        add('fallback', f'{end} uses {decoy}')
        if index % 3:
            add('manual', f'{root} {root} reference')
    elif scenario == 1:
        supports.append(add(root, f'depends on {relay} because of routing'))
        supports.append(add('adapter', f'{relay} uses {end}'))
        gold = add('policy', f'{end} caused {answer}')
        if index % 4 == 0:  # strong one-hop distractor
            add('dashboard', f'{root} uses {decoy}')
        if index % 4 == 2:  # ambiguous competing two-hop branch
            add('telemetry', f'{relay} depends on {decoy}')
            add('rotation', f'{decoy} because of {token()}')
    else:
        obsolete.append(add(root + '.old', f'{root} {root} uses {stale} via {relay}', OLD))
        obsolete.append(add(root + '.v2', f'{root} uses {decoy}', MID))
        gold = add(root + '.new', f'migrated to {answer}')
        add('shadow', f'{relay} uses {end}', OLD)
        if index % 3:
            add('manual', f'{root} {root} {root} reference', MID)
    # Every corpus has an obsolete trap and an unresolved equal-time contradiction.
    # Both contradictory statements are off-topic, not an implicit preference label.
    if scenario != 2:
        obsolete.append(add(stale + '.old', f'{pieces} via {token()}', OLD))
        add(stale + '.new', f'updated to {token()}')
    hint = pieces if index % 3 == 1 else name.lower()
    pair = [add(conflict + '.old', f'{hint} logging is enabled', MID),
            add(conflict + '.new', f'{hint} logging is disabled', MID)]
    add('index', pieces + ' reference', MID)
    add('report', name.lower() + ' report', OLD)
    for _ in range(3):
        add(token(), 'uses ' + token(), rng.choice([OLD, MID, NEW]))
    rng.shuffle(rows)
    assert answer.lower() not in query.lower() and len({r[0] for r in rows}) == len(rows)
    if scenario == 1:
        assert all(x.lower() not in query.lower() for x in (relay, end))
        def words(text):
            expanded = re.sub(r'([a-z])([A-Z])', r'\1 \2', text)
            return set(re.findall('[a-z0-9]+', (text + ' ' + expanded).lower()))
        for row_id, key, text, _ in rows:
            if row_id in (gold, supports[1]):
                assert not words(query).intersection(words(key + ' ' + text))
    return dict(id=digest(name)[:10], split=split, scenario=SCENARIOS[scenario], query=query,
                rows=rows, gold=gold, support=supports, obsolete=obsolete, unresolved=pair)


def dataset():
    cases = []
    for split, names in ROOTS.items():
        size = 8 if split == 'dev' else 16
        assert len(names.split()) == size * 3
        fold = [make_case(split, i // size, name, i % size) for i, name in enumerate(names.split())]
        random.Random(SEED).shuffle(fold)
        cases.extend(fold)
    assert len({c['id'] for c in cases}) == len({c['query'] for c in cases}) == 72
    ids = [row[0] for c in cases for row in c['rows']]
    assert len(set(ids)) == len(ids)
    return cases


def evaluate(cases):
    # Only unlabelled TSV crosses into the JVM. One process, no Spring, no configuration or network.
    payload = []
    for case in cases:
        payload.extend([case['query'], str(len(case['rows']))])
        payload.extend('\t'.join(row) for row in case['rows'])
    paths = [ROOT / 'target' / d for d in ('classes', 'test-classes')]
    for path, name in [(paths[0], 'HmmemLiteGraph'), (paths[0], 'MemoryService'), (paths[1], 'HmmemAdaptiveProbe')]:
        relative = Path('com/yangbin/yangbinaiagent/memory') / name
        source = ROOT / 'src' / ('main' if path.name == 'classes' else 'test') / 'java' / relative.with_suffix('.java')
        binary = path / relative.with_suffix('.class')
        if not binary.exists() or binary.stat().st_mtime < source.stat().st_mtime:
            raise SystemExit('Missing or outdated classes. Run the Iter 07 offline Maven test command first.')
    result = subprocess.run(['java', '-cp', os.pathsep.join(map(str, paths)), PROBE],
                            input='\n'.join(payload) + '\n', encoding='utf8', stdout=subprocess.PIPE, check=True, timeout=90)
    lines = result.stdout.splitlines()
    assert len(lines) == len(cases) * len(ARMS)
    for idx, case in enumerate(cases):
        valid = {r[0] for r in case['rows']}
        case['results'] = {}
        for j, arm in enumerate(ARMS):
            mode, elapsed, *raw = lines[idx * 3 + j].split()
            paths = [s.split(',') for s in raw]
            top = [p[-1] for p in paths]
            assert len(set(top)) == len(top) <= 3 and all(set(p) <= valid for p in paths)
            rank = top.index(case['gold']) + 1 if case['gold'] in top else None
            if case['scenario'] == 'causalMultiHop' and rank:
                assert arm != 'flat_bm25' and paths[rank - 1] == case['support'] + [case['gold']]
            noise = set(top) - {case['gold']} - set(case['support'])
            case['results'][arm] = dict(mode=mode, paths=paths, rank=rank, latency_ns=int(elapsed),
                noise_count=len(noise), stale=bool(set(top).intersection(case['obsolete'])),
                stale_path=any(set(p).intersection(case['obsolete']) for p in paths),
                conflict_hit=bool(set(top).intersection(case['unresolved'])))
        fixed, gated = [case['results'][a] for a in ARMS[1:]]
        case['gate_mismatch'] = gated['mode'] != case['scenario']
        delta = (fixed['rank'] or 4) - (gated['rank'] or 4)
        case['vs_static'] = 'gain' if delta > 0 else 'loss' if delta < 0 else 'tie'


def metrics(cases, arm):
    runs = [c['results'][arm] for c in cases]
    n = len(runs)
    def rate(total):
        return round(total / n, 6)
    return {'n': n, 'recall@3': rate(sum(bool(r['rank']) for r in runs)),
            'mrr@3': rate(sum(1 / r['rank'] for r in runs if r['rank'])),
            'noise_rate': rate(sum(r['noise_count'] > 0 for r in runs)),
            'noise_per_query': rate(sum(r['noise_count'] for r in runs)),
            'conflict_hit_rate': rate(sum(r['conflict_hit'] for r in runs)),
            'old_fact_zero_pollution_rate': rate(sum(not r['stale'] for r in runs)),
            'clean_path_rate': rate(sum(not r['stale_path'] for r in runs)),
            'p95_ms': sorted(r['latency_ns'] for r in runs)[math.ceil(n * .95) - 1] / 1e6}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    cases = dataset()
    report = dict(seed=SEED, dataset_sha256=digest(cases), runner=PROBE, cases=cases,
                  timing='warm index; 3 warmups then median of 9 rotating JVM calls; nearest-rank p95; excludes IO',
                  noise='any top-3 hit outside gold and labelled chain support',
                  pollution='obsolete top-3 endpoint; clean_path_rate also checks intermediate IDs')
    evaluate(cases)
    for split in ROOTS:
        fold = [c for c in cases if c['split'] == split]
        report[split] = dict(n=len(fold), gate_mismatches=[c['id'] for c in fold if c['gate_mismatch']],
                            vs_static={k: [c['id'] for c in fold if c['vs_static'] == k] for k in ('gain','tie','loss')})
        for scenario in (*SCENARIOS, 'overall'):
            group = [c for c in fold if scenario == 'overall' or c['scenario'] == scenario]
            report[split][scenario] = {arm: metrics(group, arm) for arm in ARMS}
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf8')
    print(json.dumps(report['test'], indent=2))


if __name__ == '__main__':
    main()
