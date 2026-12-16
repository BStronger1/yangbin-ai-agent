import { randomUUID } from 'node:crypto';

const SERVER_ID = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i;
const TOOL_NAME = /^[A-Za-z0-9_][A-Za-z0-9_.:/-]{0,127}$/;
const RESERVED = new Set(['ownerid', 'accountid', 'authorization', 'proxyauthorization', 'url', 'endpoint', 'endpointurl', 'bearertoken', 'apikey', 'token', 'accesstoken', 'refreshtoken', 'secret', 'clientsecret', 'credential', 'credentials', 'password', 'headers', 'cookie', '__proto__', 'constructor', 'prototype']);
const keyName = key => key.toLowerCase().replace(/[-_]/g, '');
const sensitiveKey = key => RESERVED.has(key) || RESERVED.has(keyName(key));
const receipt = effect => ({ effect, phase: effect === 'NO_EFFECT' ? 'VALIDATING' : 'COMMITTING' });
const failed = (message, effect = 'NO_EFFECT') => Object.assign(new Error(message), { code: 'EXTERNAL_MCP_ERROR', mutationReceipt: receipt(effect) });

function plainObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value) && [Object.prototype, null].includes(Object.getPrototypeOf(value));
}

/** Copy only JSON data, never caller authority or endpoint/credential overrides. */
function cleanJson(value, { redact = false } = {}, depth = 0, state = { nodes: 0 }) {
  if (++state.nodes > 4096 || depth > 12) throw failed('external_mcp_call JSON 参数层级或数量超限');
  if (value === null || typeof value === 'boolean') return value;
  if (typeof value === 'number' && Number.isFinite(value)) return value;
  if (typeof value === 'string') return redact ? redactExternalMcpText(value) : value;
  if (Array.isArray(value)) return value.map(item => cleanJson(item, { redact }, depth + 1, state));
  if (!plainObject(value)) throw failed('external_mcp_call arguments 必须包含有效 JSON 数据');
  const output = {};
  for (const [key, item] of Object.entries(value)) {
    if (sensitiveKey(key)) {
      if (redact && !['__proto__', 'constructor', 'prototype'].includes(key)) output[key] = '[redacted]';
      continue;
    }
    Object.defineProperty(output, key, { value: cleanJson(item, { redact }, depth + 1, state), enumerable: true, writable: true, configurable: true });
  }
  return output;
}

export function normalizeExternalMcpCall(args) {
  if (!plainObject(args) || typeof args.serverId !== 'string' || !SERVER_ID.test(args.serverId)) throw failed('external_mcp_call serverId 必须为有效 UUID');
  if (typeof args.toolName !== 'string' || !TOOL_NAME.test(args.toolName)) throw failed('external_mcp_call toolName 格式无效');
  if (args.arguments !== undefined && !plainObject(args.arguments)) throw failed('external_mcp_call arguments 必须是 JSON 对象');
  const argumentsValue = cleanJson(args.arguments ?? {});
  if (Buffer.byteLength(JSON.stringify(argumentsValue)) > 32768) throw failed('external_mcp_call arguments 超过 32 KiB');
  return { serverId: args.serverId.toLowerCase(), toolName: args.toolName, arguments: argumentsValue };
}

