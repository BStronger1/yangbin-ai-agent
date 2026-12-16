# Wave 8 · OBS-QUERY-001

本轮对应 `v0.7.0 本地工程基线`。所有实现与验证限于本地工作树；没有部署、外部模型调用或生产 SLA 结论。完整验收收据位于 `target/wave8-obs-query-001.json`。

## 账号内查询

`GET /api/ai/governance/traces/query` 只从登录上下文读取身份；拒绝外部 owner/user 选择参数。未登录返回 401，伪造账号选择参数返回 403，非法参数返回 400，存储损坏返回 503。新接口即使在内部令牌未配置的开发环境也不继承匿名 admin。

| 参数 | 值域 / 默认值 |
| --- | --- |
| `status` | `RUNNING / SUCCEEDED / FAILED / CANCELLED / UNKNOWN` |
| `routerTier` | `local / flash / pro / mm_ocr_text / mm_local_vlm / mm_cloud_vlm / abstain / unknown` |
| `taskType` | 原 Trace 任务类型与 Router 文本、多模态意图的封闭白名单 |
| `failureCategory` | `model_error / cancelled / unknown / timeout / routing_error / retrieval_error / tool_error / verification_failed` |
| `spanKind` | `router / rag / memory / llm / tool / verify / vision / visual_check / pii_guard` |
| `minDurationMs` | 整数 `0..86400000`，缺省不限制 |
| `limit` | 整数 `1..200`，默认 50 |
| `offset` | 整数 `0..2147483647`，默认 0 |

所有过滤条件取交集。返回 `totalMatched / returnedCount / offset / limit / availableFacets / items`；facet 来自当前账号全部保留的 Trace，不因当前分页缩小。Trace 按开始时间倒序、同时间按 ID 排序，空页仍保留匹配总数。原 `/traces` 数组接口与异常过滤保持兼容。

## 聚合口径

`GET /api/ai/governance/analytics` 基于当前账号最多 200 条保留 Trace，加当前 UTC 日最近 100 条治理账本事件中尚未存在相同 Trace ID 的记录。Trace 优先，ID 去重，账本补充记录归入 `unknown / model_call`，不合成缺失的 Span、Token 或 TTFT。响应的 `source` 明示来源窗口和样本口径，不能视为全历史分析。

- 档位及任务类型的 `count` 是保留观测样本数，成功率为 `SUCCEEDED / 全部样本`，分母含运行中样本。DAG 任务投影与实际模型调用是不同观测对象，不据此推算模型供应商调用总量。
- 总耗时与 TTFT 分位数仅取非运行中记录；按排序后 `(n−1)×q` 线性插值、四舍五入到毫秒，与既有治理账本一致。路由均值使用已知非负观测值，可包括运行中样本。
- 失败分布包括 `FAILED / CANCELLED / UNKNOWN`，按次数降序、同频类别按名称排序。Span 失败次数采用相同状态定义。
- Span 次数含运行中记录；平均耗时、`durationSampleCount` 和 `totalDurationMs` 只取非运行中记录。前端阶段占比以 `totalDurationMs` 计算，缺失旧字段时才回退到次数乘均值。并行阶段累计耗时占比不等于端到端占比。
- DAG 仅识别保留的 `dag_*` 角色节点，普通父子/工具 Span 嵌套不会被算成 DAG。节点时间区间并集记为 `U`、持续时间之和记为 `S`：平均并发为 `S/U`，节约时长估算为 `S−U`。只有存在正重叠的任务进入均值分母；相接端点、零时长与空闲间隔不产生节约量。它是观测估算，不是串行对照实验。
- 空样本计数为 0，缺测延迟/成功率为 `null`；无并行 DAG 时平均并发及节约估算为 0。

## 脱敏报表

`GET /api/ai/governance/analytics/export?format=csv|json` 默认 JSON，仅输出固定聚合字段。没有 owner、Trace ID、提示词、原文、任意模型名称或密钥；响应带 `Cache-Control: no-store` 和附件下载头。

CSV 每格均双引号包裹、内部引号加倍；以 `= + - @ TAB CR` 等危险字符开头，或空白后含公式前缀的值，在原单元格前添加单引号。不能仅靠 CSV 引号阻止公式执行。

JSON 的 `schemaVersion` 为 `analytics-v1`。完整性字段 `fingerprintSha256` 为排除自身后整个对象的 SHA-256：对象键递归排序，数组保序，紧凑 JSON，UTF-8 编码。下载保留服务端原始字节，避免前端重新序列化把 `0.0` 改成 `0`。指纹用于完整性检验，不是数字签名。

## 验证入口

- `GovernanceAnalyticsAndQueryTest`：真实存储、鉴权过滤器和 MockMvc；组合过滤/分页/账号隔离、非法值、分位数、DAG 区间并集、公式中和、独立 JSON 指纹复算、旧记录/空账本与损坏 fail-closed。
- `yangbin-ai-agent-frontend/tests/governance-analytics-query.browser.mjs`：本地生产构建与 Real Chrome，在 1440/390 视口检查筛选、聚合、并行瀑布图、导出、历史字段兼容及布局。
- 测试使用 `-Dwave8.exportBrowserFixture=true` 可生成 `target/analytics-java-fixture.json` 与 `.csv`，供浏览器验证 Java 导出字节和跨语言指纹。数据全部是合成测试聚合。
- JDK 22、离线 Maven、Node 24 与本地 Chrome 的本轮命令和实际计数见收据；GitHub CI 仅同步配置，未声称本轮在线执行。
