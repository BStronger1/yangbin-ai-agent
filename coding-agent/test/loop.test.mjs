import test from 'node:test';import assert from 'node:assert/strict';import {selectStrategy,LoopController} from '../src/loop/controller.mjs';
const make=opts=>new LoopController({strategy:selectStrategy({prompt:'修改文件'}),...opts});
test('auto exposes read-only skill lookup only for explicit lookup intent',()=>{
 for(const prompt of ['请查询可用技能。','列出当前账号的 Skill。','请查看技能指引。','调用 skill_lookup。','Please look up matching skills.','Find my skills.','skill_lookup({limit: 5})']){
  assert.equal(selectStrategy({prompt}).mode,'react',prompt);assert.equal(selectStrategy({prompt}).toolsEnabled,true,prompt);
 }
 for(const prompt of ['技能是什么？','解释如何查询技能。','怎么查看技能指引？','查询技能是什么意思？','不要查询技能。','请勿调用 skill_lookup。','无需再查找技能。','Explain how to look up skills.','How do I use skill_lookup?','Do not query skills.','Please don’t call skill_lookup.'])assert.equal(selectStrategy({prompt}).mode,'direct',prompt);
 assert.equal(selectStrategy({mode:'direct',prompt:'查询技能。'}).toolsEnabled,false);
 assert.throws(()=>selectStrategy({prompt:'查询技能。',toolsAvailable:false}),/授权/);
});
test('simple direct, tool and complex plans, explicit team unavailable honest rejection',()=>{assert.equal(selectStrategy({prompt:'你好'}).mode,'direct');assert.equal(selectStrategy({prompt:'修改文件'}).mode,'react');assert.equal(selectStrategy({prompt:'重构并且测试'}).mode,'plan');assert.throws(()=>selectStrategy({prompt:'启用多智能体完成任务'}),/未启动/);assert.throws(()=>selectStrategy({mode:'root'}));});
test('auto exposes tools for explicit external MCP calls including the default Coding request',()=>{
 for(const prompt of ['调用指定已授权外部 MCP 工具，严格遵守用户审批结果。','请使用账号已授权的 MCP 工具。','请执行 external_mcp_call。','Please invoke the authorized external MCP tool.','Call external_mcp_call with the saved server ID.','external_mcp_call({serverId: "saved-id"})']){
  const strategy=selectStrategy({prompt});assert.equal(strategy.mode,'react',prompt);assert.equal(strategy.toolsEnabled,true,prompt);
 }
});
test('auto keeps explanatory MCP mentions and usage questions in direct mode',()=>{
 for(const prompt of ['MCP 是什么？','解释一下如何调用外部 MCP 工具。','给我说明怎么使用 external_mcp_call。','external_mcp_call 的审批机制是什么？','调用 MCP 是什么意思？','Explain how to call an external MCP tool.','How do I use external_mcp_call?']){
  const strategy=selectStrategy({prompt});assert.equal(strategy.mode,'direct',prompt);assert.equal(strategy.toolsEnabled,false,prompt);
 }
});
test('auto does not interpret a request not to invoke external MCP as invocation intent',()=>{
 for(const prompt of ['不要调用外部 MCP 工具。','请勿使用 external_mcp_call。','无需执行 external_mcp_call。','Do not call external MCP tools.','Please don’t invoke external_mcp_call.'])assert.equal(selectStrategy({prompt}).mode,'direct',prompt);
});
test('explicit strategy and unavailable tool authorization still override MCP invocation routing',()=>{
 assert.equal(selectStrategy({mode:'direct',prompt:'调用外部 MCP 工具。'}).toolsEnabled,false);
 assert.equal(selectStrategy({mode:'check',prompt:'调用外部 MCP 工具。'}).mode,'check');
 assert.equal(selectStrategy({prompt:'重构文件并且调用外部 MCP 工具。'}).mode,'plan');
 assert.throws(()=>selectStrategy({prompt:'调用外部 MCP 工具。',toolsAvailable:false}),/授权/);
});
test('steps, wall time, cancellation and independent feedback bound execution',()=>{let now=0;const c=make({maxSteps:1,clock:()=>now,maxMs:10});c.beforeModel();assert.throws(()=>c.beforeModel(),/step/);now=11;assert.throws(()=>c.check(),/time/);const abort=new AbortController(),d=make({signal:abort.signal});abort.abort();assert.throws(()=>d.beforeModel());const r=make({maxReflections:1});assert.throws(()=>r.reflect({externalFeedback:''}),/feedback/);r.reflect({externalFeedback:'test failed'});assert.throws(()=>r.reflect({externalFeedback:'test failed'}),/Reflection/);});
test('unknown write cannot replay, repeated failures stop, summary failure is final',()=>{const c=make({maxNoProgress:1});const f=c.beforeTool({callId:'a',name:'write',args:{path:'x'},sideEffect:true});assert.throws(()=>c.beforeTool({callId:'b',name:'write',args:{path:'x'},sideEffect:true}),/Unknown/);c.afterTool({fingerprint:f,result:'failed',ok:false});assert.equal(c.strategy.mode,'check');assert.throws(()=>c.afterTool({fingerprint:f,result:'failed',ok:false}),/progress/);const d=make();d.summaryFailed();assert.throws(()=>d.beforeModel(),/stopped/);});

test('unknown side effect cannot replay by reordering nested arguments',()=>{const c=make();c.beforeTool({callId:'charge1',name:'mcp__charge',args:{amount:10,account:{id:'fixture',currency:'CNY'}},sideEffect:true});assert.throws(()=>c.beforeTool({callId:'charge2',name:'mcp__charge',args:{account:{currency:'CNY',id:'fixture'},amount:10},sideEffect:true}),/Unknown/);});
