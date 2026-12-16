import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Actual production Vue build + real local Chrome. Every request is intercepted;
// backend/model/image responses are fixtures, so this does not claim model quality.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.resolve(process.env.FRONTEND_DIST || path.join(frontend, 'dist'))
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/mm005-frontend-browser'))
await fs.mkdir(out, { recursive: true })
const origin = 'http://127.0.0.1:43877'
const checks = [], errors = [], external = [], unknown = [], uploads = [], turns = [], imageReads = []
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aP1UAAAAASUVORK5CYII=', 'base64')
const profiles = [
  { id: 'vision', name: '视觉模型', model: 'fixture-vision', provider: 'openai', hasKey: true, codingSupported: true, visionSupported: true },
  { id: 'text', name: '纯文本模型', model: 'fixture-text', provider: 'openai', hasKey: true, codingSupported: true, visionSupported: false },
  { id: 'legacy', name: '旧目录模型', model: 'fixture-legacy', provider: 'openai', hasKey: true, codingSupported: true }
]
const project = { id: 'visual-project', name: '视觉修复项目', source: 'server' }
const attachments = new Map()
let session = null, releaseUpload = null, delayUpload = false, systemCatalogVision = true, codingSystemVision
const before = { phase: 'before', target: 'ui/index.html', engine: 'static_dom_audit', passed: false,
  overflowCount: 1, consoleErrorCount: 2, brokenImageCount: 2,
  viewports: [{ width: 1440, overflow: false, overflowPx: 0, consoleErrors: 1, brokenImages: 1 }, { width: 390, overflow: true, overflowPx: 510, consoleErrors: 1, brokenImages: 1 }] }
const after = { phase: 'after', target: 'ui/index.html', engine: 'static_dom_audit', passed: true,
  overflowCount: 0, consoleErrorCount: 0, brokenImageCount: 0,
  viewports: [{ width: 1440, overflow: false, overflowPx: 0, consoleErrors: 0, brokenImages: 0 }, { width: 390, overflow: false, overflowPx: 0, consoleErrors: 0, brokenImages: 0 }] }
