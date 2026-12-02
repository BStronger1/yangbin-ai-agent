import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { runUiVisualCheck } from '../src/ui-visual-check.mjs';
import { ToolRuntime } from '../src/tools.mjs';
import { RepairVerification } from '../src/repair-verification.mjs';
import { createLocalExecutor } from '../src/teams/local-executor.mjs';
import { prepareCodingImages, codingRequestInputReservation } from '../src/coding-images.mjs';

const valid = '<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1"><style>.panel{width:900px;max-width:100%}</style><div class="panel">fixed</div><script>const done = true;</script>';
async function fixture(t, html = valid) {
  const root = await fs.mkdtemp(path.join(os.tmpdir(),'coding-ui-'));
  const workspace = path.join(root,'workspace');
  await fs.mkdir(workspace); await fs.writeFile(path.join(workspace,'index.html'),html);
  t.after(() => fs.rm(root,{recursive:true,force:true}));
  return {root, workspace, check:options => runUiVisualCheck({workspaceRoot:workspace,target:'index.html',browserExecutablePath:false,...options})};
}

test('static audit is always available, deterministic and honest about unmeasured rendering',async t => {
  const f = await fixture(t);
  const result = await f.check();
  assert.equal(result.passed,true); assert.equal(result.engine,'static_dom_audit');
  assert.deepEqual(result.viewports.map(row=>row.width),[1440,390]);
  assert.deepEqual(await f.check(),result);
  assert.match(result.summary,/no rendered geometry/);
  const unavailable = await f.check({browserExecutablePath:path.join(f.root,'missing-chromium')});
  assert.equal(unavailable.engine,'static_dom_audit'); assert.equal(unavailable.passed,true);
});

test('visual target rejects traversal, absolute paths, URLs, protected files and non-HTML',async t => {
  const f = await fixture(t);
  await fs.mkdir(path.join(f.workspace,'.git')); await fs.writeFile(path.join(f.workspace,'.git','secret.html'),valid);
  await fs.writeFile(path.join(f.workspace,'plain.txt'),valid);
  for (const target of ['../index.html','nested/../index.html','/etc/index.html','C:/index.html','C:\\index.html','https://example.org/index.html','http://127.0.0.1/index.html','file:///index.html','.git/secret.html','.env/index.html','plain.txt','index.html\0']) await assert.rejects(f.check({target}),undefined,target);
});

test('visual target rejects linked files and linked directories without requiring Chromium',async t => {
  const f = await fixture(t);
  await fs.link(path.join(f.workspace,'index.html'),path.join(f.workspace,'linked.html'));
  await assert.rejects(f.check({target:'linked.html'}),/Linked/);
  // Junctions do not require Windows developer-mode symlink privileges.
  const outside = path.join(f.root,'outside'); await fs.mkdir(outside); await fs.writeFile(path.join(outside,'index.html'),valid);
  await fs.symlink(outside,path.join(f.workspace,'alias'),process.platform === 'win32' ? 'junction' : 'dir');
  await assert.rejects(f.check({target:'alias/index.html'}),/Linked/);
});

test('static audit finds missing viewport, mobile fixed width, broken images and syntax without execution',async t => {
  const f = await fixture(t,'<style>.panel{width:900px}.unused{min-width:2000px}</style><div class="panel">problem</div><img src=""><img src="absent.png"><script>const = ;</script><script>globalThis.__visualExecuted=true;</script>');
  const result = await f.check({phase:'before'});
  assert.equal(result.passed,false); assert.equal(result.phase,'before');
  assert.equal(result.overflowCount,1); assert.equal(result.brokenImageCount,4); assert.equal(result.consoleErrorCount,2);
  assert.equal(result.viewports[0].overflow,false); assert.equal(result.viewports[1].overflowPx,510);
  for (const code of ['MISSING_VIEWPORT','HORIZONTAL_OVERFLOW','BROKEN_IMAGE','SCRIPT_SYNTAX_ERROR']) assert.ok(result.issues.some(item=>item.code===code),code);
  assert.equal(globalThis.__visualExecuted,undefined);
});

