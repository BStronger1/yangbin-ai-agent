# Wave 9 · CODING-MCP-BRIDGE-001

本轮只在 `worktrees/yangbin-repair-pairs` 实施增量改动，保留 Wave 1–8。没有部署、提交、推送、付费模型调用或外网验证。按本轮授权不更新工作树外的项目记忆与协作状态页。实际命令、运行环境、计数、日志和体检输出统一登记在 `target/wave9-coding-mcp-bridge-001.json`。

## 调用与审批

`external_mcp_call` 接受必填 `serverId`、`toolName` 和可选 JSON 对象 `arguments`。目标须由当前账号预先在 MCP 工作台启用，并显式保存至 `allowedTools`；工具发现本身不授予执行权限。参数中的账号、认证和端点选择字段被剥离；认证身份始终来自提交 Coding 任务时的 Java 上下文。

默认 `auto` 模式识别明确的外部 MCP 调用请求并启用工具执行路径；单纯解释 MCP、询问用法或明确要求不要调用的请求保持直接回答。策略选择本身不替代工具审批或账号白名单。

- `ask`、`on-risk` 与兼容别名 `on_demand` 对外部工具始终进入既有审批流程，展示目标与截断脱敏摘要。拒绝后不向 MCP 宿主发送调用，结算 `NO_EFFECT`。
- 明确授权的 `allow` 可直接进入调用。Node 经 JSONL 请求 Java，Java 复用账号注册表、启用状态、工具白名单、端点/DNS 限制、重定向禁用和 AES-GCM 凭据解密注入。
- 宿主结果经脱敏和有界处理后交给 Node/前端；工具 Span 不保留参数正文、输出正文或密钥。无宿主能力时优雅失败。
- 超时、取消和断开会清理待处理请求；已发出的远端副作用无法由本地取消撤销。此时保留未知效果，避免自动重试造成重复写入。
- 前端使用文本插值展示服务器名称/ID、工具名、审批状态、耗时和有界结果。审批按钮沿用既有认证审批 API。

## 工程体检

`python tools/yangbin_doctor.py` 输出中文诊断，`--json` 提供机器可读摘要。实现仅依赖标准库，运行时版本命令有超时限制；不下载依赖、不联网、不启动业务服务、不修改业务文件。

检查 README 内部相对链接、SVG XML、GitHub 工作流基础结构、favicon ICO 与前端构建入口，以及 `application*.yml/properties` 的敏感默认开关和疑似硬编码凭据。配置项未显式声明时，报告明确指出可核实的源码默认值来源。工作流检查不是完整 YAML 解析，静态配置扫描不能证明运行环境无密钥泄漏或认证缺陷。

## 验证边界

Node 测试覆盖参数、反伪造、拒绝零宿主调用、审批通过、超时/取消/宿主缺失与真实 `main.mjs` worker。Java 测试通过真实回环 JSON-RPC 临时桩与 Node 宿主验证账号隔离、白名单/禁用/SSRF、凭据注入与脱敏 Span。浏览器使用已安装 Chrome、生产 Vue 构建和拦截的本机 API 夹具，验证 1440/390px 的允许/拒绝、XSS、控制台与溢出；该浏览器夹具不等同于真实远端 MCP 服务验收。

测试入口：`coding-agent/test/external-mcp-tool.test.mjs`、`CodingExternalMcpBridgeTest`、`tools/test_yangbin_doctor.py`、`yangbin-ai-agent-frontend/tests/coding-external-mcp.browser.mjs`。历史回归与本轮新增用例分别记录，不将多次运行相加作为独立用例数。
