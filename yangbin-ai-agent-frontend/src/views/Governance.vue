<script setup>
import { useInspectorSnapshot } from '../composables/workspaceTools'
import {ref,computed,onBeforeUnmount,watch} from 'vue'
import WorkspaceLayout from '../components/WorkspaceLayout.vue'
import PiiGuardBadge from '../components/PiiGuardBadge.vue'
import GovernanceAnalytics from '../components/GovernanceAnalytics.vue'
import EvalStudioCard from '../components/EvalStudioCard.vue'
import AutonomousJobsCard from '../components/AutonomousJobsCard.vue'
import RouterSimulator from '../components/RouterSimulator.vue'
import DualGraphConsole from '../components/DualGraphConsole.vue'
import {api,errorMessage} from '../workspace-api'
import {auth} from '../auth'
import {downloadBlob} from '../downloads'
const summary=ref(null),events=ref([]),health=ref(null),error=ref(''),loading=ref(false),memo=ref(''),saved=ref(''),saving=ref(false)
const routerStatus=ref(null),routerCapability=ref(null)
const flywheelExporting=ref(false),flywheelError=ref(''),flywheelSaved=ref('')
const flywheelStats=computed(()=>summary.value?.flywheelStats||null)
const feedbackCount=value=>Number.isSafeInteger(value)&&value>=0?value:null
const flywheelAvailable=computed(()=>feedbackCount(flywheelStats.value?.totalEscalationFeedback)!==null)
const feedbackRetention=computed(()=>feedbackCount(flywheelStats.value?.retention?.feedbackLimit)??500)
const intentLabels={coding_debug_repair:'代码调试与修复',general_chat_qa:'通用问答',knowledge_rag_query:'知识库检索',local_file_workspace_op:'本地文件操作',memory_manage_recall:'记忆管理与回忆',out_of_scope_or_unsafe:'安全与范围边界',task_plan_clarify:'任务规划与澄清',tool_mcp_a2a_orchestration:'工具编排',writing_blog_edit:'写作与编辑',ocr_text_screenshot:'截图文字识别',single_chart_ui:'单图表与界面',multi_image_complex:'复杂多图理解',visual_code_debug:'视觉代码调试'}
const upgradePath=item=>[['local','flash','pro'],['mm_ocr_text','mm_local_vlm','mm_cloud_vlm']].some(tiers=>tiers.includes(item?.originalTier)&&tiers.indexOf(item.requestedTier)>tiers.indexOf(item.originalTier))
const flywheelHotspots=computed(()=>(Array.isArray(flywheelStats.value?.escalationHotspots)?flywheelStats.value.escalationHotspots:[]).filter(item=>Object.hasOwn(intentLabels,item?.intent)&&upgradePath(item)&&feedbackCount(item.count)>0).slice(0,10))
const flywheelIntents=computed(()=>(Array.isArray(flywheelStats.value?.intentDistribution)?flywheelStats.value.intentDistribution:[]).filter(item=>Object.hasOwn(intentLabels,item?.intent)&&feedbackCount(item.count)>0).slice(0,10))
let flywheelEpoch=0
function resetFlywheel(){flywheelEpoch++;flywheelExporting.value=false;flywheelError.value='';flywheelSaved.value=''}
async function exportFlywheel(){
 if(flywheelExporting.value||!flywheelAvailable.value||!auth.user?.id)return
 const token=++flywheelEpoch,owner=auth.user.id;flywheelExporting.value=true;flywheelError.value='';flywheelSaved.value=''
 try{
  // Preserve numeric JSON spellings (for example 1.0) covered by the server's fingerprint.
  const {data:payload}=await api.get('/ai/governance/flywheel/export',{responseType:'text'})
  if(closed||token!==flywheelEpoch||owner!==auth.user?.id)return
  const data=JSON.parse(payload)
  if(data?.schemaVersion!=='flywheel-v1'||data?.redacted!==true||!Array.isArray(data.feedbackEntries)||!Array.isArray(data.failedTraces)||!/^[a-f0-9]{64}$/.test(data.fingerprintSha256||''))throw new Error('Invalid flywheel export')
  downloadBlob(new Blob([payload],{type:'application/json;charset=utf-8'}),'router-feedback-flywheel.json')
  flywheelSaved.value='脱敏飞轮包已导出，包含完整性指纹。'
 }catch{if(!closed&&token===flywheelEpoch&&owner===auth.user?.id)flywheelError.value='脱敏飞轮包导出失败，请稍后重试。'}
 finally{if(token===flywheelEpoch)flywheelExporting.value=false}
}
const traces=ref([]),tracesAvailable=ref(false),traceFilter=ref('all'),expandedTrace=ref(null),traceDetail=ref(null),traceLoading=ref(false),traceError=ref(''),exporting=ref(false),exportPreview=ref(null)
useInspectorSnapshot(() => {
  const spans = traceDetail.value?.spans
  return {
    title: '治理与运行状态',
    router: [['累计决策', routerStatus.value?.totalDecisions], ['路由均值 (ms)', latencyProfile.value?.avgRouterLatencyMs]],
    security: [['当前 Trace · PII 检查次数', Array.isArray(spans) ? spans.filter(span => span.kind === 'pii_guard').length : null]],
    sla: [['端到端 P95 (ms)', latencyProfile.value?.p95DurationMs], ['首字 P95 (ms)', latencyProfile.value?.p95TtftMs]],
  }
})
const queryTraces=ref(null),refreshVersion=ref(0)
const abnormalTrace=item=>['FAILED','UNKNOWN','CANCELLED'].includes(item?.status)
const visibleTraces=computed(()=>traceFilter.value==='abnormal'?(queryTraces.value??traces.value).filter(abnormalTrace):(queryTraces.value??traces.value))
const spanLabels={router:'路由',rag:'检索',memory:'记忆',llm:'模型',tool:'工具',verify:'验证',vision:'视觉理解',visual_check:'视觉检查',pii_guard:'PII 保护'}
const finiteMs=value=>Math.max(0,Number.isFinite(Number(value))?Number(value):0)
const traceDuration=item=>Math.max(1,finiteMs(item?.durationMs),...(item?.spans||[]).map(span=>finiteMs(span.offsetMs)+finiteMs(span.durationMs)))
const spanStyle=(span,item)=>({left:`${Math.min(100,finiteMs(span.offsetMs)/traceDuration(item)*100)}%`,width:`${Math.max(0,Math.min(100-finiteMs(span.offsetMs)/traceDuration(item)*100,finiteMs(span.durationMs)/traceDuration(item)*100))}%`})
const dagNodeNames=new Set(['dag_planner','dag_researcher','dag_analyst','dag_synthesizer','dag_verifier','dag_reviser'])
const dagSpans=item=>(Array.isArray(item?.spans)?item.spans:[]).filter(span=>dagNodeNames.has(span.name)&&finiteMs(span.durationMs)>0)
const overlappingSpans=item=>{const spans=dagSpans(item);return spans.filter(span=>spans.some(other=>other!==span&&finiteMs(span.offsetMs)<finiteMs(other.offsetMs)+finiteMs(other.durationMs)&&finiteMs(other.offsetMs)<finiteMs(span.offsetMs)+finiteMs(span.durationMs)))}
const hasParallel=item=>overlappingSpans(item).length>1
const isParallelSpan=(span,item)=>overlappingSpans(item).some(other=>other.spanId===span.spanId)
function applyQueryResults(items){queryTraces.value=items;traceFilter.value='all';resetTrace()}
const metaCounters=new Set(['hitCount','durationMs','latencyMs','ttftMs','tpotMs','inputTokens','outputTokens','count','attempts','toolCount','passedCount','failedCount'])
const metaBooleans=new Set(['shadowOnly','applied','fallback'])
const metaEnums={tier:new Set(['local','flash','pro','mm_ocr_text','mm_local_vlm','mm_cloud_vlm','abstain','unknown']),intent:new Set(['coding_debug_repair','general_chat_qa','knowledge_rag_query','local_file_workspace_op','memory_manage_recall','out_of_scope_or_unsafe','task_plan_clarify','tool_mcp_a2a_orchestration','writing_blog_edit','ocr_text_screenshot','single_chart_ui','multi_image_complex','visual_code_debug','unknown']),modality:new Set(['text','multimodal']),routingModality:new Set(['text','multimodal']),retrievalMode:new Set(['DENSE_ONLY','BM25_ONLY','HYBRID_RRF','HYBRID_RRF_RERANK','UNKNOWN'])}
// Only operational scalars become chips; arbitrary nested or text payloads stay invisible.
const metadataChips=meta=>Object.entries(meta||{}).filter(([key,value])=>metaBooleans.has(key)&&typeof value==='boolean'||metaCounters.has(key)&&typeof value==='number'&&Number.isFinite(value)&&value>=0||Object.hasOwn(metaEnums,key)&&metaEnums[key].has(value)).slice(0,12)
let traceEpoch=0
function resetTrace(){traceEpoch++;expandedTrace.value=null;traceDetail.value=null;traceLoading.value=false;traceError.value='';exporting.value=false;exportPreview.value=null}
function filterTraces(value){traceFilter.value=value;resetTrace()}
async function openTrace(item){
 if(expandedTrace.value===item.traceId){resetTrace();return}
 resetTrace();expandedTrace.value=item.traceId;traceDetail.value=item;traceLoading.value=true
 const token=traceEpoch,owner=auth.user?.id
 try{const {data}=await api.get(`/ai/governance/traces/${encodeURIComponent(item.traceId)}`);if(!closed&&token===traceEpoch&&owner===auth.user?.id&&data?.traceId===item.traceId)traceDetail.value=data}
 catch{if(!closed&&token===traceEpoch&&owner===auth.user?.id)traceError.value='详情暂不可用，显示最近读取的执行轨迹。'}
 finally{if(token===traceEpoch)traceLoading.value=false}
}
async function exportTrace(){
 const item=traceDetail.value;if(!item||exporting.value)return
 const token=traceEpoch,owner=auth.user?.id;exporting.value=true;traceError.value='';exportPreview.value=null
 try{
  const {data}=await api.post(`/ai/governance/traces/${encodeURIComponent(item.traceId)}/export-eval`)
  if(closed||token!==traceEpoch||owner!==auth.user?.id)return
  if(data?.schemaVersion!=='yangbin-eval-case-v1'||data?.redacted!==true||data?.traceId!==item.traceId)throw new Error('Invalid export')
  const json=JSON.stringify(data,null,2),url=URL.createObjectURL(new Blob([json],{type:'application/json'})),link=document.createElement('a')
  link.href=url;link.download=`eval-case-${String(item.traceId).replace(/[^a-zA-Z0-9_-]/g,'_')}.json`;document.body.appendChild(link);link.click();link.remove();setTimeout(()=>URL.revokeObjectURL(url),1000)
  exportPreview.value=json
 }catch{if(!closed&&token===traceEpoch&&owner===auth.user?.id)traceError.value='评测样例导出失败，请稍后重试。'}
 finally{if(token===traceEpoch)exporting.value=false}
}
const routerCanaryActive=computed(()=>Boolean(routerStatus.value?.canaryActive||routerCapability.value?.canaryActive))
const escalationFeedbackCount=computed(()=>Number.isSafeInteger(routerStatus.value?.escalationFeedbackCount)&&routerStatus.value.escalationFeedbackCount>=0?routerStatus.value.escalationFeedbackCount:null)
const routerStateLabel=computed(()=>routerCapability.value?.enabled!==true?'默认关闭':routerCanaryActive.value?'金丝雀灰度（仅本账号生效）':routerStatus.value?.shadowOnly||routerCapability.value?.shadowOnly?'影子模式':'全量灰度已启用')
const multimodalEnabled=computed(()=>routerStatus.value?.multimodalEnabled ?? routerCapability.value?.multimodalEnabled)
const multimodalTiers=[{key:'mm_ocr_text',name:'OCR+轻量文本'},{key:'mm_local_vlm',name:'本地 7B VLM'},{key:'mm_cloud_vlm',name:'云端旗舰 VLM'}]
const hasMultimodalCounts=computed(()=>multimodalTiers.some(tier=>Object.hasOwn(routerStatus.value?.tierCounts||{},tier.key)))
const routerTiers=computed(()=>[{key:'local',name:'Qwen3-4B'},{key:'flash',name:'DeepSeek Flash'},{key:'pro',name:'DeepSeek Pro'},...(multimodalEnabled.value===true||hasMultimodalCounts.value?multimodalTiers:[]),{key:'abstain',name:'安全回退'}])
const tierCount=key=>{const value=Number(routerStatus.value?.tierCounts?.[key]);return Number.isFinite(value)&&value>=0?value:0}
const tierTotal=computed(()=>routerTiers.value.reduce((sum,tier)=>sum+tierCount(tier.key),0))
const tierPercent=key=>tierTotal.value?tierCount(key)/tierTotal.value*100:0
// Old installations and fixtures omit router endpoints. Capabilities is the opt-in gate.
async function readRouter(){
 const {data:capabilities}=await api.get('/ai/capabilities')
 if(capabilities?.router?.enabled!==true)return {capability:capabilities?.router||null,status:null}
 const [result]=await Promise.allSettled([api.get('/ai/router/status')])
 return {capability:capabilities.router,status:result.status==='fulfilled'?result.value.data:null}
}
let epoch=0,closed=false
const labels={RUNNING:'运行中',SUCCEEDED:'成功',FAILED:'失败',CANCELLED:'取消',UNKNOWN:'结果未知'}
const number=value=>value==null?'未知':Number(value).toLocaleString('zh-CN')
const metricMs=(value,digits=0)=>value==null?'暂无样本':Number(value).toFixed(digits)
const latencyProfile=computed(()=>summary.value?.latency||null)
async function refresh(){if(!auth.user?.id||saving.value)return;const token=++epoch;loading.value=true;error.value='';resetFlywheel();const owner=auth.user?.id
 try{const values=await Promise.allSettled([api.get('/ai/governance'),api.get('/ai/governance/events'),api.get('/ai/manus/memory'),auth.user?.role==='admin'?api.get('/ops/health'):Promise.resolve({data:null}),readRouter(),api.get('/ai/governance/traces',{params:{limit:200}})]);if(closed||token!==epoch||owner!==auth.user?.id)return
 if(values[0].status==='fulfilled')summary.value=values[0].value.data
 if(values[1].status==='fulfilled')events.value=values[1].value.data||[]
 if(values[2].status==='fulfilled')memo.value=values[2].value.data?.text||''
 health.value=values[3].status==='fulfilled'?values[3].value.data:null
 routerCapability.value=values[4].status==='fulfilled'?values[4].value.capability:null
 routerStatus.value=values[4].status==='fulfilled'?values[4].value.status:null
 tracesAvailable.value=values[5].status==='fulfilled'&&Array.isArray(values[5].value.data)
 traces.value=tracesAvailable.value?values[5].value.data:[];refreshVersion.value++;resetTrace()
 const failure=values.slice(0,4).find(value=>value.status==='rejected');if(failure)error.value=errorMessage(failure.reason)
 }catch(e){if(token===epoch)error.value=errorMessage(e)}finally{if(token===epoch)loading.value=false}}
