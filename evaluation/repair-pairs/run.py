"""Pair the first delivered patch with the final patch of the same Coding Agent session."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from datetime import datetime, timezone
from uuid import uuid4

HERE = Path(__file__).resolve().parent
PRODUCT = HERE.parent.parent
RUNS = HERE / "runs"
LIMITS = {"requests": 16, "tokens": 320_000, "outputTokens": 1024, "seconds": 180}
INSTRUCTION = (
    "\n修改 subject.py 的 solve 实现，保持函数签名及 test_public.py 不变。"
    "先用 verify_tests 的 pytest 运行 test_public.py 复现，再修改并重跑同一个目标。"
)
ARMS = ("first", "final")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def write_json(path, value):
    temp = path.with_suffix(path.suffix + ".tmp")
    temp.write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n", encoding="utf-8")
    temp.replace(path)


def tree_id(files):
    """Filename and exact UTF-8 contents identify the entire two-file solver baseline."""
    entries = [[name, digest(text.encode("utf-8"))] for name, text in sorted(files.items())]
    return digest(json.dumps(entries, separators=(",", ":")).encode("ascii"))


def toolchain_files():
    paths = [HERE / name for name in ("run.py", "bridge.mjs", "driver.py")]
    paths += list((PRODUCT / "coding-agent/src").rglob("*.mjs"))
    paths += [PRODUCT / "coding-agent" / name for name in ("package.json", "package-lock.json")]
    return {p.relative_to(PRODUCT).as_posix(): digest(p.read_bytes()) for p in sorted(paths)}


def node(action, data=None, timeout=45):
    completed = subprocess.run(
        ["node", str(HERE / "bridge.mjs"), action], input=json.dumps(data),
        text=True, encoding="utf-8", capture_output=True, timeout=timeout, check=False,
    )
    if completed.returncode:
        raise RuntimeError(completed.stderr.strip()[-1400:] or "Node adapter exited without a receipt")
    return json.loads(completed.stdout)


def grade(candidate, checks):
    # The candidate gets input arguments only, and runs on a new, disconnected
    # snapshot. Python on the evaluator host compares the returned JSON with its key.
    with tempfile.TemporaryDirectory(prefix="repair-grade-") as name:
        work = Path(name)
        (work / "subject.py").write_bytes(candidate)
        shutil.copyfile(HERE / "driver.py", work / "driver.py")
        write_json(work / "inputs.json", [entry["args"] for entry in checks])
        transcript = node("grade", {"workspace": str(work)})["transcript"]
    header, _, body = transcript.partition("\n")
    marker = "\nREPAIR_OBSERVATIONS="
    if header != "Exit code: 0" or marker not in "\n" + body:
        return {"status": "UNRESOLVED", "diagnostic": transcript[-1500:]}
    try:
        actual = json.loads(("\n" + body).rsplit(marker, 1)[1])
    except ValueError:
        return {"status": "UNRESOLVED", "diagnostic": "Invalid grader output"}
    if not isinstance(actual, list) or len(actual) != len(checks):
        return {"status": "UNRESOLVED", "diagnostic": "Unexpected observation count"}
    tests = []
    for check, observed in zip(checks, actual):
        expected = check["expected"]
        passed = isinstance(observed, dict) and "value" in observed and (
            json.dumps(observed["value"], sort_keys=True) == json.dumps(expected, sort_keys=True)
        )
        tests.append({"args": check["args"], "expected": expected, "observed": observed, "passed": passed})
    return {"status": "PASS" if all(test["passed"] for test in tests) else "FAIL", "tests": tests}


def audit_arm(output, arm, case):
    root = output / arm
    receipt_file = root / "receipt.json"
    if not receipt_file.is_file():
        return {"status": "UNRESOLVED", "reason": "No completed delivery receipt"}
    receipt = json.loads(receipt_file.read_bytes())
    files = root / "files"
    names = {p.relative_to(files).as_posix() for p in files.rglob("*") if p.is_file()}
    if names != {"subject.py", "test_public.py"} or (files / "test_public.py").read_bytes() != case["publicTest"].encode():
        return {**receipt, "status": "FAIL", "reason": "Delivery violated the single-module task contract"}
    source = (files / "subject.py").read_bytes()
    return {**receipt, "moduleSha256": digest(source), **grade(source, case["hidden"])}


def baseline_files(case):
    return {"subject.py": case["baseline"], "test_public.py": case["publicTest"]}


def calibrate(source, case):
    result = grade(source.encode(), case["hidden"])
    with tempfile.TemporaryDirectory(prefix="repair-public-control-") as name:
        work = Path(name)
        (work / "subject.py").write_bytes(source.encode())
        (work / "test_public.py").write_bytes(case["publicTest"].encode())
        public = node("public-control", {"workspace": name})
        result["public"] = {k: public[k] for k in ("status", "testsRun", "exitCode", "snapshotHash", "targetHash")}
        if public["status"] not in ("PASSED", "FAILED"):
            result["public"]["diagnostic"] = public["diagnostic"]
    return result


def run_case(case, root, mode):
    output = root / case["id"]
    output.mkdir()
    result = {"case": case["id"], "baseline": tree_id(baseline_files(case)), "controls": {}, "arms": {}}
    terminal_error = None
    try:
        for label, source in (("baseline", case["baseline"]), ("reference", case["reference"])):
            result["controls"][label] = calibrate(source, case)
        for label, hidden, public in (("baseline", "FAIL", "FAILED"), ("reference", "PASS", "PASSED")):
            control = result["controls"][label]
            if control["status"] != hidden or control["public"]["status"] != public or not control["public"]["testsRun"]:
                raise RuntimeError("Failed public/hidden calibration: " + label)
        result["calibrated"] = True
        if mode != "controls":
            with tempfile.TemporaryDirectory(prefix="paired-solver-") as name:
                workspace = Path(name) / "repo"
                workspace.mkdir()
                for filename, content in baseline_files(case).items():
                    (workspace / filename).write_bytes(content.encode())
                spec = {"mode": mode, "caseId": case["id"], "limits": LIMITS, "workspace": str(workspace),
                        "output": str(output), "prompt": case["issue"] + INSTRUCTION}
                if mode == "replay":
                    spec["script"] = case["replay"]
                try:
                    node("solve", spec, timeout=LIMITS["seconds"] + 30)
                finally:
                    ledger = workspace.parent / "session" / "budget-solve.jsonl"
                    if ledger.is_file():
                        shutil.copyfile(ledger, output / "budget.jsonl")
                    if not (output / "final" / "receipt.json").exists():
                        # Keep incomplete edits for diagnosis. They are never a delivered arm.
                        partial = output / "interrupted"
                        partial.mkdir()
                        for filename in baseline_files(case):
                            source = workspace / filename
                            if source.is_file() and not source.is_symlink():
                                shutil.copyfile(source, partial / filename)
                    # An interrupted correction may still have a fully delivered first patch.
                    # Scoring starts after the solver has exited and cannot feed it hidden outputs.
                    for arm in ARMS:
                        result["arms"][arm] = audit_arm(output, arm, case)
    except (RuntimeError, OSError, ValueError, subprocess.TimeoutExpired) as exc:
        terminal_error = str(exc)
    if terminal_error:
        result["error"] = terminal_error
    if mode != "controls":
        for arm in ARMS:
            result["arms"].setdefault(arm, {"status": "UNRESOLVED", "reason": terminal_error or "Missing receipt"})
    write_json(output / "result.json", result)
    return result


def summarize(results, ids, mode):
    by_id = {r["case"]: r for r in results}
    errors = [r["case"] for r in results if "error" in r]
    missing = [key for key in ids if key not in by_id]
    summary = {"mode": mode, "planned": len(ids), "recorded": len(results), "notStarted": missing, "errors": errors,
               "calibrated": sum(bool(r.get("calibrated")) for r in results)}
    if mode == "controls":
        return {**summary, "complete": not missing and not errors and summary["calibrated"] == len(ids)}
    complete_pairs = []
    unresolved = []
    for row in results:
        pair = [row["arms"][key] for key in ARMS]
        if all(arm["status"] in ("PASS", "FAIL") for arm in pair):
            complete_pairs.append(pair)
        else:
            unresolved.append(row["case"])
    summary.update({
        "scoredPairs": len(complete_pairs), "unresolved": unresolved,
        "complete": not missing and not unresolved and not errors,
        "firstPass": sum(a["status"] == "PASS" for a, b in complete_pairs),
        "finalPass": sum(b["status"] == "PASS" for a, b in complete_pairs),
        "rescued": sum(a["status"] == "FAIL" and b["status"] == "PASS" for a, b in complete_pairs),
        "regressed": sum(a["status"] == "PASS" and b["status"] == "FAIL" for a, b in complete_pairs)
    })
    for metric in ("calls", "inputTokens", "outputTokens", "elapsedMs"):
        values = [b[metric] - a[metric] for a, b in complete_pairs
                  if a.get(metric) is not None and b.get(metric) is not None]
        summary[metric + "Delta"] = sum(values) if len(values) == len(complete_pairs) and values else None
    return summary


def execute(mode, run_id):
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,100}", run_id):
        raise ValueError("Run ID must be a single alphanumeric name, with optional hyphens or underscores")
    if mode == "live":
        for name in ("MODEL", "BASE_URL", "API_KEY"):
            if not os.environ.get("REPAIR_EVAL_" + name):
                raise ValueError("Configure a dedicated REPAIR_EVAL_" + name)
    file = HERE / ("smoke.json" if mode == "replay" else "holdout.json")
    dataset = file.read_bytes()
    cases = json.loads(dataset)["cases"]
    ids = [c["id"] for c in cases]
    if not ids or len(ids) != len(set(ids)) or any(not re.fullmatch(r"[a-z][a-z0-9-]*", key) for key in ids):
        raise ValueError("Invalid case IDs")
    if any(not c["hidden"] for c in cases):
        raise ValueError("Each case needs independent acceptance checks")

    # Reserve an entirely fresh result directory. No resume, credentials from production,
    # central model coordinator, datasets or locks from another run are required.
    RUNS.mkdir(exist_ok=True)
    root = RUNS / run_id
    root.mkdir()
    print(root, flush=True)
    runtime = toolchain_files()
    model = {"replay": "scripted-loopback", "controls": None, "live": os.getenv("REPAIR_EVAL_MODEL")}[mode]
    manifest = {"schema": 1, "runId": run_id, "mode": mode, "model": model, "limits": LIMITS,
                "timeUTC": datetime.now(timezone.utc).isoformat(), "dataset": file.name, "datasetSha256": digest(dataset),
                "sourceFiles": runtime, "taskInstruction": INSTRUCTION,
                "baselines": {c["id"]: tree_id(baseline_files(c)) for c in cases}}
    if mode == "live":
        manifest["endpointSha256"] = digest(os.environ["REPAIR_EVAL_BASE_URL"].encode())
        manifest["provider"] = os.getenv("REPAIR_EVAL_PROVIDER")
    write_json(root / "manifest.json", manifest)
    (root / "cases.json").write_bytes(dataset)
    results = []
    summary = summarize(results, ids, mode)
    write_json(root / "summary.json", summary)
    try:
        manifest["environment"] = node("preflight")
        write_json(root / "manifest.json", manifest)
        for case in cases:
            result = run_case(case, root, mode)
            results.append(result)
            summary = summarize(results, ids, mode)
            write_json(root / "summary.json", summary)
            if result.get("error"):
                break
        if toolchain_files() != runtime or file.read_bytes() != dataset:
            raise RuntimeError("Source or suite changed during this run")
    except (RuntimeError, OSError, ValueError, subprocess.TimeoutExpired) as exc:
        summary.update(complete=False, runError=str(exc))
    write_json(root / "summary.json", summary)
    print(json.dumps(summary, ensure_ascii=False))
    return 0 if summary["complete"] else 2


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=("replay", "controls", "live"), required=True)
    parser.add_argument("--run-id", default=datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ-") + uuid4().hex[:8])
    args = parser.parse_args()
    try:
        sys.exit(execute(args.mode, args.run_id))
    except (ValueError, OSError) as exc:
        parser.exit(2, str(exc) + "\n")
