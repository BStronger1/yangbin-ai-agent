import fs from 'node:fs/promises';
import path from 'node:path';
import vm from 'node:vm';
import { runDynamicUiPreview, optionalVisualReview } from './dynamic-ui-preview.mjs';
import { createHash } from 'node:crypto';
import { createRequire } from 'node:module';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { resolveWorkspacePath } from './workspace-path.mjs';

const require = createRequire(import.meta.url);
const MAX_HTML = 1024 * 1024;
const issue = (code, viewport, message, severity = 'error') => ({code, severity, viewport, message});
function attributes(source) {
  const values = Object.create(null);
  for (const match of source.matchAll(/([^\s=/>]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?/g)) values[match[1].toLowerCase()] = match[2] ?? match[3] ?? match[4] ?? '';
  return values;
}
function declarations(source) {
  const values = Object.create(null);
  for (const item of source.split(';')) {
    const index = item.indexOf(':');
    if (index >= 0) {
      const name = item.slice(0, index).trim().toLowerCase();
      const entry = {value:item.slice(index + 1).replace(/!important\s*$/i, '').trim().toLowerCase(), important:/!important\s*$/i.test(item.slice(index + 1))};
      if (!values[name]?.important || entry.important) values[name] = entry;
    }
  }
  return values;
}
function cssRules(source, conditions = [], output = [], nesting = 0) {
  if (nesting > 32) throw new Error('Static audit CSS nesting exceeds 32 levels');
  source = source.replace(/\/\*[\s\S]*?\*\//g, '');
  let cursor = 0;
  while (cursor < source.length) {
    const open = source.indexOf('{', cursor);
    if (open < 0) break;
    let depth = 1, end = open + 1;
    while (end < source.length && depth) { if (source[end] === '{') depth++; else if (source[end] === '}') depth--; end++; }
    const selector = source.slice(cursor, open).trim(), body = source.slice(open + 1, end - 1);
    if (/^@media\b/i.test(selector)) cssRules(body, [...conditions, selector], output, nesting + 1);
    else if (/^@(?:supports|layer)\b/i.test(selector)) cssRules(body, conditions, output, nesting + 1);
    else if (!selector.startsWith('@')) output.push({selector, conditions, values: declarations(body)});
    cursor = end;
  }
  return output;
}
function mediaMatches(conditions, width) {
  return conditions.every(condition => {
    if (/\bprint\b/i.test(condition) && !/\bscreen\b/i.test(condition)) return false;
    return [...condition.matchAll(/\((min|max)-width\s*:\s*([\d.]+)px\)/gi)].every(([, edge, size]) => edge.toLowerCase() === 'min' ? width >= Number(size) : width <= Number(size));
  });
}
function comparePriority(a, b) {
  for (let index = 0; index < a.length; index++) if (a[index] !== b[index]) return a[index] - b[index];
  return 0;
}
function matchingPriority(element, selectors) {
  let best = null;
  for (let selector of selectors.split(',')) {
    // Conservative subset: complex selectors are not treated as proof of layout.
    selector = selector.trim();
    if (!/^(?:[a-z][\w-]*|\*)?(?:[.#][\w-]+)*$/i.test(selector) || !selector) continue;
    const tag = selector.match(/^[a-z][\w-]*/i)?.[0];
    if (tag && tag.toLowerCase() !== element.tag) continue;
    const parts = [...selector.matchAll(/([.#])([\w-]+)/g)];
    if (!parts.every(([, kind, name]) => kind === '#' ? element.attrs.id === name : (element.attrs.class || '').split(/\s+/).includes(name))) continue;
    const priority = [parts.filter(part=>part[1]==='#').length,parts.filter(part=>part[1]==='.').length,tag ? 1 : 0];
    if (!best || comparePriority(priority, best) > 0) best = priority;
  }
  return best;
}
function applyDeclarations(values, priorities, entries, specificity, inline = false) {
  for (const [name, entry] of Object.entries(entries)) {
    const priority = [entry.important ? 1 : 0,inline ? 1 : 0,...specificity];
    if (!priorities[name] || comparePriority(priority, priorities[name]) >= 0) { values[name] = entry.value; priorities[name] = priority; }
  }
}

const px = value => /^\d+(?:\.\d+)?px$/.test(value || '') ? Number(value.slice(0, -2)) : 0;
function normalizeViewports(viewports) {
  const values = viewports ?? [1440, 390];
  if (!Array.isArray(values) || !values.length || values.length > 4 || values.some(width => !Number.isInteger(width) || width < 240 || width > 2560)) throw new Error('viewports must contain 1–4 integer widths between 240 and 2560');
  return [...new Set(values)];
}
async function localAsset(root, target, source) {
  if (!source || /^[a-z][\w+.-]*:/i.test(source) || source.startsWith('/') || source.startsWith('\\')) throw new Error('Only workspace-relative image paths are supported');
  const decoded = decodeURIComponent(source.split(/[?#]/, 1)[0]);
  // Validate before joining: normalization must never erase a traversal segment.
  await resolveWorkspacePath(root, decoded, true);
  return resolveWorkspacePath(root, path.posix.dirname(target) === '.' ? decoded : path.posix.dirname(target) + '/' + decoded);
}
async function staticAudit(root, target, html, widths, dynamic = false) {
  const withoutComments = html.replace(/<!--[\s\S]*?-->/g, '');
  const markup = withoutComments.replace(/<(script|style)\b[^>]*>[\s\S]*?<\/\1\s*>/gi, '');
  const elements = [...markup.matchAll(/<([a-z][\w:-]*)\b((?:[^>"']|"[^"]*"|'[^']*')*)>/gi)].map(([, tag, attrs]) => ({tag:tag.toLowerCase(), attrs:attributes(attrs)}));
  if (elements.length > 5000) throw new Error('Static audit supports at most 5000 HTML elements');
  const issues = [];
  if (!elements.some(el => el.tag === 'meta' && el.attrs.name?.toLowerCase() === 'viewport')) issues.push(issue('MISSING_VIEWPORT', null, 'Missing meta name="viewport"; mobile layout is not configured.'));
  let brokenImages = 0, syntaxErrors = 0, scriptCount = 0;
  if (elements.filter(el => el.tag === 'img').length > 500) throw new Error('Static audit supports at most 500 images');
  for (const element of elements.filter(el => el.tag === 'img')) {
    if (dynamic) continue; // A fetched HTML document cannot prove image loading or pixel geometry.
    try { const location = await localAsset(root, target, element.attrs.src?.trim()); if (!(await fs.stat(location)).isFile()) throw Error(); }
    catch { brokenImages++; }
  }
  for (const [, rawAttrs, code] of withoutComments.matchAll(/<script\b([^>]*)>([\s\S]*?)<\/script\s*>/gi)) {
    if (++scriptCount > 500) throw new Error('Static audit supports at most 500 scripts');
    const attrs = attributes(rawAttrs), type = (attrs.type || '').toLowerCase().trim();
    if (attrs.src !== undefined || (type && !['text/javascript','application/javascript','module'].includes(type))) continue;
    if (type === 'module') { issues.push(issue('STATIC_MODULE_UNCHECKED', null, 'Module script syntax requires browser checking; static audit does not execute it.', 'warning')); continue; }
    try { new vm.Script(code); } catch { syntaxErrors++; }
  }
  const styles = [...withoutComments.matchAll(/<style\b[^>]*>([\s\S]*?)<\/style\s*>/gi)].map(match => match[1]).join('\n');
  const rules = cssRules(styles);
  if (rules.length > 1000) throw new Error('Static audit supports at most 1000 inline CSS rules');
  const viewports = widths.map(width => {
    let overflowPx = 0;
    for (const element of elements) {
      const values = Object.create(null), priorities = Object.create(null);
      for (const rule of rules) {
        const priority = matchingPriority(element, rule.selector);
        if (priority && mediaMatches(rule.conditions, width)) applyDeclarations(values, priorities, rule.values, priority);
      }
      applyDeclarations(values, priorities, declarations(element.attrs.style || ''), [0,0,0], true);
      if (values.display === 'none') continue;
      const fixed = px(values.width), min = px(values['min-width']);
      const max = values['max-width'] === '100%' ? width : px(values['max-width']) || Infinity;
      overflowPx = Math.max(overflowPx, Math.max(min, Math.min(fixed, max)) - width);
    }
    overflowPx = Math.ceil(Math.max(0, overflowPx));
    if (overflowPx) issues.push(issue('HORIZONTAL_OVERFLOW', width, `Static CSS indicates fixed-width overflow of at least ${overflowPx}px; browser geometry is not measured.`));
    if (brokenImages) issues.push(issue('BROKEN_IMAGE', width, `${brokenImages} image(s) have empty, missing or disallowed local sources.`));
    if (syntaxErrors) issues.push(issue('SCRIPT_SYNTAX_ERROR', width, `${syntaxErrors} inline script(s) fail syntax-only validation; no script was executed.`));
    return {width, overflow:overflowPx > 0, overflowPx, brokenImages, consoleErrors:syntaxErrors};
  });
  if (dynamic) issues.push(issue('DYNAMIC_RENDERING_UNCHECKED', null, '浏览器不可用：仅检查受限 HTML/CSS/脚本语法，未执行动态脚本，未测量渲染、遮挡、控制台或图片加载。', 'warning'));
  return {viewports, issues};
}
async function browserAvailable(browserExecutablePath) {
  if (browserExecutablePath === false || process.env.CODING_UI_VISUAL_BROWSER === 'off') return null;
  let chromium;
  for (const name of ['playwright','playwright-core']) {
    try { chromium = require(name).chromium; break; } catch {}
  }
  if (!chromium) return null;
  const candidates = browserExecutablePath ? [browserExecutablePath] : [process.env.CHROME_EXECUTABLE_PATH, chromium.executablePath(), ...(process.platform === 'win32' ? ['C:/Program Files/Google/Chrome/Application/chrome.exe', 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe'] : ['/usr/bin/chromium','/usr/bin/chromium-browser','/usr/bin/google-chrome'])];
  for (const candidate of candidates.filter(Boolean)) {
    try { if (path.isAbsolute(candidate) && (await fs.stat(candidate)).isFile()) return {chromium, executablePath:candidate}; } catch {}
  }
  return null;
}
const MIME = {'.html':'text/html', '.htm':'text/html', '.js':'text/javascript', '.mjs':'text/javascript', '.css':'text/css', '.png':'image/png', '.jpg':'image/jpeg', '.jpeg':'image/jpeg', '.gif':'image/gif', '.svg':'image/svg+xml', '.webp':'image/webp', '.woff2':'font/woff2'};
async function browserAudit(root, location, widths, available, staticIssues, captureScreenshots = false) {
  let browser, deadline;
  try {
    browser = await available.chromium.launch({executablePath:available.executablePath, headless:true, timeout:8000, args:['--disable-background-networking','--disable-component-update','--disable-sync','--no-first-run','--host-resolver-rules=MAP * ~NOTFOUND']});
    deadline = setTimeout(() => { void browser.close().catch(() => {}); }, 20000);
    const context = await browser.newContext({offline:true, serviceWorkers:'block', acceptDownloads:false, viewport:{width:widths[0],height:900}});
    let requests = 0, bytes = 0;
    await context.route('**/*', async route => {
      try {
        const url = new URL(route.request().url());
        if (++requests > 200 || url.protocol !== 'file:' || url.hostname) return await route.abort();
        const relative = path.relative(root, fileURLToPath(url)).split(path.sep).join('/');
        const safe = await resolveWorkspacePath(root, relative);
        const stat = await fs.stat(safe);
        if (!stat.isFile() || stat.size > 8 * MAX_HTML || (bytes += stat.size) > 16 * MAX_HTML) return await route.abort();
        const body = await fs.readFile(safe);
        await route.fulfill({status:200, body, contentType:MIME[path.extname(safe).toLowerCase()] || 'application/octet-stream', headers:{'Content-Security-Policy':"default-src 'none'; script-src 'unsafe-inline' file:; style-src 'unsafe-inline' file:; img-src file:; font-src file:; connect-src 'none'; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'; worker-src 'none'"}});
      } catch { await route.abort().catch(() => {}); }
    });
    if (context.routeWebSocket) await context.routeWebSocket('**/*', socket => socket.close());
    const issues = staticIssues.filter(item => item.code === 'MISSING_VIEWPORT');
    const viewports = [], screenshots = [];
    for (const width of widths) {
      const page = await context.newPage();
      await page.setViewportSize({width,height:900});
      let consoleErrors = 0;
      page.on('console', message => { if (message.type() === 'error') consoleErrors++; });
      page.on('pageerror', () => { consoleErrors++; });
      page.on('dialog', dialog => { void dialog.dismiss(); });
      await page.goto(pathToFileURL(location).href, {waitUntil:'load', timeout:5000});
      const measured = await page.evaluate(() => ({overflowPx:Math.max(0, document.documentElement.scrollWidth - innerWidth, (document.body?.scrollWidth || 0) - innerWidth), brokenImages:[...document.images].filter(img => img.naturalWidth === 0).length}));
      const row = {width, overflow:measured.overflowPx > 0, overflowPx:measured.overflowPx, brokenImages:measured.brokenImages, consoleErrors};
      viewports.push(row);
      if (row.overflow) issues.push(issue('HORIZONTAL_OVERFLOW', width, `Browser measured horizontal overflow of ${row.overflowPx}px.`));
      if (row.brokenImages) issues.push(issue('BROKEN_IMAGE', width, `${row.brokenImages} image(s) have naturalWidth=0.`));
      if (row.consoleErrors) issues.push(issue('CONSOLE_ERROR', width, `${row.consoleErrors} console.error/pageerror event(s); content is omitted.`));
      if (captureScreenshots) {
        const bytes = await page.screenshot({type:'png',fullPage:false,timeout:3000});
        if (bytes.length <= 2 * MAX_HTML) screenshots.push({width,height:900,mimeType:'image/png',byteLength:bytes.length,sha256:createHash('sha256').update(bytes).digest('hex'),dataBase64:bytes.toString('base64')});
      }
      await page.close();
    }
    return {viewports, issues, screenshots};
  } finally { clearTimeout(deadline); await browser?.close().catch(() => {}); }
}

/** Static HTML stays offline; dynamic previews require explicit host configuration. */
export async function runUiVisualCheck({workspaceRoot, target, path:legacyPath, previewUrl, dynamicPreview, visualReviewer, viewports, phase = 'after', browserExecutablePath} = {}) {
  if (typeof workspaceRoot !== 'string' || !workspaceRoot) throw new Error('workspaceRoot is required');
  if (!['before','after'].includes(phase)) throw new Error('phase must be before or after');
  if (legacyPath !== undefined && target !== undefined) throw new Error('path 与 target 只能提供一个静态路径');
  target = target ?? legacyPath;
  if (previewUrl !== undefined && target !== undefined) throw new Error('previewUrl 与静态 path/target 互斥');
  if (previewUrl !== undefined) {
    if (viewports !== undefined && JSON.stringify(normalizeViewports(viewports)) !== '[1440,390]') throw new Error('动态预览固定使用 1440×900 与 390×844 双视口');
    return runDynamicUiPreview({previewUrl,dynamicPreview,visualReviewer,phase,browserExecutablePath,staticAudit,browserAvailable});
  }
  if (typeof target !== 'string' || !target || target.length > 500 || /[\x00-\x1f\x7f]/.test(target)) throw new Error('target must be a relative HTML path of at most 500 characters');
  const rootPath = path.resolve(workspaceRoot);
  if ((await fs.lstat(rootPath)).isSymbolicLink()) throw new Error('Linked workspace roots are not allowed');
  const root = await fs.realpath(rootPath);
  const location = await resolveWorkspacePath(root, target);
  if (!/\.html?$/i.test(target)) throw new Error('target must be a relative .html or .htm file');
  const stat = await fs.stat(location);
  if (!stat.isFile() || stat.size > MAX_HTML) throw new Error('HTML target must be a regular file of at most 1 MiB');
  const html = await fs.readFile(location, 'utf8');
  if (html.includes('\0')) throw new Error('HTML target must be text');
  const widths = normalizeViewports(viewports);
  let audit = await staticAudit(root, target, html, widths), engine = 'static_dom_audit';
  const available = await browserAvailable(browserExecutablePath);
  if (available) {
    try { audit = await browserAudit(root, location, widths, available, audit.issues, !!visualReviewer); engine = 'browser_dom_audit'; }
    catch { audit.issues.push(issue('BROWSER_UNAVAILABLE', null, 'Browser audit did not complete; results are static checks only.', 'warning')); }
  }
  const overflowCount = audit.viewports.filter(row => row.overflow).length;
  const consoleErrorCount = audit.viewports.reduce((sum, row) => sum + row.consoleErrors, 0);
  const brokenImageCount = audit.viewports.reduce((sum, row) => sum + row.brokenImages, 0);
  const passed = !audit.issues.some(item => item.severity === 'error');
  const mode = engine === 'browser_dom_audit' ? 'static_file_browser' : 'static_file_fallback';
  const visualReviewNotes = await optionalVisualReview(visualReviewer,dynamicPreview,audit,mode);
  return {passed, phase, target, engine, mode, viewports:audit.viewports, overflowCount, consoleErrorCount, brokenImageCount, occlusionCount:0, visualReviewNotes, issues:audit.issues.slice(0, 200), summary:`${engine}: ${passed ? 'passed' : 'needs repair'}; ${overflowCount} overflowing viewport(s), ${consoleErrorCount} ${engine === 'static_dom_audit' ? 'syntax findings' : 'console/page errors'}, ${brokenImageCount} broken-image findings across ${widths.length} viewport(s).${engine === 'static_dom_audit' ? ' Static subset only: no rendered geometry, external CSS, module scripts or runtime JavaScript execution was checked.' : ''}`};
}