async function save(nextText=memo.value){if(saving.value||loading.value||!auth.user?.id)return;const owner=auth.user?.id,token=epoch;saving.value=true;saved.value='';error.value='';try{await api.put('/ai/manus/memory',{text:nextText});if(!closed&&owner===auth.user?.id&&token===epoch){memo.value=nextText;saved.value='已保存；下一轮主对话将使用此便签。'}}catch(e){if(!closed&&owner===auth.user?.id&&token===epoch)error.value=errorMessage(e)}finally{if(token===epoch)saving.value=false}}
watch(()=>auth.user?.id,user=>{epoch++;summary.value=null;events.value=[];health.value=null;routerStatus.value=null;routerCapability.value=null;traces.value=[];queryTraces.value=null;tracesAvailable.value=false;traceFilter.value='all';resetTrace();resetFlywheel();memo.value='';saved.value='';error.value='';loading.value=false;saving.value=false;if(user)refresh()},{immediate:true})
onBeforeUnmount(()=>{closed=true;epoch++;traceEpoch++;flywheelEpoch++})
</script>
<template><WorkspaceLayout title="用量与运行状态" description="查看当前账号的调用额度、已知用量和最近执行状态。">
<div class="row"><button @click="refresh" :disabled="loading||saving">{{loading?'读取中…':'刷新状态'}}</button><span v-if="summary" class="muted">日账期 {{summary.day}} · {{summary.timezone}}</span></div><p v-if="error" role="alert" class="error">{{error}}</p>
<template v-if="summary"><div class="metrics-grid"><section class="panel"><h2>今日模型调用</h2><strong>{{number(summary.requests)}} / {{number(summary?.limits?.dailyRequests)}}</strong><p>受治理的模型请求计数</p></section><section class="panel"><h2>Token 预算占用</h2><strong>{{number(summary.budgetChargedTokens)}} / {{number(summary?.limits?.dailyTokens)}}</strong><p>已知用量 {{number(summary.knownTokens)}}；未知用量调用 {{number(summary.unknownUsageRequests)}}</p></section><section class="panel"><h2>正在执行</h2><strong>{{number(summary.active)}} / {{number(summary?.limits?.accountConcurrency)}}</strong><p>费用未知：尚未配置供应商价格，不能把 Token 额度当作金额预算。</p></section></div>
<p class="notice" role="status" v-if="summary.remainingTokens===0||summary.requests>=summary?.limits?.dailyRequests">今日额度已用完，新模型请求会被拒绝。已发送的请求可能仍由供应商计费。</p><p class="notice" v-else-if="summary.failures">今日存在 {{summary.failures}} 条失败、取消或结果未知记录。请根据调用编号定位，避免重复发送结果未明的任务。</p>
<p class="muted">每次调用按预留估算与已知用量的较大值占用预算，未知用量保留预留额度；实际费用与 Token 以供应商账单为准。{{summary.scope}}</p>
<section class="panel latency-profiler" data-testid="latency-profiler">
 <div class="telemetry-heading"><div><span class="telemetry-eyebrow">INFERENCE PROFILER</span><h2>LLM 推理链路性能剖析</h2></div><span class="engine-status" :class="{enabled:(latencyProfile?.sampleCount||0)>0}"><i></i>{{latencyProfile?.sampleCount?`今日 ${number(latencyProfile.sampleCount)} 次已完成样本`:'暂无已完成样本'}}</span></div>
 <div class="telemetry-metrics profiler-grid">
  <div><span>端到端 P50 / P95</span><strong>{{latencyProfile?.p50DurationMs==null?'暂无样本':`${number(latencyProfile.p50DurationMs)} / ${number(latencyProfile.p95DurationMs)}`}} <small v-if="latencyProfile?.p50DurationMs!=null">ms</small></strong></div>
  <div><span>首字延迟 TTFT (P50 / P95)</span><strong>{{latencyProfile?.p50TtftMs==null?'暂无样本':`${number(latencyProfile.p50TtftMs)} / ${number(latencyProfile.p95TtftMs)}`}} <small v-if="latencyProfile?.p50TtftMs!=null">ms</small></strong></div>
  <div><span>逐 Token 耗时 TPOT 均值</span><strong>{{metricMs(latencyProfile?.avgTpotMs,1)}} <small v-if="latencyProfile?.avgTpotMs!=null">ms/tok</small></strong></div>
  <div><span>64M 路由跳平均耗时</span><strong>{{metricMs(latencyProfile?.avgRouterLatencyMs,1)}} <small v-if="latencyProfile?.avgRouterLatencyMs!=null">ms</small></strong></div>
 </div>
 <p class="muted telemetry-footnote">流式首字即记 TTFT，仅在已知输出 Token 数 > 1 时计算 TPOT；非流式或未知用量绝不估算伪造。跨端通过 <code>X-Request-Id</code> 关联。</p>
