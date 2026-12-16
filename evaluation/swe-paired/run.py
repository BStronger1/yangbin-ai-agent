"""Run on Turing. The issue and repository are the only solver inputs."""
import argparse
import concurrent.futures
import fcntl
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import stat

HERE = Path(__file__).resolve().parent
ORIGINAL = Path.home() / "swe-client-500-20261107"
NODE = Path.home() / "apps/yangbin-ai-agent/runtime/node-v22.19.0-linux-x64/bin/node"
SCRATCH = Path("/tmp") / ("swe-pair-20261109-v1-" + str(os.getuid()))
sys.path.insert(0, str(ORIGINAL))
from terminal_sources import prepare
from terminal_turn import snapshot, issue_prompt, ISSUE_FILE


def read(path):
    return json.loads(path.read_bytes())


def publish(path, data):
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(data, indent=2) + "\n")
    temp.replace(path)


def solve(row, arm):
    case = row["instance_id"]
    parent = SCRATCH / arm
    output = HERE / arm / "attempts" / case
    output.mkdir(parents=True, exist_ok=True)
    if (output / "receipt.json").is_file():
        return
    if (output / "started.json").exists() and not (output / "outcome.json").exists():
        raise RuntimeError("Interrupted solver; inspect its session and worktree before resumption")
    prepare(case, workspace_parent=parent)
    workspace = parent / case
    prompt = issue_prompt(row)
    state = {"session":arm + "-" + case}
    if prompt != row["problem_statement"]:
        state["issueFile"] = ISSUE_FILE
        issue = workspace / ISSUE_FILE
        if not issue.exists():
            with issue.open("x") as stream:
                stream.write(row["problem_statement"])
        assert issue.read_bytes() == row["problem_statement"].encode("utf-8")
    if not (output / "outcome.json").is_file():
        (output / "issue.txt").write_text(prompt)
        publish(output / "started.json", {"case":case,"arm":arm})
        with (output / "runtime.log").open("ab") as log:
            subprocess.run([NODE, HERE/"solve.mjs", HERE/arm, workspace, output], check=True,
                           stdout=log, stderr=subprocess.STDOUT,timeout=950)
    outcome = read(output / "outcome.json")
    if not outcome["successfulRequests"]:
        raise RuntimeError("No successful model request; see outcome.json")
    snapshot(row, dict(state,status=outcome["status"]), workspace, output)


def grade(case, arm):
    root = HERE / arm
    output = root / "attempts" / case
    prediction = output / "prediction.diff"
    assert hashlib.sha256(prediction.read_bytes()).hexdigest() == read(output/"receipt.json")["sha256"]
    verdict = output / "verdict.json"
    if not verdict.is_file():
        # The original grader takes an explicit results root and always creates
        # a fresh writable rootfs. Its controls and image inputs stay immutable.
        code = ("import sys;from pathlib import Path;from grade_turing import grade;"
                "grade(sys.argv[1],'client',Path(sys.argv[2]),results_root=Path(sys.argv[3]))")
        with (output / "grading.log").open("ab") as log:
            subprocess.run([sys.executable,"-c",code,case,prediction,root/"results"],
                           cwd=ORIGINAL, check=True, stdout=log,stderr=subprocess.STDOUT,
                           env={"PATH":os.environ["PATH"],"HOME":str(Path.home()),
                                "PYTHONPATH":str(ORIGINAL/"scoring-only.zip")})
        reports = sorted((root/"results"/case).glob("client-*/report.json"))
        report = reports[-1]
        assert (report.parent/"prediction.diff").read_bytes() == prediction.read_bytes()
        data = read(report)[case]
        assert data.get("tests_status") or (report.parent/"candidate-crash.json").is_file()
        publish(verdict,{"resolved":data["resolved"],"report":str(report.relative_to(HERE))})
    return read(verdict)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--prepare",action="store_true")
    args = parser.parse_args()
    os.umask(0o077)
    manifest = read(HERE/"manifest.json")
    SCRATCH.mkdir(mode=0o700,exist_ok=True)
    metadata = SCRATCH.lstat()
    assert stat.S_ISDIR(metadata.st_mode) and metadata.st_uid == os.getuid() and not metadata.st_mode & 0o077
    for arm in ("control","treatment"):
        (SCRATCH/arm).mkdir(exist_ok=True)
        for name, digest in read(HERE/arm/"hashes.json").items():
            assert hashlib.sha256((HERE/arm/name).read_bytes()).hexdigest() == digest
    assert hashlib.sha256((ORIGINAL/"final-results.json").read_bytes()).hexdigest() == manifest["previousReportSha256"]
    rows = {row["instance_id"]:row for row in read(ORIGINAL/"terminal-inputs/queue.json")}
    if not args.prepare and not all(os.environ.get(k) for k in ("REPAIR_EVAL_BASE_URL","REPAIR_EVAL_API_KEY")):
        raise SystemExit("Fixed-model evaluation environment is missing")
    lock = (HERE/"run.lock").open("a")
    fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    def pair(index, item):
        case = item["case"]
        order = ["control","treatment"] if index % 2 == 0 else ["treatment","control"]
        for arm in order:
            if args.prepare:
                prepare(case,workspace_parent=SCRATCH/arm)
            else:
                solve(rows[case],arm)
        if not args.prepare:
            return {**item,**{arm:grade(case,arm) for arm in order}}
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
        futures = [pool.submit(pair,i,item) for i,item in enumerate(manifest["cases"])]
        results = [future.result() for future in futures]
    if not args.prepare:
        assert len(results) == len({r["case"] for r in results}) == len(manifest["cases"])
        rescued = sum(not r["control"]["resolved"] and r["treatment"]["resolved"] for r in results)
        regressed = sum(r["control"]["resolved"] and not r["treatment"]["resolved"] for r in results)
        publish(HERE/"paired-results.json", dict(model=manifest["model"],rescued=rescued,regressed=regressed,results=results))


if __name__ == "__main__":
    main()
