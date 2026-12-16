export const BLOCKED_MESSAGE = '安全保护已阻止发送：消息包含密钥或个人敏感信息，请移除敏感内容后重试。本次未调用上游模型。';

const VALID_MODES = new Set(['off', 'audit', 'redact', 'block']);
const ACTION_PRIORITY = ['pass', 'audit_flagged', 'redacted', 'blocked'];

function validResidentId(value) {
  if (!/^[1-9][0-9]{16}[0-9Xx]$/.test(value)) return false;
  const y = Number(value.slice(6, 10));
  const m = Number(value.slice(10, 12));
  const d = Number(value.slice(12, 14));
  if (m < 1 || m > 12 || d < 1 || d > 31) return false;
  const date = new Date(Date.UTC(y, m - 1, d));
  if (date.getUTCFullYear() !== y || date.getUTCMonth() !== m - 1 || date.getUTCDate() !== d) return false;
  const weights = [7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2];
  let sum = 0;
  for (let i = 0; i < 17; i++) sum += (value.charCodeAt(i) - 48) * weights[i];
  return '10X98765432'[sum % 11] === value[17].toUpperCase();
}

function validCard(value) {
  if (!/^[0-9]{16,19}$/.test(value)) return false;
  if (/^(\d)\1+$/.test(value)) return false;
  let sum = 0;
  let twice = false;
  for (let i = value.length - 1; i >= 0; i--) {
    let n = value.charCodeAt(i) - 48;
    if (twice) {
      n *= 2;
      if (n > 9) n -= 9;
    }
    sum += n;
    twice = !twice;
  }
  return sum % 10 === 0;
}

