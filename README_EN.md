<div align="center">

<img src="docs/images/hero-banner.svg" alt="Yangbin AI Agent v1.1.0 Flagship Banner" width="100%" />

<br/>

[简体中文](README.md) · **English** · [v2.0.0 Tech Report](docs/TECH_REPORT_EN.md) · [Repro Kit `algo/`](algo/README.md) · [Interactive `/demo` (Zero-Login)](https://bstronger1.github.io/yangbin-demo/) · [Live Demo](https://www.yangbinai.homes/) · [Architecture v2](docs/ARCHITECTURE-V2.md) · [Quick Start](#-3-minute-quick-start)

[![Build](https://github.com/BStronger1/yangbin-ai-agent/actions/workflows/build.yml/badge.svg)](https://github.com/BStronger1/yangbin-ai-agent/actions/workflows/build.yml)
![Java 21+](https://img.shields.io/badge/Java-21%2B%20%7C%20Spring%20AI%201.0-007396?logo=openjdk&logoColor=white)
![PyTorch 2.6 + C++17](https://img.shields.io/badge/Algorithm-PyTorch%20%2B%20C%2B%2B17%20CSR-ea580c)
![Vue 3](https://img.shields.io/badge/Vue-3.5%20%7C%20Vite%208-42b883?logo=vuedotjs&logoColor=white)
![Node 24](https://img.shields.io/badge/Node-24%20%7C%20pi%20SDK-339933?logo=nodedotjs&logoColor=white)
![Python 3.12](https://img.shields.io/badge/Python-3.12%20%7C%20Zero%20New%20Deps-3776ab?logo=python&logoColor=white)
![Doctor](https://img.shields.io/badge/Doctor-14%2F14%20PASS-2563eb)

</div>

> **v2.0.0 Dual-Graph & Joint RL Upgrade**: Extending the `v1.1.0` full-stack engineering platform with **Knowledge × Capability Dual-Graph Heterogeneous GAT (`QueryConditionedHetGAT`) · Lagrangian Convex Budget Pruning · 0.62M Distilled KG Extractor · 12-Action Joint GRPO-Exact v2 + Temperature-Calibrated EU Decoding · Calibrated Neural Cascade Gate (`AUROC 0.957`) · C++17 CSR 100K-Node/1M-Edge Engine (`2.61 ms` P95, 19.76× vs NumPy) · Multimodal Visual Routing**. Quick offline verification: `python -B algo/reproduce_all.py --quick`.

---

## 🧠 `v2.0.0` Algorithm & Efficiency Upgrades (R01–R18 · [English Report](docs/TECH_REPORT_EN.md) · [中文报告](docs/TECH_REPORT.md))

| Track | Key Innovation | Blind Test Metrics & Honest Limits ($0 External API) | Repro Entry |
|---|---|---|---|
| **Dual-Graph × HetGAT & Convex Pruning** | Provenance KG × owner-scoped Capability Graph; 3-layer `QueryConditionedHetGAT` + Lagrangian dual coordinate ascent pruning; `92KB` pure-NumPy `.npz` sidecar | Stress Heldout (`N=96`): **100% Overall & Causal R@3** (vs `50%` Iter07, **100% Zero Old-Fact Pollution**); R07 tokens **−49.18%** (`0` KKT violations); honest LoCoMo zero-shot drop (`46.88%` vs `51.88%`) | [`docs/TECH_REPORT_EN.md`](docs/TECH_REPORT_EN.md) · [`tools/dual_graph_sidecar.py`](tools/dual_graph_sidecar.py) |
| **Distillation & 12-Action Joint GRPO-Exact v2** | `0.62M` BiGRU structured extractor + zero-variance 12-action **Joint GRPO-Exact v2 + EU Decode** + `AUROC 0.957` Neural Cascade + McNemar/Bootstrap flywheel | Stage 1 Test (`n=109`): Balanced **87.16% pass @ −76.46% cost**, Quality **91.74% @ −44.29% cost**, AUCA **0.8962**, ECE `0.0422`; CPU distillation `10.96 ms/doc` (−99.997% cost) | [`tools/dual_graph_cascade_gate.json`](tools/dual_graph_cascade_gate.json) · [`DualGraphCascadeGate.java`](src/main/java/com/yangbin/yangbinaiagent/graph/DualGraphCascadeGate.java) |
| **C++17 CSR 1M-Edge Engine & Multimodal** | Zero-dependency C++17 CSR engine (`libdualgraph.dll` / `.so`) via `ctypes` + Multimodal `VISUAL_TABLE/CHART/OCR` routing with strict `UNREADABLE` abstain guard | **100K nodes / 1M edges** P95 **`2.61 ms` (`ctypes`) / `3.19 ms` (native)** (**19.76× vs NumPy**); Multimodal **100% acc (0 blurry hallucinations vs Cloud 2/6)**, **−53.44%** cost | [`cpp_graph_engine/`](cpp_graph_engine/) · [`algo/reproduce_all.py`](algo/reproduce_all.py) |

<p align="center">
  <img src="docs/assets/v200-hetgat-ablation.svg" alt="v2.0.0 HetGAT Ablation and Convex Pruning" width="92%" />
  <img src="docs/assets/v200-joint-grpo-pareto.svg" alt="v2.0.0 Joint GRPO-Exact v2 Pareto Frontier" width="92%" />
  <img src="docs/assets/v200-cpp-scale-latency.svg" alt="v2.0.0 C++17 CSR Scaling Benchmark" width="92%" />
</p>

---

> **Far beyond a thin chat wrapper — Yangbin AI Agent is an end-to-end, account-isolated AI engineering platform uniting Speculative Cascade Routing, Best-of-K Coding Agent + LSP/ACP, Live Artifacts Sandbox, Visual DAG Builder, AV Subtitle RAG & 3-Tier HMMEM, Deep Research Engine, Cron/HMAC Scheduler, Red-Team Firewall, Eval Studio A/B CI, Team RBAC Sharing, and a self-built CRC32 WAL.**
>
> 👉 **[Try Live Zero-Login Interactive `/demo` on GitHub Pages (0 API Calls)](https://bstronger1.github.io/yangbin-demo/)** · Supports **BYOK** and standalone local CLI (`yangbin-code.mjs`) — built through **Round 0 architecture + 15 polish rounds + 10 functional upgrade rounds `F01–F10` (`v1.1.0`)** with **zero new external dependencies**. *(Note: [www.yangbinai.homes](https://www.yangbinai.homes/) serves the deployed `v0.5.0` build; offline benchmarks, real-model studies, and production limits are strictly separated below.)*

<p align="center">
  <img src="docs/images/demo-walkthrough.gif" alt="Yangbin AI Agent v1.1.0 Interactive Demo Walkthrough" width="92%" />
  <br/>
  <sub>Walkthrough capture: unauthenticated static <code>/demo</code> replay (Cascade, Hunk Diff, Inspector Drawer, HMMEM claims, Eval A/B &amp; F01–F10 matrix — zero backend requests).</sub>
</p>

---

## ✨ Why Yangbin AI Agent? Six Engineering Pillars

| Pillar | What Is Built | Verified Evidence & Honest Limits | Deep-Dive Docs |
|---|---|---|---|
| **1. Adaptive Cascade & Serving** | Execution-level **Speculative Cascade** (`0.5ms` deterministic quality gate + max-1 bounded escalation), 64M MiniMind-3 `GRPO-Exact / EU-Decode / 2-Pass LCP` sidecar protocol, `PromptPrefixPlanner`, and `sidecar_launcher.py` | `+18.33 pp` vs. static router on 120-task blind test (exact McNemar `p=2.98e-6`, `-39.75%` net cost); `91.97%` prefix reuse over 200 turns; `228.77 RPS` 3-sidecar loopback | [Iter 01](docs/V100-ITER01-CASCADE-ROUTER.md) · [Iter 03](docs/V100-ITER03-INFERENCE-OPTIM.md) |
| **2. Coding Agent Harness** | Built on pi SDK with account/workspace isolation, **Best-of-K** (`K<=3`) isolated parallel repair & arm-blind `exec-verifier-v1`, **Hunk-level Diff + TOCTOU SHA-256 + isolated Git branch/rollback**, **6-language Symbol Graph compression**, immutable Checkpoint Fork, and dual-viewport visual self-heal | `28.3% -> 63.3%` on 60-task offline repair; `9,400 -> 269` chars (`-97.14%`) on 40-file repo; multi-language failure parser + **Hybrid RRF RAG / Skills / HTTP & Stdio MCP** bridges | [Iter 02](docs/V100-ITER02-CODING-BOK.md) · [Iter 04](docs/V100-ITER04-CODING-GIT-HUNK.md) · [Iter 05](docs/V100-ITER05-CODING-CONTEXT-GRAPH.md) · [Iter 06](docs/V100-ITER06-CODING-MULTILANG-RAG.md) |
| **3. Multimodal RAG, Memory & Grounding** | Native vision pipeline (EXIF/strip-metadata, OpenAI & Anthropic protocols), `.docx/.xlsx/PDF/HTML/repo` 5 MB ingestion, **HMMEM-Lite adaptive query gate & dual-version conflict workbench**, and **Claim-Level 4-state grounding + cross-doc contradiction detection** | 72-task multi-hop Recall@3 `37.5% -> 68.8% -> 79.2%` (`100%` old-fact zero pollution); 90-task real-Java claim grounding **F1 `94.87%`**, cross-doc conflict **F1 `88.89%`**, P95 **`1.13 ms`** | [Iter 07](docs/V100-ITER07-HMMEM-ADAPTIVE.md) · [Iter 08](docs/V100-ITER08-MULTIMODAL-DOC-INGEST.md) · [Iter 09](docs/V100-ITER09-GROUNDING-CLAIMS.md) |
| **4. Cross-Stack Security Firewall** | Java `PiiGuardService` + Node `outbound-pii-guard.mjs` pre-send guard (`off/audit/redact/block` + `.env`/RFC1918 extensions) + Java RAG/MCP indirect prompt-injection firewall (`<untrusted_evidence>` delimiter escaping, Markdown exfil, zero-width & Base64 decoding) | 96-case real Java/Node red-team suite: **TPR `91.67%` / FPR `0.00%` / F1 `95.65%` / P95 `0.36 ms`** (4 subtle `known_evasion` cases honestly retained); Java-Node PII parity **`24/24 (100%)`** | [Iter 10](docs/V100-ITER10-SECURITY-FIREWALL.md) |
| **5. Statistical Eval Studio & Chaos** | **Eval Studio** (immutable SHA-256 WAL datasets + 1,000-sample Paired Bootstrap 95% CI + exact two-sided McNemar `PROMOTE / REJECT_REGRESSION` gating) + 6-invariant chaos suite & `chaos_bench.py` | Chaos testing **caught & fixed** slow EventBus subscriber blocking and unbounded SSE upstream prefetch; 32-thread USD cap race: **0 overcharge / 0 double-charge** | [Iter 11](docs/V100-ITER11-EVAL-STUDIO.md) · [Iter 12](docs/V100-ITER12-CHAOS-RESILIENCE.md) |
| **6. Work DAG 2.0 & Modern UX** | Bounded parallel **Work DAG** (custom templates + **node-level HITL human pause/edit with 0 upstream reruns** + `.md/.docx/.pdf` export), global `Ctrl/Cmd+K` Command Palette, 4-tab Inspector Drawer, zero-cost **`/demo`**, and Desktop CRC32 operation journal | Real Chrome `1440 / 1280 / 390 px` verified (**0 page errors / 0 console errors / 0 horizontal overflow**); Desktop Node tests **`42/42 PASS`** | [Iter 13](docs/V100-ITER13-WORK-DAG-HITL-MCP.md) · [Iter 14](docs/V100-ITER14-UX-DESKTOP-V100.md) |

---

## 🚀 `v1.1.0` Ten Functional Upgrade Rounds (F01–F10 · Zero New Dependencies)

| Round | Module | Implementation & Fail-Closed Guardrails | Verified Tests & Chrome Evidence |
|---|---|---|---|
| **F01** | **Live Artifacts Canvas** | Sandboxed `iframe` (`sandbox="allow-scripts"`, zero parent DOM) previewing HTML/SVG/Mermaid/ECharts with version diff & Hunk patches | `ArtifactCanvasServiceTest` 2/2 · `artifacts-canvas` 1440+390 PASS |
| **F02** | **Visual Work DAG Builder** | Interactive drag/edit Work DAG canvas with cycle validation & `.yangbin-workflow.json` export/import bundles | `VisualDagBundleTest` 1/1 · `visual-dag-builder` 1440+390 PASS |
| **F03** | **Voice & AV Timestamp RAG** | `VoiceService` (`app.voice.enabled=false`) + `.srt/.vtt/.lrc` subtitle & WAV duration ingestion with `[mm:ss-mm:ss]` grounding badges | `VoiceAndTimestampRagTest` 2/2 · `voice-av-rag` 1440+390 PASS |
| **F04** | **Controlled Browser Agent** | `BrowserActionPolicy` SSRF allowlist + Node Playwright DOM bounding boxes & HITL form-submit gate (`app.browser-agent.enabled=false`) | `BrowserActionAgentTest` 2/2 · Node 2/2 · Chrome 1440+390 PASS |
| **F05** | **Deep Research Engine** | Bounded sub-query tree, claim-contradiction matrix (`ClaimGroundingVerifier`) & POI `.docx` / iText 9 `.pdf` export | `DeepResearchEngineTest` PASS · `deep-research` 1440+390 PASS |
| **F06** | **Autonomous Scheduler & DLQ** | 5-field Cron scheduler, HMAC-SHA256 replay-guarded webhooks, per-run USD cap & dead-letter replay (`app.scheduler.enabled=false`) | `AutonomousSchedulerTest` PASS · `autonomous-scheduler` 1440+390 PASS |
| **F07** | **Stdio LSP Bridge & PR Review** | Allowlisted Stdio JSON-RPC 2.0 LSP bridge (symbol-graph fallback) + hunk-anchored PR review & Issue→Draft PR prep (no auto-push) | `CodingPrReviewServiceTest` · Node `lsp-bridge`/`pr-workflow` 5/5 PASS |
| **F08** | **3-Tier HMMEM Graph Studio** | `Session / Project / Global Persona` promotion/pinning, interactive SVG topology & PII-redacted Obsidian / JSON-LD exports | `HmmemHierarchyAndVaultTest` · `hmmem-graph-studio` 1440+390 PASS |
| **F09** | **IDE ACP & IM Bot Gateway** | `yangbin-code acp` JSON-RPC 2.0 bridge + VS Code manifest; Feishu/DingTalk/Telegram HMAC & injection quarantine (`app.channels.enabled=false`) | `ChannelBotGatewayTest` 2/2 · `acp-server.test.mjs` 2/2 PASS |
| **F10** | **Team RBAC & Public Snapshots** | `OWNER / EDITOR / VIEWER` workspace isolation, daily USD quota pool, PII-redacted `/s/:token` snapshots with TTL & revocation | `TeamSpaceRbacAndSnapshotTest` 2/2 · `team-rbac-snapshot` 1440+390 PASS |

<table>
  <tr>
    <td width="50%">
      <img src="docs/images/showcase/v110-artifacts-canvas.png" alt="F01 Artifacts Sandbox Canvas" width="100%" />
      <p align="center"><b>F01 · Live Artifacts CSP Sandbox Canvas (Preview + Local Patch)</b></p>
    </td>
    <td width="50%">
      <img src="docs/images/showcase/v110-visual-dag.png" alt="F02 Visual Work DAG Builder" width="100%" />
      <p align="center"><b>F02 · Visual DAG Builder &amp; .yangbin-workflow.json Export</b></p>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <img src="docs/images/showcase/v110-deep-research.png" alt="F05 Deep Research & Evidence Matrix" width="100%" />
      <p align="center"><b>F05 · Deep Research Tree, Evidence Matrix &amp; Word/PDF Export</b></p>
    </td>
    <td width="50%">
      <img src="docs/images/showcase/v110-hmmem-studio.png" alt="F08 3-Tier HMMEM Graph Studio" width="100%" />
      <p align="center"><b>F08 · 3-Tier HMMEM Graph Studio &amp; Obsidian/JSON-LD Export</b></p>
    </td>
  </tr>
</table>

---

## 🖼️ Real Product Gallery (Captured in Real Chrome @ 1440px)

<table>
  <tr>
    <td width="50%">
      <img src="docs/images/showcase/demo-repair-inspector.png" alt="Interactive Demo: Speculative Cascade, Best-of-K & Inspector Drawer" width="100%" />
      <p align="center"><b>Zero-Cost /demo · Cascade Routing + Best-of-K + Dark Hunk Diff &amp; Inspector</b></p>
    </td>
    <td width="50%">
      <img src="docs/images/showcase/demo-memory-grounding.png" alt="HMMEM Adaptive Gate & Claim-Level Grounding" width="100%" />
      <p align="center"><b>HMMEM Adaptive Gate (causalMultiHop) &amp; 4-State Claim Grounding</b></p>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <img src="docs/images/showcase/eval-studio-ab.png" alt="Eval Studio Online A/B Replay" width="100%" />
      <p align="center"><b>Eval Studio A/B Replay · Paired Bootstrap 95% CI &amp; Exact McNemar Gate</b></p>
    </td>
    <td width="50%">
      <img src="docs/images/showcase/hmmem-conflict-workbench.png" alt="HMMEM Conflict Resolution Workbench" width="100%" />
      <p align="center"><b>HMMEM Side-by-Side Conflict Workbench (Dual-Version Optimistic Lock)</b></p>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <img src="docs/images/showcase/work-dag-hitl.png" alt="Work DAG 2.0 HITL Review" width="100%" />
      <p align="center"><b>Work DAG 2.0 Node-Level HITL Review (0 Upstream Reruns) &amp; Word/PDF Export</b></p>
    </td>
    <td width="50%">
      <img src="docs/images/showcase/command-palette.png" alt="Global Command Palette" width="100%" />
      <p align="center"><b>Global Ctrl/Cmd+K Fuzzy Command Palette &amp; Progressive Disclosure UI</b></p>
    </td>
  </tr>
</table>

---

## 📊 Verified Benchmarks & Full-Stack Regression

<p align="center">
  <img src="docs/images/benchmarks-overview.svg" alt="Yangbin AI Agent v1.0.0 Verified Benchmarks Dashboard" width="100%" />
</p>

| Layer | Scope (Deduplicated Offline `v1.1.0` Sweep) | Result | Platform Skips / Scope |
|---|---|---|---|
| **Java 22 Backend** | Offline curated suite (excludes 2 live-key/private-corpus tests) | **1,186 / 1,187 PASS** (`0` fail, `0` error) | 1 expected Windows skip (`CodingLocalFilesEndToEndTest`) |
| **Node 24 Coding** | All `coding-agent/test/*.test.mjs` + `tests/*.test.mjs` | **531 / 536 PASS** (`0` fail) | 5 expected Windows skips for Linux `bubblewrap` sandbox |
| **Node 24 Desktop** | All 7 `desktop/tests/*.test.mjs` | **42 / 42 PASS** (`0` fail, `0` skip) | Local headless & policy/journal verification |
| **Python 3.12 Suite** | `tools/` (110) + `evaluation/` (86) + `deploy/turing/` (133/135) | **329 PASS** (`0` fail) | 2 expected POSIX skips on Windows |
| **Frontend + Real Chrome** | Vite 8 prod + standalone demo builds & 12 Chrome suites | **12 / 12 PASS** | Includes standalone `/demo` & F01–F10 UIs (local fixtures) |
| **Doctor & Backup** | [yangbin_doctor.py](tools/yangbin_doctor.py) + [yangbin_backup.py](tools/yangbin_backup.py) | **14 / 14 PASS** (`WARN=0, FAIL=0`) | `9/9` dependency manifests untouched (`0` new deps) |

---

## 🚀 3-Minute Quick Start

Requires **Java 21+, Maven 3.9+, Node >= 22.19, Python >= 3.10** (no PostgreSQL, Redis, Ollama, or GPU needed for core workspace & `/demo`):

```bash
git clone https://github.com/BStronger1/yangbin-ai-agent.git
cd yangbin-ai-agent

python -m venv .venv
# Linux/macOS: source .venv/bin/activate
# Windows PowerShell: .venv\Scripts\Activate.ps1
python -m pip install -r deploy/turing/requirements.txt
python tools/run_local.py --build
```

- **Zero-Cost Interactive Tour**: Visit the live zero-API static host **[bstronger1.github.io/yangbin-demo](https://bstronger1.github.io/yangbin-demo/)**, or open **`http://127.0.0.1:18825/demo`** locally (`0` API keys, `0` external calls — explore flagship scenarios, Inspector Drawer, F01–F10 Matrix, and `Ctrl/Cmd+K`).
- **Full Workspace**: Open **`http://127.0.0.1:18825/assistant?mode=chat`** (`admin`) and save your own model key under `/settings`.
- **Zero-Model Local CLI & Audit**:
  ```bash
  node coding-agent/bin/yangbin-code.mjs doctor .
  node coding-agent/bin/yangbin-code.mjs graph src/main/java --budget 4000
  python tools/yangbin_doctor.py
  ```

---

## 🏗️ Architecture & Attribution

<p align="center">
  <img src="docs/images/architecture-overview.svg" alt="Yangbin AI Agent v1.0.0 Architecture Overview" width="100%" />
</p>

Originally extended from the educational [liyupi/yu-ai-agent](https://github.com/liyupi/yu-ai-agent) foundation and integrating [pi SDK](coding-agent/PI-LICENSE) for the coding model loop; all account isolation, BYOK, WAL storage, EventBus pipeline, routing/cascade, Best-of-K, Hunk Diff, symbol graph, HMMEM-Lite, claim grounding, security firewall, Eval Studio, Work DAG HITL, and progressive UI layers are personal engineering extensions. See [NOTICE.md](NOTICE.md), [LICENSING.md](LICENSING.md), and the Chinese [README.md](README.md) for complete safety defaults and module references.
