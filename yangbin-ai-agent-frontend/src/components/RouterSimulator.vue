<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { api } from '../workspace-api'
import { auth } from '../auth'

const props = defineProps({ refreshVersion: Number })
const budgetMode = ref('balanced'), confidenceThreshold = ref(0.7), includeMultimodal = ref(false), windowDays = ref(7)
const result = ref(null), loading = ref(false), error = ref('')
const modes = { economy: '省钱', balanced: '均衡', quality: '高质量' }
const scenarios = { always_pro: '全 Pro 基线', always_flash: '全 Flash 基线', current_observed: '当前实际观测', simulated_policy: '模拟路由策略' }
const tiers = { local: '本地', flash: 'Flash', pro: 'Pro', mm_ocr_text: 'OCR 文本', mm_local_vlm: '本地视觉', mm_cloud_vlm: '云端视觉', abstain: '安全回退', unknown: '未知' }
const disclaimer = '基于当前账号留存脱敏轨迹与冻结参考单价的离线预演，非供应商实时账单，不替代真实线上灰度'
const finite = value => typeof value === 'number' && Number.isFinite(value) && value >= 0
const count = value => Number.isSafeInteger(value) && value >= 0 ? value.toLocaleString('zh-CN') : '未知'
const money = value => finite(value) ? `$${value.toFixed(6)}` : '未知'
const reports = computed(() => Object.keys(scenarios).map(id => result.value?.scenarios?.find(item => item.id === id)).filter(Boolean))
const tierRows = item => Object.entries(tiers).map(([key, label]) => ({ key, label, count: finite(item.tierDistribution?.[key]) ? item.tierDistribution[key] : 0 })).filter(row => row.count > 0)
const tierPercent = (item, row) => item.sampleCount > 0 ? Math.min(100, row.count / item.sampleCount * 100) : 0
let epoch = 0, closed = false
function reset() { epoch++; result.value = null; error.value = ''; loading.value = false }
watch([budgetMode, confidenceThreshold, includeMultimodal, windowDays, () => auth.user?.id, () => props.refreshVersion], reset)
async function simulate() {
  if (loading.value || !auth.user?.id) return
  const token = ++epoch, owner = auth.user.id
  loading.value = true; error.value = ''; result.value = null
  try {
    const { data } = await api.post('/ai/governance/router/simulate', { budgetMode: budgetMode.value, confidenceThreshold: Number(confidenceThreshold.value), includeMultimodal: includeMultimodal.value, windowDays: Number(windowDays.value) })
    if (closed || token !== epoch || owner !== auth.user?.id) return
    if (data?.schemaVersion !== 'router-simulator-v1' || !Number.isSafeInteger(data.sampleCount) || data.sampleCount < 0 || !Array.isArray(data.scenarios) || Object.keys(scenarios).some(id => data.scenarios.filter(item => item?.id === id).length !== 1)) throw new Error('Invalid simulator response')
    result.value = data
  } catch {
    if (!closed && token === epoch && owner === auth.user?.id) error.value = '预演暂不可用，请稍后重试。未生成费用或延迟结论。'
  } finally { if (token === epoch) loading.value = false }
}
onBeforeUnmount(() => { closed = true; epoch++ })
</script>

