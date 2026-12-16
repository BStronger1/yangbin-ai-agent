"""One frozen candidate, 50 sequential batches, ten independent worktrees per batch."""
import concurrent.futures
import fcntl
import hashlib
import json
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import time

import run as paired
import terminal_sources
import terminal_turn
from grade_overlay import cache_path, lower_for

ROOT = Path(__file__).resolve().parent
ORIGINAL = paired.ORIGINAL
ARM = "candidate"
SCRATCH = Path("/tmp") / ("swe-full-20261110-v2-" + str(os.getuid()))
MODEL = "deepseek-v4.1-flash-1017"
read, publish = paired.read, paired.publish


def configure():
    paired.HERE, paired.SCRATCH = ROOT, SCRATCH
    terminal_sources.INPUTS = terminal_turn.INPUTS = ROOT / "inputs"
    terminal_sources.CACHE = terminal_turn.CACHE = ROOT / "objects"
    for path in (SCRATCH, SCRATCH / ARM):
        path.mkdir(mode=0o700, exist_ok=True)
        st = path.lstat()
        assert stat.S_ISDIR(st.st_mode) and st.st_uid == os.getuid() and not st.st_mode & 0o077


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream,"sha256").hexdigest()


def inner(case, lower, temp):
    from grade_turing import grade
    upper, work, view = (Path(temp)/name for name in ("upper","work","view"))
    for p in (upper,work,view):
        p.mkdir()
    subprocess.run(["mount","-t","overlay","overlay","-o",
                    f"userxattr,lowerdir={lower},upperdir={upper},workdir={work}",view], check=True)
    try:
        grade(case,"client",ROOT/ARM/"attempts"/case/"prediction.diff",
              prepared_root=view,results_root=ROOT/ARM/"results")
    finally:
        subprocess.run(["umount",view],check=True)


def verify(case):
    attempt = ROOT/ARM/"attempts"/case
    verdict = read(attempt/"verdict.json")
    receipt = read(attempt/"receipt.json")
    assert receipt["instance_id"] == case and receipt["model"] == MODEL
    report = (ROOT/verdict["report"]).resolve()
    assert report.is_relative_to(ROOT/ARM/"results"/case)
    assert digest(attempt/"prediction.diff") == receipt["sha256"] == digest(report.parent/"prediction.diff")
    assert (report.parent/"tests.log").stat().st_size > 0
    data = read(report)[case]
    assert data.get("tests_status") or (report.parent/"candidate-crash.json").exists()
    assert type(data["resolved"]) is bool and verdict["resolved"] is data["resolved"]
    return verdict


def grade_case(case, lower):
    attempt = ROOT/ARM/"attempts"/case
    result = ROOT/ARM/"results"/case
    env = {"PYTHONPATH":str(ORIGINAL/"scoring-only.zip"),"HOME":str(Path.home()),"PATH":os.environ["PATH"]}
    # A repeated grader run always consumes the original sealed prediction.
    for retry in range(2):
        reports = sorted(result.glob("client-*/report.json"))
        if reports:
            break
        with tempfile.TemporaryDirectory(dir=cache_path()) as temp, (attempt/"grading.log").open("ab") as log:
            proc = subprocess.run(["unshare","--user","--map-root-user","--mount","--propagation","private",
                sys.executable,__file__,"inner",case,lower,temp],stdout=log,stderr=subprocess.STDOUT,env=env)
        if proc.returncode == 0:
            break
    reports = sorted(result.glob("client-*/report.json"))
    if not reports:
        raise RuntimeError("Missing official report for " + case)
    report = reports[-1]
    verdict = dict(case=case, resolved=read(report)[case]["resolved"], report=str(report.relative_to(ROOT)))
    publish(attempt/"verdict.json",verdict)
    verify(case)


