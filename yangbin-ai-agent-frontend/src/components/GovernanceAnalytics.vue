<script setup>
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { api } from '../workspace-api'
import { auth } from '../auth'
import { downloadBlob } from '../downloads'

const props = defineProps({ legacyTraces: { type: Array, default: () => [] }, refreshVersion: { type: Number, default: 0 } })
const emit = defineEmits(['results'])
const statuses = { RUNNING: '运行中', SUCCEEDED: '成功', FAILED: '失败', CANCELLED: '取消', UNKNOWN: '结果未知' }
const tiers = ['local', 'flash', 'pro', 'mm_ocr_text', 'mm_local_vlm', 'mm_cloud_vlm', 'abstain', 'unknown']
const spanNames = { router: '路由', rag: 'RAG 检索', memory: '记忆', llm: '模型推理', tool: '工具', verify: '引用核验', vision: '视觉理解', visual_check: '视觉检查', pii_guard: 'PII 护栏' }
const blank = () => ({ status: '', routerTier: '', taskType: '', failureCategory: '', spanKind: '', minDurationMs: '', offset: 0, limit: 50 })
const filters = reactive(blank())
const result = ref(null), analytics = ref(null), queryLoading = ref(false), analyticsLoading = ref(false), queryError = ref(''), exportError = ref(''), exportSaved = ref(''), exporting = ref('')
let queryEpoch = 0, analyticsEpoch = 0, exportEpoch = 0, closed = false
const validNumber = value => typeof value === 'number' && Number.isFinite(value) && value >= 0
const count = value => validNumber(value) ? value.toLocaleString('zh-CN') : '0'
const ms = value => validNumber(value) ? `${Number(value.toFixed(1)).toLocaleString('zh-CN')} ms` : '暂无样本'
const rate = value => validNumber(value) && value <= 1 ? `${(value * 100).toFixed(1)}%` : '暂无样本'
const rows = (key, allowed, field) => (Array.isArray(analytics.value?.[key]) ? analytics.value[key] : []).filter(row => row && (!allowed || allowed.includes(row[field])))
const tierRows = computed(() => rows('byRouterTier', tiers, 'routerTier'))
const failureRows = computed(() => rows('failureBreakdown').filter(row => /^[a-zA-Z][a-zA-Z0-9_]{0,63}$/.test(row.failureCategory || '') && validNumber(row.count)))
const spanRows = computed(() => rows('spanKindStats', Object.keys(spanNames), 'spanKind'))
const totalFailures = computed(() => failureRows.value.reduce((sum, row) => sum + row.count, 0))
const stageDuration = row => validNumber(row.totalDurationMs) ? row.totalDurationMs : validNumber(row.avgDurationMs) ? (validNumber(row.durationSampleCount) ? row.durationSampleCount : validNumber(row.count) ? row.count : 0) * row.avgDurationMs : 0
const stageTotal = computed(() => spanRows.value.reduce((sum, row) => sum + stageDuration(row), 0))
const stageShare = row => stageTotal.value ? Math.max(0, stageDuration(row) / stageTotal.value * 100) : 0
const facet = (name, fallback) => [...new Set([...(Array.isArray(result.value?.availableFacets?.[name]) ? result.value.availableFacets[name] : []), ...fallback])].filter(value => typeof value === 'string' && /^[A-Za-z][A-Za-z0-9_-]{0,63}$/.test(value))
const taskTypes = computed(() => facet('taskTypes', props.legacyTraces.map(item => item.taskType || 'model_call')))
const failureCategories = computed(() => facet('failureCategories', props.legacyTraces.map(item => item.failureCategory).filter(Boolean)))
const fallbackItems = computed(() => props.legacyTraces.filter(item =>
  (!filters.status || item.status === filters.status) &&
  (!filters.routerTier || (item.routerTier || item.spans?.find(span => span.kind === 'router')?.meta?.tier || 'unknown') === filters.routerTier) &&
  (!filters.taskType || (item.taskType || 'model_call') === filters.taskType) &&
  (!filters.failureCategory || (item.failureCategory || 'NONE') === filters.failureCategory) &&
  (!filters.spanKind || item.spans?.some(span => span.kind === filters.spanKind)) &&
  (filters.minDurationMs === '' || Number(item.durationMs || 0) >= Number(filters.minDurationMs))))