test('static audit resolves local images safely and honors basic media overrides and max-width',async t => {
  const f = await fixture(t);
  await fs.mkdir(path.join(f.workspace,'page')); await fs.writeFile(path.join(f.workspace,'page','ok.png'),'image-fixture');
  await fs.writeFile(path.join(f.workspace,'page','responsive.htm'),'<meta name="viewport"><style>.panel{width:900px}@media(max-width:600px){.panel{width:100%}}</style><div class="panel"></div><img src="ok.png">');
  assert.equal((await f.check({target:'page/responsive.htm'})).passed,true);
  await fs.writeFile(path.join(f.workspace,'page','responsive.htm'),'<meta name="viewport"><div style="min-width:600px"></div><img src="https://example.org/a.png"><img src="../secret.png">');
  const result = await f.check({target:'page/responsive.htm'});
  assert.equal(result.overflowCount,1); assert.equal(result.brokenImageCount,4);
});

test('before -> HTML repair -> after closes the visual loop with no write approval or stale code verification',async t => {
  const f = await fixture(t,'<meta name="viewport"><div style="width:900px">broken</div><script>const = ;</script>');
  const events=[];
  const runtime = new ToolRuntime({workspace:f.workspace,approvalMode:'ask',emit:event=>events.push(event)});
  await runtime.init();
  const verification = new RepairVerification(()=>{}); runtime.verification=verification;
  const original = JSON.stringify(verification.latest);
  const oldFlag=process.env.CODING_UI_VISUAL_BROWSER; process.env.CODING_UI_VISUAL_BROWSER='off';
  t.after(()=>{if(oldFlag===undefined)delete process.env.CODING_UI_VISUAL_BROWSER;else process.env.CODING_UI_VISUAL_BROWSER=oldFlag;});
  const before = (await runtime.execute('ui_visual_check',{target:'index.html',phase:'before'})).details.visualCheck;
  assert.equal(before.passed,false); assert.equal(before.overflowCount,1); assert.equal(before.consoleErrorCount,2);
  await fs.writeFile(path.join(f.workspace,'index.html'),valid);
  const after = (await runtime.execute('ui_visual_check',{target:'index.html',phase:'after'})).details.visualCheck;
  assert.equal(after.passed,true); assert.equal(after.overflowCount,0); assert.equal(after.consoleErrorCount,0); assert.equal(after.brokenImageCount,0);
  assert.deepEqual(events.filter(event=>event.type==='visual_check').map(event=>[event.phase,event.passed]),[['before',false],['after',true]]);
  assert.equal(events.some(event=>event.type==='approval_required'),false);
  assert.equal(JSON.stringify(verification.latest),original);
});

test('visual inputs and work bounds are validated',async t => {
  const f=await fixture(t);
  for (const options of [{viewports:[]},{viewports:[0]},{viewports:[390.5]},{viewports:[10000]},{phase:'maybe'}]) await assert.rejects(f.check(options));
  await fs.writeFile(path.join(f.workspace,'big.html'),'x'.repeat(1024*1024+1));
  await assert.rejects(f.check({target:'big.html'}),/1 MiB/);
});

const png = Buffer.from([137,80,78,71,13,10,26,10]).toString('base64');
test('controlled coding attachments support vision or safe text-only fallback',()=>{
  const input={images:[{id:'img-1',name:'error.png',mime:'image/png',width:10,height:10}],imagePayloads:[{id:'img-1',mime:'image/png',data:png}],imageContext:'OCR: TypeError line 8'};
  const native=prepareCodingImages({...input,visionSupported:true});
  assert.deepEqual(native.images,[{type:'image',mimeType:'image/png',data:png}]); assert.equal(native.mode,'native_vision');
  for(const visionSupported of [false,undefined,'true']) {
    const text=prepareCodingImages({...input,visionSupported});
    assert.deepEqual(text.images,[]); assert.match(text.summary,/TypeError line 8/); assert.ok(!text.summary.includes(png));
  }
  assert.match(prepareCodingImages({images:input.images}).summary,/本轮未向模型提供图片字节/);
  assert.throws(()=>prepareCodingImages({...input,images:[input.images[0],input.images[0]]}),/unique/);
  assert.throws(()=>prepareCodingImages({...input,visionSupported:true,imagePayloads:[{id:'img-1',mime:'image/png',data:'https://example.org/a.png'}]}),/Invalid/);
  assert.throws(()=>prepareCodingImages({...input,visionSupported:true,imagePayloads:[{id:'another',mime:'image/png',data:png}]}),/Invalid/);
});


