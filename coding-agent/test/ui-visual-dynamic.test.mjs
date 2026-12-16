import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';
import { runUiVisualCheck } from '../src/ui-visual-check.mjs';
import { dynamicPreviewFromEnvironment } from '../src/dynamic-ui-preview.mjs';
import { ToolRuntime } from '../src/tools.mjs';

const output = process.env.CODING_VISUAL_TEST_OUTPUT
  ? path.resolve(process.env.CODING_VISUAL_TEST_OUTPUT)
  : fileURLToPath(new URL('../../target/ui-visual-dynamic/',import.meta.url));
await fs.mkdir(output,{recursive:true});
const chrome = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe';
const clean = '<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1"><style>body{margin:0}button{max-width:100%}</style><button>可操作</button>';
const broken = '<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1"><style>body{margin:0}.cover{position:fixed;inset:0 0 auto;height:160px;z-index:99;background:white}button{width:150px;height:60px}.invisible{opacity:0}</style><div id="app"></div><script src="/app.js"></script>';
async function fixture(t) {
  const workspace = await fs.mkdtemp(path.join(output,'fixture-'));
  await fs.writeFile(path.join(workspace,'index.html'),clean);
  const state = {requests:[],reviews:[],redirectHits:0};
  const server = http.createServer(async (req,res) => {
    state.requests.push({method:req.method,url:req.url,host:req.headers.host});
    if (req.url === '/redirect') { res.writeHead(302,{Location:'http://169.254.169.254:8080/latest/meta-data/'}); res.end(); return; }
    if (req.url === '/flip' && ++state.redirectHits > 1) { res.writeHead(302,{Location:'http://example.invalid:8080/escape'}); res.end(); return; }
    if (req.url === '/large') { res.writeHead(200,{'Content-Type':'text/html','Content-Length':2 * 1024 * 1024}); res.end('x'); return; }
    if (req.url === '/chunked-large') { res.writeHead(200,{'Content-Type':'text/html'}); res.end('x'.repeat(1024 * 1024 + 1)); return; }
    if (req.url === '/review') {
      const chunks=[]; for await (const chunk of req) chunks.push(chunk);
      state.reviews.push(JSON.parse(Buffer.concat(chunks).toString()));
      res.writeHead(200,{'Content-Type':'application/json'}); res.end(JSON.stringify({passed:true,issues:[],notes:['建议增加按钮与背景对比度。']})); return;
    }
    if (req.url === '/app.js') {
      res.writeHead(200,{'Content-Type':'text/javascript'});
      res.end("document.querySelector('#app').innerHTML='<div style=\"width:2200px\">动态渲染</div><button>提交</button><input class=\"invisible\" aria-label=\"输入\"><img src=\"/missing.png\"><div class=\"cover\">遮挡</div>';console.error('private console content must not be returned');setTimeout(()=>{throw Error('private pageerror must not be returned')},10);"); return;
    }
    if (req.url === '/missing.png') { res.writeHead(404,{'Content-Type':'image/png'}); res.end('broken'); return; }
    res.writeHead(200,{'Content-Type':'text/html'});
    res.end(req.url === '/broken' ? broken : req.url === '/unsafe' ? state.unsafeHtml : clean);
  });
  await new Promise(resolve => server.listen(0,'127.0.0.1',resolve));
  const port = server.address().port, origin = `http://127.0.0.1:${port}`;
  const dynamicPreview = {enabled:true,allowedPorts:[port]};
  t.after(async () => {
    server.closeAllConnections(); await new Promise(resolve => server.close(resolve));
    const resolved = await fs.realpath(workspace);
    assert.ok(resolved.startsWith(path.resolve(output) + path.sep),'Cleanup must remain inside the Wave 5 fixture directory');
    await fs.rm(resolved,{recursive:true,force:true});
  });
  return {workspace,port,origin,state,dynamicPreview,check:options => runUiVisualCheck({workspaceRoot:workspace,previewUrl:origin + '/clean',dynamicPreview,browserExecutablePath:false,...options})};
}

