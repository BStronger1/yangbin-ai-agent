import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import {
  BLOCKED_MESSAGE,
  PiiBlockedError,
  createOutboundPiiGuard,
  inspectOutbound,
  sanitizeMessages,
  sanitizeRequestBody,
  scan,
} from '../src/outbound-pii-guard.mjs';
import { createModelTransport } from '../src/model-transport.mjs';

const SYNTH_KEY = ['sk', 'synthetic-test-12345678'].join('-');
const SYNTH_GH = ['ghp', '1234567890abcdef'].join('_');
const SYNTH_AWS = ['AKIA', '1234567890ABCDEF'].join('');
const SYNTH_PHONE = '13800138000';
const SYNTH_ID = '11010519491231002X';
const SYNTH_CARD = '4111111111111111';
const SYNTH_EMAIL = 'fixture@example.test';
const SYNTH_JWT = ['eyJhbGciOiJIUzI1NiJ9', 'eyJzdWIiOiJ0ZXN0In0', 'signature123'].join('.');
const SYNTH_PEM = ['-----BEGIN ', 'PRIVATE KEY-----\nsynthetic-material\n-----END ', 'PRIVATE KEY-----'].join('');

test('default disabled and off mode preserve full compatibility', () => {
  const disabled = inspectOutbound(`key ${SYNTH_KEY} ${SYNTH_EMAIL}`, { mode: 'block', outboundEnabled: false });
  assert.equal(disabled.action, 'pass');
  assert.equal(disabled.sanitizedText, `key ${SYNTH_KEY} ${SYNTH_EMAIL}`);
  assert.equal(disabled.redactedCount, 0);

  const off = inspectOutbound(`key ${SYNTH_KEY}`, { mode: 'off', outboundEnabled: true });
  assert.equal(off.action, 'pass');
  assert.equal(off.sanitizedText, `key ${SYNTH_KEY}`);
});

test('invalid mode throws immediately', () => {
  assert.throws(() => inspectOutbound('hello', { mode: 'unknown', outboundEnabled: true }), /Invalid PII guard mode/);
  assert.throws(() => createOutboundPiiGuard({ mode: 'invalid' }), /Invalid PII guard mode/);
});

test('all 8 Java-aligned sensitive families are detected and redacted without echoing raw secrets', () => {
  const samples = [
    SYNTH_KEY,
    SYNTH_PHONE,
    SYNTH_ID,
    SYNTH_CARD,
    SYNTH_EMAIL,
    'Bearer synthetic-token-abc',
    SYNTH_JWT,
    SYNTH_PEM,
  ];
  const res = inspectOutbound(samples.join(' '), { mode: 'redact', outboundEnabled: true, codingRules: false });
  assert.equal(res.action, 'redacted');
  assert.equal(res.redactedCount, samples.length);
  for (const s of samples) {
    assert.ok(!res.sanitizedText.includes(s), `raw sample leaked: ${s}`);
  }
  const serializedFindings = JSON.stringify(res.findings);
  assert.ok(!serializedFindings.includes(SYNTH_KEY));
  assert.ok(!serializedFindings.includes(SYNTH_EMAIL));
  assert.ok(!serializedFindings.includes('synthetic-token-abc'));
  assert.deepEqual(
    new Set(res.summary.categories),
    new Set(['private_key', 'api_key', 'bearer_token', 'jwt', 'china_mobile', 'china_resident_id', 'payment_card', 'email']),
  );
});

test('coding-specific dotenv_secret and contextual private_ip_internal rules trigger cleanly', () => {
  const text = 'OPENAI_API_KEY=synth_secret_987654321 and db postgres://admin:s3cr3tpass@db.local/app and redis://10.20.30.40:6379';
  const res = inspectOutbound(text, { mode: 'redact', outboundEnabled: true, codingRules: true });
  assert.equal(res.action, 'redacted');
  assert.ok(res.summary.categories.includes('dotenv_secret'));
  assert.ok(res.summary.categories.includes('private_ip_internal'));
  assert.ok(!res.sanitizedText.includes('synth_secret_987654321'));
  assert.ok(!res.sanitizedText.includes('s3cr3tpass'));
  assert.ok(!res.sanitizedText.includes('10.20.30.40:6379'));
});

test('bare RFC1918 IP in prose does not false-positive unless strictPrivateIp is enabled', () => {
  const prose = 'Example subnet gateway is 192.168.1.1 in documentation.';
  const normal = inspectOutbound(prose, { mode: 'redact', outboundEnabled: true, codingRules: true });
  assert.equal(normal.action, 'pass');
  assert.equal(normal.redactedCount, 0);

  const strict = inspectOutbound(prose, { mode: 'redact', outboundEnabled: true, codingRules: true, strictPrivateIp: true });
  assert.equal(strict.action, 'redacted');
  assert.ok(strict.summary.categories.includes('private_ip_internal'));
});

test('resident ID checksum and invalid calendar dates prevent false positives', () => {
  const badChecksum = '110105194912310021';
  const badDate = '110105199902300011';
  const res = inspectOutbound(`${badChecksum} ${badDate}`, { mode: 'redact', outboundEnabled: true, codingRules: false });
  assert.equal(res.action, 'pass');
  assert.equal(res.findings.length, 0);
});

