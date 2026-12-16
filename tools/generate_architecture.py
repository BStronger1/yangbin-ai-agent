"""Generate the v1.0.0 architecture overview with the Python standard library.

Run from any directory: python tools/generate_architecture.py
The review date is intentional: regeneration must not imply a new verification.
Text stays editable/searchable in SVG; no remote assets or fonts are loaded.
"""
from html import escape
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "docs/images/architecture-overview.svg"
WIDTH, HEIGHT = 1800, 3782
REVIEWED = "2026-12-17"
INK, MUTED = "#14243b", "#53647a"
BLUE, TEAL, PURPLE, AMBER = "#2261c6", "#087f82", "#7750b4", "#a56716"
parts = []


def rect(x, y, w, h, fill, stroke="none", radius=16, sw=1):
    parts.append(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{radius}" '
                 f'fill="{fill}" stroke="{stroke}" stroke-width="{sw}"/>')


def text(x, y, label, size=19, color=INK, weight=400, anchor="start", max_width=None):
    # data-max-width is checked against real browser font metrics during review.
    width_attr = f' data-max-width="{max_width}"' if max_width is not None else ""
    parts.append(f'<text x="{x}" y="{y}" font-size="{size}" fill="{color}" '
                 f'font-weight="{weight}" text-anchor="{anchor}"{width_attr}>'
                 f'{escape(label)}</text>')


def line(x1, y1, x2, y2, color="#dfe6ee"):
    parts.append(f'<path d="M{x1} {y1}L{x2} {y2}" stroke="{color}" fill="none"/>')


def panel(x, y, w, h, number, title, subtitle, color):
    rect(x, y, w, h, "#ffffff", "#dce5ef", 22)
    rect(x + 24, y + 24, 43, 43, color, radius=13)
    text(x + 45.5, y + 53, number, 22, "#ffffff", 700, "middle")
    text(x + 82, y + 53, title, 26, INK, 700, max_width=w - 110)
    text(x + 28, y + 91, subtitle, 17, MUTED, max_width=w - 56)


def block(x, y, width, heading, body, color=BLUE):
    text(x, y, heading, 21, color, 650, max_width=width)
    for i, item in enumerate(body):
        text(x, y + 31 + i * 26, item, 18, MUTED, max_width=width)


