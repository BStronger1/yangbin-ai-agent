# V100 Iter 06 · 多语言验证解析器与 Coding Hybrid RAG 升级

- 任务代号：`CODING-MULTILANG-RAG-001`
- 交付范围：Node 侧 `coding-agent/src/multilang-verifier.mjs` + Java 侧 Coding `knowledge_search` Hybrid RAG 升级与受控团队只读策略。

## 一、多语言代码验证日志解析器（`coding-agent/src/multilang-verifier.mjs`）

- 支持 `pytest`、`maven-surefire`、`node --test`（TAP / spec）与 `frontend`（Vite / Rollup / TypeScript）四类工程日志的纯字符串确定性解析，绝不执行 shell 命令。
- 自动提取通过/失败/错误/跳过计数、精准失败目标、文件行列号、错误分类（`assertion` / `execution` / `compile`）以及安全的 argv 最小重跑参数。
- 严格 fail-closed：遇到截断标记、非零退出码、缺失汇总行或矛盾计数时统一返回 `UNKNOWN`，绝不伪装 `PASSED`。
- `detectProjectEcosystems(workspace)` 仅基于受限路径元数据识别多生态项目，不读取文件内容或穿越符号链接。
- 输出对象 `UnifiedVerificationParse` 直接兼容 `patch-verifier.mjs` 的 `scorePatchCandidate` 评分契约。

## 二、Coding `knowledge_search` Hybrid RAG 与团队受控只读策略

- 在 `KnowledgeService` 与 `CodingService` 中支持 `retrievalMode`（`hybrid_rrf` 与 `bm25_fallback`）：Embedding / Dense 可用时走 `HybridRetrievalEngine`（BM25 + Dense RRF + 重排）；不可用时诚实降级至本地 BM25 并显式返回 `retrievalMode="bm25_fallback"`、`rerankApplied` 与 `latencyMs`。
- 保持 Java 认证 `ownerId` 绑定，仅返回公共资料与当前登录账号资料，严禁跨账号读取。
- 团队子任务默认仍禁止访问 `knowledge_search`，仅在显式开启只读授权（`teamReadOnlyAllowed`）时允许只读查询，不授予文件写入、命令或外部调用权限。
- 每次检索向 `AgentEventBus` 发布脱敏 `CODING_KNOWLEDGE_SEARCH` 运行事件（仅含模式、命中数、降级标记与耗时，不含查询或文档原文）。

## 三、边界与验证口径

- 所有单测均在离线夹具与本地回环环境中执行，零外部付费 API 调用、零新增外部依赖、未触发部署或提交。
- 日志解析覆盖四类主流格式，但不替代真实沙箱执行本身；Hybrid 检索的语义排序质量仍取决于实际部署的 Embedding/重排服务。