def dispatch(case, rows):
    attempt = ROOT/ARM/"attempts"/case
    if (attempt/"verdict.json").exists():
        return verify(case)
    cache = cache_path()
    with (cache/(case+".lock")).open("a") as lock:
        fcntl.flock(lock,fcntl.LOCK_EX)
        lower = lower_for(case)
        try:
            os.environ["SWE_PUBLIC_TEST_ROOTFS"] = str(lower)
            assert lower.is_dir() and not lower.is_symlink() and lower.parent == cache
            row, source = terminal_sources.case_manifest(case)
            public_auth = {entry["path"]:entry["sha256"] for entry in source["manifest"]
                           if row["repo"]=="django/django" and entry["kind"]=="file"
                           and entry["path"].startswith("django/contrib/auth/")}
            trusted = ROOT/"public-test-manifests"/(case+".json")
            trusted.parent.mkdir(exist_ok=True)
            publish(trusted,public_auth)
            os.environ["SWE_PUBLIC_SOURCE_MANIFEST"] = str(trusted)
            for retry in range(2):
                try:
                    paired.solve(rows[case],ARM)
                    break
                except RuntimeError:
                    if retry or not (attempt/"outcome.json").is_file():
                        raise
                    outcome = read(attempt/"outcome.json")
                    if outcome["successfulRequests"] or (attempt/"receipt.json").exists():
                        raise
                    events = [json.loads(line) for line in (attempt/"events.jsonl").read_bytes().splitlines()]
                    if any(e["type"]=="tool_end" for e in events):
                        raise
                    # Only retry a transport failure before the model has done any work.
                    if outcome.get("error") not in {"Connection error.","Request timed out."}:
                        raise
                    saved = ROOT/ARM/"transport-start-failures"/case/str(time.time_ns())
                    saved.parent.mkdir(parents=True,exist_ok=True)
                    attempt.rename(saved)
                    time.sleep(10)
            grade_case(case,lower)
        finally:
            if lower.is_dir() and not lower.is_symlink() and lower.parent == cache and lower.name.startswith(case+"-"):
                with tempfile.TemporaryDirectory(dir=cache) as obsolete:
                    lower.rename(Path(obsolete)/"lower")
    return verify(case)


def main():
    os.umask(0o077)
    if len(sys.argv)>1 and sys.argv[1]=="inner":
        inner(*sys.argv[2:])
        return
    configure()
    manifest = read(ROOT/"manifest.json")
    rows = {x["instance_id"]:x for x in read(ROOT/"inputs/queue.json")}
    if len(sys.argv)>1 and sys.argv[1]=="case":
        dispatch(sys.argv[2],rows)
        return
    cases = manifest["order"]
    assert len(cases)==len(set(cases))==len(rows)==500 and set(cases)==set(rows)
    assert manifest["model"]==MODEL and digest(ORIGINAL/"final-results.json")==manifest["previousReportSha256"]
    for name,sha in manifest["files"].items():
        assert digest(ROOT/name)==sha, name
    previous = {r["case"]:r["resolved"] for r in read(ORIGINAL/"final-results.json")["results"]}
    assert set(previous)==set(cases) and sum(previous.values())==284
    lock = (ROOT/"full.lock").open("a")
    fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    results = []
    def run_one(case):
        with (ROOT/"workers"/(case+".log")).open("ab") as log:
            subprocess.run([sys.executable,__file__,"case",case],stdout=log,stderr=subprocess.STDOUT,check=True)
        return verify(case)
    (ROOT/"workers").mkdir(exist_ok=True)
    for index in range(0,len(cases),10):
        batch = cases[index:index+10]
        publish(ROOT/"progress.json",dict(batch=index//10+1,formallyGraded=len(results),cases=batch))
        with concurrent.futures.ThreadPoolExecutor(max_workers=10) as pool:
            verdicts = list(pool.map(run_one,batch))
        for verdict in verdicts:
            results.append(dict(**verdict,baselineResolved=previous[verdict["case"]]))
        publish(ROOT/"progress.json",dict(batch=index//10+1,formallyGraded=len(results),completed=batch))
    rescued = sum(x["resolved"] and not x["baselineResolved"] for x in results)
    regressed = sum(x["baselineResolved"] and not x["resolved"] for x in results)
    resolved = sum(x["resolved"] for x in results)
    assert resolved == 284 + rescued - regressed and len(results)==len({x["case"] for x in results})==500
    publish(ROOT/"full-results.json",dict(model=MODEL,graded=500,resolved=resolved,baselineResolved=284,
        rescued=rescued,regressed=regressed,candidateManifest=digest(ROOT/"manifest.json"),results=results))


if __name__=="__main__":
    main()
