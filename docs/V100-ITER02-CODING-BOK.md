# Iter 02 · Coding Best-of-K 受控修复与离线选优

2026-12-16（Asia/Singapore） · `CODING-BOK-VERIFIER-001` · v1.0.0 本地迭代，工作树 HEAD `bd470996` 加既有未提交改动。默认不启动多臂，不修改普通单轮入口。**Node 负责隔离执行，Java 只做已提交证据的比较及历史记录；两端均不应用补丁。**

## Node 24 宿主协议

入口：`coding-agent/src/best-of-k.mjs` 的 `runBestOfK(options)`。`runCandidate` 是受信任的宿主函数，不是模型下发的脚本。以下是本地适配示意，`executor` 表示调用方已有的执行器：

```js
const batch = await runBestOfK({
  workspace, k: 3, maxConcurrency: 2, signal,
  maxTotalRequests: 6, maxTotalTokens: 120000, maxTotalUsd: 0,
  requestBudget: { tokens: 20000, usd: 0 }, // 仅用于已知无增量费用的本地执行器
  totalTimeoutMs: 120000, armTimeoutMs: 50000,
  runCandidate: async ({ id, workspace, sessionDir, signal, emit, onGate, reserveRequest }) =>
    executor({ id, workspace, sessionDir, signal, emit, onGate, reserveRequest }),
});
```

- `k` 是 1–3 的整数，默认 1；并发 1–2，默认 2，实际不超过 K 和可预付首请求数。非法参数直接拒绝。总请求、Token、USD 默认 `60 / 1000000 / 0`。总时限默认 120000 ms，单臂时限默认等于总时限，两者均为 1–3600000 ms。`tempRoot` 默认系统临时目录，必须在来源工作区外。
- 从只读源捕获一份不暴露给回调的内存基线。每次分配随机临时根，`arm-1` 至 `arm-k` 逐文件独立写出，每臂另有自己的 `sessionDir`。不得向执行器转交主目录的 journal、长期记忆、原会话、外部写工具或本机目录代理。遵循 `workspace-path.mjs` 的保护路径策略，基线跳过凭据、环境文件、VCS 元数据、依赖目录等；拒绝链接、特殊文件、越界路径。上限 20 层、2000 个条目、1000 个文件、32 MiB。禁止改写策略文件。没有自动合并、发布或重试。
- 只以最终目录与基线的实际字节差生成 Unified Diff，不采信回调自报的 ID、diff 或分数。按路径排序，使用 Node 内建行差异和 3 行上下文，保留 CRLF、末行换行标记、新增、删除和多 hunk。二进制变更、非 UTF-8、孤立 CR、不安全文件名、过大差异或无法完整采集均拒绝该臂，不把截断结果当完整证据。单个变更文件和整份补丁各限 2000000 字节；另有限行与差分计算量上限。
- 回调可返回 `{status, verification, receipts, visualCheck, telemetry}`，或用 `emit` 上报现有 `repair_verification`、工具回执、视觉和异常事件。若有候选哈希则对照最终 `workspaceHash`，不一致或测试后又观察到写入则标过期。既无哈希又无事件时只能依赖宿主提交的快照证据。异常或超时臂标记 `snapshotUnavailable` 和固定原因码，不回传异常正文，不覆盖已封存的其他结果。

### 预算与取消

每次派发先同步预扣一笔 `requestBudget`，按请求数、最坏 Token 和整数微美元三维一起检查，检查与扣减之间没有异步让出。USD 最多六位小数，零美元只允许零费用请求。默认单笔 `{tokens:1, usd:0}` 仅代表一个本地夹具单位，不是供应商定价。取消、失败、未知用量不返还。`budgetUsed={requests,tokens,usd}` 是累计保守预扣，不是实付账单。

使用现有 `runAgent` 时，宿主把每臂的 `workspace` 和 `sessionDir` 作为独立输入，将 `signal`、`emit`、`onGate` 传给单臂执行路径。`onGate` 叠加在原 `ModelGate` 的逐轮账本和父级审批之前，首次使用已预扣额度，重试或压缩等后续请求逐笔再预扣。自定义执行器不用 `ModelGate` 时，首笔以外的每次发送**之前**必须同步调用 `reserveRequest({tokens, usd})`，不能先发再报，也不要与 `onGate` 重复扣费。只有在宿主能给出并落实可信单笔上界时才能授权真实请求；本轮没有连接付费模型。

达到上限时不为未来请求增加额度；已预付的请求可完成。下一次派发或追加请求无法预扣时立即停止派发并中止在途工作，`stopReason=BUDGET_EXHAUSTED`。发现超预留结算则标 `UNRESERVED_USAGE`，中止并拒绝该臂，不能用预扣数推断外部实际用量。外部中止或总超时设 `cancelled=true`；单臂 `ARM_TIMEOUT` 不取消整组。截止时间从基线捕获前起算，不按轮次重置。`finally` 只清理本次创建且父路径复核通过的临时根，清理失败显式报错。

**边界**：目录隔离不是 OS 级沙箱；协作取消及预扣约束受控执行器，不能强行终止任意同步 JS、阻止绕开准入的网络调用，或撤销已发送请求。宿主必须尊重信号、结束子进程与写入，执行不可信目标测试仍需既有沙箱。文件 I/O 收尾、同步计算和安全清理可能超过截止时刻，不承诺实时进程强杀。

## 盲选与认证 API