test('dynamic preview is default-off and only administrator constructor configuration can enable ports',async t => {
  const f = await fixture(t);
  await assert.rejects(f.check({dynamicPreview:undefined}),/默认关闭/);
  await assert.rejects(f.check({dynamicPreview:{enabled:true}}),/允许端口/);
  await assert.rejects(f.check({dynamicPreview:{enabled:true,allowedPorts:[String(f.port)]}}),/允许端口/);
  assert.equal(f.state.requests.length,0);
  const events=[];
  const runtime = new ToolRuntime({workspace:f.workspace,approvalMode:'allow',emit:event => events.push(event)});
  await assert.rejects(runtime.execute('ui_visual_check',{previewUrl:f.origin,dynamicPreview:f.dynamicPreview,visualReviewer:f.origin + '/review'}),/默认关闭/);
  assert.equal(f.state.requests.length,0);
  assert.equal(events.some(event => event.type === 'visual_check'),false);
});

test('environment configuration validates explicit ranges and fails closed',() => {
  assert.deepEqual(dynamicPreviewFromEnvironment({}),{enabled:false});
  assert.deepEqual(dynamicPreviewFromEnvironment({CODING_UI_VISUAL_DYNAMIC_ENABLED:'false',CODING_UI_VISUAL_ALLOWED_PORTS:'1024-65535'}),{enabled:false});
  assert.deepEqual(dynamicPreviewFromEnvironment({CODING_UI_VISUAL_DYNAMIC_ENABLED:'true',CODING_UI_VISUAL_ALLOWED_PORTS:'5173,8000-8100'}),{enabled:true,allowedPorts:[5173],allowedPortRanges:[[8000,8100]]});
  for (const ports of ['', '80','0','65536','3000x','8100-8000','3000,https://bad','3000;8080','1e4','03000-03001']) assert.throws(() => dynamicPreviewFromEnvironment({CODING_UI_VISUAL_DYNAMIC_ENABLED:'true',CODING_UI_VISUAL_ALLOWED_PORTS:ports}),/端口/);
});

test('SSRF rejects public, LAN, metadata, URL aliases, credentials, protocol and non-whitelisted ports before requests',async t => {
  const f = await fixture(t);
  const targets = ['https://127.0.0.1:5173/','http://example.com:5173/','http://8.8.8.8:5173/','http://10.0.0.1:5173/','http://172.16.0.1:5173/','http://192.168.1.1:5173/','http://169.254.169.254:8080/','file:///tmp/a.html','http://[::1]:5173/','http://127.1:5173/','http://2130706433:5173/','http://0x7f000001:5173/','http://127.0.0.2:5173/','http://localhost.:5173/','http://local%68ost:5173/','http://user:pass@localhost:5173/','http://localhost:80/','http://localhost:65536/','http://localhost:05173/','http://localhost:5173\\@example.com/','http://localhost:5173/\n',f.origin + '/#fragment'];
  for (const previewUrl of targets) await assert.rejects(f.check({previewUrl}),undefined,previewUrl);
  await assert.rejects(f.check({dynamicPreview:{enabled:true,allowedPorts:[f.port === 5173 ? 5174 : 5173]}}),/未获管理员授权/);
  assert.equal(f.state.requests.length,0);
});

test('static path aliases remain compatible and preview target is mutually exclusive',async t => {
  const f = await fixture(t);
  for (const options of [{target:'index.html'},{path:'index.html'}]) await assert.rejects(f.check(options),/互斥/);
  await assert.rejects(f.check({viewports:[390]}),/双视口/);
  const result = await runUiVisualCheck({workspaceRoot:f.workspace,path:'index.html',browserExecutablePath:false});
  assert.equal(result.passed,true); assert.equal(result.mode,'static_file_fallback');
});

test('fallback fetches bounded HTML without executing dynamic JS or claiming geometry, image and occlusion measurements',async t => {
  const f = await fixture(t);
  const result = await f.check({previewUrl:f.origin + '/broken'});
  assert.equal(result.mode,'dynamic_loopback_static_fallback'); assert.equal(result.engine,'static_dom_audit');
  assert.equal(result.overflowCount,0); assert.equal(result.occlusionCount,0); assert.equal(result.brokenImageCount,0);
  assert.deepEqual(result.viewports.map(row => [row.width,row.height,row.rendered]),[[1440,900,false],[390,844,false]]);
  assert.ok(result.issues.some(row => row.code === 'DYNAMIC_RENDERING_UNCHECKED'));
  assert.match(result.summary,/未执行动态脚本/);
  assert.deepEqual(f.state.requests.map(row => row.url),['/broken']);
  assert.deepEqual(result.visualReviewNotes,[]);
});

