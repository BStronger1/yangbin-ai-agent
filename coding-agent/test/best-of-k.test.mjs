import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import { setTimeout as sleep } from 'node:timers/promises';
import { ModelGate } from '../src/model-gate.mjs';
import { BudgetLedger } from '../src/runtime/contracts.mjs';
import { workspaceHash } from '../src/sandbox.mjs';
import { runBestOfK } from '../src/best-of-k.mjs';
import { rankPatchCandidates } from '../src/patch-verifier.mjs';

const pass = { verification: { status: 'PASSED', testsRun: 2 }, receipts: [{ effect: 'COMMITTED' }] };
const file = workspace => path.join(workspace, 'src', 'repair.js');
async function fix({ workspace }, text = 'correct\n') { await fs.writeFile(file(workspace), text); return pass; }
async function fixture(t) {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), 'bok-test-'));
  const workspace = path.join(root, 'main'), tempRoot = path.join(root, 'scratch');
  t.after(async () => {
    try {
      assert.deepEqual(await fs.readdir(tempRoot), [], 'no sandbox, including failed attempts, may survive');
      assert.equal(await fs.readFile(file(workspace), 'utf8'), 'bug\n');
    } finally { await fs.rm(root, { recursive: true, force: true }); }
  });
  await fs.mkdir(path.dirname(file(workspace)), { recursive: true });
  await fs.mkdir(tempRoot);
  await fs.writeFile(file(workspace), 'bug\n');
  return { workspace, tempRoot, runCandidate: ctx => fix(ctx) };
}

test('K=1 default passes evidence through, ignores self-reported diff/score and never applies it', async t => {
  const options = await fixture(t);
  const result = await runBestOfK({ ...options, runCandidate: async ctx => {
    assert.notEqual(ctx.workspace, options.workspace);
    return { ...await fix(ctx), id: 'spoof', diff: '', verifierScore: { score: 100 } };
  } });
  assert.equal(result.winnerId, 'arm-1');
  assert.equal(result.recommended, true);
  assert.equal(result.advisoryOnly, true);
  const [row] = result.candidates;
  assert.equal(row.diff, 'diff --git a/src/repair.js b/src/repair.js\n--- a/src/repair.js\n+++ b/src/repair.js\n@@ -1,1 +1,1 @@\n-bug\n+correct\n');
  assert.deepEqual(row.verification, pass.verification);
  assert.deepEqual(row.receipts, pass.receipts);
  assert.equal(row.verifierScore.score, 80);
  assert.deepEqual(result.selectionRationale, row.verifierScore.signals);
});

for (const k of [2, 3]) test(`K=${k} uses independent writable copies, frozen baseline, at most two workers`, async t => {
  const options = await fixture(t);
  const paths = new Set(), reached = Promise.withResolvers();
  let active = 0, peak = 0;
  const result = await runBestOfK({ ...options, k, runCandidate: async ({ id, workspace, sessionDir }) => {
    paths.add(workspace);
    assert.equal(path.basename(workspace), id);
    assert.equal(await fs.readFile(file(workspace), 'utf8'), 'bug\n');
    assert.deepEqual(await fs.readdir(sessionDir), []);
    peak = Math.max(peak, ++active);
    await fs.writeFile(file(workspace), id);
    if (active === 2) reached.resolve();
    await reached.promise;
    assert.equal(await fs.readFile(file(workspace), 'utf8'), id);
    --active;
    return pass;
  }, totalTimeoutMs: 3000 });
  assert.equal(peak, 2);
  assert.equal(paths.size, k);
  assert.equal(result.candidates.length, k);
  for (const row of result.candidates) {
    assert.match(row.diff, new RegExp('\\+' + row.id + '\\n'));
    assert.equal(row.verifierScore.features.identicalPatchVotes, 1);
  }
  for (const dir of paths) await assert.rejects(fs.stat(dir), { code: 'ENOENT' });
});

