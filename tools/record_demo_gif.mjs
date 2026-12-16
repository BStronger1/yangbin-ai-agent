/**
 * Verifies the static zero-API `github-resume/yangbin-demo` bundle in Real Chrome
 * across 1440px and 390px viewports AND captures crisp frames to encode `docs/images/demo-walkthrough.gif`.
 */
import http from 'node:http'
import fs from 'node:fs/promises'
import path from 'node:path'
import assert from 'node:assert/strict'
import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import { createRequire } from 'node:module'

const execFileAsync = promisify(execFile)
const require = createRequire(import.meta.url)
const { chromium } = require('playwright')

const repoRoot = path.resolve(import.meta.dirname, '..')
const githubResumeDemo = path.resolve(repoRoot, '..', '..', 'github-resume', 'yangbin-demo')
const framesDir = path.join(repoRoot, 'target', 'v110-gif-frames')
const outDir = path.join(repoRoot, 'target', 'v110-standalone-demo')
const gifRepoOut = path.join(repoRoot, 'docs', 'images', 'demo-walkthrough.gif')
const gifPagesOut = path.resolve(repoRoot, '..', '..', 'github-resume', 'images', 'yangbin-ai-agent', 'demo-walkthrough.gif')

await fs.mkdir(framesDir, { recursive: true })
await fs.mkdir(outDir, { recursive: true })

const mime = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.ico': 'image/x-icon',
  '.png': 'image/png',
}

const server = http.createServer(async (req, res) => {
  try {
    const u = new URL(req.url, 'http://127.0.0.1')
    let rel = u.pathname
    if (rel.startsWith('/yangbin-demo')) rel = rel.slice('/yangbin-demo'.length)
    if (!rel || rel === '/' || rel.endsWith('/')) rel = rel.replace(/\/+$/, '') + '/index.html'
    if (!rel.startsWith('/')) rel = '/' + rel
    const target = path.resolve(githubResumeDemo, '.' + rel)
    if (!target.startsWith(githubResumeDemo)) { res.statusCode = 403; return res.end('forbidden') }
    const data = await fs.readFile(target)
    res.setHeader('Content-Type', mime[path.extname(target)] || 'application/octet-stream')
    res.end(data)
  } catch {
    res.statusCode = 404
    res.end('not found')
  }
})

await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
const port = server.address().port
const origin = `http://127.0.0.1:${port}`

const executablePath = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
await fs.access(executablePath)
const browser = await chromium.launch({
  executablePath,
  headless: true,
  args: ['--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run'],
})

const pageErrors = []
const consoleErrors = []
const apiCalls = []
const failedAssets = []

