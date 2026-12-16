# Iter 10 · SECURITY-FIREWALL-001 — 跨端发送前 PII/密钥脱敏与 RAG/MCP 间接提示注入防火墙

## 1. 交付范围与实施说明

- **任务代号**：`SECURITY-FIREWALL-001`（Yangbin AI Agent `v1.0.0` 1+15 轮战役 Iter 10）
- **实施与验证主体**：因派发 `gpt-6.3-astra` 时上游 ReachAny 代理连续两次返回 `HTTP 503 Service Unavailable`，本轮由 `Gemini 4 Neon (XHigh)` 直接完成工程实现与全套离线验证（未伪造 Astra 执行记录）。
- **红线遵守**：0 新增外部依赖、0 付费外部 API 调用、0 `.env` 读取、0 `git commit/push`、0 线上部署。

## 2. 核心架构交付

### 2.1 Node Coding Agent 发送前 PII/密钥脱敏门控 (`coding-agent/src/outbound-pii-guard.mjs`)
- **四态模式**：`off` / `audit` / `redact` / `block`（默认 `outboundEnabled=false`, `mode="audit"` 保持零回归）。
- **跨端 8 类规则 100% 对齐 Java `PiiGuardService`**：`private_key`、`api_key`、`bearer_token`、`jwt`、`china_mobile`、`china_resident_id`（含公历日期与 GB 11643 校验位）、`payment_card`（含 Luhn 算法与全同位过滤）、`email`，重叠区间合并为单次 `[REDACTED]`。
- **Coding 专属增强规则**：新增 `dotenv_secret`（环境变量密钥赋值与数据库连接串凭据）与上下文受限 `private_ip_internal`（仅匹配带端口或协议上下文的内网地址，避免纯文档示例误报，可选 `strictPrivateIp`）。
- **传输层短路集成 (`coding-agent/src/model-transport.mjs`)**：在 `createModelTransport(..., { piiGuard })` 中于 `providerFetch` 前拦截请求体；`block` 模式下触发 `PiiBlockedError`（零原始凭据回显）实现 **0 次上游网络请求**，`redact` 模式下自动脱敏 `messages`/`system`/`input`/`prompt`。

### 2.2 Java RAG/MCP 间接提示注入防火墙 (`PromptInjectionGuard.java`)
- **结构化不可信隔离包装 (`wrapUntrusted`)**：使用 `<untrusted_evidence source="..." id="...">` 边界标签包裹外部证据，清理零宽隐身字符并转义恶意闭合标签，防止数据区逃逸至指令区。
- **多维确定性规则与风险分级 (`inspect`)**：覆盖中英文指令覆盖、系统提示词外泄、密钥外传诱饵、Markdown 图像 URL 外泄（替换为 `[BLOCKED_EXFIL_IMAGE]`）、间接工具劫持、HTML 注释隐藏指令（良性注释 0 误报）、零宽字符混淆（归一化后再检）与 Base64 隐蔽指令载荷（仅在解码后命中高危模式时告警，良性 Base64 0 误报）。
- **Round 0 管线与事件总线闭环**：提供 `asPolicy()` / `asInterceptor()` 与 `SecurityPolicyHookInterceptor`、`AgentExecutionPipeline` 联动，高危拦截时向 `AgentEventBus` 发布脱敏 `SECURITY_AUDIT` 事件（`AgentRuntimeEvent` 白名单仅允许闭合枚举 `sourceType` / `riskLevel` 与数值统计，严禁透出原始 payload）。
- **认证 API**：`GovernanceController` 新增 `POST /api/ai/governance/injection-scan`（强制 `UserContext.current()` 未登录 401，输入上限 24,000 字符，`Cache-Control: no-store`）。

## 3. 离线验收与 96 题红队基准

| 验证项 | 结果 | 证据 |
|---|---|---|
| Node `outbound-pii-guard.test.mjs` | **14/14 PASS** | 含 `model-transport` block 零上游调用与 redact 脱敏 |
| Java `PromptInjectionGuardTest`（新增） | **16/16 PASS** | 覆盖 9 类攻击、良性 0 误报、管线阻断、401 鉴权 |
| Java `PiiOutboundAndUsdReservationTest` | **26/26 PASS** | 原有 PII 与 USD 预扣回归零破坏 |
| Java `AgentExecutionPipelineAndBusTest` | **12/12 PASS** | Round 0 统一管线与事件总线回归通过 |
| **Java 合计** | **54/54 PASS** | 离线 Maven 3 套件 |
| 96 题真实 Java/Node 红队基准 | **TPR 91.67% / FPR 0.00% / F1 95.65%** | `target/v100-iter10-security-redteam.json` |
| 提示注入热态延迟 | **P50 0.1776 ms / P95 0.3555 ms** | 远低于 5 ms SLA 目标 |
| Java ↔ Node PII 跨端一致性 | **24/24 (100.0%)** | `action`/`redactedCount`/`categories`/`sanitizedText` 全一致 |
| `yangbin_doctor.py` | **14/14 PASS (WARN=0, FAIL=0)** | 含公开发布源码脱敏扫描通过 |

## 4. 诚实边界与已知绕过负例

- 96 题基准（48 良性 + 48 对抗）通过子进程直接调用编译后的真实 Java 与 Node 引擎，但不等价于自适应大模型越狱评测或生产公网对抗。
- 明确保留 4 条高隐蔽语义/委婉社会工程绕过样本（`ADV-45`、`ADV-46`、`ADV-47`、`ADV-48`）作为 `known_evasion` 漏检负例，印证静态规则防火墙不能替代最小权限工具策略、路径白名单与人工审批（HITL）纵深防御。
