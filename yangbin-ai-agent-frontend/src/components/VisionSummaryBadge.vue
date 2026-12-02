<script setup>
import { computed } from 'vue'
const props = defineProps({ summary: Object })
const labels = { native_vision: '视觉理解', ocr_fallback: 'OCR 降级', preview_only: '纯文本·仅预览' }
const number = value => Number.isFinite(value) && value >= 0 ? Math.round(value) : null
const label = computed(() => labels[props.summary?.mode] || '')
const count = computed(() => number(props.summary?.imageCount))
const tokens = computed(() => number(props.summary?.estimatedVisionTokens))
</script>
<template>
  <div v-if="label" class="vision-summary" data-testid="vision-summary" :data-mode="summary.mode">
    <span>{{label}}<template v-if="count !== null"> · {{count}}张图</template><template v-if="summary.mode === 'native_vision' && tokens !== null"> · ~{{tokens}} vis-tok</template></span>
    <small v-if="summary.mode === 'native_vision' && tokens !== null">估算，非计费用量</small>
  </div>
</template>
<style scoped>
.vision-summary{display:flex;flex-wrap:wrap;align-items:center;gap:4px 8px;margin:8px 0;font-size:11px;color:var(--yb-accent,#477ac5);overflow-wrap:anywhere}.vision-summary>span{padding:4px 8px;border-radius:6px;background:var(--yb-accent-soft,#eef4fc);max-width:100%}.vision-summary>small{font-size:10px;color:var(--yb-ink-muted,#7d8797)}
</style>
