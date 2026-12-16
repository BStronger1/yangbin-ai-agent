"""Freeze only the solver sources and scorer driver, excluding secrets and data."""
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tarfile

HERE = Path(__file__).resolve().parent
PROJECT = HERE.parent.parent
COMMIT = json.loads((HERE/"manifest.json").read_bytes())["controlCommit"]
INCLUDE = ["coding-agent/src","coding-agent/package.json","coding-agent/package-lock.json",
           "desktop/native-directory.mjs","yangbin-ai-agent-frontend/src/local-directory.js",
           "yangbin-ai-agent-frontend/package.json"]


def git(*args):
    return subprocess.check_output(["git","-C",PROJECT,*args])


def add(archive, name, content):
    info = tarfile.TarInfo(name)
    info.size = len(content)
    info.mode = 0o600
    archive.addfile(info,io.BytesIO(content))


def build(destination):
    names = git("ls-tree","-r","--name-only",COMMIT,"--",*INCLUDE).decode().splitlines()
    with tarfile.open(destination,"w:gz") as archive:
        for arm in ("control","treatment"):
            hashes = {}
            extra = ["coding-agent/src/turn-checkpoint.mjs"] if arm == "treatment" else []
            for name in names + extra:
                data = git("show",COMMIT+":"+name) if arm == "control" else (PROJECT/name).read_bytes().replace(b"\r\n",b"\n")
                add(archive,arm+"/"+name,data)
                hashes[name] = hashlib.sha256(data).hexdigest()
            add(archive,arm+"/hashes.json",json.dumps(hashes).encode())
        for name in ("run.py","solve.mjs","manifest.json"):
            add(archive,name,(HERE/name).read_bytes())


if __name__ == "__main__":
    build(sys.argv[1])
