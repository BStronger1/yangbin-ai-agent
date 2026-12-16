# Runtime Core v2 · ARCH-00

这是 v1.0.0 **第一轮本地架构改造**，不是发布或部署说明。原有 API、Trace 记录形状、路由决策和 JSONL 兼容视图继续工作。新增的是进程内执行管线、按账号隔离的事件观测和本机可重放存储。没有新增外部服务、依赖或模型调用。

## 数据如何流动

```text
已认证请求 → UserContext + requestId
  ├─ SmartRouterService（路由启用）→ AgentExecutionPipeline → 原文本 / 多模态 / 重试路径
  │      └─ 生命周期、策略标签、路由结果、耗时 → AgentEventBus → 账号环 + 进程内订阅者
  └─ TaskTraceStore → 原白名单清洗 → traces WAL → 最近 200 条 traces.jsonl → TRACE_STORED
                                      ├─ 内存索引 → getTrace / queryTraces
                                      └─ 原子检查点 / 一致性导出
GET /api/ai/architecture/status → 当前账号的统计与存储健康；不返回事件内容
```

配置由 Spring 属性读取，无需改动已有配置文件。未用 Spring 直接构造 `TaskTraceStore` 时仍使用原路径、时钟、默认 WAL 参数；不注入事件总线也能写入。直接构造的 `SmartRouterService` 未注入管线时继续走原实现。

| 属性 | 默认值 | 作用 |
| --- | ---: | --- |
| `app.governance.dir` | `tmp/governance` | 与原治理台相同的账号数据根 |
| `app.governance.trace-max-retained` | `2000` | 每账号保留的不同 Trace 主键数，正整数；不是单页大小 |
| `app.storage.wal.max-segment-bytes` | `1048576` | 下一完整帧将超过此值时滚段；单帧超过目标时独占一个段 |
| `app.storage.wal.fsync` | `true` | 每次成功追加前 `FileChannel.force(true)`；关闭会放宽断电持久性 |
| `app.runtime.events-per-owner` | `256` | 每账号进程内事件环容量，范围 1–65536 |

## 1. 存储协议与恢复

`AccountStorageRegistry` 通过 `register(name, codec, maxRetained)` 为一种不可变记录类型注册一个命名空间。`Namespace.open(ownerId)` 复用该账号的唯一实例。当前注册 `traces`；`eval-sets`、`audit-events` 等须由后续模块显式注册，不表示已经采集。账号只接受 `UserContext.validId` 允许的 `admin` 或 32 位小写十六进制 ID。命名空间只允许小写字母开头的字母、数字与连字符，并排除设备名。路径逐级拒绝符号链接和特殊文件，打开数据文件不跟随末端链接。

```text
<governance>/<ownerId>/traces.jsonl            # v1 兼容投影
<governance>/<ownerId>/wal/<namespace>/
    snapshot.json                              # 最近一次提交的检查点
    seg-000001.wal, seg-000002.wal, ...         # 单调编号，压缩后不从头复用
```

### 帧与索引

引擎使用 JDK 文件、锁、CRC32 和 SHA-256 API，不自带通用 JSON 解析器。`Codec<T>` 提供确定性单行 JSON、反序列化、所有者校验、主键、时间、类别与标签；Trace 适配器复用项目已有的 Jackson。帧头是 **24 个 ASCII 字节**，其后是负载与一个 LF：

```text
YBWL1 <8位十六进制字节长度> <8位十六进制CRC32> <UTF-8 JSON>\n
0..4  6..13                15..22           24..
```

第 5、14、23 字节为空格。长度和 CRC32 都只覆盖负载，不含分隔符或 LF。单帧负载范围为 1 字节至 16 MiB；UTF-8 按字节计数。按账号与命名空间独立的写锁串行执行编码、滚段、完整写入、可选强刷和索引发布。新段通过 `CREATE_NEW` 原子占用；首帧也可能半写，因此不会把文件存在视为写入完成。写入 I/O 错误后实例拒绝继续追加，应先恢复介质并重新打开，避免在未知半帧后盲写。

