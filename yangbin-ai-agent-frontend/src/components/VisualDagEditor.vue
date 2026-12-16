<script setup>
import { computed, ref } from 'vue'
import { api, errorMessage } from '../workspace-api'
import { downloadBlob } from '../downloads'

const emit = defineEmits(['apply-plan'])

const bundleName = ref('研究审查自定义流')
const bundleDesc = ref('拖拽节点、设置 HITL 人工检查点与单节点预算后一键验证并导出')
const nodes = ref([
  { id: 'planner', role: 'planner', dependsOn: [], skillId: null, x: 30, y: 120, modelTier: 'balanced', maxUsdBudget: 0.05, hitlCheckpoint: false },
  { id: 'researcher', role: 'researcher', dependsOn: ['planner'], skillId: null, x: 220, y: 55, modelTier: 'balanced', maxUsdBudget: 0.08, hitlCheckpoint: false },
  { id: 'analyst', role: 'analyst', dependsOn: ['planner'], skillId: null, x: 220, y: 195, modelTier: 'pro', maxUsdBudget: 0.12, hitlCheckpoint: true },
  { id: 'synthesizer', role: 'synthesizer', dependsOn: ['researcher', 'analyst'], skillId: null, x: 420, y: 120, modelTier: 'pro', maxUsdBudget: 0.15, hitlCheckpoint: false },
  { id: 'verifier', role: 'verifier', dependsOn: ['synthesizer'], skillId: null, x: 590, y: 120, modelTier: 'economy', maxUsdBudget: 0.01, hitlCheckpoint: false },
])

const selectedId = ref('analyst')
const connectFrom = ref('')
const validation = ref(null)
const error = ref('')
const notice = ref('')
const dragging = ref(null)

const roleLabels = { planner: '拆解 Planner', researcher: '检索 Researcher', analyst: '分析 Analyst', synthesizer: '综合 Synthesizer', verifier: '质检 Verifier', reviser: '修订 Reviser' }
const selectedNode = computed(() => nodes.value.find(n => n.id === selectedId.value) || null)

const edges = computed(() => {
  const byId = Object.fromEntries(nodes.value.map(n => [n.id, n]))
  const list = []
  for (const node of nodes.value) {
    for (const dep of node.dependsOn || []) {
      const src = byId[dep]
      if (!src) continue
      const x1 = src.x + 132, y1 = src.y + 30
      const x2 = node.x, y2 = node.y + 30
      const mx = Math.round((x1 + x2) / 2)
      list.push({ id: `${dep}->${node.id}`, from: dep, to: node.id, d: `M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}` })
    }
  }
  return list
})

function startDrag(node, event) {
  selectedId.value = node.id
  dragging.value = { id: node.id, startX: event.clientX, startY: event.clientY, origX: node.x, origY: node.y }
}

function onMove(event) {
  if (!dragging.value) return
  const target = nodes.value.find(n => n.id === dragging.value.id)
  if (!target) return
  target.x = Math.max(8, Math.min(610, Math.round(dragging.value.origX + (event.clientX - dragging.value.startX))))
  target.y = Math.max(8, Math.min(250, Math.round(dragging.value.origY + (event.clientY - dragging.value.startY))))
}

function endDrag() { dragging.value = null }

function addNode(role) {
  if (nodes.value.length >= 8) { error.value = '最多 8 个 DAG 节点'; return }
  error.value = ''
  const extraIdx = Math.max(0, nodes.value.length - 5)
  const suffix = nodes.value.filter(n => n.role === role).length + 1
  const id = `${role}_${suffix}`
  // Place newly added nodes cleanly without colliding with default 5-node coordinates.
  nodes.value.push({ id, role, dependsOn: [], skillId: null, x: 30 + (extraIdx % 3) * 190, y: 265, modelTier: 'balanced', maxUsdBudget: 0.05, hitlCheckpoint: false })
  selectedId.value = id
}

