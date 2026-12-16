<script setup>
import { computed } from 'vue'

const props = defineProps({ summary: Object })
const actions = new Set(['redacted', 'audit_flagged', 'blocked'])
const categoryLabels = Object.freeze({ private_key: '私钥', api_key: 'API 密钥', bearer_token: '访问令牌', jwt: '身份令牌', china_mobile: '手机号', china_resident_id: '身份证', payment_card: '银行卡', email: '邮箱' })
// Render only allowlisted summary fields. Findings, samples and arbitrary server text
// never enter the badge, its accessible label, or an HTML attribute.
const action = computed(() => actions.has(props.summary?.action) ? props.summary.action : '')
const count = computed(() => Number.isSafeInteger(props.summary?.redactedCount) && props.summary.redactedCount >= 0 ? props.summary.redactedCount : null)
const categories = computed(() => [...new Set(Array.isArray(props.summary?.categories) ? props.summary.categories : [])].filter(key => Object.hasOwn(categoryLabels, key)).map(key => categoryLabels[key]))
const label = computed(() => action.value === 'redacted' ? count.value === null ? '已自动脱敏敏感信息' : `已自动脱敏 ${count.value} 处敏感信息` : action.value === 'blocked' ? '已阻止发送敏感信息' : '安全审计命中')
</script>

<template>
  <div v-if="action" class="pii-guard-badge" :class="`pii-${action}`" data-testid="pii-guard-badge" :data-action="action" role="status">
    <svg aria-hidden="true" viewBox="0 0 20 20" fill="none"><path d="M10 2 16 4.5V9c0 4-2.4 6.7-6 9-3.6-2.3-6-5-6-9V4.5L10 2Z"/><path d="m7 10 2 2 4-4"/></svg>
    <span class="pii-message"><strong>{{label}}</strong><small v-if="categories.length">{{categories.join('、')}}</small><small v-if="action==='blocked'">未发送至模型</small><small v-else-if="action==='audit_flagged'">已按审计模式放行</small></span>
  </div>
</template>

<style scoped>
.pii-guard-badge{display:flex;align-items:flex-start;gap:7px;width:fit-content;max-width:100%;box-sizing:border-box;margin:10px 0;padding:7px 10px;border:1px solid #b7dacf;border-radius:9px;background:#edf7f2;color:#25644f;font-size:12px;line-height:1.5;overflow-wrap:anywhere}.pii-guard-badge svg{width:16px;height:16px;flex:none;margin-top:1px;stroke:currentColor;stroke-width:1.5;stroke-linecap:round;stroke-linejoin:round}.pii-message{display:flex;flex-wrap:wrap;align-items:baseline;gap:2px 9px;min-width:0}.pii-message strong{font-size:12px;font-weight:600;color:inherit}.pii-message small{font-size:11px;color:inherit;opacity:.85}.pii-audit_flagged{background:#fff8e9;border-color:#e8d6a6;color:#866021}.pii-blocked{background:#fff1ef;border-color:#edc5c0;color:#9c403a}@media(max-width:600px){.pii-message{flex-direction:column;gap:1px}.pii-guard-badge{padding:7px 9px}}
</style>