同一主键最新写入覆盖，先移除旧类别和标签索引。时间倒序，时间相同时后写优先。超限淘汰最旧记录。`query(category, tags, offset, limit)` 选择最小有序索引再做标签交集；偏移非负，每页 1–1000。`records()` 返回同一读锁下从旧到新的不可变列表。它是有界的内存状态，不代表永久保留所有历史写入。

### 启动、坏帧和压缩

1. 有正式快照则严格校验版本、记录、SHA-256 和段水位 `throughSegment`。临时文件不是提交结果；正式快照损坏时拒绝加载，不能把它解释成空库，也不能假设旧段仍齐全。
2. 按编号升序只重放水位之后的段。检查魔数、定长字段、字节数、LF、CRC32、严格 UTF-8 和记录契约。长度或分隔符损坏时搜索下一个候选帧头，并重新验证。坏帧计入 `corruptFramesSkipped`，不补写替代记录；中间坏帧之后的有效记录仍然保留。仅截断最后一个有效帧之后的无效尾部并强刷。无法分辨边界的连续碎片按一次失同步计数，不能由碎片推断原写入次数。
3. `compact()` 在写锁中按稳定顺序写 `snapshot.json.tmp`，内容含水位、压缩次数和记录。摘要覆盖版本化首行及所有记录行（包括 LF）。强刷临时文件，使用同目录 `ATOMIC_MOVE + REPLACE_EXISTING` 提交，**之后**才删除水位及以前的旧段。若进程在替换与删除之间中止，重启忽略旧段。未初始化的空库压缩不创建快照。累计有效 WAL 帧达到 `max(256, 2 × maxRetained)` 后，下一次追加前触发压缩。更新或淘汰并非磁盘安全擦除。
4. `exportConsistentSnapshot(targetFile)` 以读锁固定当前状态，原子导出按时间从旧到新的 JSON 数组，返回**整个目标文件**的 SHA-256（小写十六进制）。不含运行时计数或导出时间；同一状态下压缩前后字节一致。导出与检查点不是同一格式。调用者须使用受信的独立目标，不能写到受管账号目录。它只覆盖一个已初始化的命名空间，不是全站一致备份，也不是带密钥的签名。

### v1 数据兼容

- 仅有 `traces.jsonl` 时仍直接读旧文件，无须为查询迁移或创建 WAL。首次写入先将校验、脱敏后的旧记录整体原子写成检查点，再追加新帧，最后原子更新兼容文件。旧记录未经本轮写入时，不在 WAL 热导出或 WAL 健康计数中。
- 有 WAL 后以 WAL 为准，不能让旧投影覆盖更新、复活坏帧或复活已淘汰记录。兼容文件存在时仍按旧契约校验，格式损坏或账号不符时读请求失败关闭；文件缺失可从 WAL 重启。WAL 与兼容文件**不是双文件事务**，中断后投影可能滞后，下一次成功写入会刷新。恢复时不要把旧投影当作完整历史。
- `listTraces` 仍默认 50、上限 200；飞轮、模拟器与既有分析窗口保持最近 200 条。`queryTraces` 在更大的保留集上过滤、求总数与分面，单页仍最多 200，使用 `offset=200` 等访问后续页。`getTrace` 按主键定位。原有 Span/模型/任务/计数字段白名单同时用于新记录与落盘重读；不采集正文、图片、工具参数或异常文本。

## 2. 执行管线与事件

`AgentExecutionPipeline` 默认三项，额外的 Spring `ExecutionInterceptor` Bean 按 `(order, id)` 升序合并，拒绝重复 ID。每次执行使用独立 `PipelineContext`；只携带已校验的账号、请求/Trace 关联 ID 和工作区/阶段枚举，不传入提示词。