test('passing patch beats empty and failing evidence even when the latter claims success', async t => {
  const result = await runBestOfK({ ...await fixture(t), k: 3, runCandidate: async ctx => {
    if (ctx.id === 'arm-1') return pass;
    if (ctx.id === 'arm-2') return { ...await fix(ctx, 'bad\n'), verification: { status: 'PASSED', testsRun: 2, failures: 1 } };
    return fix(ctx);
  } });
  assert.equal(result.winnerId, 'arm-3');
  assert.equal(result.candidates[0].id, 'arm-3');
  assert.equal(result.candidates.find(r => r.id === 'arm-2').verifierScore.features.testsFailed, 1);
  assert.deepEqual(result.candidates, rankPatchCandidates(result.candidates));
  assert.deepEqual(Object.keys(result.rejectedReasons).sort(), ['arm-1','arm-2']);
});

test('deletion-only patch loses to an actual repair; deletion-only group abstains', async t => {
  const options = await fixture(t);
  const runCandidate = async ctx => {
    if (ctx.id === 'arm-2') return fix(ctx);
    await fs.unlink(file(ctx.workspace));
    return pass;
  };
  const result = await runBestOfK({ ...options, k: 2, runCandidate });
  assert.equal(result.winnerId, 'arm-2');
  assert.equal(result.candidates[1].verifierScore.features.allDeletion, 1);
  assert.match(result.candidates[1].diff, /\+\+\+ \/dev\/null\n@@ -1,1 \+0,0 @@/);
  const negative = await runBestOfK({ ...options, runCandidate });
  assert.equal(negative.recommended, false);
  assert.equal(negative.winnerId, null);
  assert.deepEqual(negative.selectionRationale, ['NO_ELIGIBLE_CANDIDATE']);
});

test('same SHA-256 gains two points over file Jaccard alone, independent of order and model identity', async t => {
  const result = await runBestOfK({ ...await fixture(t), k: 3, runCandidate: async ctx => ({
    ...await fix(ctx, ctx.id === 'arm-1' ? 'other\n' : 'same\n'), model: ctx.id, confidence: 1,
  }) });
  assert.deepEqual(result.candidates.map(c => [c.id, c.verifierScore.score, c.verifierScore.features.identicalPatchVotes]),
    [['arm-2',87,2], ['arm-3',87,2], ['arm-1',85,1]]);
  assert.equal(result.candidates[0].verifierScore.features.fileJaccardMean, 1);
  assert.deepEqual(rankPatchCandidates(result.candidates.toReversed()), result.candidates);
});

test('captures actual settlement events, rejects unknown writes and invalidates tests followed by a write', async t => {
  const result = await runBestOfK({ ...await fixture(t), k: 2, runCandidate: async ctx => {
    await fix(ctx);
    const verification = { type: 'repair_verification', status: 'PASSED', testsRun: 3 };
    if (ctx.id === 'arm-2') ctx.emit(verification);
    ctx.emit({ type: 'tool_settlement', toolName: 'edit', outcome: ctx.id === 'arm-1' ? 'UNKNOWN_EFFECT' : 'OK',
      mutationReceipt: ctx.id === 'arm-2' ? { effect: 'COMMITTED' } : undefined });
    if (ctx.id === 'arm-1') ctx.emit(verification);
  } });
  assert.equal(result.winnerId, null);
  assert.equal(result.candidates.find(r => r.id === 'arm-1').verifierScore.features.unknownReceipts, 1);
  assert.equal(result.candidates.find(r => r.id === 'arm-2').verification.status, 'STALE');
});

test('exact context, separated edits, CRLF, create and no-final-LF markers survive capture', async t => {
  const options = await fixture(t);
  const lines = Array.from({ length: 13 }, (_, i) => String(i));
  await fs.writeFile(path.join(options.workspace, 'multi.txt'), lines.join('\r\n'));
  const result = await runBestOfK({ ...options, runCandidate: async ctx => {
    lines[0] = 'head'; lines[12] = 'tail';
    await fs.writeFile(path.join(ctx.workspace, 'multi.txt'), lines.join('\r\n'));
    await fs.writeFile(path.join(ctx.workspace, 'new.txt'), '你好');
    return pass;
  } });
  const { diff, verifierScore } = result.candidates[0];
  assert.match(diff, /@@ -1,4 \+1,4 @@\n-0\r\n\+head\r\n/);
  assert.match(diff, /@@ -10,4 \+10,4 @@/);
  assert.match(diff, /-12\n\\ No newline at end of file\n\+tail\n\\ No newline at end of file/);
  assert.match(diff, /--- \/dev\/null\n\+\+\+ b\/new.txt\n@@ -0,0 \+1,1 @@\n\+你好\n\\ No newline/);
  assert.equal(verifierScore.features.hunkCount, 3);
});

