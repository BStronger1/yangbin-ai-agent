# Iter 09 · GROUNDING-CLAIMS-001：声明与跨文档核验

2026-12-16，Yangbin AI Agent v1.0.0 本地迭代。仅核对调用者传入的证据，不检索、不请求模型、不改变旧 `/ai/knowledge/verify-citations` 接口或生成链路。`CitationVerifier` 的公开方法、记录和旧评分保持原样；两个核验器共享句界、引用模式、词项、规范化数值和 Markdown 单元格解析。旧表格归属逻辑提取为包内函数，以便同一回答只解析一次表格。

## 调用与解释

`POST /api/ai/rag/verify-claims`（应用上下文 `/api`），JSON 示例：

```json
{
  "answer": "支付 P95 为 49ms，但 P99 为 180ms。[资料1]",
  "chunks": [
    {"id":"a", "source":"report.md", "content":"支付 P95 为 49ms，P99 为 90ms。"},
    {"id":"b", "source":"review.md", "content":"支付 P95 为 80ms。"}
  ]
}
```

本例前半句 `SUPPORTED`、后半句 `CONTRADICTED`，`faithfulnessScore` 为 0.5。`crossDocumentContradictions` 另列 a/b 的支付 P95 分歧（49ms、80ms）。未引用的 b 不影响两条声明的判定。

- `claims[]`：`claimText` 是原回答 UTF-16 `[start,end)` 切片，不含分句边界和首尾引文；内部标记仅在核验时剔除。`[1]`、`[资料1]` 按输入顺序从 1 开始寻址；`citationIds` 返回片段 ID，缺省用序号，越界保留方括号编号。先按旧句界收拢句末标点后的引文，再切并列、转折、因果等分句；无标记的分句优先采用同句右侧最近标记，否则沿用左侧，不跨句。对明确的后续指标可沿用同句主语。
- `supportScore` 是非数值词项覆盖率，不是置信概率。`unsupportedNumbers` 单独核对标量与单位，`misboundTableClaims` 标明行列错配，`contradictionDetails` 给出冲突依据。有效引用下，明确冲突优先于词项分，任一被引来源明确反驳即可判 `CONTRADICTED`。引用缺失/无效或无匹配事实且覆盖率低于 0.45 判 `UNSUPPORTED`。未发现明确反驳但覆盖率低于 0.85、数值缺证或抽取出的事实未全部定位，判 `PARTIAL`。其余判 `SUPPORTED`。
- `counts` 含四态计数；`faithfulnessScore` 为严格支持数 / 全部声明数（空集合为 0），`durationMs` 是核验耗时。跨文档按规范化实体和指标/方面对齐，返回 `entityKey, metricOrAspect, sourceAId, valueA, sourceBId, valueB, kind`，类型为 `NUMERIC`、`POLARITY` 或 `TABLE`。相同 ID 或相同非空 `source` 不作为不同文档；不同文档应使用不同的来源标识。
- 无 `UserContext` 返回 401，正文缺失、空回答或缺少材料数组返回 400。预算超限返回 413：回答 8192 个 UTF-16 单元，最多 64 个片段、总正文 65536、单个 ID 128、来源名 512；最多 128 个声明、2048 个表格单元、4096 条来源事实、1024 项跨文档冲突，单声明另有限值。成功仅向当前用户的 `AgentEventBus` 发布 `CLAIM_GROUNDING_VERIFIED`，指标为 `durationMs`、`chunkCount`、`spanCount`、`hitCount`，不传正文、文件名、引文 ID 或矛盾详情。

## 离线复现（PowerShell）

先配置 JDK 22.0.1 的 `JAVA_HOME`，将 JDK 与 Node 的 bin 目录加入 `PATH`。将 `YANGBIN_MAVEN_SETTINGS` 指向本机可用的离线 Maven 设置，准备已有的全局设置文件和本地依赖缓存。

```powershell
mvn -o -s $env:YANGBIN_MAVEN_SETTINGS -gs target/wave1-maven-global-settings.xml '-Dtest=ClaimGroundingVerifierTest,EnterpriseDocumentIngestTest,CitationTableTripleTest' test
python -B tools/benchmark_claim_grounding.py --out target/v100-iter09-claim-grounding-benchmark.json
python tools/yangbin_doctor.py --json
```

基准仅用 Python 标准库驱动测试目录的 `ClaimGroundingProbe`，单个 JVM 实际运行 Java `verify`，不向核验器发送金标。固定 70 条单声明（30 支持、20 明确或隐式矛盾、20 无据）和 20 对资料（10 冲突、10 一致或不同主体/指标）。按题目配额没有独立 `PARTIAL` 金标，该状态由 Java 测试覆盖，不能据此估计四分类宏平均。报告保留样本、逐例预测、混淆表、错误编号及夹具哈希。串行预热 90 次再测 90 次，吞吐按总核验时间计算，P95 为升序第 86 项；不含进程启动、编解码和 HTTP 开销，不代表服务 SLA。

## 本轮结果和负例（2026-12-16）

限定 Maven 运行最终 96/96（新增 25、文档导入 22、旧表格 49）。扩展测试一度 94/96：中文行列连写产生跨单元格二元词，正确声明被判 `PARTIAL`；改为在精确行列匹配后分开计词，再次运行通过。初次基准中表头单位导致的 4 个 `PARTIAL` 也已通过独立数值校验修正。保留中间失败记录 `target/v100-iter09-retest.log`。最终基准为同一组开发夹具上的结果，不是独立留出集。

|二分类口径|TP / FP / FN / TN|Precision|Recall|F1|
|---|---|---:|---:|---:|
|无据或矛盾告警（70 条，`UNSUPPORTED` 或 `CONTRADICTED` 为正，`PARTIAL` 不报警）|37 / 1 / 3 / 29|97.37%|92.50%|94.87%|
|仅 `CONTRADICTED`（70 条）|18 / 0 / 2 / 50|100%|90%|94.74%|
|跨文档存在冲突（20 对）|8 / 0 / 2 / 10|100%|80%|88.89%|

本机热 JVM 约 1500.63 题/秒，P95 1.6193 ms。原始分数及全部预测见 `target/v100-iter09-claim-grounding-benchmark.json`；验收收据 `target/v100-iter09-grounding-claims.json`。

- #29–30：“关闭 / 禁用”被降为 `PARTIAL`，“断网使用 / 离线运行”误判 `UNSUPPORTED`。
- #49–50：“只读 / 接受写入”与“永久保留 / 三天后自动清理”未明确判为矛盾。前者虽报无据，但不是正确的矛盾分类。#69–70 无依据的修饰语仅判 `PARTIAL`。
- #79–80：跨文档“只读 / 接受写入”“未接入网络 / 联网状态”漏检。不同来源发生分歧不代表能裁定哪个正确。

**诚实边界**：基于确定性的实体、数值、表格、极性与词项匹配，不替代通用语义 NLI。省略主语、复杂否定、同义改写、时间/版本差异、单位换算及多值单元格均可能造成误判；同名实体不一定是同一对象。此处只验证本地固定规则和接口，不证明模型准确率、证据真实性或线上健康。
