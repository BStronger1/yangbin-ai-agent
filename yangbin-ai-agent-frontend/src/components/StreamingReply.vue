<script setup>
import ReplyMarkdown from './ReplyMarkdown.vue'
defineProps({ text: { type: String, default: '' }, running: Boolean, ttftMs: Number })
</script>
<template>
  <div class="streaming-reply" data-testid="streaming-reply">
    <ReplyMarkdown v-if="text" :text="text"/>
    <div v-if="running" class="streaming-progress" role="status"><span class="streaming-cursor" data-testid="streaming-cursor" aria-hidden="true"></span><span>{{text ? '正在生成' : '正在处理任务…'}}</span><small v-if="ttftMs != null" data-testid="streaming-ttft">首字 {{Math.round(ttftMs)}} ms</small></div>
  </div>
</template>
<style>
.streaming-reply{min-width:0;max-width:100%;overflow-wrap:anywhere}.streaming-progress{display:flex;align-items:center;flex-wrap:wrap;gap:8px;margin:10px 0;color:var(--yb-ink-muted,#697586);font-size:12px}.streaming-progress small{font-variant-numeric:tabular-nums}.streaming-cursor{display:inline-block;width:2px;height:15px;background:var(--yb-accent,#3768df);animation:streaming-blink 1s steps(2,start) infinite}@keyframes streaming-blink{to{opacity:0}}@media(prefers-reduced-motion:reduce){.streaming-cursor{animation:none}}
</style>
