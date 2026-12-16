<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { isComposing, useOverlay } from '../composables/useOverlay'

const open = defineModel({ type: Boolean })
const emit = defineEmits(['inspect'])
const router = useRouter(), route = useRoute()
const dialog = ref(null), query = ref(''), active = ref(0)
const commands = [
  ['通用对话', 'Chat', '/assistant?mode=chat'],
  ['编程工作台', 'Coding Agent', '/coding'],
  ['工作任务', 'Work Desk', '/work/weekly-report'],
  ['知识库', 'Knowledge · RAG', '/knowledge'],
  ['项目记忆图谱', 'Memory Graph', '/coding?panel=memory'],
  ['治理与运行状态', 'Governance', '/governance'],
  ['评测工作台', 'Eval Studio', '/governance#eval-studio'],
  ['免登录交互演示', 'Demo', '/demo'],
  ['打开检查器', 'Inspector'],
]
const matches = computed(() => {
  const letters = [...query.value.toLowerCase().replace(/\s/g, '')]
  return commands.filter(command => {
    const text = command.slice(0, 2).join(' ').toLowerCase()
    let pos = -1
    return letters.every(letter => (pos = text.indexOf(letter, pos + 1)) !== -1)
  })
})
function close() { open.value = false }
useOverlay(open, dialog, close)
watch(open, value => { if (value) { query.value = ''; active.value = 0 } })
watch(query, () => { active.value = 0 })
watch(active, () => dialog.value?.querySelector('[aria-selected=true]')?.scrollIntoView({ block: 'nearest' }), { flush: 'post' })
function shortcut(event) {
  if (isComposing(event) || event.altKey || !(event.ctrlKey || event.metaKey) || event.key.toLowerCase() !== 'k') return
  event.preventDefault()
  if (!event.repeat) open.value = !open.value
}
onMounted(() => window.addEventListener('keydown', shortcut, true))
onBeforeUnmount(() => window.removeEventListener('keydown', shortcut, true))
async function run(command) {
  if (!command) return
  close()
  await nextTick()
  const path = command[2]
  if (!path) return emit('inspect')
  // A fresh document isolates the offline demo from cached workspace polling.
  if (path === '/demo' && route.path !== path) return location.assign(path)
  if (path === '/coding?panel=memory' && route.path === '/coding') {
    return router.push({ path: '/coding', query: { ...route.query, panel: 'memory' } })
  }
  if (route.fullPath !== path) await router.push(path)
  if (path.endsWith('#eval-studio')) {
    await nextTick()
    const studio = document.getElementById('eval-studio')
    if (studio) {
      studio.open = true
      studio.querySelector('summary')?.focus()
      studio.scrollIntoView({ block: 'start' })
    }
  }
}
function navigate(event) {
  if (isComposing(event) || !matches.value.length) return
  if (event.key === 'Enter') { event.preventDefault(); return run(matches.value[active.value]) }
  if (!['ArrowDown', 'ArrowUp'].includes(event.key)) return
  event.preventDefault()
  const n = matches.value.length
  active.value = (active.value + (event.key === 'ArrowDown' ? 1 : -1) + n) % n
}
</script>

<template>
  <dialog v-if="open" ref="dialog" aria-label="命令面板" @click.self="close">
    <div class="search">
      <input v-model="query" role="combobox" aria-label="搜索命令" aria-expanded="true" aria-autocomplete="list"
        aria-controls="commands" :aria-activedescendant="matches.length ? `cmd-${active}` : undefined"
        placeholder="搜索工作台或操作…" autocomplete="off" @keydown="navigate" />
      <button aria-label="关闭命令面板" @click="close">Esc</button>
    </div>
    <ul id="commands" role="listbox" aria-label="可用命令">
      <li v-for="(item,i) in matches" :id="`cmd-${i}`" :key="item[0]" role="option" :aria-selected="active === i"
        @mousedown.prevent @click="run(item)"><span>{{ item[0] }}</span><small>{{ item[1] }}</small></li>
    </ul>
    <footer role="status">{{ matches.length ? '↑ ↓ 选择　↵ 执行　Esc 关闭' : '没有匹配的命令，请换个关键词' }}</footer>
  </dialog>
</template>

<style scoped>
dialog{width:min(540px,94vw);max-height:82dvh;margin:9dvh auto 0;border:none;border-radius:18px;box-shadow:0 22px 90px #07183340;color:#132440}
dialog[open]{display:flex;flex-direction:column}
dialog::backdrop{background:#08193480;backdrop-filter:blur(3px)}
.search,li{display:flex;align-items:center;justify-content:space-between;gap:10px}
.search{padding:16px;border-bottom:1px solid #e1e6ed}
input{border:none;min-width:0;flex:1;padding:8px;font-size:16px;border-radius:6px}
button{background:#f1f5f9;color:#334155;border:1px solid #cbd5e1;padding:6px 9px;border-radius:6px}
:focus-visible{outline:3px solid #2453c8;outline-offset:1px}
ul{overflow:auto;padding:8px}
li{padding:12px;border-radius:9px;cursor:pointer;font-size:14px}
small,footer{color:#475569;font-size:12px}
li:hover{background:#edf3ff}
li[aria-selected=true]{color:white;background:#1e40af;outline:2px solid transparent}
li[aria-selected=true] small{color:white}
footer{padding:12px 20px;border-top:1px solid #e1e6ed}
</style>