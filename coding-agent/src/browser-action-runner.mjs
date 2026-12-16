/**
 * Controlled Browser Action Runner: SSRF-checked HTTPS navigation, numbered DOM bounding-box
 * overlays, bounded structured table extraction, and post-redirect URL re-validation.
 */
import net from 'node:net'

export function isPrivateIp(host) {
  const ipVer = net.isIP(host)
  if (!ipVer) return false
  if (ipVer === 6) {
    const clean = host.toLowerCase()
    return clean === '::1' || clean === '::' || clean.startsWith('fe80:') || clean.startsWith('fc') || clean.startsWith('fd')
  }
  const parts = host.split('.').map(Number)
  const [a, b] = parts
  if (a === 0 || a === 10 || a === 127 || a >= 224) return true
  if (a === 169 && b === 254) return true
  if (a === 172 && b >= 16 && b <= 31) return true
  if (a === 192 && b === 168) return true
  if (a === 100 && b >= 64 && b <= 127) return true
  return false
}

export function validateNavigationUrl(rawUrl, { allowPrivateForTest = false, allowedHosts = [] } = {}) {
  let url
  try {
    url = new URL(String(rawUrl || '').trim())
  } catch {
    throw new Error('Invalid target URL')
  }
  if (url.username || url.password) throw new Error('Credentials in URL are forbidden')
  if (!allowPrivateForTest && url.protocol !== 'https:') {
    throw new Error('Only HTTPS protocol is allowed')
  }
  if (!['http:', 'https:'].includes(url.protocol)) {
    throw new Error('Unsupported URL scheme')
  }
  const host = url.hostname.toLowerCase()
  if (!allowPrivateForTest && (host === 'localhost' || host.endsWith('.local') || host.endsWith('.internal') || isPrivateIp(host))) {
    throw new Error(`SSRF blocked private/loopback host: ${host}`)
  }
  if (allowedHosts.length > 0 && !allowedHosts.some(h => h.toLowerCase() === host)) {
    throw new Error(`Host not in allowlist: ${host}`)
  }
  return url.toString()
}

export async function runBoundedBrowserExtract(page, rawUrl, options = {}) {
  const safeUrl = validateNavigationUrl(rawUrl, options)
  const maxElements = Math.min(Number(options.maxElements || 30), 50)
  const timeoutMs = Math.min(Number(options.timeoutMs || 10000), 20000)

  await page.goto(safeUrl, { waitUntil: 'domcontentloaded', timeout: timeoutMs })
  const landedUrl = page.url()
  validateNavigationUrl(landedUrl, options)

  const extracted = await page.evaluate(limit => {
    const boxes = []
    const interactive = document.querySelectorAll('a[href], button, input, select, textarea, [role="button"]')
    let seq = 1
    for (const el of interactive) {
      if (boxes.length >= limit) break
      const rect = el.getBoundingClientRect()
      if (rect.width <= 1 || rect.height <= 1) continue
      el.setAttribute('data-yb-box-id', String(seq))
      const label = (el.innerText || el.getAttribute('aria-label') || el.getAttribute('name') || el.tagName).trim().slice(0, 80)
      boxes.push({
        boxId: seq++,
        tag: el.tagName.toLowerCase(),
        label,
        x: Math.round(rect.left),
        y: Math.round(rect.top),
        width: Math.round(rect.width),
        height: Math.round(rect.height),
      })
    }

    const tableRows = []
    const firstTable = document.querySelector('table')
    if (firstTable) {
      for (const tr of Array.from(firstTable.querySelectorAll('tr')).slice(0, 50)) {
        const cells = Array.from(tr.querySelectorAll('th, td')).slice(0, 12).map(td => td.innerText.trim().slice(0, 80))
        if (cells.length) tableRows.push(cells)
      }
    }
    return {
      title: document.title || '',
      textExcerpt: (document.body?.innerText || '').trim().slice(0, 2000),
      domTargets: boxes,
      tableRows,
    }
  }, maxElements)

  return {
    landedUrl,
    ...extracted,
  }
}
