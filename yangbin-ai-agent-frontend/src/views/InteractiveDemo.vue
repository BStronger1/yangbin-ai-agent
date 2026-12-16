<script setup>
import { computed, ref } from 'vue'
import StudioIcon from '../components/StudioIcon.vue'
import { useInspectorSnapshot } from '../composables/workspaceTools'
import { scenarios, v110Highlights, v200Highlights } from './demoSnapshots'

const index = ref(0)
const matrixTab = ref('v200')
const highlightIndex = ref(0)
const activeList = computed(() => matrixTab.value === 'v200' ? v200Highlights : v110Highlights)
const activeHighlight = computed(() => activeList.value[highlightIndex.value % activeList.value.length])
const scene = computed(() => scenarios[index.value])
const { inspector, palette } = useInspectorSnapshot(() => scene.value)
</script>

<template>
  <div class="replay">
    <header><div class="wrap toolbar">
      <strong class="brand"><b><StudioIcon name="layers" /></b>yangbin AI</strong>
      <span class="offline">免登录交互演示模式（离线精选数据 · 零外部调用）</span>
      <button class="command" aria-label="打开命令面板" aria-haspopup="dialog" aria-keyshortcuts="Control+k Meta+k" @click="palette = true"><StudioIcon name="search" :size="16" />命令<kbd>Ctrl K</kbd></button>
    </div></header>
    <main class="wrap">
      <div class="intro"><div><p class="label">WORKSPACE REPLAY　/　V2.0 ALGO + DUAL-GRAPH</p><h1>Agent 运行回放与算法控制台</h1></div>
        <span><StudioIcon name="clock" :size="16"/>3 分钟导览</span>
      </div>
      <nav aria-label="演示场景">
        <button v-for="(item,i) in scenarios" :key="item.id" :aria-pressed="i === index" @click="index = i">
          <StudioIcon :name="item.icon" :size="20"/><span>{{ item.title }}</span><small>0{{ i+1 }}</small>
        </button>
      </nav>
      <article :key="scene.id" aria-live="polite" :data-scene="scene.id">
        <div class="heading">
          <div><p class="label">{{ scene.name }}</p><h2>{{ scene.headline }}</h2></div>
          <button class="inspect" aria-haspopup="dialog" @click="inspector = true"><StudioIcon name="layout" :size="18"/>打开 Inspector</button>
        </div>
        <p class="description">{{ scene.description }}</p>
        <div class="columns">
          <section class="flow">
            <h3>决策路径 <small>示意</small></h3>
            <ol><li v-for="step in scene.steps" :key="step">{{ step }}</li></ol>
            <template v-if="scene.scores">
              <h3>Verifier 判分 <small>样本 01</small></h3>
              <div class="score" v-for="[arm,result,value] in scene.scores" :key="arm">
                <code>{{ arm }}</code><span>{{ result }}</span><i><b :style="{ width: value + '%' }"></b></i><strong>{{ value }}</strong>
              </div>
            </template>
            <template v-else-if="scene.claims">
              <h3>causalMultiHop <small>自适应门控</small></h3>
              <p>一跳 0.46　/　二跳 0.34</p>
              <strong class="metric">48 / 48</strong> 题 Top 3 旧事实零污染
              <p>因果题命中 6 / 16，仍有召回缺口。</p>
            </template>
            <template v-else>
              <h3>防火墙事件 <small>示意</small></h3>
              <p>PII · 出站邮箱已替换为 [已脱敏]</p>
              <p>RAG · 检索内容中的间接指令已阻断</p>
              <p>对抗集命中 44 / 48，漏检 4 例。</p>
            </template>
          </section>
          <section v-if="scene.scores" class="diff">
            <h3>Hunk Diff · 示意 <small>arm-3　+1 −1</small></h3>
            <pre><span>@@ -12,3 +12,3 @@</span>
  function first(items) {
<del>-   return items[0] || null</del>
<ins>+   return items[0] ?? null</ins>
  }</pre>
            <p>保留有效的 0 和 false，只在值缺失时回退。</p>
          </section>
          <section v-else-if="scene.claims" class="result">
            <h3>Claim 核验 <small>四态示意</small></h3>
            <p class="evidence">引用 A：支付 P95 从 60 ms 降至 49 ms。</p>
            <div v-for="[state,text] in scene.claims" :key="state" class="claim"><code :class="state">{{ state }}</code>{{ text }}</div>
          </section>
          <section v-else class="result">
            <h3>Trace → Eval <small>24 对 · 1,000 次重采样</small></h3>
            <strong class="metric">PROMOTE</strong> 估算成本 −25%
            <p>成本变化 Bootstrap 95% CI：<br/>[−25%, −25%]</p>
            <p>通过率差 0 个百分点 · McNemar p = 1.00</p>
            <p>安全命中 6 → 6，引用违规 0 → 0。</p>
          </section>
        </div>
        <footer>{{ scene.source }}</footer>
      </article>
      <section class="v110-strip" aria-label="v2.0.0 与 v1.1.0 能力矩阵" data-testid="v110-highlights">
        <div class="v110-head">
          <div>
            <p class="label">{{ matrixTab === 'v200' ? 'V2.0.0 ALGORITHM MATRIX' : 'V1.1.0 ENGINEERING MATRIX' }}</p>
            <h2>{{ matrixTab === 'v200' ? '双图谱检索 × 联合强化学习降本引擎（R01–R16）' : '全栈工程能力速览（F01–F10 · 零外部付费依赖）' }}</h2>
          </div>
          <div class="v110-tabs" role="tablist" aria-label="版本与功能簇">
            <button type="button" :aria-selected="matrixTab === 'v200'" @click="matrixTab = 'v200'; highlightIndex = 0">v2.0 算法升级</button>
            <button type="button" :aria-selected="matrixTab === 'v110'" @click="matrixTab = 'v110'; highlightIndex = 0">v1.1 工程基座</button>
            <button v-for="(h, idx) in activeList" :key="h.id" type="button" role="tab" :aria-selected="idx === highlightIndex" @click="highlightIndex = idx">{{ h.tag }}</button>
          </div>
        </div>
        <div class="v110-body">
          <div class="v110-title"><strong>{{ activeHighlight.title }}</strong><span class="v110-badge">{{ activeHighlight.badge }}</span></div>
          <p class="description">{{ activeHighlight.summary }}</p>
          <div class="v110-grid">
            <div v-for="[k, v] in activeHighlight.metrics" :key="k" class="v110-cell">
              <small>{{ k }}</small>
              <strong>{{ v }}</strong>
            </div>
          </div>
        </div>
      </section>
    </main>
  </div>
