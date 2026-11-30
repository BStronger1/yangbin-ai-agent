import assert from 'node:assert/strict';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';

const receipts = fileURLToPath(new URL('../../../../experiments/rag-hmmem/runs/phase1_benchmark_20261130/', import.meta.url));
const dist = path.resolve(process.env.KNOWLEDGE_DIST || path.join(receipts, 'frontend-dist'));
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(receipts, 'frontend-browser'));
const origin = 'https://knowledge-fixture.test';
const checks = [], errors = [], unknown = [], searches = [], previews = [];
const documents = [
  {id: 'sandbox-guide', filename: '沙箱故障排查.md', state: 'READY', chunks: 3, builtin: true,
    text: '# 沙箱运维\n\n## bwrap 启动失败\nERR_BWRAP_04 表示缺少命名空间权限。通过 /api/ai/rag/search 查询处理流程。\n\n## 恢复检查\n确认只读挂载与权限检查。'},
  {id: 'router-guide', filename: '路由配置.md', state: 'READY', chunks: 2, builtin: false, text: '# 路由\nSmartRouterService 使用 v0.4.2 配置。'},
  {id: 'duplicate-a', filename: '同名资料.md', state: 'READY', chunks: 1, text: '同名旧版资料。'},
  {id: 'duplicate-b', filename: '同名资料.md', state: 'READY', chunks: 1, text: '同名新版资料。'}
];
const baseHit = {source: documents[0].filename, documentId: documents[0].id,
  content: 'ERR_BWRAP_04 表示缺少命名空间权限。通过 /api/ai/rag/search 查询处理流程。',
  score: 0.932, sectionHeading: 'bwrap 启动失败', bm25Score: 4.812, denseScore: 0.713,
  rrfScore: 0.032, rerankScore: 0.901, citationId: 'sandbox-guide:0', offset: 8, durationMs: 1.3};
let passed = false;
await mkdir(out, {recursive: true});
// Chromium profiles and downloads also remain in the authorized receipt tree.
process.env.TEMP = process.env.TMP = path.join(out, 'browser-tmp');
await mkdir(process.env.TEMP, {recursive: true});
const browser = await chromium.launch({headless: true, ...(process.env.CHROME_EXECUTABLE_PATH
  ? {executablePath: process.env.CHROME_EXECUTABLE_PATH} : {})});
const page = await browser.newPage({viewport: {width: 1440, height: 1000}});
page.setDefaultTimeout(10000);
page.on('pageerror', error => errors.push(error.message));
await page.route('**/*', async route => {
  const req = route.request(), url = new URL(req.url()), p = url.pathname;
  if (url.origin !== origin) { unknown.push(req.url()); return route.abort(); }
  if (p.startsWith('/api/')) {
    if (p === '/api/auth/me') return route.fulfill({json: {user: {id: 'fixture-owner', username: '检索验收', role: 'user', csrf: 'fixture'}}});
    if (p === '/api/ai/knowledge') return route.fulfill({json: documents.map(({text, ...doc}) => doc)});
    if (p.startsWith('/api/ai/knowledge/')) {
      const id = decodeURIComponent(p.slice('/api/ai/knowledge/'.length));
      const doc = documents.find(item => item.id === id);
      if (doc) { previews.push(id); return route.fulfill({json: doc}); }
    }
    if (p === '/api/ai/rag/search') {
      const mode = url.searchParams.get('mode'), query = url.searchParams.get('query');
      searches.push({mode, query});
      assert.ok(['hybrid_rrf_rerank', 'hybrid_rrf', 'dense_only'].includes(mode));
      if (query === '旧接口兼容') return route.fulfill({json: [{source: documents[1].filename, content: documents[1].text, score: 0.68}]});
      if (query === '无法定位') return route.fulfill({json: [{source: '同名资料.md', content: '无法唯一定位的旧接口片段', score: 0.4}]});
      if (query === '同名文档') return route.fulfill({json: [{...baseHit, source: '同名资料.md', documentId: 'duplicate-b', retrievalMode: mode}]});
      if (query === '无匹配') return route.fulfill({json: []});
      return route.fulfill({json: [{...baseHit, retrievalMode: mode}]});
    }
    unknown.push(req.method() + ' ' + p);
    return route.fulfill({status: 404, json: {message: '没有登记的测试接口'}});
  }
  const name = p.startsWith('/assets/') ? p.slice(1) : 'index.html';
  return route.fulfill({body: await readFile(path.join(dist, name)), contentType: ({'.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml'})[path.extname(name)] || 'application/octet-stream'});
});

