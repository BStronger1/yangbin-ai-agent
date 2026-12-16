<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { api, errorMessage } from '../workspace-api'
import { auth } from '../auth'

const servers = ref([]), maxServers = ref(10), allowLoopback = ref(false), loading = ref(false), busy = ref(false)
const error = ref(''), notice = ref(''), activeId = ref(''), allowedTools = ref([]), callTool = ref(''), callArguments = ref('{}'), callResult = ref(null)
const emptyDraft = () => ({ name: '', endpointUrl: '', bearerToken: '', enabled: true, clearCredentials: false })
const draft = ref(emptyDraft())
const selected = computed(() => servers.value.find(server => server.id === activeId.value))
const availableTools = computed(() => selected.value?.tools || [])
const callableTools = computed(() => availableTools.value.filter(tool => selected.value?.allowedTools?.includes(tool.name)))
const limitReached = computed(() => !activeId.value && servers.value.length >= maxServers.value)
let epoch = 0, controller = new AbortController()

function edit(server) {
  activeId.value = server?.id || ''
  draft.value = server ? { name: server.name, endpointUrl: server.endpointUrl, bearerToken: '', enabled: server.enabled, clearCredentials: false } : emptyDraft()
  allowedTools.value = [...(server?.allowedTools || [])]
  callTool.value = server?.allowedTools?.[0] || ''
  callArguments.value = '{}'; callResult.value = null; notice.value = ''; error.value = ''
}
function upsert(server) {
  const index = servers.value.findIndex(item => item.id === server.id)
  if (index < 0) servers.value.push(server)
  else servers.value[index] = server
}
async function perform(action) {
  if (!auth.user?.id || busy.value) return
  const ticket = epoch
  busy.value = true; error.value = ''; notice.value = ''
  try { await action(ticket) }
  catch (exception) { if (ticket === epoch && exception.code !== 'ERR_CANCELED') error.value = exception.response ? errorMessage(exception) : exception.message || '操作未完成' }
  finally { if (ticket === epoch) busy.value = false }
}
async function refresh() {
  if (!auth.user?.id) return
  const ticket = epoch
  loading.value = true; error.value = ''
  try {
    const { data } = await api.get('/ai/mcp/servers', { signal: controller.signal })
    if (ticket !== epoch) return
    servers.value = Array.isArray(data.servers) ? data.servers : []
    maxServers.value = data.maxServers || 10; allowLoopback.value = data.allowLoopback === true
    if (activeId.value && !selected.value) edit(null)
  } catch (exception) { if (ticket === epoch && exception.code !== 'ERR_CANCELED') error.value = errorMessage(exception) }
  finally { if (ticket === epoch) loading.value = false }
}
function save() {
  return perform(async ticket => {
    const payload = { ...(activeId.value ? { id: activeId.value } : {}), name: draft.value.name.trim(), endpointUrl: draft.value.endpointUrl.trim(), enabled: draft.value.enabled }
    if (draft.value.bearerToken && !draft.value.clearCredentials) payload.bearerToken = draft.value.bearerToken
    if (draft.value.clearCredentials) payload.clearCredentials = true
    const { data } = await api.post('/ai/mcp/servers', payload, { signal: controller.signal })
    if (ticket !== epoch) return
    upsert(data); edit(data); notice.value = '服务配置已保存；凭据只显示保存状态。'
  })
}
function discover(server) {
  return perform(async ticket => {
    const { data } = await api.post('/ai/mcp/servers/' + encodeURIComponent(server.id) + '/discover', {}, { signal: controller.signal })
    if (ticket !== epoch) return
    upsert(data); edit(data); notice.value = `发现 ${data.tools?.length || 0} 个工具。勾选并保存白名单后才可试调。`
  })
}
function saveAllowedTools() {
  return perform(async ticket => {
    const server = selected.value
    const { data } = await api.post('/ai/mcp/servers', { id: server.id, name: server.name, endpointUrl: server.endpointUrl, enabled: server.enabled, allowedTools: allowedTools.value }, { signal: controller.signal })
    if (ticket !== epoch) return
    upsert(data); allowedTools.value = [...(data.allowedTools || [])]
    if (!data.allowedTools?.includes(callTool.value)) callTool.value = data.allowedTools?.[0] || ''
    callResult.value = null; notice.value = '工具白名单已保存。'
  })
}
function remove(server) {
  if (!window.confirm(`删除外部 MCP 服务「${server.name}」及其加密凭据？`)) return
  return perform(async ticket => {
    await api.delete('/ai/mcp/servers/' + encodeURIComponent(server.id), { signal: controller.signal })
    if (ticket !== epoch) return
    servers.value = servers.value.filter(item => item.id !== server.id)
    if (activeId.value === server.id) edit(null)
    notice.value = '服务已删除。'
  })
}
function run() {
  return perform(async ticket => {
    callResult.value = null
    let args
    try { args = JSON.parse(callArguments.value) } catch { throw Error('试调参数必须是合法 JSON 对象。') }
    if (!args || typeof args !== 'object' || Array.isArray(args)) throw Error('试调参数必须是 JSON 对象。')
    if (!selected.value?.enabled || !selected.value.allowedTools?.includes(callTool.value)) throw Error('请启用服务，并保存允许调用的工具白名单。')
    const { data } = await api.post('/ai/mcp/servers/' + encodeURIComponent(activeId.value) + '/call', { name: callTool.value, arguments: args }, { signal: controller.signal })
    if (ticket === epoch) callResult.value = data
  })
}
watch(() => auth.user?.id, () => {
  epoch++; controller.abort(); controller = new AbortController()
  servers.value = []; busy.value = false; loading.value = false; edit(null)
  if (auth.user?.id) refresh()
}, { immediate: true })
onBeforeUnmount(() => { epoch++; controller.abort() })
</script>

