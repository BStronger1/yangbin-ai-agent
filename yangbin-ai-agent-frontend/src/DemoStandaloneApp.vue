<script setup>
import CommandPalette from './components/CommandPalette.vue'
import WorkspaceInspectorDrawer from './components/WorkspaceInspectorDrawer.vue'
import { provideWorkspaceTools } from './composables/workspaceTools'

const { palette, inspector, snapshot } = provideWorkspaceTools()
</script>

<template>
  <div>
    <div class="standalone-ribbon">
      <span>Yangbin AI Agent <b>v1.1.0</b> · 静态 GitHub Pages 免登录体验版（零外部 API）</span>
      <span class="standalone-links">
        <a href="https://bstronger1.github.io/yangbin-ai-agent/" rel="noopener">项目主页</a>
        <a href="https://github.com/BStronger1/yangbin-ai-agent" rel="noopener">GitHub 源码</a>
      </span>
    </div>
    <CommandPalette v-model="palette" @inspect="inspector = true" />
    <WorkspaceInspectorDrawer v-model="inspector" :snapshot="snapshot" />
    <router-view />
  </div>
</template>

<style>
* { box-sizing: border-box; margin: 0; padding: 0; }
html, body {
  font-family: var(--yb-font-sans);
  font-size: 16px;
  color: var(--yb-ink);
  background-color: var(--yb-bg-canvas);
  -webkit-font-smoothing: antialiased;
  overflow-x: hidden;
}
.standalone-ribbon {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 8px 5%;
  background: #0f172a;
  color: #cbd5e1;
  font-size: 12px;
}
.standalone-ribbon b { color: #38bdf8; }
.standalone-links { display: flex; gap: 14px; }
.standalone-links a { color: #93c5fd; text-decoration: none; font-weight: 600; }
.standalone-links a:hover { text-decoration: underline; }
</style>
