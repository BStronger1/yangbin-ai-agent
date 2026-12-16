<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { auth } from '../auth'
import { api, errorMessage } from '../workspace-api'
import { memoryApi } from '../api/memory'
import { downloadBlob, downloadMarkdown } from '../downloads'
import { useOverlay } from '../composables/useOverlay'

const props = defineProps({ projectId: { type: String, required: true }, refreshKey: Number, disabled: Boolean })
const emit = defineEmits(['busy', 'changed'])
const graph = ref(null), loading = ref(false), busy = ref(false), error = ref(''), notice = ref('')
const confirming = ref(null), confirmPanel = ref(null)
const relationLabels = { ENTITY: '实体', TEMPORAL: '时序', CAUSAL: '因果', SEMANTIC: '语义' }
const reasonLabels = { SUPERSEDED_OBSOLETE: '过期旧事实', DUPLICATE_REDUNDANT: '重复冗余', CONFLICTING_ACTIVE: '潜在冲突' }
const candidates = computed(() => Array.isArray(graph.value?.consolidations) ? graph.value.consolidations : [])
const diagnosticsAvailable = computed(() => Array.isArray(graph.value?.consolidations) && !!graph.value?.healthSummary)
const nodeCount = computed(() => graph.value?.nodeCount ?? graph.value?.nodes?.length ?? 0)
const edgeCount = computed(() => graph.value?.edgeCount ?? graph.value?.edges?.length ?? 0)
const relationCount = relation => graph.value?.relationCounts?.[relation] ?? (graph.value?.edges || []).filter(edge => edge.relation === relation).length
const healthCount = key => graph.value?.healthSummary?.[key] ?? '—'
const node = id => graph.value?.nodes?.find(item => item.id === id)
const itemLabel = id => node(id)?.key || id || '需人工核对'
// Interactive Hierarchical Graph Studio (lazy-loaded on expand so existing flat graph suites stay zero-overhead).
const studioOpen = ref(false), hierarchyItems = ref([]), scopeFilter = ref('ALL'), selectedStudioNode = ref(null), studioBusy = ref(false)
const filteredHierarchy = computed(() => scopeFilter.value === 'ALL' ? hierarchyItems.value : hierarchyItems.value.filter(m => m.tier === scopeFilter.value))
const studioCoords = computed(() => {
  const nodes = filteredHierarchy.value.length ? filteredHierarchy.value.slice(0, 8) : (graph.value?.nodes || []).slice(0, 8).map((n, i) => ({
    memoryId: n.id, key: n.key || n.id, tier: i === 0 ? 'GLOBAL_PERSONA' : 'PROJECT', salience: 0.75, sourceTurnId: 'graph-node', summary: n.summary || n.key || '', pinned: false,
  }))
  return nodes.map((m, idx) => ({ ...m, cx: 80 + (idx % 4) * 165, cy: 64 + Math.floor(idx / 4) * 110 }))
})
async function loadHierarchy() {
  if (!owner()) return
  studioBusy.value = true
  try {
    const { data } = await api.get('/ai/memory/hierarchy', { params: { projectId: props.projectId } })
    hierarchyItems.value = Array.isArray(data) ? data : []
    if (!selectedStudioNode.value && studioCoords.value.length) selectedStudioNode.value = studioCoords.value[0]
  } catch (e) { error.value = errorMessage(e) }
  finally { studioBusy.value = false }
}
async function toggleStudio(ev) {
  studioOpen.value = !!ev.target.open
  if (studioOpen.value) await loadHierarchy()
}
async function promoteMemory(item, targetTier) {
  if (!item?.memoryId || studioBusy.value) return
  studioBusy.value = true
  try {
    const { data } = await api.post(`/ai/memory/hierarchy/${encodeURIComponent(item.memoryId)}/promote`, { targetTier })
    const idx = hierarchyItems.value.findIndex(x => x.memoryId === data.memoryId)
    if (idx >= 0) hierarchyItems.value[idx] = data
    selectedStudioNode.value = { ...selectedStudioNode.value, ...data }
    notice.value = `已晋升至 ${targetTier}`
  } catch (e) { error.value = errorMessage(e) }
  finally { studioBusy.value = false }
}
async function pinMemory(item) {
  if (!item?.memoryId || studioBusy.value) return
  studioBusy.value = true
  try {
    const { data } = await api.post(`/ai/memory/hierarchy/${encodeURIComponent(item.memoryId)}/pin`, null, { params: { pinned: !item.pinned } })
    const idx = hierarchyItems.value.findIndex(x => x.memoryId === data.memoryId)
    if (idx >= 0) hierarchyItems.value[idx] = data
    selectedStudioNode.value = { ...selectedStudioNode.value, ...data }
    notice.value = data.pinned ? '已置顶核心记忆' : '已取消置顶'
  } catch (e) { error.value = errorMessage(e) }
  finally { studioBusy.value = false }
}
async function exportVault(format) {
  try {
    const { data } = await api.get('/ai/memory/vault/export', { params: { projectId: props.projectId, format } })
    if (format === 'jsonld') downloadBlob(new Blob([data.content], { type: 'application/ld+json' }), 'hmmem-vault.jsonld')
    else downloadMarkdown(data.content, 'hmmem-obsidian-vault.md')
    notice.value = `已导出脱敏 ${format === 'jsonld' ? 'JSON-LD 图谱' : 'Obsidian Markdown Vault'}`
  } catch (e) { error.value = errorMessage(e) }
}
const canConsolidate = item => ['SUPERSEDED_OBSOLETE', 'DUPLICATE_REDUNDANT'].includes(item.reasonType)
  && !!item.keepItemId && !!item.archiveItemId && item.keepItemId !== item.archiveItemId
  && Number.isInteger(item.archiveVersion) && item.archiveVersion > 0
