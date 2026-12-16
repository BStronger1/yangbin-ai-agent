<script setup>
import {ref,watch,nextTick,onBeforeUnmount} from 'vue'
import WorkspaceLayout from '../components/WorkspaceLayout.vue'
import VoiceControlBar from '../components/VoiceControlBar.vue'
import {api,errorMessage} from '../workspace-api'
import {auth} from '../auth'
const documents=ref([]),selected=ref(null),file=ref(null),fileInput=ref(null),error=ref(''),busy=ref(false),searching=ref(false),query=ref(''),results=ref(null),elapsed=ref(0),evaluation=ref(null),evaluating=ref(false)
const retrievalMode=ref('hybrid_rrf_rerank'),modality=ref('all'),previewPanel=ref(null)
const assetDialog=ref(null),assetClose=ref(null),assetPreview=ref(null),assetLoading=ref(false),assetError=ref('')
let poll,epoch=0,detailEpoch=0,listEpoch=0,searchEpoch=0,assetEpoch=0,assetRequest,assetOpener
const current=t=>t===epoch&&!!auth.user?.id
function stopPoll(){clearInterval(poll);poll=undefined}
async function refresh(){if(!auth.user?.id)return;const t=epoch,request=++listEpoch;try{const {data}=await api.get('/ai/knowledge');if(current(t)&&request===listEpoch)documents.value=data}catch(e){if(current(t)&&request===listEpoch)error.value=errorMessage(e)}}
async function open(d){if(!d?.id||!auth.user?.id)return false;const t=epoch,request=++detailEpoch;error.value='';try{const {data}=await api.get('/ai/knowledge/'+encodeURIComponent(d.id));if(current(t)&&request===detailEpoch){selected.value=data;return true}}catch(e){if(current(t)&&request===detailEpoch)error.value=errorMessage(e)}return false}
function sourceDocument(item){
 if(item.documentId)return documents.value.find(doc=>doc.id===item.documentId)
 const matches=documents.value.filter(doc=>doc.filename===item.source)
 return matches.length===1?matches[0]:null
}
async function locateSource(item){
 const doc=sourceDocument(item)
 if(doc&&await open(doc)){await nextTick();previewPanel.value?.focus({preventScroll:true});previewPanel.value?.scrollIntoView({block:'start',behavior:'auto'})}
}
const modeLabel=mode=>({hybrid_rrf_rerank:'混合检索 + 重排',hybrid_rrf:'混合检索 RRF',bm25_only:'关键词检索',dense_only:'向量检索'}[String(mode||'dense_only').toLowerCase()]||'向量检索')
const scoreLabel=value=>value!=null&&Number.isFinite(Number(value))?Number(value).toFixed(3):'—'
const modalityLabel=value=>({text:'正文',table:'表格',figure:'图表',ocr_page:'扫描页'}[value]||'正文')
function clearAssetPreview(restoreFocus=true){
 assetEpoch++;assetRequest?.abort();assetRequest=undefined
 if(assetPreview.value?.url)URL.revokeObjectURL(assetPreview.value.url)
 assetPreview.value=null;assetLoading.value=false;assetError.value=''
 const opener=assetOpener;assetOpener=undefined
 if(restoreFocus&&opener?.isConnected)opener.focus({preventScroll:true})
}
function closeAssetPreview(){if(assetDialog.value?.open)assetDialog.value.close()}
async function openAssetPreview(item,event){
 if(!item.documentId||!item.previewAssetId||!auth.user?.id)return
 clearAssetPreview(false);assetOpener=event.currentTarget
 const t=epoch,request=++assetEpoch,controller=new AbortController();assetRequest=controller
 assetPreview.value={title:item.caption||item.source,pageNo:item.pageNo,url:''};assetLoading.value=true
 await nextTick();assetDialog.value?.showModal();assetClose.value?.focus()
 try{
  const {data}=await api.get('/ai/knowledge/'+encodeURIComponent(item.documentId)+'/assets/'+encodeURIComponent(item.previewAssetId),{responseType:'blob',signal:controller.signal})
  if(!current(t)||request!==assetEpoch)return
  if(!['image/png','image/jpeg'].includes(data.type))throw new Error('预览资源格式不受支持')
  assetPreview.value={...assetPreview.value,url:URL.createObjectURL(data)}
 }catch(e){if(current(t)&&request===assetEpoch&&!controller.signal.aborted)assetError.value=e.response?.status===403||e.response?.status===404?'预览不存在或当前账号无权访问。':'无法加载预览，请关闭后重试。'}
 finally{if(request===assetEpoch)assetLoading.value=false}
}
async function upload(){
 if(busy.value||!file.value||!auth.user?.id)return
 if(file.value.size>1024*1024){error.value='文件不能超过 1 MB，请缩小文件后重试。';return}
 const t=epoch,request=++detailEpoch,data=new FormData();data.append('file',file.value)
 busy.value=true;error.value='';stopPoll();poll=setInterval(()=>{if(current(t))refresh()},2000)
 try{const response=await api.post('/ai/knowledge',data);if(!current(t))return;if(request===detailEpoch)selected.value=response.data;file.value=null;if(fileInput.value)fileInput.value.value='';await refresh()}
 catch(e){if(current(t))error.value=errorMessage(e)}finally{if(t===epoch){busy.value=false;stopPoll()}}
}
async function remove(){
 const targetId=selected.value?.id;if(busy.value||!targetId||!auth.user?.id||!confirm('删除此文档及其检索索引？'))return
 const t=epoch,request=++detailEpoch;busy.value=true;error.value=''
 try{await api.delete('/ai/knowledge/'+encodeURIComponent(targetId));if(!current(t))return;if(request===detailEpoch&&selected.value?.id===targetId)selected.value=null;results.value=null;searchEpoch++;searching.value=false;await refresh()}
 catch(e){if(current(t))error.value=errorMessage(e)}finally{if(t===epoch)busy.value=false}
}
async function reindex(){
 const targetId=selected.value?.id;if(busy.value||!targetId||!auth.user?.id)return
 const t=epoch,request=++detailEpoch;busy.value=true;error.value=''
 try{const {data}=await api.post('/ai/knowledge/'+encodeURIComponent(targetId)+'/reindex');if(!current(t))return;if(request===detailEpoch&&selected.value?.id===targetId)selected.value=data;await refresh()}
 catch(e){if(current(t))error.value=errorMessage(e)}finally{if(t===epoch)busy.value=false}
}
async function search(){
 if(searching.value||!query.value.trim()||!auth.user?.id)return
 const t=epoch,request=++searchEpoch,needle=query.value.trim(),mode=retrievalMode.value,filter=modality.value,start=performance.now();searching.value=true;error.value=''
 try{const {data}=await api.get('/ai/rag/search',{params:{query:needle,mode,modality:filter}});if(current(t)&&request===searchEpoch&&needle===query.value.trim()&&mode===retrievalMode.value&&filter===modality.value){results.value=data;elapsed.value=Math.round(performance.now()-start)}}
 catch(e){if(current(t)&&request===searchEpoch)error.value=errorMessage(e)}finally{if(t===epoch&&request===searchEpoch)searching.value=false}
}
async function evaluate(){if(evaluating.value||!auth.user?.id)return;const t=epoch;evaluating.value=true;error.value='';try{const {data}=await api.post('/ai/knowledge/evaluate');if(current(t))evaluation.value=data}catch(e){if(current(t))error.value=errorMessage(e)}finally{if(t===epoch)evaluating.value=false}}
watch(()=>auth.user?.id,()=>{epoch++;detailEpoch++;listEpoch++;searchEpoch++;stopPoll();closeAssetPreview();clearAssetPreview(false);documents.value=[];selected.value=null;file.value=null;if(fileInput.value)fileInput.value.value='';error.value='';busy.value=searching.value=evaluating.value=false;query.value='';modality.value='all';results.value=evaluation.value=null;elapsed.value=0;if(auth.user?.id)refresh()},{immediate:true,flush:'sync'})
watch([retrievalMode,modality],()=>{searchEpoch++;searching.value=false;results.value=null;elapsed.value=0})
onBeforeUnmount(()=>{epoch++;stopPoll();clearAssetPreview(false)})
const state=s=>({READY:'已索引',INDEXING:'索引中',FAILED:'失败'}[s]||s)
</script>
<template>
 <WorkspaceLayout class="knowledge-page" title="知识库" description="管理参考资料，查看检索依据，让每一次回答有据可查。">
  <div v-if="error" class="error" role="alert">{{error}}</div>
  <div class="workspace-grid">
   <aside>
    <section class="panel">
     <h2>添加文档</h2><p class="muted">支持 UTF-8 Markdown / TXT、PDF、PNG / JPG 图片。启用解析服务后可识别扫描页、表格和图表；图片也可使用 OCR 服务。单文件不超过 1 MB，文本不超过 60000 字符。</p>
     <label>选择文件<input ref="fileInput" type="file" accept=".md,.txt,.srt,.vtt,.lrc,.pdf,.png,.jpg,.jpeg" @change="file=$event.target.files[0]" :disabled="busy"></label>
     <button @click="upload" :disabled="busy||!file">{{busy?'正在处理…':'上传并建立索引'}}</button>
    </section>
    <section class="panel">
     <div class="row"><h2>文档 · {{documents.length}}</h2><button class="secondary" @click="refresh().catch(e=>error=errorMessage(e))">刷新</button></div>
     <button v-for="doc in documents" :key="doc.id" class="item" :class="{active:selected?.id===doc.id}" @click="open(doc)">{{doc.filename}}<span>{{doc.builtin?'内置':'上传'}} · {{state(doc.state)}} · {{doc.chunks}} 个片段</span></button>
     <p v-if="!documents.length" class="muted">暂无文档或正在加载</p>
    </section>
   </aside>
   <div>
    <section class="panel">
     <div class="row retrieval-heading"><h2>检索测试</h2><span class="badge retrieval-mode" data-testid="retrieval-mode">{{modeLabel(results?.length?(results[0].retrievalMode || 'dense_only'):retrievalMode)}}</span></div>
     <VoiceControlBar :sample-text="results?.[0]?.content || ''" @transcript="query = $event" />
     <form @submit.prevent="search">
      <label>检索方式<select v-model="retrievalMode" data-testid="retrieval-mode-select"><option value="hybrid_rrf_rerank">混合+重排</option><option value="hybrid_rrf">混合 RRF</option><option value="dense_only">仅向量</option></select></label>
      <label>资料模态<select v-model="modality" data-testid="modality-select"><option value="all">全部模态</option><option value="text">正文</option><option value="table">表格</option><option value="figure">图表</option><option value="ocr_page">扫描页</option></select></label>
      <label>输入一个问题<input v-model="query" required maxlength="4000" placeholder="例如：64M 路由器 2-Pass LCP 的 P50 延迟是多少？"></label>
      <button :disabled="searching||!query.trim()">{{searching?'检索中…':'检索知识库'}}</button>
     </form>
     <template v-if="results!==null">
      <p class="muted" style="margin-top:16px">返回 {{results.length}} 条 · {{elapsed}} ms</p>
      <p v-if="!results.length" class="notice">未找到相关资料。可以补充文档或换一种问法。</p>
      <article v-for="(item,i) in results" :key="i" class="result">
       <h3>[资料{{i+1}}] {{item.source}}</h3><div class="result-badges"><span class="badge">相似度 {{scoreLabel(item.score)}}</span><span class="badge" data-testid="result-modality">{{modalityLabel(item.modality)}}</span><span v-if="Number(item.pageNo)>0" class="badge" data-testid="result-page">第 {{item.pageNo}} 页</span><span v-if="/^\[\d{2}:\d{2}-\d{2}:\d{2}\]$/.test(item.caption || '')" class="badge" data-testid="result-timestamp">{{item.caption}}</span></div>
       <p v-if="item.sectionHeading" class="section-heading" data-testid="result-section">章节：{{item.sectionHeading}}</p>
       <div v-if="item.bm25Score!=null || item.denseScore!=null" class="channel-scores" data-testid="result-scores" aria-label="检索通道得分"><span>BM25 {{scoreLabel(item.bm25Score)}}</span><span>向量 {{scoreLabel(item.denseScore)}}</span><span>综合 {{scoreLabel(item.score)}}</span></div>
       <p>{{item.content}}</p>
       <p v-if="item.caption" class="section-heading" data-testid="result-caption">{{item.caption}}</p>
       <button type="button" class="secondary source-jump" data-testid="source-jump" :disabled="!sourceDocument(item)" :title="sourceDocument(item)?'打开来源文档':'来源文档不可用或无法唯一定位'" @click="locateSource(item)">定位原文</button>
       <button v-if="item.previewAssetId&&item.documentId" type="button" class="secondary asset-preview-button" data-testid="asset-preview-button" @click="openAssetPreview(item,$event)">查看原图/页预览</button>
      </article>
     </template>
    </section>
    <section v-if="selected" ref="previewPanel" class="panel source-preview" tabindex="-1" aria-label="文档原文预览" data-testid="source-preview">
     <div class="row"><h2>{{selected.filename}}</h2><span class="badge" :class="{failed:selected.state==='FAILED'}">{{state(selected.state)}}</span></div>
     <p v-if="selected.error" class="error">{{selected.error}}</p><pre>{{selected.text}}</pre>
     <div v-if="!selected.builtin" class="row" style="margin-top:16px"><button class="secondary" :disabled="busy" @click="reindex">重新索引</button><button class="danger" :disabled="busy" @click="remove">删除文档</button></div>
    </section>
    <section class="panel">
     <h2>检索基准测试</h2><p class="muted">用固定 6 道问题检查内置文档是否进入前 3 条结果。仅测文件命中，不代表答案正确率；不调用聊天模型。</p>
     <button class="secondary" :disabled="evaluating" @click="evaluate" style="margin-top:14px">{{evaluating?'评测中…':'运行 6 题测试'}}</button>
     <template v-if="evaluation"><p class="stat" style="margin-top:16px">{{Math.round(evaluation.hitAt3*100)}}% <span class="muted">Hit@3</span></p><article v-for="row in evaluation.cases" :key="row.query" class="result"><h3>{{row.hit?'命中':'未命中'}} · {{row.query}}</h3><p class="muted">预期：{{row.expected}} · {{row.durationMs}} ms<br>返回：{{row.sources.join('、')||'无'}}</p></article></template>
    </section>
   </div>
  </div>
  <dialog ref="assetDialog" class="asset-dialog" aria-labelledby="asset-preview-title" aria-describedby="asset-preview-help" data-testid="asset-preview-dialog" @close="clearAssetPreview()">
   <div class="asset-dialog-heading"><h2 id="asset-preview-title">原图 / 页预览<span v-if="assetPreview?.pageNo>0"> · 第 {{assetPreview.pageNo}} 页</span></h2><button ref="assetClose" type="button" class="secondary" aria-label="关闭原图预览" @click="closeAssetPreview">关闭</button></div>
   <p id="asset-preview-help" class="muted">{{assetPreview?.title}} · 按 Esc 关闭</p>
   <p v-if="assetLoading" role="status">正在加载预览…</p><p v-if="assetError" class="error" role="alert">{{assetError}}</p>
   <img v-if="assetPreview?.url" :src="assetPreview.url" :alt="assetPreview.title||'文档原图或页面预览'" @error="assetError='预览图无法显示，请关闭后重试。'">
  </dialog>
 </WorkspaceLayout>
