<script setup>
import { computed, ref, watch } from 'vue'
import { codingApi } from '../api/coding'
import { errorMessage } from '../workspace-api'
import { auth } from '../auth'

const props = defineProps({ verifierScore: Object, projectId: String, candidateCount: { type: Number, default: 0 } })
const comparison = ref(null), loading = ref(false), error = ref(''), expanded = ref(false)
let requestVersion = 0
const numericScore = value => Math.max(0, Math.min(100, Math.round(Number(value) || 0)))
const tier = value => ['HIGH', 'MEDIUM', 'LOW', 'REJECT'].includes(value) ? value : 'LOW'
const signals = value => Array.isArray(value) ? value.filter(item => typeof item === 'string') : []
const candidates = computed(() => Array.isArray(comparison.value?.candidates) ? comparison.value.candidates : [])
watch(() => [props.projectId, auth.user?.id, auth.user?.username], () => {
  requestVersion++; comparison.value = null; loading.value = false; error.value = ''; expanded.value = false
})
async function compare() {
  if (loading.value || !props.projectId) return
  const version = ++requestVersion
  loading.value = true; error.value = ''; expanded.value = true
  try {
    const result = await codingApi.compareCandidates(props.projectId)
    if (version === requestVersion) comparison.value = result
  } catch (reason) { if (version === requestVersion) error.value = errorMessage(reason) }
  finally { if (version === requestVersion) loading.value = false }
}
</script>

<template>
  <section class="coding-verifier-card" aria-label="补丁候选评估" data-testid="coding-verifier-card">
    <template v-if="verifierScore">
      <header>
        <div class="verifier-gauge" :class="'tier-' + tier(verifierScore.tier)" :style="{ '--verifier-angle': numericScore(verifierScore.score) * 3.6 + 'deg' }" :aria-label="'候选评分 ' + numericScore(verifierScore.score) + ' 分'" data-testid="verifier-score"><strong>{{ numericScore(verifierScore.score) }}</strong><small>/ 100</small></div>
        <div class="verifier-heading"><strong>补丁候选评估</strong><div class="verifier-badges"><span class="verifier-tier" :class="'tier-' + tier(verifierScore.tier)" data-testid="verifier-tier">{{ tier(verifierScore.tier) }}</span><span v-if="verifierScore.recommended" class="verifier-recommendation">建议优先审阅</span></div></div>
      </header>
      <ul v-if="signals(verifierScore.signals).length" class="verifier-signals" aria-label="评分依据"><li v-for="(signal, index) in signals(verifierScore.signals)" :key="index">{{ signal }}</li></ul>
      <div v-if="signals(verifierScore.warnings).length" class="verifier-warnings" role="note" aria-label="候选风险告警"><strong>风险提示</strong><ul><li v-for="(warning, index) in signals(verifierScore.warnings)" :key="index">{{ warning }}</li></ul></div>
      <p class="verifier-note">评分供审阅参考，选择候选不会自动修改项目文件。</p>
    </template>
    <div v-if="candidateCount >= 2 && projectId" class="verifier-compare-actions"><button type="button" class="quiet-button" :disabled="loading" @click="compare" data-testid="verifier-compare">{{ loading ? '正在比较候选…' : '候选评分对比' }}</button><span>{{ candidateCount }} 个候选可比较</span><button v-if="expanded" type="button" class="quiet-button" @click="expanded = false">收起对比</button></div>
    <section v-if="expanded" class="verifier-comparison" aria-label="候选评分排序" data-testid="verifier-comparison" :aria-busy="loading">
      <h3>候选评分排序</h3>
      <p v-if="loading" role="status">正在读取此项目的候选评估…</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <template v-if="comparison && !loading && !error">
        <p class="verifier-note">{{ comparison.recommendedCandidateId ? '推荐候选已标记，请结合验证证据审阅。' : '当前没有可推荐的候选，请先处理风险提示。' }}</p>
        <ul v-if="signals(comparison.differenceSignals).length" class="verifier-signals"><li v-for="(signal, index) in signals(comparison.differenceSignals)" :key="index">{{ signal }}</li></ul>
        <ol class="verifier-rank-list">
          <li v-for="(candidate, index) in candidates" :key="candidate.candidateId || candidate.turnId" class="verifier-rank-item" data-testid="verifier-ranked-candidate" :data-candidate-id="candidate.candidateId">
            <div class="verifier-rank-heading"><strong>{{ index + 1 }}. {{ numericScore(candidate.verifierScore?.score) }} 分</strong><span class="verifier-tier" :class="'tier-' + tier(candidate.verifierScore?.tier)">{{ tier(candidate.verifierScore?.tier) }}</span><span v-if="candidate.candidateId === comparison.recommendedCandidateId" class="verifier-recommendation">推荐候选</span></div>
            <p class="verifier-candidate-id">候选 {{ candidate.candidateId || candidate.turnId }}</p>
            <p v-if="candidate.summary" class="verifier-summary">{{ candidate.summary }}</p>
            <ul v-if="signals(candidate.differenceSignals).length" class="verifier-signals"><li v-for="(signal, signalIndex) in signals(candidate.differenceSignals)" :key="signalIndex">{{ signal }}</li></ul>
            <details v-if="candidate.verifierScore"><summary>查看评分依据与风险</summary><ul class="verifier-signals"><li v-for="(signal, signalIndex) in signals(candidate.verifierScore.signals)" :key="signalIndex">{{ signal }}</li></ul><ul v-if="signals(candidate.verifierScore.warnings).length" class="verifier-warnings"><li v-for="(warning, warningIndex) in signals(candidate.verifierScore.warnings)" :key="warningIndex">{{ warning }}</li></ul></details>
          </li>
        </ol>
        <p v-if="!candidates.length" class="verifier-note">暂无可比较的有效候选。</p>
      </template>
    </section>
  </section>
