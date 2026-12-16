"""Offline, standard-library backup / verify / restore for Yangbin runtime data.

Stop writers before backup: this is a filesystem snapshot, not a live SQLite
transaction. Keep master keys separately; restore does not recover excluded keys.
SHA-256 detects corruption, not an attacker who can replace the manifest too.
Restore requires exclusive access to its target and atomically replaces each file;
it is not a multi-file transaction. Unknown target files are never deleted.
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import fnmatch
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import re
import stat
import sys
import tarfile
import tempfile
import unicodedata
import zlib

SCHEMA_VERSION = "yangbin-backup-v1"
MANIFEST_NAME = "backup-manifest.json"
CHUNK_SIZE = 1024 * 1024
MAX_MANIFEST_BYTES = 16 * 1024 * 1024
MAX_FILES = 100_000
SECRET_PATTERNS = (".env", ".env.*", ".envrc", "*.env", "*.env.*", "secrets.json", "*master-key*", "*master_key*", "*.pem", "*.key")
CACHE_NAMES = {"cache", "caches", ".cache", "__pycache__", "node_modules", "tmp", "temp", ".tmp", ".temp"}
TEMP_PATTERNS = ("*.tmp", "*.tmp.*", "*.lock", "*.lck", "*.partial", "*.part", "*.swp", "*~", ".lock", "lock")
REASONS = {"plaintext-key-or-environment", "cache-directory", "temporary-or-lock"}
HEX_DIGEST = re.compile(r"[0-9a-f]{64}\Z")
WINDOWS_RESERVED = re.compile(r"(?:CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])(?:\..*)?\Z", re.I)


class BackupError(ValueError):
    """A fail-closed validation error, safe to report without file contents."""


def _canonical(value):
    return (json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")


def _digest(data):
    return hashlib.sha256(data).hexdigest()


def _path_key(name):
    return unicodedata.normalize("NFC", name).casefold()


def _safe_name(name):
    if not isinstance(name, str) or not name or any(char in name for char in '\\:<>"|?*'):
        raise BackupError("unsafe relative path")
    parts = name.split("/")
    if any(not part or part in {".", ".."} or part[-1:] in {".", " "}
           or WINDOWS_RESERVED.fullmatch(part)
           or any(ord(char) < 32 or ord(char) == 127 or 0xD800 <= ord(char) <= 0xDFFF for char in part)
           for part in parts):
        raise BackupError("unsafe relative path")
    # Do not silently normalize Unicode aliases when restoring across platforms.
    if unicodedata.normalize("NFC", name) != name:
        raise BackupError("relative paths must use NFC Unicode")
    return name


def _exclusion(name, is_dir=False):
    parts = name.lower().split("/")
    for index, part in enumerate(parts):
        if any(fnmatch.fnmatchcase(part, pattern) for pattern in SECRET_PATTERNS):
            return "plaintext-key-or-environment"
        if part in CACHE_NAMES and (index < len(parts) - 1 or is_dir):
            return "cache-directory"
        if any(fnmatch.fnmatchcase(part, pattern) for pattern in TEMP_PATTERNS):
            return "temporary-or-lock"
    return None


def _checked_stat(path):
    info = path.lstat()
    if stat.S_ISLNK(info.st_mode) or getattr(info, "st_file_attributes", 0) & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400):
        raise BackupError("symbolic links / reparse points are forbidden: " + str(path))
    if not (stat.S_ISREG(info.st_mode) or stat.S_ISDIR(info.st_mode)):
        raise BackupError("special files are forbidden: " + str(path))
    if stat.S_ISREG(info.st_mode) and info.st_nlink != 1:
        raise BackupError("hard-linked files are forbidden: " + str(path))
    return info


def _check_chain(path):
    for item in reversed((path, *path.parents)):
        try:
            info = _checked_stat(item)
        except FileNotFoundError:
            continue
        if item != path and not stat.S_ISDIR(info.st_mode):
            raise BackupError("path parent is not a directory: " + str(item))


def _absolute(value):
    raw = Path(value).expanduser()
    if ".." in raw.parts:
        raise BackupError("parent traversal is forbidden in filesystem arguments")
    path = Path(os.path.abspath(raw))
    _check_chain(path)
    return path


def _identity(info):
    # Windows Python 3.12 lstat and fstat disagree on the legacy ctime field.
    # birthtime is consistent there; Unix ctime still detects metadata changes.
    stamp = getattr(info, "st_birthtime_ns", info.st_ctime_ns) if os.name == "nt" else info.st_ctime_ns
    return info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, stamp


@contextmanager
def _open_regular(path, expected=None):
    _check_chain(path)
    before = _checked_stat(path)
    if not stat.S_ISREG(before.st_mode) or (expected is not None and _identity(before) != _identity(expected)):
        raise BackupError("file changed or is not regular: " + str(path))
    descriptor = os.open(path, os.O_RDONLY | getattr(os, "O_BINARY", 0) | getattr(os, "O_NOFOLLOW", 0))
    with os.fdopen(descriptor, "rb") as stream:
        if _identity(os.fstat(stream.fileno())) != _identity(before):
            raise BackupError("file changed while opening: " + str(path))
        yield stream, before
        if _identity(os.fstat(stream.fileno())) != _identity(before) or _identity(_checked_stat(path)) != _identity(before):
            raise BackupError("file changed while reading: " + str(path))


def _portable_paths(names):
    aliases = {}
    for name in names:
        parts = name.split("/")
        for index in range(1, len(parts) + 1):
            prefix = "/".join(parts[:index])
            key = _path_key(prefix)
            if key in aliases and aliases[key] != prefix:
                raise BackupError("portable directory / file alias: " + name)
            aliases[key] = prefix


def _scan(root, exclude=False, all_names=None):
    files, exclusions, aliases = [], [], {}

    def walk(directory):
        for path in sorted(directory.iterdir(), key=lambda item: item.name):
            name = _safe_name(path.relative_to(root).as_posix())
            key = _path_key(name)
            if key in aliases:
                raise BackupError("portable path collision: " + name)
            aliases[key] = name
            if all_names is not None:
                all_names.append(name)
            info = _checked_stat(path)
            is_dir = stat.S_ISDIR(info.st_mode)
            if exclude and _path_key(name) == _path_key(MANIFEST_NAME):
                raise BackupError("data directory contains reserved backup-manifest.json")
            reason = _exclusion(name, is_dir) if exclude else None
            if is_dir:
                if reason:
                    exclusions.append({"path": name, "reason": reason})
                # Still reject links and devices inside an excluded subtree.
                walk(path)
            elif reason:
                exclusions.append({"path": name, "reason": reason})
            else:
                files.append((name, path, info))
            if len(files) + len(exclusions) > MAX_FILES:
                raise BackupError("too many source entries")

    walk(root)
    return sorted(files), sorted(exclusions, key=lambda item: item["path"])


class _HashingReader:
    def __init__(self, stream):
        self.stream = stream
        self.hash = hashlib.sha256()
        self.size = 0

    def read(self, size=-1):
        data = self.stream.read(size)
        self.hash.update(data)
        self.size += len(data)
        return data


def _tar_info(name, size):
    info = tarfile.TarInfo(name)
    info.size = size
    info.mode = 0o600
    info.mtime = 0
    return info


def _make_manifest(files, exclusions):
    payload = {"schemaVersion": SCHEMA_VERSION, "files": files, "exclusions": exclusions}
    return {**payload, "manifestSha256": _digest(_canonical(payload))}


def _manifest_report(manifest):
    return {"schemaVersion": SCHEMA_VERSION, "fileCount": len(manifest["files"]),
            "totalBytes": sum(item["size"] for item in manifest["files"]),
            "manifestSha256": manifest["manifestSha256"], "exclusions": manifest["exclusions"]}


def backup(data_dir, out):
    root, output = _absolute(data_dir), _absolute(out)
    if not root.is_dir():
        raise BackupError("data directory does not exist")
    if any(fnmatch.fnmatchcase(root.name.lower(), pattern) for pattern in SECRET_PATTERNS):
        raise BackupError("data directory itself has an excluded secret / environment name")
    if output == root or root in output.parents:
        raise BackupError("archive output must be outside the data directory")
    if not output.parent.is_dir() or output.is_dir():
        raise BackupError("archive parent must exist and output must be a file")
    files, exclusions = _scan(root, exclude=True)
    descriptor, temporary = tempfile.mkstemp(prefix="." + output.name + ".", suffix=".tmp", dir=output.parent)
    temporary = Path(temporary)
    try:
        entries = []
        with os.fdopen(descriptor, "wb") as raw:
            with gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0) as compressed:
                with tarfile.open(fileobj=compressed, mode="w", format=tarfile.PAX_FORMAT) as archive:
                    for name, path, info in files:
                        with _open_regular(path, info) as (source, _):
                            reader = _HashingReader(source)
                            archive.addfile(_tar_info(name, info.st_size), reader)
                            if reader.size != info.st_size or source.read(1):
                                raise BackupError("source size changed: " + name)
                            entries.append({"path": name, "size": reader.size, "sha256": reader.hash.hexdigest()})
                    # A source added/removed/changed while reading invalidates the snapshot.
                    current, current_exclusions = _scan(root, exclude=True)
                    if [(name, _identity(info)) for name, _, info in current] != [(name, _identity(info)) for name, _, info in files] or current_exclusions != exclusions:
                        raise BackupError("source tree changed during backup; stop writers and retry")
                    manifest = _make_manifest(entries, exclusions)
                    contents = _canonical(manifest)
                    if len(contents) > MAX_MANIFEST_BYTES:
                        raise BackupError("manifest exceeds size limit")
                    archive.addfile(_tar_info(MANIFEST_NAME, len(contents)), io.BytesIO(contents))
            raw.flush()
            os.fsync(raw.fileno())
        _check_chain(output)
        os.replace(temporary, output)
    finally:
        if temporary.exists():
            temporary.unlink()
    return {"operation": "backup", "status": "PASS", "archive": str(output), **_manifest_report(manifest)}


def _unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise BackupError("duplicate manifest JSON key")
        result[key] = value
    return result


def _validate_manifest(data):
    try:
        manifest = json.loads(data.decode("utf-8"), object_pairs_hook=_unique_object)
    except (UnicodeError, json.JSONDecodeError, RecursionError) as error:
        raise BackupError("invalid manifest JSON") from error
    if not isinstance(manifest, dict) or set(manifest) != {"schemaVersion", "files", "exclusions", "manifestSha256"}:
        raise BackupError("invalid manifest fields")
    if manifest["schemaVersion"] != SCHEMA_VERSION or not isinstance(manifest["files"], list) or not isinstance(manifest["exclusions"], list):
        raise BackupError("unsupported manifest schema")
    if len(manifest["files"]) + len(manifest["exclusions"]) > MAX_FILES:
        raise BackupError("too many manifest entries")
    keys = set()
    for entry in manifest["files"]:
        if not isinstance(entry, dict) or set(entry) != {"path", "size", "sha256"}:
            raise BackupError("invalid file record")
        name = _safe_name(entry["path"])
        if _path_key(name.split("/")[0]) == _path_key(MANIFEST_NAME) or _exclusion(name):
            raise BackupError("manifest includes a reserved or excluded file")
        if type(entry["size"]) is not int or entry["size"] < 0 or not isinstance(entry["sha256"], str) or not HEX_DIGEST.fullmatch(entry["sha256"]):
            raise BackupError("invalid file size or SHA-256")
        key = _path_key(name)
        if key in keys:
            raise BackupError("duplicate manifest path")
        keys.add(key)
    excluded_keys = set()
    for entry in manifest["exclusions"]:
        if not isinstance(entry, dict) or set(entry) != {"path", "reason"}:
            raise BackupError("invalid exclusion record")
        name = _safe_name(entry["path"])
        if not isinstance(entry["reason"], str) or entry["reason"] not in REASONS or _exclusion(name, True) != entry["reason"]:
            raise BackupError("invalid exclusion reason")
        key = _path_key(name)
        if key in keys or key in excluded_keys:
            raise BackupError("duplicate or conflicting exclusion path")
        excluded_keys.add(key)
    _portable_paths([MANIFEST_NAME, *(item["path"] for item in manifest["files"]), *(item["path"] for item in manifest["exclusions"])])
    for name in keys:
        if any("/".join(name.split("/")[:index]) in keys for index in range(1, len(name.split("/")))):
            raise BackupError("manifest file / directory conflict")
    for field in ("files", "exclusions"):
        if manifest[field] != sorted(manifest[field], key=lambda entry: entry["path"]):
            raise BackupError("manifest entries are not sorted")
    fingerprint = manifest["manifestSha256"]
    payload = {key: value for key, value in manifest.items() if key != "manifestSha256"}
    if not isinstance(fingerprint, str) or not HEX_DIGEST.fullmatch(fingerprint) or fingerprint != _digest(_canonical(payload)):
        raise BackupError("manifest fingerprint mismatch")
    return manifest


def _hash_stream(stream):
    digest, size = hashlib.sha256(), 0
    while chunk := stream.read(CHUNK_SIZE):
        digest.update(chunk)
        size += len(chunk)
    return size, digest.hexdigest()


def _tar_preflight(raw):
    """Inspect raw headers too: tarfile hides PAX / GNU metadata members.

    Only a local PAX path extension is needed by our writer. The standard
    ././@PaxHeader label is metadata, never an extraction path. Validate its
    single effective path and reject all other hidden header types / fields.
    """
    pending_path = None
    count = 0
    try:
        with gzip.GzipFile(fileobj=raw, mode="rb") as stream:
            while True:
                header = stream.read(tarfile.BLOCKSIZE)
                if len(header) != tarfile.BLOCKSIZE:
                    raise BackupError("truncated tar header")
                if not any(header):
                    if pending_path is not None:
                        raise BackupError("orphan PAX path header")
                    if stream.read(tarfile.BLOCKSIZE) != b"\0" * tarfile.BLOCKSIZE:
                        raise BackupError("missing tar end marker")
                    while chunk := stream.read(CHUNK_SIZE):
                        if any(chunk):
                            raise BackupError("non-zero data after tar end marker")
                    return
                try:
                    info = tarfile.TarInfo.frombuf(header, encoding="utf-8", errors="strict")
                except UnicodeError as error:
                    raise BackupError("invalid UTF-8 tar header") from error
                count += 1
                if count > 2 * (MAX_FILES + 1) or info.size < 0:
                    raise BackupError("too many tar headers or invalid size")
                if info.type == tarfile.XHDTYPE:
                    if pending_path is not None or info.size > MAX_MANIFEST_BYTES:
                        raise BackupError("duplicate or oversized PAX header")
                    if info.name != "././@PaxHeader":
                        _safe_name(info.name)
                    data = stream.read(info.size)
                    try:
                        length, record = data.split(b" ", 1)
                        if int(length) != len(data) or not record.startswith(b"path=") or not record.endswith(b"\n"):
                            raise ValueError("invalid record")
                        pending_path = _safe_name(record[5:-1].decode("utf-8"))
                    except (ValueError, UnicodeError) as error:
                        raise BackupError("only one safe local PAX path record is supported") from error
                elif info.type in {tarfile.REGTYPE, tarfile.AREGTYPE} and not info.linkname:
                    # PAX uses '?' as ASCII placeholders for Unicode names; even
                    # an overridden raw header may not hide a traversal path.
                    _safe_name(info.name.replace("?", "_") if pending_path is not None else info.name)
                    _safe_name(pending_path if pending_path is not None else info.name)
                    pending_path = None
                    remaining = info.size
                    while remaining:
                        chunk = stream.read(min(remaining, CHUNK_SIZE))
                        if not chunk:
                            raise BackupError("truncated tar data")
                        remaining -= len(chunk)
                else:
                    raise BackupError("unsupported or unsafe raw tar member type")
                padding = (-info.size) % tarfile.BLOCKSIZE
                if stream.read(padding) != b"\0" * padding:
                    raise BackupError("invalid tar member padding")
    finally:
        raw.seek(0)


@contextmanager
def _verified_archive(path):
    with _open_regular(path) as (raw, initial):
        _tar_preflight(raw)
        with tarfile.open(fileobj=raw, mode="r:gz") as archive:
            found, members, aliases, manifest = {}, {}, set(), None
            for member in archive:
                name = _safe_name(member.name)
                key = _path_key(name)
                if key in aliases:
                    raise BackupError("duplicate archive path")
                aliases.add(key)
                if member.type not in {tarfile.REGTYPE, tarfile.AREGTYPE} or member.issparse() or member.linkname:
                    raise BackupError("archive contains a non-regular file")
                if member.size < 0 or any(key.startswith("GNU.sparse") for key in member.pax_headers):
                    raise BackupError("archive contains a sparse or invalid file")
                if len(aliases) > MAX_FILES + 1:
                    raise BackupError("too many archive members")
                stream = archive.extractfile(member)
                if stream is None:
                    raise BackupError("unreadable archive member")
                with stream:
                    if name == MANIFEST_NAME:
                        if member.size > MAX_MANIFEST_BYTES:
                            raise BackupError("manifest exceeds size limit")
                        manifest = _validate_manifest(stream.read())
                    else:
                        if key == _path_key(MANIFEST_NAME) or _exclusion(name):
                            raise BackupError("archive contains an excluded or reserved file")
                        size, digest = _hash_stream(stream)
                        found[name] = {"path": name, "size": size, "sha256": digest}
                        members[name] = member
            # tarfile stops at the first end marker. Reject hidden appended members
            # and force gzip to validate its CRC / all concatenated data as well.
            archive.fileobj.seek(archive.offset)
            padding = 0
            while chunk := archive.fileobj.read(CHUNK_SIZE):
                padding += len(chunk)
                if any(chunk):
                    raise BackupError("non-zero data after tar end marker")
            if padding < 1024:
                raise BackupError("missing tar end markers")
            if manifest is None:
                raise BackupError("backup-manifest.json is missing")
            if sorted(found.values(), key=lambda item: item["path"]) != manifest["files"]:
                raise BackupError("archive inventory / size / SHA-256 mismatch")
            if _identity(os.fstat(raw.fileno())) != _identity(initial):
                raise BackupError("archive changed during verification")
            yield archive, manifest, members, raw, initial


def verify(archive):
    path = _absolute(archive)
    with _verified_archive(path) as (_, manifest, _, _, _):
        return {"operation": "verify", "status": "PASS", "archive": str(path), **_manifest_report(manifest)}


def _restore_plan(target, manifest):
    _check_chain(target)
    if target.exists() and not target.is_dir():
        raise BackupError("restore target must be a directory")
    target_names = []
    existing, _ = _scan(target, all_names=target_names) if target.exists() else ([], [])
    _portable_paths([*target_names, *(item["path"] for item in manifest["files"])])
    existing_by_key = {_path_key(name): (name, path, info) for name, path, info in existing}
    nonempty = target.exists() and next(target.iterdir(), None) is not None
    files, wanted = [], set()
    for entry in manifest["files"]:
        name = entry["path"]
        path = target / name
        _check_chain(path)
        if path.exists() and path.is_dir():
            raise BackupError("restore file conflicts with target directory: " + name)
        wanted.add(_path_key(name))
        previous = existing_by_key.get(_path_key(name))
        record = {**entry, "action": "add", "currentSize": None, "currentSha256": None}
        if previous:
            old_name, old_path, info = previous
            if old_name != name:
                raise BackupError("target has a portable path collision: " + name)
            with _open_regular(old_path, info) as (stream, _):
                size, digest = _hash_stream(stream)
            record.update(currentSize=size, currentSha256=digest, action="unchanged" if (size, digest) == (entry["size"], entry["sha256"]) else "overwrite")
        files.append(record)
    extras = sorted(name for name, _, _ in existing if _path_key(name) not in wanted)
    return {"files": files, "extraFilesRetained": extras, "requiresAllowOverwrite": nonempty,
            "summary": {"add": sum(item["action"] == "add" for item in files),
                        "overwrite": sum(item["action"] == "overwrite" for item in files),
                        "unchanged": sum(item["action"] == "unchanged" for item in files),
                        "extraFilesRetained": len(extras), "backupBytes": sum(item["size"] for item in files)}}


def restore(archive, target_dir, dry_run=False, allow_overwrite=False):
    path = _absolute(archive)
    # Verify completely before even inspecting or creating the target directory.
    with _verified_archive(path) as (contents, manifest, members, raw, initial):
        target = _absolute(target_dir)
        if target == path or target in path.parents:
            raise BackupError("archive must be outside the restore target")
        plan = _restore_plan(target, manifest)
        if not dry_run and plan["requiresAllowOverwrite"] and not allow_overwrite:
            raise BackupError("nonempty target requires --allow-overwrite; use --dry-run to inspect differences")
        if not dry_run:
            for entry in plan["files"]:
                if entry["action"] == "unchanged":
                    continue
                destination = target / entry["path"]
                _check_chain(destination)
                if _identity(os.fstat(raw.fileno())) != _identity(initial):
                    raise BackupError("archive changed after verification")
                destination.parent.mkdir(parents=True, exist_ok=True)
                _check_chain(destination)
                descriptor, temporary = tempfile.mkstemp(prefix=".yangbin-restore-", suffix=".tmp", dir=destination.parent)
                temporary = Path(temporary)
                try:
                    with os.fdopen(descriptor, "wb") as output, contents.extractfile(members[entry["path"]]) as source:
                        digest, size = hashlib.sha256(), 0
                        while chunk := source.read(CHUNK_SIZE):
                            output.write(chunk)
                            digest.update(chunk)
                            size += len(chunk)
                        if (size, digest.hexdigest()) != (entry["size"], entry["sha256"]) or _identity(os.fstat(raw.fileno())) != _identity(initial):
                            raise BackupError("archive changed during restore")
                        output.flush()
                        os.fsync(output.fileno())
                    _check_chain(destination)
                    os.replace(temporary, destination)
                finally:
                    if temporary.exists():
                        temporary.unlink()
            if not plan["files"]:
                _check_chain(target)
                target.mkdir(parents=True, exist_ok=True)
        return {"operation": "restore", "status": "PASS", "archive": str(path), "targetDir": str(target),
                "dryRun": dry_run, "allowOverwrite": allow_overwrite, **_manifest_report(manifest), **plan}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json", action="store_true", help="emit machine-readable JSON")
    commands = parser.add_subparsers(dest="command", required=True)
    pack = commands.add_parser("backup", help="create a deterministic atomic archive; stop writers first")
    pack.add_argument("--data-dir", required=True)
    pack.add_argument("--out", required=True)
    check = commands.add_parser("verify", help="validate safe paths, inventory and SHA-256 integrity")
    check.add_argument("--archive", required=True)
    unpack = commands.add_parser("restore", help="verify before restoring regular files")
    unpack.add_argument("--archive", required=True)
    unpack.add_argument("--target-dir", required=True)
    unpack.add_argument("--dry-run", action="store_true", help="show all differences without any filesystem writes")
    unpack.add_argument("--allow-overwrite", action="store_true", help="explicitly permit a nonempty target; extra files are retained")
    for command in (pack, check, unpack):
        command.add_argument("--json", action="store_true", default=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        if args.command == "backup":
            result = backup(args.data_dir, args.out)
        elif args.command == "verify":
            result = verify(args.archive)
        else:
            result = restore(args.archive, args.target_dir, args.dry_run, args.allow_overwrite)
    except (BackupError, OSError, tarfile.TarError, EOFError, zlib.error, UnicodeError, RecursionError) as error:
        result = {"operation": args.command, "status": "FAIL", "error": str(error)}
    if args.json:
        print(json.dumps(result, ensure_ascii=False, sort_keys=True))
    else:
        print(json.dumps(result, ensure_ascii=False, sort_keys=True, indent=2))
    return 0 if result["status"] == "PASS" else 2


if __name__ == "__main__":
    sys.exit(main())
