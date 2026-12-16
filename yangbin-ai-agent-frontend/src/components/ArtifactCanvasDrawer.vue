<script setup>
import { computed, ref, watch } from 'vue'
import { api, errorMessage } from '../workspace-api'
import { downloadBlob, downloadMarkdown } from '../downloads'
import StudioIcon from './StudioIcon.vue'

const props = defineProps({
  open: { type: Boolean, default: false },
  conversationId: { type: String, default: '' },
  initialCode: { type: String, default: '' },
})
const emit = defineEmits(['close'])

const artifacts = ref([])
const active = ref(null)
const selectedRevision = ref(1)
const tab = ref('preview')
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const notice = ref('')
const diffData = ref(null)

const patchTarget = ref('')
const patchReplacement = ref('')
const patchSummary = ref('局部交互微调')
const showCreate = ref(false)
const draftTitle = ref('交互式对比看板')
const draftKind = ref('HTML')
const draftContent = ref('')

const activeRevisionObj = computed(() => {
  const list = active.value?.revisions || []
  return list.find(r => r.revision === selectedRevision.value) || list.at(-1) || null
})

const sandboxDoc = computed(() => {
  const rev = activeRevisionObj.value
  if (!rev || !active.value) return ''
  const csp = '<meta http-equiv="Content-Security-Policy" content="default-src \'none\'; style-src \'unsafe-inline\'; script-src \'unsafe-inline\'; img-src data:;">'
  const raw = rev.content || ''
  if (active.value.kind === 'HTML') {
    return `<!doctype html><html><head><meta charset="utf-8">${csp}</head><body style="margin:0;padding:12px;font-family:system-ui,sans-serif">${raw}</body></html>`
  }
  if (active.value.kind === 'SVG') {
    return `<!doctype html><html><head><meta charset="utf-8">${csp}</head><body style="margin:0;display:grid;place-items:center;min-height:100vh;background:#f8fafc">${raw}</body></html>`
  }
  const esc = raw.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
  return `<!doctype html><html><head><meta charset="utf-8">${csp}</head><body style="margin:0;padding:16px;background:#0f172a;color:#e2e8f0;font-family:monospace;white-space:pre-wrap">${esc}</body></html>`
})

async function loadList() {
  loading.value = true
  error.value = ''
  try {
    const params = props.conversationId ? { conversationId: props.conversationId } : {}
    const { data } = await api.get('/ai/artifacts', { params })
    artifacts.value = Array.isArray(data) ? data : []
    if (!active.value && artifacts.value.length) selectArtifact(artifacts.value[0])
    else if (active.value) {
      const refreshed = artifacts.value.find(a => a.artifactId === active.value.artifactId)
      if (refreshed) selectArtifact(refreshed)
    }
  } catch (e) {
    error.value = errorMessage(e)
  } finally {
    loading.value = false
  }
}

function selectArtifact(item) {
  active.value = item
  selectedRevision.value = item?.currentRevision || 1
  diffData.value = null
  if (tab.value === 'diff' && item?.currentRevision > 1) void loadDiff()
}

async function createArtifact() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const content = draftContent.value.trim() || props.initialCode || '<div style="padding:16px;border-radius:12px;background:#eff6ff;color:#1e3a8a"><h3>Live Artifact</h3><p>沙箱实时画布已就绪。</p></div>'
    const { data } = await api.post('/ai/artifacts', {
      conversationId: props.conversationId || 'standalone',
      kind: draftKind.value,
      title: draftTitle.value,
      content,
      summary: '画布创建',
    })
    artifacts.value.unshift(data)
    selectArtifact(data)
    showCreate.value = false
    notice.value = '已创建 Artifact 沙箱快照。'
  } catch (e) {
    error.value = errorMessage(e)
  } finally {
    busy.value = false
  }
}

async function applySurgicalPatch() {
  if (!active.value || busy.value || !patchTarget.value) return
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const { data } = await api.post(`/ai/artifacts/${encodeURIComponent(active.value.artifactId)}/patch`, {
      target: patchTarget.value,
      replacement: patchReplacement.value,
      summary: patchSummary.value || '局部修订',
    })
    const idx = artifacts.value.findIndex(a => a.artifactId === data.artifactId)
    if (idx >= 0) artifacts.value[idx] = data
    selectArtifact(data)
    patchTarget.value = ''
    patchReplacement.value = ''
    notice.value = `已生成版本 v${data.currentRevision}（仅变更精准锚点）。`
    await loadDiff()
  } catch (e) {
    error.value = errorMessage(e)
  } finally {
    busy.value = false
  }
}

