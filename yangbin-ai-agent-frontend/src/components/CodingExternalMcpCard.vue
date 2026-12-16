<script setup>
import { computed } from 'vue'
import { externalMcpApproval, safeMcpText, safeMcpJson } from '../external-mcp-display'
const props = defineProps({ call: { type: Object, required: true } })
const details = computed(() => props.call.end?.externalMcp || props.call.resolved?.externalMcp || props.call.approval?.externalMcp || props.call.start?.externalMcp || {})
const args = computed(() => externalMcpApproval(props.call.approval || props.call.start || { arguments: details.value }))
const approval = computed(() => {
  if (props.call.resolved?.approved === false) return 'rejected'
  if (props.call.resolved?.approved === true) return 'approved'
  return details.value.approvalStatus || (props.call.approval ? 'pending' : 'unknown')
})
const labels = { pending: '等待审批', approved: '已允许', rejected: '已拒绝', allow: '任务已授权', unknown: '审批记录缺失' }
const duration = computed(() => Number.isFinite(details.value.durationMs) && details.value.durationMs >= 0 ? `${Math.round(details.value.durationMs)} ms` : '耗时待记录')
const result = computed(() => safeMcpJson(details.value.result ?? props.call.end?.output ?? '', 6000))
const effect = computed(() => props.call.end?.mutationReceipt?.effect || details.value.effect || props.call.end?.effect)
</script>
<template>
  <section class="external-mcp-card" aria-label="外部 MCP 工具调用" data-testid="coding-external-mcp" :data-approval="approval">
    <header><strong>外部 MCP 工具调用</strong><span :class="{ rejected: approval === 'rejected' || call.end?.ok === false }" data-testid="external-mcp-status">{{ labels[approval] || labels.unknown }}</span></header>
    <p class="mcp-target"><span>服务器</span><strong v-if="details.serverName">{{ safeMcpText(details.serverName, 120) }}</strong><code>{{ args.serverId }}</code></p>
    <p class="mcp-target"><span>工具</span><code>{{ args.toolName }}</code></p>
    <details class="mcp-arguments"><summary>参数摘要（已脱敏）</summary><pre>{{ args.summary }}</pre></details>
    <p v-if="approval === 'pending'" class="mcp-note">可能产生外部副作用，等待你在审批卡片中允许这次操作。</p>
    <p v-else-if="approval === 'rejected' || effect === 'NO_EFFECT'" class="mcp-note">未向外部服务发送调用 · NO_EFFECT</p>
    <p v-else-if="call.end?.ok === false" class="mcp-note">{{ safeMcpText(call.end.error || '外部工具调用未完成。', 240) }}</p>
    <p v-if="effect === 'UNKNOWN' || effect === 'UNKNOWN_EFFECT'" class="mcp-note">请求可能已到达外部服务，执行结果未知；重试前请先核对。</p>
    <p class="mcp-meta">{{ duration }}<span v-if="call.end"> · {{ call.end.ok === true ? '调用完成' : '调用未完成' }}</span><span v-if="details.truncated || result.includes('（已截断）')"> · 结果已截断</span></p>
    <pre v-if="call.end?.ok === true && result" class="mcp-result" data-testid="external-mcp-result">{{ result }}</pre>
  </section>
</template>
<style scoped>
.external-mcp-card{box-sizing:border-box;min-width:0;max-width:100%;margin:14px 0;padding:14px;border:1px solid var(--yb-border,#e1e7ef);border-radius:12px;background:var(--yb-bg-surface,#fff);font-size:12px;overflow-wrap:anywhere}.external-mcp-card header{display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:8px}.external-mcp-card header>strong{font-size:13px}.external-mcp-card header>span{background:#eaf2fb;color:#355d89;padding:4px 8px;border-radius:12px;font-size:11px}.external-mcp-card header>span.rejected{background:#fff0df;color:#865414}.mcp-target{display:flex;gap:8px;flex-wrap:wrap;line-height:1.6;margin:9px 0}.mcp-target>span,.mcp-meta{color:#718096}.mcp-target code,.mcp-target strong{min-width:0;overflow-wrap:anywhere}.mcp-arguments summary{cursor:pointer;color:#526884;line-height:1.8}.external-mcp-card pre{box-sizing:border-box;min-width:0;max-width:100%;white-space:pre-wrap;overflow-wrap:anywhere;word-break:break-word;font:11px/1.8 ui-monospace,monospace;padding:10px;border-radius:8px;background:var(--yb-bg-soft,#f5f7fb);margin:8px 0}.mcp-result{max-height:300px;overflow-y:auto}.mcp-note{line-height:1.8;color:#6b7280}.mcp-meta{font-size:11px}@media(max-width:600px){.external-mcp-card{padding:11px}}
</style>
<style scoped>
.mcp-arguments pre{max-height:180px;overflow-y:auto}
</style>
