# v1.0.0 Iter 03 · 前缀编排、延迟 SLA 和边车演练

2026-12-16 · INFERENCE-OPTIM-001。仅本地工程验证。这里有三种不同口径：Trace 测量的是应用侧调用时间，回环压测测量的是桩 HTTP 延迟，前缀消融估计的是合成负载下的潜在收益。三者都不是服务商 KV 命中回执。

## 请求与统计的边界

`inference/PromptPrefixPlanner.plan(owner, model, stable, tail)` 接收 `Stable(system, toolSchemas, frozenSkills, memorySummary)` 和 `Volatile(timestamp, session, recentTurns, user, retrieval)`，返回请求级 `Plan`。前缀以 System 开头，按工具名自然序排列 `[tool:name]`，再接 `[skills]`、`[memory]`；后缀依次为时间、会话、历史、用户与检索，每节用 LF 分隔。调用方必须保留消息角色，尤其不能把用户或检索材料提升为 System。Schema 值为冻结的序列化字符串，生成方需固定内部 JSON 键序；不擅自重排有语义的数组。`diagnosePrefixStability` 启发式检查 ISO 秒级时间、UUID 和同一对象键逆序，只输出建议。稳定区出现时间或请求 ID 时拒绝规划，不猜测如何重写指令。

- `prefixHash` 为前缀 UTF-8 字节的 SHA-256 前 16 个小写 hex，估算 token 为 `ceil(bytes/4)`。每个账号共享 64 个 `(模型摘要, 前缀摘要)` 的访问序 LRU；空闲满 300 秒过期，命中刷新。除账号隔离键外，只保留摘要、时间和标量，不留 Plan、原文或生成结果。统计为进程生命周期累计，重启清零。
- `prefixChurnCount` 统计同模型仍在窗口内的相邻前缀切换，包含合法的指令/工具版本变化，并不能单独证明时间污染。命中时 `estimatedCachedTokens` 和 `estimatedSavedInputTokens` 均取前缀 token，表示可能省去的重复预填充量，不从配额中扣除。首个并发调用尚未预填充完成也可能被估作命中。
- `PartnerChatService` 将工作目标、交付物和约束从 System 移至本轮用户材料，保留权限边界、PII 检查、图片与溯源输入。`ModelGovernance` 在实际下发前排序工具；同步、流式及工具循环按已准入的模型调用观察开头的 System 与工具定义。动态消息保留原结构，不把规划文本重复注入。无法规划时保留延迟样本，但不伪造缓存 miss。估计不校验服务商实际模板、最低缓存长度、路由副本或分块策略。

## 只读 SLA

`GET /api/ai/inference/sla` 使用 Spring 的 `/api` 上下文路径。代理未认证、缺失 `UserContext` 或开发模式令牌为空均返回 401。接口不接受账号选择，返回 `Cache-Control: no-store`；`prefixCache` 为当前账号累计统计，`buckets` 只含工作空间、模型摘要、样本数、分位数、命中率和超限数。无提示词、前缀指纹、原模型名或调用标识。

`ModelGovernance.finish` 将 `TaskTraceStore.completeTrace` 成功写入后返回的 Trace 交给 `InferenceSlaService`，不额外读 WAL，不改变结算。E2E 取 Trace 区间（可含上游 span，不代表整段多轮会话），TTFT 取首个可见流式片段；同步或无首片的样本不按 0 填补。使用明确的 work/coding/agent 任务类型或工作消息标记、工具调用识别工作空间，缺省 CHAT。仅统计经过此链路的模型调用，不回填历史，也不覆盖独立 Node 推理。

每个账号、工作空间和模型桶仅保留最近 256 条；P50/P95 取升序第 `ceil(p × n)` 项。`ttftSampleCount` 和 `prefixSampleCount` 是各自有效分母，无样本时对应值为 null。`app.inference.ttft-sla-ms` 默认 1500，`app.inference.e2e-sla-ms` 默认 15000；任一严格超过阈值则当次计 1 次，通过 `AgentEventBus` 发布 `INFERENCE_SLA_BREACH`，仅携带标准关联字段和已有耗时，不拦截请求。滑窗同样重启清零。

