#!/usr/bin/env node
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline/promises';
import { ToolRuntime } from '../src/tools.mjs';
import { codeSearch, formatCodeSearch, repoMap, gitInspect, validatePath } from '../src/repo-nav.mjs';

const help = `yangbin-code (Node >=22.19)
  graph --seed <file> [dir] [--max-chars 12000]
  map [dir] [--max-chars 12000]
  search <query> [dir] [--regex] [--glob *.py] [--max 50]
  git <status|diff|log|blame> [--workspace .] [--path file] [--limit 15]
  review [--workspace .] [--base HEAD]
  pr-prepare --title "..." [--issue 1] [--workspace .] [--base HEAD]
  acp [--workspace .]
  doctor [dir]
  run --prompt "..." [--workspace .] [--approval on-risk]
`;
async function main() {
  const [major,minor]=process.versions.node.split('.').map(Number);
  if(major<22 || major===22 && minor<19)throw new Error('Node >=22.19 is required');
  const [command,...args]=process.argv.slice(2);
  if(!command || ['--help','-h','help'].includes(command)){process.stdout.write(help);return;}
  const accepted={graph:['seed','max-chars'],map:['max-chars'],search:['regex','glob','max'],git:['workspace','path','limit','ref','start-line','end-line'],review:['workspace','base'],'pr-prepare':['title','issue','workspace','base'],acp:['workspace'],doctor:[],run:['prompt','workspace','approval']}[command];
  if(!accepted)throw new Error('Unknown command. Use --help');
  const options={},positional=[];
  for(let index=0;index<args.length;index++){
    const token=args[index];
    if(token.startsWith('--')){
      const key=token.slice(2);if(!accepted.includes(key))throw new Error(`Unknown option: ${token}`);
      if(key==='regex')options[key]=true;
      else {if(index+1>=args.length || args[index+1].startsWith('--'))throw new Error(`Missing value for ${token}`);options[key]=args[++index];}
    }else positional.push(token);
  }
  const maxPositions={graph:1,map:1,search:2,git:1,review:1,'pr-prepare':0,acp:1,doctor:1,run:0}[command];
  if(positional.length>maxPositions)throw new Error('Too many positional arguments');
  for(const key of ['max-chars','max','limit','start-line','end-line','issue'])if(options[key]!=null && !/^\d+$/.test(options[key]))throw new Error(`Invalid numeric option --${key}`);
  const workspace=path.resolve(options.workspace || positional[command==='search'?1:0] && !['git','run','pr-prepare'].includes(command) && positional[command==='search'?1:0] || '.');
  const controller=new AbortController();
  process.once('SIGINT',()=>controller.abort());
  const runtime=new ToolRuntime({workspace,signal:controller.signal});await runtime.init();
  const scope={workspace:runtime.workspace,resolve:runtime.resolve.bind(runtime),signal:controller.signal};
  if(command==='graph'){
    if(!options.seed)throw new Error('graph requires --seed <file>');
    const {buildSymbolDependencyGraph,extractContextSubgraph}=await import('../src/symbol-graph.mjs');
    validatePath(options.seed,false);
    const graph=await buildSymbolDependencyGraph({...scope,workspace});
    const result=extractContextSubgraph({graph,seedFiles:[options.seed],maxChars:options['max-chars']});
    if(!result.selectedFiles.length)throw new Error('Seed not indexed or budget too small');
    process.stdout.write(result.text+'\n');
  }
  else if(command==='map')process.stdout.write((await repoMap({...scope,maxChars:options['max-chars']})).text+'\n');
  else if(command==='search')process.stdout.write(formatCodeSearch(await codeSearch({...scope,query:positional[0],regex:options.regex,glob:options.glob,maxMatches:options.max??50}))+'\n');
  else if(command==='git')process.stdout.write(await gitInspect({...scope,action:positional[0],path:options.path,ref:options.ref,limit:options.limit,startLine:options['start-line'],endLine:options['end-line']})+'\n');
  else if(command==='review'){
    const {prepareIssueDraftPr}=await import('../src/pr-workflow.mjs');
    const res=await prepareIssueDraftPr({workspace:runtime.workspace,issueTitle:'Local Code Review',baseRef:options.base||'HEAD'});
    process.stdout.write(JSON.stringify(res.review,null,2)+'\n');
  }else if(command==='pr-prepare'){
    const {prepareIssueDraftPr}=await import('../src/pr-workflow.mjs');
    const res=await prepareIssueDraftPr({workspace:runtime.workspace,issueTitle:options.title||'Issue fix',issueNumber:Number(options.issue||1),baseRef:options.base||'HEAD'});
    process.stdout.write(JSON.stringify(res,null,2)+'\n');
  }else if(command==='acp'){
    const {startAcpStdio}=await import('../src/acp-server.mjs');
    await startAcpStdio(runtime.workspace);
  }else if(command==='doctor'){
    const map=await repoMap(scope);let git;
    try{git={isRepository:true,status:await gitInspect({...scope,action:'status'})};}catch(error){git={isRepository:false,error:error.message};}
    process.stdout.write(JSON.stringify({node:process.version,workspace:runtime.workspace,sandbox:runtime.sandbox,git,repoMap:{fileCount:map.totalFiles,symbolCount:map.totalSymbols,truncated:map.truncated}},null,2)+'\n');
  }else{
    if(!options.prompt?.trim())throw new Error('run requires --prompt "your task"');
    if(!process.env.CODING_MODEL_API_KEY || !process.env.CODING_MODEL_BASE_URL || !(process.env.CODING_MODEL_MODEL || process.env.CODING_MODEL_NAME))throw new Error('Configure CODING_MODEL_API_KEY, CODING_MODEL_BASE_URL and CODING_MODEL_MODEL (or CODING_MODEL_NAME) before run. map/search/git/doctor run locally without a model.');
    const {runAgent}=await import('../src/agent.mjs');
    const sessionDir=await fs.mkdtemp(path.join(os.tmpdir(),'yangbin-code-session-'));
    let tools, input;
    const emit=event=>{
      if(event.type==='text_delta')process.stdout.write(event.delta);
      if(event.type==='approval_required'){
        if(!process.stdin.isTTY){tools.approve(event.approvalId,false);process.stderr.write('\nApproval requires an interactive terminal.\n');return;}
        input??=readline.createInterface({input:process.stdin,output:process.stderr});
        input.question(`\nApprove ${event.toolName} ${JSON.stringify(event.arguments)}? [y/N] `).then(answer=>{try{tools.approve(event.approvalId,/^y(?:es)?$/i.test(answer.trim()));}catch{}}).catch(()=>tools.cancel());
      }
    };
    try{await runAgent({workspace:runtime.workspace,sessionDir,prompt:options.prompt,approvalMode:options.approval || 'on-risk'},{signal:controller.signal,emit,onTools:value=>{tools=value;}});process.stdout.write('\n');}
    finally{input?.close();process.stderr.write(`Session: ${sessionDir}\n`);}
  }
}
main().catch(error=>{process.stderr.write(`yangbin-code: ${error.message}\n`);process.exitCode=1;});
