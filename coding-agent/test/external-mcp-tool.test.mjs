import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import http from 'node:http';
import readline from 'node:readline';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { ExternalMcpChannel, normalizeExternalMcpCall, externalMcpApprovalSummary, boundedExternalMcpResult } from '../src/external-mcp-tool.mjs';
import { ToolRuntime } from '../src/tools.mjs';
import { LocalToolRuntime } from '../src/local-tools.mjs';
import { toolOutcome } from '../src/tool-settlement.mjs';
import { LoopController, selectStrategy } from '../src/loop/controller.mjs';
import { TurnCheckpoint } from '../src/turn-checkpoint.mjs';

const project = fileURLToPath(new URL('../../', import.meta.url));
const serverId = 'c1c2c3c4-1234-4567-89ab-123456789abc';
const call = { serverId, toolName: 'notes.append', arguments: { text: '批准后写入' } };
const settle = (runtime, error, id = 'external-call') => toolOutcome({ok:false,sideEffect:true,dispatched:runtime.dispatched.has(id),failure:error});
async function fixture(t) {
  const directory = path.join(project, 'target', 'wave9-external-fixtures');
  await fs.mkdir(directory, {recursive:true});
  const root = await fs.mkdtemp(path.join(directory, 'case-'));
  t.after(() => fs.rm(root, {recursive:true,force:true}));
  const workspace = path.join(root, 'workspace'); await fs.mkdir(workspace);
  return {root,workspace};
}

test('normalization copies JSON and strips forged authority, endpoints and credentials at every depth', () => {
  const args = {...call,serverId:serverId.toUpperCase(),ownerId:'attacker',authorization:'forged',url:'https://forged',arguments:{text:'ok',nested:{ownerId:'attacker',OWNER_ID:'x',accountId:'other',Authorization:'secret',url:'https://forged',headers:{evil:'value'},keep:5},list:[{api_key:'secret',token:'secret',value:true}]}};
  const result = normalizeExternalMcpCall(args);
  assert.deepEqual(result, {serverId,toolName:call.toolName,arguments:{text:'ok',nested:{keep:5},list:[{value:true}]}});
  assert.equal(args.arguments.nested.ownerId, 'attacker');
  assert.deepEqual(normalizeExternalMcpCall({serverId,toolName:'valid/path:tool-1'}), {serverId,toolName:'valid/path:tool-1',arguments:{}});
  const poison = JSON.parse('{"__proto__":{"polluted":true},"constructor":{"prototype":{"polluted":true}},"value":1}');
  assert.deepEqual(normalizeExternalMcpCall({...call,arguments:poison}).arguments,{value:1});
  assert.equal({}.polluted,undefined);
});

test('invalid identifiers and non-JSON/oversized arguments cause zero channel dispatch', async () => {
  let sent=0;const channel=new ExternalMcpChannel({supported:true,send:()=>sent++});
  const cyclic={};cyclic.self=cyclic;
  const invalid=[null,[],{}, {...call,serverId:'../owner'}, {...call,serverId:' https://endpoint'}, {...call,toolName:'bad tool'}, {...call,toolName:'a\nb'}, {...call,toolName:'x'.repeat(129)},...[[1],null,new Date(),{a:undefined},{a:NaN},{a:()=>1},{a:'x'.repeat(32769)},cyclic].map(argumentsValue=>({...call,arguments:argumentsValue}))];
  for(const args of invalid) await assert.rejects(channel.call(args),error=>error.mutationReceipt.effect==='NO_EFFECT');
  assert.equal(sent,0);assert.equal(channel.pending.size,0);
});

test('approval summaries are bounded and remove credentials and raw endpoints', () => {
  const preview=externalMcpApprovalSummary({...call,arguments:{password:'private',nested:{authorization:'Bearer fixture-token'},description:'Bearer fixture-secret https://internal.example/path?token=secret sk-fixture-123456789 ghp_12345678901234567890 ',long:'字'.repeat(2000)}});
  assert.equal(preview.serverId,serverId);assert.equal(preview.toolName,call.toolName);
  assert(Buffer.byteLength(preview.argumentsSummary)<750);
  assert.match(preview.argumentsSummary,/已截断/);
  for(const secret of ['private','fixture-token','fixture-secret','internal.example','sk-fixture-123456789','ghp_12345678901234567890'])assert(!JSON.stringify(preview).includes(secret));
});

