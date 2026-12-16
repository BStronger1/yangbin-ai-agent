import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { PolicyEngine, PolicyError, parsePolicy, readWorkspacePolicy, parsePolicySnapshot, POLICY_FILE } from '../src/policy-engine.mjs';
import { ToolRuntime } from '../src/tools.mjs';
import { LocalToolRuntime } from '../src/local-tools.mjs';
import { nativeDirectory } from '../../desktop/native-directory.mjs';
import { toolOutcome } from '../src/tool-settlement.mjs';

const call = {serverId:'12345678-1234-1234-1234-123456789abc',toolName:'demo',arguments:{text:'private-argument'}};
const capture = promise => promise.then(()=>null,error=>error);
async function fixture(t, policy, options={}) {
  const root=await fs.mkdtemp(path.join(os.tmpdir(),'wave13-policy-'));
  const workspace=path.join(root,'workspace');await fs.mkdir(workspace);
  if(policy!==undefined)await fs.writeFile(path.join(workspace,POLICY_FILE),typeof policy==='string'?policy:JSON.stringify(policy));
  const events=[];
  const runtime=new ToolRuntime({workspace,approvalMode:'allow',emit:event=>events.push(event),...options});
  t.after(async()=>{runtime.cancel();await fs.rm(root,{recursive:true,force:true});});
  return {root,workspace,runtime,events,setPolicy:value=>fs.writeFile(path.join(workspace,POLICY_FILE),typeof value==='string'?value:JSON.stringify(value))};
}
async function denied(runtime,name,args,code,method='execute') {
  const error=await capture(runtime[method](name,args,'blocked-'+name));
  assert(error instanceof PolicyError, error?.message);
  assert.equal(error.code,code);
  assert.deepEqual(error.mutationReceipt,{effect:'NO_EFFECT',phase:'VALIDATING'});
  assert.equal(runtime.dispatched.has('blocked-'+name),false);
  assert.equal(toolOutcome({ok:false,sideEffect:true,dispatched:false,failure:error}),'NO_EFFECT');
  return error;
}
async function waitFor(predicate) {
  for(let attempt=0;attempt<1000;attempt++){const result=predicate();if(result)return result;await new Promise(resolve=>setTimeout(resolve,2));}
  assert.fail('Timed out waiting for event');
}
const git=(cwd,args)=>new Promise((resolve,reject)=>execFile('git',['-c',`safe.directory=${cwd.split(path.sep).join('/')}`,...args],{cwd,windowsHide:true},(error,stdout)=>error?reject(error):resolve(stdout)));

test('missing root policy defaults to empty; read-only tools survive an invalid policy',async t=>{
  const f=await fixture(t);
  assert.deepEqual(await readWorkspacePolicy(f.workspace),{});
  await f.runtime.execute('write',{path:'a.txt',content:'first'});
  await f.setPolicy('{broken');
  assert.match((await f.runtime.execute('read',{path:'a.txt'})).content[0].text,/first/);
  await denied(f.runtime,'edit',{path:'a.txt',oldText:'first',newText:'second'},'POLICY_INVALID');
  assert.equal(await fs.readFile(path.join(f.workspace,'a.txt'),'utf8'),'first');
});