test('local team execution forwards only controlled vision input and preserves existing no-image input',async()=>{
  const requests=[];
  const runAgent=async(input,options)=>{requests.push(input);options.emit({type:'text_delta',delta:'done'});};
  const arguments_={identity:{taskId:'child'},permissions:['read'],writePaths:[],role:'manager',prompt:'Review screenshot',inputs:[],workspace:'trusted-workspace',sessionDir:'trusted-session',signal:new AbortController().signal};
  const without=createLocalExecutor({runAgent}); await without.execute(arguments_);
  assert.equal(requests[0].images,undefined);assert.equal(requests[0].imagePayloads,undefined);
  const visionInput={images:[{id:'img-1',name:'a.png'}],imagePayloads:[{id:'img-1',mime:'image/png',data:png}],imageContext:'OCR details',visionSupported:true,workspace:'unsafe',execution:{permissions:['bash']},apiKey:'never-forward'};
  const withImages=createLocalExecutor({runAgent,visionInput});await withImages.execute(arguments_);
  assert.deepEqual(requests[1].images,visionInput.images);assert.deepEqual(requests[1].imagePayloads,visionInput.imagePayloads);assert.equal(requests[1].visionSupported,true);
  assert.equal(requests[1].workspace,'trusted-workspace');assert.equal(requests[1].execution,undefined);assert.equal(requests[1].apiKey,undefined);
});


test('static CSS subset respects selector specificity, important and bounded nesting',async t=>{
 const f=await fixture(t,'<meta name="viewport"><style>.panel{width:900px}div{width:100%}</style><div class="panel"></div>');
 assert.equal((await f.check()).overflowCount,1);
 await fs.writeFile(path.join(f.workspace,'index.html'),'<meta name="viewport"><style>.panel{width:900px}div{width:100%!important}</style><div class="panel" style="width:900px"></div>');
 assert.equal((await f.check()).overflowCount,0);
 await fs.writeFile(path.join(f.workspace,'index.html'),'<meta name="viewport"><style>'+('@media (max-width:600px){'.repeat(34))+'.panel{width:900px}'+('}'.repeat(34))+'</style><div class="panel"></div>');
 await assert.rejects(f.check(),/nesting/);
});


test('native image reservations preserve text accounting and budget three normalized images',()=>{
 const text={max_tokens:8000,messages:[{role:'user',content:'??? original bytes'},{role:'assistant',content:[{type:'text',text:'more text'}]}]};
 const raw=JSON.stringify(text,null,2);
 assert.equal(codingRequestInputReservation(raw,text),Buffer.byteLength(raw));
 const bytes=Buffer.alloc(512*1024,0);Buffer.from([137,80,78,71,13,10,26,10]).copy(bytes);
 const data=bytes.toString('base64');
 for(const api of ['openai','anthropic']) {
   const image=api==='openai'?{type:'image_url',image_url:{url:'data:image/png;base64,'+data}}:{type:'image',source:{type:'base64',media_type:'image/png',data}};
   const request={max_tokens:8000,messages:[{role:'user',content:[image]},{role:'assistant',content:'previous turn'},{role:'user',content:[image,image]}]};
   const body=JSON.stringify(request);
   const reservation=codingRequestInputReservation(body,request);
   assert.equal(reservation,Buffer.byteLength(body)-3*data.length+3*16000);
   assert.ok(reservation+8000<1000000,'three images plus output must fit the existing root budget');
 }
 const invalid=[{type:'other',image_url:{url:'data:image/png;base64,'+data}},{type:'image_url',image_url:{url:'https://example.org/image.png'}},{type:'image',source:{type:'base64',media_type:'image/gif',data}},{type:'image',source:{type:'base64',media_type:'image/png',data:'abcd'}},{type:'image_url',image_url:{url:'data:image/png;base64,'+Buffer.alloc(512*1024+1).toString('base64')}}];
 for(const block of invalid){const request={messages:[{role:'user',content:[block]}]};const body=JSON.stringify(request);assert.equal(codingRequestInputReservation(body,request),Buffer.byteLength(body));}
 const ordinary={messages:[{role:'user',content:[{type:'text',text:'data:image/png;base64,'+data}]}],extra:{type:'image_url',image_url:{url:'data:image/png;base64,'+data}}};
 const body=JSON.stringify(ordinary);assert.equal(codingRequestInputReservation(body,ordinary),Buffer.byteLength(body));
});
