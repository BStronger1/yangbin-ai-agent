<script setup>
import { useInspectorSnapshot } from '../composables/workspaceTools'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { auth } from '../auth'
import { errorMessage } from '../workspace-api'
import { workDagApi } from '../api/work-dag'
import ReplyMarkdown from './ReplyMarkdown.vue'
import VisualDagEditor from './VisualDagEditor.vue'

const runs = ref([]), run = ref(null), prompt = ref(''), error = ref(''), loading = ref(false), busy = ref(false)
const uncertain = ref(false), pendingRequest = ref(null)
const connection = ref(''), exporting = ref(false), eventTerminal = ref(null)
const owner = () => auth.user?.id || ''
const roles = { planner: '任务拆解', researcher: '知识检索', analyst: '材料分析', synthesizer: '综合撰写', verifier: '引用质检', reviser: '定点修订' }
const templateId = ref('standard-6role'), editedOutput = ref(''), decisionNote = ref('')
const visualBuilderOpen = ref(false), customVisualPlan = ref(null)
function applyVisualPlan(plan) {
  customVisualPlan.value = plan
  templateId.value = '__custom_visual__'
  visualBuilderOpen.value = false
}
const gate = computed(() => run.value?.status === 'AWAITING_HUMAN_REVIEW'
  ? run.value.nodes.find(node => node.id === run.value.pausedNodeId) : null)
watch(() => gate.value && [owner(), run.value.runId, gate.value.id].join(':'), () => {
  editedOutput.value = gate.value?.output ?? ''
  decisionNote.value = ''
}, { flush: 'sync' })
const states = { AWAITING_HUMAN_REVIEW: '等待人工审阅', PENDING: '待执行', RUNNING: '执行中', SUCCEEDED: '已完成', FAILED: '失败', PARTIAL_FAILED: '部分失败', SKIPPED: '已跳过', CANCELLED: '已取消' }
const active = computed(() => !!run.value && (eventTerminal.value === false || run.value.status === 'RUNNING' || Number(run.value.activeNodeCount) > 0 || run.value.nodes?.some(node => node.status === 'RUNNING')))
const runningCount = computed(() => (run.value?.nodes || []).filter(node => node.status === 'RUNNING').length)
const report = computed(() => run.value?.verification)
const initial = computed(() => run.value?.initialVerification)
const body = computed(() => run.value?.result || [...(run.value?.nodes || [])].reverse().find(node => ['reviser', 'synthesizer'].includes(node.role) && node.status === 'SUCCEEDED' && node.output)?.output || '')
const unsupported = value => value?.ungroundedSentences?.length || 0
const misbound = value => (value?.evidenceSpans || []).reduce((sum, span) => sum + (span.misboundTableClaims?.length || 0), 0)
const score = value => value?.citedSentenceCount === 0 ? '—' : Number.isFinite(value?.faithfulnessScore) ? `${Math.round(value.faithfulnessScore * 100)}%` : '待核验'
const duration = value => Number(value) >= 1000 ? `${(Number(value) / 1000).toFixed(2)} 秒` : `${Math.max(0, Number(value) || 0)} ms`
const speedup = computed(() => {
  const actual = Number(run.value?.durationMs), serial = Number(run.value?.serialDurationMs)
  return actual > 0 && serial > actual ? (serial / actual).toFixed(2) : null
})
useInspectorSnapshot(() => ({
  title: 'Work · 并行协作', preferred: 'grounding',
  router: [['执行状态', states[run.value?.status]], ['并行节点', run.value && runningCount.value]],
  grounding: report.value ? [['忠实度', score(report.value)], ['引用句数', report.value.citedSentenceCount],
    ['缺少支持的句子', unsupported(report.value)], ['表格错绑', misbound(report.value)]] : [],
  security: [['人工审阅', gate.value ? '等待审阅' : null]],
  sla: [['执行耗时 (ms)', run.value?.durationMs], ['串行耗时 (ms)', run.value?.serialDurationMs]],
}))
const layers = computed(() => {
  const pending = [...(run.value?.nodes || [])], done = new Set(), result = []
  while (pending.length && result.length < 8) {
    const ready = pending.filter(node => (node.dependsOn || []).every(id => done.has(id)))
    if (!ready.length) { result.push(pending.splice(0)); break }
    result.push(ready)
    for (const node of ready) { done.add(node.id); pending.splice(pending.indexOf(node), 1) }
  }
  return result
})
const canRetry = node => !busy.value && !active.value && node.status === 'FAILED' && !(node.role === 'reviser' && run.value.revisionTriggered) &&
  (node.dependsOn || []).every(id => run.value.nodes.some(upstream => upstream.id === id && ['SUCCEEDED', 'SKIPPED'].includes(upstream.status)))