function toggleEdgeFromSelected() {
  if (!selectedNode.value || !connectFrom.value || connectFrom.value === selectedNode.value.id) return
  const deps = selectedNode.value.dependsOn
  const idx = deps.indexOf(connectFrom.value)
  if (idx >= 0) deps.splice(idx, 1)
  else deps.push(connectFrom.value)
}

async function validateOnServer() {
  error.value = ''; notice.value = ''
  try {
    const { data } = await api.post('/ai/work/dag/bundles/validate', {
      name: bundleName.value, description: bundleDesc.value, nodes: nodes.value,
    })
    validation.value = data
    notice.value = `Kahn 校验通过：${data.layerCount} 层 · ${data.hitlCount} 个人工检查点 · 预算上限 $${data.totalBudgetCap}`
  } catch (e) {
    validation.value = null
    error.value = errorMessage(e)
  }
}

async function exportBundle() {
  error.value = ''; notice.value = ''
  try {
    const { data } = await api.post('/ai/work/dag/bundles/export', {
      name: bundleName.value, description: bundleDesc.value, nodes: nodes.value,
    })
    downloadBlob(new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }), `${bundleName.value}.yangbin-workflow.json`)
    notice.value = `已导出可分享工作流包 (${data.bundleSha256.slice(0, 12)})`
  } catch (e) {
    error.value = errorMessage(e)
  }
}

function applyToRunner() {
  emit('apply-plan', {
    nodes: nodes.value.map(({ id, role, dependsOn, skillId }) => ({ id, role, dependsOn, skillId })),
    pauseAfterNodeIds: nodes.value.filter(n => n.hitlCheckpoint).map(n => n.id),
  })
  notice.value = '已同步自定义编排，可直接填写任务需求并启动并行协作。'
}
</script>

<template>
  <section class="visual-dag-editor" data-testid="visual-dag-editor" aria-label="可视化 Work DAG 编辑器">
    <div class="vde-bar">
      <input v-model="bundleName" maxlength="80" aria-label="工作流名称" data-testid="vde-name" />
      <button type="button" @click="addNode('researcher')" data-testid="vde-add-researcher">+ 检索节点</button>
      <button type="button" @click="addNode('analyst')">+ 分析节点</button>
      <button type="button" @click="validateOnServer" class="vde-primary" data-testid="vde-validate">服务端 Kahn 校验</button>
      <button type="button" @click="exportBundle" data-testid="vde-export">导出工作流包</button>
      <button type="button" @click="applyToRunner" data-testid="vde-apply">应用到协作运行器</button>
    </div>

    <p v-if="error" class="vde-error" role="alert">{{ error }}</p>
    <p v-if="notice" class="vde-notice" role="status">{{ notice }}</p>

    <div class="vde-workspace">
      <div class="vde-canvas-scroll">
        <svg class="vde-canvas" viewBox="0 0 760 345" @pointermove="onMove" @pointerup="endDrag" @pointerleave="endDrag" data-testid="vde-svg-canvas">
        <defs>
          <marker id="vde-arrow" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
            <path d="M 0 1 L 8 5 L 0 9 z" fill="#64748b" />
          </marker>
        </defs>
        <path v-for="edge in edges" :key="edge.id" :d="edge.d" fill="none" stroke="#94a3b8" stroke-width="2" marker-end="url(#vde-arrow)" />
        <g v-for="node in nodes" :key="node.id" :transform="`translate(${node.x}, ${node.y})`" class="vde-node" :class="{ selected: node.id === selectedId }" :data-vde-node="node.id" @pointerdown="startDrag(node, $event)">
          <rect width="132" height="60" rx="10" :fill="node.hitlCheckpoint ? '#ecfdf5' : '#ffffff'" :stroke="node.id === selectedId ? '#2563eb' : node.hitlCheckpoint ? '#059669' : '#cbd5e1'" stroke-width="1.6" />
          <text x="10" y="22" font-size="11.5" font-weight="700" fill="#0f172a">{{ node.id }}</text>
          <text x="10" y="38" font-size="10" fill="#475569">{{ roleLabels[node.role] || node.role }}</text>
          <text x="10" y="52" font-size="9.5" fill="#0369a1">{{ node.modelTier }} · ${{ node.maxUsdBudget }}{{ node.hitlCheckpoint ? ' · HITL' : '' }}</text>
        </g>
        </svg>
      </div>

      <aside v-if="selectedNode" class="vde-inspector" data-testid="vde-node-inspector">
        <h3>节点属性 · {{ selectedNode.id }}</h3>
        <label>模型档位
          <select v-model="selectedNode.modelTier" data-testid="vde-tier-select">
            <option value="economy">economy</option>
            <option value="balanced">balanced</option>
            <option value="pro">pro</option>
          </select>
        </label>
        <label>预算上限 (USD)
          <input type="number" step="0.01" min="0" max="5" v-model.number="selectedNode.maxUsdBudget" />
        </label>
        <label class="vde-check">
          <input type="checkbox" v-model="selectedNode.hitlCheckpoint" data-testid="vde-hitl-toggle" /> 启用 HITL 人工检查点
        </label>
        <div class="vde-edge-ctrl">
          <select v-model="connectFrom" aria-label="选择上游依赖">
            <option value="">切换上游依赖…</option>
            <option v-for="other in nodes.filter(n => n.id !== selectedNode.id)" :key="other.id" :value="other.id">{{ other.id }}</option>
          </select>
          <button type="button" @click="toggleEdgeFromSelected" :disabled="!connectFrom">连接 / 断开</button>
        </div>
      </aside>
    </div>
  </section>
