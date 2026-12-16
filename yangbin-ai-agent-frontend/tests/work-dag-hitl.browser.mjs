import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

const frontend = fileURLToPath(new URL('../', import.meta.url))
const out = path.resolve(frontend, '../target/v100-iter13-browser')
await fs.mkdir(out, { recursive: true })
const catalog = JSON.parse(await fs.readFile(path.resolve(frontend, '../src/main/resources/work/catalog.json'), 'utf8'))
const origin = 'http://127.0.0.1:18213'
const base = '/api/ai/work/dag/runs'
const chrome = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
const types = { '.html':'text/html', '.js':'text/javascript', '.css':'text/css', '.svg':'image/svg+xml', '.png':'image/png', '.woff2':'font/woff2' }
const browser = await chromium.launch({ executablePath:chrome, headless:true, args:['--disable-background-networking','--disable-component-update','--no-first-run'] })
const report = { browser:browser.version(), fixture:'production dist + local intercepted HTTP/SSE', pageErrors:[], consoleErrors:[], externalRequests:[], overflow:[], unexpected:[], cases:[], passed:false }
try {
  for (const width of [1440,390]) {
    const context = await browser.newContext({ viewport:{width,height:1000}, acceptDownloads:true, serviceWorkers:'block' })
    const page = await context.newPage()
    page.setDefaultTimeout(8000)
    page.on('pageerror', e => report.pageErrors.push(e.message))
    page.on('console', msg => { if (msg.type() === 'error') report.consoleErrors.push(msg.text()) })
    const item = { width, decisions:[], exports:[], screenshots:[] }
    report.cases.push(item)
    const ownerId = 'fixture-owner', user = {id:ownerId, username:'工作台验收', role:'user', csrf:'fixture-csrf'}
    let run
    await context.route('**/*', async route => {
      const request = route.request(), url = new URL(request.url()), p = url.pathname
      if (url.origin !== origin) { report.externalRequests.push(url.origin); return route.abort() }
      const json = value => route.fulfill({ json:value })
      if (p === '/api/auth/me') return json({user})
      if (p === '/api/ai/models') return json({profiles:[],defaultModelId:'system',systemEnabled:true,providers:[]})
      if (p === '/api/ai/work/catalog') return json(catalog)
      if (['/api/ai/coding/recent','/api/ai/work/evidence/recent-reports','/api/ai/assistant/partners/office/conversations','/api/ai/work/runs'].includes(p)) return json([])
      if (p === base && request.method() === 'GET') return json([])
      if (p === base && request.method() === 'POST') {
        const input = request.postDataJSON()
        assert.equal(input.templateId,'code-audit-hitl')
        run = { ...input, runId:crypto.randomUUID(), ownerId, seq:1, status:'AWAITING_HUMAN_REVIEW', pausedNodeId:'analyst', activeNodeCount:0,
          nodes:['planner','analyst','synthesizer'].map((role,i) => ({ id:role,role,dependsOn:i ? [i === 1 ? 'planner':'analyst'] : [],
            status:i < 2 ? 'SUCCEEDED':'PENDING', attempts:i < 2 ? 1:0, output:['拆解完成','暂定结论：需复核边界条件。',null][i] })) }
        return json(run)
      }
      if (p === `/api/ai/work/runs/${run?.runId}/resume`) {
        assert.equal(request.method(),'POST'); assert.equal(request.headers()['x-csrf-token'], user.csrf)
        const input = request.postDataJSON(); item.decisions.push(input)
        run.seq++; run.pausedNodeId = null; run.status = input.approve ? 'RUNNING':'CANCELLED'
        if (input.approve) run.nodes[1].output = input.editedOutput
        else run.nodes[2].status = 'CANCELLED'
        return json(run)
      }
      if (p === `${base}/${run?.runId}/events`) {
        run.seq++; run.status = 'SUCCEEDED'; run.result = '已确认：' + run.nodes[1].output
        Object.assign(run.nodes[2],{output:run.result,status:'SUCCEEDED',attempts:1})
        return route.fulfill({contentType:'text/event-stream', body:`event: dag_state\ndata: ${JSON.stringify({seq:run.seq,run,terminal:true})}\n\nevent: done\ndata: [DONE]\n\n`})
      }
      if (p === `/api/ai/work/runs/${run?.runId}/export`) {
        assert.equal(request.method(),'GET')
        const format = url.searchParams.get('format'); item.exports.push(format)
        return route.fulfill({contentType:'application/octet-stream',body:Buffer.from(format === 'pdf' ? '%PDF-fixture':'PK-fixture')})
      }
      if (p.startsWith('/api/')) { report.unexpected.push(p); return json({}) }
      const file = path.resolve(frontend,'dist',p === '/assistant' ? 'index.html' : p.slice(1))
      assert.ok(file.startsWith(path.resolve(frontend,'dist') + path.sep))
      return route.fulfill({ path:file,contentType:types[path.extname(file)] })
    })
    const card = page.getByTestId('work-dag-card')
    async function capture(phase, section) {
      await section.evaluate(el => el.scrollIntoView({block:'center'}))
      const bad = await page.evaluate(() => [document.documentElement,...document.querySelectorAll('.work-dag,.dag-review,.dag-report-actions,.dag-node')]
        .filter(el => el.scrollWidth > el.clientWidth + 1 || el.getBoundingClientRect().right > innerWidth + 1 || el.getBoundingClientRect().left < -1)
        .map(el => el.className || 'root'))
      if (bad.length) report.overflow.push({ width,phase,bad })
      const name = `${phase}-${width}.png`
      await page.screenshot({path:path.join(out,name),animations:'disabled'}); item.screenshots.push(name)
    }
    await page.goto(origin+'/assistant?mode=work')
    await page.getByTestId('work-dag-entry').click()
    await card.locator('#dag-template').selectOption('code-audit-hitl')
    const submit = async () => {
      await card.getByTestId('dag-prompt').fill('审阅数据导入模块的空值处理与测试覆盖。')
      await card.getByTestId('dag-submit').click()
      await card.getByTestId('dag-review').waitFor()
    }
    await submit()
    const edit = card.locator('#dag-edited-output'), note = card.locator('#dag-decision-note')
    assert.equal(await edit.inputValue(),'暂定结论：需复核边界条件。')
    const editedOutput = '已补充空值处理，保留两项边界测试。', decisionNote = '已核对用例，与本次评审范围一致。'
    await edit.fill(editedOutput); await note.fill(decisionNote)
    await capture('review',card.getByTestId('dag-review'))
    await card.getByRole('button',{name:'采纳修订并继续下游'}).click()
    await card.getByTestId('dag-run-status').getByText('已完成',{exact:true}).waitFor()
    assert.deepEqual(item.decisions,[{nodeId:'analyst',approve:true,editedOutput,decisionNote}])
    assert.equal(await card.getByTestId('dag-review').count(),0)
    await card.locator('summary').click(); await card.getByText('已确认：'+editedOutput,{exact:true}).waitFor()
    await capture('approved',card.getByTestId('dag-report'))
    for (const format of ['docx','pdf']) {
      const [download] = await Promise.all([page.waitForEvent('download'), card.getByTestId(`dag-export-${format}`).click()])
      assert.equal(download.suggestedFilename(),`work-dag-${run.runId}.${format}`)
      assert.equal((await fs.readFile(await download.path())).toString(),format === 'pdf' ? '%PDF-fixture':'PK-fixture')
    }
    assert.deepEqual(item.exports,['docx','pdf'])
    await submit(); assert.equal(await note.inputValue(),'')
    await note.fill('材料不全'); await card.getByRole('button',{name:'终止运行'}).click()
    await card.getByTestId('dag-run-status').getByText('已取消',{exact:true}).waitFor()
    assert.deepEqual(item.decisions[1],{nodeId:'analyst',approve:false,decisionNote:'材料不全'})
    await context.close()
  }
  for (const key of ['pageErrors','consoleErrors','externalRequests','overflow','unexpected']) assert.deepEqual(report[key],[],key)
  report.passed = true
} finally {
  await browser.close()
  await fs.writeFile(path.join(out,'report.json'), JSON.stringify(report,null,2)+'\n')
  console.log(JSON.stringify(report))
}
