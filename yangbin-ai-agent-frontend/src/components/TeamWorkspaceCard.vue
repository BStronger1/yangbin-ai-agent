<script setup>
import { ref, onMounted } from 'vue'
import { api, errorMessage } from '../workspace-api'

const teams = ref([])
const snapshots = ref([])
const teamName = ref('研究评测协作组')
const maxDailyUsd = ref(5.0)
const inviteUserId = ref('')
const inviteRole = ref('EDITOR')
const snapTitle = ref('Speculative Cascade 脱敏基准快照')
const snapSummary = ref('联系负责人 researcher@yangbin.example 查看评测结论')
const notice = ref('')
const error = ref('')
const busy = ref(false)

async function loadAll() {
  try {
    const [t, s] = await Promise.all([api.get('/ai/teams'), api.get('/ai/snapshots')])
    teams.value = Array.isArray(t.data) ? t.data : []
    snapshots.value = Array.isArray(s.data) ? s.data : []
  } catch (e) { error.value = errorMessage(e) }
}

async function createTeam() {
  if (busy.value) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    const { data } = await api.post('/ai/teams', { name: teamName.value, maxDailyUsd: maxDailyUsd.value })
    teams.value.unshift(data)
    notice.value = `已创建团队空间「${data.name}」，配额 $${data.maxDailyUsd}/日`
  } catch (e) { error.value = errorMessage(e) }
  finally { busy.value = false }
}

async function addMember(spaceId) {
  if (busy.value || !inviteUserId.value.trim()) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    const { data } = await api.post(`/ai/teams/${encodeURIComponent(spaceId)}/members`, {
      userId: inviteUserId.value.trim(),
      role: inviteRole.value,
    })
    const idx = teams.value.findIndex(x => x.spaceId === data.spaceId)
    if (idx >= 0) teams.value[idx] = data
    notice.value = `已更新成员角色为 ${inviteRole.value}`
  } catch (e) { error.value = errorMessage(e) }
  finally { busy.value = false }
}

async function createSnapshot() {
  if (busy.value) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    const { data } = await api.post('/ai/snapshots/trace', {
      title: snapTitle.value,
      summary: snapSummary.value,
      metrics: { passRate: '94.2%', costSaved: '-39.8%' },
      traces: [{ step: 'step-1', stage: 'eval-gate', latencyMs: 184, summary: 'PROMOTE gate passed cleanly' }],
      ttlMinutes: 1440,
    })
    snapshots.value.unshift(data)
    notice.value = `已生成脱敏只读链接 /s/${data.token}（已脱敏 ${data.piiRedactedCount} 项 PII）`
  } catch (e) { error.value = errorMessage(e) }
  finally { busy.value = false }
}

async function revokeSnapshot(token) {
  if (busy.value) return
  busy.value = true; error.value = ''; notice.value = ''
  try {
    await api.delete(`/ai/snapshots/${encodeURIComponent(token)}`)
    snapshots.value = snapshots.value.filter(s => s.token !== token)
    notice.value = '已撤销公开只读快照链接'
  } catch (e) { error.value = errorMessage(e) }
  finally { busy.value = false }
}

onMounted(() => { void loadAll() })
</script>