test('localhost is pinned to 127.0.0.1 and administrator ranges permit an explicit test server',async t => {
  const f = await fixture(t);
  const result = await f.check({previewUrl:`http://localhost:${f.port}/clean`,dynamicPreview:{enabled:true,allowedPortRanges:[[f.port,f.port]]}});
  assert.equal(result.previewUrl,`http://localhost:${f.port}/clean`);
  assert.equal(result.target,result.previewUrl); assert.equal(f.state.requests.length,1);
  assert.equal(f.state.requests[0].host,`localhost:${f.port}`);
});

test('redirect and oversized responses fail closed without browser fallback',async t => {
  const f = await fixture(t);
  for (const route of ['/redirect','/large','/chunked-large']) await assert.rejects(f.check({previewUrl:f.origin + route}),/重定向|大小/);
  assert.deepEqual(f.state.requests.map(row => row.url),['/redirect','/large','/chunked-large']);
});

test('real Chrome detects script-rendered overflow, fixed occlusion, invisible control, broken image and runtime errors in both viewports',async t => {
  const f = await fixture(t);
  const result = await f.check({previewUrl:f.origin + '/broken',browserExecutablePath:chrome,phase:'before'});
  assert.equal(result.mode,'dynamic_loopback_browser','Real Chrome + locally installed playwright required; no fake rendering or skipped browser checks');
  assert.equal(result.engine,'browser_dom_audit'); assert.equal(result.passed,false);
  assert.deepEqual(result.viewports.map(row => [row.width,row.height,row.rendered]),[[1440,900,true],[390,844,true]]);
  assert.equal(result.overflowCount,2); assert.equal(result.brokenImageCount,2); assert.equal(result.occlusionCount,4);
  assert.ok(result.consoleErrorCount >= 4);
  for (const code of ['HORIZONTAL_OVERFLOW','ELEMENT_OCCLUDED','ELEMENT_INVISIBLE','BROKEN_IMAGE','CONSOLE_ERROR']) assert.ok(result.issues.some(row => row.code === code),code);
  assert.ok(!JSON.stringify(result).includes('private console')); assert.ok(!JSON.stringify(result).includes('private pageerror'));
  await fs.writeFile(path.join(output,'dynamic-before.json'),JSON.stringify(result,null,2));
  const after = await f.check({browserExecutablePath:chrome});
  assert.equal(after.mode,'dynamic_loopback_browser'); assert.equal(after.passed,true);
  assert.equal(after.overflowCount + after.consoleErrorCount + after.brokenImageCount + after.occlusionCount,0);
  await fs.writeFile(path.join(output,'dynamic-after.json'),JSON.stringify(after,null,2));
});

test('browser rejects redirect races and never masks SSRF as static fallback',async t => {
  const f = await fixture(t);
  await assert.rejects(f.check({previewUrl:f.origin + '/flip',browserExecutablePath:chrome}),/重定向/);
  assert.equal(f.state.redirectHits,2);
});

test('browser blocks cross-origin loopback, metadata/public targets, mutations, WebSocket and WebRTC',async t => {
  const f = await fixture(t), sentinel = await fixture(t);
  f.state.unsafeHtml = clean + `<img src="${sentinel.origin}/external"><img src="http://169.254.169.254:8080/meta"><script>
    fetch('${sentinel.origin}/fetch').catch(()=>{});fetch('http://example.invalid:8080/escape').catch(()=>{});
    fetch('/mutation',{method:'POST',body:'do-not-send'}).catch(()=>{});
    try{new WebSocket('${f.origin.replace('http:','ws:')}/socket')}catch{}
    if(typeof RTCPeerConnection!=='undefined')fetch('/webrtc-enabled');
  </script>`;
  const result = await f.check({previewUrl:f.origin + '/unsafe',browserExecutablePath:chrome,dynamicPreview:{enabled:true,allowedPorts:[f.port,sentinel.port]}});
  assert.equal(result.mode,'dynamic_loopback_browser'); assert.equal(sentinel.state.requests.length,0);
  assert.equal(f.state.requests.some(row => row.method !== 'GET' || row.url === '/socket' || row.url === '/webrtc-enabled'),false);
  assert.ok(result.issues.some(row => row.code === 'PREVIEW_REQUEST_BLOCKED'));
});

