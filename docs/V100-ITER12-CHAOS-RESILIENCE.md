# v1.0.0 · Iter 12 · 混沌故障注入与并发韧性

`LOAD-CHAOS-RESILIENCE-001` · 2026-12-16（Asia/Singapore）· 本地工作树 `bd470996` 加已有未提交修改。仅定向回归和本机模拟；未调用付费模型、连接真实后端或部署。

## 如何复跑

在仓库根目录执行，预先准备 `target/`、本地 Maven 缓存和离线 settings。下例用 PowerShell 的相对路径，`JAVA_HOME` 指向 JDK 22.0.1，PATH 中包含该 JDK 的 bin、Maven 及 Node。Python 使用 3.12 标准库。

```powershell
mvn -o -s ../../tmp/yangbin-maven-settings.xml -gs target/wave1-maven-global-settings.xml '-Dtest=ChaosResilienceTest,WalSegmentedStoreTest,ModelGovernanceTest,PiiOutboundAndUsdReservationTest,AgentExecutionPipelineAndBusTest,AiControllerLifecycleTest,SpeculativeCascadeServiceTest' test
python -B -m unittest tools/test_chaos_bench.py -v
python -B tools/chaos_bench.py --mode rehearsal --out target/v100-iter12-chaos-report.json
python tools/yangbin_doctor.py --json
```

真实本机目标仅供另行授权后手动运行。选择无副作用、不会触发计费的 GET 路径，示例端口仅为占位：

```powershell
python -B tools/chaos_bench.py --mode target --url http://127.0.0.1:8080/health --requests 16 --concurrency 4 --out target/local-health.json
```

只接受字面量 `http://127.0.0.1:<port>`，不做主机名解析放行，不加载代理，不跟随重定向，不传认证信息，不记录 URL 或响应体。目标模式不注入故障、不重试，恢复率为 `null`；非 2xx、传输失败、超过 1 MiB 或 SSE 缺少约定终帧均不算成功。套接字超时 2 秒，不是整个响应的硬截止时间。并发范围 1–32；`--requests` 在 target 中为总次数（1–1000），在 rehearsal 中为每场景每阶段次数（1–32）。未达到预期或资源未清理时退出码非零。

## Java 故障与不变量

测试入口：[ChaosResilienceTest.java](../src/test/java/com/yangbin/yangbinaiagent/resilience/ChaosResilienceTest.java)。使用临时目录、固定或可推进的时钟、线程屏障和可取消的本地流，无需启动 Spring 服务。

| 故障 | 实际验证边界 |
| --- | --- |
| 上游抛出超时异常 | 升级只尝试一次，3 秒断言内返回草稿及 `escalation_failed`；初次调用失败不伪造草稿，流水线以 FAILED 收尾、恢复 MDC、归还租约。验证的是收到超时信号后的行为，不是强制打断不响应的提供商。 |
| 同账号争抢 USD | 32 线程同起，预算 0.48 USD，单次预扣 0.12，4 准入、28 拒绝；再用 32 线程对每个租约重复结算 8 次，2 失败、2 成功，在途清零、已花 0.24。释放的额度可再准入 2 次，重开账本共 6 个唯一记录、已花 0.48。仅限固定模型价格和实际用量不超预扣的夹具；USD 释放不意味着返还保守 Token 配额。 |
| WAL 半写和翻转 | 每种故障保留 12 条完整记录。尾帧只写部分载荷、固定种子翻转载荷位、滚段后仅存 7 字节或空段；重开校验物理长度、主键、时间顺序、分类与标签。续写并二次重开，无重复损坏计数。模拟磁盘字节状态，不是实际断电测试。 |
| EventBus 阻塞、抛错 | 慢回调尚未放行时，健康回调和主链路均完成；连续追加 128 个事件后，容量 8 的账号环只留 120–127。慢订阅只允许 1 个执行中和 8 个排队，其余按订阅精确计丢弃，健康订阅零丢弃。 |
| 429 与退避 | 连续 3 次失败后，29,999 ms 处 32/32 被拒；30,000 ms 处只放行一个半开探测，另 31 个仍拒绝。63 次拒绝核对控制器 429 及重试语义，未写入用量；探测成功后再次正常通行。 |
| SSE 慢读与取消 | 客户端仅请求 1 条，模型侧需求和生成均不超过 2 条；重复取消只结算一次，2 秒内确认上游取消，活跃数和预扣归零。另测无初始需求时突发 1,000 个 trace，恢复需求后仍收到答案及唯一末尾 `[DONE]`。 |

### 复现与最小加固

- 加固前，阻塞订阅使后续观察者在 1 秒内未收到事件。`AgentEventBus` 现为每个订阅独立串行邮箱，容量与账号环一致，溢出只丢该订阅的新事件，可查 `Subscription.droppedCount()`。先投递所有订阅，再共享最多 25 ms 的快速回调等待窗口；单次回调超过 2 ms 或等待超时后，该订阅后续只异步投递。关闭订阅会中断执行并清空待处理队列。回调不依赖发布线程身份，应使用事件自带的 owner 和关联 ID。界限按账号、按订阅计算，不承诺账号总数上限或强制终止无视中断的回调。
- 加固前，客户端请求 1 条，断言采样时模型已生成 2,606 条。`AiController.events` 移除内部无界订阅，按 1 条预取合并两个流，取消沿订阅链传递。只有旁路 trace 使用 16 项有界队列，饱和时尽力投递，不因观察事件丢弃而重试工具或丢弃答案。未改变持久型任务的断连策略。
- 首次基线另有两项中文断言被本机管道编码替换，改用 UTF-8 后复验；不是预算或熔断实现失败。原始负例见 `target/v100-iter12-baseline.log`。

## 回环演练与计量

默认 8 并发，5 个场景各 8 次注入、8 次同路径恢复。正常和慢读应零错误；突发 429（`Retry-After: 1`）、收到头后响应体超时（200 ms 读超时）、收到首帧但无 `[DONE]` 的 SSE 断流应全部命中各自错误，其他错误不算命中。慢读采用单帧确认，客户端延迟消费 25 ms，不代表 TCP 窗口耗尽。撤销注入并等待限流冷却后重新请求，流式恢复必须收到完整帧。网关与客户端使用同一进程，退出前等待线程池、监听线程和请求线程结束，核对响应关闭、服务端连接、监听套接字及回连结果。

本次共 80 次请求，56 次正常成功，24 次预期故障，恢复 40/40。测量窗口 1.669002 秒，有效吞吐 33.553 RPS；P50/P95/P99 为 32.734 / 241.017 / 255.719 ms。全流程 2.108324 秒，线程差值 0，未关闭连接 0，端口已关闭。有效 RPS 为协议成功次数除以含冷却在内的测量时间；分位数按全部请求耗时的最近秩计算，含预期故障，不含排队前等待。**仅为本机 loopback 故障注入模拟吞吐，不等价于生产公网/云端多机 SLA。**

报告：`target/v100-iter12-chaos-report.json`；定向验证收据：`target/v100-iter12-chaos-resilience.json`。测试通过率不是模型准确率或生产可用率。