<template>
  <section class="router-simulator" data-testid="router-simulator" :aria-busy="loading">
    <div class="sim-heading"><div><span class="sim-eyebrow">OFFLINE ROUTING LAB</span><h2>路由成本与 SLA 预演</h2></div><span class="sim-badge">当前账号 · 离线模拟</span></div>
    <p class="sim-description">调节策略，比较四种路由方案。只使用留存轨迹中的已知数据，缺失用量保留为未知。</p>
    <form class="sim-controls" @submit.prevent="simulate">
      <label>预算模式<select v-model="budgetMode" aria-label="预算模式"><option v-for="(label, mode) in modes" :key="mode" :value="mode">{{ label }}</option></select></label>
      <label class="sim-confidence"><span>路由置信度阈值 <output>{{ Number(confidenceThreshold).toFixed(2) }}</output></span><input v-model.number="confidenceThreshold" aria-label="路由置信度阈值" type="range" min="0" max="1" step="0.05" /></label>
      <label>轨迹时间窗口<select v-model.number="windowDays" aria-label="轨迹时间窗口"><option :value="1">最近 1 天</option><option :value="7">最近 7 天</option><option :value="14">最近 14 天</option><option :value="30">最近 30 天</option></select></label>
      <label class="sim-checkbox"><input v-model="includeMultimodal" type="checkbox" />纳入多模态轨迹</label>
      <button type="submit" :disabled="loading || !auth.user?.id">{{ loading ? '正在预演…' : '运行离线预演' }}</button>
    </form>
    <p v-if="error" role="alert" class="sim-error">{{ error }}</p>
    <p v-if="!result && !error" class="sim-empty" role="status">{{ loading ? '正在读取当前账号的留存轨迹…' : '选择参数并运行预演；尚未生成模拟结果。' }}</p>
    <template v-if="result">
      <div class="sim-scope" data-testid="simulator-usage-scope" role="status">
        <strong>本次窗口：{{ result.windowDays }} 天 · {{ modes[result.budgetMode] }} · 阈值 {{ Number(result.confidenceThreshold).toFixed(2) }}</strong>
        <span>留存样本 {{ count(result.sampleCount) }} 条；已知 usage {{ count(result.knownUsageCount) }} 条；未知 usage {{ count(result.unknownUsageCount) }} 条。</span>
        <span>未知模型 {{ count(result.unknownModelCount) }} 条；缺失置信度 {{ count(result.missingConfidenceCount) }} 条；四方案共同可比样本 {{ count(result.comparableSampleCount) }} 条。</span>
      </div>
      <p v-if="result.sampleCount === 0" class="sim-empty" data-testid="simulator-empty">当前账号在所选时间窗口内没有可用留存轨迹。暂无费用、节省比例或 SLA 估计；这不代表零费用或零延迟。</p>
      <div v-else class="sim-scenarios">
        <article v-for="item in reports" :key="item.id" class="sim-scenario" :class="{ 'sim-policy': item.id === 'simulated_policy' }" data-testid="simulator-scenario" :data-scenario="item.id">
          <h3>{{ scenarios[item.id] }}</h3><code>{{ item.id }}</code>
          <div class="sim-cost"><span>全量估算费用（USD）</span><strong>{{ money(item.estimatedUsd) }}</strong><small v-if="item.estimatedUsd == null">存在未知费用或无可计价样本</small></div>
          <p class="sim-subtotal">已知费用小计：<b>{{ money(item.estimatedKnownUsd) }}</b><br />可计价 {{ count(item.knownCostCount) }} 条 / 未知费用 {{ count(item.unknownCostCount) }} 条</p>
          <p class="sim-savings">相对全 Pro 节省 <strong>{{ typeof item.estimatedSavingsPctVsPro === 'number' && Number.isFinite(item.estimatedSavingsPctVsPro) ? `${item.estimatedSavingsPctVsPro.toFixed(1)}%` : '不可比较' }}</strong><small>仅共同可比子集 {{ count(item.comparableSampleCount) }} 条，非全量节省</small></p>
          <div class="sim-distribution" aria-label="档位分布">
            <div class="sim-tier-bar" aria-hidden="true"><span v-for="row in tierRows(item)" :key="row.key" :data-tier="row.key" :style="{ width: tierPercent(item, row) + '%' }"></span></div>
            <ul><li v-for="row in tierRows(item)" :key="row.key"><i :data-tier="row.key"></i>{{ row.label }} {{ count(row.count) }} <span>{{ tierPercent(item, row).toFixed(1) }}%</span></li></ul>
          </div>
          <p class="sim-latency"><span>{{ item.id === 'current_observed' ? '实测端到端 P50' : '经验估算 P50（非因果 SLA）' }}</span><strong>{{ finite(item.estimatedP50LatencyMs) ? `${item.estimatedP50LatencyMs.toLocaleString('zh-CN')} ms` : '暂无可用估计' }}</strong><small>{{ item.id === 'current_observed' ? '实测' : '有经验映射的' }}延迟样本 {{ count(item.latencySampleCount) }} 条；{{ item.id === 'current_observed' ? '仅留存完成轨迹的观测值' : finite(item.estimatedP50LatencyMs) ? '当前账号同模型、同模态历史 P50 映射' : '缺少目标模型同模态时延样本' }}</small></p>
        </article>
      </div>
      <p class="sim-method" data-testid="simulator-method">计价口径：冻结参考单价 × 已知输入／输出 Token；未知 usage 不按零计费。节省比例仅比较文本、已知用量且当前模型可识别的共同子集。全 Pro／全 Flash 将纳入的多模态按相同 Token 重计价，不保证视觉能力、额外费用或真实 Token 数不变；模拟策略保留多模态原档位和模型。缺失置信度保守回退 Pro。经验延迟按当前账号窗口内成功轨迹的同模型、同模态 P50 映射，缺少任何目标样本池则不输出整体估计；这是相关性估算，不能承诺真实 SLA。</p>
    </template>
    <p class="sim-disclaimer" data-testid="simulator-disclaimer">{{ disclaimer }}</p>
  </section>
</template>

