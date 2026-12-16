import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';

const frontend = fileURLToPath(new URL('../', import.meta.url));
const out = path.resolve(process.env.EVIDENCE_DIR || 'tmp/router-feedback-ui');
await fs.mkdir(out, { recursive: true });
const catalog = JSON.parse(await fs.readFile(path.join(frontend, '../src/main/resources/work/catalog.json'), 'utf8'));
const origin = 'http://feedback-fixture.test', checks = [], errors = [], feedback = [], consoleErrors = [], expectedConsoleErrors = [];
const base = { enabled: true, applied: true, tier: 'local', intent: 'general_chat_qa', budgetMode: 'economy',
  chosenModel: 'Qwen/Qwen3-4B', requestId: 'a'.repeat(32), traceId: 'b'.repeat(32), text: 'PRIVATE_INPUT_SENTINEL', secret: 'PRIVATE_SECRET_SENTINEL' };
let decision = { ...base }, offline = false, count = 3;
const browser = await chromium.launch({ headless: true, ...(process.env.CHROME_EXECUTABLE_PATH ? { executablePath: process.env.CHROME_EXECUTABLE_PATH } : {}) });
const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
page.on('pageerror', error => errors.push(String(error)));
page.on('console', message => {
  if (message.type() !== 'error') return;
  const diagnostic = { text: message.text(), url: message.location().url };
  if (offline && diagnostic.url === origin + '/api/ai/router/feedback' && diagnostic.text === 'Failed to load resource: net::ERR_CONNECTION_FAILED') expectedConsoleErrors.push(diagnostic);
  else consoleErrors.push(diagnostic);
});
await page.route('**/*', async route => {
  const request = route.request(), url = new URL(request.url()), p = url.pathname;
  const reply = json => route.fulfill({ json });
  if (url.origin !== origin) return route.abort();
  if (p.startsWith('/api/')) {
    if (p === '/api/auth/me') return reply({ user: { id: 'feedback-owner', username: 'fixture', role: 'user', csrf: 'fixture' } });
    if (p === '/api/ai/router/feedback') {
      feedback.push(request.postDataJSON());
      return offline ? route.abort('connectionfailed') : reply({ id: 'c'.repeat(32), status: 'recorded', escalationFeedbackCount: count });
    }
    if (p === '/api/ai/models') return reply({ profiles: [], allProfiles: [], connections: [], providers: [], systemEnabled: true, defaultModelId: 'system' });
    if (p === '/api/ai/work/catalog') return reply(catalog);
    if (p === '/api/ai/work/library') return reply({ skills: [], partners: [] });
    if (p === '/api/ai/capabilities') return reply({ router: { enabled: true }, tools: [], mcpTools: [] });
    if (p === '/api/ai/router/status') return reply({ enabled: true, tierCounts: {}, ...(count == null ? {} : { escalationFeedbackCount: count }) });
    if (p === '/api/ai/governance') return reply({ day: '2026-11-30', timezone: 'UTC', requests: 1, active: 0, limits: {} });
    if (p === '/api/ai/manus/memory') return reply({ text: '' });
    if (p === '/api/ai/coding/capabilities') return reply({ available: false });
    if (p.startsWith('/api/ai/assistant/partners/')) {
      const conversation = { id: 'feedback-conversation', partnerId: 'office', mode: 'chat', title: 'fixture', revision: 1, total: 1, nextBefore: null,
        turns: [{ id: 'turn', text: 'Fixture', answer: 'Fixture response', status: 'SUCCEEDED', attachments: [], artifacts: [], events: [], routerDecision: decision }] };
      return reply(p.endsWith('/conversations') ? [conversation] : conversation);
    }
    return reply([]);
  }
  const file = path.join(frontend, 'dist', p.startsWith('/assets/') ? p.slice(1) : 'index.html');
  return route.fulfill({ body: await fs.readFile(file), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css' })[path.extname(file)] || 'application/octet-stream' });
});
const mark = text => { checks.push(text); console.log('PASS ' + text); };
async function openBadge() {
  await page.goto(origin + '/assistant?mode=chat&conversation=feedback-conversation');
  await page.getByTestId('smart-router-badge').click();
}
try {
  await openBadge();
  await page.getByTestId('router-escalate').click();
  await page.waitForFunction(() => !document.querySelector('[data-testid="router-escalate"]').disabled);
  assert.deepEqual(feedback[0], { requestId: 'a'.repeat(32), traceId: 'b'.repeat(32), originalTier: 'local', requestedTier: 'flash', intent: 'general_chat_qa', budgetMode: 'economy', reason: 'user_escalate_retry' });
  assert.ok(!JSON.stringify(feedback).includes('PRIVATE_'));
  mark('local escalation POST contains only safe schema without raw decision fields');

  decision = { ...base, tier: 'flash', requestId: 'sk-private-value', traceId: 'raw user text', intent: 'private unknown intent', budgetMode: 'private budget' };
  offline = true;
  await openBadge();
  await page.getByTestId('router-escalate').click();
  await page.waitForFunction(() => !document.querySelector('[data-testid="router-escalate"]').disabled);
  assert.deepEqual(feedback[1], { requestId: null, traceId: null, originalTier: 'flash', requestedTier: 'pro', intent: 'unknown', budgetMode: 'balanced', reason: 'user_escalate_retry' });
  mark('flash escalation sanitizes arbitrary values and tolerates offline POST');
  for (const overrides of [{ tier: 'pro' }, { tier: 'abstain' }, { tier: 'local', intent: 'out_of_scope_or_unsafe' }]) {
    decision = { ...base, ...overrides }; await openBadge();
    assert.equal(await page.getByTestId('router-escalate').count(), 0);
  }
  mark('pro, abstain and unsafe decisions expose no escalation action');

  for (const value of [3, 0, null]) {
    count = value; await page.goto(origin + '/governance');
    await page.getByRole('heading', { name: '64M 智能路由引擎遥测' }).waitFor();
    await page.waitForFunction(() => ![...document.querySelectorAll('button')].some(button => button.textContent.includes('读取中')));
    const pill = page.getByTestId('router-escalation-count');
    if (value == null) assert.equal(await pill.count(), 0);
    else assert.equal(await pill.textContent(), `升档反馈 ${value}`);
  }
  mark('telemetry renders positive and zero counts while preserving older response compatibility');
  assert.deepEqual(errors, []);
  assert.deepEqual(consoleErrors, []);
  assert.equal(expectedConsoleErrors.length, 1);
  mark('only the explicit offline feedback negative case emits a console diagnostic');
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
  mark('mobile layout fits and no page errors');
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ passed: checks.length, checks, pageErrors: errors, consoleErrors, expectedConsoleErrors, paidModelCalls: 0, scope: 'Production frontend build with local intercepted fixtures' }, null, 2));
  await browser.close();
}
