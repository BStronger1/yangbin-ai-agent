"""Create a SHA-pinned delta against the previous Turing treatment release."""
import hashlib
import io
import json
from pathlib import Path
import sys
import tarfile

HERE = Path(__file__).resolve().parent
PROJECT = HERE.parent.parent


def sha(data):
    return hashlib.sha256(data).hexdigest()


def build(workspace, destination):
    previous = json.loads((workspace/"output/swe-pair-20261110/treatment/hashes.json").read_bytes())
    root = workspace/"tmp/swe-client-500-20261107"
    roster = json.loads((root/"roster.json").read_bytes())
    selected = set(previous) | {"coding-agent/src/public_test_sandbox.py"}
    # Product-side native and runtime imports must be available on both desktop
    # and Turing. Include new modules only within these source directories.
    for folder in ("coding-agent/src","desktop"):
        for p in (PROJECT/folder).glob("**/*.mjs" if folder.endswith("src") else "*.mjs"):
            if p.parent == PROJECT/"desktop" and p.name in {"main.mjs","package.mjs"}:
                continue
            selected.add(p.relative_to(PROJECT).as_posix())
    files, changed = {}, {}
    for name in sorted(selected):
        data = (PROJECT/name).read_bytes().replace(b"\r\n",b"\n")
        target = "candidate/"+name
        files[target] = sha(data)
        if files[target] != previous.get(name):
            changed[target] = data
    for name in ("run.py","solve.mjs","full.py"):
        data=(HERE/name).read_bytes().replace(b"\r\n",b"\n")
        changed[name]=data
        files[name]=sha(data)
    manifest = dict(model="deepseek-v4.1-flash-1017", batchSize=10,
        previousReportSha256=sha((root/"final-results.json").read_bytes()),
        order=[r["instance_id"] for r in roster], files=files)
    assert len(manifest["order"])==len(set(manifest["order"]))==500
    changed["manifest.json"]=(json.dumps(manifest,indent=2)+"\n").encode()
    with tarfile.open(destination,"w:gz") as archive:
        for name,data in changed.items():
            info=tarfile.TarInfo(name); info.size=len(data); info.mode=0o600
            archive.addfile(info,io.BytesIO(data))
    print("delta members",len(changed),"archive SHA256",sha(destination.read_bytes()))


if __name__=="__main__":
    build(Path(sys.argv[1]).resolve(),Path(sys.argv[2]))