const summary = { beforeChecks: 1, afterChecks: 1, before, after, overflowDelta: -1, consoleErrorDelta: -2, brokenImageDelta: -2, healed: true }
const browser = await chromium.launch({ headless: true, ...(process.env.CHROME_EXECUTABLE_PATH ? { executablePath: process.env.CHROME_EXECUTABLE_PATH } : {}) })
const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, permissions: ['clipboard-read', 'clipboard-write'], serviceWorkers: 'block' })
const page = await context.newPage()
page.setDefaultTimeout(12000)
page.on('pageerror', error => errors.push(String(error)))
page.on('console', message => { if (message.type() === 'error') errors.push(message.text()) })
await context.route('**/*', async route => {
  const req = route.request(), url = new URL(req.url()), name = url.pathname, method = req.method()
  if (url.origin !== origin) { external.push(req.url()); return route.abort('blockedbyclient') }
  if (name.startsWith('/api/')) {
    let data = {}
    if (name === '/api/auth/me') data = { user: { id: 'visual-owner', username: '视觉验收', role: 'admin', csrf: 'fixture' } }
    else if (name === '/api/ai/models') data = { profiles, allProfiles: profiles, providers: [], connections: [], systemEnabled: true, defaultModelId: 'vision', systemVisionSupported: systemCatalogVision }
    else if (name === '/api/ai/capabilities') data = { tools: [], mcpTools: [], rag: false }
    else if (name === '/api/ai/coding/capabilities') data = { available: true, shellEnabled: false, ...(url.searchParams.get('modelProfileId') === 'system' && typeof codingSystemVision === 'boolean' ? { visionSupported: codingSystemVision } : {}) }
    else if (name === '/api/ai/coding/projects') data = [project]
    // Wave 4 added EventSource; this legacy fixture deliberately exercises its
    // supported cursor-poll fallback with a correctly typed, completed stream.
    else if (/^\/api\/ai\/coding\/projects\/visual-project\/turns\/[^/]+\/events$/.test(name)) return route.fulfill({ contentType: 'text/event-stream', body: ': legacy visual fixture uses cursor polling\n\n' })
    else if (['/api/ai/coding/recent', '/api/ai/work/evidence/recent-reports'].includes(name)) data = []
    else if (name === '/api/ai/coding/images' && method === 'POST') {
      const raw = req.postDataBuffer().toString('latin1')
      assert.match(raw, /name="file"/)
      const filename = /filename="([^"]+)"/.exec(raw)?.[1] || 'clipboard.png'
      const mime = /Content-Type: ([^\r\n]+)/i.exec(raw)?.[1]
      uploads.push({ filename, mime })
      if (delayUpload) await new Promise(resolve => { releaseUpload = resolve })
      data = { id: crypto.randomUUID(), name: filename, mime, width: 1, height: 1, estimatedVisionTokens: 85, createdAt: new Date().toISOString() }
      attachments.set(data.id, data)
    } else if (/^\/api\/ai\/coding\/images\/[^/]+\/content$/.test(name)) {
      const id = name.split('/').at(-2)
      assert.ok(attachments.has(id), 'only uploaded owner image references requested')
      imageReads.push(id)
      return route.fulfill({ body: png, contentType: 'image/png', headers: { 'X-Content-Type-Options': 'nosniff', 'Cache-Control': 'no-store' } })
    } else if (name === '/api/ai/coding/sessions' && method === 'POST') {
      const body = req.postDataJSON()
      session = { id: 'visual-session', projectId: project.id, title: body.title, approvalMode: body.approvalMode, status: 'IDLE', revision: 0, turns: [], events: [] }
      data = session
    } else if (name === '/api/ai/coding/sessions') data = session ? [session] : []
    else if (name === '/api/ai/coding/sessions/visual-session/turns') {
      const body = req.postDataJSON(); turns.push(body)
      session.status = 'RUNNING'; session.revision++
      session.turns.push({ id: body.requestId, prompt: body.prompt, status: 'RUNNING', modelProfileId: body.modelProfileId,
        images: (body.imageIds || []).map(id => ({ ...attachments.get(id), mode: body.modelProfileId === 'vision' ? 'native_vision' : 'preview_only' })) })
      session.events.push({ type: 'visual_check', turnId: body.requestId, seq: session.events.length + 1, ...before })
      data = session
    } else if (name === '/api/ai/coding/sessions/visual-session/events') {
      const afterSeq = Number(url.searchParams.get('after') || 0)
      data = { state: { ...session, events: session.events.filter(event => event.seq > afterSeq) }, after: afterSeq, cursor: session.events.at(-1)?.seq || 0 }
    } else if (name === '/api/ai/coding/sessions/visual-session') data = session
    else { unknown.push(method + ' ' + name); data = {} }
    return route.fulfill({ json: data })
  }
  let file = path.join(dist, name)
  try { if (!(await fs.stat(file)).isFile()) throw Error() } catch { file = path.join(dist, 'index.html') }
  return route.fulfill({ body: await fs.readFile(file), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml' })[path.extname(file)] || 'application/octet-stream' })
})
const check = (name, value = true) => { assert.ok(value, name); checks.push(name); console.log('CHECK ' + name) }
const input = () => page.getByTestId('coding-image-input')
const prompt = () => page.getByTestId('coding-prompt')
const chips = () => page.locator('.coding-image-chips>span')
const file = (name = 'error.png', size = 0, mimeType = 'image/png') => ({ name, mimeType, buffer: size ? Buffer.alloc(size) : png })
async function waitChips(count) { await page.waitForFunction(count => document.querySelectorAll('.coding-image-chips>span').length === count, count) }
async function selectModel(id) { await page.getByTestId('model-picker').click(); await page.getByTestId('model-option-' + id).click() }
async function layout(width, label, card = false) {
  await page.setViewportSize({ width, height: width === 390 ? 844 : 1000 })
  if (width === 390) await page.waitForFunction(() => document.querySelector('#studio-sidebar')?.getBoundingClientRect().right <= 0)
  check(`${label}-${width}-page-no-overflow`, await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
  for (const selector of ['[data-testid="coding-composer"]', '.coding-image-chips', ...(card ? ['[data-testid="coding-visual-check"]', '[data-testid="visual-before"]', '[data-testid="visual-after"]'] : [])]) {
    const item = page.locator(selector)
    if (await item.count()) check(`${label}-${width}-${selector}-bounds`, await item.first().evaluate(el => { const r = el.getBoundingClientRect(); return r.left >= 0 && r.right <= innerWidth && el.scrollWidth <= el.clientWidth + 1 }))
  }
  if (card) await page.getByTestId('coding-visual-check').scrollIntoViewIfNeeded()
  await page.screenshot({ path: path.join(out, `${label}-${width}.png`), fullPage: true })
}
try {
  await page.goto(origin + '/coding')
  await page.getByTestId('coding-image-upload').waitFor()
  await page.waitForFunction(() => !document.querySelector('[data-testid="model-picker"]').disabled)
  check('legacy-session-without-visual-fields-renders', await page.getByTestId('coding-visual-check').count() === 0)
  await input().setInputFiles(file('error.png')); await waitChips(1)
  check('multipart-screenshot-upload', uploads.length === 1 && uploads[0].mime === 'image/png')
  check('vision-model-hint', (await page.getByTestId('vision-attachment-hint').innerText()).includes('支持视觉理解'))
  await selectModel('text')
  check('text-model-ocr-preview-hint', (await page.getByTestId('vision-attachment-hint').innerText()).includes('OCR 降级或仅预览'))
  await selectModel('legacy')
  check('missing-vision-capability-is-not-assumed', (await page.getByTestId('vision-attachment-hint').innerText()).includes('不支持视觉'))
  await selectModel('system')
  check('system-model-explicit-vision-hint', (await page.getByTestId('vision-attachment-hint').innerText()).includes('支持视觉理解'))
  await selectModel('vision')
  // Exercise a real OS/browser clipboard image using the requested Ctrl+V path.
  await page.evaluate(async () => {
    const canvas = document.createElement('canvas'); canvas.width = 4; canvas.height = 4
    canvas.getContext('2d').fillRect(0, 0, 4, 4)
    const blob = await new Promise(resolve => canvas.toBlob(resolve, 'image/png'))
    await navigator.clipboard.write([new ClipboardItem({ 'image/png': blob })])
  })
  await prompt().focus(); await page.keyboard.press('Control+V'); await waitChips(2)
  check('real-ctrl-v-uploads-screenshot', uploads.length === 2)
  await input().setInputFiles(file('third.jpg', 0, 'image/jpeg')); await waitChips(3)
  check('jpeg-and-three-images-supported', uploads.length === 3 && await page.getByTestId('coding-image-upload').isDisabled())
  await input().setInputFiles(file('fourth.png'))
  await page.getByTestId('coding-image-error').filter({ hasText: '最多附加 3' }).waitFor()
  check('fourth-image-rejected-before-network', uploads.length === 3)
  for (const width of [1440, 390]) await layout(width, 'attachments')
  while (await chips().count()) await chips().first().getByRole('button').click()
  await input().setInputFiles(file('large.png', 1024 * 1024 + 1))
  await page.getByTestId('coding-image-error').filter({ hasText: '1 MB' }).waitFor()
  check('over-1mb-rejected-before-network', uploads.length === 3)
  await input().setInputFiles(file('wrong.gif', 64, 'image/gif'))
  await page.getByTestId('coding-image-error').filter({ hasText: 'PNG / JPG' }).waitFor()
  check('unsupported-mime-rejected-before-network', uploads.length === 3)
  await input().setInputFiles(file('exact-budget.png', 1024 * 1024)); await waitChips(1)
  check('exact-1mb-budget-accepted', uploads.length === 4)
  await chips().first().getByRole('button').click()
  delayUpload = true
  await input().setInputFiles(file('pending.png'))
  await page.getByText('正在上传截图…', { exact: true }).waitFor()
  await prompt().fill('请根据截图检查 ui/index.html，修前检查、修复后再检查。')
  check('upload-in-flight-blocks-send', await page.getByTestId('coding-send').isDisabled())
  assert.ok(releaseUpload); releaseUpload(); delayUpload = false; await waitChips(1)
  await page.getByTestId('coding-send').click()
  await page.getByTestId('visual-before').waitFor(); await waitChips(0)
  check('turn-submits-only-image-identifiers', turns.length === 1 && turns[0].imageIds.length === 1 && !('images' in turns[0]))
  check('persisted-turn-image-preview', await page.locator('.coding-turn-images img').count() === 1)
  check('before-only-remains-pending', await page.getByTestId('coding-visual-status').innerText() === '待修复')
  check('static-engine-is-not-render-claim', (await page.getByTestId('visual-before').innerText()).includes('静态审计（未渲染）'))
  check('static-error-label-and-viewport-sums', (await page.getByTestId('visual-before').innerText()).includes('脚本语法错误') && (await page.getByTestId('visual-before').locator('dd').allTextContents()).join(',') === '1,2,2')
  check('before-failures-and-mobile-viewport-visible', (await page.getByTestId('visual-before').innerText()).includes('390px') && (await page.getByTestId('visual-before').innerText()).includes('510px'))
  session.events.push({ type: 'visual_check', turnId: turns[0].requestId, seq: session.events.length + 1, ...after })
  session.status = 'SUCCEEDED'; session.turns[0].status = 'SUCCEEDED'; session.revision++
  await page.getByTestId('coding-visual-status').filter({ hasText: '已自愈通过' }).waitFor()
  check('live-events-before-after-self-healed', (await page.getByTestId('visual-after').innerText()).includes('此轮检查通过'))
  check('after-all-counts-zero', (await page.getByTestId('visual-after').locator('dd').allTextContents()).every(value => value === '0'))
  for (const width of [1440, 390]) await layout(width, 'healed-events', true)
  session.turns[0].visualSelfHeal = summary; session.events = []
  await page.reload(); await page.getByTestId('coding-visual-status').filter({ hasText: '已自愈通过' }).waitFor()
  check('persisted-summary-survives-event-pagination', await page.getByTestId('visual-before').locator('dd').first().innerText() === '1')
  for (const width of [1440, 390]) await layout(width, 'healed-summary', true)
  delete session.turns[0].visualSelfHeal
  session.events = [{ type: 'visual_check', turnId: turns[0].requestId, seq: 1, ...before }, { type: 'visual_check', turnId: turns[0].requestId, seq: 2, ...after, engine: 'browser_dom_audit' }]
  await page.reload(); await page.getByTestId('coding-visual-check').waitFor()
  check('different-engines-not-falsely-healed', await page.getByTestId('coding-visual-status').innerText() === '待修复')
  check('browser-engine-label', (await page.getByTestId('visual-after').innerText()).includes('浏览器实测'))
  session.events = [{ type: 'visual_check', turnId: turns[0].requestId, seq: 1, ...before }, { type: 'visual_check', turnId: turns[0].requestId, seq: 2, ...after }, { type: 'visual_check', turnId: turns[0].requestId, seq: 3, ...before }]
  await page.reload(); await page.getByTestId('visual-after').filter({ hasText: '等待修后检查' }).waitFor()
  check('new-baseline-clears-stale-after-evidence', await page.getByTestId('coding-visual-status').innerText() === '待修复' && await page.getByTestId('visual-after').locator('dd').count() === 0)
  session.events = []; session.turns[0].images = undefined
  await page.reload(); await prompt().waitFor()
  check('old-turn-with-no-new-fields-compatible', await page.getByTestId('coding-visual-check').count() === 0)
  await page.waitForFunction(() => !document.querySelector('[data-testid="coding-image-upload"]').disabled)
  delayUpload = true
  await input().setInputFiles(file('old-task-delayed.png'))
  await page.getByText('正在上传截图…', { exact: true }).waitFor()
  await page.getByRole('button', { name: '新任务', exact: true }).click()
  await page.waitForURL(url => url.pathname === '/coding' && !url.searchParams.has('session'))
  const completedUpload = page.waitForResponse(response => response.url() === origin + '/api/ai/coding/images')
  releaseUpload(); delayUpload = false; await completedUpload
  await input().setInputFiles(file('new-task.png')); await waitChips(1)
  check('late-upload-cannot-cross-session-boundary', (await chips().innerText()).includes('new-task.png') && !(await chips().innerText()).includes('old-task'))
  systemCatalogVision = false; codingSystemVision = true
  await page.reload(); await page.waitForFunction(() => !document.querySelector('[data-testid="coding-image-upload"]').disabled)
  await input().setInputFiles(file('coding-native.png')); await waitChips(1)
  await selectModel('system')
  await page.getByTestId('vision-attachment-hint').filter({ hasText: '支持视觉理解' }).waitFor()
  check('coding-system-native-capability-overrides-text-catalog', (await page.getByTestId('vision-attachment-hint').innerText()).includes('支持视觉理解'))
  systemCatalogVision = true; codingSystemVision = false
  await page.reload(); await page.waitForFunction(() => !document.querySelector('[data-testid="coding-image-upload"]').disabled)
  await input().setInputFiles(file('coding-text.png')); await waitChips(1)
  await page.getByTestId('vision-attachment-hint').filter({ hasText: '不支持视觉' }).waitFor()
  check('coding-system-text-capability-overrides-vision-catalog', (await page.getByTestId('vision-attachment-hint').innerText()).includes('OCR 降级或仅预览'))
  await selectModel('vision')
  await page.getByTestId('vision-attachment-hint').filter({ hasText: '支持视觉理解' }).waitFor()
  check('stale-system-capability-does-not-leak-to-selected-profile', (await page.getByTestId('vision-attachment-hint').innerText()).includes('支持视觉理解'))
  check('controlled-image-content-endpoint-used', imageReads.length > 0)
  check('zero-console-and-page-errors', errors.length === 0)
  check('zero-external-network-requests', external.length === 0)
  check('zero-unknown-api-requests', unknown.length === 0)
  await fs.writeFile(path.join(out, 'RESULT.json'), JSON.stringify({ status: 'PASSED', checkCount: checks.length, checks, errors, external, unknown, modelCalls: 0, uploadCount: uploads.length, turnCount: turns.length, browserVersion: browser.version(), scope: 'Built Vue UI + real Chrome + actual Ctrl+V; local intercepted backend/image/model fixtures; not live Java or model accuracy' }, null, 2))
  console.log(JSON.stringify({ status: 'PASSED', checks: checks.length, errors: errors.length }))
} catch (error) {
  await fs.writeFile(path.join(out, 'FAILURE.json'), JSON.stringify({ status: 'FAILED', error: String(error), checks, errors, unknown, external, body: await page.locator('body').innerText().catch(String) }, null, 2))
  await page.screenshot({ path: path.join(out, 'failure.png'), fullPage: true }).catch(() => {})
  throw error
} finally { await browser.close() }