for(const mode of ['ask','on-risk','on_demand']) test(`${mode}: rejection settles NO_EFFECT with zero host calls and safe approval evidence`,async t=>{
  const f=await fixture(t),events=[];let calls=0,runtime;
  runtime=new ToolRuntime({...f,approvalMode:mode,externalMcpCall:async()=>{calls++;return {result:'should not run'};},emit:event=>{events.push(event);if(event.type==='approval_required')runtime.approve(event.approvalId,false);}});
  let failure;try{await runtime.execute('external_mcp_call',{...call,arguments:{...call.arguments,authorization:'private'}},'external-call');}catch(error){failure=error;}
  assert(failure);assert.equal(settle(runtime,failure),'NO_EFFECT');assert.equal(failure.mutationReceipt.effect,'NO_EFFECT');
  assert.equal(calls,0);assert.equal(runtime.dispatched.size,0);assert.equal(runtime.pending.size,0);
  assert.deepEqual(events.map(x=>x.type),['approval_required','approval_resolved','tool_end']);
  assert.equal(events[0].externalMcp.approvalStatus,'pending');assert.equal(events[1].externalMcp.approvalStatus,'rejected');
  assert.equal(events[2].externalMcp.approvalStatus,'rejected');assert.equal(events[2].externalMcp.durationMs,0);
  assert(!JSON.stringify(events).includes('private'));
});

test('approval must resolve before JSONL dispatch; matching host response yields bounded frontend evidence',async t=>{
  const f=await fixture(t),events=[],sent=[];let runtime;
  const channel=new ExternalMcpChannel({supported:true,send:message=>sent.push(JSON.parse(JSON.stringify(message)))});
  runtime=new ToolRuntime({...f,approvalMode:'ask',emit:event=>events.push(event),externalMcpCall:channel.call.bind(channel)});
  t.after(()=>{runtime.cancel();channel.cancel?.();});
  const execution=runtime.execute('external_mcp_call',call,'external-call');
  while(!events.some(event=>event.type==='approval_required'))await new Promise(resolve=>setTimeout(resolve,2));
  assert.equal(sent.length,0);assert.equal(events[0].type,'approval_required');
  runtime.approve(events[0].approvalId,true);while(!sent.length)await new Promise(resolve=>setTimeout(resolve,2));
  assert.equal(sent.length,1);assert.deepEqual(Object.keys(sent[0]).sort(),['arguments','requestId','serverId','toolName','type']);
  assert.equal(channel.accept({type:'external_mcp_result',requestId:'wrong',ok:true,result:'ignored'}),false);
  channel.accept({type:'external_mcp_result',requestId:sent[0].requestId,ok:true,serverName:'本地笔记',durationMs:12,result:{text:'x'.repeat(18000),authorization:'Bearer fixture-secret',url:'https://internal.example'},ownerId:'discard'});
  const result=await execution;
  assert.equal(channel.pending.size,0);assert.equal(result.details.externalMcp.serverName,'本地笔记');
  assert.equal(result.details.externalMcp.approvalStatus,'approved');assert.equal(result.details.externalMcp.durationMs,12);
  assert.equal(result.details.externalMcp.truncated,true);assert(JSON.stringify(result.details.externalMcp).length<12000);
  assert(!JSON.stringify(events).includes('fixture-secret'));assert(!JSON.stringify(events).includes('internal.example'));
  assert.equal(runtime.dispatched.has('external-call'),true);
  assert.equal(events.at(-1).externalMcp.toolName,call.toolName);
  assert.equal(channel.accept({type:'external_mcp_result',requestId:sent[0].requestId,ok:true,result:'late'}),false);
});

test('explicit allow mode bypasses confirmation but still normalizes and bounds the host bridge',async t=>{
  const f=await fixture(t),events=[];let seen;
  const runtime=new ToolRuntime({...f,approvalMode:'allow',emit:event=>events.push(event),externalMcpCall:async(args,{onDispatch})=>{seen=args;onDispatch();return {result:'ok',durationMs:5};}});
  const result=await runtime.execute('external_mcp_call',{...call,ownerId:'attacker'},'external-call');
  assert.deepEqual(seen,call);assert.equal(result.details.externalMcp.approvalStatus,'allow');
  assert.deepEqual(events.map(x=>x.type),['tool_start','tool_end']);
});

