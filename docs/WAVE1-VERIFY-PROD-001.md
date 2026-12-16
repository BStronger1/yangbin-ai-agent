# Wave 1：补丁候选评分与账号知识库检索

本地实施任务 `VERIFY-PROD-001`，基线 `bd470996`。完整修改清单、实际命令、测试计数、负例和环境修复保存在 `target/wave1-verify-prod-001.json`。本轮没有提交、推送、SSH、部署或外部模型调用。

## 候选评分

Node `patch-verifier.mjs` 与 Java `PatchVerifierScore` 使用相同的 `exec-verifier-v1` 契约：`verifierVersion / score / tier / recommended / signals / warnings / features`。规则只读取执行证据、Unified Diff 和候选组内共识，不读取模型名称、实验 arm、模型自报分数或隐藏正确答案。它借鉴 VERIFIER-001 的特征设计，不加载实验权重，不复用历史 SWE-bench 成功率，也不把分数解释为正确概率。

新增轮次结束时，Java 将原始执行证据与该轮独立的差异快照保存在账号隔离的 runtime/turns 目录，将 `verifierScore` 保存到轮次；有可审查非空快照才设置 `candidateId`。普通服务端项目、Work 隔离候选与已确认的本机候选均可评估。本机候选链不连续、取消时执行器尚在收尾或快照不可用时保守拒绝推荐。单份评分输入超过 2,000,000 字符时拒绝推荐，不把截断补丁当作完整候选。

评分沿用现有文本快照范围：单文件不超过 256 KiB、总计不超过 8 MiB/1000 文件；二进制、符号链接和超限文件不进入文本 diff。评分不覆盖这些被排除资产。新增/删除计数来自实际编码的 Unified Diff；系统生成的单 hunk 差异不保证是最小编辑脚本。

`POST /api/ai/coding/projects/{projectId}/candidates/compare` 接收可选 JSON `{ "candidateIds": ["轮次UUID"] }`，最多 20 个不同候选；空列表自动收集项目最近 20 个有效封存候选。只读比较跨会话候选，返回按得分排序的脱敏候选摘要、信号及 `recommendedCandidateId`（没有可推荐项时为 `null`），不返回代码正文、提示词或账号 ID。不存在、跨账号或跨项目候选返回 404；无效参数返回 400。只写脱敏比较 Trace，不应用补丁、不改工作区、不回写历史会话。

历史 JSON 缺失 `verifierScore` 与 `candidateId` 时仍为 `null`。比较历史候选只使用已经封存的 `candidate-changes.json`，不拿当前工作区冒充旧候选。显式读取旧候选快照时可补算并保存评分。普通旧轮次没有独立快照时不能可靠恢复历史补丁。

空补丁、测试失败、UNKNOWN 写入、视觉失败、异常或未完成的任务、需恢复核对的状态均限制推荐。视觉通过必须是最终修改之后的 after 检查；仅有 before 或检查后又写文件时标记证据过期。括号平衡是 **lexical heuristic**，对局部 diff、字符串和语言语法可能误判，不能替代编译器或测试。SHA-256 共识与文件集合 Jaccard 只表示候选相似，不表示正确。

## 只读 knowledge_search

参数为必填非空 `query`、可选 `topK`（1..10，默认 5）、可选 `modality`（`all|text|table|figure|ocr_page`，默认 `all`）。协议层限制 query 最多 1024 字符，并拒绝控制字符。普通 Coding、本机目录 Coding 和已获 READ 授权的 Work 转交均可使用；现有团队运行器的固定工具权限与宿主回调不在本轮扩展范围，团队任务尚未开放该工具。

Node 通过既有 stdin/stdout JSONL 发 `knowledge_search`，Java 回 `knowledge_search_result`，独立查询取消为 `knowledge_search_cancel`。Node 默认 10 秒，Java 默认 8 秒，最多 4 个并发查询，任务取消/进程结束会清理待决查询。宿主未提供能力、参数错误、超时、取消和检索不可用均有有界错误结果，不产生写入回执。

Java 回调捕获提交任务时的认证账号，并在回调线程重建 `UserContext`。模型/Node 的 owner 字段无法覆盖该身份。检索使用现有 `HybridRetrievalEngine` 的本地 BM25 索引及模态过滤，仅允许 public 和当前账号文档，并在返回前再次过滤 owner；此工具不启动外部 embedding 或远程重排。空库/未启用索引返回 `hits: []`。尚未进入本地索引的历史纯向量资料不会被这个离线路径召回。

每条结果仅保留 citation、documentId、title、modality、pageNo、score、excerpt；协议出口限制最多 10 条、每条 excerpt 最多 600 个 UTF-16 字符，安全截断且移除控制字符，不输出 owner 或内部路径。标题、引用及片段作为不可信资料呈现；Trace 仅记录状态、计数和耗时，不保存 query 或资料正文。

## 本地验证边界

Java 测试使用 JDK 22 与离线 Maven；机器原全局 Maven settings 格式损坏时，使用 worktree 内的最小 `-gs target/wave1-maven-global-settings.xml`，并保留用户指定 `-s <workspace>/tmp/yangbin-maven-settings.xml -o`。不修改全局配置。临时目录和编译缓存限定在 worktree/target。

默认 Node 20.20.2 用于纯评分/查询工具测试及前端构建。现有 Coding SDK 要求 Node >=22.19，完整 SDK/协议测试使用本机已安装 Node 24.22.3，没有下载依赖。Windows 不具备 Linux bwrap 的测试按原条件跳过并单列计数。

将测试临时目录约束在 worktree 内后，回归发现空工作区中的 Git 会向上发现父仓库。已收紧 `git_inspect`/`git_rollback`：禁止父目录仓库发现、清除可重定向 Git 环境、核对真实顶层目录等于已授权工作区，并测试外部 `core.worktree` 拒绝；不修改全局 Git 配置。

浏览器验收使用真实本机 Chrome、真实前端构建与本机模拟接口，覆盖 1440px/390px、历史轮次、候选比较、检索结果、空库/超时与防溢出；它不是线上服务或真实模型验收。评分热态延迟基准仅对应收据中给定小补丁与样本数，不能声称任意大小补丁或组排序的最坏延迟均小于一毫秒。
