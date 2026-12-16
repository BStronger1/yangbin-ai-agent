"""Offline, read-only repository diagnostics using only the Python standard library.

No service, build, package manager install, .env loader or network client is used.
YAML checks intentionally cover basic structure and scalar defaults, not full YAML.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import struct
import subprocess
import sys
import threading
from urllib.parse import unquote, urlsplit
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
MAX_FILE_BYTES = 2 * 1024 * 1024
MAX_PROBE_BYTES = 16384
PROBE_TIMEOUT = 8
SKIP_DIRS = {".git", "node_modules", "target", "dist", "experiments", ".venv", "venv", "tmp", "__pycache__"}
SAFE_PLACEHOLDERS = {"", "null", "none", "~", "local", "development-placeholder", "placeholder", "changeme", "change-me", "dummy", "test", "example", "your-api-key", "your_api_key", "your-key", "xxx"}
SECRET_KEY = re.compile(r"(?:^|[.\-_])(?:api[\-_]?key|access[\-_]?key(?:[\-_]?id)?|(?:master|encryption|private|secret|signing)[\-_]?key|client[\-_]?secret|secret|password|passwd|token|authorization|credentials)$", re.I)
TOKEN_PATTERN = re.compile(r"(?<![A-Za-z0-9_-])(?:sk-(?:proj-|ant-)?[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{20,}|AKIA[A-Z0-9]{16}|-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----)")
# Public-release candidates only: never read frozen experiments or private runtime data.
RELEASE_SKIP_DIRS = SKIP_DIRS | {"build", "logs", "run", "runtime", "releases", "knowledge", ".bugfix-validation"}
RELEASE_PRIVATE_PREFIXES = ("docs/collaboration/", "docs/memory/", "docs/career/")
RELEASE_TEXT_SUFFIXES = {".py", ".java", ".cpp", ".hpp", ".h", ".js", ".mjs", ".cjs", ".ts", ".tsx", ".jsx", ".vue", ".md", ".txt", ".json", ".jsonl", ".yml", ".yaml", ".properties", ".xml", ".svg", ".html", ".css", ".scss", ".sh", ".ps1", ".cmd", ".bat", ".toml", ".ini", ".cfg", ".conf", ".csv", ".sql", ".swift", ".plist", ".pbxproj", ".xcworkspacedata", ".example"}
RELEASE_RULES = {
    "hardcoded-token": TOKEN_PATTERN,
    "hardcoded-credential": re.compile(r'''(?i)(?:(["'])(?:api[_-]?key|client[_-]?secret|access[_-]?token|encryption[_-]?key|password)\1|(?<![\w"'$-])(?:api[_-]?key|client[_-]?secret|access[_-]?token|encryption[_-]?key|password)\b)\s*[:=]\s*["'](?P<value>[A-Za-z0-9+/=_-]{16,})["']'''),
    "private-network-address": re.compile(r"(?<![\d.])(?:172\.16|100\.125)\.\d{1,3}\.\d{1,3}(?![\d.])"),
    "personal-absolute-path": re.compile(r"(?i)(?:\b[A-Z]:[\\/]+Users[\\/]+[^\\/\s\"'<>]+|\b[A-Z]:[\\/]+llm-workspace[\\/]+intern\b|/(?:home|Users)/[A-Za-z0-9_.-]+/|\b[A-Z]:[\\/]+(?:个人|用户)[\\/]+)")
}
# Exact (repository path, rule, SHA-256 of the whole source line) entries only.
# Reviewed synthetic fixtures may be pinned here; never exempt a test directory,
# arbitrary inline marker, token prefix, production file, or real deployment data.
RELEASE_FIXTURE_ALLOWLIST = frozenset({
    # Wave 12 exporter redaction regression: synthetic token and PEM marker,
    # reviewed as test input only; the exact source-line hashes pin the scope.
    ('src/test/java/com/yangbin/yangbinaiagent/WorkDagStreamingAndExportTest.java', 'hardcoded-token', '0e4f9436556168ad322050d587764544272a7a3f2ce70dcab45b8dcfbfb63ece'),
    ('src/test/java/com/yangbin/yangbinaiagent/WorkDagStreamingAndExportTest.java', 'hardcoded-token', 'f0595b7fd2615114fa126e96914c704c0e988c44525af6b6c85ec1d694005458'),
    ('src/test/java/com/yangbin/yangbinaiagent/coding/CodingSkillBridgeTest.java', 'hardcoded-token', 'e92573fdd4ed05d2e74f7eb205c4dd7bc215d8b5c6dd88e72c0b45a45f9f28d1'),
    ('coding-agent/test/a2a-team.test.mjs', 'hardcoded-credential', '8983f67d39c1738fc4b014b9c073226e98aad7db86a6d22b270cfa11ac1d98a9'),
    ('coding-agent/test/a2a-team.test.mjs', 'hardcoded-credential', 'c04992550d22a3e82743532c907e725ea7317aad9940fbebc6f3be2a18c4ce58'),
    ('deploy/turing/test_https_origin.py', 'hardcoded-credential', '633a568aafd4852dc16eb8c7d237617ca5e52c36af33237886087d543cf263e4'),
    ('deploy/turing/test_narrative_proxy.py', 'hardcoded-credential', '6a4f992efcacc95d5f73795faba19b04112c67e94c3e153d423053b213b0622f'),
    ('deploy/turing/test_narrative_proxy.py', 'hardcoded-credential', '37e22533a337a52ab15a30f8e51dc0c1d7e326f40c33cc41a8d4bf19d610f490'),
    ('deploy/turing/test_proxy_http.py', 'hardcoded-credential', 'bf3a0f937990a63a4844f361bfcbbca1185cd08e8d5e8d2e633f203782b39cc2'),
    ('deploy/turing/test_proxy_http.py', 'hardcoded-credential', 'bf3a0f937990a63a4844f361bfcbbca1185cd08e8d5e8d2e633f203782b39cc2'),
    ('deploy/turing/test_proxy_http.py', 'hardcoded-credential', 'cc87b393b53579ed77ebebd7ce0503f6a0fc44c46070622d64389f7c67d7a5f5'),
    ('deploy/turing/test_proxy_http.py', 'hardcoded-credential', '2394cfd0afbad964c0d4e8676a5a6b88daac9c3cf4046ef73970568818f81149'),
    ('yangbin-ai-agent-frontend/tests/trace-waterfall.browser.mjs', 'hardcoded-credential', 'db55868fdff59752624f223d27526d5618da3a601ccff55ab2ab944442313d4e'),
    ('coding-agent/test/external-mcp-tool.test.mjs', 'hardcoded-token', '4d671e8a726b62eb27992de89da244143a8d281e3520ab744df2df31c9046e17'),
    ('coding-agent/test/external-mcp-tool.test.mjs', 'hardcoded-token', '3560b9992765382b8b19719037dab7071f079da0f16b2b349fcab4f233a7b2d5'),
    ('coding-agent/test/external-mcp-tool.test.mjs', 'hardcoded-token', '5211b1549958eb65df1140a43f75152defb39ce08421c9e46d8d8ca75dab6da0'),
    ('coding-agent/test/external-mcp-tool.test.mjs', 'hardcoded-token', '1d206de2f67d195cb361dc7bd731914d4ad0d48dc88f588646199a725cfd5d2e'),
    ('coding-agent/test/ui-visual-dynamic.test.mjs', 'private-network-address', '3a04b22204bb1b7ee7b5656b311da8cf29c3eb0cb213a7e7d0e35aabab3fef48'),
    ('src/test/java/com/yangbin/yangbinaiagent/ExternalMcpRegistryAndGovernanceTest.java', 'private-network-address', '0c4c30670aba84ccd4788d0f3c7df7d6c319d72ec38c13f565c6fd4948cc397f'),
    ('src/test/java/com/yangbin/yangbinaiagent/MemoryHttpEndToEndTest.java', 'hardcoded-token', 'f4e1e831c791037fc46269fe8bfe7664aa7a93eca21ea2c029f4182ec1e5bb2c'),
    ('src/test/java/com/yangbin/yangbinaiagent/MemoryServiceM029Test.java', 'hardcoded-token', '569fa43c03f9ccff4e0a2191836de758b21776f637dbbd2f8f2c763ad679eae8'),
    ('src/test/java/com/yangbin/yangbinaiagent/ModelProfileServiceTest.java', 'private-network-address', '59daeb77b52837c3380ffa2dd8e0cc3c41e0b5e409f536f8e1b541ada296c3ab'),
    ('src/test/java/com/yangbin/yangbinaiagent/PiiOutboundAndUsdReservationTest.java', 'hardcoded-token', 'bf2bd65fda8ecf98c2dd331c5dbdfd3c8fe3a3719a493622ee77201a009c7d1e'),
    ('src/test/java/com/yangbin/yangbinaiagent/PiiOutboundAndUsdReservationTest.java', 'hardcoded-token', '200e39b5791887198f99b0810c2ac714e6606b7d3bc720aa435d5bb6676683fb'),
    ('src/test/java/com/yangbin/yangbinaiagent/RouterFeedbackAndGuardrailsTest.java', 'hardcoded-token', 'c8386d8323d7fe9e989bdf726f261dfa0bafedcbe5863655f6a2e7e8743b2c0d'),
    ('src/test/java/com/yangbin/yangbinaiagent/RouterFeedbackAndGuardrailsTest.java', 'hardcoded-token', '44e24ca6b077432c5106642b312757cf7b07c2d2b41864192fc1ed97b83752b1'),
    ('src/test/java/com/yangbin/yangbinaiagent/StreamingSseAndCodingEventsTest.java', 'hardcoded-token', '4c8b00f94e15e8d05b71c174abab75dc89c339980fddc98ff2f550a71038e839'),
    ('src/test/java/com/yangbin/yangbinaiagent/TaskTraceStoreTest.java', 'hardcoded-token', '68d4e55a668f6f85d420a3e516cd642fb644174b181073ec8b20d96064046f71'),
    ('src/test/java/com/yangbin/yangbinaiagent/work/WorkDagModelClosedLoopTest.java', 'hardcoded-token', 'db0e045ce7799c1f010bcc50dd6afc82a5e77dd034ace2aa4375fa18bed7a848'),
    ('src/test/java/com/yangbin/yangbinaiagent/work/WorkDagRoleExecutorTest.java', 'hardcoded-token', 'a862c9ad5694f0def5ab2258b536998da1272977740dd5cc647d5c75fa54c250'),
    ('yangbin-ai-agent-frontend/tests/editor-link.test.mjs', 'personal-absolute-path', '898c2001c58068c298bae3c844c1fadb06a51526e88363e110f2bdea21505036'),
})
# RFC 1918 denylist / pi SDK environment-key reference, separately pinned source
# semantics (not secrets), never a whole-file production exemption.
RELEASE_POLICY_ALLOWLIST = frozenset({
    ('coding-agent/src/agent.mjs', 'hardcoded-credential', 'e6cf99ff7dc114807076c2daf4bb0c610dfa86eb7d4fa3a77b48a8a0a94ec638'),
    ('coding-agent/src/model-transport.mjs', 'private-network-address', '218bb7c309783bbc4f23fbd82fa3e93f0778335c3f38ba63d4750ea26f801c34'),
})
BASELINES = {
    "app.router.multimodal-enabled": ("src/main/java/com/yangbin/yangbinaiagent/router/RouterProperties.java", "multimodalEnabled"),
    "app.security.pii-guard.outbound-enabled": ("src/main/java/com/yangbin/yangbinaiagent/security/PiiGuardService.java", "outboundEnabled"),
    "app.mcp.allow-loopback": ("src/main/java/com/yangbin/yangbinaiagent/mcp/ExternalMcpRegistry.java", "allowLoopback"),
}


def result(check_id, status, message, **details):
    return {"id": check_id, "status": status, "message": message, "details": details}


def read_text(path):
    if path.stat().st_size > MAX_FILE_BYTES:
        raise ValueError("file too large")
    return path.read_text(encoding="utf-8-sig")


def inside(root, path):
    return path.resolve().is_relative_to(root.resolve())


def strip_comment(value):
    quote = None
    escaped = False
    for index, char in enumerate(value):
        if char == "\\" and not escaped:
            escaped = True
            continue
        if char in "\"'" and not escaped:
            quote = None if quote == char else (char if quote is None else quote)
        if char == "#" and quote is None and (index == 0 or value[index - 1].isspace()):
            return value[:index].strip()
        escaped = False
    return value.strip()


def unquote_scalar(value):
    value = strip_comment(value)
    return value[1:-1] if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'" else value


def canonical_key(key):
    # Spring relaxed binding also accepts camelCase and underscore property names.
    return re.sub(r"([a-z0-9])([A-Z])", r"\1-\2", key).replace("_", "-").lower()


def literal_default(value, depth=0):
    """Return a source default, never resolve environment variables or secrets."""
    value = unquote_scalar(value)
    if depth > 8:
        return None
    if value.startswith("${") and value.endswith("}"):
        inner = value[2:-1]
        nesting = 0
        for index, char in enumerate(inner):
            if char == "{":
                nesting += 1
            elif char == "}":
                nesting -= 1
            elif char == ":" and nesting == 0:
                return literal_default(inner[index + 1:], depth + 1)
        return None  # supplied externally, with no literal default
    return value


def scalar_entries(text, properties=False):
    """Yield (flattened key, scalar, line); reject unsupported security syntax."""
    stack = []
    for number, raw in enumerate(text.splitlines(), 1):
        line = strip_comment(raw)
        if not line or line.startswith("!"):
            continue
        if line in {"---", "..."}:
            stack.clear()
            continue
        if properties:
            match = re.match(r"\s*([^\s=:]+)\s*(?:=|:|\s)\s*(.*)$", raw)
            if match:
                yield match[1], strip_comment(match[2]), number
            continue
        if "\t" in raw[:len(raw) - len(raw.lstrip())]:
            raise ValueError("tab indentation")
        match = re.match(r"^( *)([A-Za-z0-9_.-]+|\"[^\"]+\"|'[^']+')\s*:\s*(.*)$", raw)
        if not match:
            continue
        indent, key, value = len(match[1]), unquote_scalar(match[2]), strip_comment(match[3])
        while stack and stack[-1][0] >= indent:
            stack.pop()
        full_key = ".".join([item[1] for item in stack] + [key])
        if value:
            yield full_key, value, number
        else:
            stack.append((indent, key))


def probe(command, cwd, timeout=PROBE_TIMEOUT):
    """Bound time and retained output; discard raw output after version parsing."""
    env = os.environ.copy()
    for key in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "MAVEN_OPTS", "MAVEN_ARGS", "NODE_OPTIONS", "PYTHONSTARTUP"):
        env.pop(key, None)
    env["MAVEN_SKIP_RC"] = "true"
    options = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {"start_new_session": True}
    try:
        process = subprocess.Popen(command, cwd=cwd, env=env, stdin=subprocess.DEVNULL,
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT, **options)
    except OSError:
        return "missing", ""
    captured = bytearray()

    def drain():
        try:
            while chunk := process.stdout.read(4096):
                remaining = MAX_PROBE_BYTES - len(captured)
                if remaining > 0:
                    captured.extend(chunk[:remaining])
        except (OSError, ValueError):
            pass

    reader = threading.Thread(target=drain, daemon=True)
    reader.start()
    timed_out = False
    try:
        process.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        timed_out = True
        if os.name == "nt":
            # Only the PID created above is targeted, including Maven's Java child.
            taskkill = Path(os.environ.get("SystemRoot", "C:/Windows")) / "System32/taskkill.exe"
            try:
                subprocess.run([str(taskkill), "/PID", str(process.pid), "/T", "/F"],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=3, check=False)
            except (OSError, subprocess.TimeoutExpired):
                pass
        else:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        if process.poll() is None:
            process.kill()
        process.wait(timeout=3)
    reader.join(timeout=1)
    if not reader.is_alive():
        process.stdout.close()
    return ("timeout" if timed_out else ("ok" if process.returncode == 0 else "error")), captured.decode("utf-8", "replace")


def check_runtimes(root, runner=probe):
    java_home = os.environ.get("JAVA_HOME")
    java = str(Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")) if java_home else shutil.which("java")
    node = os.environ.get("CODING_NODE") or shutil.which("node")
    specs = [
        ("java", "Java", java, ["-version"], r'(?:openjdk|java) version "(\d+(?:\.\d+){0,3})', (21,)),
        ("maven", "Maven", shutil.which("mvn.cmd" if os.name == "nt" else "mvn"), ["-o", "--version"], r"Apache Maven (\d+(?:\.\d+){1,3})", (3, 9)),
        ("node", "Node", node, ["--version"], r"\bv(\d+(?:\.\d+){1,3})", (22, 19)),
        ("python", "Python", sys.executable, ["--version"], r"Python (\d+(?:\.\d+){1,3})", (3, 10)),
    ]
    checks = []
    for key, label, executable, args, pattern, minimum in specs:
        required = ".".join(map(str, minimum))
        if not executable:
            checks.append(result("runtime." + key, "FAIL", f"未找到 {label}；要求 >= {required}"))
            continue
        status, output = runner([executable, *args], root)
        match = re.search(pattern, output)
        if status != "ok" or not match:
            reason = {"timeout": "版本探测超时", "missing": "可执行文件不可用", "error": "版本探测失败"}.get(status, "版本输出无法识别")
            checks.append(result("runtime." + key, "FAIL", f"{label} {reason}", required=required))
        else:
            version = match[1]
            supported = tuple(map(int, version.split("."))) >= minimum
            checks.append(result("runtime." + key, "PASS" if supported else "FAIL",
                                 f"{label} {version}；要求 >= {required}", version=version, required=required))
    return checks


def markdown_anchors(text):
    anchors, counts = set(), {}
    for heading in re.findall(r"^ {0,3}#{1,6}\s+(.+?)\s*#*\s*$", text, re.M):
        heading = re.sub(r"<[^>]*>", "", heading).lower()
        anchor = re.sub(r"[^\w\- ]", "", heading).replace(" ", "-")
        number = counts.get(anchor, 0)
        counts[anchor] = number + 1
        anchors.add(anchor if not number else f"{anchor}-{number}")
    anchors.update(re.findall(r'\bid=["\']([^"\']+)["\']', text))
    return anchors


def check_readme(root):
    try:
        readme_files = ["README.md"] + (["README_EN.md"] if (root / "README_EN.md").exists() else [])
        broken, checked = [], 0
        for filename in readme_files:
            text = read_text(root / filename)
            text = re.sub(r"(?ms)^\s*(```|~~~).*?^\s*\1\s*$", "", text)
            targets = re.findall(r"\]\(\s*(<[^>\n]+>|[^\s)]+)", text)
            targets += re.findall(r"(?m)^ {0,3}\[[^]\n]+\]:\s*(<[^>\n]+>|\S+)", text)
            targets += re.findall(r'<img\b[^>]*\bsrc=["\']([^"\']+)["\']', text, re.I)
            for raw in targets:
                destination = raw[1:-1] if raw.startswith("<") and raw.endswith(">") else raw
                link = urlsplit(destination)
                if link.scheme or link.netloc:
                    continue
                checked += 1
                path = root / unquote(link.path).lstrip("/") if link.path else root / filename
                if not inside(root, path) or not path.exists():
                    broken.append(f"{filename}:{destination[:180]}")
                elif link.fragment and path.suffix.lower() == ".md" and unquote(link.fragment) not in markdown_anchors(read_text(path)):
                    broken.append(f"{filename}:{destination[:180]}")
        return result("readme.links", "FAIL" if broken else "PASS",
                      f"README 相对链接检查（{', '.join(readme_files)}）：{checked} 项，失效 {len(broken)} 项",
                      checked=checked, files=readme_files, broken=broken[:30])
    except (OSError, ValueError, UnicodeError):
        return result("readme.links", "FAIL", "README 或链接目标无法读取 / 解析")


def check_svg(root):
    svg_names = ["architecture-overview.svg"]
    for extra in ("hero-banner.svg", "benchmarks-overview.svg", "social-preview.svg"):
        if (root / "docs/images" / extra).exists():
            svg_names.append(extra)
    checked = []
    try:
        for name in svg_names:
            text = read_text(root / "docs/images" / name)
            if "<!DOCTYPE" in text.upper() or "<!ENTITY" in text.upper():
                raise ValueError(f"DTD not supported in {name}")
            element = ET.fromstring(text)
            if element.tag not in {"svg", "{http://www.w3.org/2000/svg}svg"}:
                return result("architecture.svg", "FAIL", f"{name} XML 根元素不是 SVG")
            checked.append(name)
        return result("architecture.svg", "PASS", f"SVG XML 合法（{len(checked)} 份：{', '.join(checked)}）", files=checked)
    except (OSError, ValueError, UnicodeError, ET.ParseError):
        return result("architecture.svg", "FAIL", "SVG 缺失或 XML 非法（不加载 DTD / 外部实体）")


def check_workflows(root):
    files = sorted((root / ".github/workflows").glob("*.yml")) + sorted((root / ".github/workflows").glob("*.yaml"))
    issues = []
    for path in files:
        try:
            text = read_text(path)
            plain = "\n".join(line for line in text.splitlines() if line.strip() and not line.lstrip().startswith("#"))
            top_entries = [(match[1].strip("\"'"), match[2]) for match in re.finditer(r"(?m)^([\w-]+|'[^']+'|\"[^\"]+\"):[ \t]*([^\n]*)$", plain)]
            top = dict(top_entries)
            if not {"name", "on", "jobs"}.issubset(top) or top.get("jobs", "").strip():
                issues.append(f"{path.name}：缺少 name/on/jobs 或 jobs 不是块映射")
                continue
            if len(top) != len(top_entries):
                issues.append(f"{path.name}：存在重复顶层键")
            if not top["on"].strip() and not re.search(r"(?m)^(?:on|'on'|\"on\"):[ \t]*\n +[\w-]+:", plain):
                issues.append(f"{path.name}：on 没有触发器")
            jobs = re.search(r"(?ms)^jobs:\s*\n(.*?)(?=^[^\s#]|\Z)", plain)
            blocks = re.findall(r"(?ms)^  ([\w-]+):[^\n]*\n(.*?)(?=^  [\w-]+:|\Z)", jobs[1] if jobs else "")
            if not blocks:
                issues.append(f"{path.name}：未找到作业块")
            for job, block in blocks:
                if not re.search(r"(?m)^    uses:\s*\S", block) and not (
                    re.search(r"(?m)^    runs-on:\s*\S", block) and re.search(r"(?m)^    steps:\s*\n\s+- ", block)
                ):
                    issues.append(f"{path.name}/{job}：缺少 runs-on/steps 或复用工作流 uses")
                steps = re.findall(r"(?ms)^      - (.*?)(?=^      - |\Z)", block)
                for number, step in enumerate(steps, 1):
                    if not re.search(r"(?m)^(?: {8})?(?:uses|run):[ \t]*\S", step):
                        issues.append(f"{path.name}/{job}：步骤 {number} 缺少 run/uses")
            if re.search(r"(?m)^ *\t", text):
                issues.append(f"{path.name}：存在 TAB 缩进")
        except (OSError, ValueError, UnicodeError):
            issues.append(f"{path.name}：无法读取")
    if not files:
        issues.append("未找到工作流")
    return result("workflows.basic", "FAIL" if issues else "PASS", f"工作流基础结构检查：{len(files)} 个文件（非完整 YAML/Actions 语义验证）", issues=issues)


def check_frontend(root):
    front = root / "yangbin-ai-agent-frontend"
    checks = []
    try:
        path = front / "public/favicon.ico"
        data = path.read_bytes() if path.stat().st_size <= MAX_FILE_BYTES else b""
        reserved, kind, count = struct.unpack_from("<HHH", data)
        valid = reserved == 0 and kind == 1 and 0 < count <= 256 and len(data) >= 6 + count * 16
        if valid:
            for index in range(count):
                size, offset = struct.unpack_from("<II", data, 6 + index * 16 + 8)
                valid = valid and size > 0 and offset >= 6 + count * 16 and offset + size <= len(data)
        checks.append(result("frontend.favicon", "PASS" if valid else "FAIL", "favicon.ico 目录与图像边界有效" if valid else "favicon.ico 头或图像边界无效"))
    except (OSError, struct.error):
        checks.append(result("frontend.favicon", "FAIL", "favicon.ico 缺失或格式无效"))
    try:
        package = json.loads(read_text(front / "package.json"))
        html = read_text(front / "index.html")
        entries = re.findall(r'<script\b[^>]*\bsrc=["\']([^"\']+)["\'][^>]*>', html, re.I)
        local_entries = [entry for entry in entries if not urlsplit(entry).scheme and not entry.startswith("//")]
        valid = isinstance(package.get("scripts", {}).get("build"), str) and bool(package["scripts"]["build"].strip())
        valid = valid and bool(local_entries) and all(inside(front, front / entry.lstrip("/")) and (front / entry.lstrip("/")).is_file() for entry in local_entries)
        valid = valid and bool(re.search(r'href=["\']/favicon\.ico["\']', html))
        checks.append(result("frontend.entry", "PASS" if valid else "FAIL", "前端 build 脚本、HTML 源码入口与 favicon 引用存在（未执行构建）" if valid else "前端 build / 源码入口 / favicon 引用缺失"))
    except (OSError, ValueError, UnicodeError, AttributeError):
        checks.append(result("frontend.entry", "FAIL", "前端 package.json 或 index.html 缺失 / 无法解析"))
    return checks


def config_paths(root):
    for folder, dirs, files in os.walk(root, followlinks=False):
        dirs[:] = sorted(name for name in dirs if name not in SKIP_DIRS and not Path(folder, name).is_symlink())
        for name in sorted(files):
            path = Path(folder, name)
            if re.fullmatch(r"application[^/\\]*\.(?:yml|yaml|properties)", name) and not path.is_symlink() and inside(root, path):
                yield path


def source_false_default(root, key, spec):
    path, variable = spec
    try:
        text = read_text(root / path)
    except (OSError, ValueError, UnicodeError):
        return None
    text = re.sub(r"/\*.*?\*/|//[^\n]*", "", text, flags=re.S)
    if '${' + key + ':false}' in text:
        return path
    # RouterProperties uses Java's default false for an uninitialized boolean.
    if key == "app.router.multimodal-enabled":
        declarations = re.findall(r"\bprivate\s+(?:volatile\s+)?boolean\s+([^;]+);", text)
        if any(re.search(r"(?:^|,)\s*" + variable + r"\s*(?:=\s*false\s*)?(?:,|$)", declaration) for declaration in declarations):
            return path
    return None


def check_security(root):
    occurrences = {key: [] for key in BASELINES}
    secrets, unreadable, unsupported = [], [], []
    files = list(config_paths(root))
    for path in files:
        relative = path.relative_to(root).as_posix()
        try:
            text = read_text(path)
            for key, raw, line in scalar_entries(text, path.suffix == ".properties"):
                key = canonical_key(key)
                default = literal_default(raw)
                if key in occurrences:
                    occurrences[key].append({"file": relative, "line": line, "safe": default is not None and default.lower() == "false"})
                if TOKEN_PATTERN.search(raw) or (SECRET_KEY.search(key) and default is not None and default.lower() not in SAFE_PLACEHOLDERS):
                    secrets.append({"file": relative, "line": line, "reason": "疑似硬编码凭据；值已隐藏"})
                if raw.startswith(("{", "[", "&", "*", "!", "|", ">")):
                    unsupported.append({"file": relative, "line": line})
        except (OSError, ValueError, UnicodeError):
            unreadable.append(relative)
    checks = []
    for key, spec in BASELINES.items():
        found = occurrences[key]
        source = source_false_default(root, key, spec)
        if found:
            safe = all(entry["safe"] for entry in found)
            checks.append(result("security." + key, "PASS" if safe else "FAIL", key + (" 的已声明默认值均为 false" if safe else " 存在非 false / 无法确认的默认值"), declarations=found))
        elif source:
            checks.append(result("security." + key, "PASS", key + " 未在配置文件声明；Java 源码默认 false", source=source, declaredInConfig=False))
        else:
            checks.append(result("security." + key, "WARN", key + " 未声明，且无法确认 Java 默认值", declaredInConfig=False))
    checks.append(result("security.credentials", "FAIL" if secrets or unreadable or not files else ("WARN" if unsupported else "PASS"),
                         f"配置静态扫描：{len(files)} 个文件，疑似硬编码凭据 {len(secrets)} 项（启发式，不读取环境变量值或 .env）",
                         findings=secrets, unreadable=unreadable, unsupportedSyntax=unsupported,
                         scope="仅 application*.yml/yaml/properties；复杂 YAML 标量/流式结构需人工复核，未核验运行时覆盖值"))
    return checks


def release_candidates(root):
    """Read Git's index + untracked/nonignored paths without changing Git config."""
    command = ["git", "-c", "safe.directory=" + root.as_posix(), "-C", str(root),
               "ls-files", "-z", "--cached", "--others", "--exclude-standard"]
    options = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}
    try:
        process = subprocess.run(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                 stderr=subprocess.DEVNULL, timeout=PROBE_TIMEOUT, check=False, **options)
        if process.returncode:
            return None
        return sorted(set(process.stdout.decode("utf-8").split("\0")) - {""})
    except (OSError, UnicodeError, subprocess.TimeoutExpired):
        return None


