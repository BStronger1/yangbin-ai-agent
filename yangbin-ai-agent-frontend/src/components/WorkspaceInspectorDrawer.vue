<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { useOverlay } from '../composables/useOverlay'
const props = defineProps({ snapshot: { type: Object, required: true } })
const open = defineModel({ type: Boolean })
const tabs = [
  ['router','路由与级联','Router / Cascade'], ['grounding','事实核验','Grounding'],
  ['security','安全审计','Security'], ['sla','架构与 SLA','WAL / Prefix'],
]
const dialog = ref(null), active = ref(0)
const rows = computed(() => (props.snapshot[tabs[active.value][0]] || []).filter(([,value]) => value != null))
function close() { open.value = false }
useOverlay(open, dialog, close)
watch([open, () => props.snapshot.preferred], () => {
  active.value = Math.max(0, tabs.findIndex(([key]) => key === props.snapshot.preferred))
})
async function move(event) {
  const targets = { ArrowRight: 1, ArrowLeft: -1, ArrowDown: 2, ArrowUp: -2, Home: -active.value, End: 3 - active.value }
  if (!Object.hasOwn(targets, event.key)) return
  event.preventDefault()
  active.value = (active.value + targets[event.key] + tabs.length) % tabs.length
  await nextTick()
  dialog.value?.querySelector('[aria-selected=true]')?.focus()
}
</script>

<template>
  <dialog ref="dialog" v-if="open" aria-label="Workspace Inspector" @click.self="close">
    <section>
      <header><div><h2>Inspector</h2><p>{{ snapshot.title }}</p></div><button aria-label="关闭 Inspector" @click="close">×</button></header>
      <div role="tablist" aria-label="检查维度" @keydown="move">
        <button v-for="([key,label,en],i) in tabs" :key="key" :id="`inspect-${key}`" role="tab" :aria-selected="active === i"
          :tabindex="active === i ? 0 : -1" aria-controls="inspect-panel" @click="active = i">{{ label }}<small>{{ en }}</small></button>
      </div>
      <div role="tabpanel" id="inspect-panel" tabindex="0" :aria-labelledby="`inspect-${tabs[active][0]}`">
        <dl v-if="rows.length"><div v-for="[label,value] in rows" :key="label"><dt>{{ label }}</dt><dd>{{ value }}</dd></div></dl>
        <p v-else>当前工作区暂无该维度的数据。</p>
      </div>
      <p class="source">{{ snapshot.source || '仅展示本页已有数据，不额外发起请求。' }}</p>
    </section>
  </dialog>
</template>

<style scoped>
dialog{margin:0 0 0 auto;width:min(440px,100%);max-width:100%;height:100dvh;max-height:100dvh;color:#132440;border:0;box-shadow:-12px 0 60px #0f254224}
dialog::backdrop{background:#0f203b55}
section{padding:28px;min-height:100%;background:#f7f9fc;overflow-wrap:anywhere}
header{display:flex;justify-content:space-between;align-items:start;gap:12px;margin-bottom:26px}
h2{font-size:24px;letter-spacing:-.6px}
p,dt{color:#50617b;font-size:13px;line-height:1.7}
button{border:1px solid #d9e0ec;background:white;color:#304565;border-radius:10px;font-size:14px;font-weight:650}
header button{font-size:24px;width:40px;height:40px;flex:none}
[role=tablist]{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px}
[role=tab]{padding:13px;text-align:left}
small{display:block;font:11px var(--yb-font-mono);margin-top:5px}
button:hover{border-color:#2753cc}
[aria-selected=true]{background:#173eaa;color:white;outline:2px solid transparent}
[role=tabpanel]{border:1px solid #e1e6ed;border-radius:14px;margin:20px 0;padding:4px 18px;background:white}
[role=tabpanel] p,dl div{padding:17px 0}
dl div+div{border-top:1px solid #e5e9f0}
dd{font-size:16px;font-weight:600;margin-top:4px;line-height:1.6}
:focus-visible{outline:3px solid #2453c8;outline-offset:2px}
@media(max-width:520px){section{padding:20px}dialog{width:100vw}}
</style>