for(const [label,value] of [
  ['unknown field',{allowAll:true}],['unknown prototype-like field',JSON.parse('{"__proto__":{}}')],['nonobject',[]],['null',null],
  ['non-string path',{protectedPaths:[1]}],['too many paths',{protectedPaths:Array(65).fill('a')}],['too many approval paths',{requireApprovalForPaths:Array(65).fill('a')}],
  ['absolute path',{protectedPaths:['/etc']}],['drive path',{protectedPaths:['C:/a']}],['parent escape',{protectedPaths:['a/../b']}],['backslash',{protectedPaths:['a\\b']}],
  ['complex glob',{protectedPaths:['[abc]']}],['root pattern',{protectedPaths:['.']}],
  ['zero files',{maxFilesModifiedPerTurn:0}],['excess files',{maxFilesModifiedPerTurn:101}],['fractional files',{maxFilesModifiedPerTurn:2.5}],['string files',{maxFilesModifiedPerTurn:'1'}],
  ['too few bytes',{maxBytesWrittenPerTurn:1023}],['too many bytes',{maxBytesWrittenPerTurn:2097153}],['string bytes',{maxBytesWrittenPerTurn:'1024'}],
  ['wrong MCP flag',{disallowExternalMcp:'false'}],['wrong approval list',{requireApprovalForPaths:true}],
]) test('strict whitelist fails closed: '+label,async t=>{
  const f=await fixture(t,JSON.stringify(value));
  for(const name of ['write','edit','delete','git_rollback','external_mcp_call'])await denied(f.runtime,name,name==='external_mcp_call'?call:{path:'a.txt',content:'unsafe'},'POLICY_INVALID');
  assert.equal(f.events.some(event=>event.type==='approval_required'||event.type==='tool_start'),false);
  assert.deepEqual(await fs.readdir(f.workspace),[POLICY_FILE]);
});

test('valid bounds and empty arrays are accepted without expanding existing permissions',async t=>{
  for(const policy of [{protectedPaths:[],requireApprovalForPaths:[],maxFilesModifiedPerTurn:1,maxBytesWrittenPerTurn:1024,disallowExternalMcp:false},{maxFilesModifiedPerTurn:100,maxBytesWrittenPerTurn:2097152}])assert.doesNotThrow(()=>parsePolicy(Buffer.from(JSON.stringify(policy))));
  const f=await fixture(t,{});
  await denied(f.runtime,'write',{path:'.git/config',content:'x'},'POLICY_PROTECTED_PATH');
  await assert.rejects(f.runtime.execute('bash',{command:'echo forbidden'}),/disabled/);
});

test('32 KiB inclusive boundary, invalid UTF8 and oversized config are bounded and rejected',async t=>{
  const f=await fixture(t,'{}'+' '.repeat(32766));
  await f.runtime.execute('write',{path:'a',content:'ok'});
  await f.setPolicy('{}'+' '.repeat(32767));
  await denied(f.runtime,'write',{path:'b',content:'no'},'POLICY_TOO_LARGE');
  await fs.writeFile(path.join(f.workspace,POLICY_FILE),Buffer.from([0xc3,0x28]));
  await denied(f.runtime,'write',{path:'b',content:'no'},'POLICY_INVALID');
});

test('symlink, directory, and hardlink policy sources fail closed',async t=>{
  const f=await fixture(t);
  const file=path.join(f.workspace,POLICY_FILE),outside=path.join(f.root,'policy.json');await fs.writeFile(outside,'{}');
  await fs.link(outside,file);await denied(f.runtime,'write',{path:'a',content:'x'},'POLICY_LINK_REJECTED');await fs.unlink(file);
  await fs.mkdir(file);await denied(f.runtime,'write',{path:'a',content:'x'},'POLICY_INVALID');await fs.rmdir(file);
  // Directory junctions work without Windows symlink privilege and still must be refused.
  await fs.symlink(f.root,file,process.platform==='win32'?'junction':'dir');
  await denied(f.runtime,'write',{path:'a',content:'x'},'POLICY_LINK_REJECTED');
});

test('literal prefixes and simple glob rules cover direct and nested paths without sibling collisions',async t=>{
  const f=await fixture(t,{protectedPaths:['private/','config/*.json','**/*.locked','src/?.js']});
  for(const target of ['private/a','./private//nested/b','config/app.json','config/app.json/nested','root.locked','nested/root.locked','src/a.js']) {
    for(const name of ['write','edit','delete','git_rollback'])await denied(f.runtime,name,{path:target,content:'x'},'POLICY_PROTECTED_PATH');
  }
  await f.runtime.execute('write',{path:'private-peer/a',content:'ok'});
  await f.runtime.execute('write',{path:'src/ab.js',content:'ok'});
});