</section>
<section class="panel"><h2>最近调用</h2><p v-if="!events.length">今日暂无记录。</p><div class="event-table"><table v-if="events.length"><thead><tr><th>状态</th><th>模型</th><th>输入 / 输出 Token</th><th>耗时与拆解</th><th>调用编号</th></tr></thead><tbody><tr v-for="item in events" :key="item.traceId"><td>{{labels[item.status]||item.status}}</td><td>{{item.provider}} / {{item.model}}</td><td>{{number(item.inputTokens)}} / {{number(item.outputTokens)}}</td><td>{{number(item.durationMs)}} ms<small v-if="item.ttftMs!=null||item.tpotMs!=null||item.routerLatencyMs!=null">{{[item.ttftMs!=null?`TTFT ${number(item.ttftMs)}ms`:'',item.tpotMs!=null?`TPOT ${Number(item.tpotMs).toFixed(1)}ms/tok`:'',item.routerLatencyMs!=null?`路由 ${Number(item.routerLatencyMs).toFixed(1)}ms`:''].filter(Boolean).join(' · ')}}</small></td><td><code>{{item.traceId}}</code><small v-if="item.requestId">请求 {{item.requestId}}</small></td></tr></tbody></table></div></section>
</template>
<RouterSimulator :refresh-version="refreshVersion" />
<DualGraphConsole />
<section class="panel trace-panel" data-testid="trace-waterfall">
 <GovernanceAnalytics :legacy-traces="traces" :refresh-version="refreshVersion" @results="applyQueryResults" />
 <div class="telemetry-heading"><div><span class="telemetry-eyebrow">TASK TRACE REPLAY</span><h2>单任务执行轨迹回放（Trace Waterfall）</h2></div><span class="engine-status">{{number(visibleTraces.length)}} 条轨迹</span></div>
 <p class="muted">按相对时间回放执行步骤，仅展示运行元数据。最近保留 200 条任务。</p>
 <div class="trace-filters" role="group" aria-label="执行轨迹筛选"><button :class="{secondary:traceFilter!=='all'}" :aria-pressed="traceFilter==='all'" @click="filterTraces('all')">全部任务</button><button :class="{secondary:traceFilter!=='abnormal'}" :aria-pressed="traceFilter==='abnormal'" @click="filterTraces('abnormal')">仅看异常（失败/未知）</button></div>
 <p v-if="!tracesAvailable&&!queryTraces?.length" class="muted telemetry-empty">{{loading?'正在读取执行轨迹…':'执行轨迹暂不可用，其他运行状态仍可正常查看。'}}</p>
 <p v-else-if="!visibleTraces.length" class="muted telemetry-empty">{{traceFilter==='abnormal'?'暂无失败、取消或结果未知的任务。':'暂无已完成的任务轨迹。'}}</p>
 <div v-else class="trace-list">
  <article v-for="item in visibleTraces" :key="item.traceId" class="trace-item">
   <button class="trace-row" data-testid="trace-row" :aria-expanded="expandedTrace===item.traceId" @click="openTrace(item)"><span class="trace-status" :class="{abnormal:abnormalTrace(item)}">{{labels[item.status]||'结果未知'}}</span><span class="trace-model">{{item.model||'未知模型'}}<small>{{item.provider||'未知供应商'}}</small></span><span class="trace-summary">{{number(item.durationMs)}} ms <small>{{item.spans?.length||0}} 个步骤</small></span><code>{{item.traceId}}</code><span aria-hidden="true">{{expandedTrace===item.traceId?'−':'＋'}}</span></button>
   <div v-if="expandedTrace===item.traceId&&traceDetail" class="trace-detail" data-testid="trace-detail">
    <p v-if="traceLoading" class="muted" role="status">正在更新轨迹详情…</p>
    <p v-if="hasParallel(traceDetail)" class="parallel-notice"><span class="parallel-badge" data-testid="dag-parallel-badge">并行执行</span> DAG 节点时间区间存在重叠，横条按真实 offsetMs 对齐。</p>
    <div class="waterfall-axis" aria-hidden="true"><span>0 ms</span><span>{{number(traceDuration(traceDetail))}} ms</span></div>
    <div v-for="span in traceDetail.spans||[]" :key="span.spanId" class="waterfall-span" data-testid="waterfall-span" :data-kind="span.kind">
     <div class="span-heading"><span>{{spanLabels[span.kind]||'步骤'}} · {{span.name}} <span v-if="isParallelSpan(span,traceDetail)" class="parallel-badge" data-testid="parallel-span-badge">并行执行</span></span><small>{{number(span.durationMs)}} ms · {{labels[span.status]||span.status}}</small></div>
     <div class="waterfall-track" :aria-label="`${spanLabels[span.kind]||'步骤'}，偏移 ${finiteMs(span.offsetMs)} 毫秒，持续 ${finiteMs(span.durationMs)} 毫秒`"><span class="waterfall-bar" :class="`span-${span.kind}`" :style="spanStyle(span,traceDetail)"></span></div>
     <PiiGuardBadge v-if="span.kind==='pii_guard'" :summary="span.meta"/>
     <div class="span-meta"><span v-for="[key,value] in metadataChips(span.meta)" :key="key" class="metadata-chip">{{key}}: {{value}}</span></div>
    </div>
    <p v-if="!traceDetail.spans?.length" class="muted">此任务没有记录执行步骤。</p>
    <div class="trace-export"><button v-if="abnormalTrace(traceDetail)" :disabled="exporting||traceLoading" @click="exportTrace">{{exporting?'正在导出…':'导出失败评测样例 (JSON)'}}</button><span v-if="traceDetail.failureCategory" class="muted">异常分类：{{traceDetail.failureCategory}}</span></div>
    <p v-if="traceError" role="alert" class="error">{{traceError}}</p>
    <div v-if="exportPreview" class="export-preview" data-testid="trace-export-preview"><p role="status">评测样例已导出（JSON），已脱敏。下载内容预览：</p><pre>{{exportPreview}}</pre></div>
   </div>
  </article>
 </div>
