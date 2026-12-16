"""Offline Iter 05 ablation. Generate the fixture here; measure all three strategies in one Node process."""
import argparse
import hashlib
import json
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SEED = "checkout.js"
STATIC = {"order/quote.js": "quoteOrder", "order/validate.js": "validateOrder",
          "money/rates.js": "rateFor", "money/round.js": "roundAmount", "rules/stock.js": "inStock"}
DYNAMIC = {"providers/card.js": "chargeCard"}


def fixture():
    files = {
        SEED: """import {quoteOrder} from './order/quote.js';
import {validateOrder} from './order/validate.js';
export async function checkout(order) {
  validateOrder(order);
  const plugin = await import('./providers/' + order.method + '.js');
  return plugin.default(quoteOrder(order));
}
""",
        "order/quote.js": """import {rateFor} from '../money/rates.js';
import {roundAmount} from '../money/round.js';
export function quoteOrder(order) { return roundAmount(order.price * rateFor(order.currency)); }
""",
        "order/validate.js": """import {inStock} from '../rules/stock.js';
export function validateOrder(order) { if (!inStock(order.sku)) throw Error('sold out'); }
""",
        "money/rates.js": "export function rateFor(currency) { return currency === 'USD' ? 1 : 2; }\n",
        "money/round.js": "export function roundAmount(value) { return Math.round(value * 100) / 100; }\n",
        "rules/stock.js": "export function inStock(sku) { return sku !== 'empty'; }\n",
        "providers/card.js": "export default function chargeCard(amount) { return {amount, paid:true}; }\n",
    }
    for i in range(33):
        topic = "checkout order" if i < 3 else f"dashboard group {i}"
        files[f"reports/view{i:02}.js"] = (
            f"// Historical {topic} report; independent of online processing.\n"
            f"export function view{i:02}(rows) {{\n"
            f"  const visible = rows.filter(row => row.group === {i});\n"
            "  return visible.map(row => ({title: row.title, total: row.count}));\n}\n")
    return files


RUNNER = r"""
import {performance} from 'node:perf_hooks';
import {walk} from './coding-agent/src/repo-nav.mjs';
import {buildSymbolDependencyGraph, extractContextSubgraph} from './coding-agent/src/symbol-graph.mjs';
const [workspace,seed,query] = process.argv.slice(1);
const terms = query.toLowerCase().split(' ');
const render = rows => ({selectedFiles:rows.map(r=>r.path),text:rows.map(r=>`// ${r.path}\n${r.text}`).join('\n')});
async function run(method) {
  if (method==='symbol_graph_2hop') {
    const graph = await buildSymbolDependencyGraph({workspace});
    return extractContextSubgraph({graph,seedFiles:[seed],maxHops:2,maxChars:12000});
  }
  const rows = [];
  for await (const file of walk({workspace})) rows.push(file);
  if (method==='naive_full_repo') return render(rows);
  for (const row of rows) {
    const words = new Set((row.path+' '+row.text).toLowerCase().match(/[a-z]+/g));
    row.score = row.path===seed ? Infinity : terms.filter(t=>words.has(t)).length;
  }
  return render(rows.sort((a,b)=>b.score-a.score).slice(0,6));
}
const methods = ['naive_full_repo','flat_lex_topk','symbol_graph_2hop'];
const results = {};
for (let i=0;i<7;i++) {
  for (const method of methods) {
    const start = performance.now();
    const output = await run(method);
    const elapsed = performance.now()-start;
    if (!i) results[method] = {...output, samples:[]};
    else {
      if (results[method].text!==output.text) throw Error('Non-deterministic prompt');
      results[method].samples.push(elapsed);
    }
  }
  methods.push(methods.shift());
}
console.log(JSON.stringify({node:process.version,results}));
"""


def benchmark():
    import re
    from statistics import median

    files = fixture()
    query = "checkout order quoteOrder validateOrder"
    with tempfile.TemporaryDirectory(prefix="iter05-graph-") as tmp:
        for name, source in files.items():
            path = Path(tmp, name)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(source.encode())
        process = subprocess.run(["node", "--input-type=module", "-e", RUNNER, tmp, SEED, query],
                                 cwd=ROOT, check=True, stdout=subprocess.PIPE, timeout=60)
        data = json.loads(process.stdout)
    results = data["results"]
    full = len(results["naive_full_repo"]["text"])
    for row in results.values():
        text = row.pop("text")
        # A reference at the call site is not a recalled definition.
        hits = [symbol for name, symbol in (STATIC | DYNAMIC).items()
                if name in row["selectedFiles"] and re.search(rf"\b{symbol}\b", text)]
        static_hits = [name for name in STATIC.values() if name in hits]
        row.update(promptChars=len(text), promptBytes=len(text.encode()), compressionRatio=1-len(text)/full,
                   recalledSymbols=hits, staticRecall=len(static_hits)/len(STATIC),
                   dependencyRecall=len(hits)/(len(STATIC)+len(DYNAMIC)),
                   latencyMedianMs=round(median(row["samples"]), 3),
                   latencySamplesMs=[round(x, 3) for x in row.pop("samples")])
    graph = results["symbol_graph_2hop"]
    negative = {"scenario": "runtime string import with order.method=card; no static edge",
                "missedSymbols": [s for s in DYNAMIC.values() if s not in graph["recalledSymbols"]]}
    if len(files) != 40 or graph["staticRecall"] != 1 or not negative["missedSymbols"]:
        raise RuntimeError("Fixture or expected static/dynamic dependency boundary changed")
    return {"task": "CODING-CONTEXT-GRAPH-001", "node": data["node"], "fileCount": len(files),
            "fixtureSha256": hashlib.sha256(json.dumps(files, sort_keys=True).encode()).hexdigest(),
            "seed": SEED, "query": query, "topK": 6, "maxHops": 2, "maxBytes": 12000,
            "staticTargets": STATIC, "dynamicTargets": DYNAMIC, "negativeCase": negative,
            "latencyScope": "Node scan + selection + rendering; 1 warmup, 6 rotating trials; no startup or model",
            "results": results}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=ROOT / "target/v100-iter05-context-graph-benchmark.json")
    args = parser.parse_args()
    report = benchmark()
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    for method, result in report["results"].items():
        print(method, {key: result[key] for key in ("promptChars", "compressionRatio", "staticRecall", "dependencyRecall", "latencyMedianMs")})
