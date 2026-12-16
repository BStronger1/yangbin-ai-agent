<script setup>
import { ref, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import axios from 'axios'

const route = useRoute()
const loading = ref(true)
const error = ref('')
const snapshot = ref(null)

onMounted(async () => {
  try {
    const token = encodeURIComponent(String(route.params.token || ''))
    const { data } = await axios.get(`/api/ai/public/snapshots/${token}`)
    snapshot.value = data
  } catch (e) {
    error.value = e.response?.data?.message || '该公开只读快照不存在、已过期或已被撤销。'
  } finally {
    loading.value = false
  }
})
</script>

<template>
  <main class="public-snap-page" data-testid="public-snapshot-page">
    <div class="snap-container">
      <header class="snap-topbar">
        <span class="snap-pill">READ-ONLY PII-REDACTED SNAPSHOT</span>
        <span class="snap-brand">Yangbin AI Agent · Trace / Eval Snapshot</span>
      </header>
      <p v-if="loading" class="snap-status">正在验证只读快照…</p>
      <div v-else-if="error" class="snap-error" role="alert" data-testid="public-snap-error">{{ error }}</div>
      <article v-else class="snap-card" data-testid="public-snap-card">
        <h1>{{ snapshot.title }}</h1>
        <p class="snap-meta">
          <span>已自动脱敏 {{ snapshot.piiRedactedCount }} 项 PII</span>
          <span>有效期至：{{ new Date(snapshot.expiresAtMs).toISOString().slice(0, 16) }}Z</span>
        </p>
        <p class="snap-summary" data-testid="public-snap-summary">{{ snapshot.summary }}</p>
        <div v-if="snapshot.metrics && Object.keys(snapshot.metrics).length" class="snap-metrics">
          <div v-for="(val, key) in snapshot.metrics" :key="key" class="snap-metric">
            <small>{{ key }}</small>
            <strong>{{ val }}</strong>
          </div>
        </div>
        <div v-if="snapshot.traces?.length" class="snap-traces">
          <h2>执行轨迹摘要</h2>
          <div v-for="(tr, idx) in snapshot.traces" :key="idx" class="snap-trace-row">
            <code>{{ tr.step }} · {{ tr.stage }}</code>
            <span>{{ tr.summary }}</span>
            <small>{{ tr.latencyMs }} ms</small>
          </div>
        </div>
      </article>
    </div>
  </main>
</template>

<style scoped>
.public-snap-page{min-height:100vh;background:#f4f7fb;padding:32px 16px;color:#0f172a}
.snap-container{max-width:820px;margin:0 auto}
.snap-topbar{display:flex;justify-content:space-between;align-items:center;gap:12px;flex-wrap:wrap;margin-bottom:16px}
.snap-pill{background:#dbeafe;color:#1d4ed8;padding:4px 10px;border-radius:999px;font-size:11px;font-weight:700}
.snap-brand{font-size:13px;color:#475569;font-weight:600}
.snap-card,.snap-error{background:#fff;border:1px solid #dbe5f1;border-radius:14px;padding:20px}
.snap-error{color:#b91c1c;background:#fef2f2;border-color:#fecaca}
.snap-card h1{margin:0 0 8px;font-size:22px}
.snap-meta{display:flex;gap:14px;flex-wrap:wrap;font-size:12px;color:#64748b;margin:0 0 14px}
.snap-summary{font-size:14px;line-height:1.7;background:#f8fafc;border-radius:10px;padding:12px;border:1px solid #e2e8f0}
.snap-metrics{display:grid;grid-template-columns:repeat(auto-fit,minmax(140px,1fr));gap:10px;margin:16px 0}
.snap-metric{background:#f8fafc;border:1px solid #e2e8f0;border-radius:10px;padding:10px;display:flex;flex-direction:column;gap:4px}
.snap-metric small{color:#64748b;font-size:11px}
.snap-traces h2{font-size:15px;margin:16px 0 8px}
.snap-trace-row{display:grid;grid-template-columns:auto 1fr auto;gap:10px;padding:8px 10px;border:1px solid #e2e8f0;border-radius:8px;margin-bottom:6px;font-size:12px;align-items:center}
@media(max-width:560px){.snap-trace-row{grid-template-columns:1fr}}
</style>