</section>
<section class="panel router-telemetry" data-testid="router-telemetry">
 <div class="telemetry-heading"><div><span class="telemetry-eyebrow">ROUTING INTELLIGENCE</span><h2>64M 智能路由引擎遥测</h2></div><span class="engine-status" :class="{enabled:routerCapability?.enabled===true}"><i></i>{{routerStateLabel}}</span></div>
 <p v-if="typeof multimodalEnabled==='boolean'" class="muted" data-testid="router-multimodal-status">多模态路由：{{multimodalEnabled?'已启用':'未启用'}}</p>
 <template v-if="routerStatus">
  <div class="telemetry-circuit"><span class="circuit-dot" :class="{cooling:routerStatus.circuitOpen}"></span>熔断器：{{routerStatus.circuitOpen?'熔断冷却中':'健康'}}<span class="muted">{{routerStatus.circuitOpen?'已自动回退，冷却后恢复探测':'异常请求自动安全回退'}}</span><span v-if="escalationFeedbackCount!==null" class="engine-status" data-testid="router-escalation-count">升档反馈 {{number(escalationFeedbackCount)}}</span></div>
  <div class="telemetry-metrics"><div><span>总路由决策数</span><strong>{{number(routerStatus.totalDecisions)}}</strong></div><div><span>实际命中数</span><strong>{{number(routerStatus.appliedCount)}}</strong></div><div><span>安全回退数</span><strong>{{number(routerStatus.fallbackCount)}}</strong></div><div><span>平均耗时</span><strong>{{routerStatus.avgLatencyMs==null?'未知':Number(routerStatus.avgLatencyMs).toFixed(1)}} <small>ms</small></strong></div></div>
  <div class="telemetry-distribution"><h3>档位命中分布</h3><div v-for="tier in routerTiers" :key="tier.key" class="telemetry-tier" :data-tier="tier.key"><div><span>{{tier.name}} <small>{{tier.key}}</small></span><span>{{number(tierCount(tier.key))}} <small>· {{tierPercent(tier.key).toFixed(1)}}%</small></span></div><div class="telemetry-track"><span :style="{width:tierPercent(tier.key)+'%'}"></span></div></div></div>
  <p class="muted telemetry-footnote">引擎累计观测{{routerStatus.shadowObservedCount?` · 影子观测 ${number(routerStatus.shadowObservedCount)} 次`:''}} · {{routerCanaryActive?`金丝雀灰度生效中（白名单 ${number(routerStatus.canaryUserCount??1)} 个账号，其余账号保持影子观测）。`:routerStatus.shadowOnly?'影子模式仅观测，不改变实际执行模型。':'实际费用以供应商账单为准。'}}</p>
 </template>
 <p v-else class="muted telemetry-empty">{{loading?'正在读取引擎状态…':routerCapability?.enabled===true?'路由遥测暂不可用，对话仍可正常使用。':'智能路由默认关闭，当前对话继续使用所选模型。'}}</p>
