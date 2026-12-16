# Wave 3：在线反馈与路由进化飞轮

本轮是 v0.6.0 的本地离线工程交付。反馈表示用户偏好，不等同于任务成功标签；通过单测不表示生产模型准确率提高。所有产物先通过冻结 dev 门禁，代码不自动替换服务配置或发布模型。

## 账号隔离导出

`GET /api/ai/governance/flywheel/export` 返回 `schemaVersion: "flywheel-v1"`、`redacted: true`、`feedbackEntries`、`failedTraces`、`flywheelStats`、导出时间和 `fingerprintSha256`。账号来自经过认证的 `UserContext`；指定 `owner`、`ownerId`、`userId` 的请求返回 403，未认证请求返回 401。导出带 `Cache-Control: no-store`。

反馈只含重新哈希的请求/轨迹 ID、时间、意图、原档位、请求档位与预算枚举。轨迹只含 ID、状态、意图、档位、步骤计数，不导出 owner、原文、提示词、模型回复、工具参数、provider/model、span metadata 或密钥。哈希使用账号域隔离，不能用不同账号相同 request ID 拼接轨迹。

`GET /api/ai/governance/flywheel/stats` 提供只读统计；现有 `/api/ai/governance` 及新增 `/summary` 别名保持旧字段，并附加 `flywheelStats`。飞轮日志损坏时旧统计仍可读取，附加值置为 `null`；直接导出/统计端点返回统一 503，不泄漏部分包或异常内容。升档率分母为对应意图/原档位下保留的去重反馈，非全量路由请求。反馈日志最多 500 条、轨迹最多 200 条；页面展示保留窗口内累计数和主要路径，不宣称终身累计或真实成功率。

完整性指纹为整个导出对象去除 `fingerprintSha256` 后，递归按键排序、ASCII、无空格 JSON 的 SHA-256。浏览器校验基本格式后下载后端原始 JSON 文本，保留 `1.0` 等数值序列化形式，避免破坏跨语言指纹。

## 离线候选与门禁

脚本在 `experiments/minimind-router/feedback_flywheel.py`，只依赖 Python 标准库和现有标准库路由模块。JSONL 每行是一个完整 `flywheel-v1` 包。摄取采用逐层白名单、类型/枚举/数值边界校验和指纹验证；拒绝未知字段、重复 JSON 键、原始标识、非有限数等不合规数据。去重键为 `(requestId, traceId, originalTier, requestedTier, intent)`，降级、自循环、跨模态、未知意图与绕过 abstain 的反馈不进入更新样本。

文本产物是按反馈偏好加权的 GRPO-Exact 候选奖励调整与 EU-Decode 温度/拉格朗日候选，不执行 64M 语言模型训练。请求/轨迹关联形成连通分组；同组不能跨训练与留出集合。训练权重及门禁热点只由 train 反馈计数形成，dev/test 反馈仅作清单保留，不能影响训练或选优。要训练语言模型，仍需由可信训练源按分组 ID 关联原训练样本；飞轮包不包含提示词。

多模态更新使用与 `multimodal_router.py` 一致的数值特征顺序、加权 softmax 梯度和锚定基线的 L2 正则；意图头与 abstain 权重行保持不变。现有产品日志不含这些特征，因此普通导出会生成 `pending_trusted_features` 样本；可通过独立 `--trusted-train` 提供可信的训练特征，不能按目标标签编造特征。梯度 API 拒绝 dev/test；发生权重更新时要求冻结多模态 dev 具备特征覆盖。特征回放使用真实两个分类头，不使用安全标签强制修正预测；因此门禁能够实际发现安全遗忘。候选每预算档位的参考成本节省率由 dev 路由结果重新计算。

冻结 dev 输入契约为 `flywheel-dev-v1`，包含 `split: "dev"`、结构化 `rows` 及已有的 `baselineCalibration` / `baselineMultimodalCalibration`。每行提供哈希 ID、split、modality、intent、targetTier、rawTier、按档位归一化的 candidateProbs，支持 groupId、budgetMode、ocrAvailable 和多模态 featureVector。所有配置和冻结输入只读，test 不参与梯度或调参。

门禁必须同时满足：安全 abstain 拦截零退化（逐例检查，不能用另一条修复抵消新放行）、dev 总体档位准确率下降不超过默认 0.00 pp、分类概率 ECE 增量不超过 0.01、独立 dev 上匹配反馈热点的目标档位召回改善大于 0。缺安全或热点回归覆盖时拒绝晋级。只有全通过才给 `PROMOTE_CANDIDATE`；否则 `REJECT_KEEP_BASELINE`，逐个候选保留拒绝原因。

PowerShell 例子（路径为占位示例，需替换为实际脱敏导出和 dev 合同文件）：

```powershell
$env:PYTHONDONTWRITEBYTECODE = '1'
python "<workspace>/experiments/minimind-router/feedback_flywheel.py" --bundle target/feedback-export.json --baseline-dev target/frozen-dev.json --output-dir target/flywheel-run-new
```

输出包括 `cleaned_feedback.json`、`retrain_candidates.json`、`gate_decision.json` 及对应的 `calibration_candidate.json` / `multimodal_calibration_candidate.json`。输出目录必须在冻结实验树之外，拒绝覆盖已有收据；门禁结果包含冻结 dev 的 SHA-256。即使拒绝晋级，仍保留候选供审核，不能将文件存在误当作允许上线。

本轮实际命令、通过计数、完整负例、输入保护与截图路径统一记录在 `target/wave3-flywheel-001.json`。外网、付费模型、SSH、GPU、部署、git commit/push 均不在本轮执行范围。
