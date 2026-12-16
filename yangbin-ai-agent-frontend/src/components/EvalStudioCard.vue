<script setup>
import { computed, onBeforeUnmount, ref } from 'vue'
import { api } from '../workspace-api'

const policies = { STANDARD: '标准策略', ECONOMY: '经济路由', CASCADE: '级联重试', STRICT: '严格引用', AUDIT_ONLY: '仅审计，不拦截' }
const labels = { PROMOTE: '建议晋级', REJECT_REGRESSION: '拒绝回归', INCONCLUSIVE: '证据不足' }
const datasets = ref([]), runs = ref([]), datasetId = ref(''), selectedRun = ref('')
const baselineConfig = ref('STANDARD'), candidateConfig = ref('ECONOMY')
const busy = ref(false), error = ref(''), expanded = ref(false)
const history = computed(() => runs.value.filter(r => r.datasetId === datasetId.value))
const run = computed(() => history.value.find(r => r.runId === selectedRun.value) ?? history.value[0])
const report = computed(() => run.value?.report)
const control = new AbortController()
const options = { signal: control.signal }
onBeforeUnmount(() => control.abort())

async function request(action) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await action() }
  catch (e) {
    error.value = ({ 400: '请检查配置，或确认已有成功或失败的 Trace。', 401: '请重新登录。',
      403: '无权访问评测数据。', 404: '评测集已不可用，请重新展开面板。', 504: '回放超时，未保存部分结果。' })[e.response?.status]
      || '评测请求未完成，请稍后重试。'
  } finally { busy.value = false }
}
function toggle(event) {
  expanded.value = event.target.open
  if (!expanded.value) return
  request(async () => {
    const [sets, logs] = await Promise.all([api.get('/ai/eval/datasets', options), api.get('/ai/eval/runs', options)])
    datasets.value = sets.data
    runs.value = logs.data
    if (!sets.data.some(s => s.datasetId === datasetId.value)) datasetId.value = sets.data[0]?.datasetId ?? ''
  })
}
function freeze() {
  request(async () => {
    const { data } = await api.post('/ai/eval/datasets/freeze', {}, options)
    datasets.value.unshift(data)
    datasetId.value = data.datasetId
    selectedRun.value = ''
  })
}
function replay() {
  request(async () => {
    const { data } = await api.post('/ai/eval/runs/ab', {
      datasetId: datasetId.value, baselineConfig: baselineConfig.value, candidateConfig: candidateConfig.value
    }, options)
    runs.value.unshift(data.info)
    selectedRun.value = data.info.runId
  })
}
const stamp = ms => new Date(ms).toLocaleString('zh-CN', { hour12: false })
const rows = [
  ['通过率', m => `${(100 * m.passRate).toFixed(1)}%`],
  ['引用违规', m => m.citationViolations], ['安全命中', m => m.securityHits],
  ['P95 TTFT', m => `${m.p95TtftMs} ms`], ['估算成本', m => `$${m.estimatedUsd.toFixed(6)}`]
]
const intervals = computed(() => [
  ['通过率差', report.value.passRateDelta, 100, ' pp'], ['成本变化', report.value.costDeltaPct, 1, '%']
].map(([name, ci, scale, unit]) => {
  const format = x => `${x > 0 ? '+' : ''}${(x * scale).toFixed(2)}${unit}`
  const item = { name, value: ci ? format(ci.value) : '基线为零', bounds: '无法估计区间' }
  if (ci?.ciLow == null || ci.ciHigh == null) return item
  // Independently scaled, symmetric around zero. Keep a point visible for degenerate intervals.
  const extent = Math.max(Math.abs(ci.ciLow), Math.abs(ci.ciHigh), Math.abs(ci.value), 1e-9)
  const pos = x => 50 + 46 * x / extent
  return { ...item, bounds: `[${format(ci.ciLow)}, ${format(ci.ciHigh)}]`,
    bar: { left: `${pos(ci.ciLow)}%`, width: `${pos(ci.ciHigh) - pos(ci.ciLow)}%` }, point: `${pos(ci.value)}%` }
}))
</script>

