<div align="center">

<img src="docs/images/hero-banner.svg" alt="Yangbin AI Agent v1.1.0 Flagship Banner" width="100%" />

<br/>

**简体中文** · [English](README_EN.md) · [v2.0.0 技术报告](docs/TECH_REPORT.md) · [独立算法复现包 `algo/`](algo/README.md) · [在线交互回放 `/demo` (免登录)](https://bstronger1.github.io/yangbin-demo/) · [线上体验](https://www.yangbinai.homes/) · [架构全景](docs/ARCHITECTURE-V2.md) · [快速启动](#-3-分钟快速上手)

[![Build](https://github.com/BStronger1/yangbin-ai-agent/actions/workflows/build.yml/badge.svg)](https://github.com/BStronger1/yangbin-ai-agent/actions/workflows/build.yml)
![Java 21+](https://img.shields.io/badge/Java-21%2B%20%7C%20Spring%20AI%201.0-007396?logo=openjdk&logoColor=white)
![PyTorch 2.6 + C++17](https://img.shields.io/badge/Algorithm-PyTorch%20%2B%20C%2B%2B17%20CSR-ea580c)
![Vue 3](https://img.shields.io/badge/Vue-3.5%20%7C%20Vite%208-42b883?logo=vuedotjs&logoColor=white)
![Node 24](https://img.shields.io/badge/Node-24%20%7C%20pi%20SDK-339933?logo=nodedotjs&logoColor=white)
![Python 3.12](https://img.shields.io/badge/Python-3.12%20%7C%20Zero%20New%20Deps-3776ab?logo=python&logoColor=white)
![Doctor](https://img.shields.io/badge/Doctor-14%2F14%20PASS-2563eb)

</div>

> **v2.0.0 算法与工程全栈升级**：在 `v1.1.0` 全栈工程基座之上，新增 **Knowledge × Capability 双图谱异构 GNN 检索（`QueryConditionedHetGAT`） · 拉格朗日凸预算剪枝 · 0.62M 蒸馏抽取器 · 12 动作 Joint GRPO-Exact v2 + 校准期望效用解码 · 神经级联门控 · 百万边 C++17 CSR 引擎（`2.61 ms` P95，19.76× vs NumPy） · 多模态双图谱路由**，并提供一键离线复现 `python -B algo/reproduce_all.py --quick`。

---

## 🧠 `v2.0.0` 核心算法升级（R01–R18 · [中文技术报告](docs/TECH_REPORT.md) · [English Report](docs/TECH_REPORT_EN.md)）

| 算法域 | 核心创新 | 盲测验证与诚实边界（0 外部付费 API） | 源码 / 复现入口 |
|---|---|---|---|
| **双图谱 × PyTorch HetGAT & 凸剪枝** | Knowledge Graph（别名归并/因果桥接/时间覆写）× Capability Graph 联合建模；3 层 `QueryConditionedHetGAT` + 拉格朗日对偶坐标上升剪枝；导出 `92KB` 纯 NumPy `.npz` | Stress Heldout (`N=96`) 总体 & Causal R@3 **100%**（vs `Iter07` `50%`，旧事实 0 污染）；R07 token **−49.18%**（0 KKT 违约）；诚实保留 LoCoMo Zero-Shot `46.88% vs 51.88%` 边界 | [`docs/TECH_REPORT.md`](docs/TECH_REPORT.md) · [`tools/dual_graph_sidecar.py`](tools/dual_graph_sidecar.py) |
| **轻量蒸馏 & 12 动作 Joint GRPO-Exact v2** | `0.62M` BiGRU 多任务抽取蒸馏 + `{No-RAG, Flat, 1Hop, GNN-2Hop} × {4B, Flash, Pro}` 12 动作**零方差精确 GRPO + 温度校准 EU-Decode** + AUROC `0.957` 神经级联门控 + McNemar 飞轮 | Stage 1 Test (`n=109`)：Balanced **87.16% 通过 · 成本 −76.46%**；Quality **91.74% · 成本 −44.29%**；AUCA **0.8962** / ECE `0.0422`；蒸馏 CPU `10.96 ms/doc`（−99.997% 成本） | [`tools/dual_graph_cascade_gate.json`](tools/dual_graph_cascade_gate.json) · [`src/.../DualGraphCascadeGate.java`](src/main/java/com/yangbin/yangbinaiagent/graph/DualGraphCascadeGate.java) |
| **C++17 CSR 百万边引擎 & 多模态融合** | 零外部依赖 C++17 CSR 异构多跳传播 + RRF/Top-K 引擎（Windows `.dll` + Linux `.so` 双端验证），`ctypes` 零拷贝挂载；多模态 `VISUAL_TABLE/CHART/OCR` 路由与 `UNREADABLE` 拒答门 | **100K 节点 / 1M 边**两跳 P95 **`2.61 ms`（ctypes）/ `3.19 ms`（原生）**，**19.76× vs NumPy / 24.78×+ vs Python**；多模态准确 **100%（0 模糊幻觉 vs Cloud 2/6）**、降本 **−53.44%** | [`cpp_graph_engine/`](cpp_graph_engine/) · [`algo/reproduce_all.py`](algo/reproduce_all.py) |

<p align="center">
  <img src="docs/assets/v200-hetgat-ablation.svg" alt="v2.0.0 HetGAT Ablation and Convex Pruning" width="92%" />
  <img src="docs/assets/v200-joint-grpo-pareto.svg" alt="v2.0.0 Joint GRPO-Exact v2 Pareto Frontier" width="92%" />
  <img src="docs/assets/v200-cpp-scale-latency.svg" alt="v2.0.0 C++17 CSR Scaling Benchmark" width="92%" />
</p>

---

**简体中文** · [English](README_EN.md) · [在线交互回放 `/demo` (免登录)](https://bstronger1.github.io/yangbin-demo/) · [线上体验 (v0.5.0)](https://www.yangbinai.homes/) · [架构全景](docs/ARCHITECTURE-V2.md) · [快速启动](#-3-分钟快速上手)

> **不止是一个套壳聊天框 —— 这是一套把「执行级级联路由 · Coding Best-of-K & LSP/ACP · Artifacts 沙箱画布 · Visual DAG · 音视频 RAG 与 3-Tier HMMEM · 深度研究引擎 · Cron/HMAC 自治调度 · 跨端安全防火墙 · 在线 A/B 评测台 · 团队 RBAC 与脱敏分享 · 自研 CRC32 WAL」放进同一账号隔离体系的全栈 AI Agent 工程平台。**
>
> 👉 **[免登录零成本在线体验 `/demo` (GitHub Pages 纯静态零后端调用)](https://bstronger1.github.io/yangbin-demo/)** · 支持自带模型密钥（**BYOK**）与独立本机 CLI（`yangbin-code.mjs`）；在保持 **0 新增外部依赖** 的前提下完成 `v1.1.0` 本地工程基线（`v1.0.0` + 十轮产品能力升级 `F01–F10`）。*（说明：线上 [www.yangbinai.homes](https://www.yangbinai.homes/) 当前运行已发布 `v0.5.0`，下文严格区分本地离线验证、真机实测与生产边界。）*

<p align="center">
  <img src="docs/images/demo-walkthrough.gif" alt="Yangbin AI Agent v1.1.0 Interactive Demo Walkthrough" width="92%" />
  <br/>
  <sub>实录动图：免登录在线 <code>/demo</code> 回放实验室（Cascade / Hunk Diff / Inspector 抽屉 / HMMEM 核验 / Eval A/B / F01–F10 全景矩阵，零外部 API 请求）。</sub>
</p>

---

## ✨ 为什么值得 Star？六大核心工程亮点

| 能力域 | 核心创新与产品化落地 | 实证指标与硬边界 | 深度文档 |
|---|---|---|---|
| **1. 级联路由与推理优化** | 执行级 **Speculative Cascade**（`0.5ms` 规则质量门 + 单次有界升档）+ 64M MiniMind-3 `GRPO-Exact / EU-Decode / 2-Pass LCP` 侧车适配 + `PromptPrefixPlanner` + 三边车统一编排 | 120 题离线盲测较静态路由 **`+18.33 pp`**（McNemar `p=2.98e-6`，净省费 **`39.75%`**）；200 轮前缀复用 **`91.97%`**；三边车回环 **`228.77 RPS`** | [Iter 01](docs/V100-ITER01-CASCADE-ROUTER.md) · [Iter 03](docs/V100-ITER03-INFERENCE-OPTIM.md) |
| **2. Coding Agent 工程闭环** | 复用 pi SDK 并深度构建 **Best-of-K** 隔离并发修复、`exec-verifier-v1` 盲臂排序、**Hunk 级局部 Diff + TOCTOU SHA-256 + 隔离 Git 分支**、**6 语言符号依赖子图压缩**、不可变 Checkpoint Fork 与双视口视觉自愈 | 60 题离线修复 **`28.3% → 63.3%`**；40 文件仓 **`9,400 → 269`** 字符（压缩 **`97.14%`**）；多语言解析器 + **RAG / Skills / HTTP & Stdio MCP** 全贯通 | [Iter 02](docs/V100-ITER02-CODING-BOK.md) · [Iter 04](docs/V100-ITER04-CODING-GIT-HUNK.md) · [Iter 05](docs/V100-ITER05-CODING-CONTEXT-GRAPH.md) · [Iter 06](docs/V100-ITER06-CODING-MULTILANG-RAG.md) |
| **3. 多模态 RAG、记忆与声明核验** | 原生视觉通路（EXIF/去元数据/OpenAI & Anthropic 双协议）+ `.docx/.xlsx/PDF/HTML/代码仓` 5 MB 入库 2.0 + **HMMEM-Lite 自适应门控与冲突裁决台** + **声明级四态核验与跨文档矛盾检测** | 72 题多跳记忆 Recall@3 **`37.5% → 68.8% → 79.2%`**（旧事实 0 污染）；90 题真实 Java 声明核验幻觉 F1 **`94.87%`** / 跨文档矛盾 F1 **`88.89%`** / P95 **`1.13 ms`** | [Iter 07](docs/V100-ITER07-HMMEM-ADAPTIVE.md) · [Iter 08](docs/V100-ITER08-MULTIMODAL-DOC-INGEST.md) · [Iter 09](docs/V100-ITER09-GROUNDING-CLAIMS.md) |
| **4. 跨端安全防火墙** | Java `PiiGuardService` + Node `outbound-pii-guard.mjs` 发送前四态门控（含 `.env`/内网扩展）+ RAG/MCP 间接提示注入防火墙（`<untrusted_evidence>` 隔离转义、Markdown 外泄/零宽/Base64 解码检测） | 96 题真实跨端红队基准 **TPR `91.67%` / FPR `0.00%` / F1 `95.65%` / P95 `0.36 ms`**（诚实保留 4 例隐晦语义绕过）；Java↔Node PII 规则 **`24/24 (100%)`** 一致 | [Iter 10](docs/V100-ITER10-SECURITY-FIREWALL.md) |
| **5. 在线 A/B 评测与混沌韧性** | **Eval Studio**（WAL 不可变 SHA-256 冻结集 + 1000 次 Paired Bootstrap 95% CI + 精确双侧 McNemar 门禁 `PROMOTE/REJECT`）+ 6 类混沌不变量与纯标准库 `chaos_bench.py` | 混沌测试**实证复现并修复**了 EventBus 慢订阅阻塞与 SSE 上游预取背压；32 线程 USD 预算争抢 **0 超扣 / 0 重复计费**；全栈 SHA-256 备份恢复 CLI | [Iter 11](docs/V100-ITER11-EVAL-STUDIO.md) · [Iter 12](docs/V100-ITER12-CHAOS-RESILIENCE.md) |
| **6. Work DAG 2.0 与一线体验** | 有界并行 **Work DAG**（自定义模板 + **节点级人工审阅 HITL 上游 0 重跑恢复** + `.md/.docx/.pdf` 导出）+ `Ctrl/Cmd+K` 全局命令面板 + 四标签右侧 Inspector + **免登录 `/demo`** + 桌面端 CRC32 日志 | Real Chrome `1440 / 1280 / 390 px` 三视口全通过（0 页面错 / 0 控制台错 / 0 横向溢出）；桌面端 Node 回归 **`42/42 PASS`** | [Iter 13](docs/V100-ITER13-WORK-DAG-HITL-MCP.md) · [Iter 14](docs/V100-ITER14-UX-DESKTOP-V100.md) |

---

## 🚀 `v1.1.0` 十轮产品能力升级（F01–F10 · 全端实测闭环）

| 轮次 | 核心模块 | 关键工程实现与默认安全边界 | 离线回归与 Real Chrome 证据 |
|---|---|---|---|
| **F01** | **Artifacts CSP 沙箱画布** | 对话侧栏 `iframe`（`sandbox="allow-scripts"`，零父 DOM 访问）实时预览 HTML/SVG/Mermaid/ECharts，支持版本历史、逐行 Diff 与局部 Hunk 修订 | `ArtifactCanvasServiceTest` 2/2 · `artifacts-canvas` 1440+390 PASS |
| **F02** | **Visual DAG Editor** | 可视化 Work DAG 拖拽画布、节点级模型/预算/HITL 检查点配置，`.yangbin-workflow.json` 拓扑无环校验与导出导入 | `VisualDagBundleTest` 1/1 · `visual-dag-builder` 1440+390 PASS |
| **F03** | **Voice & AV Timestamp RAG** | `VoiceService`（`app.voice.enabled=false`）+ `.srt/.vtt/.lrc` 字幕/WAV 时长解析入库，知识检索直接输出 `[mm:ss-mm:ss]` 时间戳锚点 | `VoiceAndTimestampRagTest` 2/2 · `voice-av-rag` 1440+390 PASS |
| **F04** | **Browser Use Agent + HITL** | `BrowserActionPolicy`（SSRF 白名单）+ Node Playwright DOM 交互框标注、表单填充与敏感提交人工暂停门禁（`app.browser-agent.enabled=false`） | `BrowserActionAgentTest` 2/2 · `browser-action-runner` 2/2 · Chrome PASS |
| **F05** | **Deep Research 引擎** | 有界研究树、多源矛盾矩阵、`ClaimGroundingVerifier` 声明交叉核验及 POI `.docx` / iText 9 `.pdf` 一键导出 | `DeepResearchEngineTest` PASS · `deep-research` 1440+390 PASS |
| **F06** | **Cron & HMAC 自治调度** | 5 字段 Cron 预测、HMAC-SHA256 防重放 Webhook、单次 USD 预算熔断与死信队列重放（`app.scheduler.enabled=false`） | `AutonomousSchedulerTest` PASS · `autonomous-scheduler` 1440+390 PASS |
| **F07** | **Stdio LSP 桥 & PR 审查** | 白名单 Stdio JSON-RPC 2.0 LSP 桥接（无服务回退至符号图）+ Hunk 级代码审查与 Issue→Draft PR 工作流（零自动推送） | `CodingPrReviewServiceTest` · `lsp-bridge`/`pr-workflow` 5/5 PASS |
| **F08** | **3-Tier HMMEM & Vault** | `Session / Project / Global Persona` 三层晋升/置顶、交互式 SVG 图谱及 PiiGuard 脱敏 Obsidian / JSON-LD 导出 | `HmmemHierarchyAndVaultTest` · `hmmem-graph-studio` 1440+390 PASS |
| **F09** | **IDE ACP & IM Bot 网关** | `yangbin-code acp` Stdio 协议 + `vscode-manifest.json`；飞书/钉钉/Telegram HMAC 防重放与提示注入隔离网关（`app.channels.enabled=false`） | `ChannelBotGatewayTest` 2/2 · `acp-server.test.mjs` 2/2 PASS |
| **F10** | **Team RBAC & 脱敏分享** | `OWNER / EDITOR / VIEWER` 租户隔离、共享每日 USD 配额池、PII 脱敏只读 `/s/:token` 链接生成、过期与即时撤销 | `TeamSpaceRbacAndSnapshotTest` 2/2 · `team-rbac-snapshot` 1440+390 PASS |

<table>
  <tr>
    <td width="50%">
      <img src="docs/images/showcase/v110-artifacts-canvas.png" alt="F01 Artifacts CSP Sandbox Canvas" width="100%" />
      <p align="center"><b>F01 · Live Artifacts CSP 沙箱画布（iframe 预览 + 局部修订）</b></p>
    </td>
    <td width="50%">
      <img src="docs/images/showcase/v110-visual-dag.png" alt="F02 Visual Work DAG Builder" width="100%" />
      <p align="center"><b>F02 · Visual DAG 拖拽编排与 .yangbin-workflow.json 导出</b></p>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <img src="docs/images/showcase/v110-deep-research.png" alt="F05 Deep Research & Grounding Matrix" width="100%" />
      <p align="center"><b>F05 · Deep Research 有界研究树、证据矩阵与 Word/PDF 导出</b></p>
    </td>
    <td width="50%">
      <img src="docs/images/showcase/v110-hmmem-studio.png" alt="F08 3-Tier HMMEM Graph Studio" width="100%" />
      <p align="center"><b>F08 · 三层 HMMEM 图谱工作室与 Obsidian / JSON-LD 导出</b></p>
    </td>
  </tr>
</table>

---

## 🖼️ 真实产品界面一览（Real Chrome 1440px 实拍）

> 以下全部截图均由真实 Chrome 在离线生产构建产物下实拍并经视觉审校，零外部调用、零隐私泄露。

<table>
  <tr>
    <td width="50%">
      <img src="docs/images/showcase/demo-repair-inspector.png" alt="Speculative Cascade, Best-of-K & Inspector Drawer" width="100%" />
      <p align="center"><b>免登录 /demo · 级联路由 + Best-of-K + 暗色 Hunk Diff &amp; 右侧 Inspector</b></p>
    </td>
    <td width="50%">
      <img src="docs/images/showcase/demo-memory-grounding.png" alt="HMMEM Adaptive Gate & Claim-Level Grounding" width="100%" />
      <p align="center"><b>HMMEM 自适应门控（causalMultiHop）与四态声明级事实核验</b></p>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <img src="docs/images/showcase/eval-studio-ab.png" alt="Eval Studio A/B Replay with Bootstrap CI and McNemar" width="100%" />
      <p align="center"><b>Eval Studio 在线 A/B 回放台 · Paired Bootstrap 95% CI &amp; McNemar 门禁</b></p>
    </td>
    <td width="50%">
      <img src="docs/images/showcase/hmmem-conflict-workbench.png" alt="HMMEM Side-by-Side Conflict Resolution Workbench" width="100%" />
      <p align="center"><b>HMMEM 冲突证据并排裁决台（双版本乐观锁 + 409 刷新防护）</b></p>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <img src="docs/images/showcase/work-dag-hitl.png" alt="Work DAG 2.0 Node-Level HITL Review & Word/PDF Export" width="100%" />
      <p align="center"><b>Work DAG 2.0 节点级 HITL 人工修订（上游 0 重跑）与 Word / PDF 导出</b></p>
    </td>
    <td width="50%">
      <img src="docs/images/showcase/command-palette.png" alt="Global Ctrl+K Command Palette" width="100%" />
      <p align="center"><b>全局 Ctrl/Cmd+K 模糊命令面板与渐进式工作台导航</b></p>
    </td>
  </tr>
</table>

---

## 📊 消融基准与全端验证成绩单

<p align="center">
  <img src="docs/images/benchmarks-overview.svg" alt="Yangbin AI Agent v1.0.0 Verified Benchmarks Dashboard" width="100%" />
</p>

### 全端去重离线回归汇总（`v1.1.0` 本地基线，0 新增依赖，0 付费 API）

| 验证维度 | 环境与覆盖范围 | 实测结果 | 诚实边界与跳过说明 |
|---|---|---|---|
| **Java 22 后端** | 离线 Maven 去重（排除需实时密钥/私有实验的 2 类） | **1,186 / 1,187 PASS**（0 失败 / 0 错误） | 1 项预期 Windows 平台跳过（`CodingLocalFilesEndToEndTest`） |
| **Node 24 Coding** | 全部 `coding-agent/test/*.test.mjs` + `tests/*.test.mjs`（并发 2） | **531 / 536 PASS**（0 失败） | 5 项预期 Windows 跳过（Linux `bubblewrap` 沙箱隔离仅在 Linux 实测） |
| **Node 24 Desktop** | 全部 7 份 `desktop/tests/*.test.mjs`（含 CRC32 操作日志） | **42 / 42 PASS**（0 失败 / 0 跳过） | 本地 headless 与策略桥接回归，非 Electron 签名安装包 |
| **Python 3.12 工具与网关** | `tools/` (110) + `tools/evaluation/` (86) + `deploy/turing/` (133/135) | **329 PASS**（0 失败） | 2 项预期 Windows POSIX 跳过（`deploy/turing`） |
| **前端构建 & Real Chrome** | Vite 8 生产与独立 Demo 构建 + 12 套件真实 Chrome 多视口回归 | **12 / 12 套件 PASS** | 含独立纯静态 `/demo` 与 F01–F10 界面（本地夹具，不等价实时模型） |
| **体检与安全扫描** | [yangbin_doctor.py](tools/yangbin_doctor.py) + [yangbin_backup.py](tools/yangbin_backup.py) 演练 | **14 / 14 PASS**（`WARN=0, FAIL=0`） | 9/9 依赖清单零改动；公开源码脱敏扫描通过 |

> **诚实口径声明**：SWE-bench 500 题（`66.4% → 73.2% → 79.4%`、4 未知仓 `79.4%`）、64M `GRPO-Exact`（盲测 `94.5%` / 2-Pass LCP `21ms`）与 A5000 `Qwen2.5-VL-7B-AWQ`（TTFT `132ms` / 32 份纯视觉 Recall@5 `96.9%`）为独立研究侧车真机实验；`Speculative Cascade` / `Best-of-K` / `HMMEM-Lite` / `ClaimGrounding` / 红队防火墙基准为 `v1.0.0` 离线确定性评估，全部保留具体漏检/误判负例（如红队 4 条 `known_evasion`、声明核验 8 例同义改写/隐式矛盾、符号图动态反射漏检），**不冒充真实云端账单或生产 SLA**。

---

## 🚀 3 分钟快速上手

环境要求：**Java 21+、Maven 3.9+、Node ≥ 22.19、Python ≥ 3.10**（无需 PostgreSQL、Redis、Ollama 或 GPU 即可启动基础工作台与免登录 `/demo`）。

### 1. 一键本地构建与启动
```bash
git clone https://github.com/BStronger1/yangbin-ai-agent.git
cd yangbin-ai-agent

python -m venv .venv
# Linux/macOS: source .venv/bin/activate
# Windows PowerShell: .venv\Scripts\Activate.ps1
python -m pip install -r deploy/turing/requirements.txt
python tools/run_local.py --build
```
- **免登录零成本体验**：无需启动服务即可访问公开托管静态版 **[bstronger1.github.io/yangbin-demo](https://bstronger1.github.io/yangbin-demo/)**，或本地启动后访问 **`http://127.0.0.1:18825/demo`**，零 API 密钥、零外部请求体验核心工程场景、右侧 4 标签 Inspector、F01–F10 Matrix 与 `Ctrl/Cmd+K` 命令面板。
- **完整工作台**：访问 **`http://127.0.0.1:18825/assistant?mode=chat`**（默认账号 `admin`），在 `/settings` 配置个人模型密钥（BYOK）。

### 2. 免模型本机 CLI & 工程自检（0 费用）
```bash
# 跨文件符号依赖图、代码检索与受控 Git 检查（无需模型密钥）
node coding-agent/bin/yangbin-code.mjs doctor .
node coding-agent/bin/yangbin-code.mjs map .
node coding-agent/bin/yangbin-code.mjs graph src/main/java --budget 4000
node coding-agent/bin/yangbin-code.mjs search "ClaimGroundingVerifier" .

# 只读全栈离线体检（14 项含安全默认值与公开源码脱敏扫描）
python tools/yangbin_doctor.py
```

---

## 🏗️ 全景架构

<p align="center">
  <img src="docs/images/architecture-overview.svg" alt="Yangbin AI Agent v1.0.0 技术架构全景" width="100%" />
</p>

架构图由纯标准库脚本 [tools/generate_architecture.py](tools/generate_architecture.py) 自动生成（Hero 与基准图由 [tools/generate_showcase_assets.py](tools/generate_showcase_assets.py) 生成，零远程字体与外链）。核心请求链为 **Vue 3 → Python/aiohttp 账号网关 → Spring Boot 3 / Spring AI 1.0 → Node 24 / pi SDK**。

---

## 🔍 深入工程细节与安全边界（点击展开）

<details>
<summary><b>1. 架构底座与核心模块索引（Round 0 + Wave 1–14 + Iter 01–14）</b></summary>

| 层次 / 目录 | 核心职责与入口 |
|---|---|
| [src/main/java](src/main/java) | Spring Boot 业务、CRC32 WAL (`storage/`)、EventBus 管线 (`runtime/`)、Speculative Cascade (`router/`)、前缀与 SLA (`inference/`)、多模态/Office 入库与声明核验 (`rag/`)、HMMEM-Lite (`memory/`)、PII 与注入防火墙 (`security/`)、Eval Studio (`eval/`)、Work DAG HITL (`work/`) |
| [coding-agent](coding-agent) | 固定版本 pi SDK 适配、Best-of-K、Hunk Diff、6 语言符号图、Checkpoint Fork、多语言解析、Stdio/HTTP MCP 桥接、发送前 PII 门控、视觉自愈、策略引擎与 CLI ([yangbin-code.mjs](coding-agent/bin/yangbin-code.mjs)) |
| [yangbin-ai-agent-frontend](yangbin-ai-agent-frontend) | Vue 3 + Vite 8 工作台、真增量 SSE、Eval Studio 卡片、Hunk 审阅、冲突裁决台、DAG HITL、全局命令面板、右侧 Inspector 抽屉与免登录 `/demo` |
| [deploy/turing](deploy/turing) | Python/aiohttp 账号会话、CSRF、SQLite、静态资源与流式代理网关 |
| [desktop](desktop) / [ios](ios) | Windows 桌面客户端（含 `operation-journal.mjs` CRC32 持久操作日志）与 iOS 工程 |
| [tools](tools) | [run_local.py](tools/run_local.py) 启动器 · [yangbin_doctor.py](tools/yangbin_doctor.py) 体检 · [yangbin_backup.py](tools/yangbin_backup.py) SHA-256 原子备份 · [sidecar_launcher.py](tools/sidecar_launcher.py) 边车编排 · [chaos_bench.py](tools/chaos_bench.py) 混沌压测 |

![账号私有模型设置示例](docs/images/model-settings.png)

</details>

<details>
<summary><b>2. 默认关闭的高风险 / 可选扩展清单（Fail-Closed 安全设计）</b></summary>

所有外部推理、命令执行、自动写入与回环访问在源码默认值中均保持**显式关闭**（可通过环境变量或管理员配置按需开启）：

| 能力 | 默认值 / 启用边界 |
|---|---|
| Coding 运行时与 Shell | `app.coding.enabled=false`；`app.coding.shell-enabled=false`（开启后仍强制要求 Linux `bubblewrap` 隔离，不可用则 fail-closed 绝不回退宿主 shell） |
| 文本 / 多模态 / 级联路由 | `app.router.enabled=false`、`app.router.multimodal-enabled=false`、`cascadeEnabled=false`；金丝雀名单默认为空 |
| 发送前 PII 门控与 USD 熔断 | `app.security.pii-guard.outbound-enabled=false`（模式 `off/audit/redact/block`）；`app.governance.daily-usd-cap=0` |
| 本地/云 RAG 与文档边车 | `app.rag.enabled=false`、`app.rag.cloud-enabled=false`；解析边车、OCR、外部重排默认空 |
| 外部 MCP 与动态视觉预览 | `app.mcp.allow-loopback=false`（外部工具必须显式保存至 `allowedTools` 白名单且密钥经 AES-256-GCM 加密）；`app.coding.visual.dynamic-enabled=false` |
| 项目记忆自动提取与扩展工具 | 项目 `autoExtract=false`；`app.tools.extended-enabled=false`、`app.tools.terminal-enabled=false` |

配置源码：[application.yml](src/main/resources/application.yml) · [application-prod.yml](src/main/resources/application-prod.yml) · [RouterProperties.java](src/main/java/com/yangbin/yangbinaiagent/router/RouterProperties.java) · [PiiGuardService.java](src/main/java/com/yangbin/yangbinaiagent/security/PiiGuardService.java)

</details>

<details>
<summary><b>3. SHA-256 安全备份、恢复演练与 CI 工作流</b></summary>

```bash
python tools/yangbin_backup.py backup --data-dir tmp --out target/yangbin-data.tar.gz --json
python tools/yangbin_backup.py verify --archive target/yangbin-data.tar.gz --json
python tools/yangbin_backup.py restore --archive target/yangbin-data.tar.gz --target-dir target/restore-rehearsal --dry-run --json
```
自动排除 `.env` / `*master-key*` / `*.pem` / `*.key` 与缓存锁文件，拒绝路径穿越与符号链接成员，先同目录写临时包再原子替换，支持零写入干跑与非空目标保护。

- 公开 CI：[主验证工作流](.github/workflows/build.yml)（覆盖 Java / Node / Desktop / Python / Real Chrome 全链路离线回归）· [历史冻结快照手动审计](.github/workflows/historical-frozen-audit.yml)
- 运维与指南：[工作空间](docs/WORKSPACES.md) · [模型设置](docs/MODEL-SETTINGS.md) · [本机项目](docs/LOCAL-PROJECTS.md) · [运行治理](docs/PRODUCTION-GOVERNANCE.md) · [自行部署](docs/SELF-HOSTING.md) · [贡献指南](CONTRIBUTING.md)

</details>

<details>
<summary><b>4. 完整专项技术文档导航（Wave 1–13 &amp; v1.0.0 Round 0 / Iter 01–14）</b></summary>

- **v1.0.0 架构与迭代**：[Round 0 架构升级](docs/ARCHITECTURE-V2.md) · [Iter 01 级联路由](docs/V100-ITER01-CASCADE-ROUTER.md) · [Iter 02 Best-of-K](docs/V100-ITER02-CODING-BOK.md) · [Iter 03 前缀缓存与边车](docs/V100-ITER03-INFERENCE-OPTIM.md) · [Iter 04 Hunk Diff](docs/V100-ITER04-CODING-GIT-HUNK.md) · [Iter 05 符号图与 Fork](docs/V100-ITER05-CODING-CONTEXT-GRAPH.md) · [Iter 06 多语言验证与 Hybrid RAG](docs/V100-ITER06-CODING-MULTILANG-RAG.md) · [Iter 07 HMMEM 自适应门控](docs/V100-ITER07-HMMEM-ADAPTIVE.md) · [Iter 08 多模态入库 2.0](docs/V100-ITER08-MULTIMODAL-DOC-INGEST.md) · [Iter 09 声明级核验](docs/V100-ITER09-GROUNDING-CLAIMS.md) · [Iter 10 安全防火墙](docs/V100-ITER10-SECURITY-FIREWALL.md) · [Iter 11 Eval Studio](docs/V100-ITER11-EVAL-STUDIO.md) · [Iter 12 混沌韧性](docs/V100-ITER12-CHAOS-RESILIENCE.md) · [Iter 13 Work DAG HITL &amp; Stdio MCP](docs/V100-ITER13-WORK-DAG-HITL-MCP.md) · [Iter 14 渐进式 UI 与桌面日志](docs/V100-ITER14-UX-DESKTOP-V100.md)
- **历史基线文档**：[Wave 1](docs/WAVE1-VERIFY-PROD-001.md) · [Wave 2](docs/WAVE2-CITATION-PII-001.md) · [Wave 3](docs/WAVE3-FLYWHEEL-001.md) · [Wave 4](docs/WAVE4-STREAM-CTX-001.md) · [Wave 5](docs/WAVE5-VISUAL-DYNAMIC-001.md) · [Wave 7](docs/WAVE7-MULTI-AGENT-DAG-001.md) · [Wave 8](docs/WAVE8-OBS-QUERY-001.md) · [Wave 9](docs/WAVE9-CODING-MCP-BRIDGE-001.md) · [Wave 10](docs/WAVE10-V070-SKILLS-FINAL-001.md) · [Wave 11](docs/WAVE11-MEMORY-CONSOLIDATE-001.md) · [Wave 12](docs/WAVE12-WORK-DAG-REALTIME-001.md) · [Wave 13](docs/WAVE13-CODING-POLICY-SIM-001.md)

</details>

---

## 📜 来源与许可

本项目最初基于 [liyupi/yu-ai-agent](https://github.com/liyupi/yu-ai-agent) 课程框架扩展演进；账号体系、BYOK、多模态通路、路由/验证/记忆/安全/评测/WAL 底座等为个人工程扩展，**pi SDK 提供的底层模型工具循环与会话能力不归为本项目从零实现**。依赖清单见 [pom.xml](pom.xml)、[前端 package.json](yangbin-ai-agent-frontend/package.json) 与 [Coding package.json](coding-agent/package.json)。

详情请参阅 [NOTICE.md](NOTICE.md)、[LICENSING.md](LICENSING.md) 与 [coding-agent/PI-LICENSE](coding-agent/PI-LICENSE)。欢迎通过 Issue / PR 交流（请勿附带任何密钥、私有会话或账号凭据）。
