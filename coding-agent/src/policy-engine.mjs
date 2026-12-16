import fs from 'node:fs/promises';
import { constants } from 'node:fs';
import path from 'node:path';
import { protectedPart } from './workspace-path.mjs';

export const POLICY_FILE = '.yangbin-policy.json';
export const POLICY_MAX_BYTES = 32 * 1024;
const fields = new Set(['protectedPaths', 'maxFilesModifiedPerTurn', 'maxBytesWrittenPerTurn', 'disallowExternalMcp', 'requireApprovalForPaths']);
export const policyReasons = Object.freeze({
  POLICY_PROTECTED_PATH: '项目策略禁止修改此路径。',
  POLICY_SELF_MODIFICATION_BLOCKED: '禁止通过工具修改项目策略文件。',
  POLICY_TURN_FILE_LIMIT: '本轮修改文件数量将超过项目策略上限。',
  POLICY_TURN_BYTE_LIMIT: '本轮累计写入字节数将超过项目策略上限。',
  POLICY_MCP_DISABLED: '项目策略已禁用外部 MCP 调用。',
  POLICY_INVALID: '项目策略格式无效，写操作已安全停止。',
  POLICY_TOO_LARGE: '项目策略文件超过 32 KiB，写操作已安全停止。',
  POLICY_LINK_REJECTED: '项目策略文件不能是链接，写操作已安全停止。',
  POLICY_READ_ERROR: '无法安全读取项目策略，写操作已停止。',
  POLICY_INVALID_PATH: '项目策略无法验证此路径，写操作已停止。',
  POLICY_LOCAL_UNSUPPORTED: '本机执行器无法验证项目策略要求，写操作已停止。',
});

export class PolicyError extends Error {
  constructor(code) {
    super(policyReasons[code] || policyReasons.POLICY_INVALID);
    this.name = 'PolicyError';
    this.code = Object.hasOwn(policyReasons, code) ? code : 'POLICY_INVALID';
    this.policyViolation = Object.freeze({ code: this.code, reason: this.message });
    this.mutationReceipt = { effect: 'NO_EFFECT', phase: 'VALIDATING' };
  }
}
export const isPolicyMutation = name => ['write', 'edit', 'delete', 'git_rollback'].includes(name);
export const isPolicyGuarded = name => isPolicyMutation(name) || name === 'external_mcp_call' || name?.startsWith('mcp__');
const fail = code => { throw new PolicyError(code); };
// Local execution may be Windows even when the server is Linux. Case folding
// deliberately tightens matching and prevents platform mismatches bypassing it.
const caseKey = value => process.platform === 'win32' ? value.toLowerCase() : value;