test('policy self-modification is denied without a policy and through lower perform entry',async t=>{
  const f=await fixture(t);
  for(const target of [POLICY_FILE,'./'+POLICY_FILE,'.YANGBIN-POLICY.JSON',POLICY_FILE+'/child']){
    for(const name of ['write','edit','delete','git_rollback'])await denied(f.runtime,name,{path:target,content:'{}'},'POLICY_SELF_MODIFICATION_BLOCKED',name==='write'?'perform':'execute');
  }
  assert.deepEqual(await fs.readdir(f.workspace),[]);
});

test('requireApprovalForPaths overrides allow while protected paths cannot be approved',async t=>{
  const f=await fixture(t,{requireApprovalForPaths:['review/**'],protectedPaths:['protected/**']});
  const pending=f.runtime.execute('write',{path:'review/a',content:'ok'},'approval-call');
  const approval=await waitFor(()=>f.events.find(event=>event.type==='approval_required'));
  assert.equal(approval.policyApproval.code,'POLICY_APPROVAL_REQUIRED');
  assert.equal(f.runtime.dispatched.size,0);
  f.runtime.approve(approval.approvalId,true);await pending;
  await denied(f.runtime,'write',{path:'protected/a',content:'no'},'POLICY_PROTECTED_PATH');
  assert.equal(f.events.filter(event=>event.type==='approval_required').length,1);
});

test('approval denial consumes no file or byte budget',async t=>{
  const f=await fixture(t,{requireApprovalForPaths:['a'],maxFilesModifiedPerTurn:1,maxBytesWrittenPerTurn:1024});
  const pending=f.runtime.execute('write',{path:'a',content:'x'.repeat(1024)});
  const approval=await waitFor(()=>f.events.find(event=>event.type==='approval_required'));f.runtime.approve(approval.approvalId,false);
  await assert.rejects(pending,/rejected/);
  await f.runtime.execute('write',{path:'b',content:'x'.repeat(1024)});
  assert.deepEqual(f.runtime.policy.usage(),{filesModified:1,bytesWritten:1024});
});

test('an owner policy change while approval waits is rechecked before mutation',async t=>{
  const f=await fixture(t,{}, {approvalMode:'ask'});
  const pending=f.runtime.execute('write',{path:'a',content:'no'},'pending-change');
  const approval=await waitFor(()=>f.events.find(event=>event.type==='approval_required'));
  await f.setPolicy({protectedPaths:['a']});f.runtime.approve(approval.approvalId,true);
  const error=await capture(pending);assert.equal(error.code,'POLICY_PROTECTED_PATH');assert.equal(f.runtime.dispatched.size,0);
  await assert.rejects(fs.stat(path.join(f.workspace,'a')),{code:'ENOENT'});
});

test('cancellation during asynchronous policy load never creates an orphan approval waiter',{timeout:2000},async t=>{
  const controller=new AbortController();
  const f=await fixture(t,{}, {approvalMode:'ask',signal:controller.signal});
  let loaded;
  f.runtime.policy.source=()=>new Promise(resolve=>{loaded=resolve;});
  const pending=capture(f.runtime.execute('write',{path:'a',content:'no'}));
  await waitFor(()=>loaded);controller.abort();loaded({});
  const error=await pending;assert.equal(error.name,'AbortError');
  assert.equal(f.runtime.pending.size,0);assert.equal(f.runtime.dispatched.size,0);
  assert.equal(f.events.some(event=>event.type==='approval_required'),false);
});

test('policy refusals still spend the existing 80-call system limit',async t=>{
  let limits=0;
  const f=await fixture(t,{protectedPaths:['a']},{onLimit:()=>limits++});
  for(let index=0;index<80;index++)await denied(f.runtime,'write',{path:'a',content:'no'},'POLICY_PROTECTED_PATH');
  await assert.rejects(f.runtime.execute('write',{path:'a',content:'no'}),/Tool limit reached/);
  assert.equal(limits,1);assert.equal(f.runtime.count,81);assert.equal(f.runtime.dispatched.size,0);
});

