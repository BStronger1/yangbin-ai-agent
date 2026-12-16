# Wave 11 · MEMORY-CONSOLIDATE-001

本轮是 v0.8.0 连续优化中的本地增量，基于含 Wave 1–10 的工作树；没有提交、推送、部署、外网请求、付费模型调用或新增依赖。最终测试数量与原始证据见 `target/wave11-memory-consolidate-001.json`。只修改本 worktree，不同步根目录交接、协作状态页、冻结实验或简历。

2026-12-06 本轮验证结果：

| 验证 | 结果 |
|---|---|
| JDK 22 离线 Maven，13 类 | 87/87，0 失败、0 错误、0 跳过 |
| 16 道两跳题，1-Hop → 2-Hop | Recall@3：0/16 → 16/16；MRR@3：0 → 0.3333 |
| 旧事实抑制控制 | 两个检索入口均 4/4 |
| 前端构建 | Node 24.22.3，构建成功 |
| 真实 Chrome 图谱整理 / 原记忆 / 候选审批 | 81/81 + 31/31 + 20/20，共 132 项 |
| 图谱双视口 | 1440/390px 零横向溢出、零页面异常、零非预期 console error；保留两条刻意 409 的原生浏览器诊断 |
| 既有文件保留审计 | 817 个已记录文件中仅授权 memory API 文件变化，无其他变化或删除；编辑目标及三个初始 Git 引号路径不在该哈希覆盖范围内 |

既有 120 题 RAG-HMMEM 合成基准此次重跑仍为 Full tier Recall@5=1.0000、MRR@5=0.8750、旧事实抑制=1.0000；它与本轮 16 题配对消融分开记账。首轮新增测试 19/19 后，安全审查补齐事实时钟、否定/数值和跨类型边界；最终 87 项计数只取最后联合回归，不累加重复执行。

## 图检索与只读诊断

`HmmemLiteGraph.rank` 保留直接词法锚点及 0.35 的一跳传播，增加 0.12 的两跳最大证据传播。两条边必须均为实体、因果、时序关系或权重至少 0.80 的语义关系；时序边按旧到新方向遍历。每条路径最多三个不同节点，不把扩散后的得分再次递归传播。被替代事实不作传播源、中继或目标；旧词命中仅终止性地转移相关性到当前事实，不扩散到其他分支。

搜索结果增量提供 `hopDepth`、`viaNodeId`、`evidencePath`，路径按源→中继→目标排列；直接命中优先标为 0，无直接命中时一跳优先标为 1，否则为 2。`rankOneHop(query, items)` 使用相同的锚点、图和安全规则，仅关闭二跳，便于配对消融。旧方法签名及 record 构造器保留。

`detectConsolidations` 仅检查 ACTIVE 记忆，不写存储。候选按稳定顺序输出，ID 为原因、双方 ID 和版本的 SHA-256；提供中文原因、实体、双方 ID 与版本。三类候选是：

- `SUPERSEDED_OBSOLETE`：同类型同族或明确更新关系下，事实时间更早的旧条目仍为 ACTIVE。
- `DUPLICATE_REDUNDANT`：同类型、同主题且正文词法集合重叠达到 0.80；冲突信号优先人工审阅。
- `CONFLICTING_ACTIVE`：同主题存在互斥、否定或数值差异且没有明确替代关系。两条 ID 只表示需要核对的双方，不表示系统已判断谁正确。

不同记录的版本号不是全局时钟。相同或不可解析时间不能决定事实先后。新增可选 `factUpdatedAt` 兼容原 schema 1：旧记录回退到 `updatedAt/createdAt`；归档或仅切换状态保留事实时间，正文、名称、类型或人工确认纠正改变事实时才推进。这样恢复旧条目不会因归档时间较新而压制当前事实。`supersededBy` 是历史归并审计信息，用户后续实质编辑可以形成新的事实；检索根据当前事实时间判定。

规则是确定性整理建议，不是通用语义矛盾判定器，仍可能漏掉隐含冲突或产生待审提示。不会自动选择冲突真值，也不会自动执行归并。

