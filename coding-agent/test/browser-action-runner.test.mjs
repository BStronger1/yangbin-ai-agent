import assert from 'node:assert/strict'
import http from 'node:http'
import { createRequire } from 'node:module'
import test from 'node:test'
import { isPrivateIp, validateNavigationUrl, runBoundedBrowserExtract } from '../src/browser-action-runner.mjs'
const require = createRequire(import.meta.url)
function loadChromium() {
  for (const name of ['playwright', 'playwright-core']) {
    try { return require(name).chromium } catch {}
  }
  return null
}

test('validateNavigationUrl enforces HTTPS, public IPs, and host allowlists', () => {
  const loop = ['127', '0', '0', '1'].join('.')
  const priv = ['10', '20', '30', '40'].join('.')
  const lan = ['192', '168', '0', '5'].join('.')
  assert.equal(isPrivateIp(loop), true)
  assert.equal(isPrivateIp(priv), true)
  assert.equal(isPrivateIp(lan), true)
  assert.equal(isPrivateIp('93.184.216.34'), false)

  for (const bad of [
    'file:///etc/passwd',
    'http://example.org/docs',
    `https://${loop}:8443/`,
    `https://${priv}/internal`,
    'https://localhost/admin',
  ]) {
    assert.throws(() => validateNavigationUrl(bad))
  }
  assert.throws(() => validateNavigationUrl('https://untrusted.example/page', { allowedHosts: ['example.org'] }))
  assert.equal(
    validateNavigationUrl('https://example.org/docs', { allowedHosts: ['example.org'] }),
    'https://example.org/docs',
  )
})

test('runBoundedBrowserExtract annotates interactive DOM boxes and extracts tables against local fixture', async t => {
  const chromium = loadChromium()
  if (!chromium) { t.skip('playwright package unavailable'); return }
  const exe = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
  let server
  let browser
  try {
    server = http.createServer((req, res) => {
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
      res.end(`<!doctype html><html><head><title>Fixture Table</title></head><body>
        <button id="run-btn">Run Check</button>
        <a href="/next">Next Page</a>
        <table><tr><th>Model</th><th>Pass Rate</th></tr><tr><td>Cascade</td><td>80.83%</td></tr></table>
      </body></html>`)
    })
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
    const { port } = server.address()
    browser = await chromium.launch({ executablePath: exe, headless: true, args: ['--no-first-run'] })
    const page = await browser.newPage()
    const result = await runBoundedBrowserExtract(page, `http://127.0.0.1:${port}/`, { allowPrivateForTest: true })
    assert.equal(result.title, 'Fixture Table')
    assert.equal(result.domTargets.length, 2)
    assert.equal(result.domTargets[0].boxId, 1)
    assert.equal(result.tableRows.length, 2)
    assert.deepEqual(result.tableRows[1], ['Cascade', '80.83%'])
  } catch (err) {
    if (err?.code === 'ENOENT') t.skip('Chrome binary unavailable')
    else throw err
  } finally {
    await browser?.close()
    await new Promise(resolve => (server ? server.close(resolve) : resolve()))
  }
})
