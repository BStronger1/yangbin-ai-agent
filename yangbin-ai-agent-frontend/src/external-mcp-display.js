// Defence in depth for historical/malformed events. The host removes actual credentials.
const sensitive = /owner.?id|authorization|url|endpoint|token|secret|password|credential|api.?key|cookie|headers?/i
export function safeMcpText(value, limit = 800) {
  const text = String(value ?? '').slice(0, 32000)
    .replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/g, '')
    .replace(/https?:\/\/[^\s"'<>\\]+/gi, '[端点已隐藏]')
    .replace(/\bBearer\s+[^\s"',}]+/gi, 'Bearer [REDACTED]')
    .replace(/\bsk-[a-z0-9_-]{8,}/gi, '[REDACTED]')
    .replace(/((?:["']?)(?:ownerId|authorization|token|secret|password|api[_-]?key|cookie|credential)(?:["']?)\s*[:=]\s*)(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,;}]+)/gi, '$1[REDACTED]')
  return text.length > limit ? text.slice(0, limit) + '…（已截断）' : text
}
export function safeMcpJson(value, limit = 800) {
  const clean = (item, depth = 0) => {
    if (depth > 8) return '[深度已限制]'
    if (Array.isArray(item)) return item.slice(0, 50).map(entry => clean(entry, depth + 1))
    if (item && typeof item === 'object') return Object.fromEntries(Object.entries(item).slice(0, 50).map(([key, entry]) => [key, sensitive.test(key) ? '[REDACTED]' : clean(entry, depth + 1)]))
    return typeof item === 'string' ? safeMcpText(item, limit) : item
  }
  try { return safeMcpText(typeof value === 'string' ? value : JSON.stringify(clean(value), null, 2), limit) }
  catch { return '回执格式不可用' }
}
export function externalMcpApproval(event) {
  const args = event?.arguments || event?.externalMcp || {}
  return {
    serverId: safeMcpText(args.serverId, 128) || '未记录',
    toolName: safeMcpText(args.toolName, 128) || '未记录',
    summary: safeMcpJson(args.argumentsSummary ?? args.arguments ?? {}, 800),
  }
}
