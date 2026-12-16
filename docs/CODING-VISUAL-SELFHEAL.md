# Coding 截图输入与视觉检查（MM-005）

Coding 输入区支持上传或粘贴最多 3 张不同的 PNG/JPG 截图，每张不超过 1 MB。服务端按账号保存经方向校正、去元数据重绘的图片，最长边不超过 1280px，编码预算不超过 512 KB。`POST /ai/coding/images` 上传，`GET /ai/coding/images/{id}/content` 读取；后者需要同一账号，并返回 `nosniff` 与 `no-store`。

选择支持视觉的模型时，首轮用户消息包含受控图像负载；纯文本模型只收到已配置 OCR 服务返回的有界文本，OCR 不可用则明确提示“仅预览”。图片 ID 和处理方式保存在轮次中，图片字节不进入 Java 轮次 JSON 或 Trace；pi 的私有运行时会话 JSONL 仍会保存受控图像消息。图片和 OCR 内容均属于不可信用户材料，不授予工具权限。

## 本地 HTML 修复流程

在服务端托管工作区使用只读工具：

```json
{"target":"ui/index.html","viewports":[1440,390],"phase":"before"}
```

工具名为 `ui_visual_check`。修复文件后，以同一目标和视口调用 `phase: "after"`。视觉检查无需写审批，也不会使已有代码测试验证失效。实际编辑仍遵循原审批规则；视觉检查不能替代代码测试。

- `static_dom_audit` 始终可用，不执行 HTML 脚本。检查 viewport 元标签、受支持的内联 CSS 固定宽度、空/不存在/被禁止的图片路径，以及传统内联 JavaScript 语法。它只覆盖静态子集，不能证明完整 CSS 布局、模块脚本或运行时行为正确。
- `browser_dom_audit` 需要 Node 可解析的可选 `playwright`/`playwright-core` 与本机 Chrome/Chromium。可通过 `CHROME_EXECUTABLE_PATH` 指定浏览器；`CODING_UI_VISUAL_BROWSER=off` 强制静态模式。浏览器不可用或检查未完成时，结果明确回退为静态引擎。
- 静态文件浏览器在隔离上下文中读取工作区允许的 `file://` 内容，禁止外部网络、工作区外文件、受保护路径、链接和下载。工具不启动开发服务器。HTML 目标上限 1 MiB；视口数量与资源读取量受限。Wave 5 新增的回环 URL 路径须单独由管理员开启，见下文。
- 本机文件连接沿用原能力边界，不新增浏览器读取本机任意文件的权限。`ui_visual_check` 当前提供给托管工作区。

`overflowCount` 是发生横向溢出的视口数；`consoleErrorCount` 和 `brokenImageCount` 是各视口发现数之和，因此同一个问题在两个视口可计为两次。静态模式的错误计数代表语法检查发现，前端标注“脚本语法错误”。

## Wave 5：受控动态本地预览

静态调用继续支持 `target`，同时接受互斥别名 `path`。动态页面使用 `previewUrl`，与两种静态路径参数互斥：

```json
{"previewUrl":"http://127.0.0.1:5173/","phase":"before"}
```

动态默认关闭。管理员须在 Node 运行环境同时提供 `CODING_UI_VISUAL_DYNAMIC_ENABLED=true` 和 `CODING_UI_VISUAL_ALLOWED_PORTS=5173,8000-8100`，或在受信任 `ToolRuntime` / `runUiVisualCheck` 构造选项中传入 `dynamicPreview: {enabled: true, allowedPorts: [5173], allowedPortRanges: [[8000,8100]]}`。运行时从管理员环境读取设置并覆盖请求对象中的同名字段；模型工具参数不能开启网络、添加端口或配置复核器。

仅允许显式端口 `1024..65535` 的 `http://127.0.0.1:<port>/` 与 `http://localhost:<port>/`。拒绝凭据、片段、非标准主机别名、公网/内网/元数据地址、非 HTTP 协议和所有 HTTP 重定向。`localhost` 传输固定连接字面 IPv4 `127.0.0.1`，不使用 DNS 或代理。初始 HTML 最多 1 MiB，单次 HTTP 请求 4 秒；浏览器最多 200 个只读 GET/HEAD 请求、每资源 4 MiB、合计 16 MiB，浏览器上下文最多 20 秒。

