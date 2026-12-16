# Iter 07 · HMMEM-ADAPTIVE-001

2026-12-16（Asia/Singapore）｜Yangbin AI Agent v1.0.0，Cluster C。以下为本地确定性检索、MockMvc 和真实 Chrome 离线夹具结果；不代表论文复现、模型准确率或线上健康。

## 检索与证据

`HmmemLiteGraph.rank` 和 `rankOneHop` 仍是原固定权重对照；`MemoryService.search` 调用 `rankAdaptive`。既有项目路由保留，另可使用 `GET /api/ai/memory/search?projectId=…&q=…`。启用记忆时新增 `gateProfile`，由显示搜索结果的 `CodingMemory.vue` 展示。信号只用固定标签，不回传原始查询。`MemoryGraph.vue` 负责图谱与裁决。

|模式|一跳 / 二跳|时序 / 因果|决策|
|---|---|---|---|
|directLookup|0.16 / 0.015|1 / 1|完整键优先，其他无显式信号的查询也走直查。精确锚点乘 1.6，其余乘 1.12。|
|causalMultiHop|0.46 / 0.34|1 / 1.3|因果、依赖词或多实体。ENTITY 乘因果系数的平方根。|
|temporalUpdate|0.38 / 0.09|1.6 / 1|时序词优先于因果；混合时二跳为 0.26、因果为 1.25。|

同一端点保留多个关系通道，按查询取最大加权边而非累加重复边；时序边仍只向新事实传播。时序得分乘 `1 + 0.6 × exp(-距图中最新有效事实天数 / 30)`；使用事实时钟，不以跨记录版本号判断新旧。旧事实不得起跳、中继或接收扩散；旧措辞只能在传播结束后向最终更正转移相关性，不构造虚假旧节点路径。内部排名仍保留带 `supersededBy` 的诊断行，搜索和基准均排除它们。图排名不修改存储，不自动裁定冲突。

## 人工裁决

`GET /api/ai/memory/graph?projectId=…` 及两个项目图谱路由为 `CONFLICTING_ACTIVE` 增加 `leftEvidence` / `rightEvidence`（最多 160 个码点的摘要、来源类型、事实时间）。左右对应 `keepItemId` / `archiveItemId`，并非推荐胜方。旧响应缺少摘要或版本时只读。较长原文应在有效记忆列表核对。

`POST /api/ai/memory/resolve-conflict`：`projectId`、`winnerItemId`、`winnerVersion`、`loserItemId`、`loserVersion`、`resolution`、可选 `note`（至多 240 字符，沿用凭据拦截）。提交前二次确认，右侧采信同时调换 ID 与版本。只接受明确动作和双方正整数版本；认证从代理上下文取得，不接受请求体指定账号。新接口拒绝未配置令牌时的本地管理员回退。

- `KEEP_WINNER_ARCHIVE_LOSER`：只归档未采信条目，记录 `supersededBy`、保留版本和时间，保留原文及来源。
- `KEEP_BOTH_MARK_REVIEWED`：双方保持 ACTIVE，项目审计按包含双方版本的候选 ID 记录。当前版本不再列入待审计数，版本变更且仍冲突时重开。不把审阅当作真值确认。
- 沿用单 JVM 单写者锁和同目录原子替换。先检查归属、双版本、状态，再重算当前候选，拒绝伪造配对。未认证 401、越界 404、版本漂移或重复审批 409；失败不写入，浏览器刷新后须重新确认。旧 `consolidate` 仍拒绝直接处理冲突。项目审计随遗忘清除关联备注。成功落盘后发布 `MEMORY_CONFLICT_RESOLVED`，总线仅含标准关联字段、账号隔离字段及计数/布尔值，不含项目、条目、原文或备注。进程内事件不是持久消息队列。

## 防泄漏消融

标准库 Python 生成数据、计分和落盘，调用已编译的 JDK 探针 `HmmemAdaptiveProbe`，不启动 Spring。`flat_bm25` 使用相同分词和 BM25 参数，无图、精确键加分或更正保护；后两臂直接运行生产 `rank` / `rankAdaptive`，只有它们的配对差异用于判断门控收益。

