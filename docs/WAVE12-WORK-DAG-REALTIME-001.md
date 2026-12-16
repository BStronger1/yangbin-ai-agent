# Wave 12 · WORK-DAG-REALTIME-001

日期：2026-12-06（Asia/Singapore）。目标版本：v0.8.0。本轮只在 `worktrees/yangbin-repair-pairs` 修改产品、测试和本文，保留 Wave 1–11。最终实际验证以 `target/wave12-work-dag-realtime-001.json` 为准；不将历史验收算作本轮通过。

## 实时拓扑事件

`GET /api/ai/work/dag/runs/{runId}/events` 返回 `text/event-stream;charset=UTF-8`。身份来自当前认证上下文，不接受请求传入的账号。未登录 401，其他账号或不存在的运行 404；独立 32 路订阅许可满时立即返回 429。

事件格式：

```text
event:dag_state
id:<seq>
data:{"seq":<seq>,"run":<完整 WorkDagRun 快照>,"terminal":<boolean>}

event:done
data:[DONE]
```

订阅注册和首帧快照在状态迁移锁内完成。节点执行仍由原来的两个有界工作线程执行；推送在独立的有界调度器上交付，每个订阅最多缓存 32 帧，总线也限制 32 个订阅。慢订阅溢出会结束该订阅，客户端读取最新快照；不会取消 DAG 或阻塞角色工作线程。断连、终态、异常和超时释放许可。单连接最长五分钟，结束后前端回退 HTTP 轮询。

`seq` 随状态快照递增并写入检查点。重试继续使用同一序列，历史无 `seq` 的检查点从 0 兼容读取。恢复中断任务时继续递增，不自动重跑模型。首帧提供最新完整状态，不维护无限历史事件，也不按 Last-Event-ID 重放旧内容。

`PARTIAL_FAILED` 可能仍有独立分支执行，或处于完成节点与后续调度之间。只有运行已经收尾且没有在途节点时，`terminal` 才为 true，并随后发送 `done`。已结束的运行订阅只返回当前快照和 `done`。取消时仍等待在途角色退出后完成事件流。

## Markdown 报告

`GET /api/ai/work/dag/runs/{runId}/export?format=markdown` 默认 Markdown，其他格式返回 400。响应为 UTF-8 字节、`Content-Disposition: attachment`、仅由已校验运行 UUID 组成的安全文件名和 `Cache-Control: no-store`。

渲染器 `WorkDagMarkdownExporter` 不调用模型、不读取资料文件。同一快照输出相同文本，包含运行概览、最新成功修订/综合正文、引用质检证书、研究者来源附录和节点执行账本。失败、取消和运行中的任务保留真实状态；没有正文或质检就明确标注未知，不补造完成或分数。

质检表对比首轮与最后已产出的报告，包含 `faithfulnessScore`、已引用/支撑句数、未支撑句数、无效引用数、表格错绑计数，以及定点修订是否触发。分数来自已有确定性 CitationVerifier，不是外部事实正确性保证。脱敏后的展示文本可能不同于受检正文，证书明确说明这一点。

并行收益估算为 `max(0, serialDurationMs - durationMs)`。节点耗时采用各节点当前或最近一次尝试；墙钟包含等待、检查点及重试间隔，重试不重置原运行起点。该估算没有真实串行对照，不用它声称模型质量或生产加速收益。

附录只投影成功 researcher 节点的脱敏标题、页码和模态，不包含资料原文或原始内部 ID。引用编号按最后受检节点的祖先证据顺序重建，避免自定义图的无关分支造成引用错号；未纳入受检正文的来源明确列为补充资料。

所有动态文本都经过现有 PII 规则和报告导出专用脱敏：凭据键值、Bearer/Basic、私钥、当前账号及 32 位账号标识、Windows/UNC/POSIX 路径和链接目标。导出不直接投影任务原始 prompt、请求标识、内部错误或资料原文；综合正文保留已有产出并应用脱敏。原始 HTML 转义，表格单元格进行 Markdown 转义。

## 前端行为

`WorkDagCard.vue` 优先使用原生 EventSource。HTTP 响应与 SSE 共用 `seq` 门禁，较旧结果不会覆盖新快照；同序列的权威终态可结束连接。断流、连接超时、不支持 EventSource 或事件异常时自动切回原有轮询，并温和提示连接状态。

切换历史任务、账号变化、取消、局部重试和组件卸载会关闭旧连接，旧请求通过账号/任务代次检查，避免跨页覆盖。只有显式取消操作会取消后台 DAG，切页不取消。正文折叠区复用经过 DOMPurify 的 `ReplyMarkdown`；下载使用服务端返回的真实 Blob 字节并释放临时 URL。历史没有 `seq` 或 export 元数据的记录仍可读取、预览和导出。

## 验证与证据

- Java：指定 JDK 22 与离线 Maven；`WorkDag*Test,TaskTrace*Test,StreamingSseAndCodingEventsTest`。新增 `WorkDagStreamingAndExportTest` 使用真实并发工作线程、控制器 Flux 和 MockMvc 编解码；角色及模型均为本地确定性桩。
- 浏览器：既有 Node 24、Playwright 和本机真实 Chrome，运行生产前端构建与真实回环 HTTP SSE。`work-dag-realtime-export.browser.mjs` 验证双尺寸实时推进、乱序防护、断流回退、XSS、下载字节及订阅清理；复跑 `work-dag-orchestrator.browser.mjs` 保留原轮询兼容覆盖。
- 浏览器报告：`target/wave12-browser/report.json`、`target/wave12-browser-wave7-regression/report.json`，分别含 1440/390px 截图；本轮下载测试使用确定性 Markdown fixture，Java 测试独立校验实际渲染器和 HTTP 导出字节。
- 首轮 Java 的失败保留于 `target/wave12-java-regression.log` 与 `target/wave12-java-first-reports/`：一项是 Spring MVC 丢失 SSE charset 的真实缺陷，一项是断言未处理合法 Markdown 下划线转义。修复后结果记录在最终收据，不删除初次失败。
- 保留性核验：`target/wave12-preservation-baseline.json` 与 `target/wave12-preservation-audit.json`，核对本轮范围之外已有文件的内容哈希。

本轮零新增依赖、零付费调用、零外网、零 SSH、零部署、零 commit/push。未修改 experiments 冻结数据/权重、任何协作状态页或正式简历。没有更新 worktree 之外的 PROJECTS/HANDOFF，遵循本轮明确写入边界。请求配置为 Astra Ultra / ultra / priority；无法从当前运行时核实的模型、推理和速度字段在收据记为 UNKNOWN，不通过本文宣称切换。
