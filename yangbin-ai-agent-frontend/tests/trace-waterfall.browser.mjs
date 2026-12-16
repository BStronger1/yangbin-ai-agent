import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../dist');
const out = path.resolve(process.env.EVIDENCE_DIR || 'tmp/trace-waterfall-ui');
await fs.mkdir(out, { recursive: true });
process.env.TEMP = process.env.TMP = path.join(out, 'browser-tmp');
await fs.mkdir(process.env.TEMP, { recursive: true });
const origin = 'http://trace-fixture.test';
const traceId = 'a1b2c3d4e5f60718293a4b5c6d7e8f90';
const spans = [
  { spanId: 's1', kind: 'router', name: 'route', status: 'SUCCEEDED', offsetMs: 0, durationMs: 50, meta: { tier: 'flash', applied: true, latencyMs: 50 } },
  { spanId: 's2', kind: 'rag', name: 'retrieve', status: 'SUCCEEDED', offsetMs: 50, durationMs: 150, meta: { retrievalMode: 'HYBRID_RRF', hitCount: 3 } },
  { spanId: 's3', kind: 'memory', name: 'memory', status: 'SUCCEEDED', offsetMs: 200, durationMs: 50, meta: {} },
  { spanId: 's4', kind: 'llm', name: 'model', status: 'FAILED', offsetMs: 250, durationMs: 600, meta: { inputTokens: 123, outputTokens: 30, ttftMs: 80, tpotMs: 17.9 } },
  { spanId: 's5', kind: 'tool', name: 'tool', status: 'SUCCEEDED', offsetMs: 850, durationMs: 100, meta: {} },
  { spanId: 's6', kind: 'verify', name: 'verification', status: 'FAILED', offsetMs: 950, durationMs: 50, meta: {} },
];
const failed = { traceId, requestId: traceId, taskType: 'coding', status: 'FAILED', provider: 'local', model: 'fixture-model-with-a-long-name-to-check-mobile-wrapping', durationMs: 1000, failureCategory: 'MODEL_ERROR', spans };
const traces = [failed,
  { ...failed, traceId: 'b'.repeat(32), status: 'SUCCEEDED', failureCategory: null, spans: [spans[0]] },
  { ...failed, traceId: 'c'.repeat(32), status: 'UNKNOWN', failureCategory: 'UNKNOWN', spans: [] },
  { ...failed, traceId: 'd'.repeat(32), status: 'CANCELLED', failureCategory: 'CANCELLED', spans: [] },
];
const exported = { schemaVersion: 'yangbin-eval-case-v1', exportedAt: 1796000000000, ...failed, redacted: true };
const errors = [], calls = [], checks = {}, consoleErrors = [], expectedConsoleErrors = [];
let tracesMode = 'available';
let exportMode = 'valid', downloadCount = 0;
const browser = await chromium.launch({ headless: true, ...(process.env.CHROME_EXECUTABLE_PATH ? { executablePath: process.env.CHROME_EXECUTABLE_PATH } : {}) });
try {
  const page = await browser.newPage({ viewport: { width: 1440, height: 960 }, acceptDownloads: true });
  page.setDefaultTimeout(10000);
  page.on('pageerror', error => errors.push(error.message));
  page.on('console', message => {
    if (message.type() !== 'error') return;
    const diagnostic = { text: message.text(), url: message.location().url };
    if (tracesMode === 'missing' && diagnostic.url === origin + '/api/ai/governance/traces?limit=200' && /^Failed to load resource: the server responded with a status of 404\b/.test(diagnostic.text)) expectedConsoleErrors.push(diagnostic);
    else consoleErrors.push(diagnostic);
  });
  page.on('download', () => downloadCount++);
  await page.route('**/*', async route => {
    const request = route.request(), url = new URL(request.url()), name = url.pathname;
    if (url.origin !== origin) return route.abort();
    if (name.startsWith('/api/')) {
      calls.push({ method: request.method(), path: name, query: url.search });
      if (name === '/api/auth/me') return route.fulfill({ json: { user: { id: 'fixture-owner', username: 'trace-test', role: 'user', csrf: 'fixture' } } });
      if (name === '/api/ai/governance') return route.fulfill({ json: { day: '2026-11-30', timezone: 'UTC', limits: { dailyRequests: 100, dailyTokens: 200000, accountConcurrency: 2 }, requests: 4, budgetChargedTokens: 500, knownTokens: 500, unknownUsageRequests: 0, active: 0, remainingTokens: 199500 } });
      if (name === '/api/ai/governance/events') return route.fulfill({ json: [] });
      if (request.method() === 'GET' && name === '/api/ai/governance/analytics') {
        assert.equal(url.search, '');
        return route.fulfill({ json: { totalSamples: traces.length, byRouterTier: [], byTaskType: [], failureBreakdown: [], spanKindStats: [], dagSummary: { dagTaskCount: 0, candidateDagTaskCount: 0, avgConcurrency: 0, avgSavedDurationMs: 0, observationalEstimate: true } } });
      }
      if (name === '/api/ai/manus/memory') return route.fulfill({ json: { text: '' } });
      if (name === '/api/ai/capabilities') return route.fulfill({ json: { router: { enabled: false } } });
      if (name === '/api/ai/governance/traces') return tracesMode === 'missing' ? route.fulfill({ status: 404, json: { message: 'Not available' } }) : route.fulfill({ json: tracesMode === 'empty' ? [] : traces });
      if (name === `/api/ai/governance/traces/${traceId}/export-eval`) {
        assert.equal(request.method(), 'POST');
        return route.fulfill({ json: exportMode === 'wrong-trace' ? { ...exported, traceId: 'wrong-trace' } : exportMode === 'unredacted' ? { ...exported, redacted: false } : exported });
      }
      if (name.startsWith('/api/ai/governance/traces/')) {
        const item = traces.find(trace => name.endsWith('/' + trace.traceId));
        // Even unexpected metadata from an older backend must not become visible chips.
        return route.fulfill({ json: item ? { ...item, spans: item.spans.map(span => ({ ...span, meta: { ...span.meta, prompt: 'PRIVATE_PROMPT', apiKey: 'PRIVATE_KEY', cookie: 'PRIVATE_COOKIE', attempts: 'PRIVATE_COUNTER', intent: 'PRIVATE_INTENT', shadowOnly: 'PRIVATE_BOOL', constructor: 'PRIVATE_CONSTRUCTOR', custom: { password: 'PRIVATE_PASSWORD' } } })) } : {} });
      }
      return route.fulfill({ status: 404, json: {} });
    }
    const file = name.startsWith('/assets/') ? path.join(root, name.slice(1)) : path.join(root, 'index.html');
    return route.fulfill({ body: await fs.readFile(file), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css' })[path.extname(file)] || 'application/octet-stream' });
  });
  await page.goto(origin + '/governance');
  const card = page.getByTestId('trace-waterfall'), rows = card.getByTestId('trace-row');
  await rows.nth(3).waitFor();
  assert.equal(await rows.count(), 4);
  assert.match(await rows.first().innerText(), /1,000 ms/);
  assert.match(await rows.first().innerText(), /6 个步骤/);
  assert.ok(calls.some(call => call.path === '/api/ai/governance/traces' && call.query === '?limit=200'));
  checks.traceListLoaded = true;

  await card.getByRole('button', { name: '仅看异常（失败/未知）', exact: true }).click();
  assert.equal(await rows.count(), 3);
  assert.ok(!(await card.innerText()).includes('b'.repeat(32)));
  assert.match(await card.innerText(), /结果未知/);
  assert.match(await card.innerText(), /取消/);
  checks.failureUnknownCancelledFilter = true;

  await rows.first().click();
  await card.getByRole('button', { name: '导出失败评测样例 (JSON)', exact: true }).waitFor();
  await page.waitForFunction(() => !document.querySelector('[data-testid="trace-detail"]').textContent.includes('正在更新轨迹详情'));
  assert.equal(await card.getByTestId('waterfall-span').count(), 6);
  for (const label of ['路由', '检索', '记忆', '模型', '工具', '验证']) assert.match(await card.getByTestId('trace-detail').innerText(), new RegExp(label));
  assert.match(await card.innerText(), /hitCount: 3/);
  assert.doesNotMatch(await card.innerText(), /PRIVATE_|apiKey|password|cookie/);
  const geometry = await card.locator('[data-kind="llm"] .waterfall-bar').evaluate(bar => ({ left: bar.style.left, width: bar.style.width }));
  assert.deepEqual(geometry, { left: '25%', width: '60%' });
  checks.waterfallKindsGeometryAndSafeMetadata = true;

  const downloadEvent = page.waitForEvent('download');
  await card.getByRole('button', { name: '导出失败评测样例 (JSON)', exact: true }).click();
  const download = await downloadEvent;
  assert.equal(download.suggestedFilename(), `eval-case-${traceId}.json`);
  assert.deepEqual(JSON.parse(await fs.readFile(await download.path(), 'utf8')), exported);
  await card.getByTestId('trace-export-preview').waitFor();
  assert.match(await card.getByTestId('trace-export-preview').innerText(), /已脱敏/);
  assert.match(await card.getByTestId('trace-export-preview').innerText(), /yangbin-eval-case-v1/);
  assert.equal(calls.filter(call => call.method === 'POST' && call.path.endsWith('/export-eval')).length, 1);
  checks.exportPostDownloadAndPreview = true;

  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: 960 });
    await card.scrollIntoViewIfNeeded();
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), `${width}px page overflow`);
    const boxes = await card.locator('.trace-row,.trace-detail,.waterfall-track,.export-preview,.trace-export button').evaluateAll(nodes => nodes.map(node => { const box = node.getBoundingClientRect(); return { left: box.left, right: box.right }; }));
    assert.ok(boxes.every(box => box.left >= 0 && box.right <= width), `${width}px trace control overflow`);
    await page.screenshot({ path: path.join(out, `trace-waterfall-${width}.png`), fullPage: true });
    checks[`noOverflow${width}`] = true;
  }
  for (const mode of ['wrong-trace', 'unredacted']) {
    exportMode = mode;
    await card.getByRole('button', { name: '导出失败评测样例 (JSON)', exact: true }).click();
    await card.getByRole('alert').waitFor();
    assert.equal(await card.getByTestId('trace-export-preview').count(), 0);
    assert.equal(downloadCount, 1);
  }
  checks.rejectsWrongTraceAndUnredactedExports = true;
  await card.getByRole('button', { name: '全部任务', exact: true }).click();
  assert.equal(await rows.count(), 4);
  assert.equal(await card.getByTestId('trace-export-preview').count(), 0);
  checks.filterResetsDetailAndExport = true;

  tracesMode = 'missing';
  await page.getByRole('button', { name: '刷新状态', exact: true }).click();
  await card.getByText('执行轨迹暂不可用，其他运行状态仍可正常查看。', { exact: true }).waitFor();
  assert.equal(await page.locator('[role="alert"]').count(), 0);
  assert.ok(await page.getByTestId('latency-profiler').isVisible());
  checks.optional404DoesNotBreakGovernance = true;
  tracesMode = 'empty';
  await page.getByRole('button', { name: '刷新状态', exact: true }).click();
  await card.getByText('暂无已完成的任务轨迹。', { exact: true }).waitFor();
  checks.emptyState = true;
  assert.deepEqual(errors, []);
  checks.noPageErrors = true;
  assert.deepEqual(consoleErrors, []);
  assert.equal(expectedConsoleErrors.length, 1);
  checks.onlyExplicitMissingTracesConsoleDiagnostic = true;
} finally {
  await browser.close();
}
console.log(JSON.stringify({ passed: Object.keys(checks).length, checks, pageErrors: errors, consoleErrors, expectedConsoleErrors }));