const totalMatched = computed(() => queryError.value ? 0 : result.value ? result.value.totalMatched : fallbackItems.value.length)
const shownCount = computed(() => queryError.value ? 0 : result.value ? result.value.returnedCount : fallbackItems.value.slice(filters.offset, filters.offset + filters.limit).length)
const queryReady = computed(() => result.value !== null)
const analyticsReady = computed(() => Array.isArray(analytics.value?.byRouterTier))
const busy = computed(() => queryLoading.value || analyticsLoading.value)
const params = () => Object.fromEntries(Object.entries(filters).filter(([, value]) => value !== ''))
function publishFallback() { emit('results', fallbackItems.value.slice(filters.offset, filters.offset + filters.limit)) }
async function query() {
  const owner = auth.user?.id, token = ++queryEpoch
  if (!owner) return
  queryLoading.value = true; queryError.value = ''
  try {
    const { data } = await api.get('/ai/governance/traces/query', { params: params() })
    if (closed || token !== queryEpoch || owner !== auth.user?.id) return
    if (Array.isArray(data?.items) && Number.isSafeInteger(data.totalMatched) && data.totalMatched >= 0 && Number.isSafeInteger(data.returnedCount)) {
      result.value = data; emit('results', data.items)
    } else { result.value = null; publishFallback() }
  } catch (error) {
    if (closed || token !== queryEpoch || owner !== auth.user?.id) return
    // Older servers route /traces/query into /traces/{traceId}, which can return 500.
    if ([404, 405, 500, 501].includes(error?.response?.status)) { result.value = null; publishFallback() }
    else { result.value = null; emit('results', []); queryError.value = error?.response?.status === 400 ? '筛选参数无效，请检查耗时阈值或重置筛选。' : '轨迹查询暂不可用，请稍后重试。' }
  } finally { if (token === queryEpoch) queryLoading.value = false }
}
async function readAnalytics() {
  const owner = auth.user?.id, token = ++analyticsEpoch
  if (!owner) return
  analyticsLoading.value = true
  try { const { data } = await api.get('/ai/governance/analytics'); if (!closed && token === analyticsEpoch && owner === auth.user?.id) analytics.value = data }
  catch { if (!closed && token === analyticsEpoch && owner === auth.user?.id) analytics.value = null }
  finally { if (token === analyticsEpoch) analyticsLoading.value = false }
}
function changeFilter(key, value) { filters[key] = value; filters.offset = 0; emit('results', []); query() }
function changeDuration(event) {
  if (!event.target.validity.valid) { queryEpoch++; queryLoading.value = false; result.value = null; emit('results', []); queryError.value = '最小耗时须为 0 至 86400000 之间的整数。'; return }
  changeFilter('minDurationMs', event.target.value === '' ? '' : Number(event.target.value))
}
function reset() { Object.assign(filters, blank()); query() }
function page(direction) { filters.offset = Math.max(0, filters.offset + direction * filters.limit); query() }
async function exportReport(format) {
  if (exporting.value || !analyticsReady.value || !auth.user?.id) return
  const owner = auth.user.id, token = ++exportEpoch
  exporting.value = format; exportError.value = ''; exportSaved.value = ''
  try {
    // Retain the server's exact JSON bytes, including numeric spellings covered by its SHA-256.
    const { data: payload } = await api.get('/ai/governance/analytics/export', { params: { format }, responseType: 'text' })
    if (closed || token !== exportEpoch || owner !== auth.user?.id) return
    if (format === 'json') {
      const data = JSON.parse(payload)
      if (data?.schemaVersion !== 'analytics-v1' || data?.redacted !== true || !/^[a-f0-9]{64}$/.test(data.fingerprintSha256 || '')) throw new Error('Invalid diagnostics export')
    } else if (typeof payload !== 'string' || !payload.trim() || /^\s*[<{[]/.test(payload)) throw new Error('Invalid CSV export')
    downloadBlob(new Blob([payload], { type: format === 'json' ? 'application/json;charset=utf-8' : 'text/csv;charset=utf-8' }), `governance-analytics.${format}`)
    exportSaved.value = `脱敏 ${format.toUpperCase()} 报表已导出。`
  } catch { if (!closed && token === exportEpoch && owner === auth.user?.id) exportError.value = '诊断报表导出失败，请稍后重试。' }
  finally { if (token === exportEpoch) exporting.value = '' }
}
watch(() => [auth.user?.id, props.refreshVersion], ([owner], previous) => {
  queryEpoch++; analyticsEpoch++; exportEpoch++; result.value = null; analytics.value = null; exporting.value = ''; exportError.value = ''; exportSaved.value = ''; queryError.value = ''
  if (previous?.[0] !== owner) Object.assign(filters, blank())
  if (owner) { query(); readAnalytics() }
}, { immediate: true })
watch(() => props.legacyTraces, () => { if (!queryReady.value && !queryError.value) publishFallback() })
onBeforeUnmount(() => { closed = true; queryEpoch++; analyticsEpoch++; exportEpoch++ })
</script>

<template>
 <div class="analytics-engine" data-testid="governance-analytics" :aria-busy="busy">
  <div class="analytics-title"><div><span class="eyebrow">TRACE QUERY & DIAGNOSTICS</span><h2>轨迹检索引擎与聚合诊断</h2></div><span class="match-count" data-testid="trace-match-count" role="status">匹配 {{ count(totalMatched) }} 条 · 显示 {{ count(shownCount) }} 条</span></div>
  <div class="query-filters" role="group" aria-label="多维轨迹筛选">
   <label>任务状态<select aria-label="任务状态" :value="filters.status" @change="changeFilter('status', $event.target.value)"><option value="">全部状态</option><option v-for="(name, key) in statuses" :key="key" :value="key">{{ name }}</option></select></label>
   <label>路由档位<select aria-label="路由档位" :value="filters.routerTier" @change="changeFilter('routerTier', $event.target.value)"><option value="">全部档位</option><option v-for="tier in tiers" :key="tier">{{ tier }}</option></select></label>
   <label>Span 阶段<select aria-label="Span 阶段" :value="filters.spanKind" @change="changeFilter('spanKind', $event.target.value)"><option value="">全部阶段</option><option v-for="(name, key) in spanNames" :key="key" :value="key">{{ name }}</option></select></label>
   <label>最小耗时（ms）<input aria-label="最小耗时（ms）" type="number" min="0" max="86400000" step="1" placeholder="不限" :value="filters.minDurationMs" @input="changeDuration" /></label>
   <label>任务类型<select aria-label="任务类型" :value="filters.taskType" @change="changeFilter('taskType', $event.target.value)"><option value="">全部任务</option><option v-for="type in taskTypes" :key="type">{{ type }}</option></select></label>
   <label>失败根因<select aria-label="失败根因" :value="filters.failureCategory" @change="changeFilter('failureCategory', $event.target.value)"><option value="">全部根因</option><option v-for="category in failureCategories" :key="category">{{ category }}</option></select></label>
  </div>
  <div class="query-actions"><button class="secondary" @click="reset">重置筛选</button><span v-if="queryLoading" class="muted" role="status">正在查询…</span><span v-else-if="!queryReady && !queryError" class="muted">历史接口兼容：仅筛选当前已读取的轨迹。</span><template v-if="totalMatched > filters.limit || filters.offset"><button class="secondary" :disabled="queryLoading || !filters.offset" @click="page(-1)">上一页</button><span class="muted">第 {{ Math.floor(filters.offset / filters.limit) + 1 }} 页</span><button class="secondary" :disabled="queryLoading || filters.offset + filters.limit >= totalMatched" @click="page(1)">下一页</button></template></div>
  <p v-if="queryError" role="alert" class="error">{{ queryError }}</p>
  <div v-if="analyticsReady" class="diagnostics" data-testid="analytics-cards">
   <section class="diagnostic-card tier-card"><h3>按路由档位延迟与成功率对比</h3><p class="muted">当前账号保留样本；成功率分母包含全部状态。耗时统计排除运行中任务，分位数使用线性插值。</p><table data-testid="analytics-tier-table"><thead><tr><th>档位</th><th>调用量</th><th>成功率</th><th>P50 / P95 总耗时</th><th>P50 TTFT</th><th>平均路由耗时</th></tr></thead><tbody><tr v-for="row in tierRows" :key="row.routerTier"><td data-label="档位"><code>{{ row.routerTier }}</code></td><td data-label="调用量">{{ count(row.count) }}</td><td data-label="成功率">{{ rate(row.successRate) }}</td><td data-label="P50 / P95">{{ ms(row.p50DurationMs) }} / {{ ms(row.p95DurationMs) }}</td><td data-label="P50 TTFT">{{ ms(row.p50TtftMs) }}</td><td data-label="平均路由耗时">{{ ms(row.avgRouterDurationMs) }}</td></tr></tbody></table><p v-if="!tierRows.length" class="muted">暂无档位样本。</p></section>
   <section class="diagnostic-card" data-testid="analytics-failures"><h3>失败根因分布</h3><div v-for="row in failureRows" :key="row.failureCategory" class="distribution-row"><div><code>{{ row.failureCategory }}</code><span>{{ count(row.count) }} 次</span></div><div class="distribution-track"><span :style="{ width: `${totalFailures ? row.count / totalFailures * 100 : 0}%` }"></span></div></div><p v-if="!failureRows.length" class="muted">暂无失败样本。</p></section>
   <section class="diagnostic-card" data-testid="analytics-spans"><h3>Span 阶段耗时占比</h3><p class="muted">以阶段累计耗时计算；并行阶段可重叠，不等同于端到端耗时占比。</p><div v-for="row in spanRows" :key="row.spanKind" class="distribution-row"><div><span>{{ spanNames[row.spanKind] }}</span><span>{{ stageShare(row).toFixed(1) }}%</span></div><div class="distribution-track"><span :style="{ width: `${stageShare(row)}%` }"></span></div><small>{{ count(row.count) }} 次 · 失败 {{ count(row.failedCount) }} 次 · 平均 {{ ms(row.avgDurationMs) }}</small></div></section>
   <section class="diagnostic-card dag-diagnostics" data-testid="analytics-dag"><h3>DAG 并行观测</h3><div><span>存在并行重叠的任务</span><strong>{{ count(analytics.dagSummary?.dagTaskCount) }}</strong></div><div><span>平均并发重叠度</span><strong>{{ validNumber(analytics.dagSummary?.avgConcurrency) ? analytics.dagSummary.avgConcurrency.toFixed(2) : '0.00' }}×</strong></div><div><span>平均节约时长估算</span><strong>{{ ms(analytics.dagSummary?.avgSavedDurationMs ?? 0) }}</strong></div><p class="muted">观测估算值：仅统计 DAG 节点区间，累计节点耗时减去区间并集时长；不代表真实串行基准或性能承诺。</p></section>
  </div>
  <p v-else class="muted analytics-empty" data-testid="analytics-empty">{{ analyticsLoading ? '正在读取聚合诊断…' : '当前服务尚未提供聚合诊断，已有轨迹仍可回放。' }}</p>
  <div class="analytics-export"><button :disabled="!analyticsReady || !!exporting" @click="exportReport('csv')">{{ exporting === 'csv' ? '正在导出…' : '导出脱敏 CSV' }}</button><button class="secondary" :disabled="!analyticsReady || !!exporting" @click="exportReport('json')">{{ exporting === 'json' ? '正在导出…' : '导出脱敏 JSON' }}</button><span v-if="exportSaved" class="muted" role="status">{{ exportSaved }}</span></div>
  <p v-if="exportError" role="alert" class="error">{{ exportError }}</p><p class="muted privacy-note">报表仅包含脱敏诊断元数据；CSV 对公式前缀转义，JSON 附带完整 SHA-256 指纹。聚合统计基于保留样本，不随列表筛选变化。</p><p v-if="analytics?.source" class="muted privacy-note">窗口：最多 {{ count(analytics.source.traceRetentionLimit ?? 200) }} 条保留轨迹；补充 UTC 当日最近 {{ count(analytics.source.ledgerRecentLimit ?? 100) }} 条账本中未匹配轨迹的样本（本次 {{ count(analytics.source.ledgerSupplementCount) }} 条）。</p>
 </div>
</template>

<style scoped>
.analytics-engine{min-width:0;border-bottom:1px solid var(--yb-border);padding-bottom:24px;margin-bottom:24px;overflow-wrap:anywhere}.analytics-title{display:flex;align-items:center;justify-content:space-between;gap:14px;flex-wrap:wrap}.analytics-title .eyebrow{display:block;font-size:10px;margin-bottom:8px}.analytics-title h2{margin:0;font-size:18px;letter-spacing:-.025em}.match-count{font-size:12px;border:1px solid var(--yb-border);border-radius:999px;padding:7px 10px;background:var(--yb-bg-subtle);font-variant-numeric:tabular-nums}.query-filters{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:14px;margin-top:20px}.query-filters label{min-width:0;font-size:12px;margin:0}.query-filters select,.query-filters input{box-sizing:border-box;width:100%;font-size:12px;min-height:42px;padding:10px;max-width:100%}.query-actions,.analytics-export{display:flex;gap:10px;align-items:center;flex-wrap:wrap;margin-top:16px}.query-actions button,.analytics-export button{font-size:12px;max-width:100%}.diagnostics{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:14px;margin-top:24px}.diagnostic-card{min-width:0;border:1px solid var(--yb-border);border-radius:12px;padding:16px;background:var(--yb-bg-canvas)}.diagnostic-card h3{font-size:14px;margin:0 0 12px}.diagnostic-card .muted{font-size:11px;line-height:1.65}.tier-card,.dag-diagnostics{grid-column:1/-1}table{table-layout:fixed}table th,table td{font-size:11px;padding:10px 8px;overflow-wrap:anywhere}table th:first-child{width:16%}table code{font-size:11px}.distribution-row+.distribution-row{margin-top:14px}.distribution-row>div:first-child{display:flex;align-items:center;justify-content:space-between;gap:10px;font-size:12px}.distribution-row code{font-size:11px}.distribution-row small{display:block;font-size:11px;margin-top:5px;color:var(--yb-ink-muted)}.distribution-track{height:6px;margin-top:7px;border-radius:999px;background:var(--yb-border);overflow:hidden}.distribution-track>span{display:block;height:100%;background:var(--yb-accent);border-radius:inherit}.dag-diagnostics>div{display:flex;justify-content:space-between;align-items:center;gap:12px;font-size:12px;margin:10px 0}.dag-diagnostics strong{font-size:16px;font-variant-numeric:tabular-nums}.privacy-note{font-size:11px;margin-bottom:0}.analytics-empty{padding:16px;background:var(--yb-bg-canvas);border-radius:10px}
@media(max-width:700px){.query-filters{grid-template-columns:repeat(2,minmax(0,1fr));gap:12px}.diagnostics{grid-template-columns:1fr}.tier-card,.dag-diagnostics{grid-column:auto}.tier-card thead{display:none}.tier-card table,.tier-card tbody,.tier-card tr,.tier-card td{display:block;width:100%;box-sizing:border-box}.tier-card tr{padding:9px 0;border-bottom:1px solid var(--yb-border)}.tier-card td{display:grid;grid-template-columns:minmax(0,.85fr) minmax(0,1.15fr);gap:8px;border:0;padding:5px 0;text-align:right}.tier-card td::before{content:attr(data-label);color:var(--yb-ink-muted);text-align:left}.tier-card td:first-child{color:var(--yb-accent);font-weight:650}.diagnostic-card{padding:14px}.analytics-title h2{line-height:1.5}.analytics-export button{flex:1}.query-filters select{padding-right:4px}}
</style>