</template>

<style scoped>
.visual-dag-editor{border:1px solid #d5e3df;background:#f8fbfa;border-radius:14px;padding:14px;margin:12px 0;display:flex;flex-direction:column;gap:10px}
.vde-bar{display:flex;gap:8px;flex-wrap:wrap;align-items:center}
.vde-bar input{flex:1;min-width:160px;border:1px solid #cbd5e1;border-radius:8px;padding:7px 10px;font-size:12px;background:#fff}
.vde-bar button,.vde-edge-ctrl button{border:1px solid #cbd5e1;background:#fff;border-radius:8px;padding:7px 10px;font-size:12px;cursor:pointer}
.vde-primary{background:#0f766e!important;color:#fff!important;border-color:#0f766e!important;font-weight:600}
.vde-workspace{display:grid;grid-template-columns:minmax(0,1fr) 248px;gap:12px;align-items:start}
.vde-canvas-scroll{width:100%;overflow-x:auto;border:1px solid #dbe4e8;border-radius:12px;background:#ffffff}
.vde-canvas{display:block;width:100%;min-width:680px;height:auto;background:#ffffff;touch-action:none}
.vde-node{cursor:grab}
.vde-inspector{background:#fff;border:1px solid #dbe4e8;border-radius:12px;padding:12px;display:flex;flex-direction:column;gap:8px;font-size:12px}
.vde-inspector h3{margin:0;font-size:13px;color:#0f172a}
.vde-inspector label{display:flex;flex-direction:column;gap:4px;color:#475569}
.vde-inspector input,.vde-inspector select{border:1px solid #cbd5e1;border-radius:6px;padding:5px 7px;font-size:12px}
.vde-check{flex-direction:row!important;align-items:center;gap:6px!important}
.vde-edge-ctrl{display:flex;flex-direction:column;gap:6px}
.vde-edge-ctrl select{width:100%}
.vde-error{margin:0;padding:8px;border-radius:8px;background:#fef2f2;color:#b91c1c;font-size:12px}
.vde-notice{margin:0;padding:8px;border-radius:8px;background:#ecfdf5;color:#065f46;font-size:12px}
@media(max-width:760px){.vde-workspace{grid-template-columns:1fr}.vde-canvas{min-width:0}}
</style>