const search = async query => {
  await page.getByLabel('输入一个问题').fill(query);
  const response = page.waitForResponse(reply => reply.url().includes('/api/ai/rag/search?') && new URL(reply.url()).searchParams.get('query') === query);
  await page.getByRole('button', {name: '检索知识库', exact: true}).click();
  await response;
  await page.getByRole('button', {name: '检索知识库', exact: true}).waitFor();
  await page.getByText(/返回 \d+ 条/).waitFor();
};
const assertNoOverflow = async width => {
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), `${width}px page overflow`);
  const boxes = await page.locator('.knowledge-page input, .knowledge-page select, .knowledge-page .result, .knowledge-page .source-preview').evaluateAll(nodes => nodes.map(node => {
    const rect = node.getBoundingClientRect(); return {left: rect.left, right: rect.right};
  }));
  assert.ok(boxes.every(box => box.left >= 0 && box.right <= width + 1), `${width}px control overflow`);
};
try {
  await page.goto(origin + '/knowledge');
  await page.getByRole('button', {name: /沙箱故障排查.md/}).waitFor();
  assert.equal(await page.getByTestId('retrieval-mode-select').inputValue(), 'hybrid_rrf_rerank');
  await search('ERR_BWRAP_04 如何恢复？');
  assert.equal(await page.getByTestId('retrieval-mode').innerText(), '混合检索 + 重排');
  assert.match(await page.getByTestId('result-section').innerText(), /bwrap 启动失败/);
  assert.equal(await page.getByTestId('result-scores').innerText(), 'BM25 4.812\n向量 0.713\n综合 0.932');
  checks.push('default hybrid rerank, section heading, channel scores');
  await page.getByRole('button', {name: '定位原文', exact: true}).click();
  assert.match(await page.getByTestId('source-preview').innerText(), /恢复检查/);
  assert.equal(previews.at(-1), 'sandbox-guide');
  assert.ok(await page.getByTestId('source-preview').evaluate(node => node === document.activeElement));
  checks.push('source document opens, scrolls and receives keyboard focus');
  await assertNoOverflow(1440);
  await page.screenshot({path: path.join(out, 'knowledge-desktop.png'), fullPage: true});
  checks.push('1440px zero page and control overflow');
  await page.getByLabel('检索方式').selectOption('hybrid_rrf');
  assert.equal(await page.locator('.knowledge-page .result').count(), 0);
  await search('ERR_BWRAP_04');
  assert.equal(await page.getByTestId('retrieval-mode').innerText(), '混合检索 RRF');
  await page.getByLabel('检索方式').selectOption('dense_only');
  await search('ERR_BWRAP_04');
  assert.equal(await page.getByTestId('retrieval-mode').innerText(), '向量检索');
  checks.push('explicit hybrid RRF and dense modes reach API; stale result list cleared');
  await search('旧接口兼容');
  assert.equal(await page.getByTestId('result-scores').count(), 0);
  await page.getByTestId('source-jump').click();
  assert.equal(previews.at(-1), 'router-guide');
  checks.push('legacy source/content/score response remains usable');
  await search('无法定位');
  assert.ok(await page.getByTestId('source-jump').isDisabled());
  await search('同名文档');
  await page.getByTestId('source-jump').click();
  assert.equal(previews.at(-1), 'duplicate-b');
  checks.push('document ID disambiguates filenames; ambiguous legacy sources never open wrong document');
  await page.setViewportSize({width: 390, height: 844});
  await page.getByLabel('检索方式').selectOption('hybrid_rrf_rerank');
  await search('ERR_BWRAP_04 如何恢复？');
  await page.getByTestId('source-jump').click();
  await assertNoOverflow(390);
  await page.screenshot({path: path.join(out, 'knowledge-mobile.png'), fullPage: true});
  checks.push('390px zero page and control overflow; source preview usable');
  await search('无匹配');
  await page.getByText('未找到相关资料。可以补充文档或换一种问法。').waitFor();
  checks.push('empty result state');
  assert.deepEqual(errors, []); assert.deepEqual(unknown, []);
  passed = true;
} catch (error) {
  await writeFile(path.join(out, 'failure-detail.json'), JSON.stringify({error: String(error), body: await page.locator('body').innerText()}, null, 2));
  await page.screenshot({path: path.join(out, 'failure.png'), fullPage: true});
  throw error;
} finally {
  await writeFile(path.join(out, 'report.json'), JSON.stringify({passed, checks, errors, unknown, searches, previews, paidApiRequests: 0, scope: 'Offline intercepted browser fixtures; no backend or external API.'}, null, 2));
  await browser.close();
}
console.log(JSON.stringify({passed, checks, paidApiRequests: 0}, null, 2));
