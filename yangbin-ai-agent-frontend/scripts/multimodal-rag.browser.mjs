import assert from 'node:assert/strict'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { deflateSync } from 'node:zlib'
import { chromium } from 'playwright'

// All network traffic is intercepted. These are UI contracts, not OCR/model accuracy tests.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.resolve(process.env.KNOWLEDGE_DIST || path.join(frontend, 'dist'))
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/mm002-browser/multimodal-rag'))
const origin = 'http://127.0.0.1:43873'
const checks = [], errors = [], unknown = [], external = [], uploads = [], searches = [], assetRequests = []
const documents = [
  { id: 'finance-report', filename: '财报与架构说明.pdf', state: 'READY', chunks: 4, builtin: false, parseMode: 'multimodal_sidecar', pageCount: 4, tableCount: 1, figureCount: 1, text: '年度收入增长率 98.5%。系统采用客户端 → 网关 → 检索引擎。' },
  { id: 'scanned-report', filename: '扫描件.png', state: 'READY', chunks: 1, builtin: false, parseMode: 'ocr_fallback', pageCount: 1, text: '扫描页验收：延迟 42.3 ms。' }
]
const hits = [
  { documentId: 'finance-report', source: documents[0].filename, modality: 'text', pageNo: 1, content: '年度财报正文说明。', score: 0.90 },
  { documentId: 'finance-report', source: documents[0].filename, modality: 'table', pageNo: 3, caption: '表 1：年度财报各业务收入', previewAssetId: 'financial-table', content: '业务 | 收入 | 增长率\n云服务 | $1.2M | 98.5%', score: 0.95 },
  { documentId: 'finance-report', source: documents[0].filename, modality: 'figure', pageNo: 4, caption: '图 2：检索系统架构', previewAssetId: 'architecture', content: '客户端 → 网关 → 混合检索引擎', score: 0.88 },
  { documentId: 'scanned-report', source: documents[1].filename, modality: 'ocr_page', pageNo: 1, caption: '扫描页 1', previewAssetId: 'scanned-page', content: '扫描页验收：延迟 42.3 ms。', score: 0.87 }
]

