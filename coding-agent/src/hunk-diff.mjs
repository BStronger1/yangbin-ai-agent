import fs from 'node:fs/promises';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { promisify } from 'node:util';
import { confined, validatePath } from './repo-nav.mjs';
import { atomicReplace, fileHash, sha256 } from './file-operations.mjs';

const marker = '\\ No newline at end of file';
const range = /^@@ -(\d{1,8})(?:,(\d{1,8}))? \+(\d{1,8})(?:,(\d{1,8}))? @@(?: .*)?$/;
const offset = (start, count) => start - (count ? 1 : 0);
function requireDiff(ok) {
  if (!ok) throw new Error('Invalid or unsupported unified diff');
}
function fileName(header, prefix) {
  requireDiff(header?.startsWith(prefix));
  const name = header.slice(4).split('\t')[0];
  if (name === '/dev/null') return null;
  const file = name.replace(prefix === '--- ' ? /^a\// : /^b\//, '');
  requireDiff(file.length <= 1024 && !/[\x00-\x1f\x7f"<>|?*]/.test(file) &&
    file.split('/').every(p => p && p !== '.' && !/^(?:\.yangbin-policy\.json|git~\d+|\.git~\d+|\.gitmodules|\.gitattributes)$/i.test(p)));
  return validatePath(file, false);
}

export function parseUnifiedDiffHunks(diffText) {
  requireDiff(typeof diffText === 'string' && Buffer.byteLength(diffText) <= 2_000_000 && !diffText.includes('\0') && diffText.isWellFormed());
  const rows = diffText.replaceAll('\r\n', '\n').split('\n');
  if (rows.at(-1) === '') rows.pop();
  const hunks = [], seen = new Set();
  let i = 0;
  while (i < rows.length) {
    const git = rows[i].startsWith('diff --git ') ? rows[i++] : null;
    while (/^(?:index [a-f\d]+\.\.[a-f\d]+(?: 100[67]\d\d)?|(?:new|deleted) file mode 100[67]\d\d)$/.test(rows[i])) i++;
    const from = fileName(rows[i++], '--- '), to = fileName(rows[i++], '+++ ');
    const filePath = from ?? to, kind = !from ? 'create' : !to ? 'delete' : 'modify';
    requireDiff(filePath && (!from || !to || from === to) && (!git || git === `diff --git a/${filePath} b/${filePath}`));
    const key = filePath.normalize().toLowerCase();
    requireDiff(!seen.has(key));
    seen.add(key);
    let index = 0, end = 0, delta = 0, oldEof = false, newEof = false;
    do {
      const header = rows[i++], m = range.exec(header);
      requireDiff(m && hunks.length < 4096 && !oldEof && !newEof);
      const oldStart = +m[1], oldCount = +(m[2] ?? 1), newStart = +m[3], newCount = +(m[4] ?? 1);
      const start = offset(oldStart, oldCount);
      requireDiff(start >= end && offset(newStart, newCount) === start + delta && start + delta >= 0);
      end = start + oldCount;
      delta += newCount - oldCount;
      const lines = [];
      let addedCount = 0, removedCount = 0, context = 0;
      while (context + removedCount < oldCount || context + addedCount < newCount) {
        const line = rows[i++];
        requireDiff(line && ' +-'.includes(line[0]));
        lines.push(line);
        if (line[0] === '+') addedCount++;
        else if (line[0] === '-') removedCount++;
        else context++;
        if (rows[i] === marker) {
          if (line[0] !== '+') oldEof = true;
          if (line[0] !== '-') newEof = true;
          requireDiff((!oldEof || removedCount + context === oldCount) && (!newEof || addedCount + context === newCount));
          lines.push(rows[i++]);
        }
      }
      requireDiff(context + removedCount === oldCount && context + addedCount === newCount && addedCount + removedCount > 0);
      requireDiff(kind === 'modify' || (!index && !start && (from ? !newCount : !oldCount)));
      const riskFlags = [];
      if (!addedCount) riskFlags.push('PURE_DELETE');
      if (lines.length > 500 || Buffer.byteLength(lines.join('\n')) > 65536) riskFlags.push('LARGE_HUNK');
      const hash = sha256([kind, header, ...lines].join('\n')).slice(0, 8);
      hunks.push({ hunkId: `${filePath}#${index++}:${hash}`, filePath, kind, oldStart, oldCount, newStart, newCount,
        header, lines, addedCount, removedCount, riskFlags });
    } while (rows[i]?.startsWith('@@ '));
  }
  requireDiff(hunks.length);
  return hunks;
}

// Source offsets never include changes made by a previous accepted (or skipped) hunk.
function merge(before, hunks, conflicts) {
  const source = (before ?? '').match(/[^\n]*\n|[^\n]+$/g) ?? [];
  const eol = source.find(line => line.endsWith('\n'))?.endsWith('\r\n') ? '\r\n' : '\n';
  const output = [];
  let cursor = 0;
  for (const h of hunks) {
    const start = offset(h.oldStart, h.oldCount);
    output.push(source.slice(cursor, start).join(''));
    cursor = start;
    if (h.lines.at(-1) === marker && h.lines.at(-2)[0] !== '-' && start + h.oldCount !== source.length) conflicts.add(h.hunkId);
    if (start > source.length || (start && !source[start-1]?.endsWith('\n') && !h.oldCount)) conflicts.add(h.hunkId);
    for (let i = 0; i < h.lines.length; i++) {
      const line = h.lines[i], noEol = h.lines[i+1] === marker;
      if (noEol) i++;
      if (line[0] === '+') output.push(line.slice(1) + (noEol ? '' : eol));
      else {
        const raw = source[cursor++];
        if (raw?.replace(/\r\n$/, '\n') !== line.slice(1) + (noEol ? '' : '\n')) conflicts.add(h.hunkId);
        if (line[0] === ' ') output.push(raw);
      }
    }
  }
  output.push(source.slice(cursor).join(''));
  const text = output.join('');
  if (hunks[0].kind === 'delete') {
    if (text !== '') conflicts.add(hunks[0].hunkId);
    return null;
  }
  return text;
}

function noEffect(all, conflicts = [], branchCreated = null) {
  return { effect: 'NO_EFFECT', conflict: !!conflicts.length, conflictHunkIds: conflicts,
    appliedHunkIds: [], rejectedHunkIds: all, files: [], branchCreated, rollbackToken: null };
}
const digest = text => text === null ? null : sha256(text);
async function prepare({workspace, diffText, acceptedHunkIds, expectedBeforeHashes}) {
  const root = await fs.realpath(workspace), hunks = parseUnifiedDiffHunks(diffText);
  requireDiff(Array.isArray(acceptedHunkIds));
  const all = hunks.map(h => h.hunkId), accepted = new Set(acceptedHunkIds);
  requireDiff(accepted.size === acceptedHunkIds.length);
  const selected = hunks.filter(h => accepted.has(h.hunkId));
  requireDiff(selected.length === accepted.size);
  const conflicts = new Set(), files = [];
  let total = 0;
  for (const [filePath, group] of Object.entries(Object.groupBy(selected, h => h.filePath))) {
    const location = await confined(root, filePath, null, true);
    const beforeSha256 = await fileHash(location);
    let before = null;
    if (beforeSha256 !== null) {
      try { before = await fs.readFile(location, 'utf8'); }
      catch (error) { if (error.code !== 'ENOENT') throw error; }
    }
    total += Buffer.byteLength(before ?? '');
    requireDiff(total <= 8_000_000 && !before?.includes('\0'));
    const ids = group.map(h => h.hunkId);
    if ((group[0].kind === 'create') !== (before === null) || digest(before) !== beforeSha256 ||
        (expectedBeforeHashes !== undefined && (!expectedBeforeHashes || !Object.hasOwn(expectedBeforeHashes, filePath) || expectedBeforeHashes[filePath] !== beforeSha256))) {
      ids.forEach(id => conflicts.add(id));
      continue;
    }
    const content = merge(before, group, conflicts);
    requireDiff(Buffer.byteLength(content ?? '') <= 262144);
    files.push({filePath, beforeSha256, afterSha256: digest(content), content, before, ids});
  }
  // File/directory collisions must fail before staging even when both paths are new.
  const paths = new Set(files.map(f => f.filePath.normalize().toLowerCase()));
  for (const name of paths) {
    for (let i = name.indexOf('/'); i >= 0; i = name.indexOf('/', i + 1)) requireDiff(!paths.has(name.slice(0, i)));
  }
  return {root, files, all, selected: selected.map(h => h.hunkId), skipped: all.filter(id => !accepted.has(id)), conflicts: [...conflicts]};
}

export async function previewSelectiveHunkApply(options) {
  const {all, selected, skipped, files, conflicts} = await prepare(options);
  if (conflicts.length) return noEffect(all, conflicts);
  return {...noEffect(skipped), acceptedHunkIds: selected, files: files.map(({filePath, beforeSha256, afterSha256, content}) =>
    ({filePath, beforeSha256, afterSha256, content}))};
}
function validateBranch(name) {
  if (typeof name !== 'string' || !/^[a-zA-Z0-9._/-]{1,64}$/.test(name) || name.startsWith('-') ||
      name.includes('..') || /^(main|master|HEAD)$/i.test(name) || name.endsWith('.') ||
      name.split('/').some(p => !p || p.startsWith('.') || /\.lock$/i.test(p))) throw Error('Invalid or protected branch');
}
async function repository(root, branch, create) {
  const dir = path.join(root, '.git');
  const stat = await fs.lstat(dir).catch(() => null);
  if (!stat?.isDirectory() || stat.isSymbolicLink()) throw Error('Expected a standalone Git repository root');
  // Git metadata and branch subdirectories may not redirect through filesystem links.
  const refs = ['HEAD', 'index', 'config', 'objects', 'packed-refs', 'logs/HEAD', `refs/heads/${branch}`, `logs/refs/heads/${branch}`];
  for (const ref of refs) {
    let current = dir;
    for (const part of ref.split('/')) {
      current = path.join(current, part);
      try {
        if ((await fs.lstat(current)).isSymbolicLink()) throw Error('Linked Git metadata rejected');
      } catch (error) {
        if (error.code === 'ENOENT') break;
        throw error;
      }
    }
  }
  const env = Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^git_/i.test(k)));
  const empty = process.platform === 'win32' ? 'NUL' : '/dev/null';
  Object.assign(env, {GIT_CEILING_DIRECTORIES: path.dirname(root), GIT_CONFIG_NOSYSTEM:'1', GIT_CONFIG_GLOBAL:empty, GIT_TERMINAL_PROMPT:'0'});
  const git = async (...args) => (await promisify(execFile)('git', ['-c', `core.hooksPath=${empty}`, '-c', 'core.fsmonitor=false',
    '-c', 'submodule.recurse=false', ...args], {cwd: root, env, timeout: 15000, windowsHide: true})).stdout.trim();
  const [top, common] = (await git('rev-parse', '--show-toplevel', '--git-common-dir')).split(/\r?\n/);
  if (!common || path.relative(root, await fs.realpath(top)) || path.relative(dir, await fs.realpath(path.resolve(root,common))))
    throw Error('Git repository root mismatch');
  await git('rev-parse', '--verify', 'HEAD');
  if (create) await git('checkout', '-b', branch);
  if (await git('symbolic-ref', 'HEAD') !== `refs/heads/${branch}`) throw Error('Git branch changed');
}