</template>
<style scoped>
.knowledge-page .panel{box-shadow:var(--yb-shadow-sm);transition:border-color var(--yb-motion),box-shadow var(--yb-motion)}.knowledge-page .panel:hover{border-color:var(--yb-border-strong)}.knowledge-page .workspace-grid>*,.knowledge-page .workspace-grid>aside{min-width:0}.knowledge-page .item{padding:15px 12px;border-radius:var(--yb-radius-sm);margin:3px 0;transition:background var(--yb-motion),color var(--yb-motion)}.knowledge-page .item:hover{background:var(--yb-bg-subtle)}.knowledge-page .item.active{background:var(--yb-accent-soft);color:var(--yb-accent)}.knowledge-page input[type=file]{font-size:12px;padding:9px;background:var(--yb-bg-subtle)}.knowledge-page input[type=file]::file-selector-button{background:var(--yb-bg-surface);border:1px solid var(--yb-border);padding:6px 9px;margin-right:9px;border-radius:6px;color:var(--yb-ink-secondary);font:inherit;cursor:pointer}.knowledge-page .result{border-color:var(--yb-accent);background:var(--yb-bg-subtle);border-radius:0 var(--yb-radius-sm) var(--yb-radius-sm) 0;padding:12px 16px}.knowledge-page .result h3{overflow-wrap:anywhere}.knowledge-page .result .badge{margin-bottom:8px}.knowledge-page input::placeholder{color:#94a3b8;font-size:12px}.knowledge-page pre{font-family:var(--yb-font-mono)}
.knowledge-page .retrieval-heading{flex-wrap:wrap;gap:8px}.knowledge-page .retrieval-mode{white-space:normal}.knowledge-page select{width:100%;min-width:0;padding:10px 12px;border:1px solid var(--yb-border);border-radius:var(--yb-radius-sm);background:var(--yb-bg-surface);color:var(--yb-ink);font:inherit}.knowledge-page select:focus-visible,.knowledge-page .source-preview:focus-visible{outline:2px solid var(--yb-accent);outline-offset:3px}.knowledge-page .section-heading{font-size:13px;color:var(--yb-ink-secondary);overflow-wrap:anywhere}.knowledge-page .channel-scores{display:flex;flex-wrap:wrap;gap:6px 14px;font-family:var(--yb-font-mono);font-size:12px;color:var(--yb-ink-secondary)}.knowledge-page .source-jump{margin-top:8px}.knowledge-page .result p{overflow-wrap:anywhere}.knowledge-page .source-preview{scroll-margin-top:24px}.knowledge-page .source-preview h2{overflow-wrap:anywhere;min-width:0}
.knowledge-page .result-badges{display:flex;flex-wrap:wrap;gap:0 8px}.knowledge-page .asset-preview-button{margin:8px 0 0 8px}.asset-dialog{box-sizing:border-box;margin:auto;width:min(1000px,calc(100vw - 32px));max-width:calc(100vw - 32px);max-height:calc(100dvh - 32px);padding:24px;border:1px solid var(--yb-border);border-radius:var(--yb-radius-lg);background:var(--yb-bg-surface);color:var(--yb-ink);overflow:auto}.asset-dialog::backdrop{background:rgb(15 23 42 / 65%)}.asset-dialog-heading{display:flex;align-items:center;justify-content:space-between;gap:12px}.asset-dialog-heading h2{min-width:0;font-size:18px;overflow-wrap:anywhere}.asset-dialog-heading button{flex-shrink:0}.asset-dialog p{margin:12px 0;overflow-wrap:anywhere}.asset-dialog img{display:block;width:100%;height:auto;max-height:calc(100dvh - 200px);object-fit:contain}.asset-dialog button:focus-visible{outline:2px solid var(--yb-accent);outline-offset:3px}@media(max-width:480px){.asset-dialog{padding:16px}.asset-dialog-heading h2{font-size:16px}.knowledge-page .asset-preview-button{margin-left:0;display:block}}
</style>
