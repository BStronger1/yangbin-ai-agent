<script setup>
import { computed, ref, shallowRef } from 'vue'
import { api, errorMessage } from '../workspace-api'

const props = defineProps({ projectId: String, sessionId: String, turnId: String })
const hunks = shallowRef([]), selected = ref([]), result = shallowRef(null)
const busy = ref(false), error = ref(''), copied = ref(false)
const files = computed(() => Object.entries(Object.groupBy(hunks.value, h => h.filePath)))
const risks = { PURE_DELETE: '仅删除', LARGE_HUNK: '超大块' }
function invalidate() {
  result.value = null
  copied.value = false
  error.value = ''
}
async function request(action) {
  if (busy.value) return
  invalidate()
  busy.value = true
  try {
    const body = { sessionId: props.sessionId, turnId: props.turnId }
    if (action === 'preview') body.acceptedHunkIds = [...selected.value]
    const { data } = await api.post(`/ai/coding/projects/${encodeURIComponent(props.projectId)}/hunks/${action}`, body)
    if (action === 'parse') {
      hunks.value = data.hunks
      selected.value = data.hunks.map(h => h.hunkId)
    } else if (data.conflict) {
      hunks.value = []
      selected.value = []
      error.value = '候选内容已变化，请重新读取并核对。'
    } else result.value = data
  } catch (e) { error.value = errorMessage(e) }
  finally { busy.value = false }
}
async function copy() {
  const current = result.value
  try {
    await navigator.clipboard.writeText(current.patch)
    if (result.value === current) copied.value = true
  } catch { error.value = '无法使用剪贴板，请手动复制预览内容。' }
}
</script>

<template>
  <details class="hunk-review" data-testid="hunk-review" @toggle="($event.target.open && !hunks.length) && request('parse')">
    <summary>逐块审阅 <span v-if="hunks.length" aria-live="polite">已选 {{ selected.length }} / {{ hunks.length }} 块</span></summary>
    <p v-if="error" role="alert">{{ error }} <button v-if="!hunks.length" type="button" @click="request('parse')">重新读取</button></p>
    <p v-if="busy" role="status">正在核对候选…</p>
    <template v-if="hunks.length">
      <div class="blocks">
        <section v-for="[file, items] in files" :key="file">
          <strong>{{ file }}</strong>
          <article v-for="h in items" :key="h.hunkId">
            <label>
              <input v-model="selected" type="checkbox" :value="h.hunkId" :disabled="busy" @change="invalidate" />
              <code>{{ h.header }}</code>
              <span class="plus">+{{ h.addedCount }}</span><span class="minus">−{{ h.removedCount }}</span>
              <small v-for="flag in h.riskFlags" :key="flag">{{ risks[flag] || flag }}</small>
            </label>
            <pre><span v-for="(line,i) in h.lines" :key="i" :class="{plus:line.startsWith('+'), minus:line.startsWith('-')}">{{ line }}</span></pre>
          </article>
        </section>
      </div>
      <div class="actions">
        <button type="button" :disabled="busy || !selected.length" @click="request('preview')">生成精选补丁预览</button>
        <button type="button" :disabled="!result?.patch" @click="copy">{{ copied ? '已拷贝' : '拷贝精选补丁' }}</button>
      </div>
      <div v-if="result" class="preview">
        <strong>精选补丁 · 跳过 {{ result.skippedCount }} 块</strong>
        <pre data-testid="hunk-patch">{{ result.patch }}</pre>
        <code>SHA-256 {{ result.sha256 }}</code>
      </div>
      <p>勾选仅用于导出补丁，不会写入项目。</p>
    </template>
  </details>
</template>

<style scoped>
.hunk-review { margin: 10px 0; font-size: 13px; min-width: 0; max-width: 100%; overflow-wrap: anywhere; }
summary { cursor: pointer; font-weight: 600; }
summary span { display: inline-block; margin-left: .5em; color: var(--yb-ink-muted,#63758e); font-weight: 400; }
.blocks { max-height: min(47vh, 30rem); overflow: auto; margin-top: 8px; }
section { margin-bottom: 10px; border: 1px solid var(--yb-border,#dee5ef); border-radius: 8px; }
strong { display: block; padding: 7px 9px; }
label, .actions { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
label { cursor: pointer; padding: 7px; background: var(--yb-bg-subtle,#f4f6fb); }
label code { flex: 1 1 8rem; min-width: 0; }
input[type=checkbox] { width: 16px; height: 16px; margin: 0; accent-color: #505cc4; }
.hunk-review pre, code { white-space: pre-wrap; overflow-wrap: anywhere; font: 12px/1.6 ui-monospace, monospace; }
.hunk-review pre { margin: 0; padding: 0; color: inherit; background: transparent; max-height: 13rem; overflow: auto; }
pre span { display: block; padding: 1px 8px; }
.plus { background: #e4f7ed; color: #166344; }
.minus { background: #ffebed; color: #a02c43; }
small { color: #75500b; background: #fff0c7; padding: 2px 5px; border-radius: 4px; }
button { padding: 6px 10px; border-radius: 7px; border: 1px solid var(--yb-border,#d2dae8); color: inherit; background: transparent; cursor: pointer; }
.actions button:first-child { color: white; background: #4956b5; border-color: transparent; }
button:disabled { opacity: .52; cursor: default; }
.preview { margin-top: 8px; padding: 8px; border-left: 2px solid #6977d1; }
.preview strong { padding: 0 0 6px; }
p { margin: 6px 0; font-size: 12px; }
</style>
