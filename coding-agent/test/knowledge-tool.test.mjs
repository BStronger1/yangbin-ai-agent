import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import http from 'node:http';
import readline from 'node:readline';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { KnowledgeSearchChannel, normalizeKnowledgeQuery, boundedKnowledgeResult } from '../src/knowledge-tool.mjs';
import { ToolRuntime } from '../src/tools.mjs';
import { LocalToolRuntime } from '../src/local-tools.mjs';
import { toolOutcome } from '../src/tool-settlement.mjs';

const project = fileURLToPath(new URL('../../', import.meta.url));
const hit = {citation:'[1]',documentId:'doc-public',title:'接口约定',modality:'table',pageNo:3,score:0.9,excerpt:'返回 JSON 格式。'};

async function fixture(t) {
  const directory = path.join(project,'target','wave1-knowledge-fixtures');
  await fs.mkdir(directory,{recursive:true});
  const root = await fs.mkdtemp(path.join(directory,'case-'));
  t.after(()=>fs.rm(root,{recursive:true,force:true}));
  const workspace=path.join(root,'workspace'); await fs.mkdir(workspace);
  return {root,workspace};
}

test('query normalization defaults and strips all untrusted ownership fields',()=>{
  assert.deepEqual(normalizeKnowledgeQuery({query:'  检索文档  ',ownerId:'other',accountId:'other',topK:undefined}),{query:'检索文档',topK:5,modality:'all'});
  for(const modality of ['all','text','table','figure','ocr_page'])assert.equal(normalizeKnowledgeQuery({query:'q',topK:10,modality}).modality,modality);
});

test('invalid or oversized parameters never enter the host channel',async()=>{
  let dispatched=0;
  const channel=new KnowledgeSearchChannel({supported:true,send:()=>dispatched++});
  for(const args of [null,[],{}, {query:''},{query:'  '},{query:5},{query:'a\0b'},{query:'a'.repeat(1025)},...['3',0,11,1.5,null,NaN].map(topK=>({query:'q',topK})),{query:'q',modality:'image'},{query:'q',modality:null}])await assert.rejects(channel.search(args));
  assert.equal(dispatched,0);assert.equal(channel.pending.size,0);
});

test('matching request IDs return bounded citations and ignore unknown replies',async()=>{
  let request;
  const channel=new KnowledgeSearchChannel({supported:true,send:value=>request=value});
  const result=channel.search({query:'API',modality:'table',ownerId:'attacker'});
  assert.deepEqual(Object.keys(request).sort(),['modality','query','requestId','topK','type']);
  assert.equal(channel.accept({type:'knowledge_search_result',requestId:'wrong',ok:true,hits:[hit]}),false);
  channel.accept({type:'knowledge_search_result',requestId:request.requestId,ok:true,hits:[hit]});
  assert.deepEqual(await result,{hits:[hit]});assert.equal(channel.pending.size,0);
  assert.equal(channel.accept({type:'knowledge_search_result',requestId:request.requestId,ok:true,hits:[hit]}),false);
});

test('missing host is an immediate graceful tool failure without dispatch',async()=>{
  const channel=new KnowledgeSearchChannel({send:()=>assert.fail('must not dispatch')});
  await assert.rejects(channel.search({query:'q'}),/不支持/);
  assert.equal(channel.pending.size,0);
});

test('timeout sends cancellation, cleans pending state and rejects late replies',async()=>{
  const sent=[];
  const channel=new KnowledgeSearchChannel({supported:true,timeoutMs:15,send:item=>sent.push(item)});
  await assert.rejects(channel.search({query:'q'}),/超时/);
  assert.deepEqual(sent.map(x=>x.type),['knowledge_search','knowledge_search_cancel']);
  assert.equal(sent[0].requestId,sent[1].requestId);assert.equal(channel.pending.size,0);
  assert.equal(channel.accept({type:'knowledge_search_result',requestId:sent[0].requestId,ok:true,hits:[hit]}),false);
});

test('per-call and turn cancellation clean pending queries without mutation receipts',async()=>{
  const turn=new AbortController(),call=new AbortController(),sent=[];
  const channel=new KnowledgeSearchChannel({supported:true,signal:turn.signal,send:x=>sent.push(x)});
  const first=channel.search({query:'first'},{signal:call.signal});
  call.abort();
  await assert.rejects(first,error=>/取消/.test(error.message)&&error.mutationReceipt===undefined);
  const second=channel.search({query:'second'});turn.abort();await assert.rejects(second,/取消/);
  assert.equal(sent.filter(x=>x.type==='knowledge_search_cancel').length,2);assert.equal(channel.pending.size,0);
  await assert.rejects(channel.search({query:'later'}),/取消/);
});

