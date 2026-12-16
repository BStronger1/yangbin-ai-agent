# Wave 5 · VISUAL-DYNAMIC-001

本轮为 v0.6.0 的本地开发与回环验收，保留 Wave 1–4 未提交实现。没有生产发布、外网调用、付费模型调用或 Git 提交。最终计数、命令、文件哈希与边界见 `target/wave5-visual-dynamic-001.json`。

## 动态视觉检查

`ui_visual_check` 继续接受工作区静态 HTML 的 `path`（底层 `target` 兼容），新增与其互斥的 `previewUrl`。动态 URL 仅接受显式端口 `1024..65535` 的 `http://127.0.0.1:<port>/...` 或 `http://localhost:<port>/...`；拒绝用户信息、片段、地址别名、非回环地址和重定向。

动态功能默认关闭，端口无默认授权。Java 管理员配置：

```properties
app.coding.visual.dynamic-enabled=true
app.coding.visual.allowed-ports=5173,8000-8100
```

对应环境变量为 `CODING_UI_VISUAL_DYNAMIC_ENABLED=true` 和 `CODING_UI_VISUAL_ALLOWED_PORTS=5173,8000-8100`。独立 Node 调用可使用构造配置 `dynamicPreview: { enabled: true, allowedPorts: [5173] }`，或 `allowedPortRanges: [[8000, 8100]]`。工具参数不能开启功能、扩大端口权限或注入审核回调。

浏览器网络处于离线模式，资源由拦截器经固定 IPv4 回环传输读取：只允许同源 GET/HEAD，禁止跨源请求、重定向、WebSocket、WebRTC、Service Worker 和表单提交。HTML 上限 1 MiB，资源及总量另设上限，检查有全局时限。`localhost` 固定连接 `127.0.0.1`，无需 DNS。

真实 Chrome 在 `1440×900` 和 `390×844` 下执行页面脚本，检查横向溢出、控制台与页面异常、断图，以及可视区域中核心控件的遮挡/不可见启发式。遮挡检查使用控件中心点与 fixed/sticky 元素关系，不能代表所有几何相交或视觉美学问题。短暂加载等待也不等于任意异步应用都已完全稳定。

结果保留原 `engine`，增加 `mode`：

| mode | 证据范围 |
|---|---|
| `static_file_browser` | 工作区静态文件的浏览器 DOM 检查 |
| `static_file_fallback` | 工作区 HTML 静态子集检查 |
| `dynamic_loopback_browser` | 同源回环页面的真实双视口检查 |
| `dynamic_loopback_static_fallback` | 浏览器不可用时只读取受限 HTML，未执行脚本、加载图片或测量遮挡 |

`visualReviewer` 是默认关闭的可信构造注入回调或受同一端口策略约束的回环端点。启用后接收真实截图（尺寸、类型、长度、SHA-256 和 PNG 数据）及问题摘要；没有截图时不调用。输入复制隔离，输出为有界 `visualReviewNotes`，不能改写 `passed`、问题或 DOM 计数。回调是受信任的管理员扩展，不能由模型工具输入提供。本轮只有本地 stub，未验证真实 VLM 的审美质量。

Java `VisualSelfHealSummary` 兼容旧会话 JSON，校验模式、目标、视口尺寸和遮挡计数，任一确定性错误都会阻止成功状态。前后检查只有目标、模式、引擎及完整视口尺寸一致才能证明自愈。旧静态检查缺少高度字段时仍按实际的 900px 解释；动态移动端使用 844px。VLM 文字经有界、PII 脱敏处理；Trace 仅存模式和计数，不存页面、URL、截图或复核正文。

## 外部 MCP 服务

`ExternalMcpRegistry` 按认证账号持久化至 `tmp/mcp-servers/<owner>/servers.json`，单账号最多 10 个服务，原子替换 JSON。Bearer Token 和所有自定义 Header 值复用现有 AES-256-GCM 密钥库，并使用 `owner + external-mcp:<id>` 的认证附加数据隔离；API 只返回是否已保存 Token 及 Header 名称。更新时空 Token 保留原值，`clearCredentials=true` 清空；改端点必须先清空旧凭据，避免自动转发至新服务。

