<script setup>
import { ref, onMounted } from 'vue'
import { api, errorMessage } from '../workspace-api'
import { downloadBlob } from '../downloads'

const topic = ref('HMMEM 分层记忆 vs 平铺检索消融对比')
const sourceA = ref('LoCoMo 测试中 HMMEM 达到 90.45%，延迟为 21 ms [1]。')
const sourceB = ref('对比报告称 HMMEM 延迟为 42 ms [2]。')
const draftSynthesis = ref('HMMEM 在 LoCoMo 达到 90.45%，延迟为 21 ms [1]。')
const session = ref(null)
const sessions = ref([])
const busy = ref(false)
const error = ref('')

async function loadSessions() {
  try {
    const { data } = await api.get('/ai/research/sessions')
    sessions.value = Array.isArray(data) ? data : []
    if (!session.value && sessions.value.length) session.value = sessions.value[0]
  } catch (e) { error.value = errorMessage(e) }
}

async function runResearch() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const { data } = await api.post('/ai/research/sessions', {
      topic: topic.value,
      subQueries: [topic.value + ' 指标验证', topic.value + ' 跨文档矛盾排查'],
      sources: [
        { id: 's1', source: 'Benchmark-A', text: sourceA.value, untrusted: false },
        { id: 's2', source: 'External-B', text: sourceB.value, untrusted: true },
      ],
      draftSynthesis: draftSynthesis.value,
      maxDepth: 2,
      maxBranches: 4,
    })
    session.value = data
    sessions.value.unshift(data)
  } catch (e) {
    error.value = errorMessage(e)
  } finally {
    busy.value = false
  }
}

async function exportDoc(fmt) {
  if (!session.value) return
  try {
    const { data } = await api.get(`/ai/research/sessions/${encodeURIComponent(session.value.sessionId)}/export`, {
      params: { format: fmt },
      responseType: 'blob',
    })
    downloadBlob(data, `research-${session.value.sessionId.slice(0, 8)}.${fmt}`)
  } catch (e) { error.value = errorMessage(e) }
}

onMounted(() => { void loadSessions() })
</script>

<template>
  <section class="deep-research-panel" data-testid="deep-research-panel" aria-label="深度研究引擎">
    <header class="dr-head">
      <div>
        <small>DEEP RESEARCH ENGINE · CLAIM-VERIFIED</small>
        <h2>多轮研究树 &amp; 跨来源证据矩阵</h2>
      </div>
      <span v-if="session" class="dr-score" data-testid="dr-faithfulness">忠实度 {{ Math.round((session.faithfulnessScore || 0) * 100) }}% · 跨源矛盾 {{ session.crossSourceContradictions }}</span>
    </header>
    <p v-if="error" class="dr-error" role="alert">{{ error }}</p>

    <form class="dr-form" @submit.prevent="runResearch">
      <input v-model="topic" placeholder="研究主题" required data-testid="dr-topic" />
      <textarea v-model="sourceA" rows="2" placeholder="来源 A（可信）"></textarea>
      <textarea v-model="sourceB" rows="2" placeholder="来源 B（外源注入过滤与矛盾比对）"></textarea>
      <textarea v-model="draftSynthesis" rows="2" placeholder="综合结论草稿（含 [1] 引用标注）"></textarea>
      <button type="submit" :disabled="busy" data-testid="dr-run-btn">{{ busy ? '研究中…' : '运行深度研究并生成证据矩阵' }}</button>
    </form>

    <div v-if="session" class="dr-result" data-testid="dr-result">
      <div class="dr-tree">
        <div v-for="node in session.tree" :key="node.nodeId" class="dr-node">
          <b>L{{ node.depth }} · {{ node.subQuery }}</b>
          <small>{{ node.findingSummary }}</small>
        </div>
      </div>

      <div class="dr-matrix-wrap">
        <table class="dr-matrix" data-testid="dr-matrix">
          <thead><tr><th>声明 Claim</th><th>引用</th><th>状态</th><th>支撑度</th></tr></thead>
          <tbody>
            <tr v-for="(row, i) in session.evidenceMatrix" :key="i">
              <td>{{ row.claim }}</td>
              <td><code>{{ (row.citationIds || []).join(',') || '—' }}</code></td>
              <td><span class="dr-badge" :class="row.status.toLowerCase()">{{ row.status }}</span></td>
              <td>{{ Number(row.supportScore || 0).toFixed(2) }}</td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="dr-exports">
        <button type="button" @click="exportDoc('md')" data-testid="dr-export-md">导出 Markdown</button>
        <button type="button" @click="exportDoc('docx')">导出 Word (.docx)</button>
        <button type="button" @click="exportDoc('pdf')">导出 PDF (.pdf)</button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.deep-research-panel{border:1px solid #d8e4ec;border-radius:14px;background:#fff;padding:18px;display:flex;flex-direction:column;gap:12px}
.dr-head{display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap}
.dr-head small{font-size:10px;color:#0f766e;font-weight:700;letter-spacing:.7px}
.dr-head h2{margin:2px 0 0;font-size:18px;color:#0f172a}
.dr-score{font-size:12px;background:#ecfdf5;color:#047857;padding:5px 10px;border-radius:999px;font-weight:600}
.dr-form{display:flex;flex-direction:column;gap:8px}
.dr-form input,.dr-form textarea{border:1px solid #cbd5e1;border-radius:8px;padding:8px;font-size:12px;color:#0f172a}
.dr-form button,.dr-exports button{border:0;background:#0f766e;color:#fff;border-radius:8px;padding:8px 14px;font-size:12px;font-weight:600;cursor:pointer}
.dr-tree{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:8px}
.dr-node{border:1px solid #e2e8f0;background:#f8fafc;border-radius:9px;padding:10px;display:flex;flex-direction:column;gap:4px;font-size:12px}
.dr-matrix-wrap{overflow-x:auto}
.dr-matrix{width:100%;border-collapse:collapse;font-size:12px}
.dr-matrix th,.dr-matrix td{padding:8px;border-bottom:1px solid #e2e8f0;text-align:left}
.dr-badge{padding:2px 7px;border-radius:999px;font-size:11px;font-weight:600;background:#f1f5f9}
.dr-badge.supported{background:#dcfce7;color:#166534}
.dr-badge.contradicted{background:#fee2e2;color:#991b1b}
.dr-exports{display:flex;gap:8px;flex-wrap:wrap}
.dr-error{margin:0;padding:8px;border-radius:8px;background:#fef2f2;color:#b91c1c;font-size:12px}
</style>