| 顺序 | 拦截器 | 默认行为 |
| ---: | --- | --- |
| 10 | `trace-correlation` | 绑定有效关联 ID，发布 `PIPELINE_START` / `PIPELINE_END`，退出时恢复上层 MDC |
| 20 | `security-policy-hook` | 无策略 Bean 时 `ALLOW`，只发布审计枚举；可接 `SecurityPolicyHookInterceptor.Policy`，不替代现有 PII、审批或预算检查 |
| 90 | `telemetry-audit` | 用单调时钟测量所包围的阶段，失败只发固定分类，不附带异常消息或栈 |

`before` 依次入栈；`ALLOW` 才继续。`BLOCK`、`SHORT_CIRCUIT` 发布相应事件并跳过目标与剩余钩子；已进入的钩子（含作出决策者）按逆序走 `after`。正常返回的 `Result.value` 是动作结果，短路载荷在 `Result.decision.payload`，不会写入事件。动作或钩子抛错时，未退出的钩子逆序 `onError`，保留原异常，清理错误作为 suppressed 异常。策略阻断不等于动作异常。只对已启用且有账号上下文的路由挂接；原先路由器的可恢复错误仍按原约定回退，`ROUTE_DECISION` 单独标记回退。后续模型计量生成自己的 Trace ID，通过 requestId 关联，不假定每个路由对应唯一模型调用。

`AgentRuntimeEvent` 是不可变记录。标识符仅允许网关格式或 UUID；工作区、阶段、事件类型、状态用枚举。`metrics` 只拷贝固定名的有界数值、布尔值与指定枚举。自由文本、嵌套对象、非有限值、决策原因和用户输入一律不进环。`AgentEventBus` 先更新账号环，再在环锁外同步遍历 `CopyOnWriteArrayList`；每个订阅者独立捕获并计错，后续订阅者继续。`Subscription.close()` 可撤销订阅。订阅者是受信的进程内代码，仍应快速返回；异常隔离不意味着超时隔离、跨进程投递、持久化或全局顺序。

## 3. 自检和边界

`GET /api/ai/architecture/status` 使用已有 `/api` Servlet 上下文。只从 `UserContext` 取账号，匿名（含无令牌的本地开发回退）返回 401；存储不可读返回通用 503。响应禁止缓存。`schemaVersion` 为 `yangbin-arch-v2`，另含：

- `interceptors`：按执行顺序的 ID 与顺序号。扩展 ID 使用位置别名，避免把插件自由文本透出。
- `eventBus`：当前账号 `publishedCount`、`subscriberErrorCount`、`retainedOwners`（0 或 1）及进程订阅数 `subscriberCount`。全局统计只留在进程内。
- `storage`：当前账号已注册命名空间的段数、有效帧数、跳过坏帧数、压缩次数、总字节和保留记录数。`loadedFrames` 是本实例重放及追加的有效帧，快照行不重复计入；坏帧计数也按实例统计。压缩次数随检查点保存（含旧记录迁入）。总字节仅计算正式快照和段，不含旧投影。冷账号首次打开会执行正常恢复；状态不是逐次离线全盘验签。
- `capabilities`：当前引擎、同步策略、段目标、事件环容量、管线与钩子状态。不包含路径、密钥、事件、业务对象、账号名单或其他账号流量。

**适用范围**：单 JVM、同一目录一个注册表写者、本地可信文件系统。不是跨进程文件锁、分布式共识、复制或多命名空间事务。要求文件系统支持同目录原子移动；不支持时不退化为非原子覆盖。Windows 的 JDK 目录通道不能像普通文件一样强刷，不承诺所有磁盘和控制器在物理断电时都能持久化目录元数据。CRC 和 SHA-256 用于检查损坏，不提供对抗主动篡改的认证。账号数量与进程内缓存总量仍需由部署规模控制。

离线回归入口：`WalSegmentedStoreTest`、`AgentExecutionPipelineAndBusTest` 及原有 Trace、治理、模拟器、PII、Work DAG、HMMEM 测试。故障注入使用临时目录中的字节翻转、截断、遗留段和受控异常，不等同于生产断电演练或模型评测。