两端分别复用 `rankPatchCandidates` 和 `PatchVerifierScore.rankCandidates` 的 `exec-verifier-v1`，不读取模型身份、策略名、自评分或隐藏答案。实际差异、测试、回执、异常、视觉新鲜度、组内文件 Jaccard 和完全相同的 SHA-256 投票共同评分。按分数降序，再按补丁哈希、ID 和特征稳定打破平局。选第一个达标候选，不强行采用第一名。空补丁、纯删除、失败测试、未知写入、恢复待核对等不能凭共识翻盘。结果含 `winnerId`、`recommended`、`advisoryOnly=true`、`candidates[].verifierScore`、`selectionRationale`、`rejectedReasons`、预算和取消状态；全不合格时 `winnerId=null`。

默认 `app.coding.best-of-k-enabled=false`，`app.coding.best-of-k-max-k=3` 只能收紧至 1 或 2。两条路由均要求现有代理认证和项目归属；没有配置代理令牌时也拒绝匿名开发管理员兜底。`ownerId` 取自 `UserContext`，不从正文选账号。未认证 401，关闭或项目不属于当前账号 404，格式或 K 错误 400，请求体大于 8 MiB 为 413，超预算 429。

`POST /api/ai/coding/projects/{projectId}/best-of-k/rank` 接收非空 Node 结果或等价证据，示例：

```json
{
  "k": 1,
  "maxTotalRequests": 2, "maxTotalTokens": 500, "maxTotalUsd": 0,
  "candidates": [{
    "id": "arm-1", "status": "SUCCEEDED",
    "diff": "--- a/a.js\n+++ b/a.js\n@@ -1 +1 @@\n-return x > 1;\n+return x >= 1;\n",
    "verification": {"status": "PASSED", "testsRun": 2, "failures": 0},
    "receipts": [{"effect": "COMMITTED"}],
    "telemetry": {"requestCount": 1, "totalTokens": 100, "costUsd": 0}
  }]
}
```

候选 ID 必须唯一，`k` 缺省取实际数量；仅预算熔断或取消时允许少于声明的 K。`budgetUsed` 如提供须与逐臂已知量相容；未知量不冒充零，显式对应限额缺少用量时拒绝。`ModelGovernance` 按账号当前剩余请求、Token 和已配置的 USD 上限（含在途预扣）预检，不新建模型租约、不二次计费。预检不是历史账单认证。Java 不启动 Node、测试或 shell，既不信任上传分数，也不能证明用户提交的测试记录真实。

`GET /api/ai/coding/projects/{projectId}/best-of-k/history` 从 `AccountStorageRegistry` 的 `coding-bok` 分账号 WAL 按项目读取，账号保留最近 200 组，单项目最多返回 20 组，最新在前。结果只存比较摘要（含 ID、评分和结构化用量），不存原始 diff、提示词、工具输出或错误正文；重放验证 owner。`BEST_OF_K_RANKED` 事件与 `verify/best_of_k` Trace 以服务端 UUID 关联，只带白名单指标。事件成功代表比较已完成，不代表候选正确。验证范围是单进程注册表重建和 WAL 重放，不是断电、分布式多写或线上重启。

## 离线对照（2026-12-16）

`tools/benchmark_coding_bok.py` 仅用 Python 标准库生成 12 种场景 × 5 个阈值，种子 `20261216`。每题三个候选随机置换后赋 ID；一次本地 Node 24 子进程复用产品选优器，输入不含类别或真值。不执行候选代码。公开检查模拟一个边界用例，纯删除陷阱附无关冒烟绿灯；独立 Python 谓词对阈值附近七个整数判真。60 题中 50 题至少有一个正确候选。`single_arm` 直接取第一臂，`majority_hash` 取相同 diff 的 SHA-256 票数最多者（含空补丁，同票取最早提交）。

| 策略 | 解决 / 60 | 误选 / 实际选择（本轮 FRR） | 弃选 | 平均模拟请求倍率 |
|---|---:|---:|---:|---:|
| single_arm | 17（28.33%） | 43/60（71.67%） | 0 | 1.0× |
| majority_hash | 13（21.67%） | 47/60（78.33%） | 0 | 3.0× |
| best_of_k_verifier | 38（63.33%） | 12/50（24.00%） | 10 | 3.0× |

弃选不算解决；按全部任务计，验证器误选为 12/60（20%）。每臂固定一个模拟请求，弃选也付出全部三臂预算。相对单臂多解 21 题，付出三倍模拟请求，不是实测美元、延迟或真实模型准确率。第 8 题两份相同的过拟合补丁各 87 分，击败 85 分的真修复；第 9 题正确补丁的 UNKNOWN 回执导致弃选；第 10 题全错且弃选；第 11 题全错但弱测试仍给出推荐。不能以共识代替更强的独立测试。

## 复验与证据

Node 24.22.3、OpenJDK 22.0.1、Python 3.12.7。本工作树没有单独的 `PatchVerifierScoreTest`，现有验证器回归位于 `CodingVerifierAndRagToolTest`。

```text
node --test coding-agent/test/best-of-k.test.mjs coding-agent/test/patch-verifier.test.mjs
mvn -o -s <intern>/tmp/yangbin-maven-settings.xml -gs target/wave1-maven-global-settings.xml -Dtest=CodingBestOfKServiceTest,CodingVerifierAndRagToolTest test
python -B tools/benchmark_coding_bok.py --out target/v100-iter02-bok-benchmark.json
python tools/yangbin_doctor.py --json
```

定向 Node 25 + 22，Java 15 + 20。新 Java 测试对 6 组共 15 个候选逐项比较 Node 与 Java 的排名、分数、特征和理由，另将真实隔离目录运行的本地夹具结果提交到认证 MockMvc。没有运行全量套件、调用付费 API 或部署。逐题明细见 `target/v100-iter02-bok-benchmark.json`，本轮收据见 `target/v100-iter02-coding-bok.json`。