const canResolve = item => item.reasonType === 'CONFLICTING_ACTIVE' && item.leftEvidence?.excerpt && item.rightEvidence?.excerpt
  && item.keepItemId && item.archiveItemId && item.keepItemId !== item.archiveItemId
  && [item.keepVersion, item.archiveVersion].every(v => Number.isInteger(v) && v > 0)
const owner = () => auth.user?.id || auth.user?.username
let epoch = 0, sequence = 0, disposed = false
const scope = () => ({ epoch, projectId: props.projectId, owner: owner() })
const valid = token => !disposed && token.epoch === epoch && token.projectId === props.projectId && token.owner === owner()
useOverlay(confirming, confirmPanel, () => { if (!busy.value) confirming.value = null })

async function reload(clear = false) {
  if (!props.projectId || !owner()) return
  const token = scope(), request = ++sequence
  loading.value = true
  if (clear) { error.value = ''; notice.value = ''; confirming.value = null }
  try { const value = await memoryApi.graph(token.projectId); if (valid(token) && request === sequence) graph.value = value }
  catch { if (valid(token) && request === sequence) { graph.value = null; error.value = '图谱未能加载，请刷新重试。记忆列表仍可使用。' } }
  finally { if (valid(token) && request === sequence) loading.value = false }
}

async function requestConsolidation(item, choice = null) {
  if (props.disabled || loading.value || busy.value || !(choice ? canResolve(item) : canConsolidate(item))) return
  // Capture the reviewed versions. No mutation happens until the second, explicit confirmation.
  const reverse = choice === 'right'
  confirming.value = { ...item, choice, note: '',
    winnerItemId: reverse ? item.archiveItemId : item.keepItemId,
    winnerVersion: reverse ? item.archiveVersion : item.keepVersion,
    loserItemId: reverse ? item.keepItemId : item.archiveItemId,
    loserVersion: reverse ? item.keepVersion : item.archiveVersion
  }
  error.value = ''; notice.value = ''
  await nextTick()
  confirmPanel.value?.scrollIntoView({ block: 'nearest' })
}

