import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import readline from 'node:readline';
import { spawn } from 'node:child_process';
import { createModelTransport, isPublicAddress } from '../src/model-transport.mjs';

const key = 'offline-byok-secret-123';
async function fixture(t, responder) {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), 'coding-provider-test-'));
  const workspace = path.join(root, 'workspace'); await fs.mkdir(workspace);
  const requests = [];
  const server = http.createServer(async (req,res) => {
    let raw = ''; for await (const chunk of req) raw += chunk;
    const request = { url: req.url, headers: req.headers, body: raw ? JSON.parse(raw) : {} }; requests.push(request);
    responder(request, res, requests.length);
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(async () => { server.closeAllConnections(); await new Promise(resolve => server.close(resolve)); await fs.rm(root, {recursive:true,force:true}); });
  return { root, workspace, requests, url: `http://127.0.0.1:${server.address().port}` };
}
async function run(f, overrides = {}, prompt = 'Please create provider.txt with the expected text.') {
  const child = spawn(process.execPath, ['src/main.mjs'], { cwd: path.resolve(import.meta.dirname, '..'), env: { ...process.env, CODING_MODEL_API_KEY:key, CODING_MODEL_NAME:'custom-model-v9', CODING_MODEL_BASE_URL:f.url, CODING_MODEL_ALLOW_PRIVATE:'true', ...overrides }, windowsHide:true });
  let stderr = '', stdout = ''; const events=[];
  child.stderr.on('data', x => { stderr += x; }); child.stdout.on('data', x => { stdout += x; });
  const lines = readline.createInterface({input:child.stdout});
  lines.on('line', line => {
    const e=JSON.parse(line); events.push(e);
    const send=command=>child.stdin.write(JSON.stringify(command)+'\n');
    if(e.type==='ready')send({type:'start',id:'turn',workspace:f.workspace,sessionDir:path.join(f.root,'session'),prompt,approvalMode:'allow',allowShell:false,execution:f.execution,...f.input});
    if(e.event?.type==='model_request')send({type:'model_permission',requestId:e.event.requestId,approved:f.allowModel!==false});
    if(e.event?.type==='work_permission_required')send({type:'work_permission',requestId:e.event.requestId,approved:f.workDecision===true});
    if(e.type==='response'&&e.id==='turn')child.stdin.end();
  });
  const timer = setTimeout(() => child.kill(), 30000);
  const code = await new Promise(resolve => child.once('close',resolve)); clearTimeout(timer);
  assert.equal(code,0,stderr); assert.ok(events.some(x=>x.type==='response'&&x.id==='turn'),stdout);
  return {events,stderr,stdout,ok:events.findLast(x=>x.type==='response'&&x.id==='turn').ok};
}
function openai(res, delta, finish='stop') {
  res.writeHead(200,{'Content-Type':'text/event-stream'});
  for(const [d,f] of [[delta,null],[{},finish]]) res.write(`data: ${JSON.stringify({id:'mock',object:'chat.completion.chunk',created:1,model:'custom-model-v9',choices:[{index:0,delta:d,finish_reason:f}]})}\n\n`);
  res.end('data: [DONE]\n\n');
}
function anthropic(res, action) {
  res.writeHead(200,{'Content-Type':'text/event-stream'});
  const send=(type,data)=>res.write(`event: ${type}\ndata: ${JSON.stringify({type,...data})}\n\n`);
  send('message_start',{message:{id:'msg_mock',type:'message',role:'assistant',model:'custom-model-v9',content:[],stop_reason:null,stop_sequence:null,usage:{input_tokens:10,output_tokens:0}}});
  if(action) {
    send('content_block_start',{index:0,content_block:{type:'tool_use',id:'toolu_mock',name:'write',input:{}}});
    send('content_block_delta',{index:0,delta:{type:'input_json_delta',partial_json:JSON.stringify({path:'provider.txt',content:'Claude native tool result'})}});
  } else {
    send('content_block_start',{index:0,content_block:{type:'text',text:''}});
    send('content_block_delta',{index:0,delta:{type:'text_delta',text:'Native Claude stream finished.'}});
  }
  send('content_block_stop',{index:0});
  send('message_delta',{delta:{stop_reason:action?'tool_use':'end_turn',stop_sequence:null},usage:{output_tokens:8}});
  send('message_stop',{}); res.end();
}
test('transfer purpose limits SDK tool exposure and rechecks grants before each actual action', {timeout:60000}, async t=>{
  const f=await fixture(t,(_req,res,n)=>{
    if(n===1)openai(res,{role:'assistant',tool_calls:[{index:0,id:'read-transfer',type:'function',function:{name:'read',arguments:'{"path":"source.txt"}'}}]},'tool_calls');
    else openai(res,{role:'assistant',content:'complete'});
  });
  await fs.writeFile(path.join(f.workspace,'source.txt'),'selected');
  f.execution={mode:'react',workTransferPurpose:'ANALYZE',authorizeWorkTools:true};
  f.workDecision=false;
  const stopped=await run(f);assert.equal(stopped.ok,false);assert.equal(f.requests.length,1);
  assert.deepEqual(f.requests[0].body.tools.map(item=>item.function.name).sort(),['knowledge_search','list','read','skill_lookup']);
  assert.deepEqual(stopped.events.map(row=>row.event).filter(row=>row?.type==='work_permission_required').map(row=>row.action),['READ']);
  assert.ok(!stopped.events.some(row=>row.event?.type==='tool_start'));
  const g=await fixture(t,(_req,res,n)=>n===1?openai(res,{role:'assistant',tool_calls:[{index:0,id:'write-transfer',type:'function',function:{name:'write',arguments:'{"path":"new.txt","content":"candidate"}'}}]},'tool_calls'):openai(res,{role:'assistant',content:'done'}));
  g.execution={mode:'react',workTransferPurpose:'PROPOSE_PATCH',authorizeWorkTools:true,allowWorkTests:true};
  g.workDecision=true;
  const ok=await run(g);assert.equal(ok.ok,true,ok.stdout);
  assert.equal(await fs.readFile(path.join(g.workspace,'new.txt'),'utf8'),'candidate');
  assert.deepEqual(g.requests[0].body.tools.map(item=>item.function.name).sort(),['edit','knowledge_search','list','read','skill_lookup','write']);
  assert.deepEqual(ok.events.map(row=>row.event).filter(row=>row?.type==='work_permission_required').map(row=>row.action),['PROPOSE_PATCH']);
});
test('a real SDK tool throw settles exactly once, and local admission denial sends no request', {timeout:60000}, async t=>{
  const f=await fixture(t,(_req,res,n)=>n===1?openai(res,{role:'assistant',tool_calls:[{index:0,id:'missing',type:'function',function:{name:'read',arguments:'{"path":"missing.js"}'}}]},'tool_calls'):openai(res,{role:'assistant',content:'No file found.'}));
  const first=await run(f);
  assert.equal(first.ok,true);
  const settled=first.events.map(row=>row.event).filter(row=>row?.type==='tool_settlement');
  assert.equal(settled.length,1);assert.equal(settled[0].outcome,'NO_EFFECT');assert.equal(settled[0].errorClass,'PATH_NOT_FOUND');
  f.allowModel=false;const before=f.requests.length;
  const denied=await run(f,{CODING_GOVERNANCE_REQUIRED:'true'});
  assert.equal(denied.ok,false);assert.equal(f.requests.length,before);
  const attempts=denied.events.map(row=>row.event).filter(row=>row?.type==='model_attempt');
  assert.deepEqual(attempts.map(row=>row.phase),['CREATED','LOCAL_REJECTED']);
  assert.equal(attempts[0].attemptId,attempts[1].attemptId);assert.equal(attempts[1].sent,false);
});

test('a truncated SDK tool stream preserves unknown billing and cannot dispatch a partial instruction or another request', {timeout:60000}, async t=>{
  const f=await fixture(t,(_req,res)=>{
    res.writeHead(200,{'Content-Type':'text/event-stream'});
    const delta={tool_calls:[{index:0,id:'partial',type:'function',function:{name:'write',arguments:'{"path":"provider.txt","content":"forbidden"}'}}]};
    res.write('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason:null}]})+'\n\n');
    setTimeout(()=>res.destroy(),60);
  });
  const result=await run(f);
  assert.equal(result.ok,false);assert.equal(f.requests.length,1);
  await assert.rejects(fs.stat(path.join(f.workspace,'provider.txt')),{code:'ENOENT'});
  const events=result.events.map(row=>row.event).filter(Boolean);
  assert.deepEqual(events.filter(row=>row.type==='model_attempt').map(row=>row.phase),['CREATED','DISPATCHED','RESPONSE_HEADERS','STREAM_INTERRUPTED']);
  assert.ok(events.some(row=>row.type==='model_usage'&&row.status==='UNKNOWN'&&row.inputTokens===null));
  assert.ok(!events.some(row=>row.type==='tool_start'));
});

test('root attempt budget rejects the next pi request before dispatch while retaining a confirmed write', {timeout:60000}, async t=>{
  const f=await fixture(t,(_req,res)=>openai(res,{role:'assistant',tool_calls:[{index:0,id:'one',type:'function',function:{name:'write',arguments:'{"path":"saved.txt","content":"saved"}'}}]},'tool_calls'));
  f.execution={mode:'react',identity:{accountId:'owner',projectId:'project',sessionId:'session',taskId:'attempt',agentId:'agent'},limits:{maxRequests:1,maxTokens:1000000}};
  const result=await run(f);
  assert.equal(result.ok,false);assert.equal(f.requests.length,1);
  assert.equal(await fs.readFile(path.join(f.workspace,'saved.txt'),'utf8'),'saved');
  const rows=result.events.map(row=>row.event).filter(Boolean);
  const attempts=rows.filter(row=>row.type==='model_attempt');
  assert.equal(new Set(attempts.map(row=>row.attemptId)).size,2);
  assert.equal(attempts.at(-1).phase,'LOCAL_REJECTED');
  assert.equal(attempts.at(-1).reason,'BUDGET_LIMIT');
  assert.equal(rows.filter(row=>row.type==='tool_settlement'&&row.outcome==='CONFIRMED').length,1);
});

test('declared checks remain unverified after a normal final reply without fix wording or tool calls', {timeout:60000}, async t=>{
  for(const mode of ['auto','direct']){
    const f=await fixture(t,(_req,res)=>openai(res,{role:'assistant',content:'The estimate is available.'}));
    f.execution={mode,verificationObligations:[{runner:'pytest',target:'test_total.py',role:'required'}]};
    const runResult=await run(f,{},'请给我结论。');
    assert.equal(runResult.ok,true,runResult.stdout);
    const evidence=runResult.events.map(row=>row.event).filter(row=>row?.type==='repair_verification').at(-1);
    assert.equal(evidence.scope,'declared_obligations');
    assert.equal(evidence.status,'UNVERIFIED');
    assert.deepEqual(evidence.obligations.map(row=>[row.target,row.status]),[['test_total.py','UNVERIFIED']]);
    assert.equal(f.requests.length,1);
  }
});

test('native Anthropic Messages SDK tool loop, SSE and persisted conversation', {timeout:60000}, async t=>{
  const f=await fixture(t,(_request,res,n)=>anthropic(res,n===1));
  const first=await run(f,{CODING_MODEL_API:'anthropic-messages'});
  assert.equal(first.ok,true,first.stdout); assert.equal(await fs.readFile(path.join(f.workspace,'provider.txt'),'utf8'),'Claude native tool result');
  assert.ok(first.events.some(x=>x.event?.type==='text_delta'&&x.event.delta.includes('Native Claude')));
  assert.equal(f.requests.length,2); assert.equal(new URL(f.requests[0].url,f.url).pathname,'/v1/messages');
  assert.equal(f.requests[0].headers['x-api-key'],key); assert.equal(f.requests[0].headers.authorization,undefined);
  assert.equal(f.requests[0].body.model,'custom-model-v9');
  assert.ok(f.requests[1].body.messages.some(x=>x.role==='user'&&x.content.some?.(c=>c.type==='tool_result')));
  const second=await run(f,{CODING_MODEL_API:'anthropic-messages'},'What file did you create?'); assert.equal(second.ok,true,second.stdout);
  assert.ok(JSON.stringify(f.requests.at(-1).body.messages).includes('Please create provider.txt'));
});
test('OpenAI-compatible complete root, /v1 and custom prefix URLs are preserved', {timeout:60000}, async t=>{
  const f=await fixture(t,(_request,res)=>openai(res,{role:'assistant',content:'ok'}));
  for(const prefix of ['', '/v1', '/gateway/provider/deepseek/v1']) {
    const result=await run(f,{CODING_MODEL_BASE_URL:f.url+prefix}); assert.equal(result.ok,true,result.stdout);
    assert.equal(f.requests.at(-1).url,prefix+'/chat/completions'); assert.equal(f.requests.at(-1).body.model,'custom-model-v9');
    assert.equal(f.requests.at(-1).headers.authorization,'Bearer '+key);
    assert.equal(f.requests.at(-1).body.temperature,undefined);
  }
});
test('DeepSeek and Kimi reasoning_content survive tool-result replay without forced sampling', {timeout:60000}, async t=>{
  for(const provider of ['deepseek','kimi']) {
    const f=await fixture(t,(_request,res,n)=>n===1 ? openai(res,{role:'assistant',reasoning_content:'reasoning supplied by test provider',tool_calls:[{index:0,id:'call_mock',type:'function',function:{name:'write',arguments:JSON.stringify({path:'provider.txt',content:provider})}}]},'tool_calls') : openai(res,{role:'assistant',content:'done'}));
    const result=await run(f,{CODING_MODEL_PROVIDER:provider}); assert.equal(result.ok,true,result.stdout);
    const replay=f.requests[1].body.messages.find(x=>x.role==='assistant'&&x.tool_calls);
    assert.equal(replay.reasoning_content,'reasoning supplied by test provider'); assert.equal(replay.content,'');
    for(const r of f.requests) { assert.equal(r.body.temperature,undefined); assert.equal(r.body.thinking,undefined); assert.equal(r.body.reasoning_effort,undefined); assert.ok(r.body.max_tokens>0); }
  }
});
test('wrong credentials never leak echoed key into protocol, diagnostics or pi JSONL', {timeout:60000}, async t=>{
  for(const api of ['openai-completions','anthropic-messages']) {
    const f=await fixture(t,(_request,res)=>{ res.writeHead(401,{'Content-Type':'application/json'}); res.end(JSON.stringify({type:'error',error:{type:'authentication_error',message:'Invalid API key '+key}})); });
    const result=await run(f,{CODING_MODEL_API:api}); assert.equal(result.ok,false); assert.equal(f.requests.length,1);
    assert.ok(result.stdout.includes('[redacted]')); assert.ok(!result.stdout.includes(key)); assert.ok(!result.stderr.includes(key));
    await assertStoredRedaction(path.join(f.root,'session'));
  }
});
test('redirects cannot forward BYOK credentials to another endpoint', {timeout:60000}, async t=>{
  const sink=await fixture(t,(_request,res)=>openai(res,{role:'assistant',content:'unexpected'}));
  const source=await fixture(t,(_request,res)=>{res.writeHead(307,{Location:sink.url+'/stolen'});res.end();});
  const result=await run(source); assert.equal(result.ok,false); assert.equal(source.requests.length,1); assert.equal(sink.requests.length,0); assert.ok(!result.stdout.includes(key));
});
test('private IPv4/IPv6 and DNS rebinding destinations fail before a connection', async t=>{
  for(const address of ['127.0.0.1','10.0.0.1','169.254.169.254','100.64.0.1','::1','::ffff:127.0.0.1','2001:db8::1','2002:7f00:1::']) assert.equal(isPublicAddress(address),false,address);
  assert.equal(isPublicAddress('8.8.8.8'),true); assert.equal(isPublicAddress('2606:4700:4700::1111'),true);
  const f=await fixture(t,(_request,res)=>{res.end('unexpected');});
  const direct=createModelTransport(f.url,{apiKey:key}); t.after(()=>direct.close()); await assert.rejects(direct.fetch(f.url),/public IP|HTTPS/); assert.equal(f.requests.length,0);
  let lookups=0;
  const rebound=createModelTransport('https://public.example',{apiKey:key,resolveHost:async()=>{lookups++;return [{address:'127.0.0.1',family:4}];}}); t.after(()=>rebound.close());
  await assert.rejects(rebound.fetch('https://public.example')); assert.equal(lookups,1); assert.equal(f.requests.length,0);
});
test('unknown API fails before model HTTP requests', async t=>{
  const f=await fixture(t,(_request,res)=>res.end()); const result=await run(f,{CODING_MODEL_API:'untrusted-api'});
  assert.equal(result.ok,false); assert.match(result.stdout,/Unsupported coding model API/); assert.equal(f.requests.length,0);
});



test('provider echoed secret split across SSE deltas is redacted before UI and session persistence', async t=>{
  const f=await fixture(t,(_request,res)=>{
    res.writeHead(200,{'Content-Type':'text/event-stream'});
    const parts=['Echo '+key.slice(0,9),key.slice(9)+' completed'];
    for(const content of parts) res.write(`data: ${JSON.stringify({id:'echo',object:'chat.completion.chunk',created:1,model:'custom-model-v9',choices:[{index:0,delta:{content},finish_reason:null}]})}\n\n`);
    res.write(`data: ${JSON.stringify({id:'echo',object:'chat.completion.chunk',created:1,model:'custom-model-v9',choices:[{index:0,delta:{},finish_reason:'stop'}]})}\n\n`);res.end('data: [DONE]\n\n');
  });
  const result=await run(f); assert.equal(result.ok,true,result.stdout);
  const displayed=result.events.filter(x=>x.event?.type==='text_delta').map(x=>x.event.delta).join('');
  assert.equal(displayed,'Echo [redacted] completed');
  await assertStoredRedaction(path.join(f.root,'session'));
});

test('production JSONL admission denies HTTP and then allows one separately accounted request', {timeout:60000}, async t=>{
  const f=await fixture(t,(_request,res)=>openai(res,{role:'assistant',content:'approved'}));
  f.allowModel=false;const denied=await run(f,{CODING_GOVERNANCE_REQUIRED:'true'});
  assert.equal(denied.ok,false);assert.equal(f.requests.length,0);
  f.allowModel=true;const allowed=await run(f,{CODING_GOVERNANCE_REQUIRED:'true'});
  assert.equal(allowed.ok,true,allowed.stdout);assert.equal(f.requests.length,1);
  const admission=allowed.events.find(x=>x.event?.type==='model_request').event;
  const usage=allowed.events.find(x=>x.event?.type==='model_usage').event;
  assert.equal(usage.requestId,admission.requestId);assert.equal(usage.inputTokens,null);assert.equal(usage.outputTokens,null);assert.equal(usage.status,'SUCCEEDED');
});

async function assertStoredRedaction(directory) {
  for (const entry of await fs.readdir(directory, { withFileTypes: true })) {
    const location = path.join(directory, entry.name);
    if (entry.isDirectory()) await assertStoredRedaction(location);
    else assert.ok(!(await fs.readFile(location, 'utf8')).includes(key), entry.name);
  }
}

// Regression: a length-limited reasoning response previously emitted SUCCEEDED.
test('truncated and empty final replies fail without automatic retry or false success', {timeout:60000}, async t=>{
  for (const example of [{delta:{role:'assistant',reasoning_content:'fixture thought'},finish:'length'}, {delta:{role:'assistant',content:'partial text'},finish:'length'}, {delta:{role:'assistant',content:''},finish:'stop'}]) {
    const f=await fixture(t,(_request,res)=>openai(res,example.delta,example.finish));
    const result=await run(f);
    assert.equal(result.ok,false,result.stdout);
    assert.ok(result.events.some(x=>x.event?.type==='status'&&x.event.status==='FAILED'));
    assert.equal(result.events.some(x=>x.event?.type==='status'&&x.event.status==='SUCCEEDED'),false);
    assert.equal(f.requests.length,1,'truncation must not automatically resend paid requests');
    assert.deepEqual(await fs.readdir(f.workspace),[]);
  }
});
test('truncation after a successful write preserves the file but reports failed turn', {timeout:60000},async t=>{
  const f=await fixture(t,(_request,res,n)=>n===1?openai(res,{role:'assistant',tool_calls:[{index:0,id:'call_saved',type:'function',function:{name:'write',arguments:JSON.stringify({path:'provider.txt',content:'saved before truncation'})}}]},'tool_calls'):openai(res,{role:'assistant',reasoning_content:'fixture thought'},'length'));
  const result=await run(f);assert.equal(result.ok,false,result.stdout);
  assert.equal(await fs.readFile(path.join(f.workspace,'provider.txt'),'utf8'),'saved before truncation');
  assert.equal(f.requests.length,2);assert.equal(result.events.some(x=>x.event?.type==='status'&&x.event.status==='SUCCEEDED'),false);
});


test('DeepSeek v4 alias through compatible gateway sends full coding budget and reasoning replay', {timeout:60000}, async t=>{
  const f=await fixture(t,(_request,res,n)=>n===1 ? openai(res,{role:'assistant',reasoning_content:'fixture reasoning',tool_calls:[{index:0,id:'call_v4',type:'function',function:{name:'write',arguments:JSON.stringify({path:'provider.txt',content:'v4'})}}]},'tool_calls') : openai(res,{role:'assistant',content:'done'}));
  const result=await run(f,{CODING_MODEL_PROVIDER:'openai-compatible',CODING_MODEL_NAME:'deepseek-v4.1-flash-1017',CODING_OUTPUT_CEILING:'65536',CODING_MODEL_REASONING_EFFORT:'high'});
  assert.equal(result.ok,true,result.stdout);
  for(const r of f.requests){assert.equal(r.body.max_tokens,65536);assert.equal(r.body.thinking.type,'enabled');assert.equal(r.body.reasoning_effort,'high');}
  assert.equal(f.requests[1].body.messages.find(x=>x.role==='assistant'&&x.tool_calls).reasoning_content,'fixture reasoning');
});

test('DeepSeek production ceiling permits 256K on the wire with 1M context', {timeout:60000}, async t=>{
  const f=await fixture(t,(_request,res)=>openai(res,{role:'assistant',content:'Budget verified.'}));
  const result=await run(f,{CODING_MODEL_PROVIDER:'openai-compatible',CODING_MODEL_NAME:'deepseek-v4.1-flash-1017',CODING_OUTPUT_CEILING:'256000'},'Reply with Budget verified. Do not use tools.');
  assert.equal(result.ok,true,result.stdout);
  assert.equal(f.requests.length,1);
  assert.equal(f.requests[0].body.max_tokens,256000);
  const budget=result.events.find(x=>x.event?.type==='context'&&x.event.maxOutputTokens)?.event;
  assert.equal(budget.contextWindow,1000000);
  assert.equal(budget.maxOutputTokens,256000);
});


test('screenshot payloads use native OpenAI and Anthropic blocks; text models receive OCR only', {timeout:60000}, async t=>{
  const data='iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4z8DwHwAFAAH/iZk9HQAAAABJRU5ErkJggg==';
  for(const api of ['openai-completions','anthropic-messages']) {
    const f=await fixture(t,(_req,res)=>api==='anthropic-messages'?anthropic(res,false):openai(res,{role:'assistant',content:'screenshot received'}));
    f.input={images:[{id:'screenshot-1',name:'error.png',mime:'image/png',width:1,height:1}],imagePayloads:[{id:'screenshot-1',mime:'image/png',data}],visionSupported:true};
    const result=await run(f,{CODING_MODEL_API:api},'Inspect the screenshot.'); assert.equal(result.ok,true,result.stdout);
    const content=f.requests[0].body.messages.findLast(message=>message.role==='user').content;
    const image=content.find(block=>block.type===(api==='anthropic-messages'?'image':'image_url'));
    assert.ok(image); assert.equal(api==='anthropic-messages'?image.source.data:image.image_url.url,'image_url'===image.type?'data:image/png;base64,'+data:data);
    f.input.visionSupported=false; f.input.imageContext='OCR fallback: TypeError at line 8';
    const textOnly=await run(f,{CODING_MODEL_API:api},'Use OCR text only.'); assert.equal(textOnly.ok,true,textOnly.stdout);
    const wire=JSON.stringify(f.requests.at(-1).body.messages);
    assert.ok(wire.includes('OCR fallback: TypeError at line 8')); assert.ok(!wire.includes(data)); assert.ok(!wire.includes('image_url'));
  }
});

test('SDK executes a complete before/fix/after visual-check loop against a local mock provider', {timeout:60000},async t=>{
  const fixed='<meta name="viewport" content="width=device-width,initial-scale=1"><div style="width:900px;max-width:100%">fixed</div><script>const value = 1;</script>';
  const operations=[['ui_visual_check',{target:'index.html',phase:'before'}],['write',{path:'index.html',content:fixed}],['ui_visual_check',{target:'index.html',phase:'after'}]];
  const f=await fixture(t,(_req,res,n)=>n<=operations.length?openai(res,{role:'assistant',tool_calls:[{index:0,id:'visual-'+n,type:'function',function:{name:operations[n-1][0],arguments:JSON.stringify(operations[n-1][1])}}]},'tool_calls'):openai(res,{role:'assistant',content:'Visual audit passed with static limitations.'}));
  await fs.writeFile(path.join(f.workspace,'index.html'),'<meta name="viewport"><div style="width:900px">broken</div><script>const = ;</script>');
  const result=await run(f,{CODING_UI_VISUAL_BROWSER:'off'},'Fix the local HTML mobile layout and inline script.');
  assert.equal(result.ok,true,result.stdout);
  const events=result.events.map(row=>row.event).filter(row=>row?.type==='visual_check');
  assert.deepEqual(events.map(row=>[row.phase,row.passed,row.overflowCount,row.consoleErrorCount]),[['before',false,1,2],['after',true,0,0]]);
  assert.ok(events.every(row=>row.engine==='static_dom_audit'));
  assert.ok(f.requests[0].body.tools.some(tool=>tool.function.name==='ui_visual_check'));
  assert.equal(await fs.readFile(path.join(f.workspace,'index.html'),'utf8'),fixed);
});