<template>
  <section class="panel team-rbac-card" data-testid="team-rbac-card" aria-label="团队协作空间与脱敏只读分享">
    <div class="team-header">
      <div>
        <span class="team-eyebrow">TEAM RBAC &amp; PUBLIC SNAPSHOTS</span>
        <h2>团队协作空间 RBAC · 只读脱敏快照</h2>
      </div>
      <span class="badge">OWNER / EDITOR / VIEWER</span>
    </div>
    <p class="muted">支持多成员角色权限隔离、共享每日 USD 配额池与带过期撤销机制的 PII 脱敏 `/s/:token` 只读快照。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="notice" role="status" data-testid="team-notice">{{ notice }}</p>

    <div class="team-grid">
      <div class="team-col">
        <h3>创建协作空间</h3>
        <form class="team-form" @submit.prevent="createTeam">
          <input v-model="teamName" placeholder="空间名称" required data-testid="team-name-input" />
          <input v-model.number="maxDailyUsd" type="number" step="0.5" min="0.5" max="1000" aria-label="每日配额 USD" />
          <button type="submit" :disabled="busy" data-testid="team-create-btn">创建团队</button>
        </form>
        <div v-for="t in teams" :key="t.spaceId" class="team-box" data-testid="team-space-row">
          <div class="team-row-top">
            <strong>{{ t.name }}</strong>
            <small>配额 ${{ t.spentUsd }} / ${{ t.maxDailyUsd }}</small>
          </div>
          <div class="team-members">
            <span v-for="(role, uid) in t.members" :key="uid" class="badge">{{ uid.slice(0, 8) }} · {{ role }}</span>
          </div>
          <div class="team-invite">
            <input v-model="inviteUserId" placeholder="32位成员ID" data-testid="team-member-id" />
            <select v-model="inviteRole" data-testid="team-member-role">
              <option value="OWNER">OWNER</option>
              <option value="EDITOR">EDITOR</option>
              <option value="VIEWER">VIEWER</option>
            </select>
            <button type="button" class="secondary" :disabled="busy" @click="addMember(t.spaceId)" data-testid="team-invite-btn">授权成员</button>
          </div>
        </div>
      </div>

      <div class="team-col">
        <h3>生成脱敏只读快照 (/s/:token)</h3>
        <form class="team-form" @submit.prevent="createSnapshot">
          <input v-model="snapTitle" placeholder="快照标题" required data-testid="snap-title-input" />
          <input v-model="snapSummary" placeholder="摘要（自动经 PiiGuard 脱敏）" data-testid="snap-summary-input" />
          <button type="submit" :disabled="busy" data-testid="snap-create-btn">生成只读链接</button>
        </form>
        <div v-for="s in snapshots" :key="s.token" class="team-box" data-testid="snap-row">
          <div class="team-row-top">
            <strong>{{ s.title }}</strong>
            <small>PII 脱敏 {{ s.piiRedactedCount }} 项</small>
          </div>
          <p class="muted">{{ s.summary }}</p>
          <div class="team-snap-actions">
            <a :href="`/s/${s.token}`" target="_blank" rel="noopener" data-testid="snap-open-link">/s/{{ s.token }}</a>
            <button type="button" class="secondary" :disabled="busy" @click="revokeSnapshot(s.token)" data-testid="snap-revoke-btn">撤销分享</button>
          </div>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.team-rbac-card{margin-top:20px}
.team-header{display:flex;justify-content:space-between;align-items:flex-start;gap:12px;flex-wrap:wrap}
.team-eyebrow{font-size:11px;font-weight:700;letter-spacing:.08em;color:#4f46e5}
.team-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:14px;margin-top:12px}
.team-col{display:flex;flex-direction:column;gap:10px;min-width:0}
.team-col h3{margin:0;font-size:14px;color:#1e293b}
.team-form{display:grid;grid-template-columns:minmax(0,1.5fr) minmax(0,1fr) auto;gap:8px}
.team-form input,.team-invite input,.team-invite select{border:1px solid #cbd5e1;border-radius:7px;padding:7px 9px;font-size:12px;min-width:0}
.team-box{border:1px solid #e2e8f0;border-radius:10px;padding:10px;background:#f8fafc;display:flex;flex-direction:column;gap:8px}
.team-row-top{display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap}
.team-members{display:flex;gap:6px;flex-wrap:wrap}
.team-invite{display:grid;grid-template-columns:minmax(0,1fr) auto auto;gap:6px}
.team-snap-actions{display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap}
.team-snap-actions a{font-family:monospace;font-size:12px;color:#2563eb;word-break:break-all}
@media(max-width:900px){.team-grid,.team-form,.team-invite{grid-template-columns:1fr}}
</style>
