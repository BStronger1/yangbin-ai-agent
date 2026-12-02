import { chromium } from 'playwright'
import fs from 'node:fs/promises'
import path from 'node:path'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'

// Offline UI contracts only: every request is intercepted, no server or model call.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.join(frontend, 'dist')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, 'tmp/vision-multimodal'))
await fs.mkdir(out, { recursive: true })
const origin = 'http://127.0.0.1:43871'
const checks = {}, errors = [], unknown = [], external = [], uploads = [], jobs = []
const conversations = new Map(), resources = []
const stamp = '2026-12-02T00:00:00Z'
const profiles = [
  { id: 'vision-model', name: '视觉模型', model: 'fixture-vision', provider: 'openai', hasKey: true, visionSupported: true },
  { id: 'text-model', name: '文字模型', model: 'fixture-text', provider: 'openai', hasKey: true, visionSupported: false },
  { id: 'legacy-model', name: '旧版模型', model: 'fixture-legacy', provider: 'openai', hasKey: true },
]
const catalog = JSON.parse(await fs.readFile(path.join(frontend, '../src/main/resources/work/catalog.json'), 'utf8'))
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aP1UAAAAASUVORK5CYII=', 'base64')
let nextSummary = 'native_vision', uploadDelay = 0, systemVisionSupported
const browser = await chromium.launch({ headless: true, ...(process.env.CHROME_EXECUTABLE_PATH ? { executablePath: process.env.CHROME_EXECUTABLE_PATH } : {}) })
const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, permissions: ['clipboard-read', 'clipboard-write'], serviceWorkers: 'block' })
const page = await context.newPage()
page.setDefaultTimeout(12000)
page.on('pageerror', error => errors.push(String(error)))
page.on('console', message => { if (message.type() === 'error') errors.push(message.text()) })

await context.route('**/*', async route => {
  const request = route.request(), url = new URL(request.url()), name = url.pathname, method = request.method()
  if (url.origin !== origin) { external.push(request.url()); return route.abort('blockedbyclient') }
  if (name.startsWith('/api/')) {
    let data = {}, status = 200
    if (name === '/api/auth/me') data = { user: { id: 'vision-owner', username: '视觉离线测试', role: 'admin', csrf: 'fixture' } }
    else if (name === '/api/ai/models') data = { profiles, allProfiles: profiles, connections: [], providers: [], defaultModelId: profiles[0].id, systemEnabled: true, systemVisionSupported }
    else if (name === '/api/ai/work/catalog') data = catalog
    else if (name === '/api/ai/work/partners') data = catalog.partners.map(item => item.id)
    else if (name === '/api/ai/work/library') data = { skills: [], partners: catalog.partners.map(item => item.id) }
    else if (['/api/ai/coding/recent', '/api/ai/work/evidence/recent-reports'].includes(name)) data = []
    else if (name === '/api/ai/capabilities') data = { rag: false, mcpTools: [], tools: [] }
    else if (/^\/api\/ai\/(work|assistant)\/partners\//.test(name)) {
      const parts = name.split('/'), family = parts[3], partnerId = parts[5], operation = parts[6], id = parts[7]
      const partner = catalog.partners.find(item => item.id === partnerId), mode = family === 'assistant' ? url.searchParams.get('mode') : 'partner'
      if (!operation) data = { partner, skills: catalog.skills.filter(item => partner.skillIds.includes(item.id)), policy: { enabled: true, mode: 'ALLOW' } }
      else if (operation === 'summon') data = { partners: catalog.partners.map(item => item.id), skills: [] }
      else if (operation === 'profile') data = { version: 0, instructions: '' }
      else if (operation === 'files' && method === 'POST') {
        const body = request.postDataBuffer().toString('latin1')
        const filename = /filename="([^"]+)"/.exec(body)?.[1] || 'clipboard.png'
        const mime = /Content-Type: ([^\r\n]+)/i.exec(body)?.[1] || 'image/png'
        uploads.push({ filename, mime })
        if (uploadDelay) await new Promise(resolve => setTimeout(resolve, uploadDelay))
        data = { id: crypto.randomUUID(), partnerId, name: filename, mime, kind: 'upload', createdAt: stamp }
        resources.push(data)
      } else if (operation === 'resources' && id) return route.fulfill({ contentType: 'image/png', body: png })
      else if (operation === 'resources') data = resources.filter(item => item.partnerId === partnerId)
      else if (operation === 'jobs') {
        const input = request.postDataJSON(); jobs.push({ family, ...input })
        if (family === 'assistant') assert.equal(input.mode, mode)
        const key = `${family}:${mode}:${input.conversationId}`
        const conversation = conversations.get(key) || { id: input.conversationId, partnerId, mode, title: '离线图片理解验收', revision: 0, turns: [], nextBefore: null, createdAt: stamp, updatedAt: stamp }
        const visionSummary = nextSummary === 'legacy' ? undefined : { mode: nextSummary, imageCount: input.attachmentIds.length, resizedCount: 1, estimatedVisionTokens: 255, totalBytes: 4096, maxWidth: 1024, maxHeight: 768, preprocessMs: 12 }
        conversation.turns.push({ id: input.requestId, text: input.text, status: 'SUCCEEDED', answer: '离线模拟回复：请核对图片中的信息。', modelSnapshot: profiles.find(item => item.id === input.modelProfileId), attachments: resources.filter(item => input.attachmentIds.includes(item.id)), artifacts: [], events: [], brief: input.brief, visionSummary, createdAt: stamp })
        conversation.revision++; conversation.total = conversation.turns.length
        conversations.set(key, conversation); data = conversation
      } else if (operation === 'conversations' && !id) data = [...conversations.entries()].filter(([key]) => key.startsWith(`${family}:${mode}:`)).map(([, value]) => value)
      else if (operation === 'conversations') { data = conversations.get(`${family}:${mode}:${id}`); assert.ok(data, `Missing conversation ${name}`) }
      else { unknown.push(method + ' ' + name); status = 404 }
    } else { unknown.push(method + ' ' + name); status = 404 }
    return route.fulfill({ status, json: data })
  }
  let file = path.join(dist, name)
  try { if (!(await fs.stat(file)).isFile()) throw Error() } catch { file = path.join(dist, 'index.html') }
  return route.fulfill({ body: await fs.readFile(file), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png' })[path.extname(file)] || 'application/octet-stream' })
})