def build():
    parts.clear()
    parts.append(f'''<svg xmlns="http://www.w3.org/2000/svg" width="{WIDTH}" height="{HEIGHT}"
 viewBox="0 0 {WIDTH} {HEIGHT}" role="img" aria-labelledby="title desc">
<title id="title">Yangbin AI Agent v1.1.0 本地工程基线技术架构全景</title>
<desc id="desc">{REVIEWED} 本地实现审查。Vue 前端、Python 账号网关、Spring Boot 与 Spring AI
业务核心、复用 pi SDK 的独立 Node 编码运行时。能力域为原生多模态与图文 RAG、成本感知路由与反馈飞轮、
Coding 工程闭环、流式交互与外部 MCP、Work 受控多角色 DAG、多维 Trace 检索聚合与安全治理。
v1.0.0 在零新增依赖前提下新增 Round 0 分段 CRC32 WAL 与统一事件总线拦截器管线、Iter 01–03 级联路由/Best-of-K/前缀缓存与边车编排、
Iter 04–06 Hunk Diff/符号子图压缩/多语言验证与 Hybrid RAG、Iter 07–09 自适应 HMMEM 门控/Office 入库 2.0/声明级核验、
Iter 10–12 跨端 PII 与注入防火墙/Eval Studio A/B 门禁/混沌压测、Iter 13–14 Work DAG HITL 与 Word/PDF 导出/Stdio MCP/渐进式 Inspector 与免登录 Demo。
图中明确默认关闭的扩展和验证边界；
独立训练与评测不代表产品自动训练、自动发布或生产 SLA。</desc>
<defs>
  <linearGradient id="header" x1="0" y1="0" x2="1" y2="0">
    <stop stop-color="#eef4ff"/><stop offset="1" stop-color="#eef9f8"/>
  </linearGradient>
  <marker id="arrow" viewBox="0 0 8 8" refX="7" refY="4" markerWidth="8" markerHeight="8" orient="auto">
    <path d="M0 0L8 4L0 8" fill="none" stroke="#8d9fb5" stroke-width="1.5"/>
  </marker>
</defs>
<style>text{{font-family:"Microsoft YaHei","Noto Sans CJK SC","PingFang SC",Arial,sans-serif}}</style>
''')
    rect(0, 0, WIDTH, HEIGHT, "#f4f7fb", radius=0)
    rect(0, 0, WIDTH, 156, "url(#header)", radius=0)
    text(48, 68, "Yangbin AI Agent", 43, INK, 750)
    text(48, 112, "技术架构全景 · 可追溯的交互、检索、编码与治理", 22, MUTED)
    rect(1400, 37, 352, 70, "#ffffff", "#d6e3ee", 18)
    text(1576, 66, "v1.1.0 · 本地工程基线", 22, BLUE, 700, "middle")
    text(1576, 92, f"架构核对 {REVIEWED}", 16, MUTED, 400, "middle")

    surfaces = [
        (48, "Chat / Work", ["原生图片输入 · 资料问答 · 伙伴任务", "流式回复 · 路由升档反馈 · 受控 DAG"], BLUE),
        (624, "Coding Workspace / CLI", ["服务端项目 + 经授权的本机目录", "候选对比 · 变更审查 · 审批与视觉检查"], TEAL),
        (1200, "Knowledge / MCP / Governance", ["文档资产预览 · 外部工具白名单", "Trace 检索与聚合 · 费用预扣 · 飞轮导出"], PURPLE),
    ]
    for x, heading, body, color in surfaces:
        rect(x, 180, 552, 142, "#ffffff", "#dce5ef", 18)
        block(x + 24, 218, 504, heading, body, color)

    # Arrows communicate request flow without crossing labels or feature cards.
    for x in (324, 900, 1476):
        parts.append(f'<path d="M{x} 328V351" stroke="#8d9fb5" stroke-width="2" '
                     'marker-end="url(#arrow)" fill="none"/>')
    rect(48, 360, 1704, 122, "#e9eff8", "#d5dfed", 18)
    block(74, 399, 460, "Python / aiohttp 账号网关", ["登录会话 · CSRF · 静态资源 / 反向代理", "SQLite + 账号隔离文件持久化"], BLUE)
    line(570, 384, 570, 458, "#cbd8e8")
    block(596, 399, 610, "Spring Boot 3 / Spring AI 1.0", ["Java 21 编译目标 · 本轮 JDK 22 回归", "Chat / Work / ReAct · 模型配置 · 工具与任务管理"], BLUE)
    line(1234, 384, 1234, 458, "#cbd8e8")
    block(1260, 399, 468, "Node ≥ 22.19 / pi SDK 1.3.0", ["独立 Coding 子进程 · JSONL 宿主协议", "Vue 3 + Vite 前端 · 本轮 Node 24 回归"], TEAL)

    panel(48, 518, 836, 492, "01", "原生多模态 · 复杂文档图文 RAG", "图像输入 → 文档解析 → 证据检索 → 引用归属核验", BLUE)
    block(76, 649, 780, "VisionImageProcessor · 三路径视觉输入", [
        "EXIF 校正 / 去元数据重绘 · 1280px / 512KB 预算与 Token 估算",
        "native_vision / ocr_fallback / preview_only"], BLUE)
    block(76, 739, 780, "MultimodalDocumentParser · PDF / 图片双路径", [
        "可选解析边车 · 账号隔离预览资产 · 原子图表切块"], BLUE)
    block(76, 803, 780, "HybridRetrievalEngine · 结构化混合检索", [
        "BM25 + Dense RRF + 重排；HMMEM-Lite 为独立项目记忆图"], BLUE)
    block(76, 867, 780, "CitationVerifier · 数值与表格归属", [
        "数字篡改 + Markdown 表格 (row, col, val) 三元组核验",
        "规则核验具有弃权边界；不替代语义推理 / 任意单位换算"], BLUE)
    rect(72, 953, 788, 36, "#eff5fd", radius=9)
    text(86, 977, "默认：RAG / cloud 关闭；解析边车与 OCR / VLM 需配置。", 17, BLUE, max_width=760)

    panel(916, 518, 836, 492, "02", "成本感知路由 · 反馈进化飞轮", "产品接入与账号灰度 + 独立研究 / 训练候选流程", PURPLE)
    block(944, 649, 780, "64M MiniMind-3 · 文本 local / flash / pro", [
        "GRPO-Exact + EU-Decode + 2-Pass LCP",
        "独立模型服务适配；研究权重 / 训练流程不随产品自动执行"], PURPLE)
    block(944, 739, 780, "模态感知三级级联 · 独立多模态分类器", [
        "mm_ocr_text / mm_local_vlm / mm_cloud_vlm"], PURPLE)
    block(944, 803, 780, "账号级金丝雀 · 一键「换强模型重答」", [
        "影子 / 白名单控制 · 反馈代表用户偏好，不等同成功标签"], PURPLE)
    block(944, 867, 780, "flywheel-v1 · 脱敏导出与离线候选门禁", [
        "独立流程：可信特征 + 冻结 dev 防遗忘 / 校准 / 热点回归",
        "产物供审核；不自动训练 64M 模型、不自动切换或发布"], PURPLE)
    rect(940, 953, 788, 36, "#f4effb", radius=9)
    text(954, 977, "默认：文本路由 / 多模态路由关闭；账号金丝雀名单为空。", 17, PURPLE, max_width=760)

    panel(48, 1042, 836, 514, "03", "Coding Agent · 工程执行闭环", "复用 pi SDK 编码循环 · Java 管理身份、审批、状态与证据", TEAL)
    block(76, 1171, 780, "本机仓库导航与 CLI", [
        "repo_map / code_search / git_inspect / 审批后 git_rollback",
        "yangbin-code.mjs · doctor / map / search / git / run"], TEAL)
    block(76, 1258, 780, "exec-verifier-v1 · 跨会话封存候选对比", [
        "执行证据 + diff + 组内共识；规则分数不是正确概率"], TEAL)
    block(76, 1322, 780, "knowledge_search · 账号隔离的只读 RAG", [
        "public + 当前账号 BM25 索引 / 模态过滤；不发外部检索请求"], TEAL)
    block(76, 1386, 780, "skill_lookup · Skills 只读任务指引", [
        "读取注册技能；内容不赋权、不代替审批、不自动执行命令"], TEAL)
    block(76, 1450, 780, "ui_visual_check · 双视口前后修复核验", [
        "静态 + 受控动态预览；动态 / VLM 默认关，端口需授权"], TEAL)
    text(76, 1527, "上下文：头部 + 错误行 + 尾部；UTF-8 预算、recall 与失败证据保护。", 17, TEAL, max_width=780)

    panel(916, 1042, 836, 514, "04", "流式交互 · 开放 MCP 生态", "真实增量与可回退的事件流 · 按账号挂载外部服务", AMBER)
    block(944, 1171, 780, "Chat / Work · 真增量 SSE", [
        "流式模型逐块发布 delta · 序号去重 / 缺口快照 / 终态对齐",
        "同步适配器保留 state / done；首字可受 SDK 与脱敏边界影响"], AMBER)
    block(944, 1258, 780, "Coding · 实时持久化事件 SSE", [
        "turn_event / turn_state · 断流降级轮询 · 账号 / 项目 / 轮次隔离"], AMBER)
    block(944, 1322, 780, "ExternalMcpRegistry · Streamable HTTP", [
        "初始化 / 工具发现 / 白名单调用 · JSON / SSE · 超时与大小限制"], AMBER)
    block(944, 1386, 780, "凭据与网络边界", [
        "AES-256-GCM + 账号 AAD · SSRF / 重定向拦截 · 连接时校验",
        "凭据不回传；工具执行要求启用、已发现与已保存白名单"], AMBER)
    block(944, 1476, 780, "external_mcp_call · Coding JSONL 宿主桥接", [
        "Java 绑定账号 / 凭据；超时或取消不保证远端操作已撤销"], AMBER)
    text(944, 1540, "ask/on-risk 先审批；allow 须明确授权；白名单始终有效。", 17, AMBER, max_width=780)

    panel(48, 1588, 1704, 260, "05", "Wave 7 · Work 受控多角色 DAG", "独立并行协作入口 · 闭集角色与依赖校验 · 默认单轮 Work 路径保留", TEAL)
    block(76, 1720, 510, "有界拓扑与并发", [
        "planner → researcher / analyst → synthesizer",
        "最多 6 节点 / 2 路并发 · 账号模型准入",
        "拒绝环、悬空依赖与任意代码节点"], TEAL)
    block(642, 1720, 510, "检查点与单节点局部重试", [
        "失败节点可显式重试；复用已完成上游",
        "账号隔离检查点 · 中断取消 · 重启不重放",
        "节点真实时间投影到脱敏 Trace"], TEAL)
    block(1208, 1720, 516, "自动引用质检与有界修订", [
        "CitationVerifier 核验引用与表格归属",
        "verifier → reviser 最多一次修订并复检",
        "确定性报告不等于通用事实正确性"], TEAL)
    text(76, 1828, "远程模型取消依赖供应商响应中断；本地并发与夹具验证不代表模型质量或生产吞吐保证。", 17, MUTED, max_width=1648)

    panel(48, 1880, 1704, 400, "06", "Wave 8 · Trace 检索聚合与安全治理", "身份与请求关联贯穿 Python / Java / Node · 当前登录账号范围 · 仅保留脱敏枚举、计数和耗时", BLUE)
    columns = [
        (76, "X-Request-Id", ["跨语言请求 ID 透传", "TaskTraceStore 单任务时间线", "步骤瀑布图与失败样例导出"]),
        (494, "流式性能剖析", ["TTFT / TPOT / Router 耗时", "区分首个可发布文本与网络首字节", "本地测量不构成生产延迟承诺"]),
        (912, "PiiGuardService · Java", ["Chat / Work / Manus · 发送前扫描", "默认关 · off / audit / redact / block", "audit 放行原文；不扫描图片二进制"]),
        (1330, "ModelGovernance", ["账号在途 USD 预扣 + 并发准入", "daily-usd-cap=0，默认关闭限额", "单实例 / 已知定价估算，非账单保证"]),
    ]
    for x, heading, body in columns:
        text(x, 2012, heading, 22, BLUE, 650, max_width=392)
        for i, item in enumerate(body):
            text(x, 2049 + i * 30, item, 17, MUTED, max_width=392)
    block(76, 2149, 510, "多维 Trace 查询与分页", [
        "状态 / 档位 / 任务 / 失败 / Span / 最小耗时",
        "白名单校验 · 匹配计数 · 旧接口兼容",
        "按真实 offsetMs 绘制并行重叠瀑布图"], BLUE)
    block(642, 2149, 510, "GovernanceAnalyticsService", [
        "档位 P50 / P95 / TTFT · 任务成功率",
        "失败根因分布 · Span 次数 / 失败 / 耗时",
        "DAG 重叠度与节约时长仅为观测估算"], BLUE)
    block(1208, 2149, 516, "脱敏诊断 CSV / JSON", [
        "CSV 危险单元格前缀转义，防公式注入",
        "analytics-v1 JSON · 完整 SHA-256 指纹",
        "不导出原文 / 提示词 / 密钥 · 非数字签名"], BLUE)
    text(76, 2260, "保留窗口内观测，不承诺生产 SLA；隔离与费用估算有适用边界，未知字段不冒充实际测量。", 17, MUTED, max_width=1648)

    panel(48, 2312, 1704, 310, "07", "Wave 11–14 · 记忆、报告、策略与恢复", "v0.8.0 本地工程基线 · 保留既有能力和权限边界 · 零新增依赖", TEAL)
    additions = [
        (76, "HMMEM-Lite · 2-Hop", [
            "两跳证据路径 · 抑制已替代事实",
            "图谱健康 / 冗余 / 过期 / 冲突候选",
            "确认 + 版本校验后归档，保留来源",
            "冲突人工核对，不自动裁定真值"], BLUE),
        (494, "Work DAG · 实时与导出", [
            "dag_state / seq · 断流回退轮询",
            "离页断连不取消任务，重试保序",
            "Markdown 正文 + 质检 / 来源附录",
            "脱敏节点账本 · 未完成状态如实保留"], TEAL),
        (912, "Coding 策略 / 路由预演", [
            ".yangbin-policy.json 只收紧权限",
            "保护路径 / 写入预算 / 强制审批",
            "留存 Trace + 冻结价格离线模拟",
            "费用 / P50 保留未知，非 SLA 承诺"], PURPLE),
        (1330, "SHA-256 安全备份 CLI", [
            "yangbin_backup.py · 标准库",
            "密钥分离 · 确定性清单 · 原子归档",
            "完整 verify → dry-run → restore",
            "非空目标保护 · 拒绝链接与穿越"], AMBER),
    ]
    for x, heading, body, color in additions:
        text(x, 2444, heading, 22, color, 650, max_width=392)
        for i, item in enumerate(body):
            text(x, 2481 + i * 30, item, 17, MUTED, max_width=392)
    text(76, 2602, "备份前停止写入以保证一致性；归档不加密，主密钥独立保管；SHA-256 是完整性校验，不是来源签名。", 17, MUTED, max_width=1648)

    panel(48, 2654, 1704, 310, "08", "v1.0.0 · Round 0 底座与 Iter 01–14 升级", "WAL 分段持久化 + 统一管线 + 级联/BoK + 声明核验 + 防火墙/Eval A/B + HITL/Demo", PURPLE)
    v100_cols = [
        (76, "底座 · 路由与加速", [
            "WalSegmentedStore CRC32 WAL",
            "AgentEventBus + 拦截器管线",
            "Speculative Cascade + 质量门",
            "PromptPrefixPlanner + 边车编排"], BLUE),
        (494, "Coding · 深度闭环", [
            "Best-of-K 隔离并行 + 盲臂评分",
            "Hunk Diff 局部合入与回滚",
            "6 语言符号图压缩 + Fork 恢复",
            "多语言解析 + Hybrid RAG / Stdio"], TEAL),
        (912, "记忆 · 入库与核验", [
            "HMMEM 自适应门控 + 冲突裁决",
            "DOCX / XLSX / HTML 批量入库",
            "ClaimGroundingVerifier 四态核验",
            "跨文档数值与极性矛盾检测"], PURPLE),
        (1330, "安全 · 评测与体验", [
            "跨端 PII + RAG/MCP 注入防火墙",
            "Eval Studio Bootstrap + McNemar",
            "chaos_bench 混沌压测与背压加固",
            "DAG HITL / Word-PDF / Demo / 日志"], AMBER),
    ]
    for x, heading, body, color in v100_cols:
        text(x, 2786, heading, 22, color, 650, max_width=392)
        for i, item in enumerate(body):
            text(x, 2823 + i * 30, item, 17, MUTED, max_width=392)
    text(76, 2944, "全套 v1.0.0 保持 0 新增外部依赖与既有默认关闭边界；离线基准、回环压测与静态 Demo 均不等价于线上模型准确率或 SLA。", 17, MUTED, max_width=1648)

    panel(48, 2996, 1704, 310, "09", "v1.1.0 · 十轮全场景能力闭环 (F01–F10)", "Artifacts 画布 · Visual DAG · 语音/音视频 RAG · Browser Agent · Deep Research · 调度 · LSP/ACP · 团队分享", BLUE)
    v110_cols = [
        (76, "画布与编排 · F01–F02", [
            "Artifacts CSP 沙箱 + Hunk 修订",
            ".yangbin-workflow.json 校验导出",
            "拖拽有向无环图 + 节点 HITL",
            "统一 WAL 分段持久 & 版本回溯"], BLUE),
        (494, "多模态与研究 · F03–F05", [
            ".srt/.vtt/.lrc 时间戳字幕 RAG",
            "SSRF 白名单 DOM Box 浏览器",
            "有界研究树 + 跨源矛盾核验",
            "Word (.docx) / PDF 一键导出"], TEAL),
        (912, "自治、编码与记忆 · F06–F08", [
            "5 字段 Cron + HMAC + DLQ 重放",
            "Stdio LSP 桥接 & Issue->PR 草案",
            "Session/Project/Global 3-Tier",
            "Obsidian Vault / JSON-LD 导出"], PURPLE),
        (1330, "生态与团队协作 · F09–F10", [
            "IDE JSON-RPC 2.0 ACP Stdio 桥",
            "飞书 / 钉钉 / Telegram 防重放",
            "OWNER / EDITOR / VIEWER RBAC",
            "PII 自动脱敏 /s/:token 快照"], AMBER),
    ]
    for x, heading, body, color in v110_cols:
        text(x, 3128, heading, 22, color, 650, max_width=392)
        for i, item in enumerate(body):
            text(x, 3165 + i * 30, item, 17, MUTED, max_width=392)
    text(76, 3286, "所有新引入高危通道（语音服务 / 浏览器操作 / 定时调度 / IM Webhook 网关）默认保持 fail-closed (false) 关闭。", 17, MUTED, max_width=1648)

    rect(48, 3338, 1704, 238, "#eaf0f8", "#d6e0ed", 20)
    text(76, 3382, "证据与交付边界", 26, INK, 700)
    block(76, 3427, 510, "工程回归", [
        "Java / Node / Python + Vite 生产构建",
        "Real Chrome + 本地回环 / 确定性夹具",
        "CI 核心回归；冻结历史审计独立手动执行"], BLUE)
    block(642, 3427, 510, "研究与真机结果", [
        "离线合成基准、真实模型实测分别报告",
        "保留版本、样本量、负例及硬件条件",
        "不把历史指标移植为本版本生产 SLA"], PURPLE)
    block(1208, 3427, 516, "运行与扩展", [
        "单实例服务基线 · 模型与边车按需配置",
        "扩展工具 / 终端 / IM 网关默认关闭",
        "公网 www.yangbinai.homes 维持 v0.5.0"], TEAL)

    line(48, 3612, 1752, 3612)
    text(48, 3652, "课程 / 上游基础 + 个人工程扩展 · 保留 NOTICE.md 与 pi SDK 来源说明。", 20, INK, 600, max_width=1704)
    text(48, 3690, "配置与验证证据：README.md · docs/V100-ITER01–14 · target/v110-final-audit.json", 18, MUTED, max_width=1704)
    text(48, 3726, "图示反映当前源码结构与本地验证范围；不声明云端服务、外部 MCP 或任意模型始终可用。", 18, MUTED, max_width=1704)
    text(1752, 3762, "STANDARD-LIBRARY SVG  /  NO REMOTE ASSETS", 13, "#6d7d92", anchor="end")
    parts.append("</svg>\n")
    document = "\n".join(parts)
    ET.fromstring(document)  # Fail before writing if labels/markup are invalid.
    return document


if __name__ == "__main__":
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(build(), encoding="utf-8")
    print(OUT.relative_to(ROOT).as_posix())