</section>
<section class="panel flywheel-panel" data-testid="flywheel-insights" :aria-busy="loading||flywheelExporting">
 <div class="telemetry-heading"><div><span class="telemetry-eyebrow">FEEDBACK FLYWHEEL</span><h2>在线反馈与路由进化飞轮</h2></div><span class="engine-status">当前账号 · 脱敏统计</span></div>
 <p class="muted">从“换强模型重答”反馈识别升档热点，为路由增量校准提供依据。</p>
 <template v-if="flywheelAvailable">
  <div class="telemetry-metrics flywheel-metrics">
   <div><span>累计升档反馈</span><strong data-testid="flywheel-feedback-count">{{number(flywheelStats.totalEscalationFeedback)}}</strong><small>当前保留记录 · 最多 {{number(feedbackRetention)}} 条</small></div>
   <div><span>失败轨迹</span><strong>{{number(feedbackCount(flywheelStats.failedTraceCount))}}</strong><small>仅含脱敏运行摘要</small></div>
   <div><span>关联升档轨迹</span><strong>{{number(feedbackCount(flywheelStats.escalatedTraceCount))}}</strong><small>关联已记录的升档反馈</small></div>
  </div>
  <div class="flywheel-distributions">
   <div><h3>主要升档路径</h3><ol v-if="flywheelHotspots.length" class="flywheel-paths" data-testid="flywheel-hotspots"><li v-for="item in flywheelHotspots" :key="`${item.intent}:${item.originalTier}:${item.requestedTier}`"><div><span class="flywheel-path"><code>{{item.originalTier}}</code><span aria-hidden="true"> → </span><code>{{item.requestedTier}}</code></span><small>{{intentLabels[item.intent]}}</small></div><span class="flywheel-frequency">{{number(item.count)}} 次</span></li></ol><p v-else class="muted telemetry-empty">暂无升档反馈，后续反馈会在此汇总。</p></div>
   <div><h3>热点意图分布</h3><ul v-if="flywheelIntents.length" class="flywheel-intents" data-testid="flywheel-intents"><li v-for="item in flywheelIntents" :key="item.intent"><span>{{intentLabels[item.intent]}}</span><strong>{{number(item.count)}} <small>次</small></strong></li></ul><p v-else class="muted telemetry-empty">暂无热点意图。</p></div>
  </div>
 </template>
 <p v-else class="muted telemetry-empty">{{loading?'正在读取反馈飞轮统计…':'当前服务尚未提供反馈飞轮统计。'}}</p>
 <div class="flywheel-export"><button :disabled="loading||flywheelExporting||!flywheelAvailable" @click="exportFlywheel">{{flywheelExporting?'正在导出…':'导出脱敏飞轮包（JSON）'}}</button><span v-if="flywheelSaved" role="status">{{flywheelSaved}}</span></div>
 <p v-if="flywheelError" role="alert" class="error">{{flywheelError}}</p>
 <p class="muted telemetry-footnote">包内仅含反馈档位、意图与脱敏轨迹摘要，不包含对话内容、提示词或密钥。候选路由通过离线回归门禁后才可晋级。</p>
