# Iter 04 · Coding Hunk 审阅与隔离分支

2026-12-16 · v1.0.0 · CODING-GIT-HUNK-001 · 本地工作树基线 `bd470996`（已有未提交改动）。

## 使用方式

在编程工作台打开一个已结束的服务端 `PROPOSE_PATCH` 候选，展开「逐块审阅」。默认全选；取消勾选表示跳过该块。生成精选补丁预览后可复制，改选会使旧预览失效。卡片不写入项目；原有整文件应用入口不读取逐块选择。浏览器和 Java 不接收宿主工作目录，也不执行 Git。实际落盘由已授权的本地调用方使用 Node 模块完成。

```js
import {parseUnifiedDiffHunks, previewSelectiveHunkApply, applySelectiveHunks, rollbackHunkApply} from './coding-agent/src/hunk-diff.mjs';

// workspace 由本地授权边界提供。ID 绑定原补丁；不要把原 ID 与重新生成的补丁混用。
const hunks = parseUnifiedDiffHunks(diffText);
const request = {workspace, diffText, acceptedHunkIds: [hunks[0].hunkId]};
const preview = await previewSelectiveHunkApply(request);
if (preview.conflict) throw new Error('请刷新基线');
const expectedBeforeHashes = Object.fromEntries(preview.files.map(f => [f.filePath, f.beforeSha256]));
// 审阅 preview.files[].content、afterSha256，并确认后执行：
const receipt = await applySelectiveHunks({...request, expectedBeforeHashes, createBranchName: 'review/iter-04'});
// 如需撤销：await rollbackHunkApply({workspace, receipt});
```

- 预演和写入都按原文件坐标匹配上下文与删除行，不模糊搜索。建议始终传入审阅基线的原始字节 SHA-256；不传时无法发现预演前发生在块外的变化。提供映射后，缺项也视为冲突；文件不存在以 `null` 表示。冲突返回布尔 `conflict`、`conflictHunkIds` 和 `NO_EFFECT`。非法路径、无效格式、未知选择或非法分支会拒绝调用。
- 解析器支持标准文本块、零长度区间、文件增删 `/dev/null`、末行无换行标志。ID 为 `路径#文件内零基序号:摘要前8位`，摘要输入为 `kind`、原块头和正文按 LF 拼接的 UTF-8；短 ID 仅用于选择，不替代完整文件哈希。纯删除与大块（正文超过 500 行或 65536 字节）带风险标，保护路径直接拒绝。补丁上限 2,000,000 字节、4096 块；Node 沿用单文件 256 KiB 上限。仅文本，不提供改名、二进制、权限或仅换行风格变更。Node 保留未选行和原有行尾，新行沿用首个行尾风格。
- 指定分支要求可信独立 Git 仓库、已有 HEAD、真实根目录匹配；不支持 `.git` 指针工作树。禁用 hooks，清理继承的 Git 环境，使用参数数组运行 `git checkout -b`，不覆盖已有分支。建议从干净工作树开始；分支不是独立目录，不会隔离已有脏改动。`COMMITTED` 仅表示本地文件写入，不暂存、不提交、不推送。`branchCreated` 为新分支名或 `null`。
- 所有受影响文件预检通过后才写入。单文件使用 `atomicReplace`，删除按哈希复核后 unlink。写入期间检测到冲突会尝试按哈希补偿已写文件；不确定 I/O 错误抛出，不伪报成功或零影响。不是跨文件系统事务，不能排除其他进程在最终检查与替换间写入或进程崩溃。建分支后若出现竞态，分支可能留存。回滚先校验工作区、隔离分支和全部 `afterSha256`，恢复内容，不删除分支、空目录或恢复文件元数据。快照仅保存在本进程最近 16 个未消费回执中；令牌一次有效，不写入日志。

## HTTP 契约

`POST /api/ai/coding/projects/{projectId}/hunks/parse` 和 `/preview` 使用 JSON。必须通过代理认证并属于该项目；未登录 401，其他账号项目 404。两端点都接受以下两类互斥来源：

- 工作台：`{sessionId, turnId}`。只读同项目已封存的候选快照，未封存不自动生成。审阅单独进行有界行比较（最多 400 万个 LCS 单元，超预算时合并变化区），不改原评分器。
- 手动补丁：`{diffText, beforeContents?, expectedBeforeHashes?}`。内容和哈希以相对路径为键。未提供基线时仅做格式、范围与选择检查，不声称验证了磁盘内容。

解析返回 `{hunks}`。预演需另传 `acceptedHunkIds`，按源顺序输出 `patch`、`sha256`、`selectedCount`、`skippedCount`、`conflict`、`conflictHunkIds`、`effect`。跳过前面的块时按已选净增减重新计算后续新行号。冲突不返回部分补丁，SHA-256 为 `null`；Java 效果恒为 `NO_EFFECT`。审计事件 `HUNKS_PARSED`、`HUNKS_PREVIEWED` 除标准关联字段外仅记录计数、状态和未应用标记。

## 定向验证

- Node 24：`node --test coding-agent/test/hunk-diff.test.mjs coding-agent/test/repo-nav-cli.test.mjs`，21 + 16 项；Git 分支与字节回滚仅测试临时仓库。首次测试夹具的纯删除零行坐标错误，纠正后通过。
- JDK 22 离线：`mvn -o -s ../../tmp/yangbin-maven-settings.xml -gs target/wave1-maven-global-settings.xml "-Dtest=HunkDiffServiceTest,CodingBestOfKServiceTest" test`，17 + 15 项，包括 MockMvc 账号隔离与封存快照多块预演。
- 前端目录：`npm.cmd run build`、`node tests/coding-hunk-review.browser.mjs`。真实 Chrome，生产构建与拦截的本地 API 夹具；1440 和 390 宽度的截图及报告在 `target/v100-iter04-browser/`。不是在线联调或模型评估。
- `python tools/yangbin_doctor.py --json` 与上述结果见 `target/v100-iter04-coding-git-hunk.json`。无新增依赖、无部署。