</template>

<style scoped>
.replay{min-height:100dvh;color:#14233f;background:radial-gradient(ellipse at 85% 0%,#e1edff,transparent 46%),#f4f7fb;font-size:14px;line-height:1.65;--blue:#214dc5;--muted:#52637c;--line:#dfe6f0}
.wrap{width:min(1100px,90%);margin:auto}
header{background:#ffffffed;border-bottom:1px solid var(--line)}
.toolbar,.brand,.brand b,.intro,.intro span,button,.heading,h3,ol,li,.score,.claim{display:flex;align-items:center}
.toolbar{min-height:72px;gap:28px}
.brand{font-size:21px;letter-spacing:-.8px;gap:10px}
.brand b{background:#193fa5;color:white;padding:7px;border-radius:11px}
.offline{color:#06634e;font-size:13px}
.offline:before{content:'';display:inline-block;width:7px;height:7px;background:#0d906c;border-radius:50%;margin-right:9px}
button{gap:9px;border-radius:10px;border:1px solid var(--line);color:#334766;background:white;justify-content:center;font-size:14px;transition:background .16s,border-color .16s}
button:hover{border-color:#809ddc;background:#f6f9ff}
button:focus-visible{outline:3px solid var(--blue);outline-offset:3px}
.command{margin-left:auto;padding:8px 12px;font-size:13px}
kbd,code,small,.label{font-family:var(--yb-font-mono)}
kbd{padding:0 5px;border-radius:4px;background:#eef2f8;font-size:12px}
main{padding:42px 0 52px}
.intro,.heading,ol,h3{justify-content:space-between}
.intro{align-items:end;margin-bottom:22px}
.label{color:var(--blue);font-size:12px;font-weight:650;letter-spacing:.6px;overflow-wrap:anywhere}
h1{font-size:clamp(27px,3vw,38px);letter-spacing:-1px;line-height:1.35;margin-top:6px}
.intro span{color:var(--muted);gap:6px;padding-bottom:5px;font-size:13px;white-space:nowrap;flex:none}
nav,.columns{display:grid;gap:14px;grid-template-columns:repeat(3,minmax(0,1fr))}
nav button{padding:18px 20px;font-size:16px;font-weight:600;box-shadow:var(--yb-shadow-sm)}
nav small{margin-left:auto;font-size:12px;opacity:.8}
[aria-pressed=true]{color:var(--blue);background:#edf3ff;border-color:#3860d1;box-shadow:inset 0 0 0 1px #3860d1}
article{margin-top:20px;border:1px solid var(--line);background:white;border-radius:20px;padding:34px 38px 24px;box-shadow:0 12px 42px #233e7310}
h2{font-size:26px;line-height:1.45;margin:7px 0;letter-spacing:-.6px}
.inspect{background:var(--blue);border-color:transparent;color:white;padding:12px 18px;font-weight:600;flex:none}
.inspect:hover{background:#163b9f}
.description,footer,section p{color:var(--muted)}
.columns{grid-template-columns:minmax(0,1fr) minmax(0,1fr);gap:38px;margin:30px 0 26px}
h3{font-size:15px;gap:8px}
h3 small{font-size:12px;font-weight:400;color:var(--muted)}
ol{margin:16px 0 26px;list-style:none}
li{gap:8px;font-size:13px;font-weight:600;color:#29427a}
li:before{content:'';width:8px;height:8px;border-radius:50%;background:#4065ca;box-shadow:0 0 0 4px #eaf1ff;margin-left:4px}
li+li{flex:1}
li+li:before{height:1px;flex:1;border-radius:0;margin:0 6px 0 14px;box-shadow:none;background:#bbcae6}
.score{margin-top:15px;gap:14px;font-size:13px;color:var(--muted)}
.score span{min-width:56px}
.score strong{min-width:22px;text-align:right}
.score i,.score b{height:7px;border-radius:7px;background:#eff2f7;flex:1}
.score b{display:block;background:#97a9c7}
.score:last-child{color:var(--blue);font-weight:650}
.score:last-child b{background:var(--blue)}
.diff,.result{border-radius:14px;padding:22px 24px;background:#f4f7fc}
.diff{background:#14213a;color:#f4f7ff}
.diff small{color:#92e1c1}
pre{margin:16px 0 12px;white-space:pre-wrap;overflow-wrap:anywhere;font:14px/1.95 var(--yb-font-mono)}
pre span{color:#a5c5ff}
del,ins{text-decoration:none;display:inline-block;width:100%;background:#462939;color:#ffbcc8}
ins{background:#133f3e;color:#99f3cf}
section p{margin-top:12px;font-size:13px}
.diff p{color:#c2cee2;font-size:12px}
.metric{display:inline-block;font:700 23px var(--yb-font-mono);color:#076250;margin:18px 10px 0 0}
.claim{gap:10px;font-size:13px;margin-top:10px}
.claim code{font-size:11px;font-weight:700;width:102px;text-align:center;padding:3px 0;border-radius:5px;flex:none}
.SUPPORTED{background:#d7f5ea;color:#096248}.PARTIAL{background:#fff0c8;color:#774501}.UNSUPPORTED{background:#e3e9f4;color:#334461}.CONTRADICTED{background:#ffe2e6;color:#96233f}
footer{border-top:1px solid var(--line);padding-top:18px;font-size:12px}
@media(max-width:900px){.columns{grid-template-columns:100%;gap:22px}.toolbar{gap:12px}nav button{font-size:14px;padding:14px 8px}nav small{display:none}}
@media(max-width:700px){
  .toolbar{flex-wrap:wrap;padding:14px 0 10px;gap:9px}.brand{font-size:18px}.offline{order:3;width:100%;font-size:12px}
  main{padding:24px 0}.intro{margin-bottom:16px}.intro span{font-size:12px}.intro .label{font-size:10px}
  nav{gap:6px}nav button{display:grid;justify-items:center;gap:5px;padding:11px 0;font-size:clamp(11px,3vw,14px)}
  article{padding:20px 16px;margin-top:14px;border-radius:14px}.heading{display:contents}article{display:flex;flex-direction:column}
  h2{font-size:21px}.description{font-size:13px}.inspect{order:1;margin-top:16px;padding:10px}.columns,footer{order:2}
  .columns{margin:20px 0}.diff,.result{padding:16px}.claim{font-size:12px}.claim code{width:94px}
  pre,li,.label{font-size:12px}li+li:before{margin:0 2px 0 8px}li{gap:4px}ol{margin-bottom:20px}
}
.v110-strip{margin-top:24px;border:1px solid var(--line);background:#fff;border-radius:18px;padding:24px 28px;box-shadow:0 8px 28px #233e730c}
.v110-head{display:flex;justify-content:space-between;align-items:flex-end;gap:14px;flex-wrap:wrap;margin-bottom:14px}
.v110-head h2{font-size:20px;margin:4px 0 0}
.v110-tabs{display:flex;gap:8px;flex-wrap:wrap}
.v110-tabs button{padding:7px 12px;font-size:12px;font-weight:600;border-radius:8px;border:1px solid var(--line);background:#fff;color:#334766}
.v110-tabs button[aria-selected="true"]{background:#edf3ff;border-color:#3860d1;color:var(--blue)}
.v110-title{display:flex;align-items:center;gap:10px;flex-wrap:wrap;margin-bottom:6px;font-size:16px}
.v110-badge{font-size:11px;font-weight:700;padding:3px 9px;border-radius:999px;background:#d7f5ea;color:#096248}
.v110-grid{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:10px;margin-top:14px}
.v110-cell{background:#f4f7fc;border:1px solid var(--line);border-radius:11px;padding:10px 12px;display:flex;flex-direction:column;gap:4px;min-width:0}
.v110-cell small{font-size:11px;color:var(--muted)}
.v110-cell strong{font-size:13px;color:#14233f;overflow-wrap:anywhere}
@media(max-width:760px){.v110-strip{padding:18px 16px}.v110-grid{grid-template-columns:1fr}}
</style>