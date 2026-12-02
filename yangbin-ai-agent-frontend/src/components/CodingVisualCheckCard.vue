<script setup>
import { computed } from 'vue'
const props = defineProps({ summary: Object, checks: { type: Array, default: () => [] } })
const evidence = computed(() => {
  // Persisted summaries survive event pagination. Live events cover older servers.
  if (props.summary) return props.summary
  const beforeChecks = props.checks.filter(check => check.phase === 'before')
  const afterChecks = props.checks.filter(check => check.phase === 'after')
  const before = beforeChecks.at(-1), baselineIndex = props.checks.findLastIndex(check => check.phase === 'before')
  const after = props.checks.filter((check, index) => check.phase === 'after' && index > baselineIndex).at(-1)
  const widths = check => (check?.viewports || []).map(item => item.width).sort((a, b) => a - b).join(',')
  const healed = before?.passed === false && after?.passed === true && before.target === after.target && before.engine === after.engine && widths(before) === widths(after) && props.checks.indexOf(after) > props.checks.indexOf(before)
  return { before, after, beforeChecks: beforeChecks.length, afterChecks: afterChecks.length, healed }
})
const phases = computed(() => ['before', 'after'].map(phase => ({ phase, label: phase === 'before' ? '修前 (before)' : '修后 (after)', check: evidence.value[phase], count: evidence.value[phase + 'Checks'] || 0 })))
const count = value => Number.isFinite(Number(value)) ? Math.max(0, Number(value)) : 0
const metric = value => Array.isArray(value) ? value.length : count(value)
const engineName = value => value === 'browser_dom_audit' ? '浏览器实测' : value === 'static_dom_audit' ? '静态审计（未渲染）' : '未知引擎'
</script>
<template>
  <section class="coding-visual-card" aria-label="视觉自愈检查" data-testid="coding-visual-check">
    <header><strong>视觉检查 · 修前 → 修后</strong><span class="visual-status" :class="{ healed: evidence.healed === true }" data-testid="coding-visual-status">{{evidence.healed === true ? '已自愈通过' : '待修复'}}</span></header>
    <div class="visual-phases">
      <section v-for="item in phases" :key="item.phase" :data-testid="'visual-' + item.phase">
        <h3>{{item.label}}<small>{{item.count}} 次检查</small></h3>
        <template v-if="item.check">
          <p class="visual-engine">{{engineName(item.check.engine)}}<code>{{item.check.engine}}</code></p>
          <p class="visual-target">{{item.check.target}}</p>
          <dl class="visual-totals"><div><dt>溢出</dt><dd>{{count(item.check.overflowCount)}}</dd></div><div><dt>{{item.check.engine === 'static_dom_audit' ? '脚本语法错误' : 'Console 错误'}}</dt><dd>{{count(item.check.consoleErrorCount)}}</dd></div><div><dt>断图</dt><dd>{{count(item.check.brokenImageCount)}}</dd></div></dl>
          <ul class="visual-viewports"><li v-for="viewport in item.check.viewports || []" :key="viewport.width"><strong>{{viewport.width}}px</strong><span>溢出 {{viewport.overflow ? '是' : '否'}}<template v-if="viewport.overflowPx"> ({{viewport.overflowPx}}px)</template></span><span>错误 {{metric(viewport.consoleErrors)}} · 断图 {{metric(viewport.brokenImages)}}</span></li></ul>
          <p class="visual-outcome">{{item.check.passed === true ? '此轮检查通过' : '此轮检查未通过'}}</p>
        </template>
        <p v-else class="visual-empty">等待{{item.phase === 'before' ? '修前' : '修后'}}检查</p>
      </section>
    </div>
  </section>
</template>
<style scoped>
.coding-visual-card{margin:16px 0;border:1px solid var(--yb-border,#e3e7ed);border-radius:12px;padding:14px;min-width:0;max-width:100%;background:var(--yb-bg-surface,#fff);font-size:12px;overflow-wrap:anywhere}
header{display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:8px;margin-bottom:12px}header>strong{font-size:13px}.visual-status{padding:4px 8px;border-radius:12px;background:#fff3df;color:#8c591d;font-size:11px}.visual-status.healed{color:#216243;background:#e9f5ed}.visual-phases{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px}.visual-phases>section{min-width:0;padding:12px;border-radius:9px;background:var(--yb-bg-subtle,#f5f7fa)}h3{margin:0 0 9px;font-size:12px;display:flex;gap:6px;flex-wrap:wrap;align-items:center;justify-content:space-between}h3 small{font-size:10px;font-weight:400;color:var(--yb-ink-muted,#7d8797)}p{margin:5px 0;line-height:1.5}.visual-engine{color:var(--yb-ink-secondary,#55647a)}.visual-engine code{display:block;font-size:10px}.visual-target{font-size:11px;color:var(--yb-ink-muted,#7d8797)}.visual-totals{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:8px;margin:12px 0}.visual-totals div{min-width:0}dt{color:var(--yb-ink-muted,#7d8797);font-size:10px;line-height:1.5}dd{margin:3px 0 0;font-size:18px;font-weight:600}.visual-viewports{list-style:none;padding:0;margin:0;display:grid;gap:6px}.visual-viewports li{display:flex;flex-wrap:wrap;gap:4px 9px;font-size:10px;line-height:1.6}.visual-viewports strong{font-weight:600}.visual-outcome,.visual-empty{font-size:10px;color:var(--yb-ink-muted,#7d8797)}@media(max-width:600px){.visual-phases{grid-template-columns:minmax(0,1fr)}.coding-visual-card{padding:11px}.visual-phases>section{padding:10px}}
</style>
