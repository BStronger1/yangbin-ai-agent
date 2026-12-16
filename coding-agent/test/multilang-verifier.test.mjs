import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { scorePatchCandidate } from '../src/patch-verifier.mjs';
import {
  detectProjectEcosystems,
  parseVerificationLog,
  parsePytestLog,
  parseMavenLog,
  parseNodeTestLog,
  parseFrontendLog,
} from '../src/multilang-verifier.mjs';

const pythonPass = '===== 2 passed, 1 skipped, 1 warning in 0.12s =====';
const javaPass = '[INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 1\n[INFO] BUILD SUCCESS';
const nodePass = 'TAP version 13\nok 1 - works\n1..1\n# tests 1\n# suites 0\n# pass 1\n# fail 0\n# cancelled 0\n# skipped 0\n# todo 0\n# duration_ms 40.6';
const vitePass = 'vite v6 building for production...\n✓ 87 modules transformed.\n✓ built in 1.25s';
const pythonFail = `________________ test_fn[zero] ________________
E   AssertionError: empty
tests/test_a.py:17: AssertionError
==== short test summary info ====
FAILED tests/test_a.py::test_fn[zero] - AssertionError: empty
1 failed, 2 passed in 0.09s`;
const pythonImportErr = `________________ ERROR collecting tests/test_mod.py ________________
tests/test_mod.py:3: in <module>
E   ModuleNotFoundError: No module named 'missing_dep'
==== short test summary info ====
ERROR tests/test_mod.py - ModuleNotFoundError: No module named 'missing_dep'
1 error in 0.05s`;
const pythonSyntaxErr = `File "src/app.py", line 11
    def bad(
SyntaxError: invalid syntax
==== short test summary info ====
ERROR tests/test_app.py - SyntaxError: invalid syntax
1 error in 0.04s`;
const javaAssertionFail = `[ERROR] com.yangbin.MathTest.add -- Time elapsed: 0.01 s <<< FAILURE!
org.opentest4j.AssertionFailedError: expected: <4> but was: <5>
\tat com.yangbin.MathTest.add(MathTest.java:24)
[ERROR] Tests run: 3, Failures: 1, Errors: 0, Skipped: 0
[INFO] BUILD FAILURE`;
const javaExecErr = `[ERROR]   DbTest.open:11 » NullPointerException
[ERROR] Tests run: 1, Failures: 0, Errors: 1, Skipped: 0
[INFO] BUILD FAILURE`;
const javaCompile = `[ERROR] COMPILATION ERROR :
[ERROR] src/main/Hello.java:[8,13] cannot find symbol
[INFO] BUILD FAILURE`;
const nodeFailTap = `TAP version 13
not ok 1 - parses unicode
  ---
  error: 'ERR_ASSERTION: expected 2 to equal 3'
  location: 'test/demo.test.mjs:19:5'
  ...
1..2
# tests 2
# suites 0
# pass 1
# fail 1
# cancelled 0
# skipped 0
# todo 0`;
const nodeSyntaxFail = `✖ failing tests:
test at test/bad.test.mjs:4:1
✖ loads module (1.2ms)
  SyntaxError: Unexpected token '}'
# tests 1
# pass 0
# fail 1
# skipped 0`;
const viteFail = `error during build:
src/components/Panel.vue:42:9: Failed to resolve import "./missing.js" from "src/components/Panel.vue"`;
const tscFail = `src/utils/calc.ts(14,7): error TS2307: Cannot find module './ghost'`;

for (const [name, log, run] of [
  ['pytest', pythonPass, 2],
  ['maven-surefire', javaPass, 3],
  ['node --test', nodePass, 1],
  ['frontend', vitePass, 0],
]) {
  test(`${name}: complete evidence, skipped and builds are not executed cases`, () => {
    const result = parseVerificationLog(name, `\u001b[32m${log.replaceAll('\n', '\r\n')}\u001b[0m`);
    assert.equal(result.ecosystem, name);
    assert.equal(result.status, 'PASSED');
    assert.equal(result.testsRun, run);
    assert.deepEqual(result.failedTargets, []);
    assert.equal(result.executionFailures, 0);
  });
  test(`${name}: malformed, explicitly truncated, or nonzero exit cannot prove success`, () => {
    for (const raw of [undefined, {}, '', 'possibly passed', log + '\n[output truncated]']) {
      assert.equal(parseVerificationLog(name, raw).status, 'UNKNOWN');
    }
    const cut = parseVerificationLog(name, log, { truncated: true });
    assert.equal(cut.status, 'UNKNOWN');
    assert.equal(cut.truncated, true);
    assert.equal(parseVerificationLog(name, log, { exitCode: 1 }).status, 'UNKNOWN');
  });
}

test('pytest: assertion failure extracts node id, line, kind and safe argv rerun', () => {
  const r = parsePytestLog(pythonFail);
  assert.equal(r.status, 'FAILED');
  assert.equal(r.counts.passed, 2);
  assert.equal(r.counts.failed, 1);
  assert.equal(r.assertionFailures, 1);
  assert.equal(r.failedTargets[0].target, 'tests/test_a.py::test_fn[zero]');
  assert.equal(r.failedTargets[0].line, 17);
  assert.deepEqual(r.suggestedRerun, ['pytest', 'tests/test_a.py::test_fn[zero]']);
});

