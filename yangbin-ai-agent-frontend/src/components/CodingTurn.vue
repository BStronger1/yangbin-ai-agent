<script setup>
import { computed } from 'vue'
import CodingToolEvent from './CodingToolEvent.vue'
import CodingTeam from './CodingTeam.vue'
import ReplyMarkdown from './ReplyMarkdown.vue'
import ServerCandidate from './ServerCandidate.vue'
import CodingVerification from './CodingVerification.vue'
import CodingVisualCheckCard from './CodingVisualCheckCard.vue'
import CodingVerifierCard from './CodingVerifierCard.vue'
import CodingKnowledgeSearchCard from './CodingKnowledgeSearchCard.vue'
import CodingExternalMcpCard from './CodingExternalMcpCard.vue'
import CodingSkillLookupCard from './CodingSkillLookupCard.vue'
import CodingPolicyCard from './CodingPolicyCard.vue'
import { codingApi } from '../api/coding'
const props = defineProps({projectId:String,turn:Object,sessionId:String,sessionStatus:String,statusText:String,modelText:String,localProject:Boolean})
defineEmits(['updated'])
const policyCode = event => {
  const code = event.policyViolation?.code || event.policyApproval?.code || event.errorCode || (event.type === 'error' ? event.code : null)
  return typeof code === 'string' && /^POLICY_[A-Z_]{1,60}$/.test(code) ? code : null
}
const policyCalls = computed(() => {
  const calls = new Map(), events = props.turn.events || []
  for (const event of events) {
    const code = policyCode(event)
    if (!code) continue
    const id = event.toolCallId || event.approvalId || event.seq
    const previous = calls.get(id)
    // A later denial supersedes an earlier approval request for the same call.
    if (previous && previous.code !== 'POLICY_APPROVAL_REQUIRED' && code === 'POLICY_APPROVAL_REQUIRED') continue
    const resolution = event.approvalId ? events.find(item => item.type === 'approval_resolved' && item.approvalId === event.approvalId) : null
    calls.set(id, { id, code, noEffect: event.mutationReceipt?.effect === 'NO_EFFECT' || event.outcome === 'NO_EFFECT' || previous?.noEffect === true, resolved: typeof resolution?.approved === 'boolean' ? resolution.approved : null })
  }
  return [...calls.values()]
})
const policyCallIds = computed(() => new Set((props.turn.events || []).filter(event => policyCode(event) && policyCode(event) !== 'POLICY_APPROVAL_REQUIRED').map(event => event.toolCallId).filter(Boolean)))
const policyApprovalIds = computed(() => new Set((props.turn.events || []).filter(event => policyCode(event) === 'POLICY_APPROVAL_REQUIRED').map(event => event.approvalId).filter(Boolean)))
const safeEvents = computed(() => (props.turn.events || []).filter(event => !policyCode(event) && !policyCallIds.value.has(event.toolCallId) && !(event.type === 'approval_resolved' && policyApprovalIds.value.has(event.approvalId))))
const knowledgeCalls = computed(() => {
  const calls = new Map()
  for (const event of safeEvents.value) {
    if (event.toolName !== 'knowledge_search') continue
    const id = event.toolCallId || event.seq
    if (!calls.has(id)) calls.set(id, { id })
    if (event.type === 'tool_start') calls.get(id).start = event
    if (event.type === 'tool_end') calls.get(id).end = event
  }
  return [...calls.values()]
})
const externalMcpCalls = computed(() => {
  const calls = new Map()
  for (const event of safeEvents.value) {
    if (event.toolName !== 'external_mcp_call') continue
    const id = event.toolCallId || event.approvalId || event.seq
    if (!calls.has(id)) calls.set(id, { id })
    const kind = { tool_start: 'start', approval_required: 'approval', approval_resolved: 'resolved', tool_end: 'end' }[event.type]
    if (kind) calls.get(id)[kind] = event
  }
  return [...calls.values()]
})
const skillCalls = computed(() => {
  const calls = new Map()
  for (const event of safeEvents.value) {
    if (event.toolName !== 'skill_lookup' || !['tool_start', 'tool_end'].includes(event.type)) continue
    const id = event.toolCallId || event.seq
    if (!calls.has(id)) calls.set(id, { id })
    calls.get(id)[event.type === 'tool_start' ? 'start' : 'end'] = event
  }
  return [...calls.values()]
})
const otherEvents = computed(() => safeEvents.value.filter(event => !['knowledge_search', 'external_mcp_call', 'skill_lookup'].includes(event.toolName)))
</script>
<template>
  <article class="coding-turn" :data-turn="turn.id">
    <div class="coding-user-message">{{ turn.prompt }}</div>
    <div v-if="turn.images?.length" class="coding-turn-images" aria-label="本轮截图"><a v-for="image in turn.images" :key="image.id" :href="codingApi.imageUrl(image.id)" target="_blank" rel="noopener noreferrer"><img :src="codingApi.imageUrl(image.id)" :alt="image.name"/><span>{{image.name}}</span><small>{{({native_vision:'视觉理解',ocr_fallback:'OCR 降级',preview_only:'仅预览'})[image.mode] || '截图附件'}}</small></a></div>
    <div class="coding-agent-label"><span class="agent-mini">✦</span> Coding Agent <span class="turn-model" :title="modelText">{{ modelText }}</span><small>{{ turn.verification && turn.status === 'SUCCEEDED' ? '本轮已结束' : statusText }}</small></div>

    <CodingTeam :session-id="sessionId" :turn-id="turn.id" :events="turn.teamEvents" :session-status="sessionStatus" @updated="$emit('updated', $event)" />
    <ReplyMarkdown v-if="turn.text" :text="turn.text" />
    <p v-else-if="['RUNNING','QUEUED'].includes(String(turn.status).toUpperCase())" class="coding-thinking"><span></span>正在处理任务…</p>
    <ServerCandidate v-if="turn.workPurpose==='PROPOSE_PATCH' && !localProject && ['SUCCEEDED','FAILED','CANCELLED','PARTIAL','INTERRUPTED'].includes(turn.status)" :project-id="projectId" :session-id="sessionId" :turn-id="turn.id"/>
    <CodingVerification v-if="turn.verification" :evidence="turn.verification" />
    <CodingVerifierCard v-if="turn.verifierScore" :verifier-score="turn.verifierScore" />
    <CodingVisualCheckCard v-if="turn.visualSelfHeal || turn.visualChecks?.length" :summary="turn.visualSelfHeal" :checks="turn.visualChecks" />
    <CodingPolicyCard v-for="notice in policyCalls" :key="notice.id" :notice="notice" />
    <CodingKnowledgeSearchCard v-for="call in knowledgeCalls" :key="call.id" :call="call" />
    <CodingExternalMcpCard v-for="call in externalMcpCalls" :key="call.id" :call="call" />
    <CodingSkillLookupCard v-for="call in skillCalls" :key="call.id" :call="call" />
    <p v-if="turn.attemptMessage" class="coding-service-note" role="status">{{turn.attemptMessage}}</p>
    <details v-if="otherEvents.length && (turn.workPurpose || turn.verification)" class="coding-tool-events" :open="turn.status==='RUNNING'">
      <summary>执行记录 · {{otherEvents.length}}</summary><CodingToolEvent v-for="event in otherEvents" :key="event.seq" :event="event"/>
    </details>
    <div v-else-if="otherEvents.length" class="coding-tool-events"><CodingToolEvent v-for="event in otherEvents" :key="event.seq" :event="event"/></div>
  </article>
</template>