<template>
  <section class="panel external-mcp" data-testid="external-mcp" aria-label="外部 MCP 服务挂载">
    <div class="row external-heading"><div><h2>外部 MCP 服务挂载</h2><p class="muted">当前账号 {{servers.length}} / {{maxServers}} 个服务 · Streamable HTTP</p></div><button class="secondary" :disabled="busy || loading" @click="refresh">刷新外部服务</button></div>
    <p class="muted">凭据加密保存，仅允许白名单中的工具执行。{{allowLoopback ? '管理员已开放本地回环测试。' : '内网和本地回环地址默认禁止。'}}重定向不会跟随。</p>
    <p v-if="error" role="alert" class="error" data-testid="external-mcp-error">{{error}}</p>
    <p v-if="notice" role="status" class="external-notice">{{notice}}</p>
    <div class="external-grid">
      <div class="external-list">
        <div v-if="loading" class="muted">正在读取服务…</div>
        <p v-else-if="!servers.length" class="muted">尚未挂载外部服务。</p>
        <article v-for="server in servers" :key="server.id" class="external-server" :class="{ active: activeId === server.id }" :data-testid="'external-server-' + server.id">
          <div class="row"><strong>{{server.name}}</strong><span class="external-badge">{{server.enabled ? '已启用' : '已停用'}}</span></div>
          <p class="external-endpoint">{{server.endpointUrl}}</p>
          <p class="muted">{{server.hasToken ? 'Token 已加密保存' : '未设置 Token'}} · 已允许 {{server.allowedTools?.length || 0}} 个工具</p>
          <p v-if="server.headerNames?.length" class="muted">已保存请求头：{{server.headerNames.join('、')}}</p>
          <div class="external-actions"><button class="secondary" :disabled="busy" @click="edit(server)" :aria-label="'编辑 ' + server.name">编辑</button><button class="secondary" :disabled="busy || !server.enabled" @click="discover(server)" :aria-label="'发现工具 ' + server.name">发现工具</button><button class="secondary" :disabled="busy" @click="remove(server)" :aria-label="'删除 ' + server.name">删除</button></div>
        </article>
      </div>
      <div class="external-editor">
        <div class="row"><h3>{{activeId ? '编辑服务' : '添加服务'}}</h3><button v-if="activeId" class="secondary" :disabled="busy" @click="edit(null)">添加新服务</button></div>
        <form @submit.prevent="save" data-testid="external-mcp-form">
          <label>服务名称<input v-model="draft.name" aria-label="外部 MCP 服务名称" required maxlength="80" :disabled="busy" placeholder="例如：团队资料检索"></label>
          <label>端点 URL<input v-model="draft.endpointUrl" aria-label="外部 MCP 端点 URL" type="url" required maxlength="2048" :disabled="busy" placeholder="https://mcp.example.com/mcp" spellcheck="false"></label>
          <label>Bearer Token（可选）<input v-model="draft.bearerToken" aria-label="外部 MCP Bearer Token" type="password" autocomplete="new-password" maxlength="8192" :disabled="busy || draft.clearCredentials" :placeholder="selected?.hasToken ? '已保存；留空保留，输入新值替换' : '只用于后端连接，不回显'"></label>
          <label class="external-checkbox"><input v-model="draft.enabled" type="checkbox" aria-label="启用外部 MCP 服务" :disabled="busy">启用服务</label>
          <label v-if="selected?.hasToken || selected?.headerNames?.length" class="external-checkbox"><input v-model="draft.clearCredentials" type="checkbox" aria-label="清除外部 MCP 凭据" :disabled="busy">保存时清除已存凭据</label>
          <button type="submit" :disabled="busy || limitReached">{{busy ? '处理中…' : '保存服务'}}</button><p v-if="limitReached" class="muted">已达到账号服务数量上限。</p>
        </form>
      </div>
    </div>
    <section v-if="selected" class="external-tools" data-testid="external-tools">
      <div class="row"><h3>{{selected.name}} · 工具白名单</h3><button class="secondary" :disabled="busy || !selected.enabled" @click="discover(selected)">重新发现工具</button></div>
      <p class="muted">只有已保存的白名单会生效。请先核对工具说明和参数，试调会实际执行一次该工具。</p>
      <p v-if="!availableTools.length" class="muted">尚未发现工具，请先启用服务并点击「发现工具」。</p>
      <div class="external-tool-grid"><article v-for="tool in availableTools" :key="tool.name" class="external-tool"><label class="external-checkbox"><input v-model="allowedTools" :value="tool.name" type="checkbox" :aria-label="'允许工具 ' + tool.name" :disabled="busy"><strong>{{tool.name}}</strong></label><p>{{tool.description || '暂无说明'}}</p><details><summary>参数定义</summary><pre>{{JSON.stringify(tool.inputSchema || {}, null, 2)}}</pre></details></article></div>
      <button v-if="availableTools.length" class="secondary" :disabled="busy" @click="saveAllowedTools">保存工具白名单</button>
      <form class="external-call" @submit.prevent="run">
        <h3>在线安全试调</h3>
        <label>已允许的工具<select v-model="callTool" aria-label="外部 MCP 试调工具" :disabled="busy || !selected.enabled"><option value="">请选择已保存的白名单工具</option><option v-for="tool in callableTools" :key="tool.name" :value="tool.name">{{tool.name}}</option></select></label>
        <label>参数 JSON<textarea v-model="callArguments" aria-label="外部 MCP 试调参数" maxlength="16384" spellcheck="false" :disabled="busy || !selected.enabled"></textarea></label>
        <button type="submit" :disabled="busy || !selected.enabled || !callTool || !selected.allowedTools?.includes(callTool)">执行一次试调</button>
      </form>
      <div v-if="callResult" class="external-result" aria-label="外部 MCP 试调结果" data-testid="external-mcp-result"><strong>{{callResult.success ? '试调成功' : '试调未通过'}}</strong><p class="muted">{{callResult.name}} · {{callResult.durationMs}} ms · Trace {{callResult.traceId}}</p><pre>{{typeof callResult.result === 'string' ? callResult.result : JSON.stringify(callResult.result, null, 2)}}</pre></div>
    </section>
  </section>