<template>
  <details class="eval-studio" data-testid="eval-studio" @toggle="toggle">
    <summary>在线 A/B 回放评测台</summary>
    <div v-if="expanded" class="body" :aria-busy="busy">
      <p>仅使用当前账号最近至多 200 条已成功或失败的脱敏 Trace。离线规则模拟，不调用模型，不会自动发布策略。</p>
      <div class="controls">
        <div class="sets">
          <b>冻结评测集 · SHA-256</b>
          <p v-if="!datasets.length && !busy">暂无评测集，请先冻结 Trace。</p>
          <div v-else-if="datasets.length" class="choices">
            <label v-for="s in datasets" :key="s.datasetId" :class="{ chosen: s.datasetId === datasetId }">
              <input type="radio" v-model="datasetId" :value="s.datasetId" :disabled="busy" @change="selectedRun = ''">
              <span><strong>{{ s.datasetSha256.slice(0, 12) }} · n={{ s.n }}</strong><small>{{ stamp(s.frozenAt) }} · {{ s.source === 'TRACE' ? 'Trace' : '导入' }}</small></span>
            </label>
          </div>
          <button class="secondary" :disabled="busy" @click="freeze">冻结当前 Trace 为评测集</button>
        </div>
        <div class="config">
          <label>Baseline<select aria-label="Baseline" v-model="baselineConfig" :disabled="busy"><option v-for="(title, key) in policies" :key="key" :value="key">{{ title }}</option></select></label>
          <label>Candidate<select aria-label="Candidate" v-model="candidateConfig" :disabled="busy"><option v-for="(title, key) in policies" :key="key" :value="key">{{ title }}</option></select></label>
          <button :disabled="busy || !datasetId" @click="replay">启动离线 A/B 评测</button>
        </div>
      </div>
      <p v-if="busy" role="status">正在处理…</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <article v-if="run" aria-live="polite">
        <div class="heading">
          <label>回放记录 · n={{ run.sampleCount }}
            <select aria-label="回放记录" :value="run.runId" :disabled="busy" @change="selectedRun = $event.target.value">
              <option v-for="r in history" :key="r.runId" :value="r.runId">{{ stamp(r.completedAt) }} · {{ labels[r.report.verdict] }}</option>
            </select>
          </label>
          <strong data-testid="eval-verdict" :class="['badge', report.verdict]">{{ labels[report.verdict] }} · {{ report.verdict }}</strong>
        </div>
        <table aria-label="离线回放指标对比">
          <thead><tr><th scope="col">指标</th><th scope="col">Baseline<small>{{ policies[run.baselineConfig] }}</small></th><th scope="col">Candidate<small>{{ policies[run.candidateConfig] }}</small></th></tr></thead>
          <tbody><tr v-for="[name, format] in rows" :key="name"><th scope="row">{{ name }}</th><td>{{ format(report.baseline) }}</td><td>{{ format(report.candidate) }}</td></tr></tbody>
        </table>
        <h3>Paired Bootstrap · 95% CI</h3>
        <div class="intervals">
          <div v-for="item in intervals" :key="item.name" class="interval">
            <b>{{ item.name }} {{ item.value }}</b>
            <div v-if="item.bar" class="axis" aria-hidden="true"><i :style="item.bar"></i><em :style="{left: item.point}"></em></div>
            <span>{{ item.bounds }}</span>
          </div>
        </div>
        <p class="test">McNemar 双侧 p-value <b>{{ Number(report.mcnemarP.toPrecision(5)) }}</b> · 退步 {{ report.b }} / 改善 {{ report.c }}</p>
        <p>差值为候选减基线，pp 为百分点；各条独立缩放，中线为零。安全命中指已拦截风险，减少或新增引用违规即否决。至少 10 例才可晋级。</p>
        <p>成本按模拟单价计算，缺失 Token 不计入估算；缺失 TTFT 以耗时代替。结果不代表实际账单或模型准确率。</p>
      </article>
    </div>
  </details>