test('distinct normalized file counts and cumulative UTF8 bytes include repeated writes and edits',async t=>{
  const f=await fixture(t,{maxFilesModifiedPerTurn:1,maxBytesWrittenPerTurn:1024});
  await f.runtime.execute('write',{path:'a.txt',content:'你'.repeat(100)});
  await f.runtime.execute('write',{path:'./a.txt',content:'你'.repeat(100)});
  await f.runtime.execute('edit',{path:'a.txt',oldText:'你'.repeat(100),newText:'好'.repeat(100)});
  assert.deepEqual(f.runtime.policy.usage(),{filesModified:1,bytesWritten:900});
  await denied(f.runtime,'write',{path:'a.txt',content:'x'.repeat(125)},'POLICY_TURN_BYTE_LIMIT');
  await denied(f.runtime,'write',{path:'b.txt',content:'x'},'POLICY_TURN_FILE_LIMIT');
  await f.runtime.execute('write',{path:'a.txt',content:'x'.repeat(124)});
  assert.deepEqual(f.runtime.policy.usage(),{filesModified:1,bytesWritten:1024});
  const next=new ToolRuntime({workspace:f.workspace,approvalMode:'allow'});
  await next.execute('write',{path:'b.txt',content:'next turn'});
  assert.deepEqual(next.policy.usage(),{filesModified:1,bytesWritten:9});
});

test('failed edit predicates and path resolution do not spend budget',async t=>{
  const f=await fixture(t,{maxFilesModifiedPerTurn:1,maxBytesWrittenPerTurn:1024});
  await fs.writeFile(path.join(f.workspace,'a'),'old');
  await assert.rejects(f.runtime.execute('edit',{path:'a',oldText:'missing',newText:'new'}),/exactly once/);
  await assert.rejects(f.runtime.execute('write',{path:'../escape',content:'x'}));
  assert.deepEqual(f.runtime.policy.usage(),{filesModified:0,bytesWritten:0});
  await f.runtime.execute('write',{path:'b',content:'x'.repeat(1024)});
});

test('concurrent reservations enforce combined file and byte limits atomically',async t=>{
  for(const policy of [{maxFilesModifiedPerTurn:1},{maxBytesWrittenPerTurn:1024}]){
    const f=await fixture(t,policy);
    const results=await Promise.allSettled(['a','b'].map(target=>f.runtime.execute('write',{path:target,content:'x'.repeat(600)})));
    assert.equal(results.filter(result=>result.status==='fulfilled').length,1);
    assert.equal(results.find(result=>result.status==='rejected').reason.code,policy.maxFilesModifiedPerTurn?'POLICY_TURN_FILE_LIMIT':'POLICY_TURN_BYTE_LIMIT');
    assert.deepEqual(f.runtime.policy.usage(),{filesModified:1,bytesWritten:600});
  }
});

test('journal replay spends no second byte reservation and remains policy protected',async t=>{
  const f=await fixture(t,{maxBytesWrittenPerTurn:1024});
  f.runtime.fileOperations=(await import('../src/file-operations.mjs')).FileOperations;
  f.runtime.fileOperations=new f.runtime.fileOperations({directory:path.join(f.root,'journal')});
  const args={path:'a',content:'x'.repeat(600)};
  await f.runtime.execute('write',args,'once');
  // Exact replay would otherwise be incorrectly rejected as 1200 bytes.
  await f.runtime.execute('write',args,'once');
  assert.deepEqual(f.runtime.policy.usage(),{filesModified:1,bytesWritten:600});
  await f.setPolicy({protectedPaths:['a']});
  await denied(f.runtime,'write',args,'POLICY_PROTECTED_PATH');
});