export function normalizePolicyPath(value, pattern = false) {
  if (typeof value !== 'string' || !value || value.length > 512 || /[\x00-\x1f\x7f\\:]/.test(value) || value.startsWith('/') || path.isAbsolute(value)) fail(pattern ? 'POLICY_INVALID' : 'POLICY_INVALID_PATH');
  const parts = value.split('/').filter(part => part && part !== '.');
  if (!parts.length || parts.some(part => part === '..' || /[. ]$/.test(part) || /[\[\]{}!]/.test(part) || (!pattern && /[*?]/.test(part)))) fail(pattern ? 'POLICY_INVALID' : 'POLICY_INVALID_PATH');
  return parts.join('/');
}
function patternRegex(value) {
  const normalized = normalizePolicyPath(value, true).toLowerCase();
  const tokens=[];
  for (let i = 0; i < normalized.length; i++) {
    const char = normalized[i];
    if (char === '*' && normalized[i + 1] === '*') {
      if (normalized[i + 2] === '/') { tokens.push({kind:'directories'}); i += 2; }
      else { tokens.push({kind:'globstar'}); i++; }
    } else if (char === '*') tokens.push({kind:'star'});
    else if (char === '?') tokens.push({kind:'question'});
    else tokens.push({kind:'literal',char});
  }
  // Memoized matching has bounded work even for hostile *a*a*a... patterns.
  // Every literal/glob match also protects descendants, never sibling prefixes.
  return Object.freeze({test(value){
    const text=value.toLowerCase(),memo=new Map();
    function match(index,position){
      const key=index*(text.length+1)+position;
      if(memo.has(key))return memo.get(key);
      let yes;
      if(index===tokens.length)yes=position===text.length || text[position]==='/';
      else {
        const token=tokens[index],present=position<text.length;
        if(token.kind==='literal')yes=present && text[position]===token.char && match(index+1,position+1);
        else if(token.kind==='question')yes=present && text[position]!=='/' && match(index+1,position+1);
        else if(token.kind==='directories'){
          const slash=text.indexOf('/',position);
          yes=match(index+1,position) || (slash>=0 && match(index,slash+1));
        } else yes=match(index+1,position) || (present && (token.kind==='globstar'||text[position]!=='/') && match(index,position+1));
      }
      memo.set(key,yes);return yes;
    }
    return match(0,0);
  }});
}
function uniqueRootKeys(text) {
  const keys=new Set();let depth=0;
  for(let index=0;index<text.length;index++){
    const char=text[index];
    if(char==='{'||char==='[')depth++;
    else if(char==='}'||char===']')depth--;
    else if(char==='"'){
      const start=index++;
      while(index<text.length){if(text[index]==='\\')index+=2;else if(text[index]==='"')break;else index++;}
      if(depth===1 && /^\s*:/.test(text.slice(index+1))){
        const key=JSON.parse(text.slice(start,index+1));if(keys.has(key))fail('POLICY_INVALID');keys.add(key);
      }
    }
  }
}
export function parsePolicy(bytes) {
  if (!Buffer.isBuffer(bytes)) bytes = Buffer.from(bytes);
  if (bytes.length > POLICY_MAX_BYTES) fail('POLICY_TOO_LARGE');
  let value;
  try { const text=new TextDecoder('utf-8', { fatal: true }).decode(bytes);value = JSON.parse(text);uniqueRootKeys(text); }
  catch { fail('POLICY_INVALID'); }
  if (!value || typeof value !== 'object' || Array.isArray(value) || Object.keys(value).some(key => !fields.has(key))) fail('POLICY_INVALID');
  const result = {};
  for (const key of ['protectedPaths', 'requireApprovalForPaths']) {
    if (!Object.hasOwn(value, key)) continue;
    if (!Array.isArray(value[key]) || value[key].length > 64) fail('POLICY_INVALID');
    result[key] = Object.freeze(value[key].map(patternRegex));
  }
  for (const [key, min, max] of [['maxFilesModifiedPerTurn', 1, 100], ['maxBytesWrittenPerTurn', 1024, 2097152]]) {
    if (!Object.hasOwn(value, key)) continue;
    if (!Number.isSafeInteger(value[key]) || value[key] < min || value[key] > max) fail('POLICY_INVALID');
    result[key] = value[key];
  }
  if (Object.hasOwn(value, 'disallowExternalMcp')) {
    if (typeof value.disallowExternalMcp !== 'boolean') fail('POLICY_INVALID');
    result.disallowExternalMcp = value.disallowExternalMcp;
  }
  return Object.freeze(result);
}

export async function readWorkspacePolicy(workspace) {
  const file = path.join(workspace, POLICY_FILE);
  let handle;
  try {
    let initial;
    try { initial = await fs.lstat(file); }
    catch (error) { if (error.code === 'ENOENT') return Object.freeze({}); throw error; }
    if (initial.isSymbolicLink()) fail('POLICY_LINK_REJECTED');
    if (!initial.isFile()) fail('POLICY_INVALID');
    if (initial.nlink > 1) fail('POLICY_LINK_REJECTED');
    if (initial.size > POLICY_MAX_BYTES) fail('POLICY_TOO_LARGE');
    handle = await fs.open(file, constants.O_RDONLY | (constants.O_NOFOLLOW || 0));
    const opened = await handle.stat();
    const current = await fs.lstat(file);
    if (current.isSymbolicLink() || opened.nlink > 1) fail('POLICY_LINK_REJECTED');
    if (!opened.isFile() || opened.dev !== initial.dev || opened.ino !== initial.ino || current.dev !== opened.dev || current.ino !== opened.ino) fail('POLICY_READ_ERROR');
    const buffer = Buffer.alloc(POLICY_MAX_BYTES + 1);
    let total = 0;
    while (total < buffer.length) {
      const { bytesRead } = await handle.read(buffer, total, buffer.length - total, null);
      if (!bytesRead) break;
      total += bytesRead;
    }
    const after = await handle.stat();
    if (after.size > POLICY_MAX_BYTES || total > POLICY_MAX_BYTES) fail('POLICY_TOO_LARGE');
    if (after.size !== total || after.mtimeMs !== opened.mtimeMs || after.ctimeMs !== opened.ctimeMs) fail('POLICY_READ_ERROR');
    return parsePolicy(buffer.subarray(0, total));
  } catch (error) {
    if (error instanceof PolicyError) throw error;
    fail(error.code === 'ELOOP' ? 'POLICY_LINK_REJECTED' : 'POLICY_READ_ERROR');
  } finally { try { await handle?.close(); } catch { fail('POLICY_READ_ERROR'); } }
}