let alive = true, epoch = 0, detailEpoch = 0, controller, poll, stream, streamTimer, streamRunId, streamFailed = false
const downloads = new Map()
const valid = (ticket, account) => alive && ticket === epoch && account === owner()
const options = () => ({ signal: controller?.signal, timeout: 20000 })
const terminal = data => ['AWAITING_HUMAN_REVIEW', 'SUCCEEDED', 'PARTIAL_FAILED', 'FAILED', 'CANCELLED'].includes(data?.status) && !(Number(data?.activeNodeCount) > 0) && !data?.nodes?.some(node => node.status === 'RUNNING')
function bind(data, id, eventSeq, terminalState = null) {
  if (!data?.runId || (id && data.runId !== id) || (data.ownerId && data.ownerId !== owner()) || !Array.isArray(data.nodes)) throw new Error('任务归属不匹配，请刷新记录。')
  const seq = eventSeq ?? data.seq, current = run.value?.runId === data.runId ? run.value : null
  if (current && Number.isSafeInteger(current.seq)) {
    if (!Number.isSafeInteger(seq) || seq < current.seq || (seq === current.seq && !(terminal(data) && !terminal(current)))) return false
  }
  if (Number.isSafeInteger(seq)) data = { ...data, seq }
  eventTerminal.value = terminalState
  run.value = data
  const index = runs.value.findIndex(item => item.runId === data.runId)
  if (index < 0) runs.value.unshift(data)
  else runs.value[index] = data
  return true
}
function fail(e) { if (e.code !== 'ERR_CANCELED') error.value = e.response ? errorMessage(e) : (e.message || '连接未完成，请刷新状态。') }
function closeStream() {
  clearTimeout(streamTimer)
  if (stream) { stream.onopen = null; stream.onerror = null; stream.close(); stream = null }
  streamRunId = null
}
function resetConnection() { closeStream(); streamFailed = false; connection.value = ''; eventTerminal.value = null }
function usePolling() {
  closeStream(); streamFailed = true; connection.value = '实时连接暂不可用，已自动改为定时同步。'
  schedule()
}
function subscribe() {
  const ticket = epoch, account = owner(), id = run.value?.runId, detail = detailEpoch
  if (!id || !active.value || streamFailed || (stream && streamRunId === id)) return
  closeStream()
  if (typeof EventSource === 'undefined') { usePolling(); return }
  try {
    const source = new EventSource(workDagApi.eventsUrl(id), { withCredentials: true })
    stream = source; streamRunId = id; connection.value = '正在连接实时进度…'
    const current = () => valid(ticket, account) && detail === detailEpoch && run.value?.runId === id && stream === source
    streamTimer = setTimeout(() => { if (current()) usePolling() }, 8000)
    source.addEventListener('dag_state', event => {
      if (!current()) return
      try {
        const data = JSON.parse(event.data)
        if (!Number.isSafeInteger(data.seq) || data.seq < 0) throw new Error('Invalid sequence')
        if ((data.run?.seq != null && data.run.seq !== data.seq) || (data.terminal === true && !terminal(data.run))) throw new Error('Invalid snapshot')
        const accepted = bind(data.run, id, data.seq, typeof data.terminal === 'boolean' ? data.terminal : null)
        if (!accepted && data.seq === run.value.seq && data.terminal === true) eventTerminal.value = true
        clearTimeout(streamTimer); connection.value = '实时同步中'; error.value = ''
        if (data.terminal === true && data.seq === run.value.seq) { closeStream(); connection.value = '已同步最新结果' }
      } catch { usePolling() }
    })
    source.addEventListener('done', event => {
      if (!current()) return
      if (event.data !== '[DONE]' || eventTerminal.value === false || !terminal(run.value)) { usePolling(); return }
      closeStream(); connection.value = '已同步最新结果'
    })
    source.onerror = () => { if (current()) usePolling() }
  } catch { usePolling() }
}
function schedule() {
  clearTimeout(poll)
  if (!alive || !active.value) { closeStream(); return }
  if (!streamFailed) { subscribe(); return }
  if (streamFailed) poll = setTimeout(() => refresh(), 1000)
}
async function select(id) {
  const ticket = epoch, account = owner(), detail = ++detailEpoch
  clearTimeout(poll); resetConnection(); error.value = ''; run.value = null
  try {
    const { data } = await workDagApi.get(id, options())
    if (valid(ticket, account) && detail === detailEpoch) bind(data, id)
  } catch (e) { if (valid(ticket, account) && detail === detailEpoch) fail(e) }
  finally { if (valid(ticket, account) && detail === detailEpoch) schedule() }
}
async function refresh() {
  const ticket = epoch, account = owner(), id = run.value?.runId, detail = detailEpoch
  clearTimeout(poll)
  try {
    if (id) {
      const { data } = await workDagApi.get(id, options())
      if (valid(ticket, account) && detail === detailEpoch && run.value?.runId === id) { bind(data, id); error.value = '' }
    } else {
      const { data } = await workDagApi.list(options())
      if (!valid(ticket, account) || detail !== detailEpoch) return
      runs.value = data
      const pending = pendingRequest.value && data.find(item => item.requestId === pendingRequest.value.requestId)
      if (pending) { bind(pending); uncertain.value = false; pendingRequest.value = null; prompt.value = '' }
    }
  } catch (e) { if (valid(ticket, account) && detail === detailEpoch) fail(e) }
  finally { if (valid(ticket, account) && detail === detailEpoch) schedule() }
}
async function load() {
  const ticket = ++epoch, account = owner()
  controller?.abort(); clearTimeout(poll); resetConnection(); controller = new AbortController(); detailEpoch++
  runs.value = []; run.value = null; prompt.value = ''; error.value = ''; pendingRequest.value = null; uncertain.value = false; busy.value = false; exporting.value = false
  if (!account) return
  loading.value = true
  try {
    const { data } = await workDagApi.list(options())
    if (!valid(ticket, account)) return
    runs.value = data
    if (data.length) await select(data[0].runId)
  } catch (e) { if (valid(ticket, account)) fail(e) }
  finally { if (valid(ticket, account)) loading.value = false }
}
async function submit(replay = false) {
  if (busy.value || active.value || (!replay && (uncertain.value || !prompt.value.trim()))) return
  const input = replay ? pendingRequest.value : { requestId: crypto.randomUUID(), prompt: prompt.value.trim(),
    ...(templateId.value === '__custom_visual__' && customVisualPlan.value
      ? { nodes: customVisualPlan.value.nodes, pauseAfterNodeIds: customVisualPlan.value.pauseAfterNodeIds }
      : templateId.value === 'standard-6role' ? {} : { templateId: templateId.value }) }
  if (!input) return
  const ticket = epoch, account = owner()
  busy.value = true; error.value = ''; pendingRequest.value = input; run.value = null; detailEpoch++; resetConnection(); clearTimeout(poll)
  try {
    const { data } = await workDagApi.create(input, options())
    if (!valid(ticket, account)) return
    if (data.requestId !== input.requestId) throw new Error('任务请求标识不匹配。')
    bind(data); prompt.value = ''; pendingRequest.value = null; uncertain.value = false
  } catch (e) {
    if (!valid(ticket, account)) return
    uncertain.value = !e.response || e.response.status >= 500
    if (!uncertain.value) pendingRequest.value = null
    fail(e)
  } finally { if (valid(ticket, account)) { busy.value = false; schedule() } }
}
async function mutate(action, node, approve) {
  if (busy.value || !run.value || (action === 'retry' && !canRetry(node))) return
  const ticket = epoch, account = owner(), id = run.value.runId
  busy.value = true; error.value = ''; detailEpoch++; clearTimeout(poll); resetConnection()
  try {
    let response
    if (action === 'review') {
      const input = { nodeId: gate.value.id, approve, decisionNote: decisionNote.value }
      if (approve) input.editedOutput = editedOutput.value
      response = await workDagApi.resume(id, input, options())
    } else if (action === 'retry') response = await workDagApi.retry(id, node.id, options())
    else response = await workDagApi.cancel(id, options())
    const { data } = response
    if (valid(ticket, account) && run.value?.runId === id) bind(data, id)
  } catch (e) { if (valid(ticket, account)) fail(e) }
  finally { if (valid(ticket, account)) { busy.value = false; schedule() } }
}
async function exportReport(format = 'md') {
  if (exporting.value || !run.value || !body.value) return
  const ticket = epoch, account = owner(), id = run.value.runId, detail = detailEpoch
  exporting.value = true; error.value = ''
  try {
    const { data } = format === 'md' ? await workDagApi.exportMarkdown(id, options()) : await workDagApi.exportDocument(id, format, options())
    if (!valid(ticket, account) || detail !== detailEpoch || run.value?.runId !== id) return
    const url = URL.createObjectURL(data)
    const link = document.createElement('a')
    link.href = url; link.download = `work-dag-${id.replace(/[^a-zA-Z0-9_-]/g, '_').slice(0, 80)}.${format}`
    document.body.append(link); link.click(); link.remove()
    downloads.set(url, setTimeout(() => { URL.revokeObjectURL(url); downloads.delete(url) }, 1000))
  } catch (e) { if (valid(ticket, account) && detail === detailEpoch) fail(e) }
  finally { if (valid(ticket, account)) exporting.value = false }
}
watch(owner, load, { immediate: true })
onBeforeUnmount(() => { alive = false; epoch++; controller?.abort(); clearTimeout(poll); closeStream(); downloads.forEach((timer, url) => { clearTimeout(timer); URL.revokeObjectURL(url) }); downloads.clear() })
</script>

