# v1.0.0 Iter 01 · 执行级级联（CASCADE-ROUTER-001）

2026-12-16，本地工作树，基于 Round 0 Runtime Core v2。**默认关闭**。`SmartRouterService` 仍负责选档，只增加可选的 `status().cascade`；本轮不改写线上调用链，也不重放已经产生副作用的工具调用。

## 调用与预算

执行方在输出尚未提交时调用 `SpeculativeCascadeService.execute(request, tierExecutor, escalationBudgetAdmit)`。执行器只生成候选答案，负责校验档位可用性、权限和模型调用计费。调用方必须先应用原有路由、影子及用户策略，只有可安全重试的请求才设 `cascadeAllowed=true`。

| `app.router` 配置 | 默认值 | 作用 |
| --- | ---: | --- |
| `cascade-enabled` | `false` | 关闭或请求禁用时，原样执行初始档一次，不评审、不申请升档预算 |
| `cascade-min-faithfulness` | `0.70` | 有引用句时的最低支持比例 |
| `cascade-confidence-review-floor` | `0.65` | 没有受支持引用句时的置信度下限 |
| `cascade-max-escalations` | `1` | 强制限制为 0 或 1；0 只评审、不升档 |

1. 生成草稿 → 门禁。通过就返回；初次调用异常向调用方传播，因为没有草稿可回退。
2. 未通过 → 检查次数和档位。文本 `local → flash → pro`，多模态 `mm_ocr_text → mm_local_vlm → mm_cloud_vlm`。默认直达同链最强档，`EscalationTarget.NEXT` 只走下一档。最高档或未知档不重发。
3. 只有确实可升档才调用一次预算准入。拒绝、缺失或准入异常记 `budget_denied`，二次执行异常记 `escalation_failed`，均保留原草稿。没有循环或跨模态重试。
4. 用**相同证据、阈值和路由置信度**复核候选，不能仅因档位更高就认定有支撑。通过则采纳；未通过时只允许无硬错误、仅 `low_faithfulness` 且支持比例严格提高的候选替换。平分或变差保留草稿，标记 `escalationDidNotImprove()`。`cascaded` 表示发起过二次调用，`recovered` 表示采纳，不保证事实正确；应另看 `selectedVerdict().passed()`。

## 门禁与观测

- 空文、裸拒答、悬空引用、异常结尾或未闭合代码围栏：`empty_or_truncated`。短答案本身不算错误。要求 JSON 时用 Jackson 校验单个完整对象或数组，拒绝重复键、尾随内容和标量：`invalid_json`，不验证工具参数语义。
- 有证据时复用 `CitationVerifier`。非法引用、任一句不支持的数值或表格行列错绑优先报 `citation_tampering_or_misbind`，否则检查 `low_faithfulness`。无受支持句且路由置信度低时标 `low_confidence_unverified`。词项与表格规则不是事实裁判，不能发现所有未引用的错值。
- 按 `UserContext` 与合法 MDC 关联 ID 同步发布 `CASCADE_EVALUATED`，按需发布 `CASCADE_ESCALATED`、`CASCADE_RECOVERED` 或 `CASCADE_FALLBACK`。`cascade` Span 交给现有任务完成流程持久化；调用方应在同一 `requestId` 下完成 Trace。无认证账号不写事件或 Span，不回退到管理员。只留白名单原因、档位、计数、布尔值和耗时；不记录原文或异常消息。
- `stats()` 为进程快照，路由状态仅展示当前账号。`evaluatedCount` 按受评请求计，`triggeredCount` 按未通过的草稿计（含不可升档）；`keptDraftCount` 是触发后未采纳的数量。平均门禁耗时按两次实际评审次数计，不含执行器延迟。短样例计时见收据，不承诺任意长度证据或 JVM 冷启动均小于 2 ms。

## 四臂回放 · 2026-12-16

**离线合成确定性基准，非真实云端账单**。36 个独立来源组，每组各出一道表格数值、引用、JSON、普通问答和合理拒答题。先按组固定划分，再用 dev 12 组（60 题）在 9 个组合中优先最大化答对数、再最小化误升档数与成本。冻结 `0.50 / 0.55` 后才生成 test 24 组（120 题），每臂一次，未反调 Java 默认配置。两集来源组、题面和证据原文交集均为 0，题型模板共享。

| 策略 | 答对 / 120 | 篡改拦截 | 误升档 / 正确草稿 | 较始终 pro 净省 | 平均模拟延迟 |
| --- | ---: | ---: | ---: | ---: | ---: |
| always_pro | 104（86.67%） | 0/2 | 0/104 | 0% | 480.00 ms |
| always_cheap | 72（60.00%） | 0/10 | 0/72 | 90.00% | 80.00 ms |
| static_router | 75（62.50%） | 0/9 | 0/75 | 73.22% | 176.33 ms |
| speculative_cascade | 97（80.83%） | 7/9 | 10/75 | 39.75% | 336.67 ms |

各臂共享固定的模拟档位输出，只有评分器读取标准答案。Python 门禁仅模拟夹具语法，不执行 Java 或真实模型。预算均准入，合成成本与延迟计入路由、每次门禁及全部串行调用（含未采纳）。拦截要求检出且最终纠正，分母为各臂自身篡改初稿数。级联检出 9/9、拦截 7/9；表格答对 22/24，静态为 15/24。题级精确双侧 McNemar：仅级联正确 23，仅静态正确 1，p = 2.9802322387695312e-6；同组问题可能相关，不能外推为线上显著性或模型准确率。

40 次升档中，7 次强档仍答错，10 次原稿正确却多付成本（FRR 13.33%，两类可重叠）。`g33-table_numeric` 两档均错；`g30-refusal` 两档都正确却多花 1002 模拟单位；`g18-refusal` 从合理拒答退化为编造姓名。级联比静态多答对 22 题，但比始终 pro 少答对 7 题，也比静态更贵、更慢。

复现：`python -B -m unittest -v tools/test_benchmark_cascade_router.py`（dev 与占位数据）；`python tools/benchmark_cascade_router.py --out target/v100-iter01-cascade-benchmark.json`。完整负例见报告 `negative_examples`，验证收据为 `target/v100-iter01-cascade-router.json`。