默认只允许通过地址校验的 HTTP(S) 公网目标。测试或受控环境通过 `app.mcp.allow-loopback=true` / `MCP_ALLOW_LOOPBACK=true` 显式允许 `127.0.0.1`、`localhost` 的高位端口。连接时 DNS 再校验，禁用环境代理、自动重定向和自动重试；私网、链路本地、云元数据及非 HTTP(S) 目标被拒绝。本轮公网目标只做数值地址策略校验，没有建立公网连接。

支持 Streamable HTTP 的 `initialize`、`notifications/initialized`、协议版本和 Session Header，以及 JSON / SSE 响应、有界分页的 `tools/list`、显式白名单约束的 `tools/call`。默认 10 秒总会话期限、1 MiB 单响应，最多 100 个工具 / 5 页发现，4 个并发操作。仅启用且已发现、已保存到 `allowedTools` 的工具可执行；参数仍使用既有有界 JSON Schema 子集校验，不支持 `$ref`、组合 schema 等复杂表单。

端点相对后端 `/api` context path：

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/api/ai/mcp/servers` | 当前账号列表与限制 |
| POST | `/api/ai/mcp/servers` | 新增；附 `id` 时更新 |
| DELETE | `/api/ai/mcp/servers/{id}` | 删除；兼容 `/servers?id=...` |
| POST | `/api/ai/mcp/servers/{id}/discover` | 发现工具，不自动批准 |
| POST | `/api/ai/mcp/servers/{id}/call` | 执行 `{name, arguments}` |

跨账号对象返回 404，未登录 401。新挂载入口在内部认证配置为空时也拒绝匿名访问，不继承旧开发模式的匿名管理员；认证按 Spring 解析路径匹配，覆盖分号参数和百分号编码变体。试调成功、失败或白名单拦截写入账号隔离的 `tool` Span，只记录状态与计数，敏感入参、结果和凭据不落盘。外部返回中凭据的原文、JSON 转义和 URL 编码形式均脱敏；发现内容回显凭据时拒绝持久化。

通知应答只接受 202/204 空正文，最多探测 1 字节；所有响应在完成或失败后先取消请求再关闭连接，避免底层客户端自动排空未读内容。SSE 收到完整 RPC 结果后及时返回，即使远端仍保持流连接。

前端 MCP 工作台提供添加/编辑/删除、启停、发现、白名单保存及单次试调。只有已保存白名单生效；操作不会自动重试。此流程覆盖工作台手动调用，不将发现结果自动交给模型自主执行。

## 验证与遗留边界

本轮最终结果：必测 Node 26/26（零跳过）；Java 广泛回归 330/330、最终安全修复定向回归 57/57（均零跳过，两个执行集合重叠，不相加作为独立测试数）；生产前端构建退出 0；真实 Chrome 新回归 82 项、原视觉 60 项、原 MCP 16 项，共 158 项通过。新 MCP 治理套件含 17 项、视觉自愈套件含 14 项。额外 Node 相关回归 134 项通过，另有 4 项原有 Linux bubblewrap 测试按 Windows 条件跳过，未混入必测零跳过结论。

- 指定 Node 24：新动态测试和原静态测试使用真实系统 Chrome、本地 Playwright 依赖与临时回环服务。失败模式、截图元数据、SSRF 和 VLM 回调独立性均有测试。
- JDK 22 + 离线 Maven：新 MCP 治理、既有 `Mcp*`、`CodingVisualSelfHealTest`，以及前四轮相关共享入口回归。全部网络夹具只绑定回环。
- 前端：`npm.cmd run build`；新增 `external-mcp-visual.browser.mjs` 使用真实 Chrome、回环 HTTP API 夹具和真实回环 JSON-RPC 服务。它验证 Vue 行为，不将 API 夹具等同于真实 Java HTTP 服务；Java 端另由真实传输与 MockMvc 验证。
- 原视觉浏览器 fixture 补充 Wave 4 新增的 SSE 路径及正确 MIME，保留轮询回退断言；原 MCP fixture 补充空外部服务目录，保留原有检查。
- 没有验证真实付费模型、公网 MCP 服务或线上部署；动态静态降级仍只能给出 HTML 子集结果。
