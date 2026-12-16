import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import {nativeDirectory} from '../native-directory.mjs';
import {LocalToolRuntime} from '../../coding-agent/src/local-tools.mjs';

test('local runtime reads actual host policy, budgets exact edits and never dispatches protected writes or MCP', async t => {
  const root=await fs.mkdtemp(path.join(os.tmpdir(),'wave13-policy-runtime-'));
  t.after(()=>fs.rm(root,{recursive:true,force:true}));
  const repo=path.join(root,'repo'),identity=path.join(root,'server-identity');
  await fs.mkdir(repo);await fs.mkdir(identity);
  await fs.writeFile(path.join(repo,'.yangbin-policy.json'),JSON.stringify({protectedPaths:['deploy/**'],maxFilesModifiedPerTurn:1,maxBytesWrittenPerTurn:1024,disallowExternalMcp:true,requireApprovalForPaths:['a.txt']}));
  await fs.writeFile(path.join(repo,'a.txt'),'old');
  const host=await nativeDirectory(repo),events=[],operations=[];
  let runtime,hostCalls=0,approvals=0;
  runtime=new LocalToolRuntime({workspace:identity,approvalMode:'allow',externalMcpCall:async()=>{hostCalls++;throw new Error('must not run');},emit:event=>{
    events.push(event);
    if(event.type==='approval_required'){approvals++;queueMicrotask(()=>runtime.approve(event.approvalId,true));}
    if(event.type==='local_fs')queueMicrotask(async()=>{
      operations.push(event.operation);
      try{runtime.localResult({requestId:event.requestId,ok:true,output:await host.execute(event.operation,event.arguments)});}
      catch(error){runtime.localResult({requestId:event.requestId,ok:false,output:error.message,...(error.mutationReceipt?{mutationReceipt:error.mutationReceipt}:{})});}
    });
  }});
  await runtime.init();
  await runtime.execute('read',{path:'a.txt'});
  await runtime.execute('edit',{path:'a.txt',oldText:'old',newText:'新'});
  assert.equal(await fs.readFile(path.join(repo,'a.txt'),'utf8'),'新');
  assert.equal(approvals,1);
  assert.deepEqual(runtime.policy.usage(),{filesModified:1,bytesWritten:3});
  for(const [name,args,code] of [
    ['write',{path:'deploy/x.txt',content:'x'},'POLICY_PROTECTED_PATH'],
    ['write',{path:'.yangbin-policy.json',content:'{}'},'POLICY_SELF_MODIFICATION_BLOCKED'],
    ['write',{path:'new.txt',content:'x'},'POLICY_TURN_FILE_LIMIT'],
    ['write',{path:'a.txt',content:'x'.repeat(1024)},'POLICY_TURN_BYTE_LIMIT'],
    ['external_mcp_call',{serverId:'11111111-1111-4111-8111-111111111111',toolName:'lookup',arguments:{}},'POLICY_MCP_DISABLED'],
  ]) await assert.rejects(runtime.execute(name,args),error=>error.code===code&&error.mutationReceipt?.effect==='NO_EFFECT');
  assert.equal(hostCalls,0);
  assert.equal(operations.filter(name=>name==='edit'||name==='write').length,1);
  assert.equal(events.filter(event=>event.policyViolation).length,5);
  assert.equal(events.filter(event=>event.policyViolation).every(event=>event.mutationReceipt.effect==='NO_EFFECT'),true);
  assert.equal(await fs.stat(path.join(repo,'new.txt')).catch(()=>null),null);
});
