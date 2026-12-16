<script setup>
import { ref, onMounted } from 'vue'
import { api, errorMessage } from '../workspace-api'

const targetUrl = ref('https://example.org/docs')
const actionKind = ref('CLICK')
const actionTarget = ref('#submit-btn')
const tasks = ref([])
const active = ref(null)
const note = ref('')
const error = ref('')
const caps = ref({ enabled: false, maxSteps: 8 })

async function loadAll() {
  try {
    const [c, t] = await Promise.all([api.get('/ai/browser-agent/capabilities'), api.get('/ai/browser-agent/tasks')])
    caps.value = c.data || caps.value
    tasks.value = Array.isArray(t.data) ? t.data : []
    if (!active.value && tasks.value.length) active.value = tasks.value[0]
  } catch (e) { error.value = errorMessage(e) }
}

async function createTask() {
  error.value = ''
  try {
    const { data } = await api.post('/ai/browser-agent/tasks', {
      url: targetUrl.value,
      steps: [
        { kind: 'NAVIGATE', target: targetUrl.value, valuePreview: '' },
        { kind: 'EXTRACT', target: 'table', valuePreview: '' },
        { kind: actionKind.value, target: actionTarget.value, valuePreview: 'confirm' },
      ],
    })
    tasks.value.unshift(data)
    active.value = data
  } catch (e) { error.value = errorMessage(e) }
}

async function review(approve) {
  if (!active.value) return
  error.value = ''
  try {
    const { data } = await api.post(`/ai/browser-agent/tasks/${encodeURIComponent(active.value.taskId)}/approve`, {
      stepIndex: active.value.pausedStepIndex,
      approve,
      decisionNote: note.value || (approve ? '确认执行' : '拒绝越权操作'),
    })
    active.value = data
    const idx = tasks.value.findIndex(x => x.taskId === data.taskId)
    if (idx >= 0) tasks.value[idx] = data
    note.value = ''
  } catch (e) { error.value = errorMessage(e) }
}

onMounted(() => { void loadAll() })
</script>

<template>
  <section class="panel browser-agent-panel" data-testid="browser-agent-panel" aria-label="受控浏览器操作智能体">
    <div class="row">
      <h2>受控浏览器操作智能体（Browser Use + HITL）</h2>
      <span class="badge">{{ caps.enabled ? '已开启白名单执行' : '默认关闭 (Fail-Closed)' }}</span>
    </div>
    <p class="muted">HTTPS 白名单 + SSRF 拦截；只读提取自动完成，CLICK / TYPE / SUBMIT 触发人工审批。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>

    <form class="ba-form" @submit.prevent="createTask">
      <input v-model="targetUrl" placeholder="https://example.org/docs" aria-label="目标 HTTPS URL" data-testid="ba-url" />
      <select v-model="actionKind" aria-label="交互操作类型">
        <option value="CLICK">CLICK (需审批)</option>
        <option value="TYPE">TYPE (需审批)</option>
        <option value="SUBMIT">SUBMIT (需审批)</option>
        <option value="EXTRACT">EXTRACT (仅只读提取)</option>
      </select>
      <input v-model="actionTarget" placeholder="DOM 锚点 (#btn)" aria-label="DOM 目标" />
      <button type="submit" data-testid="ba-submit">规划受控任务</button>
    </form>

    <div v-if="active" class="ba-task" data-testid="ba-active-task">
      <div class="row">
        <strong>任务状态：{{ active.status }}</strong>
        <span class="muted">{{ active.targetUrl }}</span>
      </div>
      <ol class="ba-steps">
        <li v-for="step in active.steps" :key="step.index" :class="step.status.toLowerCase()">
          <code>[{{ step.kind }}]</code> {{ step.target }} — <b>{{ step.status }}</b>
          <span v-if="step.decisionNote">（{{ step.decisionNote }}）</span>
        </li>
      </ol>
      <div v-if="active.status === 'AWAITING_HITL'" class="ba-hitl" data-testid="ba-hitl-gate">
        <p><strong>HITL 人工检查点</strong>：步骤 #{{ active.pausedStepIndex }} 为高风险交互动作，请确认后放行。</p>
        <input v-model="note" placeholder="审批备注（可选）" data-testid="ba-note" />
        <div class="ba-actions">
          <button type="button" @click="review(true)" data-testid="ba-approve">批准执行</button>
          <button type="button" class="secondary" @click="review(false)" data-testid="ba-reject">拒绝并终止</button>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.browser-agent-panel{margin-bottom:16px}
.ba-form{display:grid;grid-template-columns:2fr 1fr 1fr auto;gap:8px;margin:10px 0}
.ba-form input,.ba-form select,.ba-hitl input{border:1px solid #cbd5e1;border-radius:7px;padding:7px 9px;font-size:12px}
.ba-task{border:1px solid #dbe4ef;border-radius:10px;padding:12px;background:#f8fafc}
.ba-steps{margin:8px 0;padding-left:20px;font-size:12px}
.ba-hitl{margin-top:10px;padding:10px;border:1px solid #86efac;background:#f0fdf4;border-radius:9px;display:flex;flex-direction:column;gap:8px}
.ba-actions{display:flex;gap:8px}
@media(max-width:760px){.ba-form{grid-template-columns:1fr}}
</style>