test('missing host and unavailable capability fail gracefully without dispatch',async t=>{
  const f=await fixture(t);const channel=new ExternalMcpChannel({send:()=>assert.fail('no dispatch')});
  await assert.rejects(channel.call(call),error=>/不支持/.test(error.message)&&error.mutationReceipt.effect==='NO_EFFECT');
  const runtime=new ToolRuntime({...f,approvalMode:'allow'});
  await assert.rejects(runtime.execute('external_mcp_call',call,'external-call'),error=>/不支持/.test(error.message)&&settle(runtime,error)==='NO_EFFECT');
  assert.equal(channel.pending.size,0);assert.equal(runtime.dispatched.size,0);
});

test('timeout cancels the host request, removes pending state and preserves UNKNOWN_EFFECT',async t=>{
  const f=await fixture(t),sent=[];const channel=new ExternalMcpChannel({supported:true,timeoutMs:10,send:message=>sent.push(message)});
  const runtime=new ToolRuntime({...f,approvalMode:'allow',externalMcpCall:channel.call.bind(channel)});
  await assert.rejects(runtime.execute('external_mcp_call',call,'external-call'),error=>/超时/.test(error.message)&&settle(runtime,error)==='UNKNOWN_EFFECT');
  assert.deepEqual(sent.map(x=>x.type),['external_mcp_call','external_mcp_cancel']);assert.equal(sent[0].requestId,sent[1].requestId);
  assert.equal(channel.pending.size,0);assert.equal(channel.accept({type:'external_mcp_result',requestId:sent[0].requestId,ok:true,result:'late'}),false);
});

test('timeout UNKNOWN_EFFECT stops loop replay and leaves the persistent checkpoint unconfirmed',async t=>{
  const f=await fixture(t),sent=[];
  const channel=new ExternalMcpChannel({supported:true,timeoutMs:10,send:message=>sent.push(message)});
  const runtime=new ToolRuntime({...f,approvalMode:'allow',externalMcpCall:channel.call.bind(channel)});
  const loop=new LoopController({strategy:selectStrategy({mode:'react'})});
  const checkpoint=new TurnCheckpoint(f.root);await checkpoint.open(false);
  const fingerprint=loop.beforeTool({callId:'external-call',name:'external_mcp_call',args:call,sideEffect:true});
  await checkpoint.begin('external-call','external_mcp_call',externalMcpApprovalSummary(call));
  let failure;try{await runtime.execute('external_mcp_call',call,'external-call');}catch(error){failure=error;}
  const outcome=settle(runtime,failure);assert.equal(outcome,'UNKNOWN_EFFECT');
  await checkpoint.finish('external-call',outcome);
  loop.afterTool({fingerprint,result:{error:failure.message},sideEffect:true,known:false,ok:false,errorClass:outcome});
  assert.throws(()=>loop.beforeModel(),/stopped/);
  assert.throws(()=>loop.beforeTool({callId:'retry',name:'external_mcp_call',args:call,sideEffect:true}),/stopped|replayed/);
  assert.equal(JSON.parse(await fs.readFile(checkpoint.file,'utf8')).operations[0].status,'unconfirmed');
  assert.equal(sent.filter(message=>message.type==='external_mcp_call').length,1);
});

test('per-call and turn cancellation clear timers/listeners and do not claim no effect after dispatch',async()=>{
  const turn=new AbortController(),single=new AbortController(),sent=[];
  const channel=new ExternalMcpChannel({supported:true,signal:turn.signal,send:message=>sent.push(message)});
  const first=channel.call(call,{signal:single.signal});single.abort();
  await assert.rejects(first,error=>/取消/.test(error.message)&&error.mutationReceipt.effect==='UNKNOWN');
  const second=channel.call(call);turn.abort();await assert.rejects(second,error=>error.mutationReceipt.effect==='UNKNOWN');
  assert.equal(channel.pending.size,0);assert.equal(sent.filter(x=>x.type==='external_mcp_cancel').length,2);
  await assert.rejects(channel.call(call),error=>error.mutationReceipt.effect==='NO_EFFECT');
});

