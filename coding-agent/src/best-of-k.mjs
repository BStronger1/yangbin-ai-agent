import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { diff as lineDiff } from 'node:util';
import { isUtf8 } from 'node:buffer';
import { workspaceHash } from './sandbox.mjs';
import { protectedPart, resolveWorkspacePath } from './workspace-path.mjs';
import { rankPatchCandidates, VERIFIER_VERSION } from './patch-verifier.mjs';

const integer = (name, value, min, max) => {
  if (!Number.isSafeInteger(value) || value < min || value > max) throw new RangeError(`Invalid ${name}`);
  return value;
};
// Compare and add integers only. Never round a sub-microdollar ceiling up.
function micros(usd) {
  if (typeof usd !== 'number') throw new RangeError('Invalid USD');
  const n = Math.round(usd * 1e6);
  if (!Number.isSafeInteger(n) || n < 0 || usd > 1_000_000_000 || n / 1e6 !== usd) throw new RangeError('Invalid USD (six decimal places max)');
  return n;
}
function charge({ tokens, usd }) {
  return { tokens: integer('tokens', tokens, 1, 1_000_000_000), cost: micros(usd) };
}

// Private, read-only by construction: the buffers never leave this module. No
// symlinks, hardlinks, VCS metadata or credentials in the working copies.
async function snapshot(root, check, baseline = false) {
  const files = new Map(), dirs = [];
  let entries = 0, bytes = 0;
  if ((await fs.lstat(root)).isSymbolicLink() || await fs.realpath(root) !== root) throw new Error('Linked workspace');
  async function walk(prefix, depth) {
    check();
    if (depth > 20) throw new Error('Snapshot depth exceeded');
    const dir = await fs.opendir(path.join(root, prefix));
    for await (const entry of dir) {
      check();
      if (++entries > 2000) throw new Error('Snapshot entry limit exceeded');
      if (baseline && protectedPart(entry.name)) continue;
      if (/[\x00-\x1f"\x7f]/.test(entry.name)) throw new Error('Unsafe patch path');
      const name = prefix + entry.name;
      const file = await resolveWorkspacePath(root, name);
      const stat = await fs.lstat(file);
      if (stat.isDirectory()) {
        dirs.push(name);
        await walk(name + '/', depth + 1);
      } else {
        if (!stat.isFile() || stat.nlink !== 1 || files.size >= 1000 || (bytes += stat.size) > 32 * 1024 * 1024)
          throw new Error('Unsafe or oversized snapshot');
        const handle = await fs.open(file, fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW ?? 0));
        try {
          const opened = await handle.stat();
          if (opened.dev !== stat.dev || opened.ino !== stat.ino || opened.nlink !== 1 || opened.size !== stat.size)
            throw new Error('Snapshot changed during capture');
          const data = await handle.readFile();
          if (data.length !== stat.size) throw new Error('Snapshot changed during capture');
          files.set(name, { data, mode: stat.mode & 0o111 ? '100755' : '100644' });
        } finally { await handle.close(); }
      }
    }
  }
  await walk('', 0);
  return { files, dirs };
}
async function materialize(tree, workspace, check) {
  await fs.mkdir(workspace, { mode: 0o700 });
  for (const dir of tree.dirs) {
    check();
    await fs.mkdir(path.join(workspace, dir), { mode: 0o700 });
  }
  for (const [name, file] of tree.files) {
    check();
    await fs.writeFile(path.join(workspace, name), file.data, { flag: 'wx', mode: file.mode === '100755' ? 0o700 : 0o600 });
  }
}

function lines(file) {
  if (!file) return [];
  if (!isUtf8(file.data) || file.data.includes(0) || file.data.length > 2_000_000)
    throw new Error('Cannot represent changed file as a bounded UTF-8 patch');
  const text = file.data.toString();
  if (text.split('\n', 100_001).length > 100_000) throw new Error('Changed file has too many lines');
  if (/\r(?!\n)/.test(text)) throw new Error('Unsupported bare carriage return');
  return text.match(/[^\n]*\n|[^\n]+$/g) ?? [];
}
// Node 24 util.diff: +1 consumes an old line, -1 a new line. Keep LF in
// the tokens (including CRLF) so final-newline changes survive SHA voting.
function hunks(oldLines, newLines) {
  let start = 0, end = 0;
  const n = Math.min(oldLines.length, newLines.length);
  while (start < n && oldLines[start] === newLines[start]) start++;
  while (end < n - start && oldLines.at(-1 - end) === newLines.at(-1 - end)) end++;
  start = Math.max(0, start - 3);
  end = Math.max(0, end - 3);
  const left = oldLines.slice(start, oldLines.length - end), right = newLines.slice(start, newLines.length - end);
  if (left.length + right.length > 8000 || left.length * right.length > 4_000_000) throw new Error('Diff work limit exceeded');
  const edits = lineDiff(left, right);
  let a = start, b = start, next = 0, out = '';
  for (let i = 0; i < edits.length; i++) {
    if (edits[i][0] === 0) continue;
    const from = Math.max(next, i - 3);
    a += from - next; b += from - next;
    let last = i;
    for (let j = i + 1; j < edits.length && j <= last + 7; j++) if (edits[j][0]) last = j;
    next = Math.min(edits.length, last + 4);
    let removed = 0, added = 0, body = '';
    for (let j = from; j < next; j++) {
      const [op, line] = edits[j];
      if (op >= 0) removed++;
      if (op <= 0) added++;
      body += (op > 0 ? '-' : op < 0 ? '+' : ' ') + line;
      if (!line.endsWith('\n')) body += '\n\\ No newline at end of file\n';
    }
    out += `@@ -${removed ? a + 1 : a},${removed} +${added ? b + 1 : b},${added} @@\n${body}`;
    a += removed; b += added; i = next - 1;
  }
  return out;
}
function unifiedDiff(before, after, check) {
  const parts = [];
  let bytes = 0;
  for (const name of [...new Set([...before.keys(), ...after.keys()])].sort()) {
    check();
    const a = before.get(name), b = after.get(name);
    if (a && b && a.mode === b.mode && a.data.equals(b.data)) continue;
    if (path.basename(name).toLowerCase() === '.yangbin-policy.json') throw new Error('Protected policy');
    let patch = `diff --git a/${name} b/${name}\n`;
    if (!a) patch += `new file mode ${b.mode}\n`;
    else if (!b) patch += `deleted file mode ${a.mode}\n`;
    else if (a.mode !== b.mode) patch += `old mode ${a.mode}\nnew mode ${b.mode}\n`;
    const body = hunks(lines(a), lines(b));
    if (body) patch += `--- ${a ? 'a/' + name : '/dev/null'}\n+++ ${b ? 'b/' + name : '/dev/null'}\n${body}`;
    if ((bytes += Buffer.byteLength(patch)) > 2_000_000) throw new Error('Patch too large');
    parts.push(patch);
  }
  return parts.join('');
}

/** Pure, shared by the scheduler and the offline ablation. No model, strategy or ground-truth labels. */
export function selectBestOfK(rows) {
  const candidates = rankPatchCandidates(rows);
  const winner = candidates.find(c => c.verifierScore.recommended);
  const rejectedReasons = Object.fromEntries(candidates.filter(c => c !== winner).map(c => [c.id,
    [c.reasonCode, ...c.verifierScore.warnings, c.verifierScore.recommended ? 'LOWER_RANK_OR_TIE' : 'NOT_RECOMMENDED'].filter(Boolean)]));
  return {
    verifierVersion: VERIFIER_VERSION, candidates, winnerId: winner?.id ?? null,
    recommended: Boolean(winner), advisoryOnly: true,
    selectionRationale: winner?.verifierScore.signals ?? ['NO_ELIGIBLE_CANDIDATE'], rejectedReasons,
  };
}

// Consume the same evidence events as the single-agent runtime. Do not keep
// tool output, absolute paths, prompts, provider errors or model self-scores.
function evidence() {
  let verification, visualCheck, finalStatus, denialCount = 0, unknownRequests = 0, exceptionCount = 0;
  const receipts = new Map();
  function emit(event) {
    const { type, errorClass, toolName, toolCallId, mutationReceipt } = event;
    if (type === 'repair_verification') verification = event;
    if (type === 'status') finalStatus = event.status;
    if (type === 'visual_check') visualCheck = { ...event, stale: event.phase !== 'after' };
    if (type === 'model_attempt') {
      if (event.phase === 'LOCAL_REJECTED') denialCount++;
      if (['STREAM_INTERRUPTED', 'DELIVERY_UNKNOWN'].includes(event.phase)) unknownRequests++;
    }
    if (type === 'tool_settlement' && errorClass === 'DENIED') denialCount++;
    if (type === 'error' || type === 'tool_settlement' && ['TOOL_ERROR','CANCELLED','UNKNOWN_EFFECT'].includes(errorClass)) exceptionCount++;
    if (type === 'tool_end' || type === 'tool_settlement') {
      const receipt = mutationReceipt ?? event.receipt;
      if (receipt || event.outcome === 'UNKNOWN_EFFECT') {
        const effect = receipt?.effect ?? receipt?.status ?? 'UNKNOWN';
        receipts.set(`${toolCallId ?? receipts.size}:${effect}`, { effect });
      }
      if (receipt || ['write','edit','bash','git_rollback'].includes(toolName)) {
        if (verification) verification = { ...verification, status: 'STALE' };
        if (visualCheck) visualCheck = { ...visualCheck, stale: true };
      }
    }
  }
  function collect(result, usage) {
    const t = result.telemetry ?? {};
    const observed = [...receipts.values(), ...(result.receipts ?? [])];
    const status = finalStatus ?? result.status ?? 'SUCCEEDED';
    for (const r of [result.receipt, result.mutationReceipt]) if (r) observed.push(r);
    return structuredClone({
      status: ['SUCCEEDED','FAILED','PARTIAL','ERROR','INTERRUPTED','CANCELLED'].includes(status) ? status : 'UNKNOWN',
      verification: verification ?? result.verification ?? result.repairVerification,
      visualCheck: visualCheck ?? result.visualCheck, receipts: observed,
      snapshotUnavailable: result.snapshotUnavailable === true, recoveryRequired: result.recoveryRequired === true,
      telemetry: { requestCount: usage.requests, totalTokens: usage.tokens, costUsd: usage.cost / 1e6,
        denialCount: Math.max(denialCount, integer('denialCount', t.denialCount ?? 0, 0, 1_000_000)),
        unknownRequests: Math.max(unknownRequests, integer('unknownRequests', t.unknownRequests ?? 0, 0, 1_000_000)),
        exceptionCount: Math.max(exceptionCount, integer('exceptionCount', t.exceptionCount ?? 0, 0, 1_000_000)) },
    });
  }
  return { emit, collect };
}

// Race only the trusted host callback. Our own file operations always settle
// before cleanup; a hung promise must not hold the whole group open forever.
async function invoke(run, context) {
  const { signal } = context;
  let cancel;
  const aborted = new Promise((_, reject) => { cancel = () => reject(signal.reason); });
  signal.addEventListener('abort', cancel, { once: true });
  try {
    signal.throwIfAborted();
    return await Promise.race([aborted, Promise.resolve().then(() => {
      signal.throwIfAborted();
      return run(context);
    })]);
  } finally { signal.removeEventListener('abort', cancel); }
}

/**
 * Run trusted, cooperative host executors only (not JS supplied by a model).
 * Dispatch pays one non-refundable worst-case request up front. Every follow-on
 * request must synchronously reserveRequest({tokens, usd}) BEFORE sending it.
 * Default charge is a single local fixture unit; no provider is invoked here.
 */
export async function runBestOfK({ workspace, runCandidate, k = 1, maxConcurrency = 2,
  maxTotalRequests = 60, maxTotalTokens = 1_000_000, maxTotalUsd = 0,
  requestBudget = { tokens: 1, usd: 0 }, totalTimeoutMs = 120_000, armTimeoutMs = totalTimeoutMs,
  signal, tempRoot = os.tmpdir() }) {
  integer('k', k, 1, 3);
  integer('maxConcurrency', maxConcurrency, 1, 2);
  integer('maxTotalRequests', maxTotalRequests, 0, 100_000);
  integer('maxTotalTokens', maxTotalTokens, 0, 1_000_000_000);
  integer('totalTimeoutMs', totalTimeoutMs, 1, 3_600_000);
  integer('armTimeoutMs', armTimeoutMs, 1, 3_600_000);
  if (typeof runCandidate !== 'function') throw new TypeError('runCandidate is required');
  const first = charge(requestBudget), cap = micros(maxTotalUsd);
  const deadline = performance.now() + totalTimeoutMs;
  const group = new AbortController();
  const abort = () => group.abort('CANCELLED');
  if (signal?.aborted) abort();
  else signal?.addEventListener('abort', abort, { once: true });
  const timer = setTimeout(() => group.abort('TOTAL_TIMEOUT'), totalTimeoutMs);
  const used = { requests: 0, tokens: 0, cost: 0 }, rows = [];
  let parent, sandbox, baseline, next = 1;
  function check() {
    if (performance.now() >= deadline) group.abort('TOTAL_TIMEOUT');
    group.signal.throwIfAborted();
  }
  const fits = amount => used.requests < maxTotalRequests && amount.tokens <= maxTotalTokens - used.tokens && amount.cost <= cap - used.cost;
  // No await between checking ALL dimensions and debiting both ledgers.
  function reserve(usage, amount) {
    check();
    if (!fits(amount)) {
      group.abort('BUDGET_EXHAUSTED');
      throw new Error('Shared budget exhausted');
    }
    for (const ledger of [used, usage]) {
      ledger.requests++; ledger.tokens += amount.tokens; ledger.cost += amount.cost;
    }
  }
  async function arm(id) {
    const local = new AbortController();
    const armSignal = AbortSignal.any([group.signal, local.signal]);
    const until = performance.now() + armTimeoutMs;
    const timeout = setTimeout(() => local.abort('ARM_TIMEOUT'), armTimeoutMs);
    const usage = { requests: 0, tokens: 0, cost: 0 };
    const log = evidence();
    const dir = path.join(sandbox, id), sessionDir = path.join(sandbox, `${id}-session`);
    let running = false, prepaid = true;
    function guard() {
      check();
      if (performance.now() >= until) local.abort('ARM_TIMEOUT');
      armSignal.throwIfAborted();
    }
    function reserveRequest(amount) {
      guard();
      if (!running) throw new Error('Candidate is closed');
      reserve(usage, amount === undefined ? first : charge(amount));
    }
    // runAgent's onGate hook. Compose with, never replace the effect of, the
    // existing per-turn ledger and Java approval. Includes transport retries
    // and compactions; the first gate admission consumes the prepaid slot.
    function onGate(gate) {
      const inner = gate.budget;
      gate.budget = {
        reserve(op) {
          guard();
          if (!running) throw new Error('Candidate is closed');
          if (op.reservedTokens > first.tokens || (op.maxCostMicros ?? 0) > first.cost) {
            group.abort('BUDGET_EXHAUSTED');
            throw new Error('Request exceeds its prepaid ceiling');
          }
          if (!prepaid) reserveRequest();
          prepaid = false;
          return inner ? inner.reserve(op) : op.requestId;
        },
        settle(op) {
          const actual = op.usage;
          if (running && actual && (actual.inputTokens + actual.outputTokens > first.tokens ||
              actual.costMicros > first.cost)) group.abort('UNRESERVED_USAGE');
          return inner?.settle(op);
        },
      };
    }
    try {
      await materialize(baseline, dir, guard);
      await fs.mkdir(sessionDir, { mode: 0o700 });
      guard();
      reserve(usage, first);
      running = true;
      const result = await invoke(runCandidate, { id, workspace: dir, sessionDir, signal: armSignal, reserveRequest, onGate, emit: log.emit });
      running = false;
      guard();
      const t = result?.telemetry;
      if (t?.requestCount > usage.requests || t?.totalTokens > usage.tokens ||
          (t?.costUsd != null && micros(t.costUsd) > usage.cost)) {
        group.abort('UNRESERVED_USAGE');
        guard();
      }
      const data = log.collect(result ?? {}, usage);
      const after = await snapshot(dir, guard);
      const v = data.verification;
      if (v?.snapshotHash || v?.candidateHash) {
        const hash = await workspaceHash(dir);
        if ([v.snapshotHash, v.candidateHash].some(h => h != null && h !== hash)) v.status = 'STALE';
      }
      const diff = unifiedDiff(baseline.files, after.files, guard);
      guard();
      rows.push({ id, diff, ...data });
    } catch {
      const reasonCode = armSignal.reason ?? 'ARM_ERROR';
      // Keep observed receipts on failure, but don't let broken event data
      // reject Promise.all and race the cleanup of another active arm.
      let data;
      try { data = log.collect({}, usage); }
      catch { data = evidence().collect({}, usage); }
      data.telemetry.exceptionCount++;
      if (reasonCode === 'UNRESERVED_USAGE') data.telemetry.unknownRequests++;
      rows.push({ id, diff: '', ...data, snapshotUnavailable: true, reasonCode,
        status: group.signal.aborted ? 'CANCELLED' : local.signal.aborted ? 'INTERRUPTED' : 'FAILED' });
    } finally {
      running = false;
      clearTimeout(timeout);
    }
  }
  async function worker() {
    while (!group.signal.aborted && next <= k) {
      if (!fits(first)) { group.abort('BUDGET_EXHAUSTED'); break; }
      await arm(`arm-${next++}`);
    }
  }
  try {
    check();
    if (!fits(first)) group.abort('BUDGET_EXHAUSTED');
    check();
    const source = await fs.realpath(workspace);
    parent = await fs.realpath(tempRoot);
    const relative = path.relative(source, parent);
    if (parent === os.homedir() || (!path.isAbsolute(relative) && relative !== '..' && !relative.startsWith('..' + path.sep)))
      throw new Error('Temporary directory must be outside the workspace');
    if ((await fs.lstat(workspace)).isSymbolicLink()) throw new Error('Linked workspace');
    baseline = await snapshot(source, check, true);
    check();
    sandbox = await fs.mkdtemp(path.join(parent, 'yangbin-bok-'));
    // Don't start a second worker just to deny its known-unfunded first request.
    const width = Math.min(k, maxConcurrency, maxTotalRequests, Math.floor(maxTotalTokens / first.tokens),
      first.cost ? Math.floor(cap / first.cost) : k);
    await Promise.all(Array.from({ length: width }, worker));
    check();
  } catch (error) {
    if (error !== group.signal.reason) throw error;
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', abort);
    if (sandbox) {
      if (path.dirname(sandbox) !== parent || !/^yangbin-bok-[a-zA-Z0-9]{6}$/.test(path.basename(sandbox)) ||
          await fs.realpath(parent) !== parent) throw new Error('Unsafe cleanup path');
      await fs.rm(sandbox, { recursive: true, force: true, maxRetries: 3 });
    }
  }
  const selected = selectBestOfK(rows);
  const stopReason = group.signal.reason ?? (performance.now() >= deadline ? 'TOTAL_TIMEOUT' : null);
  return { ...selected, k, stopReason,
    budgetUsed: { requests: used.requests, tokens: used.tokens, usd: used.cost / 1e6 },
    budgetExhausted: ['BUDGET_EXHAUSTED', 'UNRESERVED_USAGE'].includes(stopReason) || used.requests === maxTotalRequests ||
      used.tokens === maxTotalTokens || cap > 0 && used.cost === cap,
    cancelled: stopReason === 'CANCELLED' || stopReason === 'TOTAL_TIMEOUT',
  };
}
