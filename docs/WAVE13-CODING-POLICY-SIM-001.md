# Wave 13：Coding 项目策略与离线路由预演

本轮目标为 `v0.8.0 / CODING-POLICY-SIM-001`。代码基于当前 worktree 的 Wave 1–12 增量继续开发；没有部署、提交、推送、外网请求、付费模型调用或新增依赖。最终运行结果、文件指纹和命令见 `target/wave13-coding-policy-sim-001.json`。

## 项目安全策略

项目维护者可在实际项目根目录手动创建 `.yangbin-policy.json`：

```json
{
  "protectedPaths": ["deploy/**", "migrations/**", "*.lock"],
  "maxFilesModifiedPerTurn": 10,
  "maxBytesWrittenPerTurn": 131072,
  "disallowExternalMcp": true,
  "requireApprovalForPaths": ["src/security/**"]
}
```

- 文件可选，缺失时采用空收紧策略。上限为 **32 KiB UTF-8**；非法 JSON、重复键、未知字段、非法类型/范围、链接或无法安全读取时拒绝写操作。只读工具继续可用。
- 两个路径数组各最多 64 项。支持项目相对路径、目录前缀以及 `*`、`?`、`**` 简单 glob；`*.lock` 匹配根目录，`**/*.lock` 覆盖任意层级。为兼容本机目录与服务端的大小写差异，匹配忽略大小写。路径边界和系统保护目录限制继续生效。
- `write / edit / delete / git_rollback` 统一受保护；本轮没有新增 `delete` 执行能力。根策略文件不能被 Agent 自己修改。`allow` 不能绕过保护路径和单轮预算；审批路径会强制请求人工确认。
- 文件数按单轮触达的不同路径计数；字节数累计实际完整写入内容的 UTF-8 字节数，包括重复修改和 Git 回滚。并发未结算预留参与预算；确定无副作用时释放，已提交或结果不确定时保守保留。每个用户 turn 创建独立 runtime。
- Git 回滚读取已验证的索引 blob，按实际内容预检，再原子替换；不执行 checkout filter，不因索引随后变化而扩大写入量。
- 策略不能启用宿主机命令、越界路径、外部 MCP 服务或工具。`disallowExternalMcp` 只会额外禁用外部能力，不授予白名单或 Work 转交权限。

安全拒绝通过固定中文文案及 `POLICY_*` 码记录；回执为 `NO_EFFECT / VALIDATING`。前端只显示受控文案，不渲染策略正文、原始路径或未知服务端错误内容。主要违规码包括 `POLICY_PROTECTED_PATH`、`POLICY_SELF_MODIFICATION_BLOCKED`、`POLICY_TURN_FILE_LIMIT`、`POLICY_TURN_BYTE_LIMIT` 和 `POLICY_MCP_DISABLED`。

### 本机目录与桌面候选

本机策略来自用户实际授权的目录，不能用服务端会话标识目录代替。只读 `policy_snapshot` 传送有界 Base64 原始内容；只读 `policy_prepare` 返回实际写入字节数与当前内容 SHA-256。正式写入携带 `policyBeforeHash`，版本不一致即停止。桌面隔离候选按当前候选内容预检，原目录仍不受候选生成影响。

这两项内部桥接操作保留账号、客户端、任务和单次领取绑定；不生成候选写入回执或持久化策略正文。旧本机执行器若不支持策略读取/预检，会安全拒绝写入，不能把不支持当作策略缺失。浏览器使用用户授予的 File System Access 目录边界；桌面进一步通过原生 `lstat`/路径解析拒绝符号链接和硬链接。

## 路由成本与 SLA 离线预演

`POST /api/ai/governance/router/simulate` 严格使用当前认证身份。未登录返回 401；未知字段、伪造 owner、任何查询参数、重复 JSON 字段、越界值和类型强制转换均返回 400。请求示例：

```json
{
  "budgetMode": "balanced",
  "confidenceThreshold": 0.7,
  "includeMultimodal": false,
  "windowDays": 7
}
```

