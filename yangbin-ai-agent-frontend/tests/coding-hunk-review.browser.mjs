import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import fs from 'node:fs/promises'
import path from 'node:path'
import { chromium } from 'playwright'
import { parseUnifiedDiffHunks } from '../../coding-agent/src/hunk-diff.mjs'

// Exercise the built application. All browser network requests terminate in this fixture.
const dist = path.resolve(import.meta.dirname, '../dist')
const out = path.resolve(import.meta.dirname, '../../target/v100-iter04-browser')
await fs.mkdir(out, { recursive: true })
const origin = 'http://127.0.0.1:19064'
const project = { id: 'review', name: '编程工作台', source: 'server' }
const turn = { id: 'turn', prompt: '请修复空标题的显示，并清理旧的调试输出。', workPurpose: 'PROPOSE_PATCH', status: 'SUCCEEDED' }
const session = { id: 'session', projectId: project.id, title: '标题显示修复', status: 'SUCCEEDED', revision: 1, turns: [turn], events: [] }
const candidate = [
  { path: 'src/title.js', before: 'return title\n', after: 'return title || "未命名"\n' },
  { path: 'src/log.js', before: 'console.debug(title)\n', after: '' }
]
const first = '--- a/src/title.js\n+++ b/src/title.js\n@@ -1 +1 @@\n-return title\n+return title || "未命名"\n'
const second = '--- a/src/log.js\n+++ b/src/log.js\n@@ -1 +0,0 @@\n-console.debug(title)\n'
const hunks = parseUnifiedDiffHunks(first + second)
const errors = [], unexpected = [], previews = [], views = []
const browser = await chromium.launch({ executablePath: 'C:/Program Files/Google/Chrome/Application/chrome.exe', headless: true,
  args: ['--disable-background-networking','--disable-component-update','--no-first-run'] })
try {
  for (const width of [1440,390]) {
    const page = await browser.newPage({ viewport: { width, height: width === 390 ? 844 : 1000 }, permissions: ['clipboard-read','clipboard-write'] })
    page.setDefaultTimeout(8000)
    page.on('pageerror', e => errors.push(['page',e.message]))
    page.on('console', e => { if (e.type() === 'error') errors.push(['console',e.text()]) })
    await page.route('**/*', async route => {
      const req = route.request(), url = new URL(req.url()), name = url.pathname
      if (url.origin !== origin) { unexpected.push(url.origin); return route.abort() }
      if (!name.startsWith('/api/')) {
        const file = name.startsWith('/assets/') ? name.slice(1) : 'index.html'
        return route.fulfill({ body: await fs.readFile(path.join(dist,file)), contentType: ({ '.html':'text/html','.js':'text/javascript','.css':'text/css','.svg':'image/svg+xml' })[path.extname(file)] || 'application/octet-stream' })
      }
      let data
      if (name === '/api/auth/me') data = { user: { id:'fixture-owner', username:'离线验证', role:'admin', csrf:'fixture' } }
      else if (name === '/api/ai/models') data = { profiles:[], providers:[], systemEnabled:true, defaultModelId:'system' }
      else if (name === '/api/ai/coding/capabilities') data = { available:true, shellEnabled:false }
      else if (name === '/api/ai/capabilities') data = {}
      else if (name === '/api/ai/coding/projects') data = [project]
      else if (name === '/api/ai/coding/sessions') data = [session]
      else if (name === '/api/ai/coding/sessions/session') data = session
      else if (name.endsWith('/recovery')) data = { required:false, operations:[] }
      else if (name.endsWith('/events')) return route.fulfill({ contentType:'text/event-stream', body:': fixture\n\n' })
      else if (name.endsWith('/candidate')) data = candidate
      else if (req.method() === 'GET' && /\/(applications|recent|recent-reports)$/.test(name)) data = []
      else if (req.method() === 'POST' && name.startsWith('/api/ai/coding/projects/review/hunks/')) {
        const body = req.postDataJSON()
        if (body.sessionId !== session.id || body.turnId !== turn.id) unexpected.push('candidate identity')
        if (name.endsWith('/parse')) data = { hunks }
        else if (name.endsWith('/preview')) {
          previews.push(body)
          data = { patch:first, sha256:createHash('sha256').update(first).digest('hex'), selectedCount:1, skippedCount:1, conflict:false, effect:'NO_EFFECT' }
        }
      }
      if (data === undefined) { unexpected.push(req.method()+' '+name); return route.fulfill({status:404,json:{}}) }
      return route.fulfill({json:data})
    })
    await page.goto(origin+'/coding?session='+session.id)
    const card = page.getByTestId('hunk-review'), boxes = card.getByRole('checkbox')
    await card.locator('summary').click()
    await card.getByText('已选 2 / 2 块').waitFor()
    assert.equal(await boxes.count(),2)
    assert.equal(await card.locator('pre .plus').count(),1)
    assert.equal(await card.locator('pre .minus').count(),2)
    await card.getByText('仅删除').waitFor()
    await boxes.last().uncheck()
    await card.getByText('已选 1 / 2 块').waitFor()
    await card.evaluate(el => el.scrollIntoView({block:'center',behavior:'instant'}))
    await page.screenshot({path:path.join(out,`${width}-selection.png`)})
    await card.getByText('生成精选补丁预览').click()
    const patch = card.getByTestId('hunk-patch')
    assert.equal(await patch.textContent(),first)
    assert.deepEqual(previews.at(-1),{sessionId:session.id,turnId:turn.id,acceptedHunkIds:[hunks[0].hunkId]})
    await card.getByText('拷贝精选补丁').click()
    await card.getByText('已拷贝').waitFor()
    assert.equal((await page.evaluate(()=>navigator.clipboard.readText())).replaceAll('\r\n','\n'),first)
    await card.evaluate(el => el.scrollIntoView({block:'center',behavior:'instant'}))
    if (width === 390) await card.evaluate(el => el.closest('.coding-conversation').scrollBy({top:-20,behavior:'instant'}))
    const overflow = await card.evaluate(el => Math.max(document.documentElement.scrollWidth - innerWidth,
      ...[el,...el.querySelectorAll('pre,section,.actions,.blocks')].map(e=>e.scrollWidth-e.clientWidth),
      Math.ceil(el.getBoundingClientRect().right-innerWidth)))
    assert.equal(overflow,0)
    await page.screenshot({path:path.join(out,`${width}.png`)})
    views.push({width,overflow,copy:true,selection:'1/2'})
    await boxes.last().check()
    await card.getByText('已选 2 / 2 块').waitFor()
    assert.equal(await patch.count(),0)
    assert.ok(await card.getByText('拷贝精选补丁').isDisabled())
    await page.close()
  }
  assert.deepEqual(errors,[]); assert.deepEqual(unexpected,[]); assert.equal(previews.length,2)
  const report = {status:'PASS',chrome:browser.version(),views,previewCalls:previews.length,errors,unexpected,api:'intercepted local fixtures'}
  await fs.writeFile(path.join(out,'report.json'),JSON.stringify(report,null,2))
  console.log(report)
} catch (error) {
  console.error({errors,unexpected})
  throw error
} finally { await browser.close() }
