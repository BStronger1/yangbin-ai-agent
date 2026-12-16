"""Offline security regressions for the standard-library backup CLI."""
from contextlib import redirect_stdout
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import stat
import subprocess
import sys
import tarfile
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

try:
    from tools import yangbin_backup as backup
except ModuleNotFoundError:
    import yangbin_backup as backup


class BackupTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp_parent = Path(__file__).resolve().parents[1] / "target" / "wave14-backup-tests"
        cls.temp_parent.mkdir(parents=True, exist_ok=True)

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="fixture-", dir=self.temp_parent)
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.data = self.root / "data"
        self.data.mkdir()
        self.archive = self.root / "backup.tar.gz"
        self.target = self.root / "restored"

    def write(self, name, data=b"offline fixture"):
        path = self.data / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        return path

    def pack(self):
        return backup.backup(self.data, self.archive)

    def inventory(self, directory):
        if not directory.exists():
            return None
        return {path.relative_to(directory).as_posix(): path.read_bytes() if path.is_file() else None
                for path in directory.rglob("*")}

    def tar(self, entries, manifest=None, trailing=b""):
        raw = io.BytesIO()
        with tarfile.open(fileobj=raw, mode="w") as archive:
            for name, data, kind in entries:
                member = tarfile.TarInfo(name)
                member.type = kind
                if kind in {tarfile.SYMTYPE, tarfile.LNKTYPE}:
                    member.linkname = "../outside"
                member.size = len(data) if kind in {tarfile.REGTYPE, tarfile.AREGTYPE} else 0
                archive.addfile(member, io.BytesIO(data) if member.size else None)
            if manifest is not None:
                contents = manifest if isinstance(manifest, bytes) else backup._canonical(manifest)
                member = tarfile.TarInfo(backup.MANIFEST_NAME)
                member.size = len(contents)
                archive.addfile(member, io.BytesIO(contents))
        self.archive.write_bytes(gzip.compress(raw.getvalue() + trailing, mtime=0))

    def manifest(self, entries):
        records = [{"path": name, "size": len(data), "sha256": hashlib.sha256(data).hexdigest()} for name, data in entries]
        return backup._make_manifest(sorted(records, key=lambda item: item["path"]), [])

    def assert_bad_archive(self):
        before = self.inventory(self.target)
        with self.assertRaises((backup.BackupError, tarfile.TarError, OSError, EOFError)):
            backup.verify(self.archive)
        with self.assertRaises((backup.BackupError, tarfile.TarError, OSError, EOFError)):
            backup.restore(self.archive, self.target, allow_overwrite=True)
        self.assertEqual(before, self.inventory(self.target))

    def test_roundtrip_binary_nested_unicode_empty_and_manifest(self):
        self.write("accounts.sqlite", b"SQLite fixture\x00\xff\x10")
        self.write("config/models.enc", b"encrypted fixture")
        self.write("knowledge/记忆.json", b'{"record":1}')
        self.write("dag/empty", b"")
        before = self.inventory(self.data)
        report = self.pack()
        self.assertEqual(4, report["fileCount"])
        self.assertEqual("yangbin-backup-v1", report["schemaVersion"])
        with tarfile.open(self.archive, "r:gz") as archive:
            manifest = json.load(archive.extractfile(backup.MANIFEST_NAME))
            payload = {key: value for key, value in manifest.items() if key != "manifestSha256"}
            canonical = (json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n").encode()
            self.assertEqual(hashlib.sha256(canonical).hexdigest(), manifest["manifestSha256"])
        checked = backup.verify(self.archive)
        self.assertEqual(report["manifestSha256"], checked["manifestSha256"])
        dry = backup.restore(self.archive, self.target, dry_run=True)
        self.assertEqual(4, dry["summary"]["add"])
        self.assertFalse(self.target.exists())
        result = backup.restore(self.archive, self.target)
        self.assertFalse(result["dryRun"])
        self.assertEqual(before, self.inventory(self.target))
        self.assertFalse((self.target / backup.MANIFEST_NAME).exists())

    def test_deterministic_archive_ignores_creation_order_and_mtime(self):
        first = self.write("z.json", b"z")
        second = self.write("a.json", b"a")
        self.pack()
        original = self.archive.read_bytes()
        first.touch()
        second.touch()
        backup.backup(self.data, self.root / "second.tar.gz")
        self.assertEqual(original, (self.root / "second.tar.gz").read_bytes())

    def test_secret_environment_cache_lock_and_partial_files_excluded(self):
        excluded = [".env", ".env.local", ".envrc", "deploy.env", "STAGING.ENV", "deploy.env.bak", "secrets.json",
                    "nested/service-master-key.txt", "nested/master_key.txt", "private.PEM", "service.key",
                    "cache/model.bin", ".cache/x", "__pycache__/x.pyc", "node_modules/x", "tmp/x", "temp/x",
                    "state.tmp", "state.tmp.part", "state.lock", "state.lck", "state.partial", "state.part", "state.swp", "state~",
                    "secrets.json/nested.txt"]
        # A secret-named directory is tested separately from a same-named file.
        for name in excluded[:-1]:
            self.write(name, b"synthetic excluded bytes")
        (self.data / "secrets.json").unlink()
        self.write(excluded[-1], b"synthetic excluded bytes")
        self.write("models.enc", b"ciphertext fixture")
        self.write("accounts.sqlite-wal", b"retained SQLite WAL")
        self.write("accounts.sqlite-shm", b"retained SQLite shared state")
        report = self.pack()
        names = {entry["path"] for entry in report["exclusions"]}
        self.assertTrue(set(excluded).issubset(names))
        backup.verify(self.archive)
        with tarfile.open(self.archive, "r:gz") as archive:
            self.assertEqual({"models.enc", "accounts.sqlite-wal", "accounts.sqlite-shm", backup.MANIFEST_NAME}, set(archive.getnames()))
            self.assertNotIn(b"synthetic excluded bytes", b"".join(archive.extractfile(member).read() for member in archive))

    def test_secret_named_root_is_rejected(self):
        root = self.root / "master-key-store"
        root.mkdir()
        (root / "plain.txt").write_bytes(b"synthetic")
        with self.assertRaises(backup.BackupError):
            backup.backup(root, self.archive)
        self.assertFalse(self.archive.exists())

    def test_single_byte_payload_tamper_is_rejected_before_target_write(self):
        good = b"same-size-data"
        manifest = self.manifest([("state.json", good)])
        self.tar([("state.json", b"Same-size-data", tarfile.REGTYPE)], manifest)
        self.target.mkdir()
        (self.target / "keep").write_bytes(b"existing")
        self.assert_bad_archive()

    def test_missing_extra_and_duplicate_members_are_rejected(self):
        manifest = self.manifest([("state.json", b"x")])
        for entries in ([], [("state.json", b"x", tarfile.REGTYPE), ("extra", b"x", tarfile.REGTYPE)],
                        [("state.json", b"x", tarfile.REGTYPE), ("state.json", b"x", tarfile.REGTYPE)]):
            with self.subTest(entries=entries):
                self.tar(entries, manifest)
                self.assert_bad_archive()

    def test_unsafe_tar_paths_are_rejected(self):
        names = ("../escape", "/absolute", "a/../../escape", "a/./b", "a//b", "C:/escape", "C:escape",
                 "\\\\host\\share", "a\\..\\escape", "./state", "state:ads", "a/CON.txt", "a/NUL", "x ", "x.", "a/\x01b", "e\u0301.txt",
                 "bad<name", 'bad"name', "bad|name", "bad?name", "bad*name", "bad>name")
        for name in names:
            with self.subTest(name=name):
                self.tar([(name, b"x", tarfile.REGTYPE)], self.manifest([]))
                self.assert_bad_archive()
        self.assertFalse((self.root / "escape").exists())

    def test_tar_links_devices_fifo_and_directories_are_rejected(self):
        for kind in (tarfile.SYMTYPE, tarfile.LNKTYPE, tarfile.CHRTYPE, tarfile.BLKTYPE, tarfile.FIFOTYPE, tarfile.DIRTYPE, tarfile.GNUTYPE_SPARSE):
            with self.subTest(kind=kind):
                self.tar([("unsafe", b"", kind)], self.manifest([]))
                self.assert_bad_archive()

    def test_secret_files_in_forged_archive_are_rejected(self):
        for name in (".env", "state/master-key.txt", "secrets.json/contents", "private.key", "cache/asset"):
            with self.subTest(name=name):
                self.tar([(name, b"synthetic", tarfile.REGTYPE)], self.manifest([(name, b"synthetic")]))
                self.assert_bad_archive()

    def test_portable_duplicate_and_file_parent_conflicts_rejected(self):
        for entries in ([("State", b"x"), ("state", b"x")], [("a", b"x"), ("a/b", b"x")], [("Dir/a", b"x"), ("dir/b", b"y")]):
            with self.subTest(entries=entries):
                self.tar([(name, data, tarfile.REGTYPE) for name, data in entries], self.manifest(entries))
                self.assert_bad_archive()

    def test_manifest_missing_invalid_duplicate_keys_and_fingerprint_rejected(self):
        valid = self.manifest([])
        bad = [{**valid, "manifestSha256": "0" * 64}, {**valid, "schemaVersion": "unknown"},
               {**valid, "extra": 1}, b"{not-json", b'{"schemaVersion":"x","schemaVersion":"y"}', b"\xff", None]
        for manifest in bad:
            with self.subTest(manifest=manifest):
                self.tar([], manifest)
                self.assert_bad_archive()

    def test_manifest_wrong_record_types_sizes_and_hashes_rejected(self):
        for record in ({"path": "x", "size": True, "sha256": "0" * 64},
                       {"path": "x", "size": -1, "sha256": "0" * 64},
                       {"path": "x", "size": 0, "sha256": "invalid"},
                       {"path": "../x", "size": 0, "sha256": "0" * 64},
                       {"path": [], "size": 0, "sha256": "0" * 64},
                       {"path": "x", "size": 0, "sha256": []}, [], {}):
            with self.subTest(record=record):
                self.tar([], backup._make_manifest([record], []))
                self.assert_bad_archive()

    def test_manifest_exclusion_schema_and_sort_order_rejected(self):
        for exclusions in ([{"path": ".env", "reason": []}], [{"path": "ordinary", "reason": "plaintext-key-or-environment"}],
                           [{"path": ".env", "reason": "plaintext-key-or-environment"}] * 2):
            with self.subTest(exclusions=exclusions):
                self.tar([], backup._make_manifest([], exclusions))
                self.assert_bad_archive()
        records = self.manifest([("a", b"x"), ("b", b"x")])["files"]
        self.tar([("a", b"x", tarfile.REGTYPE), ("b", b"x", tarfile.REGTYPE)], backup._make_manifest(records[::-1], []))
        self.assert_bad_archive()

    def test_manifest_size_limit_is_enforced(self):
        self.tar([], self.manifest([]))
        with patch.object(backup, "MAX_MANIFEST_BYTES", 1):
            self.assert_bad_archive()

    def test_appended_tar_hidden_after_end_marker_is_rejected(self):
        self.tar([], self.manifest([]), trailing=b"hidden nonzero tar payload")
        self.assert_bad_archive()

    def test_hidden_pax_and_gnu_headers_are_checked(self):
        def pax_record(value):
            body = ("path=" + value + "\n").encode()
            length = len(body) + 2
            while length != len(body) + len(str(length)) + 1:
                length = len(body) + len(str(length)) + 1
            return str(length).encode() + b" " + body
        valid = self.manifest([("state", b"x")])
        records = [("../metadata", pax_record("state"), tarfile.XHDTYPE, "state"),
                   ("././@PaxHeader", pax_record("../escape"), tarfile.XHDTYPE, "state"),
                   ("././@PaxHeader", pax_record("state"), tarfile.XHDTYPE, "../escape"),
                   ("global", b"", tarfile.XGLTYPE, "state"),
                   ("longname", b"../escape\0", tarfile.GNUTYPE_LONGNAME, "state"),
                   ("longlink", b"../escape\0", tarfile.GNUTYPE_LONGLINK, "state")]
        for header_name, payload, kind, raw_name in records:
            with self.subTest(kind=kind, header_name=header_name, raw_name=raw_name):
                raw = io.BytesIO()
                with tarfile.open(fileobj=raw, mode="w") as archive:
                    metadata = tarfile.TarInfo(header_name)
                    metadata.type = kind
                    metadata.size = len(payload)
                    archive.addfile(metadata, io.BytesIO(payload))
                    member = tarfile.TarInfo(raw_name)
                    member.size = 1
                    archive.addfile(member, io.BytesIO(b"x"))
                    data = backup._canonical(valid)
                    manifest = tarfile.TarInfo(backup.MANIFEST_NAME)
                    manifest.size = len(data)
                    archive.addfile(manifest, io.BytesIO(data))
                self.archive.write_bytes(gzip.compress(raw.getvalue(), mtime=0))
                self.assert_bad_archive()

    def test_long_unicode_pax_path_roundtrip(self):
        name = "知识库/" + "长名称" * 20 + ".json"
        self.write(name, b"unicode long path")
        self.pack()
        backup.verify(self.archive)
        backup.restore(self.archive, self.target)
        self.assertEqual(b"unicode long path", (self.target / name).read_bytes())

    def test_truncated_gzip_crc_and_non_gzip_rejected(self):
        self.write("state", b"x")
        self.pack()
        archive = self.archive.read_bytes()
        for data in (archive[:-10], archive[:-8] + bytes([archive[-8] ^ 1]) + archive[-7:], b"plain text"):
            with self.subTest(length=len(data)):
                self.archive.write_bytes(data)
                self.assert_bad_archive()

    def test_nonempty_target_fails_closed_without_permission(self):
        self.write("state", b"new")
        self.pack()
        self.target.mkdir()
        (self.target / "state").write_bytes(b"old")
        before = self.inventory(self.target)
        with self.assertRaisesRegex(backup.BackupError, "allow-overwrite"):
            backup.restore(self.archive, self.target)
        self.assertEqual(before, self.inventory(self.target))

    def test_nonempty_directory_only_target_also_requires_permission(self):
        self.pack()
        (self.target / "empty").mkdir(parents=True)
        with self.assertRaisesRegex(backup.BackupError, "allow-overwrite"):
            backup.restore(self.archive, self.target)

    def test_dry_run_lists_add_overwrite_unchanged_and_retained_extras_without_writes(self):
        self.write("add", b"new")
        self.write("changed", b"new")
        self.write("same", b"same")
        self.pack()
        self.target.mkdir()
        for name, data in (("changed", b"old"), ("same", b"same"), ("extra", b"retain")):
            (self.target / name).write_bytes(data)
        before = self.inventory(self.root)
        with patch.object(backup.os, "replace", side_effect=AssertionError("dry-run attempted replace")), \
             patch.object(backup.tempfile, "mkstemp", side_effect=AssertionError("dry-run attempted temporary write")), \
             patch.object(Path, "mkdir", side_effect=AssertionError("dry-run attempted mkdir")):
            report = backup.restore(self.archive, self.target, dry_run=True)
        self.assertEqual(before, self.inventory(self.root))
        self.assertTrue(report["requiresAllowOverwrite"])
        self.assertEqual({"add": "add", "changed": "overwrite", "same": "unchanged"}, {item["path"]: item["action"] for item in report["files"]})
        self.assertEqual(["extra"], report["extraFilesRetained"])
        self.assertEqual({"add": 1, "overwrite": 1, "unchanged": 1, "extraFilesRetained": 1, "backupBytes": 10}, report["summary"])
        backup.restore(self.archive, self.target, allow_overwrite=True)
        self.assertEqual(b"retain", (self.target / "extra").read_bytes())
        self.assertEqual(b"new", (self.target / "changed").read_bytes())

    def test_empty_backup_and_restore(self):
        self.pack()
        self.assertEqual(0, backup.verify(self.archive)["fileCount"])
        backup.restore(self.archive, self.target, dry_run=True)
        self.assertFalse(self.target.exists())
        backup.restore(self.archive, self.target)
        self.assertTrue(self.target.is_dir())
        self.assertEqual([], list(self.target.iterdir()))

    def test_target_file_parent_and_directory_file_conflicts_fail_before_writes(self):
        self.write("a/one", b"x")
        self.write("z/two", b"y")
        self.pack()
        self.target.mkdir()
        (self.target / "z").write_bytes(b"block directory")
        before = self.inventory(self.target)
        with self.assertRaises(backup.BackupError):
            backup.restore(self.archive, self.target, allow_overwrite=True)
        self.assertEqual(before, self.inventory(self.target))
        (self.target / "z").unlink()
        (self.target / "a/one").mkdir(parents=True)
        with self.assertRaises(backup.BackupError):
            backup.restore(self.archive, self.target, allow_overwrite=True)

    def test_existing_empty_directory_case_alias_is_rejected(self):
        self.write("dir/state", b"x")
        self.pack()
        (self.target / "Dir").mkdir(parents=True)
        before = self.inventory(self.target)
        with self.assertRaises(backup.BackupError):
            backup.restore(self.archive, self.target, allow_overwrite=True)
        self.assertEqual(before, self.inventory(self.target))

    def test_source_symlink_reparse_and_special_file_rejected_even_when_excluded(self):
        path = self.write("cache/ignored")
        original = Path.lstat
        for info in (SimpleNamespace(st_mode=stat.S_IFLNK), SimpleNamespace(st_mode=stat.S_IFIFO),
                     SimpleNamespace(st_mode=stat.S_IFREG, st_file_attributes=0x400)):
            with self.subTest(info=info):
                def fake_lstat(item, *args, **kwargs):
                    return info if item == path else original(item, *args, **kwargs)
                with patch.object(Path, "lstat", fake_lstat):
                    with self.assertRaises(backup.BackupError):
                        self.pack()
                self.assertFalse(self.archive.exists())

    def test_actual_hardlinked_source_and_target_are_rejected(self):
        source = self.write("state", b"x")
        os.link(source, self.root / "outside-link")
        with self.assertRaises(backup.BackupError):
            self.pack()
        (self.root / "outside-link").unlink()
        self.pack()
        self.target.mkdir()
        os.link(source, self.target / "state")
        with self.assertRaises(backup.BackupError):
            backup.restore(self.archive, self.target, allow_overwrite=True)

    def test_target_reparse_ancestor_is_rejected_before_writes(self):
        self.write("state", b"x")
        self.pack()
        self.target.mkdir()
        original = Path.lstat
        def fake_lstat(item, *args, **kwargs):
            if item == self.target:
                return SimpleNamespace(st_mode=stat.S_IFDIR, st_file_attributes=0x400)
            return original(item, *args, **kwargs)
        with patch.object(Path, "lstat", fake_lstat):
            with self.assertRaises(backup.BackupError):
                backup.restore(self.archive, self.target / "child")
        self.assertEqual([], list(self.target.iterdir()))

    def test_backup_output_same_directory_atomic_replace(self):
        self.write("state", b"x")
        self.archive.write_bytes(b"previous archive")
        original = os.replace
        observed = []
        def replace(source, destination):
            self.assertEqual(self.archive.parent, Path(source).parent)
            self.assertEqual(self.archive, Path(destination))
            self.assertEqual(b"previous archive", self.archive.read_bytes())
            self.assertEqual("PASS", backup.verify(source)["status"])
            observed.append(True)
            return original(source, destination)
        with patch.object(backup.os, "replace", side_effect=replace):
            self.pack()
        self.assertEqual([True], observed)
        self.assertEqual([], list(self.root.glob(".*.tmp")))

    def test_atomic_replace_failure_preserves_old_archive_and_cleans_temp(self):
        self.write("state", b"x")
        self.archive.write_bytes(b"previous archive")
        with patch.object(backup.os, "replace", side_effect=OSError("injected replacement failure")):
            with self.assertRaises(OSError):
                self.pack()
        self.assertEqual(b"previous archive", self.archive.read_bytes())
        self.assertEqual([], list(self.root.glob(".*.tmp")))

    def test_source_changed_while_packing_preserves_previous_output(self):
        state = self.write("state", b"x")
        self.archive.write_bytes(b"previous archive")
        original = tarfile.TarFile.addfile
        def addfile(archive, member, source=None):
            result = original(archive, member, source)
            if member.name == "state":
                state.write_bytes(b"changed")
            return result
        with patch.object(tarfile.TarFile, "addfile", addfile):
            with self.assertRaises(backup.BackupError):
                self.pack()
        self.assertEqual(b"previous archive", self.archive.read_bytes())
        self.assertEqual([], list(self.root.glob(".*.tmp")))

    def test_restore_replace_failure_preserves_existing_file(self):
        self.write("state", b"new")
        self.pack()
        self.target.mkdir()
        (self.target / "state").write_bytes(b"old")
        with patch.object(backup.os, "replace", side_effect=OSError("injected replacement failure")):
            with self.assertRaises(OSError):
                backup.restore(self.archive, self.target, allow_overwrite=True)
        self.assertEqual({"state": b"old"}, self.inventory(self.target))

    def test_archive_change_after_verify_is_detected_before_target_write(self):
        self.write("state", b"new")
        self.pack()
        original = backup._restore_plan
        def plan(target, manifest):
            report = original(target, manifest)
            self.archive.write_bytes(b"changed archive")
            return report
        with patch.object(backup, "_restore_plan", side_effect=plan):
            with self.assertRaises(backup.BackupError):
                backup.restore(self.archive, self.target)
        self.assertFalse(self.target.exists())

    def test_self_output_reserved_manifest_and_parent_traversal_rejected(self):
        self.write("state", b"x")
        with self.assertRaises(backup.BackupError):
            backup.backup(self.data, self.data / "self.tar.gz")
        self.write(backup.MANIFEST_NAME, b"reserved")
        with self.assertRaises(backup.BackupError):
            self.pack()
        with self.assertRaises(backup.BackupError):
            backup.backup(self.data / ".." / "data", self.archive)
        self.assertFalse(self.archive.exists())

    def test_cli_json_all_commands_and_nonzero_failure(self):
        self.write("state", b"x")
        cli = Path(backup.__file__)
        environment = {**os.environ, "PYTHONDONTWRITEBYTECODE": "1"}
        commands = [["backup", "--data-dir", str(self.data), "--out", str(self.archive), "--json"],
                    ["--json", "verify", "--archive", str(self.archive)],
                    ["restore", "--archive", str(self.archive), "--target-dir", str(self.target), "--dry-run", "--json"],
                    ["restore", "--archive", str(self.archive), "--target-dir", str(self.target), "--json"]]
        for command in commands:
            result = subprocess.run([sys.executable, str(cli), *command], capture_output=True, text=True, env=environment, check=False)
            self.assertEqual(0, result.returncode, result.stderr + result.stdout)
            self.assertEqual("PASS", json.loads(result.stdout)["status"])
        result = subprocess.run([sys.executable, str(cli), *commands[-1]], capture_output=True, text=True, env=environment, check=False)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual("FAIL", json.loads(result.stdout)["status"])

    def test_main_json_error_does_not_expose_file_contents(self):
        self.archive.write_bytes(b"synthetic private payload")
        output = io.StringIO()
        with redirect_stdout(output):
            result = backup.main(["verify", "--archive", str(self.archive), "--json"])
        self.assertEqual(2, result)
        self.assertEqual("FAIL", json.loads(output.getvalue())["status"])
        self.assertNotIn("synthetic private payload", output.getvalue())

    def assert_json_failure_without_payload(self, payload_marker):
        output = io.StringIO()
        with redirect_stdout(output):
            result = backup.main(["verify", "--archive", str(self.archive), "--json"])
        self.assertEqual(2, result)
        report = json.loads(output.getvalue())
        self.assertEqual("FAIL", report["status"])
        self.assertNotIn(payload_marker, output.getvalue())
        self.assertNotIn("Traceback", output.getvalue())
        return report

    def test_invalid_utf8_raw_tar_name_returns_sanitized_json_failure(self):
        header = bytearray(tarfile.TarInfo("private-payload-marker").tobuf())
        header[0] = 0xFF
        header[148:156] = b" " * 8
        header[148:156] = ("%06o\0 " % sum(header)).encode("ascii")
        self.archive.write_bytes(gzip.compress(bytes(header) + b"\0" * 1024, mtime=0))
        report = self.assert_json_failure_without_payload("payload-marker")
        self.assertEqual("invalid UTF-8 tar header", report["error"])
        with self.assertRaises(backup.BackupError):
            backup.verify(self.archive)

    def test_escaped_lone_surrogate_manifest_returns_sanitized_json_failure(self):
        manifest = self.manifest([])
        manifest["files"] = [{"path": "private-payload-marker\ud800", "size": 0, "sha256": "0" * 64}]
        self.tar([], json.dumps(manifest, ensure_ascii=True).encode("utf-8"))
        report = self.assert_json_failure_without_payload("private-payload-marker")
        self.assertEqual("unsafe relative path", report["error"])
        with self.assertRaises(backup.BackupError):
            backup.verify(self.archive)

    def test_deeply_nested_manifest_returns_sanitized_json_failure(self):
        self.tar([], b'{"private-payload-marker":' * 2000 + b"null" + b"}" * 2000)
        report = self.assert_json_failure_without_payload("private-payload-marker")
        # JSON parser depth limits vary across Python builds; either path must
        # fail closed without reflecting the nested payload.
        self.assertIn(report["error"], {"invalid manifest JSON", "invalid manifest fields"})
        with self.assertRaises(backup.BackupError):
            backup.verify(self.archive)
        with patch.object(backup.json, "loads", side_effect=RecursionError):
            with self.assertRaisesRegex(backup.BackupError, "invalid manifest JSON"):
                backup._validate_manifest(b"{}")


if __name__ == "__main__":
    unittest.main()