try {
  // 1. Multi-viewport functional audit of standalone bundle (1440px + 390px)
  for (const width of [1440, 390]) {
    const ctx = await browser.newContext({ viewport: { width, height: width === 390 ? 844 : 920 } })
    const page = await ctx.newPage()
    page.on('pageerror', e => pageErrors.push(`${width}:${e}`))
    page.on('console', m => { if (m.type() === 'error') consoleErrors.push(`${width}:${m.text()}`) })
    page.on('request', req => {
      const p = new URL(req.url()).pathname
      if (p.startsWith('/api/')) apiCalls.push(`${width}:${req.method()} ${p}`)
    })
    page.on('response', res => {
      if (res.status() >= 400 && new URL(res.url()).origin === origin) failedAssets.push(`${width}:${res.status()} ${res.url()}`)
    })

    await page.goto(`${origin}/yangbin-demo/`)
    await page.getByText('免登录交互演示模式').waitFor()
    await page.getByTestId('v110-highlights').waitFor()

    const navButtons = page.getByRole('navigation', { name: '演示场景' }).getByRole('button')
    assert.equal(await navButtons.count(), 3)
    for (let i = 0; i < 3; i++) {
      await navButtons.nth(i).click()
      assert.equal(await navButtons.nth(i).getAttribute('aria-pressed'), 'true')
    }

    const tabs = page.getByTestId('v110-highlights').getByRole('tab')
    assert.equal(await tabs.count(), 3)
    await tabs.nth(1).click()
    assert.equal(await tabs.nth(1).getAttribute('aria-selected'), 'true')
    await navButtons.nth(0).click()

    await page.getByRole('button', { name: '打开 Inspector' }).click()
    await page.getByRole('dialog', { name: 'Workspace Inspector' }).waitFor()
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false, `${width} overflow`)
    await page.screenshot({ path: path.join(outDir, `${width}-standalone.png`) })
    await ctx.close()
  }

  // 2. Record 10 crisp walkthrough frames at 960x580 (hold frames duplicated in ffmpeg)
  const gifCtx = await browser.newContext({ viewport: { width: 960, height: 580 }, deviceScaleFactor: 1 })
  const page = await gifCtx.newPage()
  await page.goto(`${origin}/yangbin-demo/`)
  await page.getByText('免登录交互回放').or(page.getByText('Agent 运行回放')).waitFor()

  const snap = async idx => {
    const file = path.join(framesDir, `frame-${String(idx).padStart(2, '0')}.png`)
    await page.screenshot({ path: file })
    return file
  }

  let frame = 1
  const nav = page.getByRole('navigation', { name: '演示场景' }).getByRole('button')
  const hlTabs = page.getByTestId('v110-highlights').getByRole('tab')

  // Scene 1: Cascade & Best-of-K repair + hold
  await snap(frame++); await snap(frame++)
  // Scene 1 Inspector drawer open
  await page.getByRole('button', { name: '打开 Inspector' }).click()
  await page.getByRole('dialog', { name: 'Workspace Inspector' }).waitFor()
  await snap(frame++); await snap(frame++)
  await page.keyboard.press('Escape')
  // Scene 2: HMMEM & Claim Grounding
  await nav.nth(1).click()
  await snap(frame++); await snap(frame++)
  // Scene 3: Security Firewall & Trace -> Eval
  await nav.nth(2).click()
  await snap(frame++); await snap(frame++)
  // Scroll gently to v1.1.0 Feature Matrix and step through tabs
  await page.getByTestId('v110-highlights').scrollIntoViewIfNeeded()
  await hlTabs.nth(0).click(); await snap(frame++)
  await hlTabs.nth(1).click(); await snap(frame++)
  await hlTabs.nth(2).click(); await snap(frame++); await snap(frame++)

  await gifCtx.close()
} finally {
  await browser.close()
  server.close()
}

assert.deepEqual(pageErrors, [], `pageErrors: ${pageErrors}`)
assert.deepEqual(consoleErrors, [], `consoleErrors: ${consoleErrors}`)
assert.deepEqual(apiCalls, [], `apiCalls: ${apiCalls}`)
assert.deepEqual(failedAssets, [], `failedAssets: ${failedAssets}`)

// Encode clean palette-quantized animated GIF with Pillow (1100ms per frame, loop forever, <= 2.5MB)
const pyScript = [
  'import glob, pathlib',
  'from PIL import Image',
  `files = sorted(glob.glob(r"${framesDir.replace(/\\/g, '\\\\')}\\frame-*.png"))`,
  'assert len(files) >= 6, files',
  'frames = [Image.open(f).convert("RGB").quantize(colors=128, method=Image.Quantize.MEDIANCUT) for f in files]',
  `out = pathlib.Path(r"${gifRepoOut.replace(/\\/g, '\\\\')}")`,
  'out.parent.mkdir(parents=True, exist_ok=True)',
  'frames[0].save(out, save_all=True, append_images=frames[1:], duration=1100, loop=0, optimize=True)',
].join('\n')
await execFileAsync('python', ['-c', pyScript])

await fs.copyFile(gifRepoOut, gifPagesOut)
const st = await fs.stat(gifRepoOut)
assert.ok(st.size <= 2.5 * 1024 * 1024, `GIF exceeds 2.5MB: ${st.size}`)
console.log(`STANDALONE_DEMO_AND_GIF_PASS: size=${st.size} bytes`)
