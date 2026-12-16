# Iter 08 · 企业级多模态文档入库 2.0

`MULTIMODAL-DOC-INGEST-001` · 2026-12-16 · v1.0.0 工作树，本地离线验证，非线上部署。

## 接口与隔离

启用 RAG 后使用 `multipart/form-data`。两个上传入口均依赖已认证的代理身份。即使开发环境未配置代理令牌，也不自动赋予上传请求管理员权限，返回 401。请求中的 `owner` 参数不能替代 `UserContext`。

| POST 路径 | 字段 | 行为 |
| --- | --- | --- |
| `/api/ai/knowledge` | `file` | 单份 DOCX、XLSX、HTML/HTM、Markdown、TXT、PDF、PNG 或 JPEG；返回文档详情与结构块。 |
| `/api/ai/knowledge/ingest/batch` | 重复的 `files` | 接收 1–30 个源码或文本文件，独立索引；返回 `documents` 摘要数组和 `skipped` 个数，不回显正文。不是仓库 URL 或 ZIP 下载接口。 |

- 文件总量按二进制计量：单文件及整批分别最多 **5 MiB（5,242,880 字节）**，包括被跳过的文件。Servlet 请求封装上限为 6 MiB，保留 multipart 开销。每账号最多 100 个上传文档。纯文本/源码另限 100,000 行。
- 只用文件名作元数据，不把客户端路径用作磁盘路径。批量允许 `src/main/Foo.java` 这样的相对路径；跳过路径穿越、`.git`、`.env*`、`*.key`、`*.pem`、未列入白名单的扩展名、空文件和疑似二进制。全部被排除则拒绝。支持 Java、Python、JS/TS、Go、Rust、C/C++、SQL、JSON、YAML、Markdown、TXT 等，完整列表见 `OfficeAndRepoIngestParser.CODE`。这不是源码中嵌入凭据的通用检测器。
- 批量先检查总量、筛选和配额，再复用单文档索引与持久化。失败时尝试清理本批已写文档；不是跨磁盘和向量库的分布式事务。成功后每份文档向原账号的 `AgentEventBus` 发布一次 `KNOWLEDGE_INGESTED`；指标仅有 `format`、`chunkCount`、`tableCount`、`durationMs`。源码格式归一为 `code`，批量耗时从本次请求开始计算。事件不含文件名、正文、工作表名或单元格值。

## 校验与解析边界

- 扩展名与声明 MIME 必须匹配。Office 使用标准 OOXML MIME，检查 ZIP 头、中央目录边界、实际解压量、包内必需部件和 XML 结构，再交给 POI。拒绝加密容器、错误格式、重复路径及 DTD。不解包到磁盘、不调整全局 POI 安全阈值。硬限制为 512 个条目、解压合计 16 MiB、XML 深度 128、30 万元素。PDF、PNG、JPEG 核对签名后复用 iText 和图片解码链路。TXT、Markdown 没有固定魔数，以严格 UTF-8、控制字符及已知异构文件头检测替代；HTML 另要求 HTML 标记开头。
- Word：按 `getBodyElements()` 顺序输出标题、段落和独立表格。`sectionHeading` 为标题路径；跨列单元格占位，内部嵌套表格跟随外表。单文档最多 10,000 个单元格；超限拒绝，不做部分引用。
- Excel：遍历全部工作表，跳过空表；每张非空表生成一个原子块。`pageNo` 是工作表序号，`sheetName` 是原表名，`rowStart`/`rowEnd` 是保留数据在原表中的行号（从 1 开始，含两端）。忽略全空行，保留列间空位。用 POI `DataFormatter` 按 US 区域和原样式输出数值、百分比等；公式不求值也不读取缓存，替换为 `[formula omitted]`，危险前缀的文本加单引号，负数仍为数值。
- Excel 限 100 张表、10 万物理单元格。每张表最多输出 1,000 行、128 列、10,000 个矩形单元格；按剩余非空表分配文本预算。超出输出限制时标记 `truncated=true`，不拆半行；表头本身无法容纳或超过硬限制时拒绝。索引元数据保留截断状态及表名、范围。截断后的证据不代表完整工作表。
- HTML：jsoup 仅解析上传的字符串，不抓取链接、图片、样式或 iframe，不执行脚本。丢弃活动内容和事件属性，排除 `hidden`、`aria-hidden`、常见内联隐藏样式和简单本地类/ID/标签隐藏规则，保留标题、可见文本与表格。处理正整数 `rowspan`、`colspan`。不模拟完整浏览器 CSS 层叠与脚本生成的布局。
- 本地结构化输出预算为 60,000 字符（含标题等开销），Word/HTML 最多 1,000 块。Office 和 HTML 不经过远程解析边车。PDF/图片沿用可选边车和 OCR；上传成功仍要求有可索引内容。

## 引用闭环与验证

首行作为 Markdown 表头，首列作为行键，分隔行为 `---`，数据中的竖线转义。`HybridRetrievalEngine` 对每个 `table` 块只建一个证据单元，正文按原策略切分。测试用内存生成的 Word/Excel 上传、落盘、重载、分块，再把同一块交给 `CitationVerifier.verify()`：正确陈述 `Alpha Accuracy 96.88%[1]` 通过；挪用 Beta 的 `93.75%` 或 Alpha Recall 的 `89.50%` 均产生 `misboundTableClaims`，而不是简单的数值缺失。仍需可辨认的行、列标签；不是对任意复杂报表或自然语言的正确性保证。

实际源码中多模态与三元组回归类分别为 `MultimodalRagTest` 和 `CitationTableTripleTest`，没有同名的 `MultimodalDocumentParserTest`、`CitationVerifierTableTripletTest`。只运行这两组回归和 `EnterpriseDocumentIngestTest`，未跑全量测试。使用 JDK 22.0.1 和现有离线 Maven 配置：

```powershell
mvn -o -s ../../tmp/yangbin-maven-settings.xml -gs target/wave1-maven-global-settings.xml '-Dtest=EnterpriseDocumentIngestTest,MultimodalRagTest,CitationTableTripleTest' test
python tools/yangbin_doctor.py --json
```

初跑时，新增的工作表默认字段进入原边车 JSON，旧协议校验导致 5 项回归失败。修复为非工作表块省略默认扩展字段，未放宽边车字段白名单。测试采用 MockMvc、模拟向量库和本机回环夹具，不代表真实模型准确率、真实代理容量或线上服务状态。结果见 `target/v100-iter08-multimodal-doc-ingest.json`。
