# Coding 修复配对评测

这个入口比较一次服务端 Coding 会话的两次交付。A 是首次完整答复时的工作区。此时若公开目标测试在修改后仍失败，产品可以把失败反馈交回同一会话一次。B 是这次机会结束后的工作区。未触发修正时，两组使用同一次交付的代码。模型、问题、起始仓库、首轮采样和本轮总预算因而相同。这个对照只衡量**首轮结束后再给一次修正机会**的增量；首轮中模型自行做过的复测已经包含在 A 中。

## 运行范围

| 模式 | 题目与运行方式 | 输出 |
| --- | --- | --- |
| `replay` | 四道专用开发样例，模型由回环脚本给出工具调用。编辑、pytest、pi 的继续修正与独立评分均实际执行 | 可验证救回、持续失败、首次成功以及公开测试通过但隐藏用例失败 |
| `controls` | 四道独立留出题，分别运行原始实现和参考实现 | 核对每题的公开测试和隐藏评分都能区分原始与参考实现 |
| `live` | 使用明确配置的独立模型服务，在这四道留出题上求解 | 每题两个实际交付版本、配对结果、请求数、可观测的 Token 和耗时 |

留出题使用小型 Python 仓库，覆盖游标分页、文档片段区间合并、分租户去重和 Token 预算边界。每题只允许修改 `subject.py`；模型读取原始实现、公开问题和 `test_public.py`。每次运行将完整输入与哈希封存在专属结果目录。独立评分在求解结束后，向断网只读沙箱传入候选模块与隐藏调用参数，在沙箱外逐项对比返回值。公开测试被修改、额外添加代码文件、缺少实现文件都会记录为违反题目约定。

## 在 Windows 本机复现

在此项目根目录打开 PowerShell。构建阶段取得 Node、pytest 和锁定的 SDK 依赖。镜像内服务端使用 Node 24，目标 JavaScript 测试使用 Node 22.16，以适配产品的 1 GiB 地址空间限制。

```powershell
docker build -f evaluation/repair-pairs/Dockerfile -t yangbin-repair-pairs:verified .
$runs = (New-Item -ItemType Directory -Force evaluation/repair-pairs/runs).FullName
$opts = @(
  'run', '--rm', '--init', '--network', 'none',
  '--cpus', '1', '--memory', '768m', '--pids-limit', '160',
  '--user', '42381:42381', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
  '--read-only', '--tmpfs', '/tmp:rw,nosuid,nodev,size=192m', '--env', 'HOME=/tmp',
  '--mount', "type=bind,source=$runs,target=/app/evaluation/repair-pairs/runs"
)
$stamp = Get-Date -Format yyyyMMdd-HHmmss
docker @opts --workdir /tmp --env REPAIR_REQUIRE_SANDBOX=1 --env "REPAIR_EVIDENCE_DIR=/app/evaluation/repair-pairs/runs/verify-$stamp" yangbin-repair-pairs:verified node --test --test-concurrency=1 /app/coding-agent/test/repair-loop-integration.test.mjs /app/coding-agent/test/repair-verification.test.mjs
docker @opts yangbin-repair-pairs:verified python3 evaluation/repair-pairs/run.py --mode replay
docker @opts yangbin-repair-pairs:verified python3 evaluation/repair-pairs/run.py --mode controls
```

需要 Linux 用户命名空间与产品 bubblewrap 自检通过。容器使用自己的非特权 UID，`--init` 负责回收子进程。严格验收会在缺少沙箱或 pytest 时退出失败。关闭网络的容器只挂载本专项的结果目录，模型回环服务使用随机端口。

## 使用独立模型

在支持同样隔离条件的 Linux 开发环境中，按项目的 `coding-agent/package-lock.json` 安装 SDK。为求解器进程单独配置 `REPAIR_EVAL_MODEL`、`REPAIR_EVAL_BASE_URL`、`REPAIR_EVAL_API_KEY`，使用支持流式工具调用的 Chat Completions 接口。私网模型入口还需显式设置 `REPAIR_EVAL_ALLOW_PRIVATE=true`。模型服务的账号、额度、并发容量应与当前正式评测独立；被测代码的执行仍在断网沙箱内。

```sh
python3 evaluation/repair-pairs/run.py --mode live
```

每题限 16 次请求、累计预算 320,000 Token、单次最多输出 1,024 Token、墙钟 180 秒，两次交付共享预算。只读取 `REPAIR_EVAL_*` 模型配置。每次使用新目录，同名 `--run-id` 会被拒绝。基础设施中断保留已完成的交付及部分证据；后续题的执行状态见 `notStarted`。

## 读取结果

- `runs/<run-id>/manifest.json` 保存题单、源码和依赖锁文件的 SHA-256、模型、预算、运行环境以及每个起始仓库的内容摘要。
- 每题的 `first/files/` 和 `final/files/` 保存两组交付；`receipt.json` 记录到交付为止的累计耗时、请求数、Token、测试结论和快照摘要。`events.jsonl`、`budget.jsonl` 可逐次核对模型与工具记录。
- 每题的 `result.json` 保存公开和隐藏校准、两组各自的隐藏用例结果与错误。`UNRESOLVED` 单列。有真实交付的 A 可以独立查看，即使 B 在中途断开。
- `summary.json` 中 `firstPass`、`finalPass`、`rescued`、`regressed` 的分母均为 `scoredPairs`。`*Delta` 是已完成配对的 B 减 A 总和。缺失的用量为 `null`。时长包含求解和公开验证，已扣除保存交付副本的耗时；隐藏评分另行执行。回环请求数只表示工程重放，真实模型收益需要单独的 `live` 结果。