test('shared request limit stops later dispatch without discarding a completed winner', async t => {
  let calls = 0;
  const result = await runBestOfK({ ...await fixture(t), k: 3, maxTotalRequests: 1,
    runCandidate: ctx => { calls++; return fix(ctx); } });
  assert.equal(calls, 1);
  assert.equal(result.winnerId, 'arm-1');
  assert.equal(result.budgetExhausted, true);
  assert.equal(result.budgetUsed.requests, 1);
});

test('USD and token reservations reject before dispatch, including one microdollar over', async t => {
  const options = await fixture(t);
  for (const limits of [{maxTotalTokens: 19}, {maxTotalUsd: 0.199999}]) {
    let calls = 0;
    const result = await runBestOfK({ ...options, k: 3, maxTotalUsd: 1, ...limits,
      requestBudget: { tokens: 10, usd: 0.1 }, runCandidate: ctx => { calls++; return fix(ctx); } });
    assert.equal(calls, 1);
    assert.deepEqual(result.budgetUsed, {requests: 1, tokens: 10, usd: 0.1});
    assert.equal(result.budgetExhausted, true);
  }
  const none = await runBestOfK({ ...options, requestBudget: {tokens: 1, usd: 0.000001} });
  assert.equal(none.budgetExhausted, true);
  assert.deepEqual(none.candidates, []);
});

test('atomic follow-on reservation trips shared fuse and aborts the other in-flight arm', async t => {
  const both = Promise.withResolvers();
  let started = 0, aborted = 0, sent = 0;
  const result = await runBestOfK({ ...await fixture(t), k: 3, totalTimeoutMs: 3000,
    maxTotalUsd: 0.3, maxTotalRequests: 5, requestBudget: { tokens: 20, usd: 0.1 },
    runCandidate: async ({ id, signal, reserveRequest }) => {
      signal.addEventListener('abort', () => aborted++, { once: true });
      sent++;
      if (++started === 2) both.resolve();
      await both.promise;
      if (id === 'arm-1') {
        reserveRequest({ tokens: 30, usd: 0.1 }); sent++;
        reserveRequest({ tokens: 1, usd: 0.000001 }); sent++;
      }
      await sleep(2000, null, { signal });
    } });
  assert.equal(started, 2); assert.equal(sent, 3); assert.equal(aborted, 2);
  assert.deepEqual(result.budgetUsed, { requests: 3, tokens: 70, usd: 0.3 });
  assert.equal(result.stopReason, 'BUDGET_EXHAUSTED');
  assert.equal(result.winnerId, null);
});

test('arm exception is isolated, charged once and never leaks error text or partial files', async t => {
  const result = await runBestOfK({ ...await fixture(t), k: 2, runCandidate: async ctx => {
    if (ctx.id === 'arm-2') return fix(ctx);
    await fix(ctx, 'partial'); throw new Error('PRIVATE_EXCEPTION');
  } });
  assert.equal(result.winnerId, 'arm-2');
  assert.equal(result.candidates[1].reasonCode, 'ARM_ERROR');
  assert.equal(result.candidates[1].verifierScore.score, 0);
  assert.equal(result.budgetUsed.requests, 2);
  assert.doesNotMatch(JSON.stringify(result), /PRIVATE_EXCEPTION|partial/);
});

test('an arm timeout cannot hold another winner hostage, even for a pending promise', async t => {
  const result = await runBestOfK({ ...await fixture(t), k: 2, armTimeoutMs: 300, totalTimeoutMs: 2500,
    runCandidate: ctx => ctx.id === 'arm-1' ? new Promise(() => {}) : fix(ctx) });
  assert.equal(result.cancelled, false);
  assert.equal(result.winnerId, 'arm-2');
  assert.equal(result.candidates[1].reasonCode, 'ARM_TIMEOUT');
});

