# Wave 4：流式订阅与长上下文摘录

任务 `STREAM-CTX-001`，在 `bd470996` 和 Wave 1/2/3 未提交成果上增量实施。仅修改本工作树；不提交、推送、部署或调用外网/付费模型。最终命令、计数、日志及 SHA-256 见 `target/wave4-stream-ctx-001.json`。本轮不写根目录或工作树内的协作状态页。

## Chat / Work

`PartnerChatService` 在后台任务中消费治理层的流式模型，收到可发布文本后立即发出 `delta`。事件字段为 `turnId / seq / delta / elapsedMs / ttftMs / revision`；首个增量带首字延迟，其余增量的 `ttftMs` 为 null。只传公开文本与标量，不传 owner、提示词、模型凭据或内部推理字段。跨块未完成的 ASCII 词元、Bearer 和 PEM 等候边界后按既有 PII 规则脱敏，再进入事件及最终正文。

活动状态以 owner + partner + conversation 隔离，上限 64 轮、每轮 40,000 字符；每个订阅有 64 项缓冲，Assistant 控制器最多接纳 32 个订阅。订阅关闭或五分钟到期不取消模型任务；终态、显式取消和失败都清理活动状态。输出超限等任务自身错误会关闭该任务的模型流并释放治理配额。

`state` 与 `done` 名称和旧字段保持不变。运行快照附加 `streamProgress[turnId] = {seq, ttftMs}`，在同一个锁内捕获累计正文和序号；增量无需在内存保留无限回放历史。每秒权威快照仍作为兼容回退，任务完成另立即触发终态快照和 `[DONE]`。前端拒绝重复/过期序号，发现缺口读回快照，终态正文原子对齐；迟到 RUNNING 快照不能覆盖终态。

不支持流式的本地客户端和既有 BYOK 同步适配器使用 `CompletedResponse` 标记，只发 `state/done`。回退发生在本地能力判断，不在远程错误后重试，治理层保持一次调用一次配额。旧 `legacy` Partner 会话维持原 HTTP 轮询，不能硬认领为 Work。

边界：Spring AI 1.0 的 OpenAI 实现有 `buffer(2,1)` 一块前瞻；这里的 TTFT 是调用开始到首个可发布 SDK 文本的延迟，包含 SDK 和脱敏边界等待，不是网络包的首字节时间。断流中的片段仅存内存；进程重启仍按既有语义标为 INTERRUPTED，不自动重放模型调用。

## Coding

新增 `GET /api/ai/coding/projects/{projectId}/turns/{turnId}/events`。建立响应前验证当前账号、项目和轮次；跨账号/项目返回 404，并发超限返回 429。接口只读，不触发任务或审批。

成功落盘后立即发送 `turn_event` 和完整 `turn_state`；首次 `turn_state` 附当前轮事件和会话游标，以补齐订阅前发生的事件。终态后发送 `done: [DONE]`。控制器及服务都有 32 个订阅上限，每连接队列最多 64 帧/2 MiB，单帧 UTF-8 最多 1 MiB；超限只结束订阅，消费者读回已保存 HTTP 状态。所有监听器以 owner/project/session/turn 隔离，终态及断连清理。

Coding 前端优先 EventSource，遇到断流、不支持 EventSource、事件缺口或过大状态时恢复原 HTTP 轮询；保持任务状态和审批卡片，切页不取消任务。初始快照、重复事件和迟到 HTTP 状态均按序号/终态规则合并。

## 长输出折叠

`smartExcerpt(original, maxBytes)` 使用 Head + 错误信号优先行 + Tail；失败信号优于大量 WARN，选中行去重后恢复源顺序。所有边界按 UTF-8 字节计算，不劈裂中文/emoji，包含精确省略字节数。很小预算无法容纳完整标记时返回短标记或空串，仍不突破字节上限。

折叠策略继续使用 `POLICY_VERSION = layered-v1`，原 `recall({"id":"..."})` 句柄和外层历史证据提示保留，`projectionRevision` 为 3。短输出、当前失败 bash、未通过验证、错误结果及非文本内容保护不变；`context` 事件新增 `smartExcerptAppliedCount / smartExcerptInputBytes / smartExcerptOutputBytes`，不包含原文。

## 本地验证入口

- Java：`StreamingSseAndCodingEventsTest` 含 Chat/Work 真实回环 OpenAI HTTP 流和 Coding 子套件；并运行所有 `Assistant* / Partner* / Coding*` 及 Wave 1/2/3 关联回归。JDK 22，离线 Maven，Node SDK 用指定 Node 24；桌面回连测试必须传 `-Dv1.desktop=true`，不能把默认跳过当验收通过。
- Node：`context*.test.mjs`、`patch-verifier.test.mjs`、`knowledge-tool.test.mjs`，额外 `memory-tasks.test.mjs`。
- 前端：`npm.cmd run build` 和 `tests/streaming-sse-coding.browser.mjs`；真实 Chrome + 本地 HTTP EventSource，1440/390px，覆盖流式、重连、终态竞态、审批及自动降级。额外重跑既有 verifier、PII 和 latency 浏览器套件。
- 保护核验：`target/wave4-preservation.json` 按上一轮最终证据核对 21,336 个冻结文件及受保护产品文件；授权共享文件的增量另列，不将整个 Git diff 误归为 Wave 4。

验收均为确定性离线夹具和本地真实传输，不代表付费模型效果、生产性能或部署状态。