// A token references a private, bounded process-local snapshot, never paths supplied by a receipt.
const snapshots = new Map(), busy = new Set();
async function locked(root, operation) {
  if (busy.has(root)) throw Error('Workspace busy');
  busy.add(root);
  try { return await operation(); } finally { busy.delete(root); }
}
const reverse = file => ({...file, content: file.before, before: file.content,
  beforeSha256: file.afterSha256, afterSha256: file.beforeSha256});
async function check(root, files) {
  const conflicts = [];
  for (const f of files) {
    const location = await confined(root, f.filePath, null, true);
    if (await fileHash(location) !== f.beforeSha256) conflicts.push(...f.ids);
  }
  return conflicts;
}
async function replace(root, file) {
  const resolve = () => confined(root, file.filePath, null, true);
  const location = await resolve();
  if (file.content === null) {
    if (await fileHash(location) !== file.beforeSha256) throw Error('File changed before removal');
    await fs.unlink(location);
  } else {
    await atomicReplace({location, content: file.content, beforeHash: file.beforeSha256, resolve});
  }
}
async function writeBatch(root, files) {
  const done = [];
  for (const file of files) {
    try {
      await replace(root, file);
      done.push(file);
    } catch (error) {
      // Compensate only our own writes. Never claim NO_EFFECT on uncertain I/O.
      for (const previous of done.reverse()) await replace(root, reverse(previous));
      const conflicts = await check(root, [file]);
      if (conflicts.length && /File changed/.test(error.message)) return conflicts;
      throw error;
    }
  }
  return [];
}
const hashes = ({filePath, beforeSha256, afterSha256}) => ({filePath, beforeSha256, afterSha256});
export async function applySelectiveHunks(options) {
  const branch = options.createBranchName ?? null;
  if (branch !== null) validateBranch(branch);
  const {root, files, all, selected, skipped, conflicts} = await prepare(options);
  if (conflicts.length || !files.length) return noEffect(all, conflicts);
  return locked(root, async () => {
    let drift = await check(root, files);
    if (drift.length) return noEffect(all, drift);
    if (branch) {
      await repository(root, branch, true);
      drift = await check(root, files);
      if (drift.length) return noEffect(all, drift, branch);
    }
    drift = await writeBatch(root, files);
    if (drift.length) return noEffect(all, drift, branch);
    const rollbackToken = randomUUID();
    if (snapshots.size >= 16) snapshots.delete(snapshots.keys().next().value);
    snapshots.set(rollbackToken, {root, files, selected: [...selected], branch});
    return {effect: 'COMMITTED', conflict: false, conflictHunkIds: [], appliedHunkIds: selected,
      rejectedHunkIds: skipped, files: files.map(hashes), branchCreated: branch, rollbackToken};
  });
}
export async function rollbackHunkApply({workspace, receipt}) {
  const root = await fs.realpath(workspace), token = receipt?.rollbackToken;
  return locked(root, async () => {
    const snapshot = snapshots.get(token);
    if (!snapshot || snapshot.root !== root || !Array.isArray(receipt.files) ||
        JSON.stringify(snapshot.files.map(hashes)) !== JSON.stringify(receipt.files.map(hashes)))
      throw Error('Invalid or expired rollback receipt');
    if (snapshot.branch) await repository(root, snapshot.branch, false);
    const files = snapshot.files.map(reverse);
    let drift = await check(root, files);
    if (!drift.length) drift = await writeBatch(root, files);
    if (drift.length) return noEffect(snapshot.selected, drift);
    snapshots.delete(token);
    return {...noEffect([]), effect: 'COMMITTED', rolledBackHunkIds: snapshot.selected, files: files.map(hashes)};
  });
}
