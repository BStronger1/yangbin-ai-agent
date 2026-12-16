# v1.0.0 · Iter 13 · Work DAG 2.0 与本地 Stdio MCP

`WORK-DAG-HITL-MCP-001` · 2026-12-16（Asia/Singapore）· 基线 `bd470996` 加已有未提交修改。仅本地定向验证，不代表线上运行、模型质量或实际外部工具可用性。

## 模板与审阅

`POST /api/ai/work/dag/runs` 沿用 `requestId`、`prompt`。省略模板时仍为 `standard-6role`，最多两个并行节点，确定性质检、至多一次有界修订。WorkDesk 中进入「并行协作 · DAG」可选：

| templateId | 流程 | WorkCatalog 静态技能 / 检查点 |
| --- | --- | --- |
| `research-brief-hitl` | 拆解 → 检索 → 综合 → 引用质检 | `content-fact-check` / 综合后 |
| `code-audit-hitl` | 拆解 → 材料分析 → 综合 | `acceptance-tests` / 分析后；只审阅所给材料，不运行代码 |

技能仅提供受控文本指引和自检项，不授予工具权限，沿用出站检查和模型治理。`templateId` 不与自定义图混用。自定义可传 `plan:{nodes,pauseAfterNodeIds}` 或顶层同名字段；仅传顶层检查点时应用到标准图。例如：

```json
{
  "requestId":"example-13", "prompt":"根据所附材料列出范围和待确认项",
  "nodes":[
    {"id":"scope","role":"planner"},
    {"id":"review","role":"analyst","dependsOn":["scope"],"skillId":"acceptance-tests"},
    {"id":"brief","role":"synthesizer","dependsOn":["review"]}
  ],
  "pauseAfterNodeIds":["review"]
}
```

1–8 个节点，角色限 `planner/researcher/analyst/synthesizer/verifier/reviser`，仅检索与分析可重复。验证节点 ID、检查点、悬空与重复依赖、拓扑无环及质检/修订祖先。检查点独占调度，成功后原子落盘 `AWAITING_HUMAN_REVIEW`、`pausedNodeId`，结束本段 SSE，释放订阅；条件跳过不触发审批。重启不会自动批准或重跑。下游保持 `PENDING`。

`POST /api/ai/work/runs/{runId}/resume`（亦支持 `/api/ai/work/dag/runs/{runId}/resume`）：

```json
{"nodeId":"review","editedOutput":"修订后的中间产出","decisionNote":"已核对范围","approve":true}
```

`approve` 必填；不传修订保留原产出，修订为 1–40000 字，意见最多 2000 字。拒绝时忽略修订，取消未执行节点。仅当前账号可操作；未登录 401、跨账号 404、检查点已变化或重复审批 409。通过后只替换当前节点输出，保留上游状态、证据、计时与次数；决定写入账号私有快照 `reviews`，再调度未完成节点。`WORK_DAG_HITL_RESUMED` 只带关联标识与布尔/计数指标，不携带正文、意见或自定义节点名。UI 通过新快照重建进度订阅。既有断电中断执行的失败重试策略不变；零重跑指已成功上游，不承诺外部副作用的分布式 exactly-once。

## 交付导出

`GET /api/ai/work/runs/{runId}/export?format=md|docx|pdf`，附 `no-store`、`nosniff` 和固定附件名。旧 `/api/ai/work/dag/runs/{runId}/export` 仍只接受默认值或 `markdown`，保持旧回归中拒绝 PDF 的契约。Word/PDF 按任务首行标题、执行摘要、成果、节点产出及审阅记录生成，复用动态文本脱敏，检索证据原文不作为节点附录。标题来自任务首行，分享前仍应人工复核。POI 输出 OOXML；iText 复用 font-asian 的 STSong/UniGB 映射，无需本地字体文件，缺字用 `[U+…]`，映射不可用时退回标准字体。中文解析验证针对项目现有依赖，不保证每种阅读器字体呈现一致。

## 本地 MCP 边界

`coding-agent/src/stdio-mcp-bridge.mjs` 导出 `createStdioMcpBridge` 与 `STDIO_MCP_PRESETS`。由可信本地配置给出 `command`、`allowedCommands`（推荐绝对路径）、固定 `args`、`cwd` 和可选 `envAllowlist`；不得接受模型生成的启动配置。无 shell 拼接，默认不透传应用环境，凭据类变量即使列入也剥离。JSON-RPC 2.0 按 LF 分帧，默认 256 KiB/帧、10 秒/请求、32 个在途请求。超时、坏帧与越界关闭桥，清理待处理请求，等待直属子进程退出。业务 RPC 错误不回显服务端详情。

```js
const bridge = createStdioMcpBridge(trustedConfig)
try {
  await bridge.initialize()
  const { tools } = await bridge.listTools()
  // 经调用方授权后：await bridge.callTool(name, argumentsObject)
} finally { await bridge.close() }
```

`filesystem-readonly`、`git-readonly`、`sqlite-readonly` 是只读描述，不安装、自动启动或授权服务。该模块不是 OS 沙箱；可信服务自身应落实只读权限，不应另起脱离管理的后台进程。未改变现有 HTTPS MCP 路径。

## 本轮验收与复跑

仓库根目录，使用已安装工具和离线缓存：

```powershell
mvn -o -s ../../tmp/yangbin-maven-settings.xml -gs target/wave1-maven-global-settings.xml '-Dtest=WorkDagHitlAndExportTest,WorkDagOrchestratorTest,WorkDagStreamingAndExportTest,WorkDagControllerTest,WorkDagLifecycleTest,WorkDagRoleExecutorTest' test
node --test --test-concurrency=2 coding-agent/tests/stdio-mcp-bridge.test.mjs
Push-Location yangbin-ai-agent-frontend
npm.cmd run build
$env:NODE_PATH = (Resolve-Path node_modules).Path
$env:CHROME_EXECUTABLE_PATH = 'C:/Program Files/Google/Chrome/Application/chrome.exe'
node tests/work-dag-hitl.browser.mjs
Pop-Location
python tools/yangbin_doctor.py --json
```

- Java 79/79（新增 17，四个指定套件合计 66，另含生命周期 5、角色执行器 8）。本地夹具断言重启审批后 planner、analyst、synthesizer 各一次，上游快照相等；DOCX ZIP 魔数及 POI 解析、PDF 头及 iText 中文提取通过。证据：`target/v100-iter13-maven.log` 与 `target/surefire-reports/`。
- Node 16/16，内存 mock、合成环境、分片与乱序、超时/越界、退出回收等。证据：`target/v100-iter13-node.log`。
- 前端生产构建通过；真实 Chrome 158.0.8127.108，1440 和 390 px，分别验证编辑审批、SSE 完成、拒绝、两种附件下载；页面错误、控制台错误、外部请求、横向溢出均为零。浏览器拦截本地模拟 HTTP/SSE 和附件，真实文档字节另由 Java 验证。见 `target/v100-iter13-build.log`、`target/v100-iter13-browser/report.json` 与同目录 4 张截图。
- Doctor 14/14，见 `target/v100-iter13-doctor.json`；总收据 `target/v100-iter13-work-dag-hitl-mcp.json`。未增加依赖、未读取 `.env`、未调用付费 API、未提交推送或部署。
