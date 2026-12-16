# v1.0.0 · Iter 11 · Trace → Eval 在线 A/B 回放评测台

`EVAL-STUDIO-AB-001` · 2026-12-16（Asia/Singapore）· 本地工作树基线 `bd470996` 加已有未提交改动。

## 使用与契约

打开 Governance 底部的「在线 A/B 回放评测台」。默认折叠，不请求评测接口。展开后可冻结当前账号的 Trace，选择基线与候选，再启动离线评测；切换评测集或回放记录可复查已保存结果。结果区展示的是该次运行的配置，不随尚未提交的选择变化。**判定仅供复核，不修改线上策略。**

Spring 上下文 `/api`，控制器 `/ai/eval`。只使用受信任的 `UserContext.current()`，不接收查询参数；未登录或缺少代理凭据返回 401（本地也不回退到管理员），伪造 owner/userId 等查询参数返回 403。所有响应 `Cache-Control: no-store`。无效输入或空集 400；不存在或其他账号的 ID 404；评测失败/过载 503，超时 504。

| 方法与相对路径 | 请求与返回 |
| --- | --- |
| `POST /datasets/freeze` | 无请求体或 `{}` 取最近最多 200 条 SUCCEEDED/FAILED Trace；也可传下述 `samples`。返回 DatasetInfo。 |
| `GET /datasets`、`GET /datasets/{id}` | 最新优先的摘要列表；详情为 `{info,samples}`。 |
| `POST /runs/ab` | `{"datasetId":"…","baselineConfig":"STANDARD","candidateConfig":"ECONOMY"}`；返回 `{info,pairs}`，统计在 `info.report`。 |
| `GET /runs`、`GET /runs/{runId}` | 最新优先的 RunInfo 列表；详情含按冻结顺序排列的逐样本 `{baseline,candidate}`。 |

显式输入示例（单例用于检查接口，不能晋级）：

```json
{"samples":[{"succeeded":true,"recoverable":false,"citationRisk":false,"securityRisk":true,"ttftMs":120,"tokens":1200}]}
```

仅接受 1–200 个结构化样本。Trace 投影和显式样本共用封闭字段，不保留原始问题、回答、请求 ID、模型名、账号或自由文本。`redactionAudited` 表示经该结构白名单处理，不代表另一次模型或人工隐私审查。`datasetSha256` 为固定 Jackson 序列化的有序样本数组 UTF-8 SHA-256，不包含 UUID 或冻结时间；顺序与重复次数有意义。`schemaVersion=1`，时间为 Unix 毫秒。`AccountStorageRegistry` 为每个账号分别管理 `eval-sets`（64）与 `eval-runs`（128），WAL 外层 owner 在解码时复核，冻结集复算摘要。两个留存窗口独立，集淘汰后旧 run 仍可按 ID 查询，但不能重新执行原集。

## 回放口径与限制

- 默认 `CaseEvaluator` 是本地策略假设，不调用模型、供应商或网络。取任务成功状态、路由/检索错误可重试标志、RAG 验证失败代理信号、PII 检出/脱敏/拦截信号。安全命中指**模拟拦截**而非攻击次数。引用风险为代理字段，不重新验证原文。通过需成功或重试恢复、无违规、已拦截所有标记的安全风险。
- `STANDARD` 为基准；`ECONOMY` 模拟成本与首字延迟乘 0.75，其他条件不变；`CASCADE` 假定符合条件的失败经一次重试恢复、成本与延迟翻倍；`STRICT` 假定消除引用违规；`AUDIT_ONLY` 记录但不拦截。估算以每百万已记录 Token 1 美元为参考，缺失量不计，单例截到 20 亿；TTFT 缺失用任务耗时代替，投影上限 24 小时。不得把假设的节省当成实测收益。需换规则时注入确定性、响应中断的 CaseEvaluator。
- 共用 4 个线程，队列上限 16，按 4 例分批，每批共用 2 秒截止时间，评测循环总上限 10 秒；两臂在同一任务内执行。异常、超时或拒绝提交会取消当前批，不写部分 run。取消是协作式的，不强杀忽略中断的自定义实现。成功写入后仅发布 `EVAL_AB_COMPLETED`，metrics 限 runId、datasetSha256、verdict、mcnemarP、sampleCount。

