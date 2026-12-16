"""Iter 09: fixed offline fixtures against the Maven-built Java verifier. Standard library only."""
import argparse
import base64
from collections import Counter
import hashlib
import json
import math
import os
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[1]
PROBE = 'com.yangbin.yangbinaiagent.rag.ClaimGroundingProbe'
STATUSES = ('SUPPORTED', 'PARTIAL', 'CONTRADICTED', 'UNSUPPORTED')
GRID = '|服务|P95 (ms)|P99 (ms)|\n|---|---|---|\n|订单|49|95|\n|支付|81|180|'


def fixtures():
    rows = []

    def add(label, family, claim, source):
        rows.append(dict(expected=label, family=family, answer=claim, chunks=[source]))

    for name, metric, value in [('订单', 'P95', '49ms'), ('账单', 'P99', '102.5ms'), ('检索', '召回率', '92%'),
                                ('入口', '吞吐量', '1,200'), ('缓存', '容量', '32GB'), ('备份', '成本', '120元'),
                                ('存储', '上限', '70TB'), ('登录', '成功率', '99.7%'), ('搜索', '错误率', '0.7%'),
                                ('导出', '超时', '10秒')]:
        text = f'{name}的{metric}为{value}'
        add('SUPPORTED', 'quantity', text + '。[资料1]', text + '。日志已禁用。')
    for text in ['登录服务未启用', '网关允许查询', '日志已禁用', '禁止导出', '备份已开启', '用户可查看公开记录',
                 'Delta is disabled', 'Atlas supports offline sync', '审计服务已启用', '网关禁止匿名访问']:
        add('SUPPORTED', 'predicate', text + '[1]', text)
    for text in ['订单 P95 49ms', '订单 P99 95ms', '支付 P95 81ms', '支付 P99 180ms']:
        add('SUPPORTED', 'cell', text + '[1]', GRID)
    for claim, source in [('检索支持离线模式', '检索系统支持离线模式与分段索引'), ('服务部署在本地', '服务部署在本地机房'),
                          ('Atlas stores backups', 'Atlas stores encrypted backups'), ('支付 P95 为 49ms', '支付 P95 为 49ms，P99 为 180ms'),
                          ('导出已关闭', '导出已禁用'), ('系统支持断网使用', '系统可以离线运行')]:
        add('SUPPORTED', 'paraphrase_or_subset', claim + '[1]', source)

    for claim, source in [('订单 P95 为 180ms', '订单 P95 为 49ms，订单 P99 为 180ms'), ('Atlas latency 45s', 'Atlas latency 45ms'),
                          ('命中率为 88%', '命中率为 78%'), ('存储上限为 36GB', '存储上限为 32GB'),
                          ('账单成本为 120元', '账单成本为 12元'), ('检索配额为 19', '检索配额为 12')]:
        add('CONTRADICTED', 'numeric_swap', claim + '[1]', source)
    for claim, source in [('登录服务已启用', '登录服务未启用'), ('审计已开启', '审计已关闭'), ('允许外发', '禁止外发'),
                          ('网关禁止查询', '网关允许查询'), ('Delta is enabled', 'Delta is disabled'),
                          ('Upload is allowed', 'Upload is not allowed')]:
        add('CONTRADICTED', 'polarity', claim + '[1]', source)
    for text in ['订单 P95 81ms', '订单 P99 180ms', '支付 P95 49ms', '订单 P95 95ms', '支付 P99 81ms', '支付 P95 180ms']:
        add('CONTRADICTED', 'cell_swap', text + '[1]', GRID)
    add('CONTRADICTED', 'implicit', '目录接受写入[1]', '目录只读')
    add('CONTRADICTED', 'implicit', '备份数据永久保留[1]', '备份数据在三天后自动清理')

    for marker in ['', '[0]', '[2]', '[资料3]', '[1][4]', '[9999999999999999999999]', '[abc]', '[-1]']:
        add('UNSUPPORTED', 'missing_or_invalid_citation', '日志已启用' + marker, '日志已启用')
    for text in ['飞船进入轨道', '仓库位于上海', '订单 P95 为 49ms', '天气晴朗', '文档支持导入',
                 '招聘仍在进行', '支付允许退款', '周一发布新版', 'Mars is red', 'Delta is enabled']:
        add('UNSUPPORTED', 'irrelevant', text + '[1]', '本地缓存容量为 32GB')
    add('UNSUPPORTED', 'unsupported_modifier', 'Atlas always stores encrypted backups[1]', 'Atlas stores backups')
    add('UNSUPPORTED', 'unsupported_modifier', '部署服务支持完全自动恢复[1]', '部署服务支持恢复')

    def pair(conflict, family, left, right):
        rows.append(dict(expected='CONFLICT' if conflict else 'CLEAR', family=family, answer='', chunks=[left, right]))

    for left, right in [('支付 P95 为 49ms', '支付 P95 为 180ms'), ('网关成功率为99%', '网关成功率为91%'),
                        ('Atlas latency 18ms', 'Atlas latency 19ms'), ('日志已禁用', '日志已启用'),
                        ('网关禁止外发', '网关允许外发'), ('Delta is enabled', 'Delta is disabled'),
                        (GRID, GRID.replace('49', '60')), (GRID, GRID.replace('180', '150'))]:
        pair(True, 'explicit', left, right)
    pair(True, 'implicit', '目录只读', '目录接受写入')
    pair(True, 'implicit', '节点没有接入网络', '节点处于联网状态')
    for left, right in [('网关 P95 为 49ms', '网关 P95 为 49.0 毫秒'), ('订单 P95 为 49ms', '支付 P95 为 180ms'),
                        ('订单 P95 为 49ms', '订单 P99 为 180ms'), ('登录已开启', '登录已启用'),
                        ('备份已开启', '日志已禁用'), ('网关禁止外发', '网关允许查询'), ('Export is allowed', 'Export is allowed'),
                        (GRID, GRID), (GRID, GRID.replace('49', '49.00')), (GRID, GRID.replace('订单', '退款').replace('49', '81'))]:
        pair(False, 'consistent_or_distinct', left, right)
    if Counter(r['expected'] for r in rows) != dict(SUPPORTED=30, CONTRADICTED=20, UNSUPPORTED=20, CONFLICT=10, CLEAR=10):
        raise RuntimeError('Unexpected fixture distribution')
    return rows