test('optional VLM loopback endpoint receives actual screenshots and issue summaries but cannot override DOM failures',async t => {
  const f = await fixture(t);
  const result = await f.check({previewUrl:f.origin + '/broken',browserExecutablePath:chrome,visualReviewer:{endpoint:f.origin + '/review'}});
  assert.equal(result.mode,'dynamic_loopback_browser'); assert.equal(result.passed,false); assert.equal(result.overflowCount,2);
  assert.deepEqual(result.visualReviewNotes,['建议增加按钮与背景对比度。']); assert.equal(f.state.reviews.length,1);
  const payload = f.state.reviews[0]; assert.equal(payload.advisoryOnly,true);
  assert.equal(payload.mode,'dynamic_loopback_browser'); assert.equal(payload.screenshots.length,2);
  for (const shot of payload.screenshots) {
    const bytes = Buffer.from(shot.dataBase64,'base64'); assert.equal(bytes.length,shot.byteLength);
    assert.equal(createHash('sha256').update(bytes).digest('hex'),shot.sha256); assert.equal(bytes.subarray(1,4).toString(),'PNG');
    await fs.writeFile(path.join(output,`dynamic-review-${shot.width}.png`),bytes);
  }
  assert.ok(payload.issues.some(row => row.code === 'ELEMENT_OCCLUDED'));
  assert.ok(!JSON.stringify(result).includes('dataBase64'));
});

test('reviewer stays off by default and cannot fabricate a review without rendered screenshots',async t => {
  const f = await fixture(t); let calls=0;
  const result = await f.check({visualReviewer:()=>{calls++;return ['fabricated'];}});
  assert.equal(calls,0); assert.deepEqual(result.visualReviewNotes,['VLM 复核未执行：浏览器未产生真实截图。']);
  assert.equal(f.state.reviews.length,0);
});

test('optional callback notes are bounded and independent from deterministic pass/fail',async t => {
  const f = await fixture(t); let calls = 0;
  const result = await f.check({browserExecutablePath:chrome,visualReviewer:async (payload,{signal})=>{calls++;assert.equal(signal.aborted,false);assert.equal(payload.screenshots.length,2);payload.issues.push({code:'FAKE_FAILURE',severity:'error'});payload.viewports[0].overflow=true;return {passed:false,notes:[42,...Array(10).fill('x'.repeat(1000))]};}});
  assert.equal(result.passed,true); assert.equal(calls,1); assert.equal(result.visualReviewNotes.length,8);
  assert.ok(result.visualReviewNotes.every(note=>note.length===500));
  assert.equal(result.viewports[0].overflow,false); assert.equal(result.issues.some(row=>row.code==='FAKE_FAILURE'),false);
});

test('static browser review receives screenshots only when a trusted optional callback is configured',async t => {
  const f = await fixture(t); let payload;
  const result = await runUiVisualCheck({workspaceRoot:f.workspace,target:'index.html',browserExecutablePath:chrome,visualReviewer:value=>{payload=value;return ['静态页面间距建议'];}});
  assert.equal(result.mode,'static_file_browser'); assert.equal(result.passed,true);
  assert.equal(payload.mode,'static_file_browser'); assert.equal(payload.screenshots.length,2);
  assert.deepEqual(result.visualReviewNotes,['静态页面间距建议']); assert.equal(f.state.requests.length,0);
});

test('external reviewer endpoint cannot issue an external request or change a deterministic result',async t => {
  const f = await fixture(t);
  const result = await f.check({browserExecutablePath:chrome,visualReviewer:'http://169.254.169.254:8080/review'});
  assert.equal(result.mode,'dynamic_loopback_browser'); assert.equal(result.passed,true);
  assert.deepEqual(result.visualReviewNotes,['VLM 复核不可用；确定性 DOM 结果保持不变。']);
  assert.equal(f.state.reviews.length,0); assert.ok(f.state.requests.every(row=>row.method==='GET'));
});
