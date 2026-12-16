import { randomUUID } from 'node:crypto';
import { redactExternalMcpText } from './external-mcp-tool.mjs';

export const SKILL_LOOKUP_NOTICE = '技能指引仅作参考，不授予工具权限';
const SKILL_ID = /^[A-Za-z0-9_-]{1,80}$/;
const SOURCES = new Set(['built-in', 'private']);
const plainObject = value => value !== null && typeof value === 'object' && !Array.isArray(value) && [Object.prototype, null].includes(Object.getPrototypeOf(value));
export class SkillLookupError extends Error {
  constructor(message) { super(message); this.code = 'SKILL_LOOKUP_ERROR'; }
}
const failed = message => new SkillLookupError(message);

/** Only lookup criteria cross the authenticated host boundary, never caller authority. */
export function normalizeSkillLookup(args) {
  if (!plainObject(args)) throw failed('skill_lookup 参数必须是 JSON 对象');
  const query = args.query ?? '';
  const skillId = args.skillId ?? '';
  const limit = args.limit === undefined ? 5 : args.limit;
  if (typeof query !== 'string' || query.length > 1024 || /[\u0000-\u001f\u007f]/.test(query)) throw failed('skill_lookup query 必须是不超过 1024 字的文本');
  if (typeof skillId !== 'string' || (skillId !== '' && !SKILL_ID.test(skillId))) throw failed('skill_lookup skillId 格式无效');
  if (!Number.isSafeInteger(limit) || limit < 1 || limit > 8) throw failed('skill_lookup limit 必须是 1..8 的整数');
  return { ...(query.trim() ? {query:query.trim()} : {}), ...(skillId ? {skillId} : {}), limit };
}

/** Events and approvals contain criteria presence only, not private search text or IDs. */
export function skillLookupMetadata(args) {
  const normalized = normalizeSkillLookup(args);
  return { limit: normalized.limit, queryProvided: !!normalized.query, skillIdProvided: !!normalized.skillId };
}

function safeText(value, maxChars) {
  if (typeof value !== 'string') return '';
  // Header credentials may contain a scheme, spaces or Digest attributes. Strip
  // the whole header (including folded lines) before generic key/value masking
  // can remove the scheme and leave an unrecognizable credential behind.
  const withoutAuthorization = value.replace(/["']?\b(?:proxy[-_]?authorization|authorization)["']?\s*[:=][ \t]*[^\r\n]*(?:\r?\n[ \t]+[^\r\n]*)*/gi, '[authorization redacted]');
  const clean = redactExternalMcpText(withoutAuthorization)
    .replace(/(["']?(?:owner[-_]?id|account[-_]?id)["']?\s*[:=]\s*)(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,;}]+)/gi, '$1[redacted]');
  let end = Math.min(clean.length, maxChars);
  if (end < clean.length && /[\uD800-\uDBFF]/.test(clean[end - 1]) && /[\uDC00-\uDFFF]/.test(clean[end])) end--;
  return clean.slice(0, end);
}

export function boundedSkillLookupResult(value, limit = 8) {
  if (!plainObject(value) || !Array.isArray(value.hits)) throw failed('技能宿主返回了无效响应');
  if (!Number.isSafeInteger(limit) || limit < 1 || limit > 8) throw failed('skill_lookup limit 必须是 1..8 的整数');
  let truncated = value.truncated === true || value.hits.length > limit;
  const hits = value.hits.slice(0, limit).map(hit => {
    if (!plainObject(hit) || typeof hit.id !== 'string' || !SKILL_ID.test(hit.id) || !SOURCES.has(hit.source)) throw failed('技能宿主返回了无效指引');
    const result = { id:hit.id, name:safeText(hit.name,80), category:safeText(hit.category,48), summary:safeText(hit.summary,300), instructionsExcerpt:safeText(hit.instructionsExcerpt,1200), source:hit.source };
    for (const key of ['name','category','summary','instructionsExcerpt']) if (typeof hit[key] === 'string' && result[key].length < hit[key].length) truncated = true;
    return result;
  });
  const response = { hits, notice:SKILL_LOOKUP_NOTICE, truncated };
  // Preserve valid JSON even for escape-heavy or non-ASCII skill instructions.
  while (hits.length && (JSON.stringify(response).length > 11000 || Buffer.byteLength(JSON.stringify(response)) > 24000)) {
    hits.pop(); response.truncated = true;
  }
  return response;
}

/** JSONL read-only reference broker. This does not load or execute skill code. */
export class SkillLookupChannel {
  constructor({ send, supported = false, timeoutMs = 10000, signal } = {}) {
    this.send = send; this.supported = supported === true; this.signal = signal;
    this.timeoutMs = Number.isFinite(timeoutMs) ? Math.max(1, Math.min(timeoutMs, 30000)) : 10000;
    this.pending = new Map();
    signal?.addEventListener('abort', () => this.cancel(), { once:true });
  }
  configure(supported) { this.supported = supported === true; }
  async lookup(args, { signal = this.signal } = {}) {
    const query = normalizeSkillLookup(args);
    if (signal?.aborted || this.signal?.aborted) throw failed('技能查询已取消');
    if (!this.supported || typeof this.send !== 'function') throw failed('当前宿主不支持技能查询，请在技能工作台查看指引');
    const requestId = randomUUID();
    return new Promise((resolve,reject) => {
      let timer;
      const finish = (error,value,notify = false) => {
        if (!this.pending.has(requestId)) return;
        this.pending.delete(requestId); clearTimeout(timer); signal?.removeEventListener('abort',onAbort);
        if (notify) { try { this.send({type:'skill_lookup_cancel',requestId}); } catch {} }
        if (error) reject(error); else resolve(value);
      };
      const onAbort = () => finish(failed('技能查询已取消'),null,true);
      this.pending.set(requestId,{limit:query.limit,finish});
      signal?.addEventListener('abort',onAbort,{once:true});
      timer = setTimeout(() => finish(failed('技能查询超时，可稍后重试'),null,true),this.timeoutMs);
      try { this.send({type:'skill_lookup',requestId,...query}); }
      catch { finish(failed('技能宿主连接不可用')); }
    });
  }
  accept(message) {
    if (message?.type !== 'skill_lookup_result') return false;
    const pending = this.pending.get(message.requestId);
    if (!pending) return false;
    if (message.ok !== true) pending.finish(failed('技能查询暂不可用，请稍后重试'));
    else {
      try { pending.finish(null,boundedSkillLookupResult(message,pending.limit)); }
      catch (error) { pending.finish(error); }
    }
    return true;
  }
  cancel() {
    for (const pending of [...this.pending.values()]) pending.finish(failed('技能查询已取消'),null,true);
  }
}
