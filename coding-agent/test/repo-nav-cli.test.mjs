import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import {fileURLToPath} from 'node:url';
import {execFile} from 'node:child_process';
import {createHash} from 'node:crypto';
import {deflateSync} from 'node:zlib';
import http from 'node:http';
import {codeSearch,formatCodeSearch,repoMap,gitInspect,gitRollbackFile} from '../src/repo-nav.mjs';
import {ToolRuntime} from '../src/tools.mjs';

const cli=fileURLToPath(new URL('../bin/yangbin-code.mjs',import.meta.url));
const node=process.env.CODING_NODE_BIN || process.execPath;
function command(executable,args,workspace,env=process.env){return new Promise((resolve,reject)=>execFile(executable,args,{cwd:workspace,shell:false,env,timeout:30000,maxBuffer:1024*1024},(error,stdout,stderr)=>error?reject(Object.assign(error,{stdout,stderr})):resolve(stdout)));}
function git(workspace,args){return new Promise((resolve,reject)=>execFile('git',args,{cwd:workspace,shell:false,timeout:10000,maxBuffer:1024*1024},(error,stdout,stderr)=>error?reject(Object.assign(error,{stderr})):resolve(stdout)));}
async function fixture(t,files={}){
  const workspace=await fs.mkdtemp(path.join(os.tmpdir(),'repo-nav-'));
  t.after(async()=>{await fs.rm(workspace,{recursive:true,force:true});});
  for(const [name,text]of Object.entries(files)){await fs.mkdir(path.dirname(path.join(workspace,name)),{recursive:true});await fs.writeFile(path.join(workspace,name),text);}
  const runtime=new ToolRuntime({workspace,approvalMode:'allow'});await runtime.init();
  return {workspace,resolve:runtime.resolve.bind(runtime),runtime};
}
async function repository(t){
  const f=await fixture(t,{'app.py':'def hello():\n    return 1\n','other.ts':'export const answer = () => 42;\n','.env':'PRIVATE_TOKEN=never-show\n'});
  await git(f.workspace,['init']);
  await git(f.workspace,['config','core.autocrlf','false']);
  // Build fixture history directly: no git commit/commit-tree or protected path argument.
  async function object(type,data){
    const body=Buffer.isBuffer(data)?data:Buffer.from(data),raw=Buffer.concat([Buffer.from(`${type} ${body.length}\0`),body]);
    const hash=createHash('sha1').update(raw).digest('hex'),file=path.join(f.workspace,'.git','objects',hash.slice(0,2),hash.slice(2));
    await fs.mkdir(path.dirname(file),{recursive:true});await fs.writeFile(file,deflateSync(raw));return hash;
  }
  const entries=[];
  for(const name of ['.env','app.py','other.ts']){
    const blob=await object('blob',await fs.readFile(path.join(f.workspace,name)));
    entries.push(Buffer.concat([Buffer.from(`100644 ${name}\0`),Buffer.from(blob,'hex')]));
  }
  const tree=await object('tree',Buffer.concat(entries));
  const hash=await object('commit',`tree ${tree}\nauthor Fixture <fixture@example.invalid> 1700000000 +0000\ncommitter Fixture <fixture@example.invalid> 1700000000 +0000\n\nfixture\n`);
  await fs.writeFile(path.join(f.workspace,'.git','HEAD'),hash+'\n');
  await git(f.workspace,['read-tree',tree]);
  return f;
}

