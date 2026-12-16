import { chromium } from 'playwright';
import fs from 'node:fs/promises';
import path from 'node:path';
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../dist');
const out = path.resolve(process.env.EVIDENCE_DIR || 'tmp/latency-profiler-ui');
await fs.mkdir(out, { recursive: true });

const errors = [], consoleErrors = [];
const browser = await chromium.launch({
  headless: true,
  ...(process.env.CHROME_EXECUTABLE_PATH ? { executablePath: process.env.CHROME_EXECUTABLE_PATH } : {}),
});

let populated = true;
const page = await browser.newPage({ viewport: { width: 1440, height: 960 } });
page.on('pageerror', e => errors.push(String(e)));
page.on('console', message => {
  if (message.type() === 'error') consoleErrors.push({ text: message.text(), url: message.location().url });
});

await page.route('**/*', async route => {
  const url = new URL(route.request().url());
  const name = url.pathname;
  if (name.startsWith('/api/')) {
    let data = {};
    if (name === '/api/auth/me') data = { user: { id: 'u1', username: 'admin', role: 'admin', csrf: 'c' } };
    else if (name === '/api/ai/capabilities') data = { router: { enabled: true, shadowOnly: false, canaryActive: true, defaultBudgetMode: 'balanced', budgetModes: ['economy', 'balanced', 'quality'] } };
    else if (name === '/api/ai/router/status') data = { enabled: true, shadowOnly: false, globalShadowOnly: true, canaryActive: true, canaryUserCount: 1, shadowObservedCount: 9, canaryAppliedCount: 3, defaultBudgetMode: 'balanced', circuitOpen: false, totalDecisions: 12, appliedCount: 3, fallbackCount: 0, avgLatencyMs: 26.6, tierCounts: { local: 5, flash: 6, pro: 1 } };
    else if (name === '/api/ai/governance') {
      data = {
        day: '2026-11-28',
        timezone: 'UTC',
        limits: { dailyRequests: 100, dailyTokens: 200000, accountConcurrency: 2 },
        requests: populated ? 4 : 0,
        budgetChargedTokens: populated ? 12000 : 0,
        knownTokens: populated ? 4800 : 0,
        unknownUsageRequests: 0,
        remainingTokens: 188000,
        active: 0,
        failures: 0,
        scope: '当前服务实例受控模型调用',
        ...(populated ? {
          latency: {
            sampleCount: 4,
            ttftSampleCount: 3,
            tpotSampleCount: 3,
            routerSampleCount: 4,
            p50DurationMs: 1420,
            p95DurationMs: 2680,
            p50TtftMs: 310,
            p95TtftMs: 490,
            avgTpotMs: 18.4,
            avgRouterLatencyMs: 26.6,
          },
        } : {}),
      };
    } else if (name === '/api/ai/governance/events') {
      data = populated ? [
        {
          traceId: 'trace-stream-1',
          requestId: 'a1b2c3d4e5f60718293a4b5c6d7e8f90',
          provider: 'deepseek',
          model: 'deepseek-v4.1-flash-1017',
          status: 'SUCCEEDED',
          durationMs: 1420,
          inputTokens: 420,
          outputTokens: 61,
          ttftMs: 310,
          tpotMs: 18.5,
          routerLatencyMs: 26.6,
        },
        {
          traceId: 'trace-legacy-2',
          requestId: null,
          provider: 'openai',
          model: 'legacy-model',
          status: 'SUCCEEDED',
          durationMs: 900,
          inputTokens: null,
          outputTokens: null,
        },
      ] : [];
    } else if (name === '/api/ops/health') data = { gateway: 'alive', production: true, tls: true };
    else if (name === '/api/ai/manus/memory') data = { text: '' };
    return route.fulfill({ status: 200, json: data });
  }
  let file = path.join(root, name);
  try { if (!(await fs.stat(file)).isFile()) throw new Error(); } catch { file = path.join(root, 'index.html'); }
  return route.fulfill({
    body: await fs.readFile(file),
    contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css' })[path.extname(file)] || 'application/octet-stream',
  });
});

const checks = {};
try {
  await page.goto('http://profiler-fixture.test/governance');
  const card = page.getByTestId('latency-profiler');
  await card.waitFor();
  const cardText = await card.innerText();
  assert.match(cardText, /LLM 推理链路性能剖析/);
  assert.match(cardText, /1,420 \/ 2,680/);
  assert.match(cardText, /310 \/ 490/);
  assert.match(cardText, /18\.4/);
  assert.match(cardText, /26\.6/);
  checks.profilerCardPopulated = true;

  const tableText = await page.locator('tbody').innerText();
  assert.match(tableText, /TTFT 310ms · TPOT 18\.5ms\/tok · 路由 26\.6ms/);
  assert.match(tableText, /trace-legacy-2/);
  checks.eventBreakdownRendered = true;

  const routerCardText = await page.getByTestId('router-telemetry').innerText();
  assert.match(routerCardText, /金丝雀灰度（仅本账号生效）/);
  assert.match(routerCardText, /影子观测 9 次/);
  assert.match(routerCardText, /白名单 1 个账号/);
  checks.canaryStatusRendered = true;

  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1));
  checks.desktopNoOverflow = true;
  await page.screenshot({ path: path.join(out, 'governance-profiler-1440.png'), fullPage: false });

  await page.setViewportSize({ width: 390, height: 844 });
  await page.waitForTimeout(200);
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1));
  checks.mobile390NoOverflow = true;
  await page.screenshot({ path: path.join(out, 'governance-profiler-390.png'), fullPage: false });

  // Legacy / empty summary without `latency` object degrades gracefully
  populated = false;
  await page.setViewportSize({ width: 1440, height: 960 });
  await page.getByRole('button', { name: '刷新状态', exact: true }).click();
  await page.getByText('暂无已完成样本').waitFor();
  assert.match(await card.innerText(), /暂无样本/);
  checks.legacyEmptyFallbackClean = true;

  assert.deepEqual(errors, []);
  checks.noPageErrors = true;
  assert.deepEqual(consoleErrors, []);
  checks.noConsoleErrors = true;
} finally {
  await browser.close();
}

assert.ok(Object.values(checks).every(Boolean));
console.log(JSON.stringify({ passed: Object.keys(checks).length, checks, pageErrors: errors, consoleErrors }));
