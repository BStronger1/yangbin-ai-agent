"""Check every paired verdict against the sealed patch and its harness report."""
import hashlib
import json
import sys
from collections import Counter
from pathlib import Path


def read(path):
    return json.loads(path.read_bytes())


def write_report(root):
    manifest = read(root / "manifest.json")
    pairs = read(root / "paired-results.json")
    model = manifest["model"]
    comparison = {row["case"]: row for row in pairs["results"]}
    cases = [row["case"] for row in manifest["cases"]]
    assert len(cases) == len(set(cases)) == len(pairs["results"]) == 12
    assert set(cases) == set(comparison) and model == pairs["model"]
    flips = Counter()
    historical = Counter()
    passed = Counter()
    rows = []
    groups = {"pass":"原已通过","empty":"原空补丁","nonempty-fail":"原非空未通过"}
    for record in manifest["cases"]:
        case = record["case"]
        row = comparison[case]
        assert row["previousResolved"] is record["previousResolved"]
        result = {}
        links = []
        commits = []
        for arm in ("control","treatment"):
            attempt = root / arm / "attempts" / case
            receipt = read(attempt / "receipt.json")
            assert receipt["instance_id"] == case and receipt["model"] == model
            commits.append(receipt["base_commit"])
            prediction = (attempt/"prediction.diff").read_bytes()
            assert receipt["sha256"] == hashlib.sha256(prediction).hexdigest()
            assert read(attempt/"outcome.json")["successfulRequests"] > 0
            verdict = read(attempt/"verdict.json")
            assert row[arm] == verdict
            path = (root/verdict["report"]).resolve()
            assert path.is_relative_to((root/arm/"results"/case).resolve())
            evaluated = read(path)[case]
            assert (path.parent/"prediction.diff").read_bytes() == prediction
            assert (path.parent/"tests.log").stat().st_size > 0
            assert evaluated.get("tests_status") or (path.parent/"candidate-crash.json").is_file()
            result[arm] = evaluated["resolved"]
            assert type(result[arm]) is bool and verdict["resolved"] is result[arm]
            passed[arm] += result[arm]
            links.append("[" + ("通过" if result[arm] else "未通过") + "](" + verdict["report"] + ")")
        assert commits[0] == commits[1]
        old, new = result["control"], result["treatment"]
        flips[(old,new)] += 1
        historical[(record["previousResolved"],new)] += 1
        change = "救回" if new and not old else "退化" if old and not new else "两版通过" if new else "两版未通过"
        rows.append(f"| {case} | {groups[record['stratum']]} | {links[0]} | {links[1]} | {change} |")
    rescued, regressed = flips[(False,True)], flips[(True,False)]
    assert (pairs["rescued"],pairs["regressed"]) == (rescued,regressed)
    lines = ["# SWE-bench Verified 同题对照","",f"固定模型 `{model}`。Turing 对冻结的 12 个实例完成了 24 次独立求解和正式评分。",
        "",f"控制版通过 {passed['control']}/12，改进版通过 {passed['treatment']}/12。救回 {rescued} 题，退化 {regressed} 题，净变化 {rescued-regressed:+d} 题。",
        "", "控制版与改进版分别从相同的基准提交开始，交替先后顺序，共用模型、请求预算、运行时限和评分镜像。求解输入为原始 issue 与完整仓库工作树。网关凭据保存在本机，Turing 经 SSH 转发请求。",
        "", "| 实例 | 历史分组 | 本次控制版 | 本次改进版 | 配对结果 |","|---|---|---|---|---|",*rows,"",
        f"与历史 500 题那一轮的同一批实例相比，改进版从未通过变为通过 {historical[(False,True)]} 题，从通过变为未通过 {historical[(True,False)]} 题。历史分组各抽 4 题；本次每题每版各求解一次，结果只覆盖这 12 题。",""]
    (root/"逐题对照.md").write_text("\n".join(lines),encoding="utf-8")
    print(json.dumps(dict(control=passed["control"],treatment=passed["treatment"],rescued=rescued,
                         regressed=regressed,historicalRescued=historical[(False,True)],
                         historicalRegressed=historical[(True,False)])))


if __name__ == "__main__":
    write_report(Path(sys.argv[1]))