async function consolidate() {
  const item = confirming.value
  if (props.disabled || loading.value || busy.value || !item || !(item.choice ? canResolve(item) : canConsolidate(item))) return
  const token = scope()
  busy.value = true; emit('busy', true); error.value = ''; notice.value = ''
  try {
    if (item.choice) {
      await memoryApi.resolveConflict({
        projectId: token.projectId, winnerItemId: item.winnerItemId, winnerVersion: item.winnerVersion,
        loserItemId: item.loserItemId, loserVersion: item.loserVersion, note: item.note.trim(),
        resolution: item.choice === 'both' ? 'KEEP_BOTH_MARK_REVIEWED' : 'KEEP_WINNER_ARCHIVE_LOSER'
      })
    } else await memoryApi.consolidate(token.projectId, {
      keepId: item.keepItemId, archiveId: item.archiveItemId, archiveVersion: item.archiveVersion,
      ...(Number.isInteger(item.keepVersion) ? { keepVersion: item.keepVersion } : {}), reasonType: item.reasonType
    })
    if (!valid(token)) return
    confirming.value = null
    await reload()
    if (valid(token)) { notice.value = item.choice === 'both' ? '已标记审阅，两条记忆均保留。' : item.choice ? '已按选择归档另一条记忆，原文和来源仍保留。' : '旧条目已归并归档，正文与历史仍保留，可在「已归档」中核对。'; emit('changed') }
  } catch (failure) {
    if (!valid(token)) return
    confirming.value = null
    if (failure.response?.status === 409) {
      await reload()
      if (valid(token)) { error.value = item.choice ? '冲突证据版本已变化，已请求刷新。请重新核对后确认，不会自动重试。' : '记忆版本或整理建议已变化。请刷新并核对后再确认；不会自动重复归并。'; emit('changed') }
    } else if ([401, 403, 404].includes(failure.response?.status)) {
      graph.value = null; error.value = '当前账号无法访问该项目或条目，请重新核对登录状态。'
    } else error.value = '归并结果尚未确认，请刷新图谱和已归档列表后核对；不会自动重复提交。'
  } finally { if (valid(token)) { busy.value = false; emit('busy', false) } }
}

watch([() => props.projectId, owner], () => {
  epoch++; sequence++; graph.value = null; confirming.value = null; error.value = ''; notice.value = ''; busy.value = false; emit('busy', false); reload()
}, { immediate: true, flush: 'sync' })
watch(() => props.refreshKey, () => { if (!busy.value) reload() })
onBeforeUnmount(() => { disposed = true; epoch++; emit('busy', false) })
</script>