test('codeSearch literal, case sensitivity, context and glob',async t=>{
  const f=await fixture(t,{'one.py':'before\nHello World\nafter\nhello again\n','two.ts':'HELLO world\n'});
  const result=await codeSearch({...f,query:'hello',glob:'*.py'});
  assert.equal(result.matchCount,2);assert.equal(result.filesScanned,1);assert.equal(result.matches[0].line,2);
  assert.deepEqual(result.matches[0].before,['before']);assert.deepEqual(result.matches[0].after,['after']);
  assert.match(formatCodeSearch(result),/one.py:2: Hello World/);
  assert.equal((await codeSearch({...f,query:'Hello',caseSensitive:true})).matchCount,1);
});
test('codeSearch regex validation, time budget and match caps',async t=>{
  const f=await fixture(t,{'a.py':'def one():\ndef two():\ndef three():\n'});
  const result=await codeSearch({...f,query:'^def \\w+',regex:true,maxMatches:1,contextLines:0});
  assert.equal(result.matchCount,1);assert.equal(result.truncated,true);assert.deepEqual(result.matches[0].before,[]);
  await assert.rejects(codeSearch({...f,query:'[',regex:true}),/Invalid regular/);
  await assert.rejects(codeSearch({...f,query:'a'.repeat(257),regex:true}),/256/);
  await fs.writeFile(path.join(f.workspace,'a.py'),'a'.repeat(10000)+'!');
  await assert.rejects(codeSearch({...f,query:'(a+)+$',regex:true}),/time budget/);
});
test('search and map skip protected, binary, oversized, generated and hardlinked files',async t=>{
  const f=await fixture(t,{'good.py':'def safe(): pass\n','.env':'def secret(): pass','private.pem':'def secret(): pass','node_modules/a.py':'def secret(): pass','dist/a.py':'def secret(): pass','target/a.py':'def secret(): pass','__pycache__/a.py':'def secret(): pass','binary.py':'def secret():\0pass','big.py':'a'.repeat(1024*1024+1)});
  await fs.link(path.join(f.workspace,'good.py'),path.join(f.workspace,'hard.py'));
  assert.equal((await codeSearch({...f,query:'def'})).matchCount,0);
  assert.equal((await repoMap(f)).totalFiles,0);
  for(const bad of ['.env','../outside','private.pem','-c','a..b'])await assert.rejects(codeSearch({...f,path:bad,query:'def'}));
});
test('explicit symlink rejection and recursive symlink skipping',async t=>{
  const f=await fixture(t,{'real/a.py':'def safe(): pass'});
  try{await fs.symlink(path.join(f.workspace,'real'),path.join(f.workspace,'linked'),'junction');}catch(error){if(['EPERM','EACCES'].includes(error.code)){t.skip('Symlink creation unavailable');return;}throw error;}
  assert.equal((await codeSearch({...f,query:'def'})).matchCount,1);
  await assert.rejects(codeSearch({...f,path:'linked',query:'def'}),/Linked/);
});
test('repoMap extracts Python, TypeScript, Java, Go, Rust and C++ with exact lines',async t=>{
  const f=await fixture(t,{'a.py':'class Example:\n    async def run(self):\n        pass\n','b.ts':'export default class Demo {}\nexport async function load() {}\nexport const arrow = (x: number) => x;\n','C.java':'public class C {\n public void setName(String name) { this.name = name; }\n}\n','d.go':'type Entry struct {}\nfunc (e Entry) Run() {}\n','e.rs':'pub struct Item {}\nimpl Item {}\npub fn run() {}\n','f.cpp':'class Demo {};\nint run(int n) { int value = n; return value; }\n'});
  const map=await repoMap(f);assert.equal(map.totalFiles,6);assert.equal(map.totalSymbols,14);
  assert.deepEqual(map.files[0].symbols.map(s=>[s.line,s.kind]),[[1,'class'],[2,'method']]);
  assert.deepEqual(map.files.find(x=>x.path==='a.py').symbols.map(s=>s.line),[1,2]);
  assert.equal(map.text,(await repoMap(f)).text);
  const capped=await repoMap({...f,maxChars:120});assert(capped.text.length<=120);assert(capped.truncated);assert.match(capped.text,/RepoMap truncated/);
  assert((await repoMap({...f,maxChars:12})).text.length<=12);
  assert.equal((await repoMap({...f,maxFiles:1})).totalFiles,1);
});
test('gitInspect status/diff/log/blame and safe ref handling',async t=>{
  const f=await repository(t);await fs.writeFile(path.join(f.workspace,'app.py'),'def hello():\n    return 2\n');
  await fs.writeFile(path.join(f.workspace,'.env'),'PRIVATE_TOKEN=changed-secret\n');
  assert.match(await gitInspect({...f,action:'status'}),/app.py/);
  const diff=await gitInspect({...f,action:'diff'});assert.match(diff,/return 2/);assert.doesNotMatch(diff,/PRIVATE_TOKEN|changed-secret|never-show/);
  assert.match(await gitInspect({...f,action:'log'}),/fixture/);
  assert.match(await gitInspect({...f,action:'blame',path:'app.py'}),/hello/);
  assert.match(await gitInspect({...f,action:'log',ref:'HEAD',path:'app.py'}),/fixture/);
  for(const value of ['-c','HEAD..main','.env','refs/.ssh/key','secret.pem','a\0b'])await assert.rejects(gitInspect({...f,action:'log',ref:value}));
  for(const value of ['-c','../app.py','.env','a\\b'])await assert.rejects(gitInspect({...f,action:'diff',path:value}));
  await assert.rejects(gitInspect({...f,action:'checkout'}),/Invalid git action/);
  await fs.unlink(path.join(f.workspace,'other.ts'));
  assert.match(await gitInspect({...f,action:'diff',path:'other.ts'}),/deleted file/);
});
test('gitInspect returns informative non-repository errors',async t=>{
  const f=await fixture(t);await assert.rejects(gitInspect({...f,action:'status'}),/not a git repository/);
});
test('nested workspaces cannot discover parent history or inherit redirected Git state',async t=>{
  const f=await repository(t),child=path.join(f.workspace,'child');await fs.mkdir(child);await fs.writeFile(path.join(child,'app.py'),'keep child\n');
  const previous=new Map(['GIT_DIR','GIT_WORK_TREE','GIT_INDEX_FILE'].map(name=>[name,process.env[name]]));
  try{
    process.env.GIT_DIR=path.join(f.workspace,'.git');process.env.GIT_WORK_TREE=f.workspace;process.env.GIT_INDEX_FILE=path.join(f.workspace,'.git','index');
    for(const action of ['status','diff','log','blame'])await assert.rejects(gitInspect({workspace:child,action,...(action==='blame'?{path:'app.py'}:{})}),/not a git repository/);
    await assert.rejects(gitRollbackFile({workspace:child,path:'app.py'}),/not a git repository/);
    assert.equal(await fs.readFile(path.join(child,'app.py'),'utf8'),'keep child\n');
  }finally{for(const [name,value]of previous)if(value===undefined)delete process.env[name];else process.env[name]=value;}
});
test('repository configuration cannot point Git worktree outside the assigned workspace',async t=>{
  const f=await repository(t),outside=await fixture(t,{'app.py':'outside remains\n'});
  await git(f.workspace,['config','core.worktree',outside.workspace]);
  await assert.rejects(gitInspect({...f,action:'status'}),/outside the assigned workspace/);
  await assert.rejects(gitRollbackFile({...f,path:'app.py'}),/outside the assigned workspace/);
  assert.equal(await fs.readFile(path.join(outside.workspace,'app.py'),'utf8'),'outside remains\n');
});
test('directory and default diffs exclude protected children and tracked hardlinks',async t=>{
  const f=await repository(t);
  await fs.mkdir(path.join(f.workspace,'src'));
  await fs.writeFile(path.join(f.workspace,'src','visible.py'),'before\n');
  await fs.writeFile(path.join(f.workspace,'src','.env'),'initial-private\n');
  await git(f.workspace,['add','--','src']);
  await fs.writeFile(path.join(f.workspace,'src','visible.py'),'public-change\n');
  await fs.writeFile(path.join(f.workspace,'src','.env'),'directory-private-value\n');
  await fs.writeFile(path.join(f.workspace,'app.py'),'hardlinked-private-value\n');
  await fs.link(path.join(f.workspace,'app.py'),path.join(f.workspace,'linked.py'));
  for(const relPath of [null,'src']){
    const diff=await gitInspect({...f,action:'diff',path:relPath});
    assert.match(diff,/public-change/);assert.doesNotMatch(diff,/directory-private-value|hardlinked-private-value|initial-private/);
  }
  await assert.rejects(gitInspect({...f,action:'diff',path:'app.py'}),/Linked/);
});
test('rollback restores tracked file with hash receipt and refuses untracked and filters',async t=>{
  const f=await repository(t);await fs.writeFile(path.join(f.workspace,'app.py'),'modified\n');
  const receipt=await gitRollbackFile({...f,path:'app.py'});assert.match(receipt.beforeHash,/^[a-f0-9]{64}$/);assert.notEqual(receipt.beforeHash,receipt.afterHash);
  assert.equal(await fs.readFile(path.join(f.workspace,'app.py'),'utf8'),'def hello():\n    return 1\n');
  await fs.writeFile(path.join(f.workspace,'new.py'),'keep');await assert.rejects(gitRollbackFile({...f,path:'new.py'}));assert.equal(await fs.readFile(path.join(f.workspace,'new.py'),'utf8'),'keep');
  await fs.writeFile(path.join(f.workspace,'.gitattributes'),'app.py filter=custom\n');
  await assert.rejects(gitRollbackFile({...f,path:'app.py'}),/filters/);
});
test('ToolRuntime rollback approval and verification invalidation',async t=>{
  const f=await repository(t);await fs.writeFile(path.join(f.workspace,'app.py'),'modified\n');
  const events=[];let runtime;
  runtime=new ToolRuntime({workspace:f.workspace,approvalMode:'on-risk',emit:event=>{events.push(event);if(event.type==='approval_required')runtime.approve(event.approvalId,true);}});await runtime.init();
  let begun=0,ended;
  runtime.verification={protects:()=>false,beginWrite:()=>begun++,endWrite:(success,file)=>{ended={success,file};}};
  const response=await runtime.execute('git_rollback',{path:'app.py'});
  assert(!response.isError);assert.equal(events.filter(e=>e.type==='approval_required').length,1);assert.equal(begun,1);assert.deepEqual(ended,{success:true,file:'app.py'});
  runtime.verification.protects=()=>true;await assert.rejects(runtime.execute('git_rollback',{path:'app.py'}),/frozen/);
  runtime.verification=null;
  runtime.emit=event=>{if(event.type==='approval_required')runtime.approve(event.approvalId,false);};
  await assert.rejects(runtime.execute('git_rollback',{path:'app.py'}),/rejected/);
});
test('Work ANALYZE rejects rollback and allows navigation READ only after permission',async t=>{
  const f=await fixture(t,{'a.py':'def f(): pass'});const actions=[];let runtime;
  runtime=new ToolRuntime({workspace:f.workspace,approvalMode:'allow',execution:{workTransferPurpose:'ANALYZE',authorizeWorkTools:true},emit:event=>{if(event.type==='work_permission_required'){actions.push(event.action);runtime.workPermissions.get(event.requestId)(true);}}});await runtime.init();
  await assert.rejects(runtime.execute('git_rollback',{path:'a.py'}),/outside Work/);
  assert(!(await runtime.execute('code_search',{query:'def'})).isError);assert.deepEqual(actions,['READ']);
});
test('navigation output remains bounded and archived for recall',async t=>{
  const f=await fixture(t,{'a.py':Array.from({length:100},(_,i)=>`def function_${i}(): return '${'x'.repeat(130)}'`).join('\n')});
  let archived;f.runtime.contextStore={put:async text=>{archived=text;return{id:'snapshot'};}};
  const result=await f.runtime.execute('code_search',{query:'def',maxMatches:100,contextLines:0});
  assert(archived.length>8192);assert(result.content[0].text.length<9000);assert.match(result.content[0].text,/snapshot/);
});
test('SDK explicitly opted-in Work navigation preserves ANALYZE and permissions filters', {timeout:60000}, async t=>{
  const {runAgent}=await import('../src/agent.mjs');
  const f=await fixture(t),requests=[];
  const server=http.createServer(async(req,res)=>{
    let raw='';for await(const chunk of req)raw+=chunk;requests.push(JSON.parse(raw));
    res.writeHead(200,{'Content-Type':'text/event-stream'});
    res.end('data: '+JSON.stringify({id:'offline',object:'chat.completion.chunk',created:1,model:'offline-model',choices:[{index:0,delta:{role:'assistant',content:'done'},finish_reason:'stop'}]})+'\n\ndata: [DONE]\n\n');
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(async()=>{server.closeAllConnections();await new Promise(resolve=>server.close(resolve));});
  const env={...process.env,CODING_MODEL_API_KEY:'offline-fixture-only',CODING_MODEL_MODEL:'offline-model',CODING_MODEL_NAME:'offline-model',CODING_MODEL_BASE_URL:`http://127.0.0.1:${server.address().port}`,CODING_MODEL_ALLOW_PRIVATE:'true',CODING_MODEL_API:'openai-completions'};
  for(const [purpose,permissions]of [['ANALYZE',null],['PROPOSE_PATCH',null],['PROPOSE_PATCH',['repo_map']],['JOURNAL',null]]){
    const sessionDir=await fs.mkdtemp(path.join(os.tmpdir(),'repo-nav-sdk-'));t.after(()=>fs.rm(sessionDir,{recursive:true,force:true}));
    let gate;
    const execution={mode:'react',repoNavigation:true,...(purpose==='JOURNAL'?{fileJournalDir:path.join(sessionDir,'journal')}:{workTransferPurpose:purpose,authorizeWorkTools:true})};
    await runAgent({workspace:f.workspace,sessionDir,prompt:'Describe available navigation.',approvalMode:'allow',execution},
      {signal:new AbortController().signal,onTools:()=>{},onGate:value=>{gate=value;},emit:event=>{if(event.type==='model_request')gate.permission({requestId:event.requestId,approved:true});},...(permissions?{executionContext:{permissions}}:{})},env);
    const names=requests.at(-1).tools.map(item=>item.function.name);
    if(permissions)assert.deepEqual(names,['repo_map']);
    else{for(const name of ['code_search','repo_map','git_inspect'])assert(names.includes(name));assert.equal(names.includes('git_rollback'),purpose!=='ANALYZE');}
  }
});
test('CLI doctor/map/search/git are offline and run explains missing config',async t=>{
  const f=await repository(t);
  const doctor=JSON.parse(await command(node,[cli,'doctor',f.workspace],f.workspace));assert.equal(doctor.git.isRepository,true);assert.equal(doctor.repoMap.fileCount,2);assert(doctor.sandbox);
  assert.match(await command(node,[cli,'map',f.workspace,'--max-chars','500'],f.workspace),/hello/);
  assert.match(await command(node,[cli,'search','hello',f.workspace,'--regex','--glob','*.py'],f.workspace),/app.py:1/);
  assert.match(await command(node,[cli,'git','status','--workspace',f.workspace],f.workspace),/##/);
  assert.match(await command(node,[cli,'git','blame','--workspace',f.workspace,'--path','app.py'],f.workspace),/hello/);
  await assert.rejects(command(node,[cli,'run','--prompt','hello','--workspace',f.workspace],f.workspace,{...process.env,CODING_MODEL_API_KEY:'',CODING_MODEL_BASE_URL:'',CODING_MODEL_MODEL:'',CODING_MODEL_NAME:''}),error=>/Configure CODING_MODEL_API_KEY/.test(error.stderr));
});