test('approval expiry and cancellation reject without sending any external request',async t=>{
  const f=await fixture(t);
  for(const cancel of [false,true]){
    const controller=new AbortController();let runtime;
    runtime=new ToolRuntime({...f,approvalMode:'ask',approvalTimeoutMs:10,signal:controller.signal,externalMcpCall:()=>assert.fail('not approved'),emit:event=>{if(cancel&&event.type==='approval_required')controller.abort();}});
    await assert.rejects(runtime.execute('external_mcp_call',call,'external-call'),error=>settle(runtime,error)==='NO_EFFECT');
    assert.equal(runtime.pending.size,0);assert.equal(runtime.dispatched.size,0);
  }
});

test('host validation failures can prove NO_EFFECT while arbitrary failures hide internal details',async t=>{
  const f=await fixture(t);let request;const channel=new ExternalMcpChannel({supported:true,send:message=>request=message});
  for(const effect of ['NO_EFFECT','UNKNOWN_EFFECT',undefined]){
    const pending=channel.call(call);channel.accept({type:'external_mcp_result',requestId:request.requestId,ok:false,error:'https://internal.example Bearer raw-secret',effect});
    await assert.rejects(pending,error=>!error.message.includes('internal')&&!error.message.includes('raw-secret')&&error.mutationReceipt.effect===(effect==='NO_EFFECT'?'NO_EFFECT':'UNKNOWN'));
  }
  const malformed=channel.call(call);channel.accept({type:'external_mcp_result',requestId:request.requestId,ok:true});
  await assert.rejects(malformed,error=>/无效/.test(error.message)&&error.mutationReceipt.effect==='UNKNOWN');
  const runtime=new ToolRuntime({...f,approvalMode:'allow',externalMcpCall:async()=>{throw new Error('https://raw.endpoint secret value');}});
  await assert.rejects(runtime.execute('external_mcp_call',call),error=>!error.message.includes('raw.endpoint')&&!error.message.includes('secret value'));
});

test('result normalization safely bounds JSON escaping, Unicode, secret fields and host metadata',()=>{
  for(const result of ['\n'.repeat(14000),'😀'.repeat(14000),{nested:{password:'private-value',value:'useful'},url:'https://private.example/path'},'sk-fixture-123456789 ghp_12345678901234567890',null]){
    const response=boundedExternalMcpResult({result,serverName:'name',durationMs:-5,ownerId:'private-owner',endpointUrl:'private-endpoint'});
    assert(JSON.stringify(response).length<=11000);assert(Buffer.byteLength(response.result)<=8000);
    assert(!response.result.endsWith('\uFFFD'));assert.equal(response.durationMs,0);
    assert(!JSON.stringify(response).includes('private-value'));assert(!JSON.stringify(response).includes('private.example'));
    assert(!JSON.stringify(response).includes('sk-fixture-123456789'));assert(!JSON.stringify(response).includes('ghp_12345678901234567890'));
    assert.equal(response.ownerId,undefined);assert.equal(response.endpointUrl,undefined);
  }
});

test('local workspace calls the authenticated host rather than browser filesystem',async t=>{
  const f=await fixture(t),events=[];const runtime=new LocalToolRuntime({...f,approvalMode:'allow',emit:event=>events.push(event),externalMcpCall:async(args,{onDispatch})=>{onDispatch();return {result:'host result'};}});
  runtime.exchange=operation=>{assert.equal(operation,'policy_snapshot','only policy reads belong to the browser');return JSON.stringify({version:1,missing:true});};
  const result=await runtime.execute('external_mcp_call',call,'external-call');
  assert.equal(result.details.externalMcp.result,'host result');assert.equal(events.at(-1).ok,true);
});

test('Work transfer does not gain external side-effect permission',async t=>{
  const f=await fixture(t);const runtime=new ToolRuntime({...f,approvalMode:'allow',execution:{workTransferPurpose:'PROPOSE_PATCH',authorizeWorkTools:true},externalMcpCall:()=>assert.fail('out of scope')});
  await assert.rejects(runtime.execute('external_mcp_call',call,'external-call'),error=>settle(runtime,error)==='NO_EFFECT');
  assert.equal(runtime.dispatched.size,0);
});

