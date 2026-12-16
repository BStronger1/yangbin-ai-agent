# Wave 7：Work 有界多角色 DAG

任务：`MULTI-AGENT-DAG-001`。日期：2026-12-04。实现与验证范围仅为本地 worktree，保留 Wave 1–6；未部署、未提交或推送，未改实验数据、权重、正式简历或协作状态页。

## 工作流与入口

Work 默认单轮对话继续沿用原路径。新增「并行协作」入口提交独立任务并查看账号内运行历史。默认模板：

```mermaid
flowchart LR
    P[planner 任务拆解] --> R[researcher 账号知识库检索]
    P --> A[analyst 材料分析]
    R --> S[synthesizer 引用草稿]
    A --> S
    S --> V[verifier 确定性质检]
    V -->|有未支撑句或错绑| F[reviser 最多一次修订并复检]
    V -->|已通过| K[跳过修订]
```

每图 1–6 个节点，每个角色最多出现一次。自定义图只能使用上述角色和依赖，不支持任意代码或模型扩展图。Kahn 校验在执行前拒绝重复节点、悬空依赖和环；verifier 必须依赖 synthesizer，reviser 必须依赖 verifier。模板中的 researcher 与 analyst 可真实并发。节点工作池最多 2 个线程，使用有界队列；模型节点仍受既有账号/全局模型并发及预算准入约束。

researcher 复用 `KnowledgeService` 与已有混合检索实现，强制绑定认证 owner。模型节点通过既有受 `ModelGovernance` 包装的系统模型；完整发送消息经过 `PiiOutboundMessages` 检查，沿用现有默认开关与 off/audit/redact/block 行为。verifier 直接调用 `CitationVerifier`，不调用模型；初检和修订后报告分别保留。

## 检查点、局部重试与取消

每个节点状态变化写入 `tmp/work/<owner>/dag/<runId>.json`，使用同目录临时文件和原子替换。owner 与运行标识严格校验，路径分段检查符号链接，跨账号查询不可读。快照保存账号私有任务与节点产出，以便重启后复用。治理 Trace 是独立的无原文投影，不保存 prompt、产出、检索正文或异常原文。

失败后运行进入 `PARTIAL_FAILED`，无失败依赖的独立分支继续完成，失败节点的下游保持等待。重试只接受 `FAILED` 节点，并要求依赖成功或条件跳过；复用已完成上游及并行兄弟的产出，恢复尚未执行的下游。已经成功的节点不会重跑。reviser 整张图至多调用一次，复检仍有问题会保留报告，不再自动循环；确定性检查会拒绝删除或改写原稿已获支撑句子的修订。

取消请求中断活动节点，并将未开始的节点标为 `CANCELLED`。模型供应商须响应 Java 中断才能真正停止远程工作；本轮确定性内存替身验证了中断传播与取消后不再调度下游。重启恢复不会偷偷重发模型请求，未完成节点需要显式局部重试。

每个节点的实际 epoch 起始时间及耗时投影到 `TaskTraceStore`，使用现有 `rag / llm / verify` 等合法 kind 与六种闭集角色名。DAG 聚合 trace ID 与每个模型调用 ID 分离，避免模型调用完成时冲掉并行节点。Governance 原有瀑布图可直接展示重叠横条。

## REST 契约

`/api` 为应用 context path。所有接口要求认证；不接受客户端指定 owner。与外部 MCP 一致，DAG 在未配置代理 token 的匿名本地模式中也返回 401。

| 方法与路径 | 行为 |
| --- | --- |
| `POST /api/ai/work/dag/runs` | `{requestId,prompt,nodes?}`；省略 nodes 使用默认模板；相同 requestId 与内容幂等，内容冲突拒绝 |
| `GET /api/ai/work/dag/runs` | 当前账号历史 |
| `GET /api/ai/work/dag/runs/{runId}` | 状态、节点快照、耗时、初检/最终报告与结果 |
| `POST /api/ai/work/dag/runs/{runId}/nodes/{nodeId}/retry` | 仅重试失败节点及尚未执行下游 |
| `POST /api/ai/work/dag/runs/{runId}/cancel` | 中断当前运行 |

快照包含 `runId / requestId / status / nodes / activeNodeCount / startedAt / durationMs / serialDurationMs / initialVerification / verification / revisionTriggered / result`。节点有 `id / role / dependsOn / status / startedAt / durationMs / attempts / output / error`；时间为毫秒。状态为 `PENDING / RUNNING / SUCCEEDED / FAILED / SKIPPED / CANCELLED`，运行另有 `PARTIAL_FAILED`。`activeNodeCount` 保证部分失败但独立分支仍执行时继续轮询，等待活动节点退出后才允许重试。串行工作量与实际总耗时只用于当前运行的展示，不作为模型性能基准。

## 验证与边界

本轮验证使用 Java 22、离线 Maven、本地确定性内存模型及真实 Chrome 回环 UI fixture。新增测试包含 CountDownLatch 双分支真实重叠、失败局部重试上游调用次数恒为 1、表格错绑→一次修订→二次核验、取消中断、owner 隔离、磁盘恢复、路径链接拒绝、Trace 脱敏与重叠，以及 REST/模型治理/PII 接线。前端在 1440px、390px 检查拓扑、质检修订、局部重试、历史兼容、console 与横向溢出。

实际命令、结果计数、日志及截图路径以 `target/wave7-multi-agent-dag-001.json` 为准。CI 只追加 DAG Java 与浏览器套件，保留 Wave 1–6 工作流及历史审计分离。未新增 Maven 依赖，未安装依赖或访问外网。

本轮最终 Java 回归按套件最新成功结果去重为 **214 项**，其中新增 DAG **39 项**，全部 **0 失败、0 错误、0 跳过**。先完成 211 项联合回归，再对审查新增的 3 项边界及相关套件执行 45 项定向回归，两次计数不直接相加。前端构建成功；真实 Chrome 的 DAG **47 项**、既有 Workspaces **31 项**、Streaming **114 项**、Trace **11 项**分别通过，DAG 双视口 0 console/page error、0 横向溢出。

保留的首轮负例：测试代码遗漏 checked IOException 声明已修正；既有 Work→Coding 两项回环最初使用系统旧 Node 失败，显式指定用户提供的 Node 24 后通过；既有 Workspaces 浏览器夹具漏接 Wave 4 SSE 端点，补充确定性快照夹具且保持原断言后通过。原日志与最终通过日志均列在收据中。

这是受控角色模板及有界 DAG，不含跨进程分布式队列、动态模型生成图、无人值守长循环、外网搜索或多 Agent 自由协商。引用检查是既有词面、数值和表格三元组规则，不保证语义或事实全面正确。没有知识库证据时会保留证据不足的边界；合成夹具通过不代表真实模型质量或生产 SLA。