test('host failure and malformed results expose no raw host exception or private fields',async()=>{
  let request;const channel=new KnowledgeSearchChannel({supported:true,send:x=>request=x});
  const failing=channel.search({query:'q'});
  channel.accept({type:'knowledge_search_result',requestId:request.requestId,ok:false,error:'secret://host-path owner=other'});
  await assert.rejects(failing,error=>/暂不可用/.test(error.message)&&!error.message.includes('secret'));
  const malformed=channel.search({query:'q'});channel.accept({type:'knowledge_search_result',requestId:request.requestId,ok:true,hits:'wrong'});
  await assert.rejects(malformed,/无效/);
});

test('result schema caps hit count, fields and escaped JSON without carrying arbitrary metadata',()=>{
  const response=boundedKnowledgeResult({hits:Array.from({length:30},()=>({...hit,title:'x'.repeat(500),excerpt:'\n'.repeat(5000),pageNo:-1,score:Infinity,ownerId:'private',path:'secret'}))},10);
  assert(response.hits.length<=10);assert(JSON.stringify(response).length<=11000);
  for(const row of response.hits){assert.equal(row.title.length,120);assert(row.excerpt.length<=600);assert.equal(row.pageNo,null);assert.equal(row.score,0);assert.equal(row.ownerId,undefined);assert.equal(row.path,undefined);}
  const unicode=boundedKnowledgeResult({hits:[{...hit,title:'x'.repeat(119)+'😀',excerpt:'x'.repeat(599)+'😀'}]}).hits[0];
  assert.equal(unicode.title,'x'.repeat(119));assert.equal(unicode.excerpt,'x'.repeat(599));
  assert.deepEqual(boundedKnowledgeResult({hits:[]}),{hits:[]});
});

test('ToolRuntime knowledge search is a pure read and emits structured frontend evidence',async t=>{
  const f=await fixture(t),events=[];await fs.writeFile(path.join(f.workspace,'preserve.txt'),'unchanged');
  let seen;
  const runtime=new ToolRuntime({...f,approvalMode:'on-risk',emit:e=>events.push(e),knowledgeSearch:async query=>{seen=query;return {hits:[hit]};}});
  runtime.verification={beginWrite:()=>assert.fail('read must not invalidate tests'),endWrite:()=>assert.fail('read must not finish writes')};
  const result=await runtime.execute('knowledge_search',{query:' q ',ownerId:'other'},'read-call');
  assert.deepEqual(seen,{query:'q',topK:5,modality:'all'});assert.deepEqual(JSON.parse(result.content[0].text),{hits:[hit]});
  assert.deepEqual(events.map(e=>e.type),['tool_start','tool_end']);assert.deepEqual(events[1].knowledgeSearch,{...seen,hits:[hit]});
  assert.equal(runtime.dispatched.size,0);assert.equal(result.mutationReceipt,undefined);
  assert.equal(await fs.readFile(path.join(f.workspace,'preserve.txt'),'utf8'),'unchanged');
});

test('local directory delegates knowledge search to host instead of browser filesystem',async t=>{
  const f=await fixture(t);
  const runtime=new LocalToolRuntime({...f,approvalMode:'allow',knowledgeSearch:async()=>({hits:[]})});
  runtime.exchange=()=>assert.fail('knowledge query is not local_fs');
  assert.deepEqual(JSON.parse((await runtime.execute('knowledge_search',{query:'q'})).content[0].text),{hits:[]});
});

test('knowledge failures settle as NO_EFFECT and never leave pending approvals or receipts',async t=>{
  const f=await fixture(t),events=[];
  const runtime=new ToolRuntime({...f,emit:e=>events.push(e)});
  let failure;try{await runtime.execute('knowledge_search',{query:'q'});}catch(error){failure=error;}
  assert(failure);assert.equal(failure.mutationReceipt,undefined);assert.equal(runtime.dispatched.size,0);
  assert.equal(runtime.pending.size,0);assert.equal(events.at(-1).ok,false);
  assert.equal(toolOutcome({ok:false,sideEffect:false,dispatched:false,failure}),'NO_EFFECT');
});

test('Work transfers recheck READ permission before knowledge access and never grant writes',async t=>{
  const f=await fixture(t);
  for(const purpose of ['ANALYZE','PROPOSE_PATCH']){
    const actions=[];let calls=0,approved=true,runtime;
    runtime=new ToolRuntime({...f,approvalMode:'allow',execution:{workTransferPurpose:purpose,authorizeWorkTools:true},knowledgeSearch:async()=>{calls++;return {hits:[]};},emit:event=>{
      if(event.type==='work_permission_required'){actions.push(event.action);runtime.workPermissions.get(event.requestId)(approved);}
    }});
    await runtime.execute('knowledge_search',{query:'q'});assert.equal(calls,1);assert.deepEqual(actions,['READ']);
    approved=false;await assert.rejects(runtime.execute('knowledge_search',{query:'q'}),/permission denied/);
    assert.equal(calls,1);assert.deepEqual(actions,['READ','READ']);assert.equal(runtime.dispatched.size,0);
    if(purpose==='ANALYZE')await assert.rejects(runtime.execute('write',{path:'forbidden.txt',content:'x'}),/outside Work/);
  }
});