test('rollback restores captured index bytes, counts them, and cannot bypass path or byte policy',async t=>{
  const f=await fixture(t,{maxFilesModifiedPerTurn:1,maxBytesWrittenPerTurn:1024});
  await fs.writeFile(path.join(f.workspace,'a.txt'),'索'.repeat(300));
  await git(f.workspace,['init']);await git(f.workspace,['-c','core.autocrlf=false','add','--','a.txt']);
  await fs.writeFile(path.join(f.workspace,'a.txt'),'short');
  await f.runtime.execute('git_rollback',{path:'a.txt'});
  assert.equal(await fs.readFile(path.join(f.workspace,'a.txt'),'utf8'),'索'.repeat(300));
  assert.deepEqual(f.runtime.policy.usage(),{filesModified:1,bytesWritten:900});
  await fs.writeFile(path.join(f.workspace,'a.txt'),'short');
  await denied(f.runtime,'git_rollback',{path:'a.txt'},'POLICY_TURN_BYTE_LIMIT');
  assert.equal(await fs.readFile(path.join(f.workspace,'a.txt'),'utf8'),'short');
  await f.setPolicy({protectedPaths:['a.txt']});await denied(f.runtime,'git_rollback',{path:'a.txt'},'POLICY_PROTECTED_PATH','perform');
});

test('external MCP policy blocks host dispatch, allow and legacy MCP authorization',async t=>{
  const f=await fixture(t,{disallowExternalMcp:true},{externalMcpCall:()=>assert.fail('must not reach host')});
  const error=await denied(f.runtime,'external_mcp_call',call,'POLICY_MCP_DISABLED');
  await assert.rejects(f.runtime.authorize('mcp__server__tool',{arguments:{secret:'do-not-log'}},'legacy',{force:true}),{code:'POLICY_MCP_DISABLED'});
  const end=f.events.findLast(event=>event.type==='tool_end');
  assert.equal(end.errorCode,'POLICY_MCP_DISABLED');assert.deepEqual(end.policyViolation,error.policyViolation);
  assert.doesNotMatch(JSON.stringify(end),/private-argument|do-not-log|workspace/);
  assert.equal(f.events.some(event=>event.type==='approval_required'),false);
});

test('policy_snapshot strictly validates base64, version and missing-vs-content shape',()=>{
  assert.deepEqual(parsePolicySnapshot(JSON.stringify({version:1,missing:true})),{});
  assert.deepEqual(parsePolicySnapshot(JSON.stringify({version:1,contentBase64:Buffer.from('{}').toString('base64')})),{});
  for(const raw of ['not json','{}',JSON.stringify({version:2,missing:true}),JSON.stringify({version:1,missing:true,contentBase64:'e30='}),JSON.stringify({version:1,contentBase64:'e30=\n'}),JSON.stringify({version:1,contentBase64:'//8='})])assert.throws(()=>parsePolicySnapshot(raw),PolicyError);
});

test('duplicate root keys including escaped aliases are rejected instead of overriding protection',()=>{
  for(const raw of ['{"protectedPaths":["a"],"protectedPaths":[]}','{"disallowExternalMcp":true,"disallowExternalMcp":false}','{"protectedPaths":["a"],"protected\\u0050aths":[]}'])assert.throws(()=>parsePolicy(Buffer.from(raw)),{code:'POLICY_INVALID'});
});

test('glob matching is case conservative and bounded for adversarial star patterns',async t=>{
  const f=await fixture(t,{protectedPaths:['Deploy/**','*a'.repeat(100)+'b']});
  await denied(f.runtime,'write',{path:'deploy/config',content:'x'},'POLICY_PROTECTED_PATH');
  await f.runtime.execute('write',{path:'a'.repeat(200),content:'ok'});
});

test('canonical workspace policy stays bound after original directory symlink is retargeted',async t=>{
  const f=await fixture(t,{protectedPaths:['blocked']});
  const alias=path.join(f.root,'alias'),other=path.join(f.root,'other');await fs.mkdir(other);
  await fs.symlink(f.workspace,alias,process.platform==='win32'?'junction':'dir');
  const runtime=new ToolRuntime({workspace:alias,approvalMode:'allow'});await runtime.init();
  await fs.unlink(alias);await fs.symlink(other,alias,process.platform==='win32'?'junction':'dir');
  await denied(runtime,'write',{path:'blocked',content:'no'},'POLICY_PROTECTED_PATH');
  assert.equal(runtime.workspace,await fs.realpath(f.workspace));
});