## 统计门禁

1. 同一样本的两臂始终同抽。种子 `20261216`，有放回重采样 1000 次，每次抽 n 对；95% CI 取排序后第 25、975 项。通过率差为候选减基线（前端乘 100 显示百分点），成本变化为 `100 × (Σ候选 − Σ基线) / Σ基线`。基线总成本为零则相对变化不可定义；任一次重采样分母为零则不报告成本 CI，不据此晋级。P95 使用最近秩。
2. `b` 为仅基线通过，`c` 为仅候选通过；双侧精确 McNemar 为 `min(1, 2 × Σ C(b+c,k) / 2^(b+c))`，`k=0..min(b,c)`，整数递推，`b+c=0` 返回 1。`(6,0)` 返回 `0.03125`。
3. 任一样本新增引用违规或少拦截风险即拒绝，不能跨样本抵消；`p<0.05` 且通过率差 CI 上界小于 0 也拒绝。无否决且 n≥10 时，`p<0.05` 且通过率差 CI 下界大于 0，或逐例通过状态完全一致且成本 CI 上界小于 0 / 安全命中更多 / 引用违规更少，方可晋级。其余为证据不足。未显著不等于等效；小样本仍执行否决。

## 复现

按顺序运行指定离线 Maven 测试、前端 `npm run build`、`node tests/eval-studio.browser.mjs`（设置本机 Chrome 路径与 NODE_PATH），最后在根目录运行 `python tools/yangbin_doctor.py --json`。将 `$settings` 指向本地离线 Maven 用户设置文件后执行：

```powershell
mvn -o -s "$settings" -gs target/wave1-maven-global-settings.xml '-Dtest=EvalStudioServiceTest,TaskTraceStoreTest,GovernanceAnalyticsAndQueryTest' test
```

Chrome 使用生产构建及 Java 测试经 TaskTraceStore、WAL、MockMvc 生成的 24 条合成 Trace 夹具 `target/v100-iter11-fixture.json`，拦截全部页面请求。不是启动整套 Spring 服务的直连测试，不证明线上健康。首轮浏览器检查发现配置选择器缺少明确的无障碍名称，修复后又发现脚本将所有状态的 p 值误写为 1；已按六条退步配对校正拒绝分支断言，未放宽门禁。
## 本轮证据（2026-12-16）

- Maven 离线定向 42/42 通过：`EvalStudioServiceTest` 23、`TaskTraceStoreTest` 6、`GovernanceAnalyticsAndQueryTest` 13，无跳过。`target/v100-iter11-maven.log`、`target/surefire-reports/`。
- 前端生产构建通过，`target/v100-iter11-build.log`。真实 Chrome 158.0.8127.108 在 1440 与 390 px 各完成一次冻结、三态回放与历史切换。6 个状态截图均无横向溢出；页面异常、控制台错误、页面外部请求、契约错误均为 0。报告与 PNG：`target/v100-iter11-browser/`。
- 24 例离线夹具：标准 → 经济通过状态逐例相同，估算成本 −25%，PROMOTE；标准 → 仅审计少拦截 6 例，p=0.03125，REJECT_REGRESSION；标准 → 标准无改善，INCONCLUSIVE。这是规则与 UI 回归，不是模型效果实验。
- Doctor 初次 13/14，公开文档中的本机绝对路径触发检查，改为本地变量。复验详情见 `target/v100-iter11-doctor.json`，总收据 `target/v100-iter11-eval-studio.json`。未改依赖、提交、推送或部署。