<template>
  <section class="work-dag" data-testid="work-dag-card" aria-label="多角色 DAG 协作">
    <header class="dag-heading"><div><span class="dag-eyebrow">WORK · 多角色协作</span><h2>分工并行，引用逐条核验</h2><p>先拆解任务，再并行检索与分析，汇总后自动检查引用。</p></div><div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap"><button type="button" data-testid="dag-visual-toggle" :aria-pressed="visualBuilderOpen" @click="visualBuilderOpen = !visualBuilderOpen">{{ visualBuilderOpen ? '收起可视化编排' : '可视化拖拽编排' }}</button><span class="dag-bound">最多 8 节点 · 同时 2 节点</span></div></header>
    <VisualDagEditor v-if="visualBuilderOpen" @apply-plan="applyVisualPlan" />
    <form class="dag-composer" @submit.prevent="submit()">
      <label for="dag-template">协作模板</label>
      <select id="dag-template" v-model="templateId" :disabled="busy || uncertain">
        <option value="standard-6role">标准协作 · 六角色</option>
        <option value="research-brief-hitl">研究简报 · 综合稿人工审阅</option>
        <option value="code-audit-hitl">代码评审 · 分析后人工审阅</option>
        <option v-if="customVisualPlan" value="__custom_visual__">自定义可视化编排 ({{ customVisualPlan.nodes.length }} 节点)</option>
      </select>
      <label for="dag-prompt">任务需求与材料</label>
      <textarea id="dag-prompt" v-model="prompt" data-testid="dag-prompt" maxlength="12000" rows="3" placeholder="例如：结合我的知识库，分析项目进展，生成带资料引用的报告。" :disabled="busy || uncertain" required />
      <div class="dag-form-footer"><small>{{ templateId === 'standard-6role' ? '检索当前账号知识库 · 质检后最多修订 1 次' : '到达检查点后暂停，等待你确认' }}</small><button type="submit" class="dag-primary" data-testid="dag-submit" :disabled="busy || loading || active || uncertain || !prompt.trim()">{{ busy ? '正在提交…' : '开始并行协作' }}</button></div>
    </form>
    <p v-if="loading" class="dag-note" role="status">正在读取协作记录…</p>
    <p v-if="error" class="dag-error" role="alert">{{ error }} <button @click="refresh">刷新状态</button></p>
    <div v-if="uncertain" class="dag-note" role="status">提交结果待确认。可刷新记录，或使用同一请求标识重新确认。<button :disabled="busy" @click="submit(true)">确认原请求</button></div>
    <div v-if="runs.length" class="dag-history"><label for="dag-history">协作记录</label><select id="dag-history" :value="run?.runId || ''" :disabled="busy" @change="select($event.target.value)"><option disabled value="">选择任务</option><option v-for="item in runs" :key="item.runId" :value="item.runId">{{ states[item.status] || item.status }} · {{ (item.prompt || item.runId).slice(0, 54) }}</option></select><button :disabled="busy" @click="refresh">刷新</button></div>
    <template v-if="run">
      <div class="dag-run-heading"><div><strong data-testid="dag-run-status">{{ states[run.status] || run.status }}</strong><span>总耗时 {{ duration(run.durationMs) }}</span><span v-if="speedup" data-testid="dag-speedup">并行耗时收益 {{ speedup }}× <small>（节点耗时合计 / 总耗时）</small></span></div><button v-if="active && run.status !== 'CANCELLED'" class="dag-cancel" data-testid="dag-cancel" :disabled="busy" @click="mutate('cancel')">取消协作</button></div>
      <p v-if="active" class="dag-note" role="status">{{ run.status === 'CANCELLED' ? '已请求取消，正在等待运行节点结束。' : runningCount > 1 ? '两个独立分支正在并行执行' : '任务正在执行，节点完成后自动保存进度' }}</p>
      <p v-if="connection" class="dag-note dag-connection" role="status" data-testid="dag-connection">{{ connection }}</p>
      <section v-if="gate" class="dag-review" data-testid="dag-review" aria-label="人工检查点">
        <h3>人工检查点 · {{ roles[gate.role] }}（{{ gate.id }}）</h3>
        <p>下游尚未执行。确认后将使用此版本继续，不重复执行已完成节点。</p>
        <label for="dag-edited-output">中间产出</label>
        <textarea id="dag-edited-output" v-model="editedOutput" maxlength="40000" rows="5" :disabled="busy" />
        <label for="dag-decision-note">审阅备注（可选）</label>
        <textarea id="dag-decision-note" v-model="decisionNote" maxlength="2000" rows="2" :disabled="busy" />
        <div class="dag-form-footer">
          <button class="dag-primary" :disabled="busy || !editedOutput.trim()" @click="mutate('review', null, true)">采纳修订并继续下游</button>
          <button class="dag-stop" :disabled="busy" @click="mutate('review', null, false)">终止运行</button>
        </div>
      </section>
      <div class="dag-topology" data-testid="dag-topology">
        <section v-for="(layer, index) in layers" :key="index" class="dag-layer" :data-layer="index" data-testid="dag-layer" :aria-label="`第 ${index + 1} 层${layer.length > 1 ? ' · 并行分支' : ''}`">
          <div class="dag-layer-label">{{ String(index + 1).padStart(2, '0') }}<span>{{ layer.length > 1 ? '并行分支' : '顺序节点' }}</span></div>
          <div class="dag-layer-nodes" :class="{ parallel: layer.length > 1 }">
            <article v-for="node in layer" :key="node.id" class="dag-node" :class="node.status.toLowerCase()" :data-node-id="node.id" :data-status="node.status" data-testid="dag-node">
              <div class="dag-node-top"><strong>{{ roles[node.role] || node.role }}</strong><span class="dag-state">{{ node.status === 'RUNNING' && runningCount > 1 ? '并行中' : states[node.status] || node.status }}</span></div>
              <div class="dag-node-meta"><span>{{ node.role }}</span><span>{{ node.startedAt ? duration(node.durationMs) : '等待开始' }}<template v-if="node.attempts > 1"> · 第 {{ node.attempts }} 次</template></span></div>
              <p v-if="node.role === 'verifier'" class="dag-node-hint">数值与表格关系核验 · 无模型调用</p>
              <p v-if="node.role === 'reviser'" class="dag-node-hint">仅有未支撑句或表格错绑时修订</p>
              <p v-if="node.error" class="dag-node-error">{{ node.error }}</p>
              <div v-if="node.status === 'FAILED'" class="dag-retry"><button :disabled="!canRetry(node)" :data-retry-node="node.id" @click="mutate('retry', node)">仅重试失败节点</button><small v-if="node.role === 'reviser' && run.revisionTriggered">已用完 1 次修订额度，请审阅现有成果。</small><small v-else>不会重跑已成功上游；继续未执行下游。</small></div>
            </article>
          </div>
        </section>
      </div>
      <section v-if="report" class="dag-quality" data-testid="dag-quality" aria-label="引用质检报告">
        <header><h3>引用质检</h3><span v-if="run.revisionTriggered" class="dag-revision" data-testid="dag-revision-badge">{{ run.nodes.some(node => node.role === 'reviser' && node.status === 'SUCCEEDED') ? '已定点修订 1 次' : '已触发定点修订' }}</span><span v-else class="dag-quality-note">未触发修订</span></header>
        <div class="dag-quality-grid"><div><strong>{{ score(report) }}</strong><span>忠实度 · faithfulnessScore</span></div><div><strong>{{ unsupported(report) }}</strong><span>未支撑句</span></div><div><strong>{{ misbound(report) }}</strong><span>表格错绑</span></div></div>
        <p v-if="report.citedSentenceCount === 0" class="dag-note" data-testid="dag-no-citations">无可核验引用；当前报告不能证明正文受到资料支持，请补充资料或引用后审阅。</p>
        <p v-if="run.revisionTriggered && initial" class="dag-note">首次质检：未支撑 {{ unsupported(initial) }} 条，表格错绑 {{ misbound(initial) }} 条。当前展示最新质检结果。</p>
        <p v-if="report.invalidCitations?.length" class="dag-error">无效资料引用 {{ report.invalidCitations.length }} 条，仍需审阅。</p>
        <p v-if="unsupported(report) || misbound(report)" class="dag-note">仍有内容未通过质检，请结合原始资料审阅。</p>
      </section>
      <section v-if="body" class="dag-report" data-testid="dag-report">
        <div class="dag-report-actions"><span>{{ active ? '当前已有正文 · 协作仍在进行' : run.status === 'SUCCEEDED' ? '协作成果 · 待审阅' : '部分正文 · 请结合运行状态审阅' }}</span><button type="button" data-testid="dag-export" :disabled="exporting || busy" @click="exportReport()">{{ exporting ? '正在导出…' : '导出 Markdown 报告 (.md)' }}</button>
          <button v-for="format in ['docx', 'pdf']" :key="format" type="button" :data-testid="`dag-export-${format}`"
            :disabled="exporting || busy" @click="exportReport(format)">导出 {{ format === 'docx' ? 'Word' : 'PDF' }} (.{{ format }})</button>
        </div>
        <details class="dag-result" data-testid="dag-preview"><summary>预览报告正文</summary><ReplyMarkdown :text="body" /></details>
      </section>
    </template>
    <p v-else-if="!loading && !error" class="dag-empty">提交一项任务，查看分支进度、引用质检与协作成果。</p>
  </section>
