<script setup>
import { computed } from 'vue'
const props = defineProps({ call: { type: Object, required: true } })
const result = computed(() => {
  const event = props.call.end
  if (!event) return null
  if (event.knowledgeSearch && typeof event.knowledgeSearch === 'object') return event.knowledgeSearch
  if (event.result && typeof event.result === 'object') return event.result
  try { return typeof event.output === 'string' ? JSON.parse(event.output) : event.output || null } catch { return null }
})
const args = computed(() => props.call.start?.arguments || result.value || {})
const hits = computed(() => Array.isArray(result.value?.hits) ? result.value.hits.slice(0, 10) : [])
const failed = computed(() => props.call.end?.ok === false || Boolean(result.value?.error))
const modalities = { all: '全部模态', text: '正文', table: '表格', figure: '图像', ocr_page: 'OCR 页面' }
</script>

<template>
  <section class="coding-knowledge-card" aria-label="知识库检索" data-testid="coding-knowledge-search">
    <header><strong>知识库检索</strong><span class="knowledge-status" :class="{ failed }">{{ !call.end ? '正在检索' : failed ? '检索未完成' : hits.length + ' 条命中' }}</span></header>
    <p class="knowledge-query"><span>关键词</span>{{ args.query || '关键词未记录' }}</p>
    <p class="knowledge-filter"><span>{{ modalities[args.modality] || '全部模态' }}</span><small>公共资料与当前账号资料 · 只读查询</small></p>
    <p v-if="failed" class="knowledge-error" role="status">{{ call.end?.error || result?.error || '知识库暂时不可用，请稍后重试。' }}</p>
    <ol v-else-if="hits.length" class="knowledge-hits">
      <li v-for="(hit, index) in hits" :key="hit.citation || hit.documentId || index" data-testid="knowledge-hit">
        <div class="knowledge-hit-heading"><strong>{{ hit.title || '未命名资料' }}</strong><span v-if="hit.pageNo != null" class="knowledge-badge">第 {{ hit.pageNo }} 页</span><span v-if="hit.modality" class="knowledge-badge">{{ modalities[hit.modality] || hit.modality }}</span></div>
        <p v-if="hit.citation" class="knowledge-citation">{{ hit.citation }}</p>
        <p v-if="hit.excerpt" class="knowledge-excerpt">{{ hit.excerpt }}</p>
      </li>
    </ol>
    <p v-else-if="call.end && result" class="knowledge-empty">没有找到匹配资料，可调整关键词后重试。</p>
    <p v-else-if="call.end" class="knowledge-empty">检索回执不完整，暂时无法显示引用资料。</p>
  </section>
</template>

<style scoped>
.coding-knowledge-card{box-sizing:border-box;margin:14px 0;padding:13px;border:1px solid var(--yb-border,#e1e7ef);border-radius:11px;background:var(--yb-bg-surface,#fff);font-size:12px;min-width:0;max-width:100%;overflow-wrap:anywhere}.coding-knowledge-card header{display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:8px}.coding-knowledge-card header>strong{font-size:13px}.knowledge-status{font-size:10px;border-radius:12px;padding:4px 8px;background:#eaf2fb;color:#355d89}.knowledge-status.failed{background:#fff0df;color:#865414}.knowledge-query{line-height:1.7;margin:10px 0 6px}.knowledge-query>span{color:#738297;margin-right:10px}.knowledge-filter{display:flex;align-items:center;flex-wrap:wrap;gap:7px;margin:0;color:#728397}.knowledge-filter>span,.knowledge-badge{display:inline-block;background:#f0f3f7;padding:3px 7px;border-radius:5px;font-size:10px}.knowledge-filter small{font-size:10px}.knowledge-hits{list-style:none;padding:0;margin:12px 0 0;display:grid;gap:9px}.knowledge-hits li{min-width:0;padding:10px;background:var(--yb-bg-subtle,#f7f9fb);border-radius:8px}.knowledge-hit-heading{display:flex;align-items:center;flex-wrap:wrap;gap:6px}.knowledge-hit-heading strong{font-size:12px;min-width:0}.knowledge-citation{font-size:10px;color:#657b94;line-height:1.6;margin:6px 0}.knowledge-excerpt{font-size:11px;color:#55667c;line-height:1.8;margin:6px 0 0;white-space:pre-wrap}.knowledge-empty,.knowledge-error{font-size:11px;line-height:1.8;color:#728397}.knowledge-error{color:#8a5724}@media(max-width:600px){.coding-knowledge-card{padding:11px}}
</style>