const select = () => page.getByTestId('partner-model-select')
const prompt = type => type === 'partner' ? page.getByLabel('发给伙伴的消息') : page.getByTestId('assistant-prompt')
const chips = type => page.locator(type === 'partner' ? '.composer-attachments>span:has(button)' : '.assistant-attachment-chips>span')
const file = (name = 'upload.png', size = 0) => ({ name, mimeType: 'image/png', buffer: size ? Buffer.alloc(size) : png })
async function go(type) {
  await page.goto(origin + (type === 'partner' ? '/partners/office' : '/assistant?mode=' + type))
  await prompt(type).waitFor()
  await page.waitForFunction(() => !document.querySelector('[data-testid="partner-model-select"]').disabled)
}
async function waitChips(type, count) { await page.waitForFunction(({ selector, count }) => document.querySelectorAll(selector).length === count, { selector: type === 'partner' ? '.composer-attachments>span:has(button)' : '.assistant-attachment-chips>span', count }) }
async function pasteImage(type, { name = 'clipboard.png', size = 64, text = '' } = {}) {
  return prompt(type).evaluate((element, value) => {
    const transfer = new DataTransfer()
    transfer.items.add(new File([new Uint8Array(value.size)], value.name, { type: 'image/png' }))
    if (value.text) transfer.setData('text/plain', value.text)
    const event = new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: transfer })
    element.dispatchEvent(event)
    return event.defaultPrevented
  }, { name, size, text })
}
async function clearAttachments(type) { while (await chips(type).count()) await chips(type).first().getByRole('button').click() }
async function send(type, summary) {
  nextSummary = summary
  await page.locator('input[type="file"]').setInputFiles(file(summary + '.png'))
  await waitChips(type, 1)
  await prompt(type).fill('请解读图片：' + summary)
  if (type === 'work') {
    await page.getByTestId('assistant-goal').fill('核对提供的图片')
    await page.getByTestId('assistant-deliverable').fill('图片信息摘要')
    await page.getByTestId('assistant-confirmed').check()
  }
  await page.getByRole('button', { name: '发送消息', exact: true }).click()
  await page.getByText('离线模拟回复：请核对图片中的信息。', { exact: true }).first().waitFor()
  await page.waitForFunction(() => !document.querySelector('[aria-label="发送消息"]').disabled || document.querySelector('textarea').value === '')
  await waitChips(type, 0)
}
async function layout(type, width) {
  await page.setViewportSize({ width, height: width === 390 ? 844 : 1000 })
  if (width === 390) await page.waitForFunction(() => document.querySelector('.studio-sidebar')?.getBoundingClientRect().right <= 0)
  if (type === 'work' && await page.getByLabel('关闭成果面板', { exact: true }).count()) await page.getByLabel('关闭成果面板', { exact: true }).click()
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), `${type} ${width}: page overflow`)
  for (const locator of [prompt(type), select(), page.getByTestId('vision-attachment-hint')]) {
    if (!await locator.count()) continue
    const box = await locator.boundingBox()
    assert.ok(box && box.x >= 0 && box.x + box.width <= width + 1, `${type} ${width}: control overflow`)
  }
  await page.screenshot({ path: path.join(out, `${type}-${width}.png`), animations: 'disabled' })
  checks[`${type}-${width}-no-overflow`] = true
}