</section>
<section class="panel memo"><h2>主对话参考便签</h2><p class="muted">由你明确保存、修改或清空；跨主对话使用。它不会授予工具权限，也不会自动替你执行任务。</p><textarea aria-label="主对话参考便签" v-model="memo" maxlength="4000" rows="6" placeholder="例如：回复使用中文；项目使用 Java 21；交付时列出实际执行的验证。"></textarea><div class="row"><button :disabled="saving||loading" @click="save()">{{saving?'保存中…':'保存便签'}}</button><button class="secondary" :disabled="saving||loading" @click="save('')">清空便签</button><span role="status">{{saved}}</span></div></section>
<section v-if="health" class="panel"><h2>管理员网关状态</h2><p class="muted">以下只证明网关与部署配置状态，不代表模型、工具或全部依赖健康。</p><pre data-testid="gateway-health">{{JSON.stringify(health,null,2)}}</pre></section>
<EvalStudioCard v-if="auth.user?.id" :key="auth.user.id" id="eval-studio" />
<AutonomousJobsCard v-if="auth.user?.id" />
</WorkspaceLayout></template>
<style scoped>
.metrics-grid{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:16px;margin:20px 0}.panel{min-width:0;margin-bottom:20px;padding:24px;border:1px solid var(--yb-border);border-radius:16px;background:var(--yb-bg-surface);box-shadow:0 2px 8px #0f172a03}.panel h2{font-size:17px;margin:0 0 12px;color:var(--yb-ink);letter-spacing:-.025em}.panel strong{font-size:23px;font-variant-numeric:tabular-nums;color:var(--yb-ink)}.panel p{line-height:1.7;margin:10px 0}.row{display:flex;gap:12px;align-items:center;flex-wrap:wrap}.muted,small{color:var(--yb-ink-muted);font-size:13px}small{display:block;margin-top:5px}.notice{background:#fff4da;padding:16px;border-radius:12px;margin-bottom:16px}.error{color:#a92e2e}.event-table{overflow-x:auto}table{border-collapse:collapse;width:100%;font-size:13px;font-variant-numeric:tabular-nums}td,th{text-align:left;padding:12px;border-bottom:1px solid var(--yb-border);vertical-align:top}th{background:var(--yb-bg-subtle);color:var(--yb-ink-secondary);font-weight:600}tbody tr:hover{background:var(--yb-bg-canvas)}code{font-size:11px;font-family:var(--yb-font-mono)}textarea{width:100%;margin:12px 0;box-sizing:border-box;padding:13px 15px;border:1px solid var(--yb-border-strong);border-radius:12px;color:var(--yb-ink);background:var(--yb-bg-surface);transition:border-color var(--yb-motion),box-shadow var(--yb-motion);resize:vertical}textarea:focus{outline:none;border-color:var(--yb-accent);box-shadow:0 0 0 3px var(--yb-accent-ring)}button{border:1px solid transparent;border-radius:8px;background:var(--yb-accent);color:white;padding:10px 15px;cursor:pointer;transition:background var(--yb-motion),box-shadow var(--yb-motion)}button:hover:not(:disabled){background:var(--yb-accent-hover)}button.secondary{background:var(--yb-bg-surface);color:var(--yb-ink-secondary);border-color:var(--yb-border)}button.secondary:hover:not(:disabled){background:var(--yb-bg-hover)}button:focus-visible{outline:3px solid var(--yb-accent-ring);outline-offset:2px}button:disabled{opacity:.55;cursor:default}pre{white-space:pre-wrap;overflow-wrap:anywhere;font-size:12px}
.telemetry-heading{display:flex;justify-content:space-between;align-items:center;gap:12px;flex-wrap:wrap}.telemetry-eyebrow{display:block;color:var(--yb-accent);font-size:10px;font-weight:650;letter-spacing:.12em;margin-bottom:8px}.telemetry-heading h2{margin-bottom:0}.engine-status{display:inline-flex;align-items:center;gap:7px;border:1px solid var(--yb-border);border-radius:999px;padding:6px 10px;font-size:12px;color:var(--yb-ink-muted);background:var(--yb-bg-subtle)}.engine-status i,.circuit-dot{height:6px;width:6px;display:inline-block;border-radius:50%;background:#94a3b8}.engine-status.enabled{background:var(--yb-accent-soft);border-color:var(--yb-router-flash-border);color:var(--yb-accent)}.engine-status.enabled i{background:var(--yb-accent)}.telemetry-circuit{display:flex;gap:8px;align-items:center;flex-wrap:wrap;font-size:12px;margin:20px 0;color:var(--yb-ink-secondary)}.telemetry-circuit .muted{font-size:12px}.circuit-dot{background:#10b981}.circuit-dot.cooling{background:#94a3b8}.telemetry-metrics{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:12px}.profiler-grid{margin-top:16px}.telemetry-metrics>div{border:1px solid var(--yb-border);border-radius:12px;padding:16px;background:var(--yb-bg-canvas);min-width:0}.telemetry-metrics>div>span{display:block;color:var(--yb-ink-muted);font-size:12px;margin-bottom:10px}.telemetry-metrics strong{font-size:24px;overflow-wrap:anywhere}.telemetry-metrics small{display:inline;font-size:12px;font-weight:400}.telemetry-distribution{margin-top:24px}.telemetry-distribution h3{font-size:13px;color:var(--yb-ink);margin:0 0 14px}.telemetry-tier+.telemetry-tier{margin-top:14px}.telemetry-tier>div:first-child{display:flex;justify-content:space-between;gap:12px;font-size:12px;font-variant-numeric:tabular-nums;color:var(--yb-ink-secondary)}.telemetry-tier small{display:inline;font-size:11px;margin-left:4px}.telemetry-track{height:6px;border-radius:999px;background:var(--yb-bg-subtle);margin-top:7px;overflow:hidden}.telemetry-track>span{display:block;height:100%;border-radius:inherit;background:var(--yb-accent)}.telemetry-tier[data-tier="local"] .telemetry-track>span{background:#10b981}.telemetry-tier[data-tier="pro"] .telemetry-track>span{background:#8b5cf6}.telemetry-tier[data-tier="abstain"] .telemetry-track>span{background:#94a3b8}.panel .telemetry-footnote{margin:20px 0 0;font-size:12px}.panel .telemetry-empty{margin:18px 0 0;padding:16px;border-radius:12px;background:var(--yb-bg-canvas)}
@media(max-width:800px){.metrics-grid{grid-template-columns:1fr}.telemetry-metrics{grid-template-columns:repeat(2,minmax(0,1fr))}.panel{padding:18px}}@media(max-width:420px){.telemetry-metrics{gap:8px}.telemetry-metrics>div{padding:12px}.telemetry-metrics strong{font-size:21px}.telemetry-tier small{font-size:10px}.telemetry-tier>div:first-child{font-size:11px}}
.trace-panel{overflow-wrap:anywhere}.trace-filters,.trace-export{display:flex;gap:10px;align-items:center;flex-wrap:wrap;margin:18px 0}.trace-filters button{border-radius:999px;font-size:12px}.trace-list{display:grid;gap:10px}.trace-item{min-width:0;border:1px solid var(--yb-border);border-radius:12px;overflow:hidden}.trace-row{width:100%;display:grid;grid-template-columns:auto minmax(0,1fr) auto minmax(0,1fr) auto;gap:14px;align-items:center;text-align:left;border-radius:0;background:var(--yb-bg-canvas);color:var(--yb-ink);padding:14px}.trace-row:hover:not(:disabled){background:var(--yb-bg-hover)}.trace-row>*{min-width:0}.trace-row code{overflow-wrap:anywhere;color:var(--yb-ink-muted)}.trace-model{font-size:13px}.trace-summary{font-size:12px;font-variant-numeric:tabular-nums}.trace-status{border-radius:999px;padding:5px 8px;font-size:11px;background:#ecfdf5;color:#047857}.trace-status.abnormal{background:#fff4da;color:#92400e}.trace-detail{padding:18px;border-top:1px solid var(--yb-border)}.waterfall-axis{display:flex;justify-content:space-between;font-size:11px;color:var(--yb-ink-muted);font-variant-numeric:tabular-nums;margin-bottom:18px}.waterfall-span+.waterfall-span{margin-top:18px}.span-heading{display:flex;justify-content:space-between;gap:8px;flex-wrap:wrap;font-size:12px}.span-heading small{margin-top:0;font-size:11px}.waterfall-track{position:relative;height:12px;border-radius:4px;background:repeating-linear-gradient(to right,var(--yb-bg-subtle) 0,var(--yb-bg-subtle) calc(25% - 1px),var(--yb-border) calc(25% - 1px),var(--yb-border) 25%);overflow:hidden;margin:8px 0}.waterfall-bar{position:absolute;top:0;height:100%;border-radius:3px;background:var(--yb-accent);min-width:1px}.span-router{background:#8b5cf6}.span-rag{background:#0d9488}.span-memory{background:#0891b2}.span-tool{background:#d97706}.span-pii_guard{background:#44977c}.span-verify{background:#64748b}.span-meta{display:flex;gap:5px;flex-wrap:wrap}.metadata-chip{max-width:100%;box-sizing:border-box;padding:3px 6px;border-radius:5px;background:var(--yb-bg-subtle);font-size:10px;color:var(--yb-ink-secondary);overflow-wrap:anywhere}.export-preview{min-width:0;padding:12px;background:var(--yb-bg-canvas);border:1px solid var(--yb-border);border-radius:8px}.export-preview p{font-size:12px}.export-preview pre{max-height:300px;overflow:auto;margin:0}.trace-export button{max-width:100%}
@media(max-width:600px){.trace-row{grid-template-columns:auto minmax(0,1fr) auto;gap:10px}.trace-row code{grid-column:1 / 3;grid-row:2}.trace-row>span:last-child{grid-column:3;grid-row:2;justify-self:end}.trace-detail{padding:12px}.trace-filters{gap:6px}.trace-filters button{padding:9px 11px}.span-heading{font-size:11px}.trace-panel h2{line-height:1.5}}
.flywheel-panel{overflow-wrap:anywhere}.flywheel-metrics{grid-template-columns:repeat(3,minmax(0,1fr));margin-top:18px}.flywheel-metrics small{display:block;line-height:1.6;margin-top:8px}.flywheel-distributions{display:grid;grid-template-columns:minmax(0,1.35fr) minmax(0,1fr);gap:24px;margin-top:24px}.flywheel-distributions>div{min-width:0}.flywheel-distributions h3{font-size:13px;color:var(--yb-ink);margin:0 0 12px}.flywheel-paths,.flywheel-intents{list-style:none;padding:0;margin:0}.flywheel-paths li,.flywheel-intents li{display:flex;justify-content:space-between;align-items:center;gap:12px;padding:12px 0;border-bottom:1px solid var(--yb-border)}.flywheel-paths li>div{min-width:0}.flywheel-path{display:flex;align-items:center;flex-wrap:wrap;gap:5px;color:var(--yb-ink-secondary)}.flywheel-path code{font-size:12px;overflow-wrap:anywhere}.flywheel-frequency{flex-shrink:0;color:var(--yb-accent);font-size:12px;font-variant-numeric:tabular-nums}.flywheel-intents li>span{font-size:13px;color:var(--yb-ink-secondary)}.flywheel-intents strong{font-size:15px;flex-shrink:0}.flywheel-intents small{display:inline;font-size:11px}.flywheel-export{display:flex;gap:12px;align-items:center;flex-wrap:wrap;margin-top:24px}.flywheel-export button{max-width:100%}.flywheel-export>span{font-size:12px;color:var(--yb-ink-muted)}
@media(max-width:600px){.flywheel-metrics{grid-template-columns:1fr}.flywheel-metrics>div{padding:14px}.flywheel-distributions{grid-template-columns:1fr;gap:20px}.flywheel-panel h2{line-height:1.5}.flywheel-path code{font-size:11px}.flywheel-export button{width:100%;font-size:13px}}
.parallel-badge{display:inline-flex;align-items:center;padding:3px 7px;border:1px solid #a8d8d0;border-radius:999px;background:#edf9f5;color:#19705d;font-size:10px;font-weight:600;vertical-align:middle}.trace-detail .parallel-notice{font-size:11px;line-height:1.8;color:var(--yb-ink-muted);margin:0 0 14px}.span-vision{background:#8b5cf6}.span-visual_check{background:#0284c7}
</style>