## 显式归并与权限

两个前缀都支持 `/memory/graph` 和 `/memory/consolidate`：`/ai/coding/projects/{projectId}`、`/ai/projects/{projectId}`。

GET 图谱保留 `nodes/edges/nodeCount/edgeCount`，新增 `consolidations`、四类 `relationCounts`、`healthSummary`。健康摘要包含 ACTIVE 节点数、过期节点数、冲突候选对数和冗余候选对数。图节点不暴露记忆正文、退休哈希或已忘记数据。

POST 接受 `{ keepId, archiveId, archiveVersion, reasonType }`，可选 `keepVersion`；当前前端同时提交双方版本。服务端依次检查登录身份、项目与条目归属、版本、双方 ACTIVE 状态和当前重新计算的候选。未登录 401，跨账号/项目或条目不存在 404，版本或状态变化 409；不能通过伪造原因把冲突候选归档。即使未配置本地代理令牌，新归并接口也不能继承开发模式的匿名 admin；编码及 matrix 路径同样受保护。

归并仅将指定旧条目设为 ARCHIVED，版本加一并原子保存，保留正文和来源，记录 `supersededBy`、归并原因、操作时间和保留条目版本。原有遗忘入口仍按其既有语义清除正文。实际 `TaskTraceStore` 仅记录 memory span、成功状态、耗时及计数，不包含记忆正文、名称、条目 ID 或项目 ID。归档已经持久化而 trace 写入失败时，仍返回成功归档及 `traceRecorded=false`，避免客户端重放已完成的变更。

## 前端与验收口径

项目记忆抽屉新增「图谱与整理」，按需加载图谱，展示节点/边数、关系分布、健康摘要与待整理卡片。过期/冗余需再次明确确认；缺版本或潜在冲突只显示人工核对提示。409 后刷新、清除旧确认且不自动重试。旧图谱响应和无跳数字段的搜索响应仍能展示。实体、原因和名称使用 Vue 文本插值；确认区域自动滚入视口。

浏览器验收使用已安装的真实 Chrome，所有请求由本地 fixture 拦截；这是前端契约回归，不是浏览器连接真实后端的端到端质量评测。真实后端行为分别通过 Spring MVC+认证过滤器、真实文件存储、Trace 故障注入、独立 JVM 恢复及既有回环 HTTP 套件验证。1440/390px 检查布局与截图、XSS、确认取消、409、旧响应和账号隔离。Chrome 对两个刻意返回的 HTTP 409 各产生一条原生资源错误；报告单独保留这两条，不把它们隐去后声称原始 console 绝对为零。应用页面错误和非预期 console error 为零。

配对消融固定为 16 道合成二跳机制题，每题 6 条记忆，另有 4 道旧事实控制题；答案和得分函数只参与测试评分，不进入检索算法。逐题语料、答案、排名及证据路径保存于 `target/wave11-hmmem-paired-ablation.json`。该受控集合刻意要求第二跳，不能推广为线上检索准确率。旧 RAG-HMMEM 基准另行回归，不修改冻结实验数据。

复验命令（在 worktree 根目录，先将指定 JDK 22 和 Node 24 加入当前进程 PATH）：

```powershell
mvn.cmd -gs target/wave1-maven-global-settings.xml -s '<workspace>/tmp/yangbin-maven-settings.xml' -o '-Dtest=Memory*Test,Hmmem*Test,HybridRetrieval*Test,PersistentMemoryTest,RagHmmemBenchmarkTest,TaskTraceStoreTest,InternalApiTokenFilterUnitTest' test
```

前端目录执行 `npm.cmd run build`，随后运行 `tests/memory-graph-consolidate.browser.mjs`、`tests/memory.browser.mjs`、`tests/memory-candidates.browser.mjs`。设置 `CHROME_EXECUTABLE_PATH` 指向现有 Chrome，`EVIDENCE_DIR` 分别指向本 worktree 的 `target/wave11-frontend-*`。