## 三边车 CLI

```powershell
python -B tools/sidecar_launcher.py plan
python -B tools/sidecar_launcher.py health --router http://127.0.0.1:18129 --timeout-ms 500
python -B tools/sidecar_launcher.py rehearsal --out target/v100-iter03-sidecar-rehearsal.json
```

`plan` 不连网、不启动进程、不写文件。拓扑顺序 router → parser → reranker，反向关闭。18129 为路由默认端口，18130/18131 仅为 parser/reranker 规划示例，不表示服务已安装。可用 `--router`、`--parser`、`--reranker` 覆盖。`health` 只访问显式声明的服务，至少一个；全量校验通过才并发探测。仅允许 `http://127.0.0.1:端口` 或 `http://localhost:端口`，可附 `/` 或 `/health`，统一固定为 IPv4 回环；拒绝端口冲突、用户信息、查询、重定向和其他地址。GET `/health` 要求 HTTP 200、最多 16 KiB JSON、`status=ok`。超时 1–5000 ms，默认 1000 ms。退出码 0 成功、1 不健康或演练失败、2 参数/本地 I/O 错误。不会加载环境文件或回显响应正文。

`rehearsal` 使用三个标准库子进程自绑定临时端口，`/infer` 不运行 ONNX 或解析真实文档。6 个并发线程，每角色 20 次请求；按成功响应计算往返 P50/P95 和吞吐。之后使 parser 返回 503，连续两次失败后第三次短路，其他服务继续正常。关闭控制管道后逐个 wait，超时强制停止也判失败。仅核验本次创建的进程句柄，不扫描或停止系统中已有服务。

本轮 60/60 成功，228.77 请求/秒，P50 22.732 ms、P95 38.271 ms。parser 按预期短路，另两者各 3/3 正常；三个退出码均为 0，强制终止 0，残留 0。数值受本机负载影响，不能外推真实推理容量。

## 配对消融

```powershell
python -B tools/benchmark_prefix_cache.py --out target/v100-iter03-prefix-benchmark.json
```

纯 Python 确定性模拟，使用与 Java 测试相同的 UTF-8 指纹样例。单账号、单模型、200 轮 × 3 步，12 个工具轮转，四段请求之间设置三次超 TTL 间隔。对照组把时间放在 System 开头并轮转工具顺序，实验组将时间移到后缀并固定工具顺序。两组估计输入总量均为 763,375 token。按整段哈希计算，不模拟部分前缀命中。

| 口径 | 未稳定 | 稳定编排 |
| --- | ---: | ---: |
| 前缀命中 | 0/600 | 596/600（99.33%） |
| 可复用输入 | 0 | 702,088（91.97%） |
| 估算平均 TTFT | 535.30 ms | 184.26 ms |
| 估算输入费用（相对单位） | 763,375 | 236,809 |

每次 TTFT 固定 90 ms，冷/热 token 分别加 0.35/0.05 ms；输入费用按冷/热 1/0.25 单位计算。基于这些假设，估算 TTFT 下降 65.58%、输入费用下降 68.98%。孤立短问答两组均为 0/1 命中、降幅均为 0。不是实际账单或线上提速承诺。

## 离线复验

```powershell
mvn -o -s ..\..\tmp\yangbin-maven-settings.xml -gs target/wave1-maven-global-settings.xml '-Dtest=PromptPrefixAndSlaTest,TaskTraceStoreTest,AgentExecutionPipelineAndBusTest' test
mvn -o -s ..\..\tmp\yangbin-maven-settings.xml -gs target/wave1-maven-global-settings.xml '-Dtest=AssistantWorkspaceTest,ModelGovernanceTest' test
python -B -m unittest -v tools/test_sidecar_launcher.py
python tools/yangbin_doctor.py --json
```

指定三类 36/36（新增 18），直接关联两类 42/42，Python 14/14。收据 `target/v100-iter03-inference-optim.json`。未执行全量 Java/Node、付费 API、提交、推送或部署。