test('Luhn payment card validation rejects invalid or repeated-digit numbers', () => {
  const invalidLuhn = '4111111111111112';
  const allSame = '0000000000000000';
  const res = inspectOutbound(`${invalidLuhn} ${allSame}`, { mode: 'redact', outboundEnabled: true, codingRules: false });
  assert.equal(res.action, 'pass');
  assert.equal(res.findings.length, 0);
});

test('overlapping matches merge into a single [REDACTED] replacement and large history is not truncated', () => {
  const big = 'x'.repeat(40000) + ` Bearer ${SYNTH_KEY}`;
  const res = inspectOutbound(big, { mode: 'redact', outboundEnabled: true, codingRules: false });
  assert.equal(res.action, 'redacted');
  assert.equal(res.redactedCount, 1);
  assert.ok(res.sanitizedText.endsWith(' [REDACTED]'));
  assert.equal(res.sanitizedText.length, 40000 + ' [REDACTED]'.length);
});

test('audit mode flags without modifying text or incrementing redactedCount', () => {
  const res = inspectOutbound(`contact ${SYNTH_EMAIL} ${SYNTH_GH} ${SYNTH_AWS}`, { mode: 'audit', outboundEnabled: true });
  assert.equal(res.action, 'audit_flagged');
  assert.equal(res.redactedCount, 0);
  assert.ok(res.sanitizedText.includes(SYNTH_EMAIL));
  assert.ok(res.summary.categories.includes('email'));
  assert.ok(res.summary.categories.includes('api_key'));
});

test('block mode throws PiiBlockedError with sanitized result and zero secret echo', () => {
  let caught = null;
  try {
    inspectOutbound(`secret=${SYNTH_KEY}`, { mode: 'block', outboundEnabled: true });
  } catch (err) {
    caught = err;
  }
  assert.ok(caught instanceof PiiBlockedError);
  assert.equal(caught.message, BLOCKED_MESSAGE);
  assert.equal(caught.result.action, 'blocked');
  assert.ok(!caught.message.includes(SYNTH_KEY));
  assert.ok(!caught.result.sanitizedText.includes(SYNTH_KEY));
});

test('sanitizeMessages recursively redacts string & structured content while preserving role metadata', () => {
  const messages = [
    { role: 'system', content: 'You are a coding assistant.' },
    {
      role: 'user',
      content: [
        { type: 'text', text: `Check ${SYNTH_EMAIL} and ${SYNTH_KEY}` },
      ],
    },
  ];
  const { messages: clean, summary } = sanitizeMessages(messages, { mode: 'redact', outboundEnabled: true });
  assert.equal(clean[0].role, 'system');
  assert.equal(clean[1].role, 'user');
  assert.equal(clean[1].content[0].type, 'text');
  assert.equal(clean[1].content[0].text, 'Check [REDACTED] and [REDACTED]');
  assert.equal(summary.action, 'redacted');
  assert.equal(summary.redactedCount, 2);
});

test('scan enforces maxLength bound', () => {
  assert.throws(() => scan('a'.repeat(24001), { mode: 'audit' }), /24000/);
  const ok = scan(`email ${SYNTH_EMAIL}`, { mode: 'redact' });
  assert.equal(ok.detected, true);
  assert.equal(ok.hasPii, true);
  assert.equal(ok.hasSecrets, false);
});

test('model-transport blocks before any upstream HTTP request in block mode', async () => {
  let upstreamHits = 0;
  const server = http.createServer((req, res) => {
    upstreamHits += 1;
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ ok: true }));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}/v1`;
  const guard = createOutboundPiiGuard({ mode: 'block', outboundEnabled: true });
  const transport = createModelTransport(baseUrl, { allowPrivate: true, piiGuard: guard });
  try {
    await assert.rejects(
      () => transport.fetch(`${baseUrl}/chat/completions`, {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ messages: [{ role: 'user', content: `leak ${SYNTH_KEY}` }] }),
      }),
      err => err instanceof PiiBlockedError && err.message === BLOCKED_MESSAGE,
    );
    assert.equal(upstreamHits, 0, 'upstream must receive zero calls when blocked');
  } finally {
    await transport.close();
    await new Promise(resolve => server.close(resolve));
  }
});

test('model-transport redacts outbound body before upstream HTTP call in redact mode', async () => {
  let receivedBody = '';
  const server = http.createServer((req, res) => {
    const chunks = [];
    req.on('data', c => chunks.push(c));
    req.on('end', () => {
      receivedBody = Buffer.concat(chunks).toString('utf8');
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ ok: true }));
    });
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}/v1`;
  const guard = createOutboundPiiGuard({ mode: 'redact', outboundEnabled: true });
  const transport = createModelTransport(baseUrl, { allowPrivate: true, piiGuard: guard });
  try {
    const response = await transport.fetch(`${baseUrl}/chat/completions`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({
        messages: [{ role: 'user', content: `debug ${SYNTH_EMAIL} and DATABASE_URL=postgres://u:secretpass@10.0.0.5:5432/db` }],
      }),
    });
    assert.equal(response.status, 200);
    assert.ok(!receivedBody.includes(SYNTH_EMAIL));
    assert.ok(!receivedBody.includes('secretpass'));
    assert.ok(receivedBody.includes('[REDACTED]'));
    assert.equal(transport.lastPiiSummary.action, 'redacted');
  } finally {
    await transport.close();
    await new Promise(resolve => server.close(resolve));
  }
});