def release_exclusion(relative):
    parts = Path(relative).parts
    name = parts[-1] if parts else ""
    # The Runtime Core packages are Java sources; all other runtime directories remain private.
    runtime_java = re.fullmatch(r"src/(?:main|test)/java/com/yangbin/yangbinaiagent/runtime/[^/]+\.java", relative)
    if not runtime_java and (any(part in RELEASE_SKIP_DIRS for part in parts[:-1]) or relative.startswith(RELEASE_PRIVATE_PREFIXES)):
        return "private-or-generated"
    if (name == ".env" or name.startswith(".env.")) and not name.endswith(".example"):
        return "private-or-generated"
    if name in {"application-local.yml", "secrets.json", "access.txt"} or name.endswith(".log"):
        return "private-or-generated"
    if Path(name).suffix.lower() not in RELEASE_TEXT_SUFFIXES and name not in {"Dockerfile", "Makefile", ".gitignore", ".gitattributes", "mvnw", "PI-LICENSE", "LICENSE", "NOTICE"}:
        return "non-source"
    return None


def check_public_release(root):
    """Heuristic source scan. Findings never contain matched source or secrets."""
    candidates = release_candidates(root)
    if candidates is None:
        return result("security.public-release", "FAIL", "公开发布扫描无法枚举 Git 跟踪与新增文件", findings=[], scanned=0,
                      scope="git ls-files --cached --others --exclude-standard；不回退为不完整的目录扫描")
    findings, unreadable, allowed, allowed_policy = [], [], [], []
    excluded = {"private-or-generated": 0, "non-source": 0, "deleted": 0}
    scanned = 0
    symlink_cache = {}
    for relative in candidates:
        exclusion = release_exclusion(relative)
        if exclusion:
            excluded[exclusion] += 1
            continue
        path = root / relative
        # Check every component: a symlinked parent can otherwise escape scope.
        ancestors = [path]
        for parent in path.parents:
            if parent == root:
                break
            ancestors.append(parent)
        for parent in ancestors:
            if parent not in symlink_cache:
                symlink_cache[parent] = parent.is_symlink()
        if Path(relative).is_absolute() or ".." in Path(relative).parts or not inside(root, path) or any(symlink_cache[parent] for parent in ancestors):
            unreadable.append({"file": relative, "rule": "unsafe-source-path"})
            continue
        if not path.exists():
            excluded["deleted"] += 1
            continue
        try:
            contents = read_text(path)
        except (OSError, ValueError, UnicodeError):
            unreadable.append({"file": relative, "rule": "unreadable-source"})
            continue
        scanned += 1
        for number, line in enumerate(contents.splitlines(), 1):
            for rule, pattern in RELEASE_RULES.items():
                matches = list(pattern.finditer(line))
                if rule == "hardcoded-credential":
                    matches = [match for match in matches if match["value"].lower() not in SAFE_PLACEHOLDERS]
                if matches:
                    finding = {"file": relative, "line": number, "rule": rule}
                    fingerprint = hashlib.sha256(line.encode("utf-8")).hexdigest()
                    entry = (relative, rule, fingerprint)
                    if entry in RELEASE_FIXTURE_ALLOWLIST:
                        allowed.append(finding)
                    elif entry in RELEASE_POLICY_ALLOWLIST:
                        allowed_policy.append(finding)
                    else:
                        findings.append(finding)
    return result("security.public-release", "FAIL" if findings or unreadable else "PASS",
                  f"公开发布源码扫描：{scanned} 个文件，待处理 {len(findings)} 项，精确夹具白名单 {len(allowed)} 项（正文不输出）",
                  findings=findings, unreadable=unreadable, scanned=scanned, enumerated=len(candidates), excluded=excluded,
                  allowedFixtures=allowed, allowedPolicies=allowed_policy,
                  scope="Git 跟踪 + 非忽略新增源码/文档；排除 experiments、私有交接、.env 与构建/运行产物；不读取环境值、不查 Git 历史，正则启发式不保证发现全部秘密")