test('confirmed server and local writes expose only validated commit receipt fields',async t=>{
  const f=await fixture(t),events=[];
  const server=new ToolRuntime({...f,approvalMode:'allow',emit:e=>events.push(e)});
  const written=await server.execute('write',{path:'receipt.txt',content:'written'});
  assert.deepEqual(written.details.mutationReceipt,{effect:'COMMITTED',phase:'COMMITTED'});
  assert.deepEqual(events.at(-1).mutationReceipt,written.details.mutationReceipt);
  let local;local=new LocalToolRuntime({...f,approvalMode:'allow',emit:event=>{
    events.push(event);
    if(event.type!=='local_fs')return;
    if(event.operation==='policy_snapshot')local.localResult({requestId:event.requestId,ok:true,output:JSON.stringify({version:1,missing:true})});
    else if(event.operation==='policy_prepare')local.localResult({requestId:event.requestId,ok:true,output:JSON.stringify({version:1,bytesWritten:Buffer.byteLength(event.arguments.arguments.content),beforeHash:null})});
    else {
      assert.equal(event.operation,'write');
      assert.equal(event.arguments.policyBeforeHash,null);
      local.localResult({requestId:event.requestId,ok:true,output:'wrote',mutationReceipt:{effect:'COMMITTED',phase:'COMMITTED',privatePath:'discard-me'}});
    }
  }});
  const result=await local.execute('write',{path:'client.txt',content:'client only'});
  assert.deepEqual(result.details.mutationReceipt,{effect:'COMMITTED',phase:'COMMITTED'});
  assert.deepEqual(events.at(-1).mutationReceipt,result.details.mutationReceipt);
  assert.equal(events.filter(event=>event.type==='local_fs'&&event.operation==='write').length,1);
  assert.equal(events.some(event=>event.type==='local_fs'&&event.operation==='policy_prepare'),true);
});

test('real main JSONL worker exposes tool, exchanges host hits and continues the SDK loop', {timeout:60000}, async t=>{
  const f=await fixture(t),requests=[],events=[],hostRequests=[];
  const server=http.createServer(async(req,res)=>{
    let raw='';for await(const chunk of req)raw+=chunk;
    requests.push(JSON.parse(raw));
    const first=requests.length===1;
    const delta=first?{role:'assistant',tool_calls:[{index:0,id:'knowledge-call',type:'function',function:{name:'knowledge_search',arguments:JSON.stringify({query:'接口约定',topK:2,modality:'table'})}}]}:{role:'assistant',content:'已找到接口约定 [1]。'};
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
  const completion=new Promise((resolve,reject)=>{
    const deadline=setTimeout(()=>{child.kill();reject(new Error('JSONL fixture timeout: '+JSON.stringify({requests:requests.length,hostRequests,events:events.slice(-8),stderr})));},25000);
    child.on('close',()=>clearTimeout(deadline));
    child.on('error',reject);
    child.on('exit',code=>{if(code!==0)reject(new Error('worker exit '+code+': '+stderr));});
    input.on('line',line=>{
      try{
        const item=JSON.parse(line);
        if(item.type==='ready')send({type:'start',id:'turn-knowledge',sessionId:'turn-knowledge',workspace:f.workspace,sessionDir:path.join(f.root,'session'),prompt:'请检索知识库的接口约定。',approvalMode:'on-risk',allowShell:false,hostCapabilities:{knowledgeSearch:true}});
        else if(item.type==='knowledge_search'){hostRequests.push(item);send({type:'knowledge_search_result',requestId:item.requestId,ok:true,hits:[hit]});}
        else if(item.type==='event')events.push(item.event);
        else if(item.type==='response'&&item.id==='turn-knowledge'){clearTimeout(deadline);child.stdin.end();resolve(item);}
      }catch(error){reject(error);}
    });
  });
  const result=await completion;
  assert.equal(result.ok,true,JSON.stringify(events));assert.equal(hostRequests.length,1);
  assert.equal(requests[0].tools.some(x=>x.function.name==='knowledge_search'),true);
  assert.deepEqual(hostRequests[0].query,'接口约定');assert.equal(hostRequests[0].modality,'table');
  const end=events.find(e=>e.type==='tool_end'&&e.toolName==='knowledge_search');
  assert.equal(end.ok,true);assert.deepEqual(end.knowledgeSearch.hits,[hit]);
  assert.match(JSON.stringify(requests[1].messages),/接口约定/);
  const settlement=events.find(e=>e.type==='tool_settlement'&&e.toolName==='knowledge_search');
  assert.equal(settlement.outcome,'CONFIRMED');assert.equal(settlement.dispatched,false);assert.equal(settlement.mutationReceipt,undefined);
});