try {
  await page.goto(origin + '/settings')
  await page.getByTestId('model-vision-vision-model').waitFor()
  assert.equal(await page.getByTestId('model-vision-text-model').count(), 0)
  assert.equal(await page.getByTestId('model-vision-legacy-model').count(), 0)
  checks.settingsExplicitVisionMetadata = true
  for (const type of ['chat', 'work', 'partner']) {
    await go(type)
    await select().selectOption('vision-model')
    await page.getByTestId('model-vision-badge').waitFor()
    assert.match(await select().locator('option[value="vision-model"]').innerText(), /视觉/)
    await page.locator('input[type="file"]').setInputFiles(file())
    await waitChips(type, 1)
    assert.equal(await page.getByTestId('vision-attachment-hint').innerText(), '已附图片 · 支持视觉理解')
    for (const id of ['text-model', 'legacy-model', 'system']) {
      await select().selectOption(id)
      assert.equal(await page.getByTestId('model-vision-badge').count(), 0)
      assert.equal(await page.getByTestId('vision-attachment-hint').innerText(), '当前模型不支持视觉 · 图片将尝试 OCR 降级或仅预览')
    }
    await select().selectOption('vision-model')
    checks[type + '-upload-model-switch-legacy-catalog'] = true

    // Synthetic image paste exercises File items without requiring OS image support.
    assert.equal(await pasteImage(type, { text: '与图片一起粘贴的文字' }), false)
    await waitChips(type, 2)
    // A native keyboard paste proves ordinary text insertion remains intact.
    await prompt(type).fill('已有文字：')
    await prompt(type).focus()
    await page.evaluate(() => navigator.clipboard.writeText('保留粘贴文字'))
    await page.keyboard.press('Control+End')
    await page.keyboard.press('Control+V')
    await page.waitForFunction(selector => document.querySelector(selector).value === '已有文字：保留粘贴文字', type === 'partner' ? '[aria-label="发给伙伴的消息"]' : '[data-testid="assistant-prompt"]')
    checks[type + '-image-and-native-text-paste'] = true

    // Native clipboard with both image and text must upload once and retain text.
    await page.evaluate(async () => {
      const canvas = document.createElement('canvas'); canvas.width = 2; canvas.height = 2
      const blob = await new Promise(resolve => canvas.toBlob(resolve, 'image/png'))
      await navigator.clipboard.write([new ClipboardItem({ 'image/png': blob, 'text/plain': new Blob(['图文混合'], { type: 'text/plain' }) })])
    })
    await prompt(type).focus()
    await page.keyboard.press('Control+End')
    await page.keyboard.press('Control+V')
    await waitChips(type, 3)
    assert.equal(await prompt(type).inputValue(), '已有文字：保留粘贴文字图文混合')
    assert.equal(uploads.at(-1).mime, 'image/png')
    await chips(type).last().getByRole('button').click()
    checks[type + '-native-image-and-text-clipboard'] = true

    let before = uploads.length
    await pasteImage(type, { size: 1024 * 1024 + 1 })
    await page.getByRole('alert').filter({ hasText: '每个文件最多 1 MB。' }).waitFor()
    assert.equal(uploads.length, before)
    await page.locator('input[type="file"]').setInputFiles(file('too-large.png', 1024 * 1024 + 1))
    assert.equal(uploads.length, before)
    await pasteImage(type, { size: 1024 * 1024, name: 'exact-limit.png' })
    await waitChips(type, 3)
    assert.equal(uploads.length, before + 1)
    before = uploads.length
    await pasteImage(type)
    await page.getByRole('alert').filter({ hasText: /最多.*3/ }).waitFor()
    await page.locator('input[type="file"]').setInputFiles(file('fourth.png'))
    assert.equal(uploads.length, before)
    checks[type + '-upload-and-paste-size-count-limits'] = true

    await layout(type, 1440)
    await layout(type, 390)
    await page.setViewportSize({ width: 1440, height: 1000 })
    await clearAttachments(type)
    uploadDelay = 250; before = uploads.length
    await pasteImage(type, { name: 'first.png' })
    await pasteImage(type, { name: 'concurrent.png' })
    await waitChips(type, 1)
    assert.equal(uploads.length, before + 1)
    uploadDelay = 0
    checks[type + '-concurrent-upload-guard'] = true
    await clearAttachments(type)

    for (const summary of ['native_vision', 'ocr_fallback', 'preview_only', 'legacy']) {
      await select().selectOption(summary === 'native_vision' ? 'vision-model' : 'text-model')
      const previous = await page.getByTestId('vision-summary').count()
      await send(type, summary)
      if (summary === 'legacy') assert.equal(await page.getByTestId('vision-summary').count(), previous)
      else {
        const badge = page.locator(`[data-testid="vision-summary"][data-mode="${summary}"]`)
        await badge.waitFor()
        assert.match(await badge.innerText(), summary === 'native_vision' ? /视觉理解 · 1张图 · ~255 vis-tok\s*估算，非计费用量/ : summary === 'ocr_fallback' ? /OCR 降级 · 1张图/ : /纯文本·仅预览 · 1张图/)
        if (summary !== 'native_vision') assert.doesNotMatch(await badge.innerText(), /vis-tok/)
      }
    }
    checks[type + '-summary-three-modes-and-legacy-turn'] = true
    const count = jobs.length
    await page.reload()
    await page.getByTestId('vision-summary').first().waitFor()
    assert.equal(await page.getByTestId('vision-summary').count(), 3)
    assert.equal(jobs.length, count)
    checks[type + '-summary-refresh-no-resubmit'] = true
    await layout(type, 1440)
    await layout(type, 390)
    await page.setViewportSize({ width: 1440, height: 1000 })
  }
  systemVisionSupported = true
  await go('chat')
  await select().selectOption('system')
  await page.locator('input[type="file"]').setInputFiles(file('system-vision.png'))
  await waitChips('chat', 1)
  await page.getByTestId('model-vision-badge').waitFor()
  assert.equal(await page.getByTestId('vision-attachment-hint').innerText(), '已附图片 · 支持视觉理解')
  checks.systemExplicitVisionCapability = true
  for (const value of [false, undefined]) {
    systemVisionSupported = value
    await page.reload()
    await page.waitForFunction(() => !document.querySelector('[data-testid="partner-model-select"]').disabled)
    assert.equal(await select().inputValue(), 'system')
    assert.equal(await page.getByTestId('model-vision-badge').count(), 0)
    assert.equal(await page.getByTestId('vision-attachment-hint').innerText(), '当前模型不支持视觉 · 图片将尝试 OCR 降级或仅预览')
    checks[value === false ? 'systemFalseVisionCapability' : 'systemMissingVisionCapability'] = true
  }
  await clearAttachments('chat')
  uploadDelay = 500
  const beforeSwitch = uploads.length
  await pasteImage('chat', { name: 'old-chat.png' })
  await page.waitForResponse(response => response.url().includes('/files')).catch(() => {})
  // Start a second upload and switch while it is still pending.
  await clearAttachments('chat')
  await pasteImage('chat', { name: 'pending-chat.png' })
  await page.getByTestId('assistant-mode-work').click()
  await page.waitForFunction(() => !document.querySelector('[data-testid="partner-model-select"]').disabled)
  uploadDelay = 0
  await pasteImage('work', { name: 'new-work.png' })
  await waitChips('work', 1)
  assert.match(await chips('work').innerText(), /new-work\.png/)
  assert.ok(uploads.length >= beforeSwitch + 2)
  checks.modeSwitchRestoresUploadState = true
  assert.deepEqual(errors, [])
  assert.deepEqual(unknown, [])
  assert.deepEqual(external, [])
  checks.noConsoleErrorsAndNoExternalRequests = true
} catch (error) {
  await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ error: String(error), url: page.url(), body: await page.locator('body').innerText() }, null, 2))
  await page.screenshot({ path: path.join(out, 'failure.png'), fullPage: true })
  throw error
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ checks, errors, unknown, external, uploads: uploads.length, mockJobs: jobs.length, paidModelRequests: 0, scope: 'Offline browser fixtures; no real model accuracy or backend inference assertion.' }, null, 2))
  await browser.close()
}
console.log(JSON.stringify({ checks, count: Object.keys(checks).length }))