<template>
  <section class="memory-graph" aria-labelledby="memory-graph-title" data-testid="memory-graph">
    <div class="graph-heading"><div><h3 id="memory-graph-title">图谱与记忆整理</h3><p>HMMEM-Lite · 关联线索与记忆健康</p></div><button class="quiet-button" :disabled="disabled || loading || busy" data-testid="memory-graph-refresh" @click="reload(true)">刷新图谱</button></div>
    <p class="graph-note">整理建议仅供审阅，不会自动删除或修改记忆。归并需确认，潜在冲突请先核对事实。</p>
    <p v-if="loading" role="status">正在加载图谱…</p>
    <p v-if="error" class="graph-error" role="alert" data-testid="memory-graph-error">{{ error }}</p>
    <p v-if="notice" class="graph-notice" role="status" data-testid="memory-graph-notice">{{ notice }}</p>
    <template v-if="graph">
      <div class="graph-totals" data-testid="memory-graph-totals"><span><strong>{{ nodeCount }}</strong> 个节点</span><span><strong>{{ edgeCount }}</strong> 条关系</span></div>
      <dl class="relation-grid" aria-label="四类关系边分布"><div v-for="(label, relation) in relationLabels" :key="relation"><dt>{{ label }}</dt><dd :data-testid="`memory-relation-${relation}`">{{ relationCount(relation) }}</dd><span class="relation-bar" aria-hidden="true"><i :style="{ width: `${edgeCount ? Math.min(100, relationCount(relation) / edgeCount * 100) : 0}%` }"></i></span></div></dl>
      <dl class="health-grid" aria-label="记忆健康摘要" data-testid="memory-health-summary"><div><dt>有效节点</dt><dd>{{ graph.healthSummary?.activeNodeCount ?? nodeCount }}</dd></div><div><dt>过期旧事实</dt><dd>{{ healthCount('obsoleteCount') }}</dd></div><div><dt>潜在冲突</dt><dd>{{ healthCount('conflictCount') }}</dd></div><div><dt>重复冗余</dt><dd>{{ healthCount('redundantCount') }}</dd></div></dl>
      <h4>待整理建议 <span>{{ candidates.length }}</span></h4>
      <p v-if="!diagnosticsAvailable" class="graph-note" data-testid="memory-graph-legacy">当前响应未提供整理诊断，仍可查看图谱关系和使用原有记忆列表。</p>
      <p v-else-if="!candidates.length" class="graph-note" data-testid="memory-consolidations-empty">暂无待整理建议。</p>
      <article v-for="item in candidates" :key="item.candidateId" class="consolidation-card" :class="{ conflict: item.reasonType === 'CONFLICTING_ACTIVE' }" :data-testid="`consolidation-${item.candidateId}`">
        <h5>{{ reasonLabels[item.reasonType] || '待人工审阅' }}</h5><p class="consolidation-reason">{{ item.reason }}</p>
        <p v-if="item.entities?.length" class="graph-note">涉及实体：{{ item.entities.join('、') }}</p>
        <div v-if="canResolve(item)" class="conflict-review">
          <div class="evidence-pair">
            <section v-for="(evidence, side) in [item.leftEvidence, item.rightEvidence]" :key="side">
              <strong>{{ side ? '右侧' : '左侧' }} · {{ itemLabel(side ? item.archiveItemId : item.keepItemId) }}</strong>
              <small>v{{ side ? item.archiveVersion : item.keepVersion }} · {{ evidence.sourceType || '来源待核对' }}</small>
              <small v-if="evidence.factTime">{{ new Date(evidence.factTime).toLocaleString('zh-CN') }}</small>
              <p>{{ evidence.excerpt }}</p>
              <button class="quiet-button" :disabled="disabled || loading || busy" @click="requestConsolidation(item, side ? 'right' : 'left')">采信{{ side ? '右侧' : '左侧' }}</button>
            </section>
          </div>
          <button class="quiet-button" :disabled="disabled || loading || busy" @click="requestConsolidation(item, 'both')">保留双方并标记已审阅</button>
        </div>
        <dl v-else class="consolidation-items"><dt>{{ item.reasonType === 'CONFLICTING_ACTIVE' ? '涉及条目' : '保留条目' }}</dt><dd>{{ itemLabel(item.keepItemId) }}<small v-if="item.keepVersion"> · v{{ item.keepVersion }}</small></dd><template v-if="item.archiveItemId"><dt>{{ item.reasonType === 'CONFLICTING_ACTIVE' ? '核对条目' : '归档条目' }}</dt><dd>{{ itemLabel(item.archiveItemId) }}<small v-if="item.archiveVersion"> · v{{ item.archiveVersion }}</small></dd></template></dl>
        <p v-if="item.reasonType === 'CONFLICTING_ACTIVE' && !canResolve(item)" class="conflict-guidance" data-testid="memory-conflict-guidance">存在潜在冲突，请在有效记忆列表核对来源与内容，再手动更正；此处不提供自动归并。</p>
        <div v-else-if="canConsolidate(item)" class="graph-actions"><button class="quiet-button" :disabled="disabled || loading || busy" :data-testid="`consolidate-review-${item.candidateId}`" @click="requestConsolidation(item)">归并归档旧条目</button></div>
        <p v-else-if="!canResolve(item)" class="graph-note">条目或版本信息不完整，请刷新后人工核对。</p>
      </article>
    </template>
    <section v-if="confirming" ref="confirmPanel" class="consolidation-confirm" tabindex="-1" role="alertdialog" :aria-label="confirming.choice ? '确认冲突裁决' : '确认归并归档记忆'" data-testid="memory-consolidate-confirmation">
      <template v-if="confirming.choice">
        <h4>确认冲突裁决</h4>
        <p v-if="confirming.choice === 'both'">保留两条有效记忆，仅将本次版本标记为已审阅？</p>
        <p v-else>采信「{{ itemLabel(confirming.winnerItemId) }}」v{{ confirming.winnerVersion }}，归档「{{ itemLabel(confirming.loserItemId) }}」v{{ confirming.loserVersion }}？原文和来源将保留。</p>
        <label>备注（选填）<input v-model="confirming.note" maxlength="240" :disabled="busy" /></label>
      </template>
      <template v-else><h4>确认归并归档</h4><p>保留「{{ itemLabel(confirming.keepItemId) }}」，将「{{ itemLabel(confirming.archiveItemId) }}」的 v{{ confirming.archiveVersion }} 归档？</p><p>归档条目不再参与召回，正文与历史仍保留，并记录与保留条目的关联。</p></template>
      <div class="graph-actions"><button class="quiet-button" :disabled="busy" data-testid="memory-consolidate-cancel" @click="confirming = null">取消</button><button class="coding-primary" :disabled="disabled || loading || busy" data-testid="memory-confirm-consolidate" @click="consolidate">{{ busy ? '正在提交…' : confirming.choice ? '确认裁决' : '确认归并归档' }}</button></div>
    </section>
    <details class="hierarchy-studio" data-testid="hmmem-hierarchy-studio" @toggle="toggleStudio">
      <summary data-testid="hmmem-studio-toggle">交互式三层记忆图谱工作室 &amp; Obsidian / JSON-LD 导出</summary>
      <div class="studio-toolbar">
        <button v-for="[val, lbl] in [['ALL','全部层级'],['GLOBAL_PERSONA','全局画像'],['PROJECT','项目记忆'],['SESSION','会话情景']]" :key="val" type="button" :aria-pressed="scopeFilter === val" @click="scopeFilter = val" :data-testid="`scope-filter-${val}`">{{ lbl }}</button>
        <button type="button" @click="exportVault('markdown')" data-testid="export-obsidian-btn">导出 Obsidian Vault</button>
        <button type="button" @click="exportVault('jsonld')" data-testid="export-jsonld-btn">导出 JSON-LD</button>
      </div>
      <div class="studio-canvas-wrap">
        <svg class="studio-svg" :viewBox="studioCoords.length > 4 ? '0 0 700 240' : '0 0 700 132'" data-testid="hmmem-studio-svg">
          <line v-for="(n, idx) in studioCoords.slice(1)" :key="'e-' + idx" :x1="studioCoords[0].cx" :y1="studioCoords[0].cy" :x2="n.cx" :y2="n.cy" stroke="#cbd5e1" stroke-width="1.5" stroke-dasharray="4 3" />
          <g v-for="item in studioCoords" :key="item.memoryId" :transform="`translate(${item.cx}, ${item.cy})`" class="studio-node" @click="selectedStudioNode = item" :data-testid="`studio-node-${item.memoryId}`">
            <rect x="-72" y="-26" width="144" height="52" rx="10" :fill="item.tier === 'GLOBAL_PERSONA' ? '#ede9fe' : item.tier === 'PROJECT' ? '#e0f2fe' : '#f8fafc'" :stroke="selectedStudioNode?.memoryId === item.memoryId ? '#2563eb' : '#94a3b8'" stroke-width="1.6" />
            <text x="0" y="-4" text-anchor="middle" font-size="11" font-weight="700" fill="#0f172a">{{ String(item.key || '').slice(0, 18) }}</text>
            <text x="0" y="14" text-anchor="middle" font-size="9.5" fill="#475569">{{ item.tier }} · {{ item.pinned ? 'PIN' : Number(item.salience || 0).toFixed(2) }}</text>
          </g>
        </svg>
        <aside v-if="selectedStudioNode" class="studio-detail" data-testid="hmmem-studio-detail">
          <strong>{{ selectedStudioNode.key }}</strong>
          <small>层级：{{ selectedStudioNode.tier }} · 来源轮次：<code>{{ selectedStudioNode.sourceTurnId }}</code></small>
          <p>{{ selectedStudioNode.summary }}</p>
          <div class="studio-actions">
            <button type="button" v-if="selectedStudioNode.memoryId" @click="promoteMemory(selectedStudioNode, 'GLOBAL_PERSONA')" data-testid="studio-promote-global">晋升全局画像</button>
            <button type="button" v-if="selectedStudioNode.memoryId" @click="pinMemory(selectedStudioNode)" data-testid="studio-pin-btn">{{ selectedStudioNode.pinned ? '取消置顶' : '置顶记忆' }}</button>
          </div>
        </aside>
      </div>
    </details>
  </section>
