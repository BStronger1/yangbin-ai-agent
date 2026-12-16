import http from 'node:http';
import { createHash } from 'node:crypto';

const MAX_HTML = 1024 * 1024;
const issue = (code, viewport, message, severity = 'error') => ({code,severity,viewport,message});

/** Administrator-owned settings; never derive these from model tool arguments. */
export function dynamicPreviewFromEnvironment(env = process.env) {
  if (env.CODING_UI_VISUAL_DYNAMIC_ENABLED !== 'true') return {enabled:false};
  const allowedPorts = [], allowedPortRanges = [];
  const entries = String(env.CODING_UI_VISUAL_ALLOWED_PORTS || '').split(',').map(value => value.trim()).filter(Boolean);
  if (!entries.length || entries.length > 100) throw new Error('动态本地预览必须由管理员配置允许端口');
  for (const entry of entries) {
    if (/^[1-9]\d{3,4}$/.test(entry)) allowedPorts.push(Number(entry));
    else if (/^[1-9]\d{3,4}-[1-9]\d{3,4}$/.test(entry)) allowedPortRanges.push(entry.split('-').map(Number));
    else throw new Error('动态本地预览允许端口格式无效');
  }
  const result = {enabled:true,allowedPorts,allowedPortRanges};
  validatePolicy(result);
  return result;
}
function validatePolicy(policy) {
  if (policy?.enabled !== true) throw new Error('动态本地预览默认关闭，请由管理员显式开启并配置允许端口');
  const ports = policy.allowedPorts ?? [], ranges = policy.allowedPortRanges ?? [];
  const validPort = value => Number.isInteger(value) && value >= 1024 && value <= 65535;
  if (!Array.isArray(ports) || !Array.isArray(ranges) || !ports.length && !ranges.length || ports.length + ranges.length > 100 || ports.some(value => !validPort(value)) || ranges.some(value => !Array.isArray(value) || value.length !== 2 || !value.every(validPort) || value[0] > value[1])) throw new Error('动态本地预览允许端口必须在 1024..65535 内');
  return {ports,ranges};
}
function previewAddress(raw, policy, origin) {
  const {ports,ranges} = validatePolicy(policy);
  // Validate raw authority before WHATWG normalization: no numeric/hex aliases,
  // credentials, backslashes, IPv6, trailing dots or encoded hostnames.
  if (typeof raw !== 'string' || raw.length > 2000 || /[\s\\#\x00-\x1f\x7f]/.test(raw) || !/^http:\/\/(?:127\.0\.0\.1|localhost):[1-9]\d{3,4}(?:[/?]|$)/.test(raw)) throw new Error('预览 URL 仅允许 http://127.0.0.1:<port>/ 或 http://localhost:<port>/，禁止公网、内网、云元数据目标和片段');
  let url;
  try { url = new URL(raw); } catch { throw new Error('预览 URL 无效'); }
  const port = Number(url.port);
  if (url.protocol !== 'http:' || !['127.0.0.1','localhost'].includes(url.hostname) || url.username || url.password || url.hash || port < 1024 || port > 65535 || !ports.includes(port) && !ranges.some(([min,max]) => port >= min && port <= max)) throw new Error('预览 URL/端口未获管理员授权，禁止片段，端口须在 1024..65535 内');
  if (origin && url.origin !== origin) throw new Error('已拦截非同源回环请求或重定向');
  return url;
}
// localhost is pinned to literal IPv4 loopback: no DNS, proxy, redirect or
// browser-owned HTTP connection can escape this transport.
function loopbackRequest(url, {maxBytes = MAX_HTML, timeoutMs = 4000, method = 'GET', body, headers = {}, onBytes = () => {}} = {}) {
  return new Promise((resolve, reject) => {
    let settled = false, timer;
    const finish = (error, value) => { if (settled) return; settled = true; clearTimeout(timer); error ? reject(error) : resolve(value); };
    const request = http.request({hostname:'127.0.0.1',port:Number(url.port),path:url.pathname + url.search,method,agent:false,headers:{Host:url.host,Connection:'close','Accept-Encoding':'identity',...headers}}, response => {
      if (response.statusCode >= 300 && response.statusCode < 400) { response.destroy(); finish(new Error('已阻止预览重定向；不允许通过重定向访问其他主机或端口')); return; }
      if (Number(response.headers['content-length'] || 0) > maxBytes) { response.destroy(); finish(new Error('回环响应超过允许大小')); return; }
      const chunks = []; let size = 0;
      response.on('data', chunk => {
        if (settled) return;
        size += chunk.length;
        try { if (size > maxBytes) throw new Error('回环响应超过允许大小'); onBytes(chunk.length); chunks.push(chunk); }
        catch (error) { response.destroy(); finish(error); }
      });
      response.on('error', () => finish(new Error('回环响应读取失败')));
      response.on('end', () => finish(null,{status:response.statusCode,headers:response.headers,body:Buffer.concat(chunks)}));
    });
    timer = setTimeout(() => { request.destroy(); finish(new Error('回环请求超时')); }, timeoutMs);
    request.on('error', () => finish(new Error('无法连接本地回环预览服务')));
    request.end(body);
  });
}
const CSP = "default-src 'self'; script-src 'self' 'unsafe-inline' 'unsafe-eval'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; connect-src 'self'; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'; worker-src 'none'";
async function browserAudit(url, policy, available, captureScreenshots) {
  let browser, deadline;
  const issues = [], viewports = [], screenshots = [];
  let requests = 0, totalBytes = 0, blockedRequests = 0, topLevelFailure;
  try {
    browser = await available.chromium.launch({executablePath:available.executablePath,headless:true,timeout:8000,args:['--disable-background-networking','--disable-component-update','--disable-sync','--no-first-run','--force-webrtc-ip-handling-policy=disable_non_proxied_udp','--disable-features=MediaRouter,OptimizationHints','--host-resolver-rules=MAP * ~NOTFOUND']});
    deadline = setTimeout(() => { void browser.close().catch(() => {}); }, 20000);
    const context = await browser.newContext({offline:true,serviceWorkers:'block',acceptDownloads:false});
    await context.addInitScript(() => { for (const name of ['RTCPeerConnection','webkitRTCPeerConnection']) Object.defineProperty(globalThis,name,{value:undefined,configurable:false,writable:false}); });
    await context.route('**/*', async route => {
      const request = route.request();
      try {
        if (++requests > 200 || !['GET','HEAD'].includes(request.method())) throw new Error('预览仅允许有界只读请求');
        const safe = previewAddress(request.url(),policy,url.origin);
        const response = await loopbackRequest(safe,{maxBytes:4 * MAX_HTML,method:request.method(),onBytes:size => {
          if (totalBytes + size > 16 * MAX_HTML) throw new Error('预览总响应超过允许大小');
          totalBytes += size;
        }});
        await route.fulfill({status:response.status,body:response.body,headers:{'Content-Type':String(response.headers['content-type'] || 'application/octet-stream'),'Content-Security-Policy':CSP,'Cache-Control':'no-store'}});
      } catch (error) {
        blockedRequests++;
        if (request.isNavigationRequest() && request.frame() === request.frame().page().mainFrame()) topLevelFailure = error;
        await route.abort().catch(() => {});
      }
    });
    if (context.routeWebSocket) await context.routeWebSocket('**/*', socket => { blockedRequests++; socket.close(); });
    for (const [width,height] of [[1440,900],[390,844]]) {
      const page = await context.newPage();
      await page.setViewportSize({width,height});
      let consoleErrors = 0;
      page.on('console', message => { if (message.type() === 'error') consoleErrors++; });
      page.on('pageerror', () => { consoleErrors++; });
      page.on('dialog', dialog => { void dialog.dismiss(); });
      await page.goto(url.href,{waitUntil:'load',timeout:6000});
      await page.waitForTimeout(180);
      if (topLevelFailure) throw topLevelFailure;
      try { previewAddress(page.url(),policy,url.origin); }
      catch (error) { error.previewSecurityFailure = true; throw error; }
      const measured = await page.evaluate(() => {
        const controls = [...document.querySelectorAll('button,input:not([type="hidden"]),textarea,select,[role="button"],a[href]')].slice(0,200);
        let occluded = 0, invisible = 0;
        for (const element of controls) {
          const rect = element.getBoundingClientRect(), style = getComputedStyle(element);
          if (element.closest('[hidden],[aria-hidden="true"]')) continue;
          if (style.display === 'none' || style.visibility === 'hidden' || Number(style.opacity) === 0 || !rect.width || !rect.height) { invisible++; continue; }
          if (rect.bottom <= 0 || rect.top >= innerHeight || rect.right <= 0 || rect.left >= innerWidth) continue;
          const x = Math.max(0,Math.min(innerWidth - 1,rect.left + rect.width / 2)), y = Math.max(0,Math.min(innerHeight - 1,rect.top + rect.height / 2));
          const top = document.elementFromPoint(x,y);
          if (!top || element === top || element.contains(top)) continue;
          let obstruction = top;
          while (obstruction && obstruction !== document.documentElement) {
            if (['fixed','sticky'].includes(getComputedStyle(obstruction).position) && !obstruction.contains(element)) { occluded++; break; }
            obstruction = obstruction.parentElement;
          }
        }
        return {overflowPx:Math.max(0,document.documentElement.scrollWidth - innerWidth,(document.body?.scrollWidth || 0) - innerWidth),brokenImages:[...document.images].filter(image => image.naturalWidth === 0).length,occluded,invisible,hasViewport:!!document.querySelector('meta[name="viewport"]')};
      });
      const row = {width,height,rendered:true,overflow:measured.overflowPx > 0,overflowPx:measured.overflowPx,brokenImages:measured.brokenImages,consoleErrors,occlusionCount:measured.occluded + measured.invisible};
      viewports.push(row);
      if (!measured.hasViewport && !issues.some(item => item.code === 'MISSING_VIEWPORT')) issues.push(issue('MISSING_VIEWPORT',null,'缺少移动端 viewport 配置。'));
      if (row.overflow) issues.push(issue('HORIZONTAL_OVERFLOW',width,`浏览器实测横向溢出 ${row.overflowPx}px。`));
      if (row.brokenImages) issues.push(issue('BROKEN_IMAGE',width,`${row.brokenImages} 张图片 naturalWidth === 0。`));
      if (consoleErrors) issues.push(issue('CONSOLE_ERROR',width,`${consoleErrors} 次 console.error/pageerror；不记录日志正文。`));
      if (measured.occluded) issues.push(issue('ELEMENT_OCCLUDED',width,`${measured.occluded} 个核心交互元素中心点被 fixed/sticky 元素遮挡（启发式检测）。`));
      if (measured.invisible) issues.push(issue('ELEMENT_INVISIBLE',width,`${measured.invisible} 个核心交互元素不可见（启发式检测，已排除显式 hidden/aria-hidden）。`));
      if (captureScreenshots) {
        const bytes = await page.screenshot({type:'png',fullPage:false,timeout:3000});
        if (bytes.length <= 2 * MAX_HTML) screenshots.push({width,height,mimeType:'image/png',byteLength:bytes.length,sha256:createHash('sha256').update(bytes).digest('hex'),dataBase64:bytes.toString('base64')});
      }
      await page.close();
    }
    if (blockedRequests) issues.push(issue('PREVIEW_REQUEST_BLOCKED',null,`已拦截 ${blockedRequests} 个非同源、非只读、重定向或超限请求。`,'warning'));
    return {viewports,issues,screenshots};
  } catch (error) {
    if (topLevelFailure) { topLevelFailure.previewSecurityFailure = true; throw topLevelFailure; }
    throw error;
  } finally { clearTimeout(deadline); await browser?.close().catch(() => {}); }
}
export async function optionalVisualReview(reviewer, policy, audit, mode = 'dynamic_loopback_browser') {
  if (!reviewer) return [];
  const payload = structuredClone({mode,screenshots:audit.screenshots || [],issues:audit.issues.slice(0,200),viewports:audit.viewports,advisoryOnly:true});
  if (!payload.screenshots.length) return ['VLM 复核未执行：浏览器未产生真实截图。'];
  let timer;
  const controller = new AbortController();
  try {
    const review = typeof reviewer === 'function' ? reviewer(payload,{signal:controller.signal}) : (async () => {
      const endpoint = previewAddress(typeof reviewer === 'string' ? reviewer : reviewer.endpoint,policy);
      const response = await loopbackRequest(endpoint,{method:'POST',body:JSON.stringify(payload),maxBytes:65536,timeoutMs:3000,headers:{'Content-Type':'application/json'}});
      if (response.status !== 200) throw new Error('复核端点失败');
      return JSON.parse(response.body.toString('utf8'));
    })();
    const result = await Promise.race([review,new Promise((_,reject) => { timer = setTimeout(() => { controller.abort(); reject(new Error('复核超时')); },3500); })]);
    const notes = Array.isArray(result) ? result : result?.visualReviewNotes ?? result?.notes;
    if (!Array.isArray(notes)) return ['VLM 复核未返回可用建议；确定性 DOM 结果保持不变。'];
    return notes.filter(note => typeof note === 'string').slice(0,8).map(note => note.replace(/[\x00-\x1f\x7f]/g,' ').slice(0,500));
  } catch { return ['VLM 复核不可用；确定性 DOM 结果保持不变。']; }
  finally { clearTimeout(timer); controller.abort(); }
}

export async function runDynamicUiPreview({previewUrl,dynamicPreview,visualReviewer,phase,browserExecutablePath,staticAudit,browserAvailable}) {
  const url = previewAddress(previewUrl,dynamicPreview);
  const response = await loopbackRequest(url);
  if (response.status !== 200 || !/^(?:text\/html|application\/xhtml\+xml)(?:;|$)/i.test(String(response.headers['content-type'] || ''))) throw new Error('本地预览必须返回状态 200 与 HTML 内容');
  const html = response.body.toString('utf8');
  if (html.includes('\0')) throw new Error('预览 HTML 必须为文本');
  let audit = await staticAudit(null,null,html,[1440,390],true), engine = 'static_dom_audit', mode = 'dynamic_loopback_static_fallback';
  audit.viewports = audit.viewports.map(row => ({...row,height:row.width === 390 ? 844 : 900,rendered:false,occlusionCount:0}));
  const available = await browserAvailable(browserExecutablePath);
  if (available) {
    try { audit = await browserAudit(url,dynamicPreview,available,!!visualReviewer); engine = 'browser_dom_audit'; mode = 'dynamic_loopback_browser'; }
    catch (error) { if (error.previewSecurityFailure) throw error; audit.issues.push(issue('BROWSER_UNAVAILABLE',null,'浏览器检查未完成，已降级为受限静态审计。','warning')); }
  }
  const overflowCount = audit.viewports.filter(row => row.overflow).length, consoleErrorCount = audit.viewports.reduce((sum,row) => sum + row.consoleErrors,0), brokenImageCount = audit.viewports.reduce((sum,row) => sum + row.brokenImages,0), occlusionCount = audit.viewports.reduce((sum,row) => sum + row.occlusionCount,0);
  const passed = !audit.issues.some(item => item.severity === 'error');
  const visualReviewNotes = await optionalVisualReview(visualReviewer,dynamicPreview,audit,mode);
  return {passed,phase,target:url.href,previewUrl:url.href,engine,mode,viewports:audit.viewports,overflowCount,consoleErrorCount,brokenImageCount,occlusionCount,issues:audit.issues.slice(0,200),visualReviewNotes,summary:`${mode}: ${passed ? 'passed' : 'needs repair'}; ${overflowCount} 个视口溢出，${consoleErrorCount} 次${engine === 'static_dom_audit' ? '语法静态发现' : '控制台异常'}，${brokenImageCount} 项断图，${occlusionCount} 项遮挡/不可见。${engine === 'static_dom_audit' ? ' 静态子集：未执行动态脚本、未测量渲染几何、遮挡或图片加载；无像素验收结论。' : ' 遮挡检测为核心控件中心点启发式，VLM 建议不改变 DOM 断言。'}`};
}