`budgetMode` 支持 `economy / balanced / quality`；置信度可省略，默认 0.7、范围 0–1；`includeMultimodal` 必须是布尔值；窗口可省略，默认 7 天、范围 1–30 天。

四种方案为 `always_pro`、`always_flash`、`current_observed` 和 `simulated_policy`。计算不会调用路由器或上游模型，也不会修改线上路由配置。账本使用独立只读快照，不能调用可能结算 pending 或恢复 RUNNING 记录的可变查询入口。

### 可复核口径

- 输入是本账号最近最多 200 条留存 trace，加当前 UTC 日最近最多 100 条账本记录，按 trace ID 去重、优先 trace，再按开始时间窗口过滤。不是完整时间窗口的供应商账单。返回 `source` 明确范围和计算方法。
- `knownUsageCount / unknownUsageCount` 与已知/未知价格分别计数。缺少任一用量不推算为零；任一样本费用未知时全量 `estimatedUsd=null`，`estimatedKnownUsd` 只展示可计价子集。真实已知零 Token 与未知用量区分处理。
- 参考价格复用 `ModelGovernance.estimateCostUsd` 的冻结表。两固定基准把已知输入/输出 Token 重计为 Pro/Flash；纳入多模态时仍是 Token 等价成本假设，不保证视觉能力、图像附加费或换模型后的 Token 数不变。GPU 等额外成本没有计入。
- 相对 Pro 节省比例只使用四方案共同可比的非多模态、非 abstain、已完成、已知用量且当前模型价格可识别的同一子集；无正基准或无可比样本时返回 `null`。
- 模拟策略使用确定性离线规则，不重放训练路由器。高质量、缺失置信度或低于阈值时保守选择 Pro；均衡选 Flash；省钱模式在已有 local/简单任务证据时选 local，否则 Flash。多模态保留实际模型对应的档位，不能把影子路由建议当作执行结果；abstain 保持不调用。提高阈值不会减少 Pro 或估算费用。
- 当前观测方案的 P50 来自本账号留存的正值终态实测时延；历史恢复记录中的未知零值不计入。反事实方案使用同账号、同窗口、同模型、同模态的成功样本经验 P50 映射，再取中位数；只合并明确等价的模型别名，任一目标缺少匹配时延池则总估计为 `null`，并报告可映射样本数。这是经验估算，不是因果模型或 SLA 承诺。
- 历史轨迹没有置信度时明确计入缺失数。后续路由 trace 仅额外保留 0–1 有限数值置信度，不保存私有文本或模型输出。

所有结果包含：**基于当前账号留存脱敏轨迹与冻结参考单价的离线预演，非供应商实时账单，不替代真实线上灰度**。

## 验证入口

使用指定 Node 24、JDK 22、离线 Maven和现有前端依赖。Node 新增 `coding-agent/test/policy-engine.test.mjs`，并回归 MCP、Skill、Patch Verifier；桌面策略桥接还覆盖真实 LocalToolRuntime → NativeDirectory、UTF-8 字节数、版本竞争和候选隔离。Java 新增 `RouterSimulatorTest`，并回归治理分析、账本、飞轮导出与本机桥接。

前端 `npm.cmd run build` 后，以安装的真实 Chrome 执行 `tests/policy-and-simulator.browser.mjs`，对 1440px/390px 的预算模式、阈值、窗口、多模态开关、费用/时延未知项、空态和 Coding 安全提示进行验证。浏览器 API 使用本地截获 fixture；真实计算、权限及执行边界由 Java/Node 测试验证，不将 fixture 结果称为线上验证。

本轮仅更新 worktree 内代码、测试、说明与 target 收据；遵照用户边界未更新 worktree 外记忆或 `docs/collaboration/` 状态页。请求模型配置为 Astra Ultra / priority；未由当前运行时独立暴露的实际配置记为 UNKNOWN。
