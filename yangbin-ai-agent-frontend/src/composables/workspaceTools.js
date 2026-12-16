import { computed, inject, onActivated, onBeforeUnmount, onDeactivated, onMounted, provide, ref, shallowRef, watch } from 'vue'
import { useRoute } from 'vue-router'

const toolsKey = Symbol('workspace-tools')
export function provideWorkspaceTools() {
  const route = useRoute()
  const palette = ref(false), inspector = ref(false), sources = shallowRef([])
  const snapshot = computed(() => sources.value.at(-1)?.value ?? { title: route.meta.title })
  watch(() => route.fullPath, () => { palette.value = inspector.value = false })
  const tools = { palette, inspector, sources, snapshot }
  provide(toolsKey, tools)
  return tools
}

// Publish only the active view's projection. Cached Coding sessions can still
// receive events while hidden; they must never replace the visible snapshot.
export function useInspectorSnapshot(read) {
  const tools = inject(toolsKey)
  const source = computed(read)
  // A nested Work DAG temporarily supersedes the parent conversation.
  const attach = () => {
    if (!tools.sources.value.includes(source)) tools.sources.value = [...tools.sources.value, source]
  }
  const detach = () => { tools.sources.value = tools.sources.value.filter(item => item !== source) }
  onMounted(attach)
  onActivated(attach)
  onDeactivated(detach)
  onBeforeUnmount(detach)
  return tools
}

export function useTurnInspector(title, latest) {
  useInspectorSnapshot(() => {
    const turn = latest(), decision = turn?.routerDecision
    return {
      title: `${title} · 最近一轮`,
      router: [['任务状态', turn?.status], ['意图', decision?.intent], ['档位', decision?.tier],
        ['实际应用', decision?.applied == null ? null : decision.applied ? '是' : '否']],
      grounding: [['修复验证', turn?.verification?.status], ['验收项', turn?.verification?.obligations?.length]],
      sla: [['路由耗时 (ms)', decision?.routerLatencyMs]],
    }
  })
}