async function localFixture(t,policy,options={}){
  const f=await fixture(t,undefined);
  const local=path.join(f.root,'actual-local');await fs.mkdir(local);
  if(policy!==undefined)await fs.writeFile(path.join(local,POLICY_FILE),JSON.stringify(policy));
  const directory=await nativeDirectory(local);await directory.beginTurn();
  let runtime;
  const events=[];
  runtime=new LocalToolRuntime({workspace:f.workspace,approvalMode:'allow',...options,emit:event=>{
    events.push(event);
    if(event.type==='local_fs')queueMicrotask(async()=>{
      try{const output=await directory.execute(event.operation,event.arguments);runtime.localResult({requestId:event.requestId,ok:true,output,...(['write','edit'].includes(event.operation)?{mutationReceipt:{effect:'COMMITTED',phase:'COMMITTED'}}:{})});}
      catch(error){runtime.localResult({requestId:event.requestId,ok:false,output:error.message,...(error.mutationReceipt?{mutationReceipt:error.mutationReceipt}:{})});}
    });
  }});
  t.after(()=>runtime.cancel());
  return {...f,local,directory,runtime,events};
}

test('real local bridge reads actual root policy and blocks writes/MCP despite empty server workspace',async t=>{
  const f=await localFixture(t,{protectedPaths:['private'],disallowExternalMcp:true},{externalMcpCall:()=>assert.fail('external dispatch forbidden')});
  await denied(f.runtime,'write',{path:'private/a',content:'x'},'POLICY_PROTECTED_PATH');
  await denied(f.runtime,'external_mcp_call',call,'POLICY_MCP_DISABLED');
  assert(f.events.some(event=>event.operation==='policy_snapshot'));
  assert.equal(f.events.some(event=>['write','edit'].includes(event.operation)),false);
});

test('real local bridge reserves full edit bytes and forwards immutable preflight hash',async t=>{
  const f=await localFixture(t,{maxFilesModifiedPerTurn:1,maxBytesWrittenPerTurn:1024});
  await f.runtime.execute('write',{path:'a',content:'你'.repeat(100)});
  await f.runtime.execute('edit',{path:'a',oldText:'你'.repeat(100),newText:'好'.repeat(200)});
  assert.equal(await fs.readFile(path.join(f.local,'a'),'utf8'),'好'.repeat(200));
  assert.deepEqual(f.runtime.policy.usage(),{filesModified:1,bytesWritten:900});
  const mutations=f.events.filter(event=>['write','edit'].includes(event.operation));
  assert.equal(mutations[0].arguments.policyBeforeHash,null);assert.match(mutations[1].arguments.policyBeforeHash,/^[0-9a-f]{64}$/);
  await denied(f.runtime,'edit',{path:'a',oldText:'好'.repeat(200),newText:'x'.repeat(125)},'POLICY_TURN_BYTE_LIMIT');
  assert.equal(f.events.filter(event=>['write','edit'].includes(event.operation)).length,2);
});

test('unsupported local policy/preflight responses fail closed without falling back to server files',async t=>{
  const f=await fixture(t);
  const runtime=new LocalToolRuntime({workspace:f.workspace,approvalMode:'allow'});
  runtime.exchange=async()=>{throw new Error('private root / secret unsupported');};
  const error=await denied(runtime,'write',{path:'a',content:'x'},'POLICY_READ_ERROR');assert.doesNotMatch(error.message,/private|secret/);
  runtime.exchange=async operation=>operation==='policy_snapshot'?JSON.stringify({version:1,missing:true}):'invalid preparation';
  await denied(runtime,'write',{path:'a',content:'x'},'POLICY_LOCAL_UNSUPPORTED');
  assert.deepEqual(await fs.readdir(f.workspace),[]);
});
