# Iter 14 · UX-INSPECTOR-DEMO-DESKTOP-001

2026-12-16（Asia/Singapore）｜v1.0.0 本地迭代，基线 `bd470996` 加工作树既有改动。未发布客户端，未升级包版本，未修改依赖或锁文件。

## 三分钟回放

直达 `/demo` 或点击登录页的「免登录体验」。保留 `/` 重定向、旧 `/work` 兼容逻辑和私有页认证；旧 `Home.vue` 与实际通用助手首页都有演示入口。演示路由跳过 `loadUser`，不挂载账号侧栏。工作台进入演示使用整页导航，隔离缓存会话的轮询。无需后端，但首次访问仍需站点提供 HTML、脚本、样式等本地静态资源。离开演示访问私有路由仍走原认证流程。

每个场景约一分钟：先看主画布，再打开 **Inspector**，用方向键切换维度，Esc 返回。`Ctrl+K` / `Cmd+K` 打开命令面板，输入 `cdng` 或 `insp`，上下选择，回车执行。图谱使用 Coding 当前项目，需要可用项目；Eval Studio 对应治理页的折叠卡。项目原有配色为浅色，没有新增全站主题切换。

| 场景 | 数字来源与解释 |
| --- | --- |
| 级联与修复 | [Iter 01](V100-ITER01-CASCADE-ROUTER.md) 的 120 题模拟，40 次升档中 7 次仍错；[Iter 02](V100-ITER02-CODING-BOK.md) `target/v100-iter02-bok-benchmark.json` 样本 01 得分 0 / 18 / 83。升档路径与 Hunk 为示意，非同一真实任务。前缀命中与估算 TTFT 取自 [Iter 03](V100-ITER03-INFERENCE-OPTIM.md)。 |
| 记忆与核验 | [Iter 07](V100-ITER07-HMMEM-ADAPTIVE.md) 自适应盲测 48 题 Top 3 均无旧事实，因果命中仅 6/16；旧事实零污染不等于检索全对。四态声明改编自 [Iter 09](V100-ITER09-GROUNDING-CLAIMS.md) 的核验规则。 |
| 安全与门禁 | [Iter 10](V100-ITER10-SECURITY-FIREWALL.md) 96 题规则基准含 4 条漏检，事件文案为示意。[Iter 11](V100-ITER11-EVAL-STUDIO.md) `target/v100-iter11-fixture.json` 的 ECONOMY 24 对：通过率不变，McNemar p=1，估算成本变化 −25%，Bootstrap 区间退化为单点。PROMOTE 只是夹具判定。[Iter 12](V100-ITER12-CHAOS-RESILIENCE.md) WAL 数字来自独立故障模拟。 |

`views/demoSnapshots.js` 只内置精选字段，不打包原报告。`composables/workspaceTools.js` 以活动视图提供 `title / preferred / router / grounding / security / sla / source`，每维是标签和值的列表。通用助手、Coding、并行 Work、治理页只投影已有会话与指标，切出缓存页即撤下快照。缺数展示空态，不用 Demo 数值补齐。抽屉与面板复用 `useOverlay` 的模态焦点、Esc 和焦点归还。

## Desktop 操作日志

- `desktop/main.mjs` 在绑定、恢复工作区及候选 `write/edit` 执行时记录时间、操作和结果；不传路径、身份、请求体、文件内容或异常原文。失败只输出固定警告，不改 IPC 签名或候选回执。`desktop/package.mjs` 将新模块纳入复制清单。
- `new OperationJournal(file, { maxBytes })` 默认为 `userData/operations.ndjson`（主进程指定路径），上限 1 MiB。`append` 递归按字段名脱敏，不能代替对自由文本的审查。CRC32 校验原始 entry JSON 的 UTF-8 字节，换行提交；CRC 用于检错，不提供防篡改保证。
- `replay`、`summarize`、`recoverCorruptedTail` 串行扫描，后者返回截断字节数。首次写入和检测到文件变化时也校验尾行。中段损坏报错并保留文件；超限时同目录临时文件刷新后替换，保留最新完整记录，单条超限拒写。并发保证针对单主进程内同路径多实例，非跨进程锁或断电承诺。

## 本轮验证

| 命令（除构建外从仓库根运行） | 本地结果 |
| --- | --- |
| 前端目录 `npm run build` | PASS，生产 dist |
| `node yangbin-ai-agent-frontend/tests/ux-inspector-demo.browser.mjs` | Chrome 158.0.8127.108，1440×900、1280×800、390×844；9 次场景检查、36 次标签检查、48 次布局检查，21 张截图。页面及控制台错误、外部请求、API 请求、写请求和横向溢出均为 0。 |
| `node --test --test-concurrency=2 desktop/tests/*.test.mjs` | 7 文件，42/42 通过（既有 6 文件 27 项，日志新增 15 项），无跳过。 |
| `python tools/yangbin_doctor.py --json` | 14/14 PASS，0 WARN，0 FAIL。 |

Chrome 测试使用指定 `CHROME_EXECUTABLE_PATH` 真实浏览器，仅从生产 dist 拦截提供静态文件；外部与接口请求即使被阻断也计失败。首次 `cdng` 匹配到两个命令：隐藏 URL 造成误匹配，改为仅检索可见名称后通过。覆盖快捷键、方向键、空结果、Tab 循环、Esc、焦点归还与 Enter 跳转。

证据：`target/v100-iter14-browser/report.json` 及同目录 PNG、`target/v100-iter14-desktop.log`、`target/v100-iter14-build.log`、`target/v100-iter14-doctor.json`、`target/v100-iter14-ux-desktop.json`。本轮没有重跑历史全站或已登录页回归、真实模型、Electron 安装包或线上服务；不能据此宣称所有旧路由已实测、模型准确率提升或已部署。