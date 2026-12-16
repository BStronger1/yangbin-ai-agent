<script setup>
import { computed } from 'vue'
const props = defineProps({ call: { type: Object, required: true } })
const text = (value, limit) => {
  if (typeof value !== 'string') return ''
  const clean = value.replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/g, '')
  if (clean.length <= limit) return clean
  const end = /[\uD800-\uDBFF]/.test(clean[limit - 1]) ? limit - 1 : limit
  return clean.slice(0, end) + '…'
}
const result = computed(() => {
  const event = props.call.end
  if (!event) return null
  const structured = event.skillLookup || event.result
  if (structured && typeof structured === 'object' && !Array.isArray(structured)) return structured
  try {
    // Older persisted events may only have JSON output; do not parse unbounded data.
    if (typeof event.output !== 'string' || event.output.length > 32000) return null
    const parsed = JSON.parse(event.output)
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : null
  } catch { return null }
})
const valid = computed(() => Array.isArray(result.value?.hits))
const hits = computed(() => valid.value ? result.value.hits.slice(0, 8).filter(hit => hit && typeof hit === 'object' && !Array.isArray(hit)).map(hit => ({
  id: text(hit.id, 128), name: text(hit.name, 120) || '未命名技能', category: text(hit.category, 80),
  summary: text(hit.summary, 240), instructionsExcerpt: text(hit.instructionsExcerpt, 1200),
  source: hit.source === 'built-in' ? 'Built-in' : hit.source === 'private' ? 'Private' : '来源未记录',
})) : [])
const failed = computed(() => props.call.end?.ok === false || Boolean(result.value?.error))
</script>

<template>
  <section class="coding-skill-card" aria-label="技能指引查询" data-testid="coding-skill-lookup">
    <header><strong>技能指引</strong><span class="skill-status" :class="{ failed }">{{ !call.end ? '正在查询' : failed ? '查询未完成' : valid ? hits.length + ' 项命中' : '回执不完整' }}</span></header>
    <p class="skill-boundary">只读查询 · 技能指引仅作参考，不授予工具权限</p>
    <p class="skill-scope">已启用的内置技能与当前账号私有技能</p>
    <p v-if="failed" class="skill-message" role="status">技能查询暂不可用、超时或已取消，可稍后重试。</p>
    <ol v-else-if="hits.length" class="skill-hits">
      <li v-for="(hit, index) in hits" :key="hit.id || index" data-testid="skill-hit">
        <div class="skill-heading"><strong>{{ hit.name }}</strong><span class="skill-source" data-testid="skill-source">{{ hit.source }}</span><span v-if="hit.category" class="skill-category">{{ hit.category }}</span></div>
        <p v-if="hit.summary" class="skill-summary" data-testid="skill-summary">{{ hit.summary }}</p>
        <details v-if="hit.instructionsExcerpt" class="skill-instructions">
          <summary>查看指引片段</summary>
          <p data-testid="skill-instructions">{{ hit.instructionsExcerpt }}</p>
        </details>
      </li>
    </ol>
    <p v-else-if="call.end && valid" class="skill-message">没有找到匹配技能，可调整关键词或技能 ID 后重试。</p>
    <p v-else-if="call.end" class="skill-message">技能回执不完整，暂时无法显示指引。</p>
  </section>
</template>

<style scoped>
.coding-skill-card{box-sizing:border-box;margin:14px 0;padding:13px;border:1px solid var(--yb-border,#e1e7ef);border-radius:11px;background:var(--yb-bg-surface,#fff);font-size:12px;min-width:0;max-width:100%;overflow-wrap:anywhere}
.coding-skill-card header{display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:8px}.coding-skill-card header>strong{font-size:13px}.skill-status{font-size:10px;border-radius:12px;padding:4px 8px;background:#edf5f0;color:#38644c}.skill-status.failed{background:#fff0df;color:#865414}.skill-boundary{margin:10px 0 5px;color:var(--yb-text-secondary,#55667c);line-height:1.7}.skill-scope{margin:0;color:#728397;font-size:11px;line-height:1.7}.skill-hits{list-style:none;padding:0;margin:12px 0 0;display:grid;gap:9px}.skill-hits li{min-width:0;max-width:100%;padding:10px;background:var(--yb-bg-subtle,#f7f9fb);border-radius:8px}.skill-heading{display:flex;align-items:center;flex-wrap:wrap;gap:6px;min-width:0}.skill-heading strong{min-width:0;max-width:100%;font-size:12px}.skill-source,.skill-category{display:inline-block;background:#eef2f7;padding:3px 7px;border-radius:5px;font-size:10px;max-width:100%;box-sizing:border-box}.skill-summary,.skill-instructions p{font-size:11px;color:var(--yb-text-secondary,#55667c);line-height:1.8;margin:7px 0 0;white-space:pre-wrap;overflow-wrap:anywhere}.skill-instructions{margin-top:8px;min-width:0}.skill-instructions summary{cursor:pointer;color:#526b88;line-height:1.8}.skill-message{font-size:11px;line-height:1.8;color:#728397}@media(max-width:600px){.coding-skill-card{padding:11px}}
</style>