test('pytest: import error classified as execution failure and syntax error as compile error', () => {
  const imp = parsePytestLog(pythonImportErr);
  assert.equal(imp.status, 'FAILED');
  assert.equal(imp.executionFailures, 1);
  assert.equal(imp.failedTargets[0].kind, 'execution');
  const syn = parsePytestLog(pythonSyntaxErr);
  assert.equal(syn.status, 'COMPILE_ERROR');
  assert.equal(syn.failedTargets[0].kind, 'compile');
});

test('maven: assertion failure and execution error extract class#method and safe -Dtest argv', () => {
  const a = parseMavenLog(javaAssertionFail);
  assert.equal(a.status, 'FAILED');
  assert.equal(a.assertionFailures, 1);
  assert.equal(a.failedTargets[0].target, 'MathTest#add');
  assert.equal(a.failedTargets[0].line, 24);
  assert.deepEqual(a.suggestedRerun, ['mvn', 'test', '-Dtest=MathTest#add']);

  const e = parseMavenLog(javaExecErr);
  assert.equal(e.status, 'FAILED');
  assert.equal(e.executionFailures, 1);
  assert.equal(e.failedTargets[0].kind, 'execution');
});

test('maven: compile error does not invent test counts and inconsistent counts fail closed', () => {
  const c = parseMavenLog(javaCompile);
  assert.equal(c.status, 'COMPILE_ERROR');
  assert.equal(c.testsRun, 0);
  assert.equal(c.failedTargets[0].column, 13);
  for (const log of [
    javaPass.split('\n')[0],
    '[INFO] BUILD SUCCESS',
    javaPass.replace('run: 4', 'run: 0'),
    javaPass.replace('Errors: 0', 'Errors: 2'),
  ]) {
    assert.equal(parseMavenLog(log).status, 'UNKNOWN');
  }
});

test('node --test: TAP assertion failure and spec syntax error extract targets and rerun argv', () => {
  const tap = parseNodeTestLog(nodeFailTap);
  assert.equal(tap.status, 'FAILED');
  assert.equal(tap.counts.passed, 1);
  assert.equal(tap.counts.failed, 1);
  assert.equal(tap.assertionFailures, 1);
  assert.equal(tap.failedTargets[0].file, 'test/demo.test.mjs');
  assert.equal(tap.failedTargets[0].line, 19);
  assert.equal(tap.suggestedRerun[0], 'node');

  const syn = parseNodeTestLog(nodeSyntaxFail);
  assert.equal(syn.status, 'COMPILE_ERROR');
  assert.equal(syn.failedTargets[0].kind, 'compile');
});

test('frontend: Vite import failure and TypeScript TS2307 extract file, line, column and MODULE_NOT_FOUND', () => {
  const v = parseFrontendLog(viteFail);
  assert.equal(v.status, 'COMPILE_ERROR');
  assert.equal(v.failedTargets[0].file, 'src/components/Panel.vue');
  assert.equal(v.failedTargets[0].line, 42);
  assert.equal(v.failedTargets[0].error, 'MODULE_NOT_FOUND');

  const t = parseFrontendLog(tscFail);
  assert.equal(t.status, 'COMPILE_ERROR');
  assert.equal(t.failedTargets[0].file, 'src/utils/calc.ts');
  assert.equal(t.failedTargets[0].line, 14);
  assert.equal(t.failedTargets[0].column, 7);
  assert.equal(t.failedTargets[0].error, 'MODULE_NOT_FOUND');
});

test('detectProjectEcosystems detects multiple ecosystems safely without reading file contents or symlinks', async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'yangbin-eco-'));
  try {
    await fs.writeFile(path.join(dir, 'pom.xml'), '');
    await fs.writeFile(path.join(dir, 'package.json'), '');
    await fs.writeFile(path.join(dir, 'pyproject.toml'), '');
    await fs.writeFile(path.join(dir, 'vite.config.js'), '');
    const ecos = await detectProjectEcosystems(dir);
    assert.deepEqual(ecos, ['pytest', 'maven-surefire', 'node --test', 'frontend']);
  } finally {
    await fs.rm(dir, { recursive: true, force: true });
  }
});

test('parsed UnifiedVerificationParse integrates end-to-end with patch-verifier scorePatchCandidate', () => {
  const diff = `diff --git a/src/math.js b/src/math.js\n--- a/src/math.js\n+++ b/src/math.js\n@@ -1,1 +1,1 @@\n-export const add=(a,b)=>a-b;\n+export const add=(a,b)=>a+b;\n`;
  const passed = scorePatchCandidate({
    id: 'c-pass',
    diff,
    verification: parseMavenLog(javaPass),
    receipts: [{ effect: 'COMMITTED' }],
  });
  const failed = scorePatchCandidate({
    id: 'c-fail',
    diff,
    verification: parseMavenLog(javaAssertionFail),
    receipts: [{ effect: 'COMMITTED' }],
  });
  assert.equal(passed.recommended, true);
  assert.equal(failed.recommended, false);
  assert.ok(passed.score > failed.score + 40);
});

test('unknown ecosystem fails closed with UNKNOWN status', () => {
  const r = parseVerificationLog('unknown-tool', 'all green');
  assert.equal(r.status, 'UNKNOWN');
  assert.equal(r.testsRun, 0);
});