async function loadDiff() {
  if (!active.value) return
  try {
    const toRev = selectedRevision.value || active.value.currentRevision
    const fromRev = Math.max(1, toRev - 1)
    const { data } = await api.get(`/ai/artifacts/${encodeURIComponent(active.value.artifactId)}/diff`, {
      params: { from: fromRev, to: toRev },
    })
    diffData.value = data
  } catch (e) {
    error.value = errorMessage(e)
  }
}

function downloadActive() {
  if (!active.value || !activeRevisionObj.value) return
  if (active.value.kind === 'MARKDOWN') {
    downloadMarkdown(activeRevisionObj.value.content, `${active.value.title}.md`)
    return
  }
  const ext = active.value.kind === 'SVG' ? 'svg' : 'html'
  const mime = ext === 'svg' ? 'image/svg+xml' : 'text/html'
  const body = active.value.kind === 'HTML' ? sandboxDoc.value : activeRevisionObj.value.content
  downloadBlob(new Blob([body], { type: mime }), `${active.value.title}.${ext}`)
}

watch(() => props.open, isOpen => {
  if (isOpen) {
    if (!draftContent.value && props.initialCode) draftContent.value = props.initialCode
    void loadList()
  }
}, { immediate: true })

watch(tab, nextTab => {
  if (nextTab === 'diff' && active.value) void loadDiff()
})
</script>

<template>
  <aside v-if="open" class="artifact-canvas-drawer" data-testid="artifact-canvas-drawer" aria-label="Live Artifacts 沙箱画布">
    <header class="ac-header">
      <div>
        <small>LIVE ARTIFACTS SANDBOX</small>
        <h2>交互式实时画布</h2>
      </div>
      <div class="ac-actions">
        <button type="button" class="ac-btn" data-testid="artifact-new-toggle" @click="showCreate = !showCreate">
          <StudioIcon name="plus" :size="14" />{{ showCreate ? '取消' : '新建画布' }}
        </button>
        <button type="button" class="ac-btn" aria-label="关闭 Artifacts 画布" @click="emit('close')">×</button>
      </div>
    </header>

    <p v-if="error" class="ac-error" role="alert">{{ error }}</p>
    <p v-if="notice" class="ac-notice" role="status">{{ notice }}</p>

    <form v-if="showCreate" class="ac-create-form" @submit.prevent="createArtifact">
      <div class="ac-form-row">
        <input v-model="draftTitle" maxlength="120" placeholder="画布标题" required data-testid="artifact-title-input" />
        <select v-model="draftKind" data-testid="artifact-kind-select">
          <option value="HTML">HTML 交互页</option>
          <option value="SVG">SVG 矢量图</option>
          <option value="MERMAID">Mermaid 图</option>
          <option value="MARKDOWN">Markdown</option>
        </select>
      </div>
      <textarea v-model="draftContent" rows="4" placeholder="输入受控 HTML / SVG / Markdown 内容" data-testid="artifact-content-input"></textarea>
      <button type="submit" class="ac-primary" :disabled="busy" data-testid="artifact-create-submit">生成沙箱版本</button>
    </form>

    <div v-if="artifacts.length" class="ac-toolbar">
      <select :value="active?.artifactId || ''" aria-label="选择 Artifact" @change="selectArtifact(artifacts.find(a => a.artifactId === $event.target.value))">
        <option v-for="item in artifacts" :key="item.artifactId" :value="item.artifactId">{{ item.title }} ({{ item.kind }})</option>
      </select>
      <select v-if="active" v-model.number="selectedRevision" aria-label="选择版本">
        <option v-for="rev in active.revisions" :key="rev.revision" :value="rev.revision">v{{ rev.revision }} · {{ rev.summary }}</option>
      </select>
      <button type="button" class="ac-btn" :disabled="!active" @click="downloadActive" data-testid="artifact-download">导出</button>
    </div>

    <div v-if="active" class="ac-tabs" role="tablist">
      <button type="button" role="tab" :aria-selected="tab === 'preview'" @click="tab = 'preview'" data-testid="artifact-tab-preview">实时预览</button>
      <button type="button" role="tab" :aria-selected="tab === 'source'" @click="tab = 'source'" data-testid="artifact-tab-source">源码视图</button>
      <button type="button" role="tab" :aria-selected="tab === 'diff'" @click="tab = 'diff'" data-testid="artifact-tab-diff">版本 Diff</button>
    </div>

    <div v-if="loading" class="ac-empty">正在读取 Artifacts 快照…</div>
    <div v-else-if="!active" class="ac-empty">暂无沙箱画布，点击右上角「新建画布」创建交互预览。</div>
    <div v-else class="ac-stage">
      <iframe
        v-show="tab === 'preview'"
        class="ac-iframe"
        data-testid="artifact-sandbox-frame"
        title="Artifact 受控沙箱预览"
        sandbox="allow-scripts"
        referrerpolicy="no-referrer"
        :srcdoc="sandboxDoc"
      ></iframe>
      <pre v-if="tab === 'source'" class="ac-source" data-testid="artifact-source-view">{{ activeRevisionObj?.content }}</pre>
      <div v-if="tab === 'diff'" class="ac-diff" data-testid="artifact-diff-view">
        <div v-if="diffData" class="ac-diff-meta">
          v{{ diffData.fromRevision }} → v{{ diffData.toRevision }} · <span class="add">+{{ diffData.added }}</span> <span class="del">-{{ diffData.removed }}</span>
        </div>
        <pre v-if="diffData"><template v-for="(line, idx) in diffData.lines" :key="idx"><span :class="'diff-' + (line.op === '+' ? 'add' : line.op === '-' ? 'del' : 'eq')">{{ line.op }} {{ line.text }}