def diagnose(root=ROOT, runner=probe):
    root = Path(root).resolve()
    checks = check_runtimes(root, runner) + [check_readme(root), check_svg(root), check_workflows(root)] + check_frontend(root) + check_security(root) + [check_public_release(root)]
    summary = {status.lower(): sum(item["status"] == status for item in checks) for status in ("PASS", "WARN", "FAIL")}
    return {"schemaVersion": "yangbin-doctor-v1", "readOnly": True, "offline": True,
            "status": "FAIL" if summary["fail"] else ("WARN" if summary["warn"] else "PASS"),
            "summary": summary, "checks": checks,
            "limitations": ["仅源码与本机版本诊断；未启动服务、构建、访问网络或验证线上健康。", "工作流仅基础结构检查；配置与凭据扫描为静态启发式，不替代完整 YAML 解析或密钥审计。"]}


def main(argv=None):
    parser = argparse.ArgumentParser(description="Yangbin 全栈工程只读离线体检（纯 Python 标准库）")
    parser.add_argument("--json", action="store_true", help="只输出可机读 JSON 摘要")
    args = parser.parse_args(argv)
    report = diagnose()
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        print("Yangbin 全栈工程体检：只读 / 离线")
        for item in report["checks"]:
            print(f'[{item["status"]}] {item["message"]}')
            if item["status"] != "PASS":
                print("  " + json.dumps(item["details"], ensure_ascii=False))
        counts = report["summary"]
        print(f'结果 {report["status"]}：通过 {counts["pass"]}，提示 {counts["warn"]}，失败 {counts["fail"]}')
        for note in report["limitations"]:
            print(note)
    return 1 if report["summary"]["fail"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
