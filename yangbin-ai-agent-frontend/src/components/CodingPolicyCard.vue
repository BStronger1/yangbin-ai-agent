<script setup>
import { computed } from 'vue'
const props = defineProps({ notice: { type: Object, required: true } })
// Policy payloads can contain paths or private configuration. Render only known codes.
const reasons = {
  POLICY_PROTECTED_PATH: '项目策略禁止修改此路径。',
  POLICY_SELF_MODIFICATION_BLOCKED: '禁止通过工具修改项目策略文件。',
  POLICY_TURN_FILE_LIMIT: '本轮修改文件数量将超过项目策略上限。',
  POLICY_TURN_BYTE_LIMIT: '本轮累计写入字节数将超过项目策略上限。',
  POLICY_MCP_DISABLED: '项目策略已禁用外部 MCP 调用。',
  POLICY_INVALID: '项目策略格式无效，写操作已安全停止。',
  POLICY_TOO_LARGE: '项目策略文件超过 32 KiB，写操作已安全停止。',
  POLICY_LINK_REJECTED: '项目策略文件不能是链接，写操作已安全停止。',
  POLICY_READ_ERROR: '无法安全读取项目策略，写操作已停止。',
  POLICY_INVALID_PATH: '项目策略无法验证此路径，写操作已停止。',
  POLICY_LOCAL_UNSUPPORTED: '本机执行器无法验证项目策略要求，写操作已停止。',
  POLICY_APPROVAL_REQUIRED: '项目策略要求审批此路径的写操作。',
}
const reason = computed(() => reasons[props.notice.code] || '项目安全策略已阻止本次工具操作。')
const approval = computed(() => props.notice.code === 'POLICY_APPROVAL_REQUIRED')
const title = computed(() => !approval.value ? '项目策略已拦截' : props.notice.resolved === true ? '项目策略审批已通过' : props.notice.resolved === false ? '项目策略审批已拒绝' : '项目策略要求审批')
const advice = computed(() => {
  if (approval.value) return props.notice.resolved == null ? '请在审批区域核对本次操作后决定是否批准；审批不会解除其他项目限制。' : '审批结果仅适用于本次操作，后续操作仍受项目策略约束。'
  if (['POLICY_TURN_FILE_LIMIT', 'POLICY_TURN_BYTE_LIMIT'].includes(props.notice.code)) return '请缩小本轮改动范围，分步检查后再提交任务。'
  if (props.notice.code === 'POLICY_MCP_DISABLED') return '请使用当前项目允许的本地能力；如需调整限制，请由项目维护者审核。'
  return '请检查任务范围并由项目维护者审核策略；重试或更换工具不会解除此限制。'
})
</script>
<template>
  <section class="coding-policy-card" data-testid="coding-policy-card" role="status" :data-policy-code="Object.hasOwn(reasons, notice.code) ? notice.code : 'POLICY_DENIED'">
    <div class="policy-heading"><span aria-hidden="true" class="policy-icon">{{ approval ? '◷' : '!' }}</span><h3>{{ title }}</h3><span class="policy-effect" v-if="!approval && notice.noEffect">未执行 · 无副作用</span></div>
    <p>{{ reason }}</p><p class="policy-advice">{{ advice }}</p>
  </section>
</template>
<style scoped>
.coding-policy-card{min-width:0;max-width:100%;box-sizing:border-box;border:1px solid #e6ca94;border-radius:12px;padding:16px 18px;margin:16px 0;background:#fff9eb;color:#6f4d16;overflow-wrap:anywhere}.policy-heading{display:flex;align-items:center;gap:9px;flex-wrap:wrap}.policy-icon{display:inline-flex;align-items:center;justify-content:center;width:20px;height:20px;flex-shrink:0;border:1px solid #bb8739;border-radius:50%;font-size:12px;font-weight:700}.policy-heading h3{font-size:13px;line-height:1.6;margin:0}.policy-effect{font-size:10px;padding:3px 7px;border-radius:999px;background:#f7ebce;margin-left:auto}.coding-policy-card p{font-size:12px;line-height:1.8;margin:10px 0 0}.coding-policy-card .policy-advice{font-size:11px;color:#856b42}@media(max-width:600px){.coding-policy-card{padding:14px}.policy-effect{margin-left:29px}}
</style>