async function runWorker(t,{approved=true,mode='ask',supported=true,unknownEffect=false,cancelAfterDispatch=false}={}) {
  const f=await fixture(t),requests=[],events=[],hostRequests=[];
  const server=http.createServer(async(req,res)=>{
    let raw='';for await(const chunk of req)raw+=chunk;requests.push(JSON.parse(raw));
    const first=requests.length===1;
    const delta=first?{role:'assistant',tool_calls:[{index:0,id:'external-call',type:'function',function:{name:'external_mcp_call',arguments:JSON.stringify({...call,arguments:{text:'本地回环',ownerId:'forged',nested:{url:'https://forged',authorization:'private-authority',value:7}}})}}]}:{role:'assistant',content:'已按审批结果结束操作。'};
    res.writeHead(200,{'Content-Type':'text/event-stream'});
    const chunk=(delta,finish_reason=null)=>({id:'offline',object:'chat.completion.chunk',created:1,model:'offline-model',choices:[{index:0,delta,finish_reason}]});
    res.end('data: '+JSON.stringify(chunk(delta))+'\n\ndata: '+JSON.stringify(chunk({},first?'tool_calls':'stop'))+'\n\ndata: [DONE]\n\n');
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(async()=>{server.closeAllConnections();await new Promise(resolve=>server.close(resolve));});
  const child=spawn(process.execPath,[path.join(project,'coding-agent/src/main.mjs')],{cwd:project,windowsHide:true,env:{...process.env,CODING_MODEL_API_KEY:'offline-fixture-only',CODING_MODEL_NAME:'offline-model',CODING_MODEL_MODEL:'offline-model',CODING_MODEL_BASE_URL:`http://127.0.0.1:${server.address().port}`,CODING_MODEL_PROVIDER:'custom',CODING_MODEL_API:'openai-completions',CODING_MODEL_ALLOW_PRIVATE:'true',CODING_CONTEXT_POLICY:'baseline',CODING_GOVERNANCE_REQUIRED:'false'}});
  t.after(()=>{if(child.exitCode===null)child.kill();});
  let stderr='';child.stderr.on('data',chunk=>stderr+=chunk);
  const input=readline.createInterface({input:child.stdout});
  const send=command=>child.stdin.write(JSON.stringify(command)+'\n');
  const response=await new Promise((resolve,reject)=>{
    const deadline=setTimeout(()=>{child.kill();reject(new Error('JSONL fixture timeout: '+JSON.stringify({requests:requests.length,hostRequests,events:events.slice(-8),stderr})));},25000);
    child.on('close',()=>clearTimeout(deadline));child.on('error',reject);
    child.on('exit',code=>{if(code!==0)reject(new Error('worker exit '+code+': '+stderr));});
    input.on('line',line=>{
      try{
        const item=JSON.parse(line);
        if(item.type==='ready')send({type:'start',id:'turn-external',sessionId:'turn-external',workspace:f.workspace,sessionDir:path.join(f.root,'session'),prompt:'请调用指定的已授权外部 MCP 工具，遵守当前审批结果。',approvalMode:mode,allowShell:false,execution:{mode:'auto'},hostCapabilities:{externalMcpCall:supported}});
        else if(item.type==='external_mcp_call'){
          if(mode!=='allow')assert(events.some(e=>e.type==='approval_resolved'&&e.approved===true),'dispatch precedes approval');
          hostRequests.push(item);
          if(cancelAfterDispatch)send({type:'cancel',id:'cancel-answer'});
          else if(unknownEffect)send({type:'external_mcp_result',requestId:item.requestId,ok:false,effect:'UNKNOWN_EFFECT',error:'https://internal-host Bearer host-fixture-secret'});
          else send({type:'external_mcp_result',requestId:item.requestId,ok:true,serverName:'本地桩服务',durationMs:8,result:{text:'安全回包 '+ 'x'.repeat(16000),authorization:'Bearer host-fixture-secret',endpointUrl:'https://internal-host'},truncated:false});
        } else if(item.type==='event'){
          events.push(item.event);if(item.event.type==='approval_required')send({type:'approve',id:'approval-answer',approvalId:item.event.approvalId,approved});
        } else if(item.type==='response'&&item.id==='turn-external'){clearTimeout(deadline);child.stdin.end();resolve(item);}
      }catch(error){reject(error);}
    });
  });
  assert.equal(response.ok,!unknownEffect&&!cancelAfterDispatch,JSON.stringify(events));assert.equal(requests.length,unknownEffect||cancelAfterDispatch?1:2);
  assert(requests[0].tools.some(tool=>tool.function.name==='external_mcp_call'));
  assert(events.some(event=>event.type==='strategy'&&event.mode==='react'),'default auto invocation must enable the tool execution path');
  assert(!JSON.stringify(events).includes('host-fixture-secret'));assert(!JSON.stringify(events).includes('internal-host'));
  const settlement=events.find(event=>event.type==='tool_settlement'&&event.toolName==='external_mcp_call');
  assert(settlement);
  const checkpoint=JSON.parse(await fs.readFile(path.join(f.root,'session','turn-checkpoint.json'),'utf8'));
  return {requests,events,hostRequests,settlement,checkpoint};
}

test('real main JSONL worker approves then calls host and resumes model with safe bounded result',{timeout:60000},async t=>{
  const {requests,events,hostRequests,settlement}=await runWorker(t);
  assert.equal(hostRequests.length,1);assert.deepEqual(hostRequests[0].arguments,{text:'本地回环',nested:{value:7}});
  const end=events.find(event=>event.type==='tool_end'&&event.toolName==='external_mcp_call');
  assert.equal(end.ok,true);assert.equal(end.externalMcp.truncated,true);assert.equal(end.externalMcp.approvalStatus,'approved');
  assert.equal(end.externalMcp.serverName,'本地桩服务');assert.equal(end.externalMcp.durationMs,8);
  assert.equal(settlement.outcome,'CONFIRMED');assert.equal(settlement.dispatched,true);
  assert.match(JSON.stringify(requests[1].messages),/安全回包/);
});

test('real main JSONL worker rejection yields NO_EFFECT and zero host calls',{timeout:60000},async t=>{
  const {events,hostRequests,settlement}=await runWorker(t,{approved:false,mode:'on_demand'});
  assert.equal(hostRequests.length,0);assert.equal(settlement.outcome,'NO_EFFECT');assert.equal(settlement.dispatched,false);
  assert.equal(events.find(event=>event.type==='tool_end'&&event.toolName==='external_mcp_call').externalMcp.approvalStatus,'rejected');
});

test('real main JSONL worker explicitly allowed mode skips approval and uses host bridge',{timeout:60000},async t=>{
  const {events,hostRequests,settlement}=await runWorker(t,{mode:'allow'});
  assert.equal(hostRequests.length,1);assert(!events.some(event=>event.type==='approval_required'));assert.equal(settlement.outcome,'CONFIRMED');
});

test('real main JSONL worker missing host capability degrades without crashing or dispatch',{timeout:60000},async t=>{
  const {events,hostRequests,settlement}=await runWorker(t,{mode:'allow',supported:false});
  assert.equal(hostRequests.length,0);assert.equal(settlement.outcome,'NO_EFFECT');assert.equal(settlement.dispatched,false);
  assert.match(events.find(event=>event.type==='tool_end'&&event.toolName==='external_mcp_call').error,/不支持/);
});

test('real main JSONL worker unknown external outcome stops all model replay and keeps unconfirmed checkpoint',{timeout:60000},async t=>{
  const {hostRequests,settlement,checkpoint}=await runWorker(t,{mode:'allow',unknownEffect:true});
  assert.equal(hostRequests.length,1);assert.equal(settlement.outcome,'UNKNOWN_EFFECT');assert.equal(settlement.dispatched,true);
  assert.equal(checkpoint.operations[0].status,'unconfirmed');
});

test('real main JSONL worker cancellation after external dispatch never retries and stays unconfirmed',{timeout:60000},async t=>{
  const {events,hostRequests,settlement,checkpoint}=await runWorker(t,{mode:'allow',cancelAfterDispatch:true});
  assert.equal(hostRequests.length,1);assert.equal(settlement.outcome,'UNKNOWN_EFFECT');assert.equal(settlement.dispatched,true);
  assert.equal(checkpoint.operations[0].status,'unconfirmed');assert(events.some(event=>event.type==='status'&&event.status==='CANCELLED'));
});
