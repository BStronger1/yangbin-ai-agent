"""Verify downloaded evidence and publish the historical 500-instance comparison."""
import hashlib
import json
from pathlib import Path
import sys


def read(p):
    return json.loads(p.read_bytes())


def sha(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()


def write(root, baseline):
    run, manifest = read(root/"full-results.json"), read(root/"manifest.json")
    assert sha(root/"manifest.json")==run["candidateManifest"]
    assert sha(baseline)==manifest["previousReportSha256"]
    previous = {r["case"]:r["resolved"] for r in read(baseline)["results"]}
    rows = run["results"]
    assert [r["case"] for r in rows] == manifest["order"]
    assert len(rows)==len(previous)==len(set(manifest["order"]))==500
    assert set(previous)==set(manifest["order"])
    lines=[]
    failed_sessions=passed_after_failure=public_test_cases=public_calls=resumes=0
    for row in rows:
        case=row["case"]
        attempt=root/"candidate/attempts"/case
        receipt = read(attempt/"receipt.json")
        outcome = read(attempt/"outcome.json")
        assert outcome["model"]==manifest["model"] and outcome["successfulRequests"]>0
        if outcome["status"]=="FAILED":
            failed_sessions+=1
            passed_after_failure+=row["resolved"]
        events=[json.loads(line) for line in (attempt/"events.jsonl").read_bytes().splitlines()]
        calls=sum(e.get("type")=="tool_end" and e.get("toolName")=="verify_tests" for e in events)
        public_test_cases+=bool(calls)
        public_calls+=calls
        resumes+=sum(e.get("type")=="context" and e.get("status")=="TRANSPORT_RESUME" for e in events)
        report = (root/row["report"]).resolve()
        assert report.is_relative_to((root/"candidate/results"/case).resolve())
        assert row["resolved"] is read(report)[case]["resolved"]
        assert row["baselineResolved"] is previous[case]
        assert receipt["sha256"]==sha(attempt/"prediction.diff")==sha(report.parent/"prediction.diff")
        assert receipt["model"]==manifest["model"] and receipt["instance_id"]==case
        assert (report.parent/"tests.log").stat().st_size > 0
        old,new = previous[case],row["resolved"]
        change = "救回" if new and not old else "退化" if old and not new else "均通过" if new else "均未通过"
        links = f"[{'通过' if new else '未通过'}]({row['report']})"
        lines.append(f"| {case} | {'通过' if old else '未通过'} | {links} | {change} |")
    rescued=sum(r["resolved"] and not r["baselineResolved"] for r in rows)
    regressed=sum(r["baselineResolved"] and not r["resolved"] for r in rows)
    total=sum(r["resolved"] for r in rows)
    assert run["rescued"]==rescued and run["regressed"]==regressed and run["resolved"]==total==284+rescued-regressed
    report=["# SWE-bench Verified 全量复测","",f"固定模型 `{run['model']}`，50 批，每批 10 个实例，共 500 份正式评分。历史基线通过 284/500（56.8%），本次通过 {total}/500（{total/5:.1f}%）。按实例对应，救回 {rescued} 题、退化 {regressed} 题，净变化 {total-284:+d} 题。",
        "","本次每题独立求解。原始 issue 和完整仓库作为输入，公开测试反馈可供修正，封存补丁后独立评分。历史对照包含早期 12 题桌面试点及后续 488 题。前期诊断和 12 题实验均使用过该基准，各项功能未在这次全量复测中分别消融。","","| 实例 | 历史基线 | 本轮正式评分 | 变化 |","|---|---|---|---|",*lines,""]
    report.extend([f"公开测试工具在 {public_test_cases} 个实例中被调用，共 {public_calls} 次。记录到 {resumes} 次传输续跑。{failed_sessions} 个求解会话以 FAILED 结束，留下的补丁中有 {passed_after_failure} 份通过正式测试。","",
        "运行期间对一条含 CRLF 的长 issue 修正了调度器的字节校验。此问题出现在首次模型请求之前。模型连接中断且尚无成功响应或工具操作时，保留失败记录后恢复；已生成的正式补丁按原件评分。初始清单和调度器保存在 infra-review。",""])
    (root/"全量逐题结果.md").write_text("\n".join(report),encoding="utf-8")
    print(json.dumps(dict(graded=len(rows),resolved=total,rescued=rescued,regressed=regressed)))


if __name__=="__main__":
    write(Path(sys.argv[1]),Path(sys.argv[2]))