// A genuine large PNG exercises image decoding and viewport constraints without dependencies.
function pngChunk(type, data) {
  const name = Buffer.from(type), payload = Buffer.concat([name, data])
  let crc = 0xffffffff
  for (const byte of payload) { crc ^= byte; for (let bit = 0; bit < 8; bit++) crc = (crc >>> 1) ^ (crc & 1 ? 0xedb88320 : 0) }
  const length = Buffer.alloc(4), checksum = Buffer.alloc(4)
  length.writeUInt32BE(data.length); checksum.writeUInt32BE((crc ^ 0xffffffff) >>> 0)
  return Buffer.concat([length, payload, checksum])
}
function previewPng() {
  const width = 1600, height = 1000, raw = Buffer.alloc((width * 3 + 1) * height), header = Buffer.alloc(13)
  header.writeUInt32BE(width); header.writeUInt32BE(height, 4); header[8] = 8; header[9] = 2
  for (let y = 0; y < height; y++) for (let x = 0; x < width; x++) {
    const index = y * (width * 3 + 1) + 1 + x * 3, line = y % 125 < 3 || x % 400 < 3
    raw[index] = line ? 69 : 242; raw[index + 1] = line ? 86 : 246; raw[index + 2] = line ? 140 : 255
  }
  return Buffer.concat([Buffer.from('89504e470d0a1a0a', 'hex'), pngChunk('IHDR', header), pngChunk('IDAT', deflateSync(raw)), pngChunk('IEND', Buffer.alloc(0))])
}
const png = previewPng()
let passed = false
await mkdir(out, { recursive: true })
process.env.TEMP = process.env.TMP = path.join(out, 'browser-tmp')
await mkdir(process.env.TEMP, { recursive: true })
const browser = await chromium.launch({ headless: true, ...(process.env.CHROME_EXECUTABLE_PATH ? { executablePath: process.env.CHROME_EXECUTABLE_PATH } : {}) })
const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, serviceWorkers: 'block' })
const page = await context.newPage()
page.setDefaultTimeout(10000)
page.on('pageerror', error => errors.push(error.message))
page.on('console', message => { if (message.type() === 'error') errors.push(message.text()) })
await page.addInitScript(() => {
  window.previewObjectUrls = { created: [], revoked: [] }
  const create = URL.createObjectURL.bind(URL), revoke = URL.revokeObjectURL.bind(URL)
  URL.createObjectURL = blob => { const url = create(blob); window.previewObjectUrls.created.push(url); return url }
  URL.revokeObjectURL = url => { window.previewObjectUrls.revoked.push(url); revoke(url) }
})
await context.route('**/*', async route => {
  const request = route.request(), url = new URL(request.url()), name = url.pathname, method = request.method()
  if (url.origin !== origin) { external.push(request.url()); return route.abort() }
  if (name.startsWith('/api/')) {
    if (name === '/api/auth/me') return route.fulfill({ json: { user: { id: 'multimodal-owner', username: '多模态离线验收', role: 'user', csrf: 'fixture-csrf' } } })
    if (name === '/api/ai/knowledge' && method === 'POST') {
      assert.equal(request.headers()['x-csrf-token'], 'fixture-csrf')
      const body = request.postDataBuffer().toString('utf8'), filename = /filename="([^"]+)"/.exec(body)?.[1]
      assert.ok(filename); uploads.push(filename)
      const document = { id: 'uploaded-' + uploads.length, filename, state: 'READY', chunks: 1, builtin: false, parseMode: 'multimodal_sidecar', pageCount: 1, text: '离线解析夹具：收入 98.5%。' }
      documents.push(document)
      return route.fulfill({ json: document })
    }
    if (name === '/api/ai/knowledge') return route.fulfill({ json: documents.map(({ text, ...document }) => document) })
    if (/^\/api\/ai\/knowledge\/[^/]+\/assets\/[^/]+$/.test(name)) {
      assetRequests.push(name)
      assert.ok(hits.some(hit => name === `/api/ai/knowledge/${hit.documentId}/assets/${hit.previewAssetId}`))
      return route.fulfill({ contentType: 'image/png', headers: { 'X-Content-Type-Options': 'nosniff', 'Cache-Control': 'no-store' }, body: png })
    }
    if (name.startsWith('/api/ai/knowledge/')) {
      const document = documents.find(item => item.id === decodeURIComponent(name.slice('/api/ai/knowledge/'.length)))
      if (document) return route.fulfill({ json: document })
    }
    if (name === '/api/ai/rag/search') {
      const modality = url.searchParams.get('modality'), mode = url.searchParams.get('mode'), query = url.searchParams.get('query')
      searches.push({ modality, mode, query })
      assert.ok(['all', 'text', 'table', 'figure', 'ocr_page'].includes(modality))
      assert.equal(mode, 'hybrid_rrf_rerank')
      if (query === '兼容旧接口') return route.fulfill({ json: [{ source: documents[0].filename, content: '旧接口正文', score: 0.5 }] })
      return route.fulfill({ json: hits.filter(hit => modality === 'all' || hit.modality === modality).map(hit => ({ ...hit, retrievalMode: mode })) })
    }
    unknown.push(method + ' ' + name)
    return route.fulfill({ status: 404, json: { message: '未登记的离线接口' } })
  }
  const file = name.startsWith('/assets/') ? path.join(dist, name.slice(1)) : path.join(dist, 'index.html')
  return route.fulfill({ body: await readFile(file), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml' })[path.extname(file)] || 'application/octet-stream' })
})
async function search(query = '财报数据表与系统架构图') {
  await page.getByLabel('输入一个问题').fill(query)
  const response = page.waitForResponse(reply => reply.url().includes('/api/ai/rag/search?'))
  await page.getByRole('button', { name: '检索知识库', exact: true }).click()
  await response
  await page.getByText(/返回 \d+ 条/).waitFor()
}
async function assertNoOverflow(width) {
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), `${width}px page overflow`)
  for (const box of await page.locator('.knowledge-page input, .knowledge-page select, .knowledge-page .result, dialog[open], dialog[open] img').evaluateAll(nodes => nodes.map(node => { const rect = node.getBoundingClientRect(); return { left: rect.left, right: rect.right } }))) {
    assert.ok(box.left >= -1 && box.right <= width + 1, `${width}px control or dialog overflow`)
  }
}
async function preview(width, useEscape) {
  await page.setViewportSize({ width, height: width === 390 ? 844 : 1000 })
  const opener = page.getByTestId('asset-preview-button').first(), dialog = page.getByTestId('asset-preview-dialog')
  await opener.click()
  await dialog.waitFor({ state: 'visible' })
  await dialog.locator('img').waitFor()
  await page.waitForFunction(() => { const image = document.querySelector('dialog img'); return image?.complete && image.naturalWidth === 1600 })
  assert.match(await dialog.getAttribute('aria-labelledby'), /asset-preview-title/)
  assert.match(await dialog.locator('img').getAttribute('alt'), /年度财报/)
  assert.ok(await page.getByRole('button', { name: '关闭原图预览' }).evaluate(node => node === document.activeElement))
  await page.keyboard.press('Tab')
  await page.keyboard.press('Tab')
  assert.ok(await page.evaluate(() => document.activeElement.closest('dialog') !== null), 'keyboard focus stays in modal')
  await assertNoOverflow(width)
  assert.ok(await dialog.evaluate(node => { const box = node.getBoundingClientRect(); return box.top >= 0 && box.bottom <= innerHeight + 1 }), 'modal stays within viewport height')
  await page.screenshot({ path: path.join(out, `preview-${width}.png`) })
  if (useEscape) await page.keyboard.press('Escape')
  else await page.getByRole('button', { name: '关闭原图预览' }).click()
  await dialog.waitFor({ state: 'hidden' })
  assert.ok(await opener.evaluate(node => node === document.activeElement), 'focus returns to preview opener')
  await assertNoOverflow(width)
}
try {
  await page.goto(origin + '/knowledge')
  await page.getByRole('button', { name: /财报与架构说明.pdf/ }).waitFor()
  assert.equal(await page.locator('input[type=file]').getAttribute('accept'), '.md,.txt,.pdf,.png,.jpg,.jpeg')
  assert.match(await page.locator('.knowledge-page').innerText(), /单文件不超过 1 MB/)
  const input = page.locator('input[type=file]')
  await input.setInputFiles({ name: 'oversize.png', mimeType: 'image/png', buffer: Buffer.alloc(1024 * 1024 + 1) })
  await page.getByRole('button', { name: '上传并建立索引' }).click()
  await page.getByRole('alert').filter({ hasText: '文件不能超过 1 MB' }).waitFor()
  assert.equal(uploads.length, 0)
  for (const upload of [{ name: 'new-table.png', mimeType: 'image/png', buffer: png }, { name: 'scan.pdf', mimeType: 'application/pdf', buffer: Buffer.from('%PDF-1.4\nOffline upload fixture; parser contracts are tested separately.\n%%EOF') }]) {
    await input.setInputFiles(upload)
    await page.getByRole('button', { name: '上传并建立索引' }).click()
    await page.getByTestId('source-preview').getByRole('heading', { name: upload.name, exact: true }).waitFor()
    await page.waitForFunction(() => !document.querySelector('input[type=file]').disabled)
    assert.equal(await input.inputValue(), '')
  }
  assert.deepEqual(uploads, ['new-table.png', 'scan.pdf'])
  checks.push('image/PDF upload, CSRF header, upload reset, >1 MB rejected without request')
  assert.equal(await page.getByTestId('modality-select').inputValue(), 'all')
  await search()
  assert.deepEqual(await page.getByTestId('result-modality').allTextContents(), ['正文', '表格', '图表', '扫描页'])
  assert.deepEqual(await page.getByTestId('result-page').allTextContents(), ['第 1 页', '第 3 页', '第 4 页', '第 1 页'])
  assert.equal(await page.getByTestId('asset-preview-button').count(), 3)
  checks.push('all four modality badges, page numbers, captions and optional preview controls')
  for (const [filter, label] of [['text', '正文'], ['table', '表格'], ['figure', '图表'], ['ocr_page', '扫描页']]) {
    await page.getByLabel('资料模态').selectOption(filter)
    assert.equal(await page.locator('.knowledge-page .result').count(), 0)
    await search()
    assert.equal(searches.at(-1).modality, filter)
    assert.deepEqual(await page.getByTestId('result-modality').allTextContents(), [label])
  }
  checks.push('each modality filter reaches search API; old results clear on filter change')
  await page.getByLabel('资料模态').selectOption('table')
  await search()
  await preview(1440, true)
  await preview(390, false)
  const objectUrls = await page.evaluate(() => window.previewObjectUrls)
  assert.equal(objectUrls.created.length, 2)
  assert.deepEqual(objectUrls.revoked, objectUrls.created)
  assert.equal(assetRequests.length, 2)
  checks.push('authenticated asset API; decoded large PNG; native modal focus containment; Esc and close button; focus restoration; object URLs revoked')
  checks.push('1440px and 390px zero page/control/image/dialog overflow')
  await page.getByLabel('资料模态').selectOption('all')
  await search('兼容旧接口')
  assert.equal(await page.getByTestId('result-modality').innerText(), '正文')
  assert.equal(await page.getByTestId('result-page').count(), 0)
  assert.equal(await page.getByTestId('asset-preview-button').count(), 0)
  checks.push('legacy search response remains usable with text fallback and no broken preview')
  assert.deepEqual(errors, []); assert.deepEqual(unknown, []); assert.deepEqual(external, [])
  checks.push('zero console/page errors, zero unknown requests, zero external/paid API requests')
  passed = true
} catch (error) {
  await writeFile(path.join(out, 'failure.json'), JSON.stringify({ error: String(error), body: await page.locator('body').innerText() }, null, 2))
  await page.screenshot({ path: path.join(out, 'failure.png'), fullPage: true })
  throw error
} finally {
  await writeFile(path.join(out, 'report.json'), JSON.stringify({ passed, checks, errors, unknown, external, uploads, searches, assetRequests, paidApiRequests: 0, scope: 'Offline intercepted UI fixtures; upload parser behavior and OCR/model accuracy are not asserted here.' }, null, 2))
  await browser.close()
}
console.log(JSON.stringify({ passed, checks, paidApiRequests: 0 }, null, 2))