</template>

<style scoped>
.evidence-pair{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px;margin:12px 0}
.evidence-pair section{display:flex;flex-direction:column;padding:10px;border:1px solid #e6ddd0;border-radius:10px;background:white;overflow-wrap:anywhere;font-size:13px;line-height:1.6}
.evidence-pair small{color:#657386}.evidence-pair p{white-space:pre-wrap;flex:1}
.consolidation-confirm input{width:100%;min-width:0}.consolidation-confirm{overflow-wrap:anywhere}
@media(max-width:480px){.evidence-pair section{padding:6px}.evidence-pair button{padding:6px 2px}}
.memory-graph{margin-top:16px;font-size:13px;min-width:0;overflow-wrap:anywhere}.graph-heading{display:flex;justify-content:space-between;align-items:center;gap:12px}.graph-heading h3{margin:0;font-size:15px}.graph-heading p{font-size:11px;color:#64748b;margin:6px 0 0}.graph-heading button{flex-shrink:0}.graph-note{font-size:12px;line-height:1.7;color:#64748b}.graph-totals{display:flex;gap:22px;padding:15px;background:#f4f8ff;border-radius:10px}.graph-totals strong{font-size:24px;color:#315e99}.relation-grid,.health-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:8px;margin:12px 0}.relation-grid>div,.health-grid>div{padding:12px 9px;border:1px solid #e2e9f2;border-radius:9px;min-width:0}.relation-grid dt,.health-grid dt{font-size:11px;color:#64748b}.relation-grid dd,.health-grid dd{font-size:18px;margin:6px 0 0;color:#334155}.relation-bar{display:block;height:4px;background:#e7edf7;border-radius:4px;margin-top:10px;overflow:hidden}.relation-bar i{display:block;height:100%;background:#638ac8}.memory-graph h4{font-size:14px;margin:22px 0 10px}.memory-graph h4 span{font-weight:400;font-size:12px;color:#64748b}.consolidation-card{border:1px solid #dce5ef;border-radius:10px;padding:14px;margin:12px 0;background:#fbfcff}.consolidation-card.conflict{background:#fffaf2;border-color:#eadbc2}.consolidation-card h5{font-size:13px;margin:0}.consolidation-reason{white-space:pre-wrap;line-height:1.7;margin:10px 0}.consolidation-items{display:grid;grid-template-columns:auto minmax(0,1fr);gap:6px 12px;font-size:12px}.consolidation-items dt{color:#64748b}.consolidation-items dd{margin:0}.consolidation-items small{color:#64748b}.conflict-guidance{font-size:12px;line-height:1.7;color:#8b6030}.graph-actions{display:flex;justify-content:flex-end;flex-wrap:wrap;gap:8px;margin-top:10px}.graph-error,.graph-notice,.consolidation-confirm{border-radius:8px;padding:12px;font-size:12px;line-height:1.7}.graph-error{color:#a63e37;background:#fff1ee}.graph-notice{color:#276947;background:#edf9f2}.consolidation-confirm{background:#fff6ee;border:1px solid #efd7bc;margin-top:16px}.consolidation-confirm h4{margin:0}.memory-graph button{max-width:100%;white-space:normal}@media(max-width:480px){.relation-grid,.health-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.graph-heading{align-items:flex-start}.graph-totals{gap:16px}.consolidation-card{padding:12px}.consolidation-items{gap:6px 8px}}
.hierarchy-studio{margin-top:16px;border:1px solid #d7e2f0;border-radius:12px;padding:12px;background:#f8fbff}.hierarchy-studio summary{cursor:pointer;font-weight:600;color:#1e3a8a;font-size:13px}.studio-toolbar{display:flex;gap:6px;flex-wrap:wrap;margin:10px 0}.studio-toolbar button,.studio-actions button{border:1px solid #cbd5e1;border-radius:7px;background:#fff;padding:5px 9px;font-size:11.5px;cursor:pointer}.studio-toolbar button[aria-pressed="true"]{background:#dbeafe;border-color:#2563eb;color:#1d4ed8;font-weight:600}.studio-canvas-wrap{display:grid;grid-template-columns:minmax(0,1.4fr) minmax(0,1fr);gap:10px;align-items:start}.studio-svg{width:100%;min-width:300px;background:#fff;border:1px solid #e2e8f0;border-radius:10px}.studio-node{cursor:pointer}.studio-detail{display:flex;flex-direction:column;gap:5px;background:#fff;border:1px solid #e2e8f0;border-radius:10px;padding:10px;font-size:12px}.studio-detail p{margin:2px 0 0;line-height:1.5}.studio-actions{display:flex;gap:6px;flex-wrap:wrap;margin-top:8px}@media(max-width:720px){.studio-canvas-wrap{grid-template-columns:1fr}}
</style>