<style scoped>
.router-simulator{min-width:0;margin-bottom:20px;padding:24px;border:1px solid var(--yb-border);border-radius:16px;background:var(--yb-bg-surface);overflow-wrap:anywhere}.sim-heading{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}.sim-eyebrow{display:block;font-size:10px;letter-spacing:.12em;color:var(--yb-accent);margin-bottom:8px}.sim-heading h2{font-size:17px;margin:0;color:var(--yb-ink)}.sim-badge{font-size:11px;padding:6px 10px;border-radius:999px;border:1px solid var(--yb-border);color:var(--yb-ink-muted)}.sim-description,.sim-method{font-size:12px;color:var(--yb-ink-muted);line-height:1.8}.sim-controls{display:grid;grid-template-columns:minmax(100px,1fr) minmax(130px,1.4fr) minmax(100px,1fr);gap:16px;margin-top:20px;align-items:end}.sim-controls label{display:flex;flex-direction:column;gap:9px;min-width:0;font-size:12px;color:var(--yb-ink-secondary)}.sim-controls select{width:100%;box-sizing:border-box;min-width:0;background:var(--yb-bg-canvas);color:var(--yb-ink);border:1px solid var(--yb-border-strong);border-radius:8px;padding:10px}.sim-confidence>span{display:flex;justify-content:space-between;gap:8px}.sim-confidence output{color:var(--yb-accent);font-variant-numeric:tabular-nums}.sim-confidence input{width:100%;margin:8px 0;accent-color:var(--yb-accent);min-width:0}.sim-controls .sim-checkbox{flex-direction:row;align-items:center;grid-column:1 / 3;align-self:center}.sim-checkbox input{width:16px;height:16px;accent-color:var(--yb-accent);flex-shrink:0}.sim-controls button{border:0;border-radius:8px;color:white;background:var(--yb-accent);padding:11px 14px;font-size:12px;cursor:pointer}.sim-controls button:disabled{opacity:.55;cursor:default}.sim-controls :focus-visible{outline:3px solid var(--yb-accent-ring);outline-offset:2px}.sim-empty{font-size:13px;color:var(--yb-ink-muted);padding:16px;background:var(--yb-bg-canvas);border-radius:10px;line-height:1.8}.sim-error{font-size:13px;color:#a92e2e}.sim-scope{display:grid;gap:6px;margin:20px 0;font-size:12px;line-height:1.7;color:var(--yb-ink-secondary)}.sim-scope strong{font-size:12px;color:var(--yb-ink)}.sim-scenarios{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:12px}.sim-scenario{min-width:0;padding:16px;border:1px solid var(--yb-border);border-radius:12px;background:var(--yb-bg-canvas)}.sim-scenario.sim-policy{border-color:var(--yb-router-flash-border);background:var(--yb-accent-soft)}.sim-scenario h3{font-size:14px;color:var(--yb-ink);margin:0 0 6px}.sim-scenario code{font-size:10px;color:var(--yb-ink-muted);overflow-wrap:anywhere}.sim-cost{margin-top:20px}.sim-cost>span,.sim-latency>span{display:block;font-size:11px;color:var(--yb-ink-muted)}.sim-cost strong{display:block;color:var(--yb-ink);font-size:22px;letter-spacing:-.04em;margin:8px 0;font-variant-numeric:tabular-nums}.sim-scenario small{display:block;color:var(--yb-ink-muted);font-size:10px;line-height:1.7}.sim-subtotal{font-size:11px;color:var(--yb-ink-secondary);line-height:1.9}.sim-savings{font-size:11px;margin:16px 0;color:var(--yb-ink-secondary);line-height:1.8}.sim-savings strong{font-size:16px;display:block;color:var(--yb-accent)}.sim-tier-bar{display:flex;height:8px;border-radius:8px;background:var(--yb-border);overflow:hidden}.sim-tier-bar>span{height:100%;flex-shrink:0}.sim-distribution ul{display:grid;gap:6px;list-style:none;padding:0;margin:10px 0;font-size:10px;color:var(--yb-ink-secondary)}.sim-distribution li{display:flex;align-items:center;gap:5px}.sim-distribution li>span{margin-left:auto}.sim-distribution i{width:6px;height:6px;border-radius:50%;flex-shrink:0}[data-tier]{background:#94a3b8}[data-tier=local],[data-tier=mm_ocr_text]{background:#10b981}[data-tier=flash],[data-tier=mm_local_vlm]{background:#4f80db}[data-tier=pro],[data-tier=mm_cloud_vlm]{background:#8b5cf6}.sim-latency{border-top:1px solid var(--yb-border);padding-top:12px;margin:14px 0 0;line-height:1.8}.sim-latency strong{display:block;font-size:13px;color:var(--yb-ink);font-variant-numeric:tabular-nums}.sim-method{margin:18px 0 0}.sim-disclaimer{padding-top:16px;margin:18px 0 0;border-top:1px solid var(--yb-border);font-size:11px;line-height:1.8;color:var(--yb-ink-secondary)}
@media(max-width:1100px){.sim-scenarios{grid-template-columns:repeat(2,minmax(0,1fr))}}@media(max-width:600px){.router-simulator{padding:18px}.sim-controls{grid-template-columns:1fr}.sim-controls .sim-checkbox{grid-column:auto}.sim-scenarios{grid-template-columns:1fr}.sim-cost strong{font-size:24px}.sim-heading h2{line-height:1.5}.sim-controls button{width:100%}}
</style>
