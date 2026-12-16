<script setup>
import { ref, onMounted } from 'vue'
import { api, errorMessage } from '../workspace-api'

const jobs = ref([])
const caps = ref({ enabled: false, maxUsdPerRunCap: 2.0 })
const name = ref('每日 Eval 黄金集回归')
const cronExpr = ref('0 2 * * *')
const targetMode = ref('eval_ab')
const maxUsdPerRun = ref(0.25)
const maxRetries = ref(3)
const error = ref('')
const notice = ref('')

async function loadJobs() {
  try {
    const [c, j] = await Promise.all([api.get('/ai/scheduler/capabilities'), api.get('/ai/scheduler/jobs')])
    caps.value = c.data || caps.value
    jobs.value = Array.isArray(j.data) ? j.data : []
  } catch (e) { error.value = errorMessage(e) }
}

async function createJob() {
  error.value = ''; notice.value = ''
  try {
    const { data } = await api.post('/ai/scheduler/jobs', {
      name: name.value, cronExpr: cronExpr.value, targetMode: targetMode.value,
      promptTemplate: '运行离线基准回归对比并推送摘要', maxUsdPerRun: maxUsdPerRun.value, maxRetries: maxRetries.value,
    })
    jobs.value.unshift(data)
    notice.value = `已创建定时任务 · 未来首次 UTC 触发：${new Date(data.nextRunsMs[0]).toISOString()}`
  } catch (e) { error.value = errorMessage(e) }
}

async function replayJob(job) {
  error.value = ''; notice.value = ''
  try {
    const { data } = await api.post(`/ai/scheduler/jobs/${encodeURIComponent(job.jobId)}/replay`, {})
    const idx = jobs.value.findIndex(j => j.jobId === data.jobId)
    if (idx >= 0) jobs.value[idx] = data
    notice.value = `已激活死信任务 ${data.name}`
  } catch (e) { error.value = errorMessage(e) }
}

onMounted(() => { void loadJobs() })
</script>

<template>
  <section class="panel scheduler-card" data-testid="autonomous-jobs-card" aria-label="后台定时与 Webhook 智能体">
    <div class="telemetry-heading">
      <div><span class="telemetry-eyebrow">AUTONOMOUS SCHEDULER &amp; DLQ</span><h2>Cron 定时与 Webhook 自治任务</h2></div>
      <span class="engine-status" :class="{ enabled: caps.enabled }"><i></i>{{ caps.enabled ? '调度器在线' : '默认关闭 (Fail-Closed)' }}</span>
    </div>
    <p class="muted">支持 5 字段 Cron 触发、HMAC-SHA256 防重放 Webhook、单次 USD 预算熔断与死信重放。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="notice" role="status">{{ notice }}</p>

    <form class="sched-form" @submit.prevent="createJob">
      <input v-model="name" placeholder="任务名称" required data-testid="sched-name" />
      <input v-model="cronExpr" placeholder="*/30 * * * *" required data-testid="sched-cron" />
      <select v-model="targetMode">
        <option value="eval_ab">Eval A/B 回归</option>
        <option value="deep_research">深度研究追踪</option>
        <option value="work_dag">Work DAG 摘要</option>
      </select>
      <input type="number" step="0.05" min="0.01" max="2" v-model.number="maxUsdPerRun" aria-label="单次 USD 上限" />
      <button type="submit" data-testid="sched-create">创建自治任务</button>
    </form>

    <div v-if="jobs.length" class="sched-list">
      <div v-for="job in jobs" :key="job.jobId" class="sched-item" data-testid="sched-job-row">
        <div>
          <strong>{{ job.name }}</strong>
          <small>Cron: <code>{{ job.cronExpr }}</code> · 预算上限 ${{ job.maxUsdPerRun }} · 状态 <b>{{ job.state }}</b> · 已用 ${{ job.spentUsdTotal }}</small>
          <small v-if="job.nextRunsMs?.length">下 2 次预测 (UTC): {{ job.nextRunsMs.slice(0, 2).map(t => new Date(t).toISOString().slice(0, 16) + 'Z').join(' / ') }}</small>
          <small v-if="job.deadLetterReason" class="error">DLQ 原因：{{ job.deadLetterReason }}</small>
        </div>
        <button v-if="job.state === 'DEAD_LETTER'" type="button" class="secondary" @click="replayJob(job)" data-testid="sched-replay">重放死信</button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.sched-form{display:grid;grid-template-columns:2fr 1fr 1fr .8fr auto;gap:8px;margin:12px 0}
.sched-form input,.sched-form select{border:1px solid #cbd5e1;border-radius:7px;padding:7px 9px;font-size:12px}
.sched-list{display:flex;flex-direction:column;gap:8px;margin-top:10px}
.sched-item{display:flex;justify-content:space-between;align-items:center;gap:10px;border:1px solid #e2e8f0;border-radius:10px;padding:10px;background:#f8fafc}
.sched-item>div{display:flex;flex-direction:column;gap:4px;min-width:0}
@media(max-width:760px){.sched-form{grid-template-columns:1fr}}
</style>