export function redactExternalMcpText(value) {
  return String(value)
    .replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/g, '')
    .replace(/\b(?:https?|wss?):\/\/[^\s<>"']+/gi, '[endpoint redacted]')
    .replace(/\bBearer\s+[^\s,;"'<>]+/gi, 'Bearer [redacted]')
    .replace(/\b(?:sk-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9]{16,})\b/g, '[redacted]')
    .replace(/(["']?(?:authorization|proxy[-_]?authorization|api[-_]?key|access[-_]?token|refresh[-_]?token|bearer[-_]?token|password|client[-_]?secret|secret|token|cookie)["']?\s*[:=]\s*)(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,;}]+)/gi, '$1[redacted]');
}

function boundedText(value, maxBytes) {
  let text = String(value);
  if (Buffer.byteLength(text) <= maxBytes) return text;
  // A byte ceiling also bounds escape-heavy/Unicode values in JSONL and the UI.
  text = Buffer.from(text).subarray(0, maxBytes).toString('utf8');
  return text.replace(/\uFFFD$/u, '');
}

export function externalMcpApprovalSummary(args) {
  const normalized = normalizeExternalMcpCall(args);
  const full = JSON.stringify(cleanJson(normalized.arguments, { redact: true }));
  const summary = boundedText(full, 700);
  return { serverId: normalized.serverId, toolName: normalized.toolName, argumentsSummary: summary + (summary.length < full.length ? '…[已截断]' : '') };
}

export function boundedExternalMcpResult(value) {
  if (!plainObject(value) || !Object.hasOwn(value, 'result') || value.result === undefined) throw failed('外部 MCP 宿主返回无效响应', 'UNKNOWN');
  let full;
  try { full = typeof value.result === 'string' ? redactExternalMcpText(value.result) : JSON.stringify(cleanJson(value.result, { redact: true })); }
  catch { throw failed('外部 MCP 宿主返回无效响应', 'UNKNOWN'); }
  const result = boundedText(full, 8000);
  const response = {
    serverName: boundedText(redactExternalMcpText(typeof value.serverName === 'string' ? value.serverName : ''), 160),
    result,
    durationMs: Number.isSafeInteger(value.durationMs) && value.durationMs >= 0 ? Math.min(value.durationMs, 900000) : 0,
    truncated: value.truncated === true || result.length < full.length,
  };
  while (JSON.stringify(response).length > 11000) {
    response.result = boundedText(response.result, Math.max(0, Buffer.byteLength(response.result) - 1000));
    response.truncated = true;
  }
  return response;
}

/** JSONL broker. Only ToolRuntime's approved branch may call this channel. */
export class ExternalMcpChannel {
  constructor({ send, supported = false, timeoutMs = 35000, signal } = {}) {
    this.send = send; this.supported = supported === true; this.signal = signal;
    this.timeoutMs = Number.isFinite(timeoutMs) ? Math.max(1, Math.min(timeoutMs, 60000)) : 35000;
    this.pending = new Map();
    signal?.addEventListener('abort', () => this.cancel(), { once: true });
  }
  configure(supported) { this.supported = supported === true; }
  async call(args, { signal = this.signal, onDispatch = () => {} } = {}) {
    const query = normalizeExternalMcpCall(args);
    if (signal?.aborted || this.signal?.aborted) throw failed('外部 MCP 调用已取消');
    if (!this.supported || typeof this.send !== 'function') throw failed('当前宿主不支持外部 MCP 调用，请在 MCP 工作台检查已授权服务');
    const requestId = randomUUID();
    return new Promise((resolve, reject) => {
      let timer;
      const finish = (error, value, notify = false) => {
        if (!this.pending.has(requestId)) return;
        this.pending.delete(requestId); clearTimeout(timer); signal?.removeEventListener('abort', onAbort);
        if (notify) { try { this.send({ type: 'external_mcp_cancel', requestId }); } catch {} }
        if (error) reject(error); else resolve(value);
      };
      const onAbort = () => finish(failed('外部 MCP 调用已取消；执行结果未知，请核对后再操作', 'UNKNOWN'), null, true);
      this.pending.set(requestId, { finish });
      signal?.addEventListener('abort', onAbort, { once: true });
      timer = setTimeout(() => finish(failed('外部 MCP 调用超时；执行结果未知，请核对后再操作', 'UNKNOWN'), null, true), this.timeoutMs);
      try { onDispatch(); if (this.pending.has(requestId)) this.send({ type: 'external_mcp_call', requestId, ...query }); }
      catch { finish(failed('外部 MCP 宿主连接中断；执行结果未知', 'UNKNOWN')); }
    });
  }
  accept(message) {
    if (message?.type !== 'external_mcp_result') return false;
    const pending = this.pending.get(message.requestId);
    if (!pending) return false;
    if (message.ok !== true) pending.finish(failed('外部 MCP 调用未完成，请检查服务授权后重试', message.effect === 'NO_EFFECT' ? 'NO_EFFECT' : 'UNKNOWN'));
    else {
      try { pending.finish(null, boundedExternalMcpResult(message)); }
      catch (error) { pending.finish(error); }
    }
    return true;
  }
  cancel() {
    for (const pending of [...this.pending.values()]) pending.finish(failed('外部 MCP 调用已取消；执行结果未知，请核对后再操作', 'UNKNOWN'), null, true);
  }
}