const CORE_RULES = [
  {
    category: 'private_key',
    secret: true,
    regex: /-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----[\s\S]*?(?:-----END (?:[A-Z0-9]+ )*PRIVATE KEY-----|$)/g,
    valid: () => true,
  },
  {
    category: 'api_key',
    secret: true,
    regex: /(?<![A-Za-z0-9_])(?:sk-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{8,}|AKIA[A-Z0-9]{16}|AIza[A-Za-z0-9_-]{35})(?![A-Za-z0-9_])/g,
    valid: () => true,
  },
  {
    category: 'bearer_token',
    secret: true,
    regex: /\bBearer[ \t]+[A-Za-z0-9._~+/=-]+/gi,
    valid: () => true,
  },
  {
    category: 'jwt',
    secret: true,
    regex: /(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+(?![A-Za-z0-9_-])/g,
    valid: () => true,
  },
  {
    category: 'china_mobile',
    secret: false,
    regex: /(?<![0-9])1[3-9][0-9]{9}(?![0-9])/g,
    valid: () => true,
  },
  {
    category: 'china_resident_id',
    secret: false,
    regex: /(?<![0-9])[1-9][0-9]{16}[0-9Xx](?![0-9])/g,
    valid: validResidentId,
  },
  {
    category: 'payment_card',
    secret: false,
    regex: /(?<![0-9])[0-9]{16,19}(?![0-9])/g,
    valid: validCard,
  },
  {
    category: 'email',
    secret: false,
    regex: /(?<![A-Z0-9.!#$%&'*+/=?^_`{|}~-])[A-Z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Z0-9](?:[A-Z0-9-]*[A-Z0-9])?(?:\.[A-Z0-9](?:[A-Z0-9-]*[A-Z0-9])?)+/gi,
    valid: () => true,
  },
];

const CODING_RULES = [
  {
    category: 'dotenv_secret',
    secret: true,
    regex: /(?:(?<![A-Za-z0-9_])(?:OPENAI|ANTHROPIC|DASHSCOPE|DEEPSEEK|AWS|AZURE|GCP|STRIPE|GITHUB|GITLAB|DB|DATABASE|REDIS|MYSQL|POSTGRES|JWT|AUTH|APP|API|PRIVATE|SECRET)[A-Z0-9_]*(?:_KEY|_TOKEN|_SECRET|_PASSWORD|_PASS|_CREDENTIAL)\s*=\s*['"]?[A-Za-z0-9._~:/@+=-]{8,}['"]?|\b(?:postgres(?:ql)?|mysql|mongodb(?:\+srv)?|redis|amqp|mssql):\/\/[^:\s/@'"]+:[^@\s/'"]+@[^\s'"]+)/g,
    valid: () => true,
  },
  {
    category: 'private_ip_internal',
    secret: false,
    regex: /(?:(?:https?|ssh|tcp|ws|wss|mysql|redis|postgres(?:ql)?):\/\/(?:[^@\s/'"]+@)?(?:10(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3}|172\.(?:1[6-9]|2\d|3[0-1])(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){2}|192\.168(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){2})(?::\d{1,5})?|(?<![0-9.])(?:10(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3}|172\.(?:1[6-9]|2\d|3[0-1])(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){2}|192\.168(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){2}):\d{2,5}(?![0-9]))/gi,
    valid: () => true,
  },
];

const STRICT_PRIVATE_IP_RULE = {
  category: 'private_ip_internal',
  secret: false,
  regex: /(?<![0-9.])(?:10(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3}|172\.(?:1[6-9]|2\d|3[0-1])(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){2}|192\.168(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){2})(?![0-9.])/g,
  valid: () => true,
};

function validateMode(mode) {
  if (!VALID_MODES.has(mode)) throw new Error('Invalid PII guard mode');
}

function selectRules({ codingRules = true, strictPrivateIp = false } = {}) {
  if (!codingRules) return CORE_RULES;
  if (!strictPrivateIp) return [...CORE_RULES, ...CODING_RULES];
  return [...CORE_RULES, CODING_RULES[0], STRICT_PRIVATE_IP_RULE];
}

function mergeIntervals(matches) {
  if (!matches.length) return [];
  const sorted = [...matches].sort((a, b) => (a.start - b.start) || (a.end - b.end));
  const merged = [{ start: sorted[0].start, end: sorted[0].end }];
  for (let i = 1; i < sorted.length; i++) {
    const prev = merged[merged.length - 1];
    const next = sorted[i];
    if (next.start <= prev.end) prev.end = Math.max(prev.end, next.end);
    else merged.push({ start: next.start, end: next.end });
  }
  return merged;
}

export class PiiBlockedError extends Error {
  constructor(result) {
    super(BLOCKED_MESSAGE);
    this.name = 'PiiBlockedError';
    this.code = 'PII_OUTBOUND_BLOCKED';
    this.result = result;
  }
}

export function scan(text, { mode = 'audit', codingRules = true, strictPrivateIp = false, maxLength = 24000 } = {}) {
  validateMode(mode);
  if (typeof text !== 'string' || (maxLength > 0 && text.length > maxLength)) {
    throw new Error(`Text must be a string with at most ${maxLength} characters`);
  }
  return inspectInternal(text, mode, { codingRules, strictPrivateIp });
}

function inspectInternal(text, mode, options) {
  validateMode(mode);
  if (mode === 'off') {
    return { mode, detected: false, hasSecrets: false, hasPii: false, sanitizedText: text, findings: [], mergedCount: 0 };
  }
  const rules = selectRules(options);
  const findings = [];
  const matches = [];
  let hasSecrets = false;
  let hasPii = false;

  for (const rule of rules) {
    const matcher = new RegExp(rule.regex.source, rule.regex.flags);
    let count = 0;
    let m;
    while ((m = matcher.exec(text)) !== null) {
      if (m[0].length === 0) {
        matcher.lastIndex += 1;
        continue;
      }
      if (rule.valid(m[0])) {
        matches.push({ start: m.index, end: m.index + m[0].length });
        count += 1;
      }
    }
    if (count > 0) {
      findings.push({ category: rule.category, count, maskedSample: '[REDACTED]' });
      if (rule.secret) hasSecrets = true;
      else hasPii = true;
    }
  }

  const merged = mergeIntervals(matches);
  let sanitizedText = text;
  if ((mode === 'redact' || mode === 'block') && merged.length > 0) {
    let out = '';
    let cursor = 0;
    for (const span of merged) {
      out += text.slice(cursor, span.start) + '[REDACTED]';
      cursor = span.end;
    }
    out += text.slice(cursor);
    sanitizedText = out;
  }

  return {
    mode,
    detected: findings.length > 0,
    hasSecrets,
    hasPii,
    sanitizedText,
    findings: Object.freeze(findings),
    mergedCount: merged.length,
  };
}

export function inspectOutbound(text, { mode = 'audit', outboundEnabled = false, codingRules = true, strictPrivateIp = false } = {}) {
  if (typeof text !== 'string') throw new TypeError('text must be a string');
  validateMode(mode);
  if (!outboundEnabled || mode === 'off') {
    const res = {
      action: 'pass',
      sanitizedText: text,
      findings: Object.freeze([]),
      redactedCount: 0,
      summary: { action: 'pass', categories: [], redactedCount: 0 },
    };
    return res;
  }
  const res = inspectInternal(text, mode, { codingRules, strictPrivateIp });
  const action = !res.detected
    ? 'pass'
    : mode === 'redact'
      ? 'redacted'
      : mode === 'block'
        ? 'blocked'
        : 'audit_flagged';
  const redactedCount = action === 'redacted' ? res.mergedCount : 0;
  const categories = [...new Set(res.findings.map(f => f.category))];
  const outbound = {
    action,
    sanitizedText: res.sanitizedText,
    findings: res.findings,
    redactedCount,
    summary: { action, categories, redactedCount },
  };
  if (action === 'blocked') throw new PiiBlockedError(outbound);
  return outbound;
}

export function mergeSummaries(first, second) {
  if (!first) return second;
  if (!second) return first;
  const categories = [...new Set([...(first.categories || []), ...(second.categories || [])])];
  const action = ACTION_PRIORITY.indexOf(first.action) >= ACTION_PRIORITY.indexOf(second.action)
    ? first.action
    : second.action;
  return {
    action,
    categories,
    redactedCount: (first.redactedCount || 0) + (second.redactedCount || 0),
  };
}

function sanitizeNode(value, options, summaryRef) {
  if (typeof value === 'string') {
    const res = inspectOutbound(value, options);
    summaryRef.current = mergeSummaries(summaryRef.current, res.summary);
    return res.sanitizedText;
  }
  if (Array.isArray(value)) {
    return value.map(item => sanitizeNode(item, options, summaryRef));
  }
  if (value && typeof value === 'object') {
    const clone = {};
    for (const key of Object.keys(value)) {
      if (key === 'role' || key === 'type' || key === 'id' || key === 'tool_call_id') {
        clone[key] = value[key];
      } else {
        clone[key] = sanitizeNode(value[key], options, summaryRef);
      }
    }
    return clone;
  }
  return value;
}

export function sanitizeMessages(messages, options = {}) {
  if (!Array.isArray(messages)) throw new TypeError('messages must be an array');
  const summaryRef = { current: { action: 'pass', categories: [], redactedCount: 0 } };
  const sanitized = messages.map(msg => sanitizeNode(msg, options, summaryRef));
  return {
    messages: sanitized,
    summary: summaryRef.current,
  };
}

export function sanitizeRequestBody(body, options = {}) {
  if (!options?.outboundEnabled || options?.mode === 'off' || body == null) {
    return { body, summary: { action: 'pass', categories: [], redactedCount: 0 } };
  }
  if (typeof body !== 'string') {
    return { body, summary: { action: 'pass', categories: [], redactedCount: 0 } };
  }
  let parsed = null;
  try {
    parsed = JSON.parse(body);
  } catch {
    const res = inspectOutbound(body, options);
    return { body: res.sanitizedText, summary: res.summary };
  }
  if (parsed && typeof parsed === 'object') {
    const summaryRef = { current: { action: 'pass', categories: [], redactedCount: 0 } };
    const updated = { ...parsed };
    if (Array.isArray(parsed.messages)) {
      const m = sanitizeMessages(parsed.messages, options);
      updated.messages = m.messages;
      summaryRef.current = mergeSummaries(summaryRef.current, m.summary);
    }
    if (typeof parsed.system === 'string' || Array.isArray(parsed.system)) {
      updated.system = sanitizeNode(parsed.system, options, summaryRef);
    }
    if (typeof parsed.input === 'string' || Array.isArray(parsed.input)) {
      updated.input = sanitizeNode(parsed.input, options, summaryRef);
    }
    if (typeof parsed.prompt === 'string') {
      updated.prompt = sanitizeNode(parsed.prompt, options, summaryRef);
    }
    return {
      body: summaryRef.current.action === 'redacted' ? JSON.stringify(updated) : body,
      summary: summaryRef.current,
    };
  }
  const res = inspectOutbound(body, options);
  return { body: res.sanitizedText, summary: res.summary };
}

export function createOutboundPiiGuard(options = {}) {
  const cfg = {
    mode: options.mode ?? 'audit',
    outboundEnabled: Boolean(options.outboundEnabled),
    codingRules: options.codingRules ?? true,
    strictPrivateIp: Boolean(options.strictPrivateIp),
  };
  validateMode(cfg.mode);
  let lastSummary = { action: 'pass', categories: [], redactedCount: 0 };
  return {
    get config() { return { ...cfg }; },
    get lastSummary() { return lastSummary; },
    inspectOutbound(text) {
      const res = inspectOutbound(text, cfg);
      lastSummary = res.summary;
      return res;
    },
    sanitizeMessages(messages) {
      const res = sanitizeMessages(messages, cfg);
      lastSummary = res.summary;
      return res;
    },
    sanitizeRequestBody(body) {
      const res = sanitizeRequestBody(body, cfg);
      lastSummary = res.summary;
      return res;
    },
  };
}
