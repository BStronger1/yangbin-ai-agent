import { randomUUID } from 'node:crypto';

const MODALITIES = new Set(['all', 'text', 'table', 'figure', 'ocr_page']);
const safeText = (value, limit) => {
  if (typeof value !== 'string') return '';
  const clean = value.replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/g, '');
  let end = Math.min(clean.length, limit);
  if (end < clean.length && /[\uD800-\uDBFF]/.test(clean[end - 1]) && /[\uDC00-\uDFFF]/.test(clean[end])) end--;
  return clean.slice(0, end);
};

/** Only these fields cross the host boundary. In particular, owner/account claims are discarded. */
export function normalizeKnowledgeQuery(args) {
  if (!args || typeof args !== 'object' || Array.isArray(args) || typeof args.query !== 'string' || !args.query.trim() || args.query.length > 1024 || /[\u0000-\u001f\u007f]/.test(args.query)) {
    throw new Error('knowledge_search query 必须是 1..1024 字的非空文本');
  }
  const topK = args.topK === undefined ? 5 : args.topK;
  const modality = args.modality === undefined ? 'all' : args.modality;
  if (!Number.isSafeInteger(topK) || topK < 1 || topK > 10) throw new Error('knowledge_search topK 必须是 1..10 的整数');
  if (!MODALITIES.has(modality)) throw new Error('knowledge_search modality 必须是 all|text|table|figure|ocr_page');
  if (args.mode !== undefined && !['hybrid','bm25'].includes(args.mode)) throw new Error('knowledge_search mode 必须是 hybrid|bm25');
  return { query: args.query.trim(), topK, modality, ...(args.mode === undefined ? {} : {mode:args.mode}) };
}

export function boundedKnowledgeResult(value, topK = 10) {
  if (!value || !Array.isArray(value.hits)) throw new Error('知识库宿主返回了无效响应');
  const hits = value.hits.slice(0, topK).map(hit => {
    if (!hit || typeof hit !== 'object') throw new Error('知识库宿主返回了无效引用');
    return {
      citation: safeText(hit.citation, 80), documentId: safeText(hit.documentId, 128), title: safeText(hit.title, 120),
      modality: MODALITIES.has(hit.modality) ? hit.modality : 'text',
      pageNo: Number.isSafeInteger(hit.pageNo) && hit.pageNo > 0 ? hit.pageNo : null,
      score: typeof hit.score === 'number' && Number.isFinite(hit.score) ? hit.score : 0,
      excerpt: safeText(hit.excerpt, 600),
    };
  });
  // Keep the JSON complete even for escape-heavy documents. Never truncate JSON in the middle.
  const result = { hits };
  const {retrievalMode, rerankApplied, latencyMs} = value;
  if (['hybrid_rrf','bm25_fallback'].includes(retrievalMode) && typeof rerankApplied === 'boolean' && Number.isSafeInteger(latencyMs) && latencyMs >= 0) {
    Object.assign(result, {retrievalMode, rerankApplied, latencyMs});
  }
  while (hits.length && JSON.stringify(result).length > 11000) hits.pop();
  return result;
}

/** JSONL request/response broker. Read-only calls never enter the mutation journal. */
export class KnowledgeSearchChannel {
  constructor({ send, supported = false, timeoutMs = 10000, signal } = {}) {
    this.send = send; this.supported = supported === true; this.signal = signal;
    this.timeoutMs = Number.isFinite(timeoutMs) ? Math.max(1, Math.min(timeoutMs, 30000)) : 10000;
    this.pending = new Map();
    signal?.addEventListener('abort', () => this.cancel(), { once: true });
  }
  configure(supported) { this.supported = supported === true; }
  async search(args, { signal = this.signal } = {}) {
    const query = normalizeKnowledgeQuery(args);
    if (signal?.aborted || this.signal?.aborted) throw new Error('知识库查询已取消');
    if (!this.supported || typeof this.send !== 'function') throw new Error('当前宿主不支持知识库查询，请在账号知识库中检索');
    const requestId = randomUUID();
    return new Promise((resolve, reject) => {
      let timer;
      const finish = (error, value, notify = false) => {
        if (!this.pending.has(requestId)) return;
        this.pending.delete(requestId); clearTimeout(timer); signal?.removeEventListener('abort', onAbort);
        if (notify) { try { this.send({ type: 'knowledge_search_cancel', requestId }); } catch {} }
        if (error) reject(error); else resolve(value);
      };
      const onAbort = () => finish(new Error('知识库查询已取消'), null, true);
      this.pending.set(requestId, { topK: query.topK, finish });
      signal?.addEventListener('abort', onAbort, { once: true });
      timer = setTimeout(() => finish(new Error('知识库查询超时，可稍后重试；未修改任何工作区文件'), null, true), this.timeoutMs);
      try { this.send({ type: 'knowledge_search', requestId, ...query }); }
      catch { finish(new Error('知识库宿主连接不可用')); }
    });
  }
  accept(message) {
    if (message?.type !== 'knowledge_search_result') return false;
    const pending = this.pending.get(message.requestId);
    if (!pending) return false;
    if (message.ok !== true) pending.finish(new Error(message.error === '知识库查询超时' ? message.error : '知识库查询暂不可用，请稍后重试'));
    else {
      try { pending.finish(null, boundedKnowledgeResult(message, pending.topK)); }
      catch (error) { pending.finish(error); }
    }
    return true;
  }
  cancel() {
    for (const pending of [...this.pending.values()]) pending.finish(new Error('知识库查询已取消'), null, true);
  }
}
