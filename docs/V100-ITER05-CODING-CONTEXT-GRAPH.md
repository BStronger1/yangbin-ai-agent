# Iter 05 · 跨文件上下文与 Coding 检查点

2026-12-16 · v1.0.0 · `CODING-CONTEXT-GRAPH-001` · 本地工作树 `bd470996` + 既有未提交增量。

## 按需取上下文

```powershell
node coding-agent/bin/yangbin-code.mjs graph --seed src/symbol-graph.mjs coding-agent --max-chars 12000
```

种子路径相对于最后一个参数指定的工作区，用 `/` 分隔。输出形如 `[0] src/a.ts start -> src/b.ts`：方括号为跳数，其后是文件、定义名和指向的依赖。CLI 不需要模型；未索引到种子或预算连种子文件头都容不下时返回非零。没有改动 `run` 的提示词策略。

```js
import {buildSymbolDependencyGraph, extractContextSubgraph} from './coding-agent/src/symbol-graph.mjs';
const graph = await buildSymbolDependencyGraph({workspace: 'coding-agent', maxFiles: 200});
const view = extractContextSubgraph({graph, seedSymbols: ['extractContextSubgraph'], maxHops: 2, maxChars: 12000});
console.log(view.text);
```

- `repo-nav.walk` 按路径确定性遍历，在读取前过滤源文件，沿用 `confined`、可选 `resolve`、保护名、链接、二进制与 1 MiB 单文件限制。可指定 `path` 缩小起点，索引键仍相对工作区。默认最多 200 个文件，硬上限 1000；未扫描部分不进入统计。导入路径只匹配已索引节点，不据此额外开文件。
- `files` 为路径数组，`definitions[file]` 为定义名，`symbols[name]` 为所有定义文件；`imports[file]` 指向依赖，`importedBy[file]` 指向反向引用者。支持 JS/TS 相对导入、再导出与常见 require，Python 模块和相对导入，Java 显式、静态、通配导入及同包类型引用，Go 包目录后缀和 Rust 简单模块。纯词法启发式，不等价于编译器调用图；别名配置、多源码根、同名类型、复杂宏和动态反射可能误判或漏检。
- `seedFiles` 和 `seedSymbols` 取并集，双向 BFS 去重，按最短距离升序、全图入度降序、路径升序排列。`maxChars` 实为 UTF-8 **字节**上限；按整路径、整符号、整边装入，不切断字符。`selectedFiles` 按优先级排列，`omittedFiles` 包括跳数外和预算外的索引文件；`hopDistribution` 仅统计已选节点，`edgeCount` 只统计实际渲染的边。模块的 `compressionRatio = 1 - text 字节数 / 索引源码字节数`，空输入记 0，极短文件可能负节省。

## Fork 与恢复

```js
import {saveCheckpoint, forkFromCheckpoint, listLineage} from './coding-agent/src/checkpoint-fork.mjs';
// storeDir 来自可信调用方，放在候选工作区外。workspaceHashes 由调用方对已验证文件计算。
const root = await saveCheckpoint({storeDir, sessionId: 'main', turnId: 't1', stepIndex: 7,
  workspaceHashes, summary: '定向测试通过'});
const branch = await forkFromCheckpoint({storeDir, sourceCheckpointId: root.checkpointId,
  newSessionId: 'alternative', reason: '尝试另一种实现'});
const resume = (await listLineage({storeDir, checkpointId: branch.checkpointId})).at(-1);
```

Node 将排序后的摘要、随机 nonce 和父 ID 等写入临时文件，同步后用同目录硬链接独占发布，再移除临时名；需要支持硬链接的文件系统。`checkpointId` 是该规范化负载的 SHA-256。读取逐字节复核，沿父链检测重复 ID、丢失、链接和篡改；校验失败不返回部分结果。并发保存不覆盖同名记录。分叉继承源 turn、步号、摘要与文件哈希，新会话 ID 不得复用祖先会话 ID。

### 认证 HTTP（应用上下文 `/api`）

以下路径相对 `/api/ai/coding/projects/{projectId}/checkpoints`，POST 使用 JSON。未登录为 401，无内部令牌的本地默认管理员也不放行。每次访问都先核对当前账号下的项目，其他项目或缺失的检查点返回 404。

| 方法 / 后缀 | 输入 | 成功结果 |
| --- | --- | --- |
| POST 根路径 | `sessionId`, `turnId`, `stepIndex`, `workspaceHashes`, 可选 `summary`, `parentCheckpointId` | 新检查点、UUID `checkpointId`、`sha256` |
| POST `/{checkpointId}/fork` | `newSessionId`, 可选 `reason` | 继承源状态的新检查点；成功落 WAL 后才发布 `CHECKPOINT_FORKED`，仅附计数，不传摘要、路径或原因 |
| GET `/{checkpointId}/lineage` | 无请求体 | `lineage` 按根到当前排序，`integrityVerified: true`；完整链无法核验则拒绝，不把截断结果标为通过 |

Java 用 `AccountStorageRegistry` 的 `coding-checkpoints` 命名空间，校验哈希覆盖账号、项目、UUID 和状态。WAL 回放跳过损坏帧，缺失祖先或超出容量返回 409。每链最多 64 条、每账号 4096 条，满时拒绝新增而非静默淘汰父节点。HTTP 请求体最多 128 KiB，最多 256 个相对路径，值为 64 位小写十六进制 SHA-256；摘要最多 4096、原因最多 512 个 UTF-16 码元。不要在摘要或原因中写入凭据。

**恢复边界**：两端是独立存储，不共享 ID 或自动同步。恢复取核验后末条记录，调用方还须对照当前工作区重新计算文件哈希，有偏差时重新验证。记录完整不代表文件仍一致、测试实际通过或哈希由可信第三方签名。此接口不执行模型、创建运行中的 Coding 会话、回滚文件、复制对话或重开已封存候选，也不覆盖现有 `turn-checkpoint.json`。

## 40 文件离线消融

```powershell
python -B tools/benchmark_context_graph.py --out target/v100-iter05-context-graph-benchmark.json
```

固定 1 个 JS 入口、2 个一跳和 3 个二跳定义文件、1 个运行时插件、33 个报告噪声文件。词法基线保留入口，按去重查询词命中数取共 6 个文件（与图方法相同文件数），同分按遍历顺序。召回要求定义文件入选且名称出现在提示中，入口处的调用本身不算。压缩率分母为带文件头的全仓提示字符数，与模块原始源码字节分母不同。

| 方法 | 静态召回 | 含动态召回 | 提示字符 | 节省 | 中位延迟 ms |
| --- | ---: | ---: | ---: | ---: | ---: |
| `naive_full_repo` | 5/5 | 6/6 | 9400 | 0% | 66.130 |
| `flat_lex_topk` | 2/5 | 2/6 | 1403 | 85.07% | 67.199 |
| `symbol_graph_2hop` | 5/5 | 5/6 | 269 | 97.14% | 70.400 |

2026-12-16 Windows 本机 Node v24.22.3，同进程各预热 1 次、轮转采样 6 次，包含扫描、选取及渲染，不含启动或推理。图方法保留符号和边而非函数体，**本次没有延迟优势**。`order.method=card` 时字符串拼接加载 `providers/card.js`，图方法漏掉 `chargeCard`，可将该文件作为额外种子。本表不代表真实仓库 Token 节省率、模型准确率或任务完成率。

基准原始样本见 `target/v100-iter05-context-graph-benchmark.json`；本轮定向验证命令与结果见 `target/v100-iter05-coding-context-graph.json`。二者为本地运行产物，不是线上验收。