</template>

<style scoped>
.dag-review{border:1px solid #c7dfd6;background:#f3faf7;border-radius:14px;padding:16px;overflow-wrap:anywhere;margin:16px 0}
.dag-review h3{font-size:15px;margin:0;color:#235a51}.dag-review p{font-size:12px;line-height:1.7}
.dag-review textarea,.dag-composer select{display:block;width:100%;max-width:100%;border:1px solid #cfdfdd;border-radius:8px;background:white;color:#344c5b;font:inherit;padding:10px;line-height:1.6;margin:6px 0 14px;resize:vertical}
.dag-review .dag-stop{color:#a34235;border-color:#edcfc5}
.dag-report{min-width:0;max-width:100%;margin-top:20px}.dag-report-actions{display:flex;gap:12px;align-items:center;justify-content:space-between;flex-wrap:wrap}.dag-report-actions>span{font-size:11px;color:#778a9d;overflow-wrap:anywhere}.dag-report .dag-result{margin-top:12px}.dag-connection{overflow-wrap:anywhere}
.work-dag{width:100%;min-width:0;color:#33465d;text-align:left;font-size:13px}.work-dag *{box-sizing:border-box}.dag-heading,.dag-run-heading,.dag-quality header{display:flex;align-items:center;justify-content:space-between;gap:16px;flex-wrap:wrap}.dag-eyebrow{font-size:10px;letter-spacing:1.2px;color:#688b85}.dag-heading h2{font-size:22px;line-height:1.5;font-weight:650;margin:8px 0}.dag-heading p,.dag-note{font-size:12px;line-height:1.8;color:#77879b;margin:8px 0}.dag-bound{font-size:11px;color:#557b72;background:#edf6f2;border-radius:20px;padding:8px 12px}.dag-composer{border:1px solid #dce6e5;border-radius:14px;background:#fff;padding:16px;margin:22px 0}.dag-composer>label{display:block;font-size:12px;color:#526a76;margin-bottom:9px}.dag-composer textarea{display:block;resize:vertical;min-height:90px;width:100%;border:0;outline:none;color:#344c5b;font:inherit;line-height:1.8;background:transparent}.dag-composer:focus-within{border-color:#76aa9c}.dag-form-footer{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;margin-top:13px}.dag-form-footer small{font-size:10px;color:#82918f}.work-dag button{border:1px solid #dae3e9;border-radius:8px;padding:8px 12px;font:inherit;font-size:12px;color:#486578;background:#fff;cursor:pointer}.work-dag button:disabled{opacity:.45;cursor:not-allowed}.work-dag .dag-primary{background:#2c7565;border-color:#2c7565;color:white}.dag-history{display:flex;align-items:center;gap:10px;margin:18px 0;min-width:0}.dag-history label{font-size:11px;flex-shrink:0}.dag-history select{flex:1;min-width:0;width:100%;border:1px solid #dfe6ed;border-radius:8px;background:#f9fbfc;padding:9px;color:#52677a;font:inherit;font-size:12px}.dag-run-heading{border-top:1px solid #e7edf1;padding-top:19px;margin:18px 0 12px}.dag-run-heading>div{display:flex;align-items:center;gap:14px;flex-wrap:wrap;min-width:0}.dag-run-heading strong{font-size:13px;color:#396f63}.dag-run-heading span{font-size:11px;color:#778a9d}.dag-run-heading small{font-size:9px}.dag-topology{display:grid;gap:10px;margin:18px 0}.dag-layer{display:grid;grid-template-columns:68px minmax(0,1fr);gap:14px;min-width:0}.dag-layer-label{font:600 16px monospace;color:#a6b5bf;padding-top:13px;position:relative}.dag-layer-label span{display:block;font:10px sans-serif;color:#91a0ac;margin-top:7px}.dag-layer:not(:last-child) .dag-layer-label::after{content:'';position:absolute;left:8px;top:55px;bottom:-8px;border-left:1px dashed #d9e4e8}.dag-layer-nodes{display:grid;grid-template-columns:minmax(0,1fr);gap:10px;min-width:0}.dag-layer-nodes.parallel{grid-template-columns:repeat(2,minmax(0,1fr))}.dag-node{border:1px solid #e2e8ee;background:#fbfcfd;border-radius:12px;padding:13px 15px;min-width:0;overflow-wrap:anywhere}.dag-node.running{border-color:#9ac8bc;background:#f2faf7;box-shadow:inset 3px 0 #478e7c}.dag-node.succeeded{background:#fff;border-color:#dce8e3}.dag-node.failed{background:#fff7f4;border-color:#edcfc5}.dag-node.cancelled,.dag-node.skipped{background:#f7f8f9;color:#8a97a4}.dag-node-top{display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap}.dag-node-top strong{font-size:12px;font-weight:600}.dag-state{font-size:10px;padding:3px 7px;border-radius:10px;background:#edf1f5;color:#7e8d9b;white-space:nowrap}.running .dag-state,.succeeded .dag-state{background:#e2f1e9;color:#357861}.failed .dag-state{background:#fbe6df;color:#ad604c}.dag-node-meta{display:flex;justify-content:space-between;gap:8px;flex-wrap:wrap;color:#8a9aa8;font-size:10px;margin-top:10px}.dag-node-meta>span:first-child{font-family:monospace}.dag-node-hint{font-size:10px;line-height:1.6;margin-top:9px;color:#91a0ab}.dag-node-error{font-size:11px;line-height:1.7;color:#ad604c;margin-top:10px}.dag-retry{display:flex;align-items:center;gap:10px;flex-wrap:wrap;margin-top:10px}.dag-retry small{font-size:10px;color:#a47d6b;line-height:1.6}.dag-quality{border:1px solid #dce9e3;background:#f5faf7;border-radius:13px;padding:17px;margin-top:20px}.dag-quality h3{font-size:13px;margin:0}.dag-revision{background:#e3efe5;color:#48754e;font-size:10px;padding:5px 9px;border-radius:12px}.dag-quality-note{font-size:11px;color:#91a19a}.dag-quality-grid{display:grid;grid-template-columns:1.5fr 1fr 1fr;gap:14px;margin-top:17px}.dag-quality-grid>div{min-width:0}.dag-quality-grid strong{display:block;font-size:23px;color:#427160;font-weight:600}.dag-quality-grid span{display:block;font-size:10px;line-height:1.7;margin-top:5px;color:#85948d;overflow-wrap:anywhere}.dag-result{border:1px solid #e0e7ee;border-radius:13px;padding:16px;margin-top:20px;min-width:0;overflow:hidden}.dag-result summary{font-size:12px;cursor:pointer;margin-bottom:15px;color:#576f82}.dag-result :deep(.reply-markdown){font-size:13px;overflow-wrap:anywhere;min-width:0}.dag-error{font-size:12px;line-height:1.8;color:#aa6351;background:#fff5ef;border-radius:9px;padding:11px;overflow-wrap:anywhere}.dag-error button,.dag-note button{margin-left:8px}.dag-empty{text-align:center;padding:24px 8px;font-size:12px;color:#9aa8b5}.work-dag :focus-visible{outline:3px solid #b8dcd2;outline-offset:3px}
@media(max-width:600px){.dag-heading h2{font-size:20px}.dag-heading{gap:8px}.dag-layer{grid-template-columns:42px minmax(0,1fr);gap:8px}.dag-layer-label{font-size:14px}.dag-layer-label span{font-size:9px;line-height:1.5;max-width:35px}.dag-node{padding:11px}.dag-layer-nodes.parallel{gap:7px}.dag-node-top{gap:7px}.dag-node-meta{font-size:9px;gap:6px}.dag-node-hint{font-size:9px}.dag-composer{padding:13px}.dag-quality{padding:13px}.dag-quality-grid{gap:9px}.dag-quality-grid strong{font-size:21px}.dag-quality-grid span{font-size:9px}.dag-form-footer{gap:10px}.dag-history{gap:7px}.dag-history button{padding:8px}.dag-run-heading>div{gap:9px}.dag-result{padding:12px}}
</style>
