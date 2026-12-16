# Wave 2：表格引用归属、发送前 PII 保护与在途费用预扣

任务 `CITATION-PII-001`，基于 `bd470996` 及保留的 Wave 1 未提交改动。全部为指定 worktree 内的本地实现；未提交、推送、SSH、部署或调用外网模型。最终命令、逐套件计数、文件哈希与已知限制见 `target/wave2-citation-pii-001.json`。

## 引用核验

`CitationVerifier` 保留词项重叠和扁平数字核验，新增标准 Markdown pipe table 的行名、列名、单元格及数字解析。支持多表、NFKC、表头单位、转义管道和重复分隔行。只使用句子实际引用的资料，识别可确定的行名，并按局部子句绑定数字和列名。数字存在于资料却不属于所指行/列时，写入 `misboundTableClaims` 并将 `supported` 置为 false。旧 EvidenceChunk、EvidenceSpan 六/七参及 Report 构造器保持兼容。

配对基准区分正确单行、多行对比、跨行、跨列、单位与非表兼容。F1 是固定离线夹具上的归属检测指标，不是真实模型问答准确率。此规则不替代 NLI，不做任意同义词、跨句指代、表中未声明单位换算或复杂自然语言推理；并列标签/列表无法确定对应关系时保守弃权，原词项/数字检查仍然执行。

## 发送前 PII 门禁

配置 `app.security.pii-guard.outbound-enabled=true` 后启用，默认 `false` 保持旧行为。`app.security.pii-guard.mode` 支持：

| 模式 | 发送行为 |
|---|---|
| off | 放行 |
| audit | 命中时放行，记录脱敏审计摘要 |
| redact | 将命中范围合并后替换为 `[REDACTED]` 再发送 |
| block | 命中即抛 `BlockedException`，本次发送不调用上游模型 |

覆盖既有密钥规则、手机号、校验通过的身份证/银行卡和邮箱。手工 scan API 保留 24,000 字符限制；assembled outbound 文本完整扫描，不截断后放行。发送门禁覆盖消息文本、历史、system 与工具消息中的文本；二进制图片不在本次文本 PII 扫描范围内。audit 按模式允许原文发给模型，不应视为自动脱敏。护栏自身不记录原文，Trace/徽章只携带固定 action、类别及计数。

Chat/Work 的 Turn 附带 `piiGuardSummary`，UI 在回复区与 Governance 的 `pii_guard` Span 中显示徽章；旧记录缺字段保持兼容。拦截时显示明确中文提示，并立即持久化仅含 `pii_guard` 的治理记录，不虚构模型调用或用量。Manus 摘要贯穿 Turn 保存、完成、服务重启及 SSE 历史回放。离线测试用捕获提示词的模型桩及计数器验证实际发送内容和首次发送阻断的 0 上游调用。

Manus emitter 在实际响应头指定 UTF-8，确保正常回复、阻断提示与历史回放中的中文不依赖默认字符串转换器编码。保留断线、取消及回放生命周期；已有脱敏审计记录不会被新建的空模型记录替代。

## USD 在途预扣

`ModelGovernance` 使用同一同步锁和账号边界，在 `reserve()` 中检查当日已知估算费用 + 同账号在途预扣 + 当前请求保守预扣。已知定价沿用冻结价格，以 `reservedTokens / 1_000_000 * outputPricePer1M` 估计；未知模型预扣 0，不虚构价格，也不表示该模型免费。

账本写入成功后才与 active/owners 同步发布预扣；结算写入失败时保留预扣及 pending，恢复落盘后才切换为已结算估值。`inFlightUsdReserved()` 只返回当前账号数值。Summary/Event 的字段、JSON 形状和旧构造器不变。日费用上限默认 0；关闭上限时仍维护在途预扣，以便启用上限时覆盖已在执行的请求。

保证范围是单服务实例、已知定价模型的在途并发准入。预扣不会约束上游超报的实际用量；缺少 usage、崩溃重启后遗留 UNKNOWN 调用及多实例共享账本仍沿用既有未知费用边界，不声称精确账单硬上限。全局 pending 落盘失败继续按原行为阻断新准入，避免未持久结算被忽略。

## 本地验证

Java 使用 JDK 22、用户指定离线 Maven settings 和 worktree 内临时目录，Coding SDK 使用已安装 Node 24；`target/run-wave2-java.ps1` 保存复现命令。前端执行 `npm.cmd run build`，Chrome 测试 `tests/pii-guard-badge.browser.mjs` 仅访问本机 mock，覆盖 1440px/390px，产物在 `target/wave2-pii-browser/`。本轮没有修改冻结数据、权重或历史报告。

多模态 Python Sidecar 集成测试使用 `target/wave2-sidecar/sandbox` 中 27 个只读来源的副本，`mm002.output.dir` 将导出隔离至 `target/wave2-sidecar/output`。输入、冻结原件和旧 MM002 收据均有 SHA 校验；仍是可访问性元数据的合成夹具，不代表通用视觉 OCR。旧 Manus Spring 烟测已替换为内存模型桩。首次完整回归发现中文 SSE 编码和 Sidecar 缺参数，修复过程与中断/失败运行日志一并保留在最终收据中。

2026-12-04 最终结果：Java 主回归 324 通过，0 失败/错误/跳过；PII 与流式生命周期专项 35 通过（26 项与主回归重叠）。表格归属基准 39 对：TP=39、FP=0、FN=0、TN=39，Precision/Recall/F1 均为 1.000；另含 4 对非表兼容用例。前端构建 exit 0；真实 Chrome 52 项通过，1440px/390px 无溢出、无 console/page error、无外部请求，8 张截图已目视检查。并发预扣测试 24 请求准入 4、拒绝 20，峰值 0.48 USD / 上限 0.50 USD，结算释放后再次准入通过。