正式集 seed 70127，数据 SHA-256 `29035ec60271249b64b2e7ca5ce95435eadc93b28173ff3c7d86d412eca6e84a`。每类开发 8、盲测 16，合计 24 + 48。按实体与独立语料分组、随机行序、无语义 ID。精确查允许键入查询，但答案值不可见；因果题查询与中继、终点零词面重叠，命中必须给出指定三节点路径。每题包含旧事实和同时间未裁决冲突干扰。JVM 只接收查询与无标签记录；正确 ID、支持集、旧事实、分组和模式仅在 Python 侧计分。盲测是合成留出集，复用场景结构，不是第三方隐藏评测。

每题一个正确终点。Recall@3 为命中率，MRR@3 未命中记 0；噪声率为前三中出现任一非目标、非必要链路节点的题占比，旧事实零污染率为前三终点无过期记录的题占比。另报路径清洁率与未裁决冲突命中率。索引预热后每题 3 次热身、9 次轮换计时取中位数，跨题最近秩 P95，单位 ms；排除建图、启动、IO、HTTP 与上下文预算截断。小样本时延随机器负载变化。

### test（n=48，分场景各 16）

|场景|臂|Recall@3|MRR@3|噪声率|旧事实零污染率|P95 ms|
|---|---|---:|---:|---:|---:|---:|
|直查|flat_bm25|16/16|0.6875|100%|75%|0.0746|
|直查|static_two_hop|16/16|1.0000|100%|100%|0.1622|
|直查|hmmem_adaptive_gate|16/16|1.0000|100%|100%|0.3309|
|因果|flat_bm25|0/16|0|100%|56.25%|0.0797|
|因果|static_two_hop|1/16|0.0208|93.75%|100%|0.1561|
|因果|hmmem_adaptive_gate|6/16|0.1250|62.50%|100%|0.3516|
|时序|flat_bm25|2/16|0.0625|100%|0%|0.0890|
|时序|static_two_hop|16/16|0.6875|100%|100%|0.1490|
|时序|hmmem_adaptive_gate|16/16|0.9688|100%|100%|0.4191|
|总体|flat_bm25|18/48|0.2500|100%|43.75%|0.0777|
|总体|static_two_hop|33/48|0.5694|97.92%|100%|0.1553|
|总体|hmmem_adaptive_gate|38/48|0.6979|87.50%|100%|0.3366|

相对静态，截断名次提升 15、持平 32、退步 1。四次信号漏判（`trace`、`active` 各两次）；`233e1ad848` 的 `trace BadgerService` 从命中降至前三外。因果仍漏 10/16。直查降低了扩散分值，但没有降低前三含噪率。时序 MRR 提高，同时未裁决冲突干扰由 0/16 增至 4/16。两个图臂全部 48 题路径清洁，非门控新增收益。自适应 P95 高于静态，不能宣称全面胜出。

首轮 Java 负例：完整同名实体形成强一跳时，双跳目标仍第四，已保留断言。预跑 seed 70126 的英文 `of` 可形成词面捷径，弃用其成绩，原始诊断留在 `target/v100-iter07-pilot.json`。更正模板、增加零重叠与路径断言并更换盲测实体后运行正式集，未按结果调权。

## 复核顺序

使用工作区指定的 JDK 22、Node 与本地 Maven 离线配置，从仓库根运行：

```powershell
mvn -o -s ../../tmp/yangbin-maven-settings.xml -gs target/wave1-maven-global-settings.xml '-Dtest=HmmemAdaptiveAndConflictTest,HmmemTwoHopAndConsolidationTest,HmmemGraphSafetyTest,MemoryConsolidationLifecycleTest' test
Push-Location yangbin-ai-agent-frontend
npm.cmd run build
node tests/memory-adaptive-conflict.browser.mjs
Pop-Location
python -B tools/benchmark_hmmem_adaptive.py --out target/v100-iter07-hmmem-benchmark.json
python tools/yangbin_doctor.py --json
```

Java 4 类 54 项（新增 21）通过。Chrome 158 使用生产构建与离线 HTTP 夹具，在 1440 / 390 px 共 22 项通过，2 条预期 409 资源诊断，其他控制台错误、页面错误、外部请求及横向溢出均为 0。截图和报告见 `target/v100-iter07-browser/`。最终检查与范围见 `target/v100-iter07-hmmem-adaptive.json`。未新增依赖、调用模型、提交、推送或部署。