export function parsePolicySnapshot(raw) {
  let snapshot;
  try { snapshot = JSON.parse(raw); } catch { fail('POLICY_READ_ERROR'); }
  if (!snapshot || snapshot.version !== 1 || typeof snapshot !== 'object' || Array.isArray(snapshot)) fail('POLICY_READ_ERROR');
  if (snapshot.missing === true && Object.keys(snapshot).every(key => ['version', 'missing'].includes(key))) return Object.freeze({});
  if (Object.keys(snapshot).some(key => !['version', 'contentBase64'].includes(key)) || typeof snapshot.contentBase64 !== 'string' || snapshot.contentBase64.length > 43692 || !/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(snapshot.contentBase64)) fail('POLICY_READ_ERROR');
  const bytes = Buffer.from(snapshot.contentBase64, 'base64');
  if (bytes.toString('base64') !== snapshot.contentBase64) fail('POLICY_READ_ERROR');
  return parsePolicy(bytes);
}

// One instance belongs to one user turn. Pending reservations participate in the
// limits, so parallel calls cannot both spend the last available file/bytes.
export class PolicyEngine {
  constructor({ workspace, source } = {}) {
    this.source = source || (() => readWorkspacePolicy(workspace));
    this.files = new Set(); this.bytesWritten = 0; this.pending = new Set();
  }
  async check(name, args = {}, bytes) {
    if (!isPolicyGuarded(name)) return { requiresApproval: false };
    const policy = await this.source();
    if (!isPolicyMutation(name)) {
      if (policy.disallowExternalMcp) fail('POLICY_MCP_DISABLED');
      return { requiresApproval: false, policy };
    }
    const relative = normalizePolicyPath(args.path);
    if (relative.toLowerCase() === POLICY_FILE || relative.toLowerCase().startsWith(POLICY_FILE + '/')) fail('POLICY_SELF_MODIFICATION_BLOCKED');
    if (relative.split('/').some(protectedPart) || policy.protectedPaths?.some(regex => regex.test(relative))) fail('POLICY_PROTECTED_PATH');
    this.checkBudget(policy, relative, bytes);
    return { policy, relative, requiresApproval: policy.requireApprovalForPaths?.some(regex => regex.test(relative)) === true };
  }
  checkBudget(policy, relative, bytes = 0) {
    if (!Number.isSafeInteger(bytes) || bytes < 0) fail('POLICY_INVALID');
    const files = new Set([...this.files, ...[...this.pending].map(item => item.path), caseKey(relative)]);
    if (policy.maxFilesModifiedPerTurn !== undefined && files.size > policy.maxFilesModifiedPerTurn) fail('POLICY_TURN_FILE_LIMIT');
    const pendingBytes = [...this.pending].reduce((sum, item) => sum + item.bytes, 0);
    if (policy.maxBytesWrittenPerTurn !== undefined && this.bytesWritten + pendingBytes + bytes > policy.maxBytesWrittenPerTurn) fail('POLICY_TURN_BYTE_LIMIT');
  }
  async reserve(name, args, bytes, approvedForPolicy = false) {
    const checked = await this.check(name, args, bytes);
    if (checked.requiresApproval && !approvedForPolicy) return { ...checked, needsApproval: true };
    // check() awaited I/O; reservation and the final budget check are synchronous.
    this.checkBudget(checked.policy, checked.relative, bytes);
    const token = { path: caseKey(checked.relative), bytes };
    this.pending.add(token);
    return { ...checked, token };
  }
  settle(token, effect) {
    if (!token || !this.pending.delete(token)) return;
    if (effect !== 'NO_EFFECT') { this.files.add(token.path); this.bytesWritten += token.bytes; }
  }
  usage() { return { filesModified: this.files.size, bytesWritten: this.bytesWritten }; }
}