</template>

<style scoped>
.eval-studio { min-width:0; margin-bottom:20px; border:1px solid var(--yb-border); border-radius:16px; background:var(--yb-bg-surface); color:var(--yb-ink); overflow-wrap:anywhere; font-size:14px; line-height:1.55; font-variant-numeric:tabular-nums }
.eval-studio * { box-sizing:border-box; min-width:0 }
summary { padding:20px 24px; font-size:17px; font-weight:700; cursor:pointer }
.body { padding:0 24px 22px }
p,small { display:block; margin:0; color:var(--yb-ink-muted); font-weight:400 }
small { font-size:12px }
.controls,.intervals,.config { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:14px; align-items:end }
.controls { margin-top:16px; align-items:stretch }
.config,.sets { display:grid; gap:10px; align-content:space-between; background:var(--yb-bg-subtle); border:1px solid var(--yb-border); border-radius:12px; padding:16px }
.config button { grid-column:1/-1 }
.choices { max-height:156px; overflow-y:auto }
.choices label { display:flex; align-items:center; gap:10px; padding:6px; border-radius:8px; cursor:pointer }
.chosen { background:#e4ebff; color:#1b337a }
.chosen small { color:#344569 }
.choices input { width:16px; height:16px; flex:none; margin:0 }
label { font-weight:600 }
select,button { display:block; width:100%; padding:10px; font:inherit; border-radius:9px; white-space:normal; height:auto; min-height:44px }
select { margin-top:6px; color:var(--yb-ink); background:var(--yb-bg-surface); border:1px solid var(--yb-border) }
button { background:#3949b7; color:white; border:1px solid #3949b7; font-weight:600; cursor:pointer }
button.secondary { background:#fff; color:#2f3f9e }
button:disabled { opacity:.65; cursor:not-allowed }
button:enabled:hover { box-shadow:inset 0 0 0 2px #8999ef }
article { margin-top:22px; border-top:1px solid var(--yb-border); padding-top:18px }
.heading { display:flex; flex-wrap:wrap; align-items:center; gap:12px; justify-content:space-between }
.heading label { max-width:100% }
.badge { border-radius:8px; padding:8px 12px; background:#e8ebef; color:#334155; font-size:13px }
.PROMOTE { color:#075334; background:#d2f8e4 }
.REJECT_REGRESSION,[role=alert] { color:#921b27; background:#ffe1e4 }
table { border-collapse:collapse; width:100%; table-layout:fixed; margin-top:16px }
th,td { padding:8px; border-bottom:1px solid var(--yb-border); text-align:right; white-space:normal }
th:first-child { text-align:left; width:29% }
thead { background:var(--yb-bg-subtle) }
h3 { margin:20px 0 10px; font-size:15px }
.interval { border:1px solid var(--yb-border); border-radius:10px; padding:12px }
.axis { position:relative; margin:15px 0; height:6px; background:#ced6e4; border-radius:5px }
.axis::before,.axis i,.axis em { content:''; position:absolute; background:#495ad4; border-radius:5px }
.axis::before { left:50%; top:-5px; height:16px; width:2px; background:#596279 }
.axis i { height:100%; min-width:2px }
.axis em { top:-3px; width:12px; height:12px; transform:translateX(-50%); border:2px solid white; box-shadow:0 0 0 1px #3742ab }
.body p:not(:first-child) { margin-top:10px; font-size:13px }
.body p.test { color:var(--yb-ink); font-size:14px }
@media(max-width:950px) { .controls { grid-template-columns:minmax(0,1fr) } }
@media(max-width:620px) {
  summary { padding:16px; font-size:16px }
  .body { padding:0 12px 16px }
  .sets,.config { padding:12px }
  .config,.intervals { grid-template-columns:minmax(0,1fr) }
  .heading label { width:100% }
  th,td { padding:8px 2px; font-size:12px }
  .badge { font-size:12px }
}
</style>