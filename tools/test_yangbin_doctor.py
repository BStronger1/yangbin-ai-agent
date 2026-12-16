"""Offline fixtures for the read-only engineering doctor; no third-party imports."""
from contextlib import redirect_stdout
import hashlib
import io
import json
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from tools import yangbin_doctor as doctor


class DoctorTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp_parent = doctor.ROOT / "target" / "wave10-doctor-tests"
        cls.temp_parent.mkdir(parents=True, exist_ok=True)

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="fixture-", dir=self.temp_parent)
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.write("README.md", "# 工程体检\n[说明](docs/guide.md#测试入口)\n[外部](https://example.invalid/no-network)\n![架构](docs/images/architecture-overview.svg)\n")
        self.write("docs/guide.md", "# 测试入口\n")
        self.write("docs/images/architecture-overview.svg", '<svg xmlns="http://www.w3.org/2000/svg" width="10" height="10"/>')
        self.write(".github/workflows/build.yml", "name: Offline\non:\n  push:\njobs:\n  verify:\n    runs-on: ubuntu-latest\n    steps:\n      - run: echo hello\n")
        self.write("yangbin-ai-agent-frontend/package.json", '{"scripts":{"build":"vite build"}}')
        self.write("yangbin-ai-agent-frontend/index.html", '<link rel="icon" href="/favicon.ico"><script type="module" src="/src/main.js"></script>')
        self.write("yangbin-ai-agent-frontend/src/main.js", "// fixture")
        self.ico = self.root / "yangbin-ai-agent-frontend/public/favicon.ico"
        self.ico.parent.mkdir(parents=True)
        self.ico.write_bytes(struct.pack("<HHH", 0, 1, 1) + struct.pack("<BBBBHHII", 16, 16, 0, 0, 1, 32, 4, 22) + b"DATA")
        self.write("src/main/resources/application.yml", "app:\n  router:\n    multimodal-enabled: ${MULTIMODAL:false}\n  security:\n    pii-guard:\n      outbound-enabled: false\n  mcp:\n    allow-loopback: '${LOOPBACK:false}' # safe\n  model:\n    api-key: ${MODEL_KEY:}\n")

    def write(self, relative, contents):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(contents, encoding="utf-8")

    @staticmethod
    def fake_probe(command, cwd):
        if "-version" in command:
            return "ok", 'openjdk version "22.0.1" 2024-04-16'
        if "-o" in command:
            return "ok", "Apache Maven 3.9.6\n"
        if command[0] == sys.executable:
            return "ok", "Python 3.12.7\n"
        return "ok", "v24.19.0\n"

    def all_checks(self):
        paths = [path.relative_to(self.root).as_posix() for path in self.root.rglob("*") if path.is_file()]
        with patch.object(doctor.shutil, "which", side_effect=lambda name: name), patch.object(doctor, "release_candidates", return_value=paths):
            return doctor.diagnose(self.root, self.fake_probe)

    def security(self):
        return {entry["id"]: entry for entry in doctor.check_security(self.root)}

    def test_healthy_fixture_is_read_only_and_reports_versions(self):
        before = {path.relative_to(self.root): path.read_bytes() for path in self.root.rglob("*") if path.is_file()}
        report = self.all_checks()
        after = {path.relative_to(self.root): path.read_bytes() for path in self.root.rglob("*") if path.is_file()}
        self.assertEqual(before, after)
        self.assertEqual("PASS", report["status"], report)
        self.assertEqual({"pass": 14, "warn": 0, "fail": 0}, report["summary"])
        self.assertTrue(report["offline"] and report["readOnly"])
        self.assertEqual("24.19.0", next(check for check in report["checks"] if check["id"] == "runtime.node")["details"]["version"])

    def test_markdown_handles_references_spaces_fragments_and_ignores_code(self):
        self.write("docs/with space.md", "# Hello world\n")
        self.write("README.md", "# Root\n[local](<docs/with space.md#hello-world>)\n[ref][x]\n[x]: docs/guide.md#测试入口\n[anchor](#root)\n```md\n[not-link](missing.md)\n```\n")
        check = doctor.check_readme(self.root)
        self.assertEqual("PASS", check["status"], check)
        self.assertEqual(3, check["details"]["checked"])

    def test_broken_markdown_path_fragment_and_escape_fail(self):
        self.write("README.md", "[missing](no.md)\n[fragment](docs/guide.md#no)\n[escape](../outside.md)\n")
        check = doctor.check_readme(self.root)
        self.assertEqual("FAIL", check["status"])
        self.assertEqual(3, len(check["details"]["broken"]))

    def test_bilingual_readme_and_extra_svgs_are_validated_when_present(self):
        self.write("README_EN.md", "# English\n<img src=\"docs/images/hero-banner.svg\" />\n[bad](missing_en.md)\n")
        self.write("docs/images/hero-banner.svg", '<svg xmlns="http://www.w3.org/2000/svg" width="10" height="10"/>')
        readme_check = doctor.check_readme(self.root)
        self.assertEqual("FAIL", readme_check["status"])
        self.assertIn("README_EN.md", readme_check["details"]["files"])
        self.write("README_EN.md", "# English\n<img src=\"docs/images/hero-banner.svg\" />\n[guide](docs/guide.md#测试入口)\n")
        self.assertEqual("PASS", doctor.check_readme(self.root)["status"])
        self.assertEqual("PASS", doctor.check_svg(self.root)["status"])
        self.write("docs/images/hero-banner.svg", "<svg>broken")
        self.assertEqual("FAIL", doctor.check_svg(self.root)["status"])

    def test_invalid_svg_and_entities_fail_without_resolution(self):
        for contents in ("<svg>", "<html/>", '<!DOCTYPE svg SYSTEM "https://example.invalid/evil.dtd"><svg/>'):
            with self.subTest(contents=contents):
                self.write("docs/images/architecture-overview.svg", contents)
                self.assertEqual("FAIL", doctor.check_svg(self.root)["status"])

    def test_workflow_basics_reject_missing_jobs_and_invalid_job(self):
        for contents in ("name: broken\non: push\n", "name: broken\non: push\njobs: [bad]\n", "name: broken\non: push\njobs:\n  job:\n    runs-on: linux\n"):
            self.write(".github/workflows/build.yml", contents)
            self.assertEqual("FAIL", doctor.check_workflows(self.root)["status"])

    def test_reusable_workflow_and_quoted_on_are_supported(self):
        self.write(".github/workflows/build.yml", "name: Reusable\n'on': workflow_dispatch\njobs:\n  verify:\n    uses: ./.github/workflows/common.yml\n")
        self.assertEqual("PASS", doctor.check_workflows(self.root)["status"])

    def test_workflow_rejects_fake_tokens_empty_triggers_and_actionless_steps(self):
        cases = (
            "name: Broken\n# on: push\n# jobs:\n",
            "name: Broken\non:\njobs:\n  job:\n    runs-on: linux\n    steps:\n      - run: echo hi\n",
            "name: Broken\non: push\njobs:\n  job:\n    runs-on: linux\n    steps:\n      - name: no action\n",
            "name: Broken\non: push\non: []\njobs:\n  job:\n    runs-on: linux\n    steps:\n      - run: echo hi\n",
        )
        for text in cases:
            with self.subTest(text=text):
                self.write(".github/workflows/build.yml", text)
                self.assertEqual("FAIL", doctor.check_workflows(self.root)["status"])

    def test_favicon_rejects_truncated_directory_and_out_of_bounds_image(self):
        for data in (b"ico", struct.pack("<HHH", 0, 1, 2), struct.pack("<HHH", 0, 1, 1) + struct.pack("<BBBBHHII", 16, 16, 0, 0, 1, 32, 4096, 22)):
            self.ico.write_bytes(data)
            self.assertEqual("FAIL", doctor.check_frontend(self.root)[0]["status"])

    def test_frontend_missing_build_script_and_source_entry_are_detected(self):
        self.write("yangbin-ai-agent-frontend/package.json", '{"scripts":{}}')
        self.assertEqual("FAIL", doctor.check_frontend(self.root)[1]["status"])
        self.write("yangbin-ai-agent-frontend/package.json", '{"scripts":{"build":"vite build"}}')
        (self.root / "yangbin-ai-agent-frontend/src/main.js").unlink()
        self.assertEqual("FAIL", doctor.check_frontend(self.root)[1]["status"])

    def test_profile_override_unsafe_defaults_fail_all_occurrences(self):
        self.write("src/main/resources/application-prod.properties", "app.router.multimodal-enabled=${ACTIVE:true}\napp.security.pii-guard.outbound-enabled=true\napp.mcp.allow-loopback=${UNSET}\n")
        checks = self.security()
        for key in doctor.BASELINES:
            self.assertEqual("FAIL", checks["security." + key]["status"])
            self.assertEqual(2, len(checks["security." + key]["details"]["declarations"]))

    def test_safe_defaults_and_obvious_placeholders_do_not_resolve_environment(self):
        self.write("src/main/resources/application-safe.properties", "model.api-key=${KEY:development-placeholder}\nrag.embedding-api-key=${KEY:local}\nmodel.token=${KEY}\nmodel.password=\napp.mcp.allow-loopback=${PRIMARY:${SECONDARY:false}}\n")
        with patch.dict(doctor.os.environ, {"KEY": "secret-value-never-read", "PRIMARY": "true"}):
            checks = self.security()
        self.assertTrue(all(check["status"] == "PASS" for check in checks.values()), checks)
        self.assertNotIn("secret-value-never-read", json.dumps(checks))

    def test_hardcoded_secret_literal_and_placeholder_fallback_are_redacted(self):
        secret = "sk-proj-" + "A9z" * 20
        other_secret = "a-hardcoded-long-password-123"
        self.write("src/main/resources/application-prod.yml", f"model:\n  api-key: ${{MODEL_KEY:{secret}}}\n  password: '{other_secret}'\n")
        report = self.security()["security.credentials"]
        serialized = json.dumps(report)
        self.assertEqual("FAIL", report["status"])
        self.assertEqual(2, len(report["details"]["findings"]))
        self.assertNotIn(secret, serialized)
        self.assertNotIn(other_secret, serialized)

    def test_known_token_under_unusual_key_is_caught(self):
        self.write("src/main/resources/application-extra.yml", "endpoint-parameter: ghp_" + "A" * 30 + "\n")
        self.assertEqual("FAIL", self.security()["security.credentials"]["status"])

    def test_encryption_key_and_relaxed_boolean_keys_are_checked(self):
        self.write("src/main/resources/application-extra.properties", "app.mcp.allowLoopback=true\napp.router.multimodal_enabled=true\napp.model.encryptionKey=Abc987654321Base64Literal\n")
        checks = self.security()
        for key in ("security.app.mcp.allow-loopback", "security.app.router.multimodal-enabled", "security.credentials"):
            self.assertEqual("FAIL", checks[key]["status"])
        self.assertNotIn("Abc987654321Base64Literal", json.dumps(checks))

    def test_dotenv_frozen_data_and_build_outputs_are_not_scanned(self):
        secret = "sk-proj-" + "A9z" * 20
        self.write(".env", "MODEL_KEY=" + secret)
        self.write("experiments/application.yml", "api-key: " + secret)
        self.write("target/application.yml", "api-key: " + secret)
        self.write("node_modules/example/application.yml", "api-key: " + secret)
        read = doctor.read_text

        def guarded(path):
            if path.name == ".env" or any(name in {"experiments", "node_modules"} for name in path.relative_to(self.root).parts):
                self.fail("attempted to read excluded private/frozen material")
            return read(path)

        with patch.object(doctor, "read_text", side_effect=guarded):
            self.assertEqual("PASS", self.security()["security.credentials"]["status"])

    def test_absent_config_keys_use_verified_source_or_report_unknown(self):
        self.write("src/main/resources/application.yml", "model:\n  api-key: ${KEY:}\n")
        before = self.security()
        self.assertTrue(all(before["security." + key]["status"] == "WARN" for key in doctor.BASELINES))
        for key, (path, variable) in doctor.BASELINES.items():
            source = "private boolean enabled, shadowOnly, multimodalEnabled;" if key.endswith("multimodal-enabled") else '@Value("${' + key + ':false}") boolean ' + variable + ';'
            self.write(path, source)
        after = self.security()
        for key in doctor.BASELINES:
            check = after["security." + key]
            self.assertEqual("PASS", check["status"])
            self.assertFalse(check["details"]["declaredInConfig"])
            self.assertIn("source", check["details"])

    def test_unsupported_yaml_flow_or_alias_reports_review_required(self):
        self.write("src/main/resources/application-extra.yml", "model: {api-key: hidden-literal}\ncopy: *alias\n")
        check = self.security()["security.credentials"]
        self.assertEqual("WARN", check["status"])
        self.assertEqual(2, len(check["details"]["unsupportedSyntax"]))

    def test_multidocument_and_dotted_yaml_keys_cannot_hide_unsafe_defaults(self):
        self.write("src/main/resources/application-extra.yml", "app.mcp.allow-loopback: false\n---\napp:\n  mcp:\n    allow-loopback: true\n")
        check = self.security()["security.app.mcp.allow-loopback"]
        self.assertEqual("FAIL", check["status"])
        self.assertEqual(3, len(check["details"]["declarations"]))

    def test_version_timeout_missing_and_old_runtime_are_explicit(self):
        with patch.object(doctor.shutil, "which", return_value="runtime"):
            failures = doctor.check_runtimes(self.root, lambda *args: ("timeout", "private output"))
            self.assertTrue(all(check["status"] == "FAIL" for check in failures))
            self.assertNotIn("private output", json.dumps(failures))
            older = doctor.check_runtimes(self.root, lambda command, cwd: ("ok", 'openjdk version "17.0.1"\nApache Maven 3.8.1\nv20.0.0\nPython 3.9.9'))
            self.assertTrue(all(check["status"] == "FAIL" for check in older))
        with patch.object(doctor.shutil, "which", return_value=None), patch.dict(doctor.os.environ, {"JAVA_HOME": "", "CODING_NODE": ""}):
            missing = doctor.check_runtimes(self.root, self.fake_probe)
            self.assertEqual(3, sum(item["status"] == "FAIL" for item in missing))

    def test_real_probe_timeout_and_retained_output_limit(self):
        status, _ = doctor.probe([sys.executable, "-c", "import time; time.sleep(5)"], self.root, timeout=0.1)
        self.assertEqual("timeout", status)
        status, output = doctor.probe([sys.executable, "-c", "print('x' * 100000)"], self.root)
        self.assertEqual("ok", status)
        self.assertEqual(doctor.MAX_PROBE_BYTES, len(output))

    def test_json_and_chinese_terminal_reports_and_exit_codes(self):
        report = self.all_checks()
        stream = io.StringIO()
        with patch.object(doctor, "diagnose", return_value=report), redirect_stdout(stream):
            self.assertEqual(0, doctor.main(["--json"]))
        self.assertEqual(report, json.loads(stream.getvalue()))
        report["summary"]["fail"] = 1
        report["status"] = "FAIL"
        stream = io.StringIO()
        with patch.object(doctor, "diagnose", return_value=report), redirect_stdout(stream):
            self.assertEqual(1, doctor.main([]))
        self.assertIn("全栈工程体检", stream.getvalue())
        self.assertIn("失败 1", stream.getvalue())

    def test_cli_help_works_from_another_directory(self):
        completed = subprocess.run([sys.executable, str(doctor.ROOT / "tools/yangbin_doctor.py"), "--help"],
                                   cwd=self.root, capture_output=True, timeout=5, check=False)
        self.assertEqual(0, completed.returncode)
        self.assertIn(b"--json", completed.stdout)

    def release_scan(self, *paths):
        with patch.object(doctor, "release_candidates", return_value=list(paths)):
            return doctor.check_public_release(self.root)

    def test_release_git_enumeration_is_read_only_and_includes_untracked_sources(self):
        completed = subprocess.CompletedProcess([], 0, b"src/tracked.py\0src/new.py\0src/tracked.py\0", b"")
        with patch.object(doctor.subprocess, "run", return_value=completed) as run:
            self.assertEqual(["src/new.py", "src/tracked.py"], doctor.release_candidates(self.root))
        command = run.call_args.args[0]
        self.assertEqual(["git", "-c", "safe.directory=" + self.root.as_posix(), "-C", str(self.root), "ls-files", "-z", "--cached", "--others", "--exclude-standard"], command)
        self.assertEqual(subprocess.DEVNULL, run.call_args.kwargs["stderr"])
        self.assertNotIn("config", command)

    def test_release_enumeration_failure_does_not_claim_clean_scan(self):
        for failure in (OSError("private error"), subprocess.TimeoutExpired("git", 1)):
            with patch.object(doctor.subprocess, "run", side_effect=failure):
                self.assertIsNone(doctor.release_candidates(self.root))
        with patch.object(doctor, "release_candidates", return_value=None):
            check = doctor.check_public_release(self.root)
        self.assertEqual("FAIL", check["status"])
        self.assertEqual(0, check["details"]["scanned"])
        self.assertNotIn("private error", json.dumps(check))

    def test_release_scan_reports_only_path_line_rule_for_all_source_types(self):
        secret = "sk-proj-" + "A1b2" * 8
        address = "172." + "16.22.33"
        other_address = "100." + "125.22.33"
        personal = "C:/" + "Users/synthetic-person/private"
        self.write("src/tracked.java", f'var key = "{secret}";\nString addr = "{address}";')
        self.write("coding-agent/src/new.mjs", f'const url = "http://{other_address}";\nconst path = "{personal}";')
        check = self.release_scan("src/tracked.java", "coding-agent/src/new.mjs")
        self.assertEqual("FAIL", check["status"])
        self.assertEqual(4, len(check["details"]["findings"]))
        for finding in check["details"]["findings"]:
            self.assertEqual({"file", "line", "rule"}, set(finding))
        for value in (secret, address, other_address, personal):
            self.assertNotIn(value, json.dumps(check))

    def test_release_fixture_allowlist_pins_file_rule_and_entire_line(self):
        line = 'const key = "sk-proj-' + 'A9z' * 20 + '";'
        relative = "coding-agent/test/synthetic.test.mjs"
        entry = (relative, "hardcoded-token", hashlib.sha256(line.encode()).hexdigest())
        self.write(relative, line)
        self.write("coding-agent/test/another.test.mjs", line)
        self.write("coding-agent/src/production.mjs", line)
        with patch.object(doctor, "RELEASE_FIXTURE_ALLOWLIST", frozenset({entry})):
            check = self.release_scan(relative)
            self.assertEqual("PASS", check["status"])
            self.assertEqual(1, len(check["details"]["allowedFixtures"]))
            for path in ("coding-agent/test/another.test.mjs", "coding-agent/src/production.mjs"):
                self.assertEqual("FAIL", self.release_scan(path)["status"])
            self.write(relative, line + ' // changed fixture')
            self.assertEqual("FAIL", self.release_scan(relative)["status"])
            self.write(relative, line + '\nconst leaked = "ghp_' + 'B' * 30 + '";')
            self.assertEqual(1, len(self.release_scan(relative)["details"]["findings"]))

    def test_release_inline_allow_marker_and_test_directory_never_exempt_secrets(self):
        self.write("src/test/new.py", 'secret = "ghp_' + 'Z' * 30 + '" # doctor: allow-secret')
        check = self.release_scan("src/test/new.py")
        self.assertEqual("FAIL", check["status"])
        self.assertEqual(1, len(check["details"]["findings"]))

    def test_release_excludes_frozen_private_runtime_and_binary_without_reading(self):
        paths = ("experiments/frozen.py", ".env", ".env.local", "docs/collaboration/status.md", "docs/memory/CURRENT.md", "target/result.py", "tmp/session.json", "coding-agent/node_modules/a.py", "docs/images/example.png")
        with patch.object(doctor, "read_text", side_effect=AssertionError("excluded path was read")):
            check = self.release_scan(*paths)
        self.assertEqual("PASS", check["status"])
        self.assertEqual(0, check["details"]["scanned"])
        self.assertEqual(len(paths), sum(check["details"]["excluded"].values()))
        self.write(".env.example", 'key="sk-proj-' + 'Q2w' * 20 + '"')
        self.assertEqual("FAIL", self.release_scan(".env.example")["status"])

    def test_release_missing_deleted_file_is_distinct_from_unreadable_source(self):
        check = self.release_scan("src/deleted.py")
        self.assertEqual(1, check["details"]["excluded"]["deleted"])
        self.write("src/oversized.py", "x")
        with patch.object(doctor, "read_text", side_effect=ValueError("private contents")):
            check = self.release_scan("src/oversized.py")
        self.assertEqual("FAIL", check["status"])
        self.assertNotIn("private contents", json.dumps(check))
        self.assertEqual("unreadable-source", check["details"]["unreadable"][0]["rule"])

    def test_release_rejects_parent_escape_without_reading(self):
        with patch.object(doctor, "read_text", side_effect=AssertionError("unsafe path was read")):
            check = self.release_scan("../outside.py")
        self.assertEqual("FAIL", check["status"])
        self.assertEqual("unsafe-source-path", check["details"]["unreadable"][0]["rule"])

    def test_release_token_rule_does_not_match_task_or_css_identifier_substrings(self):
        self.write("src/safe.mjs", '''const task = "task-confirmation-dialog"; const env = "${MODEL_API_KEY}"; const autocomplete = register ? 'new-password':'current-password';''')
        self.assertEqual("PASS", self.release_scan("src/safe.mjs")["status"])

    def test_release_generic_key_literals_are_detected_without_known_vendor_prefix(self):
        secret = "A1b2C3d4E5f6G7h8I9j0"
        for content in (f'const apiKey = "{secret}";', f'{{"client_secret": "{secret}"}}', f"password = '{secret}'"):
            with self.subTest(kind=content.split()[0]):
                self.write("src/source.py", content)
                report = self.release_scan("src/source.py")
                self.assertEqual("FAIL", report["status"])
                self.assertEqual("hardcoded-credential", report["details"]["findings"][0]["rule"])
                self.assertNotIn(secret, json.dumps(report))
        self.write("src/source.py", 'apiKey = "development-placeholder"')
        self.assertEqual("PASS", self.release_scan("src/source.py")["status"])

    def test_release_standard_network_policy_is_pinned_separately_from_fixtures(self):
        path = "src/network.mjs"
        line = 'blocked.addSubnet("172.' + '16.0.0", 12);'
        entry = (path, "private-network-address", hashlib.sha256(line.encode()).hexdigest())
        self.write(path, line)
        with patch.object(doctor, "RELEASE_POLICY_ALLOWLIST", frozenset({entry})):
            report = self.release_scan(path)
            self.assertEqual("PASS", report["status"])
            self.assertEqual(1, len(report["details"]["allowedPolicies"]))
            self.assertEqual([], report["details"]["allowedFixtures"])
            self.write(path, line.replace("addSubnet", "connect"))
            self.assertEqual("FAIL", self.release_scan(path)["status"])

    def test_release_symlinked_source_is_not_followed(self):
        self.write("src/link.py", "# fixture")
        original = Path.is_symlink
        def symlink(path):
            return path == self.root / "src" or original(path)
        with patch.object(Path, "is_symlink", symlink), patch.object(doctor, "read_text", side_effect=AssertionError("symlink was followed")):
            report = self.release_scan("src/link.py")
        self.assertEqual("FAIL", report["status"])
        self.assertEqual("unsafe-source-path", report["details"]["unreadable"][0]["rule"])

    def test_repository_allowlist_entries_are_current_exact_lines_and_reviewed_paths(self):
        for entries, fixtures in ((doctor.RELEASE_FIXTURE_ALLOWLIST, True), (doctor.RELEASE_POLICY_ALLOWLIST, False)):
            for relative, rule, fingerprint in entries:
                with self.subTest(path=relative, rule=rule):
                    if fixtures:
                        self.assertTrue("/test/" in relative or "/tests/" in relative or Path(relative).name.startswith("test_"))
                    else:
                        self.assertIn(relative, {"coding-agent/src/model-transport.mjs", "coding-agent/src/agent.mjs"})
                    lines = doctor.read_text(doctor.ROOT / relative).splitlines()
                    self.assertTrue(any(hashlib.sha256(line.encode()).hexdigest() == fingerprint and doctor.RELEASE_RULES[rule].search(line) for line in lines), "allowlist requires source review: " + relative + " / " + rule)


if __name__ == "__main__":
    unittest.main()