def measure(rows):
    paths = [ROOT / 'target' / d for d in ('classes', 'test-classes')]
    for name in ('ClaimGroundingVerifier', 'CitationVerifier', 'HybridRetrievalEngine', 'ClaimGroundingProbe'):
        test = name.endswith('Probe')
        rel = Path('com/yangbin/yangbinaiagent/rag') / name
        source = ROOT / 'src' / ('test' if test else 'main') / 'java' / rel.with_suffix('.java')
        binary = paths[int(test)] / rel.with_suffix('.class')
        if not binary.exists() or binary.stat().st_mtime_ns < source.stat().st_mtime_ns:
            raise SystemExit('Missing or stale Java classes. Run the Iter 09 scoped offline Maven tests first.')
    inputs = ['\t'.join(base64.b64encode(s.encode()).decode('ascii') for s in [r['answer'], *r['chunks']]) for r in rows]
    # One warm-up pass; time only verifier.verify in the JVM, not startup, decoding or serialization.
    result = subprocess.run(['java', '-cp', os.pathsep.join(map(str, paths)), PROBE], cwd=ROOT, timeout=90,
                            input='\n'.join(inputs * 2) + '\n', stdout=subprocess.PIPE, encoding='utf8', check=True)
    lines = result.stdout.splitlines()
    if len(lines) != 2 * len(rows):
        raise RuntimeError('Probe response count mismatch')
    for i, row in enumerate(rows):
        ns, status, kinds = lines[i + len(rows)].split('\t')
        if lines[i].split('\t')[1:] != [status, kinds]:
            raise RuntimeError('Non-deterministic result')
        if row['answer']:
            if status not in STATUSES:
                raise RuntimeError(f'Expected exactly one claim in {i + 1}, got {status}')
            predicted = status
        else:
            predicted = 'CONFLICT' if kinds else 'CLEAR'
        row.update(id=i + 1, predicted=predicted, kinds=kinds.split(',') if kinds else [], elapsedNs=int(ns))


def binary(rows, positives):
    matrix = Counter(('t' if (r['expected'] in positives) == (r['predicted'] in positives) else 'f') +
                     ('p' if r['predicted'] in positives else 'n') for r in rows)
    tp, fp, fn, tn = (matrix[k] for k in ('tp', 'fp', 'fn', 'tn'))
    return dict(tp=tp, fp=fp, fn=fn, tn=tn, precision=tp / max(1, tp + fp), recall=tp / max(1, tp + fn),
                f1=2 * tp / max(1, 2 * tp + fp + fn), positives=sorted(positives))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--out', type=Path, default=ROOT / 'target/v100-iter09-claim-grounding-benchmark.json')
    args = parser.parse_args()
    rows = fixtures()
    digest = hashlib.sha256(json.dumps(rows, sort_keys=True, ensure_ascii=False).encode()).hexdigest()
    measure(rows)
    claims = [r for r in rows if r['answer']]
    pairs = [r for r in rows if not r['answer']]
    ns = sorted(r['elapsedNs'] for r in rows)
    report = dict(taskId='GROUNDING-CLAIMS-001', fixtureSha256=digest, total=len(rows),
                  distribution=Counter(r['expected'] for r in rows),
                  hallucination=binary(claims, {'CONTRADICTED', 'UNSUPPORTED'}),
                  contradictionOnly=binary(claims, {'CONTRADICTED'}), crossDocument=binary(pairs, {'CONFLICT'}),
                  confusion={s: Counter(r['predicted'] for r in claims if r['expected'] == s) for s in STATUSES},
                  timing=dict(throughputPerSecond=len(ns) * 1e9 / sum(ns), p95Ms=ns[math.ceil(.95 * len(ns)) - 1] / 1e6,
                              scope='Warm Java verify only, serial; 90 warmup + 90 measured; nearest-rank P95'),
                  limitations='Synthetic local rules, not NLI. PARTIAL is not a positive alert; no PARTIAL gold cases.',
                  errors=[r['id'] for r in rows if r['expected'] != r['predicted']])
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(dict(report, cases=rows), ensure_ascii=False, indent=2) + '\n', encoding='utf8')
    print(json.dumps(report, indent=2))


if __name__ == '__main__':
    main()