test('total wall deadline covers all workers, stops admission and preserves closed results', async t => {
  const result = await runBestOfK({ ...await fixture(t), k: 3, maxConcurrency: 1, totalTimeoutMs: 350,
    runCandidate: ctx => ctx.id === 'arm-1' ? fix(ctx) : new Promise(() => {}) });
  assert.equal(result.stopReason, 'TOTAL_TIMEOUT');
  assert.equal(result.cancelled, true);
  assert.equal(result.winnerId, 'arm-1');
  assert.equal(result.candidates.length, 2);
});

test('external cancellation reaches all in-flight callbacks and never leaves a directory', async t => {
  const ctrl = new AbortController();
  let started = 0, cancelled = 0;
  const result = await runBestOfK({ ...await fixture(t), k: 3, signal: ctrl.signal, totalTimeoutMs: 2500,
    runCandidate: async ({ signal }) => {
      signal.addEventListener('abort', () => cancelled++, { once: true });
      if (++started === 2) ctrl.abort(new Error('PRIVATE_REASON'));
      await sleep(2000, null, { signal });
    } });
  assert.equal(started, 2); assert.equal(cancelled, 2);
  assert.equal(result.cancelled, true);
  assert.equal(result.budgetExhausted, false);
  assert.equal(result.winnerId, null);
  assert.doesNotMatch(JSON.stringify(result), /PRIVATE_REASON/);
});

test('pre-abort performs zero dispatches and has zero cost', async t => {
  const result = await runBestOfK({ ...await fixture(t), signal: AbortSignal.abort() });
  assert.deepEqual(result.budgetUsed, {requests: 0, tokens: 0, usd: 0});
  assert.deepEqual(result.candidates, []);
  assert.equal(result.cancelled, true);
});

test('invalid K, concurrency, money and deadline fail before any I/O', async t => {
  const options = await fixture(t);
  for (const k of [0, 4, -1, 1.5, NaN, '2', null]) await assert.rejects(runBestOfK({ ...options, k }), /Invalid k/);
  for (const limits of [{maxConcurrency: 3}, {maxConcurrency: 0}, {maxTotalUsd: 1e-7}, {maxTotalUsd: Infinity},
    {maxTotalTokens: -1}, {totalTimeoutMs: 0}, {requestBudget: {tokens: 0, usd: 0}}])
    await assert.rejects(runBestOfK({ ...options, ...limits }), RangeError);
  await assert.rejects(runBestOfK({ ...options, tempRoot: options.workspace }), /outside the workspace/);
});

test('protected paths excluded; links and changed binary files cannot smuggle partial patches', async t => {
  const options = await fixture(t);
  await fs.mkdir(path.join(options.workspace, '.git'));
  const result = await runBestOfK({ ...options, k: 2, runCandidate: async ctx => {
    assert.deepEqual(await fs.readdir(ctx.workspace), ['src']);
    await fix(ctx);
    if (ctx.id === 'arm-1') await fs.link(file(ctx.workspace), path.join(ctx.workspace, 'linked'));
    else await fs.writeFile(path.join(ctx.workspace, 'binary'), Buffer.from([0, 255]));
    return pass;
  } });
  assert.equal(result.winnerId, null);
  assert.ok(result.candidates.every(c => c.snapshotUnavailable && !c.diff));
  await fs.link(file(options.workspace), path.join(options.workspace, 'duplicate'));
  await assert.rejects(runBestOfK(options), /Linked paths/);
});

test('real ModelGate composes with the turn ledger and refuses retries before transport', async t => {
  const ledger = new BudgetLedger({ maxRequests: 5, maxTokens: 1000 });
  const identity = { accountId: 'a', projectId: 'p', sessionId: 's', taskId: 't', agentId: 'agent' };
  let sent = 0;
  const r = await runBestOfK({ ...await fixture(t), maxTotalRequests: 2,
    maxTotalUsd: 0.1, requestBudget: { tokens: 100, usd: 0.05 },
    runCandidate: async ({ signal, emit, onGate }) => {
      const gate = new ModelGate({ signal, emit, budget: ledger, identity });
      onGate(gate);
      for (let i = 0; i < 3; i++) {
        const id = await gate.admit({ body: JSON.stringify({ max_tokens: 20 }) });
        sent++;
        gate.settleOperation({ reservationId: id, status: 'SUCCEEDED', usage: { inputTokens: 2, outputTokens: 3 } });
      }
    } });
  assert.equal(sent, 2);
  assert.equal(ledger.snapshot().requests, 2);
  assert.equal(ledger.snapshot().tokens, 10);
  assert.equal(r.stopReason, 'BUDGET_EXHAUSTED');
  assert.deepEqual(r.budgetUsed, { requests: 2, tokens: 200, usd: 0.1 });
});

