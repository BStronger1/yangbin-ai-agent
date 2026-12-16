import fs from 'node:fs/promises';
import {appendFileSync} from 'node:fs';
import path from 'node:path';
import {pathToFileURL} from 'node:url';

// Each arm loads its own product implementation and native directory bridge.
const [release,workspace,output] = process.argv.slice(2);
const moduleAt = file => import(pathToFileURL(path.join(release,file)).href);
const {runAgent} = await moduleAt('coding-agent/src/agent.mjs');
const {nativeDirectory} = await moduleAt('desktop/native-directory.mjs');
const signal = AbortSignal.timeout(900000);
const directory = await nativeDirectory(workspace,{dependencyRoot:process.env.SWE_PUBLIC_TEST_ROOTFS,
  publicSourceManifest:process.env.SWE_PUBLIC_SOURCE_MANIFEST,signal});
const sessionDir = path.join(output,'session');
const managed = path.join(output,'managed');
await fs.mkdir(managed,{recursive:true});
const prompt = await fs.readFile(path.join(output,'issue.txt'),'utf8');
const model = 'deepseek-v4.1-flash-1017';
const environment = {
  CODING_MODEL_MODEL:model, CODING_MODEL_PROVIDER:'deepseek',
  CODING_MODEL_BASE_URL:process.env.REPAIR_EVAL_BASE_URL,
  CODING_MODEL_API_KEY:process.env.REPAIR_EVAL_API_KEY, CODING_MODEL_ALLOW_PRIVATE:new URL(process.env.REPAIR_EVAL_BASE_URL).hostname==='127.0.0.1'?'true':'false',
  CODING_GOVERNANCE_REQUIRED:'true',CODING_LONG_TERM_MEMORY:'off'
};
let tools,gate,requests=0,successfulRequests=0;
function record(event) {
  appendFileSync(path.join(output,'events.jsonl'),JSON.stringify({...event,at:Date.now()})+'\n');
}
let pendingIo = Promise.resolve();
function emit(event) {
  const {type,operation,requestId,toolName,status} = event;
  if (type === 'model_request') {
    requests++; record({type,requestId}); gate.permission({requestId,approved:true});
  } else if (type === 'model_usage') {
    if(status==='SUCCEEDED') successfulRequests++;
    record({type,requestId,status,inputTokens:event.inputTokens,outputTokens:event.outputTokens});
  } else if (type === 'local_fs') {
    pendingIo = pendingIo.then(async()=>{
      try {
        const output = await directory.execute(operation,event.arguments);
        tools.localResult({requestId,ok:true,output});
      } catch(error) { tools.localResult({requestId,ok:false,output:error.message}); }
    });
  } else if (type === 'approval_required') {
    tools.approve(event.approvalId,['write','edit','verify_tests'].includes(toolName));
  } else if (type === 'repair_verification') {
    record({type,status,runner:event.runner,target:event.target,snapshotHash:event.snapshotHash,testsRun:event.testsRun,baselineFailed:event.baselineFailed,exitCode:event.exitCode});
  } else if (type === 'tool_end' || type === 'context') {
    record({type,toolName,status,ok:event.ok,error:event.error});
  }
}
let status='SUCCEEDED',error;
const taskId=path.basename(output);
const identity={accountId:'swe-pair',projectId:taskId,sessionId:taskId,taskId,agentId:'solver'};
try {
  await runAgent({workspace:managed,sessionDir,prompt,approvalMode:'on-risk',execution:{localFiles:true,mode:'react',
    identity,limits:{maxRequests:60,maxTokens:1000000}}},
    {emit,signal,onTools:value=>{tools=value;},onGate:value=>{gate=value;}},environment);
} catch(e) {status='FAILED';error=String(e.message).replaceAll(environment.CODING_MODEL_API_KEY,'[redacted]');}
await pendingIo;
await fs.writeFile(path.join(output,'outcome.json'),JSON.stringify({status,error,model,requests,successfulRequests}));