动态浏览器固定使用 `1440×900` 与 `390×844`。Chromium 处于离线上下文，每个允许请求由 Node 有界回环代理取回；仅允许与预览完全同源的回环资源。POST 等修改方法、WebSocket、Service Worker、WebRTC、iframe、object、表单提交和下载均被阻止。开发服务器 HMR 或被禁止的 API 请求可能产生控制台告警；这些不会被隐藏。带 Cookie/Authorization 的页面会话不在此只读预览范围。

`mode` 区分 `static_file_browser`、`static_file_fallback`、`dynamic_loopback_browser` 与 `dynamic_loopback_static_fallback`；保留原 `engine` 供历史消费者兼容。动态浏览器检查实际横向溢出、断图和 `console.error/pageerror`，并检测核心按钮/输入控件中心点被 fixed/sticky 覆盖或控件不可见，返回 `ELEMENT_OCCLUDED` / `ELEMENT_INVISIBLE` 和 `occlusionCount`。显式 `hidden/aria-hidden` 元素排除；每页最多检查 200 个核心控件。遮挡属于启发式，检查是在页面加载后短暂稳定期的一次快照，不能证明所有交互状态或持续异步更新均正确。

没有可用浏览器时只读取受限 HTML，结果为 `dynamic_loopback_static_fallback`、`rendered: false`，并附 `DYNAMIC_RENDERING_UNCHECKED`。此时断图、遮挡和运行时控制台均未测量，零计数不代表实际页面零问题。SSRF、重定向或顶层导航安全拒绝会直接失败，不会被伪装成静态降级通过。

可选 `visualReviewer` 仅由宿主注入回调或受同一端口策略约束的回环 HTTP 端点，默认关闭。只有真实浏览器截图才会触发复核，提交双视口 PNG 字节、尺寸、SHA-256、问题摘要与 `advisoryOnly: true`；截图不进入普通 `visual_check` 事件。回调收到独立拷贝，无法修改确定性结果；最多保留 8 条、每条 500 字符的 `visualReviewNotes`，不会覆盖 DOM `passed` / `issues`。端点响应上限 64 KiB，HTTP 超时 3 秒，回调等待上限 3.5 秒（受信任回调需遵守传入的 AbortSignal）。静态文件浏览器也支持该可选钩子；静态降级不会虚构截图或 VLM 结果。本轮仅验证回环 stub，不代表真实视觉模型审美质量。

## 修前与修后证据

运行时发出 `visual_check` 事件。Java 保存安全测量字段，并聚合本轮 `visualSelfHeal`。只有先失败、后通过，且目标、引擎和视口集合一致时，`healed` 才为 `true`；新的修前检查会使旧修后结果失效。Trace Span 仅含引擎、阶段、视口宽度、计数和通过态，不包含图片、OCR、提示词、文件正文或 Console 原始消息。

Coding 工作台显示修前 → 修后卡片，支持桌面双列和手机单列。静态通过只表示静态规则清零，浏览器通过只表示这次受限本地渲染中的检查通过；二者均不代表真实模型的修复准确率。

## 本地验证

Node 使用项目要求的 Node >=22.19：

```sh
cd coding-agent
node --test test/ui-visual-check.test.mjs
node --test --test-concurrency=2 test/*.test.mjs
```

Wave 5 的 `ui-visual-dynamic.test.mjs` 包含必须真实执行的 Chrome 用例；缺少浏览器或可选 Playwright 时应失败，不跳过或以静态结果替代。工作树本地安装的前端 Playwright 可以通过 `NODE_PATH=<worktree>/yangbin-ai-agent-frontend/node_modules` 供 Node `require` 解析，并设置 `CHROME_EXECUTABLE_PATH` 指向系统 Chrome。用 Node 24 同跑 `coding-agent/test/ui-visual-dynamic.test.mjs` 与 `coding-agent/test/ui-visual-check.test.mjs`；测试临时目录和截图应留在工作树 `target/`，本轮结果见 `target/wave5-node-tests.log`。

无 Chromium 时新增测试直接执行静态审计，不跳过。既有 Linux 隔离用例需要满足项目原有 bubblewrap/pytest 条件；Windows 的历史平台跳过须与新增测试结果分开记录。

Java 使用 `CodingVisualSelfHealTest` 验证上传、隔离、旧构造器、视觉/文本协议和脱敏聚合；前端执行 `npm run build` 与 `node scripts/coding-visual-selfheal.browser.mjs`。本轮实际命令、运行环境、原始失败及最终结果见工作树 `target/mm005-verification.json`，不将历史报告当作新验证。