</template>

<style scoped>
.coding-verifier-card{text-align:left}
.coding-verifier-card{box-sizing:border-box;margin:16px 0;padding:14px;border:1px solid var(--yb-border,#dfe6ef);border-radius:12px;background:var(--yb-bg-surface,#fff);font-size:12px;min-width:0;max-width:100%;overflow-wrap:anywhere}.coding-verifier-card header{display:flex;align-items:center;gap:13px}.verifier-gauge{--verifier-color:#58799c;position:relative;flex:0 0 66px;width:66px;height:66px;border-radius:50%;display:flex;align-items:baseline;justify-content:center;gap:2px;background:conic-gradient(var(--verifier-color) var(--verifier-angle),#e9edf2 0);padding-top:20px;box-sizing:border-box;isolation:isolate}.verifier-gauge:before{content:'';position:absolute;inset:5px;border-radius:50%;background:var(--yb-bg-surface,#fff);z-index:-1}.verifier-gauge strong{font-size:21px;line-height:1}.verifier-gauge small{font-size:9px;color:#697a8d}.verifier-heading{min-width:0}.verifier-heading>strong{font-size:14px}.verifier-badges,.verifier-rank-heading{display:flex;align-items:center;flex-wrap:wrap;gap:6px;margin-top:7px}.verifier-tier{display:inline-block;padding:3px 8px;border-radius:12px;background:#eef2f7;color:#536c87;font-size:10px;font-weight:700;line-height:1.5}.tier-HIGH{--verifier-color:#2d8b69}.verifier-tier.tier-HIGH{background:#e6f5ed;color:#22684e}.tier-MEDIUM{--verifier-color:#a47720}.verifier-tier.tier-MEDIUM{background:#fff2d9;color:#795714}.tier-LOW{--verifier-color:#b86e32}.verifier-tier.tier-LOW{background:#fff0e2;color:#8b4e1c}.tier-REJECT{--verifier-color:#b54e4e}.verifier-tier.tier-REJECT{background:#fceaea;color:#9c3939}.verifier-recommendation{font-size:11px;color:#22684e}.verifier-signals{padding-left:18px;line-height:1.8;margin:10px 0}.verifier-warnings{background:#fff3e8;color:#8b4e1c;border-radius:8px;padding:10px 12px;line-height:1.7}.verifier-warnings ul{padding-left:17px;margin:5px 0 0}ul.verifier-warnings{padding-left:29px}.verifier-note,.verifier-candidate-id{font-size:11px;line-height:1.7;color:var(--yb-ink-muted,#718198);margin:10px 0 0}.verifier-compare-actions{display:flex;align-items:center;flex-wrap:wrap;gap:8px}.verifier-compare-actions>span{color:#718198;font-size:11px}.verifier-comparison{margin-top:12px;border-top:1px solid #e5eaf0;padding-top:12px}.verifier-comparison h3{font-size:13px;margin:0}.verifier-rank-list{list-style:none;padding:0;margin:12px 0 0;display:grid;gap:10px}.verifier-rank-item{min-width:0;max-width:100%;padding:12px;background:var(--yb-bg-subtle,#f5f7fa);border:1px solid #e5eaf0;border-radius:9px}.verifier-rank-heading{margin-top:0}.verifier-summary{line-height:1.7;margin:7px 0}.verifier-rank-item details{margin-top:8px}.verifier-rank-item summary{cursor:pointer;color:#526f8d}@media(max-width:600px){.coding-verifier-card{padding:11px}.verifier-rank-item{padding:10px}}
</style>