test('ModelGate rejects even the first request if it exceeds its token or cost ceiling', async t => {
  const options = await fixture(t);
  for (const [max_tokens, maxCostMicros] of [[200, 1], [1, 101]]) {
    let sent = 0;
    const r = await runBestOfK({ ...options, maxTotalUsd: 1, requestBudget: { tokens: 100, usd: 0.0001 },
      runCandidate: async ({ signal, onGate }) => {
        const gate = new ModelGate({ signal });
        onGate(gate);
        await gate.admit({ body: JSON.stringify({ max_tokens }) }, { maxCostMicros });
        sent++;
      } });
    assert.equal(sent, 0);
    assert.equal(r.stopReason, 'BUDGET_EXHAUSTED');
  }
});

test('verification bound to an older snapshot is stale even without an explicit write event', async t => {
  const result = await runBestOfK({ ...await fixture(t), k: 2, runCandidate: async ctx => {
    const before = await workspaceHash(ctx.workspace);
    await fix(ctx);
    const hash = ctx.id === 'arm-1' ? before : await workspaceHash(ctx.workspace);
    return { ...pass, verification: { ...pass.verification, candidateHash: hash } };
  } });
  assert.equal(result.winnerId, 'arm-2');
  assert.equal(result.candidates[1].verification.status, 'STALE');
});

test('unreserved telemetry is a protocol violation, never a new allowance or valid winner', async t => {
  const result = await runBestOfK({ ...await fixture(t), k: 3, maxConcurrency: 1,
    runCandidate: async ctx => ({ ...await fix(ctx), telemetry: { requestCount: 2, costUsd: 1 } }) });
  assert.equal(result.stopReason, 'UNRESERVED_USAGE');
  assert.equal(result.budgetExhausted, true);
  assert.equal(result.winnerId, null);
  assert.equal(result.candidates.length, 1);
  assert.equal(result.candidates[0].telemetry.unknownRequests, 1);
});

test('a malformed event cannot reject the worker pool or discard another candidate', async t => {
  const result = await runBestOfK({ ...await fixture(t), k: 2, runCandidate: async ctx => {
    if (ctx.id === 'arm-1') ctx.emit({ type: 'repair_verification', invalid: () => {} });
    return fix(ctx);
  } });
  assert.equal(result.winnerId, 'arm-2');
  assert.equal(result.candidates[1].reasonCode, 'ARM_ERROR');
});

test('unexpected settlement in ModelGate fails closed and retains the original reservation', async t => {
  const result = await runBestOfK({ ...await fixture(t), k: 2, maxConcurrency: 1, requestBudget: {tokens: 100, usd: 0},
    runCandidate: async ({ signal, onGate }) => {
      const gate = new ModelGate({ signal });
      onGate(gate);
      const id = await gate.admit({body: JSON.stringify({max_tokens: 20})});
      gate.settleOperation({reservationId: id, usage: {inputTokens: 90, outputTokens: 20}, status: 'SUCCEEDED'});
    } });
  assert.equal(result.stopReason, 'UNRESERVED_USAGE');
  assert.equal(result.winnerId, null);
  assert.equal(result.budgetUsed.tokens, 100);
  assert.equal(result.candidates.length, 1);
});

test('a cached reservation handle cannot spend after the candidate closes', async t => {
  let reserve;
  const result = await runBestOfK({ ...await fixture(t), runCandidate: ctx => {
    reserve = ctx.reserveRequest;
    return fix(ctx);
  } });
  assert.throws(() => reserve(), /closed/);
  assert.deepEqual(result.budgetUsed, {requests: 1, tokens: 1, usd: 0});
});