</span></template></pre>
      </div>
    </div>

    <form v-if="active" class="ac-patch-form" @submit.prevent="applySurgicalPatch">
      <small>精准局部修订（唯一锚点校验，不重写整份代码）</small>
      <input v-model="patchTarget" placeholder="原片段（必须唯一匹配）" data-testid="artifact-patch-target" />
      <input v-model="patchReplacement" placeholder="替换为" data-testid="artifact-patch-replacement" />
      <button type="submit" class="ac-primary" :disabled="busy || !patchTarget" data-testid="artifact-patch-submit">应用局部修订</button>
    </form>
  </aside>
</template>

<style scoped>
.artifact-canvas-drawer{display:flex;flex-direction:column;gap:10px;width:min(440px,100%);border-left:1px solid #dfe6f0;background:#ffffff;padding:16px;overflow:auto;flex-shrink:0}
.ac-header{display:flex;align-items:center;justify-content:space-between;gap:8px}
.ac-header small{font-size:10px;letter-spacing:.7px;color:#2563eb;font-weight:700}
.ac-header h2{margin:2px 0 0;font-size:16px;color:#0f172a}
.ac-actions,.ac-toolbar,.ac-form-row,.ac-tabs{display:flex;gap:6px;align-items:center;flex-wrap:wrap}
.ac-btn,.ac-tabs button{border:1px solid #d5dfec;background:#f8fafc;color:#1e293b;border-radius:8px;padding:6px 10px;font-size:12px;cursor:pointer;display:inline-flex;align-items:center;gap:4px}
.ac-tabs button[aria-selected="true"]{background:#eff6ff;color:#1d4ed8;border-color:#93c5fd;font-weight:600}
.ac-primary{border:0;background:#1d4ed8;color:#fff;border-radius:8px;padding:7px 12px;font-size:12px;font-weight:600;cursor:pointer}
.ac-primary:disabled{opacity:.5;cursor:not-allowed}
.ac-create-form,.ac-patch-form{display:flex;flex-direction:column;gap:6px;padding:10px;border:1px solid #e2e8f0;border-radius:10px;background:#f8fafc}
.ac-create-form input,.ac-create-form select,.ac-create-form textarea,.ac-patch-form input,.ac-toolbar select{border:1px solid #cbd5e1;border-radius:7px;padding:6px 8px;font-size:12px;background:#fff;color:#0f172a}
.ac-stage{border:1px solid #dbe4f0;border-radius:12px;overflow:hidden;min-height:260px;background:#fff;display:flex;flex-direction:column}
.ac-iframe{width:100%;height:280px;border:0;background:#fff}
.ac-source,.ac-diff pre{margin:0;padding:12px;font-size:12px;line-height:1.5;overflow:auto;max-height:280px;background:#0f172a;color:#e2e8f0}
.ac-diff-meta{padding:8px 12px;font-size:12px;background:#f1f5f9;border-bottom:1px solid #e2e8f0}
.ac-diff-meta .add,.diff-add{color:#4ade80}
.ac-diff-meta .del,.diff-del{color:#f87171}
.ac-error{margin:0;padding:8px 10px;border-radius:8px;background:#fef2f2;color:#b91c1c;font-size:12px}
.ac-notice{margin:0;padding:8px 10px;border-radius:8px;background:#ecfdf5;color:#065f46;font-size:12px}
.ac-empty{padding:20px;text-align:center;color:#64748b;font-size:13px;border:1px dashed #cbd5e1;border-radius:10px}
</style>