</template>

<style scoped>
.external-mcp{min-width:0;max-width:100%;margin:20px 0;overflow-wrap:anywhere}.external-heading h2{margin:0}.external-heading p{margin:7px 0}.external-mcp .row{flex-wrap:wrap;gap:10px}.external-grid{display:grid;grid-template-columns:minmax(0,1fr) minmax(0,1fr);gap:24px;margin-top:20px}.external-list,.external-editor,.external-tools{min-width:0}.external-server{border:1px solid #dce3ef;border-radius:10px;padding:14px;margin-bottom:12px}.external-server.active{border-color:#708bd0;background:#f6f8fd}.external-endpoint{font:12px/1.6 monospace;overflow-wrap:anywhere}.external-badge{font-size:11px;background:#e8eef8;color:#365487;border-radius:6px;padding:4px 7px}.external-actions{display:flex;flex-wrap:wrap;gap:8px}.external-mcp label{display:block;margin:13px 0;font-size:13px;line-height:1.6}.external-mcp input:not([type=checkbox]),.external-mcp select,.external-mcp textarea{display:block;box-sizing:border-box;width:100%;max-width:100%;min-width:0;padding:10px;margin-top:5px;border:1px solid #dce3ef;border-radius:8px;background:white;color:#304260}.external-mcp textarea{min-height:100px;font-family:monospace;resize:vertical}.external-mcp label.external-checkbox{display:flex;align-items:flex-start;gap:8px}.external-checkbox input{flex-shrink:0;accent-color:#496caf;margin-top:4px}.external-mcp button{max-width:100%;white-space:normal}.external-tools{margin-top:24px;padding-top:20px;border-top:1px solid #e3e8ef}.external-tool-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px;margin:12px 0}.external-tool{border:1px solid #e3e8ef;border-radius:8px;padding:12px;min-width:0;font-size:12px}.external-tool p{line-height:1.6}.external-tool label{margin-top:0}.external-mcp pre{white-space:pre-wrap;overflow-wrap:anywhere;max-height:300px;overflow:auto;max-width:100%;font-size:12px}.external-call{margin-top:20px}.external-result{margin-top:16px;background:#f5f7fa;padding:14px;border-radius:8px;min-width:0}.external-notice{background:#edf5ee;color:#2f6643;border-radius:8px;padding:10px;font-size:13px}.external-mcp .error{font-size:13px}.external-mcp .muted{font-size:12px;line-height:1.7}@media(max-width:760px){.external-grid,.external-tool-grid{grid-template-columns:minmax(0,1fr)}.external-grid{gap:16px}.external-mcp{padding:16px}.external-mcp h2{font-size:17px}.external-server{padding:12px}}
.external-mcp .external-checkbox input{display:inline-block;width:16px;height:16px;padding:0;margin:4px 0 0}
</style>
