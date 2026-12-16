#!/usr/bin/env python3
"""Generate flagship GitHub showcase SVG visuals using only the Python standard library.

Outputs:
  - docs/images/hero-banner.svg        (1280x380 GitHub README Hero Banner)
  - docs/images/benchmarks-overview.svg (1280x680 2x2 Verified Benchmarks Dashboard)
  - docs/images/social-preview.svg     (1280x640 GitHub 2:1 OpenGraph Social Card)

Zero external dependencies, zero remote fonts/assets, strict XML validation.
"""

from __future__ import annotations

from html import escape
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
IMG_DIR = ROOT / "docs/images"
FONT_STACK = "Segoe UI, 'Microsoft YaHei', 'PingFang SC', 'Noto Sans CJK SC', Arial, sans-serif"
MONO_STACK = 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace'


def validate_svg(svg_text: str) -> str:
    root = ET.fromstring(svg_text)
    if root.tag not in {"svg", "{http://www.w3.org/2000/svg}svg"}:
        raise ValueError("Invalid SVG root element")
    return svg_text


def build_hero_banner() -> str:
    w, h = 1280, 380
    pills = [
        (56, 250, 276, "+18.33 pp", "Speculative Cascade", "120-task blind · p=2.98e-6 · -39.8% cost", "#38bdf8"),
        (352, 250, 276, "79.4% OOF", "SWE-bench LoRA Verifier", "500 tasks · 4 unseen repos 79.4%", "#2dd4bf"),
        (648, 250, 276, "95.7% F1", "Red-Team Firewall", "96 cases · 0% FPR · 0.36ms · 24/24 PII", "#a78bfa"),
        (944, 250, 280, "2,088+ Pass", "Full-Stack Verified", "Java 1,186 · Node 573 · Py 329 · 0 new deps", "#fbbf24"),
    ]
    pill_svg = []
    for x, y, pw, big, title, sub, accent in pills:
        pill_svg.append(f'''
  <g transform="translate({x},{y})">
    <rect width="{pw}" height="96" rx="14" fill="rgba(15,23,42,0.72)" stroke="rgba(148,163,184,0.22)" stroke-width="1"/>
    <rect x="0" y="14" width="4" height="68" rx="2" fill="{accent}"/>
    <text x="18" y="34" font-size="23" font-weight="800" fill="{accent}" font-family="{FONT_STACK}">{escape(big)}</text>
    <text x="18" y="58" font-size="14" font-weight="600" fill="#f1f5f9" font-family="{FONT_STACK}">{escape(title)}</text>
    <text x="18" y="79" font-size="11.5" fill="#94a3b8" font-family="{FONT_STACK}">{escape(sub)}</text>
  </g>''')

    nodes = [
        (788, 72, 186, "Canvas &amp; Work DAG", "Artifacts · Visual DAG · HITL", "#38bdf8"),
        (1002, 72, 222, "Coding &amp; IDE / Bot", "BoK · LSP · ACP · IM Webhook", "#2dd4bf"),
        (788, 148, 186, "AV RAG &amp; 3-Tier Mem", "Research · HMMEM · Claims", "#a78bfa"),
        (1002, 148, 222, "WAL · RBAC · Eval CI", "CRC32 · Scheduler · /s/:token", "#fbbf24"),
    ]
    node_svg = []
    for x, y, nw, title, sub, accent in nodes:
        node_svg.append(f'''
  <g transform="translate({x},{y})">
    <rect width="{nw}" height="58" rx="11" fill="rgba(30,41,59,0.78)" stroke="{accent}" stroke-opacity="0.48" stroke-width="1.2"/>
    <circle cx="16" cy="22" r="4.5" fill="{accent}"/>
    <text x="28" y="26" font-size="13.5" font-weight="700" fill="#f8fafc" font-family="{FONT_STACK}">{title}</text>
    <text x="16" y="45" font-size="11.5" fill="#cbd5e1" font-family="{MONO_STACK}">{escape(sub)}</text>
  </g>''')

    svg = f'''<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" viewBox="0 0 {w} {h}" role="img" aria-labelledby="heroTitle heroDesc">
<title id="heroTitle">Yangbin AI Agent v1.1.0 — Full-Stack Multimodal AI Agent Platform</title>
<desc id="heroDesc">Flagship GitHub showcase banner for Yangbin AI Agent v1.1.0 covering Speculative Cascade routing, Coding Agent Best-of-K, Artifacts Canvas, Visual DAG Builder, Deep Research, Autonomous Scheduler, 3-Tier HMMEM, LSP/ACP &amp; Team RBAC.</desc>
<defs>
  <linearGradient id="bg" x1="0" y1="0" x2="1" y2="1">
    <stop offset="0%" stop-color="#071120"/>
    <stop offset="52%" stop-color="#0d1e38"/>
    <stop offset="100%" stop-color="#0a2538"/>
  </linearGradient>
  <radialGradient id="glow1" cx="20%" cy="22%" r="48%">
    <stop offset="0%" stop-color="#38bdf8" stop-opacity="0.22"/>
    <stop offset="100%" stop-color="#38bdf8" stop-opacity="0"/>
  </radialGradient>
  <radialGradient id="glow2" cx="85%" cy="18%" r="42%">
    <stop offset="0%" stop-color="#2dd4bf" stop-opacity="0.18"/>
    <stop offset="100%" stop-color="#2dd4bf" stop-opacity="0"/>
  </radialGradient>
  <linearGradient id="titleGrad" x1="0" y1="0" x2="1" y2="0">
    <stop offset="0%" stop-color="#ffffff"/>
    <stop offset="65%" stop-color="#bae6fd"/>
    <stop offset="100%" stop-color="#5eead4"/>
  </linearGradient>
  <pattern id="grid" width="32" height="32" patternUnits="userSpaceOnUse">
    <path d="M 32 0 L 0 0 0 32" fill="none" stroke="rgba(148,163,184,0.07)" stroke-width="1"/>
  </pattern>
</defs>

<rect width="{w}" height="{h}" rx="20" fill="url(#bg)"/>
<rect width="{w}" height="{h}" rx="20" fill="url(#grid)"/>
<rect width="{w}" height="{h}" rx="20" fill="url(#glow1)"/>
<rect width="{w}" height="{h}" rx="20" fill="url(#glow2)"/>
<rect x="0.75" y="0.75" width="{w - 1.5}" height="{h - 1.5}" rx="19.5" fill="none" stroke="rgba(148,163,184,0.22)" stroke-width="1.5"/>

<!-- Top Badge -->
<rect x="56" y="42" width="356" height="28" rx="14" fill="rgba(56,189,248,0.14)" stroke="rgba(56,189,248,0.45)" stroke-width="1"/>
<circle cx="74" cy="56" r="4.5" fill="#2dd4bf"/>
<text x="87" y="60.5" font-size="12.5" font-weight="600" fill="#bae6fd" font-family="{MONO_STACK}">v1.1.0 FULL-STACK · ZERO NEW DEPS · F01–F10</text>

<!-- Main Title -->
<text x="56" y="122" font-size="48" font-weight="800" fill="url(#titleGrad)" letter-spacing="-0.6" font-family="{FONT_STACK}">Yangbin AI Agent</text>
<text x="56" y="158" font-size="18.5" font-weight="500" fill="#e2e8f0" font-family="{FONT_STACK}">Full-Stack Multimodal AI Workspace · Artifacts · Deep Research · Coding · RBAC</text>
<text x="56" y="186" font-size="14" fill="#94a3b8" font-family="{FONT_STACK}">Vue 3 + Python Gateway + Spring Boot / Spring AI + Node 24 / pi SDK + Self-Built CRC32 WAL</text>
<text x="56" y="212" font-size="12.5" fill="#64748b" font-family="{MONO_STACK}">Zero-API /demo: bstronger1.github.io/yangbin-demo  |  Live v0.5.0: www.yangbinai.homes</text>

<!-- Connector Lines for Right Cluster -->
<line x1="974" y1="101" x2="1002" y2="101" stroke="rgba(148,163,184,0.45)" stroke-width="1.5"/>
<line x1="974" y1="177" x2="1002" y2="177" stroke="rgba(148,163,184,0.45)" stroke-width="1.5"/>
<line x1="881" y1="130" x2="881" y2="148" stroke="rgba(148,163,184,0.45)" stroke-width="1.5"/>
<line x1="1113" y1="130" x2="1113" y2="148" stroke="rgba(148,163,184,0.45)" stroke-width="1.5"/>
{''.join(node_svg)}
{''.join(pill_svg)}
</svg>
'''
    return validate_svg(svg)


def draw_hbar(x: int, y: int, label: str, pct: float, value_text: str, max_w: int, color: str, track: str = "#e2e8f0") -> str:
    bw = max(6, int(round(max_w * max(0.0, min(1.0, pct)))))
    return f'''
    <text x="{x}" y="{y}" font-size="13" font-weight="600" fill="#1e293b" font-family="{FONT_STACK}">{escape(label)}</text>
    <rect x="{x}" y="{y + 7}" width="{max_w}" height="14" rx="7" fill="{track}"/>
    <rect x="{x}" y="{y + 7}" width="{bw}" height="14" rx="7" fill="{color}"/>
    <text x="{x + max_w + 10}" y="{y + 18.5}" font-size="13" font-weight="700" fill="#0f172a" font-family="{MONO_STACK}">{escape(value_text)}</text>'''


def build_benchmarks_overview() -> str:
    w, h = 1280, 680
    card_w, card_h = 588, 260

    # Panel A: Speculative Cascade & Router Post-Training
    p_a = [
        draw_hbar(56, 152, "Static Router Baseline (120-task blind test)", 0.625, "62.5%", 360, "#94a3b8"),
        draw_hbar(56, 198, "Speculative Cascade (0.5ms gate, -39.8% cost)", 0.8083, "80.8% (+18.3pp)", 360, "#2563eb"),
        draw_hbar(56, 244, "64M GRPO-Exact EU-Decode (n=109 real blind)", 0.945, "94.5% (-30.4%)", 360, "#0d9488"),
    ]
    # Panel B: Coding Agent Best-of-K & SWE-bench Verifier
    p_b = [
        draw_hbar(672, 152, "Coding Single-Arm Baseline (60-task offline)", 0.2833, "28.3%", 360, "#94a3b8"),
        draw_hbar(672, 198, "Product Best-of-K + exec-verifier-v1 (K<=3)", 0.6333, "63.3% (+35.0pp)", 360, "#0d9488"),
        draw_hbar(672, 244, "SWE-bench 500 + Qwen3-4B LoRA (4 unseen 79.4%)", 0.794, "79.4% (vs 66.4%)", 360, "#2563eb"),
    ]
    # Panel C: Adaptive HMMEM Memory & Claim Grounding
    p_c = [
        draw_hbar(56, 442, "Flat BM25 Memory (72-task multi-hop blind)", 0.375, "37.5% R@3", 360, "#94a3b8"),
        draw_hbar(56, 488, "HMMEM Adaptive Gate (100% old-fact zero-pollute)", 0.7917, "79.2% R@3", 360, "#7c3aed"),
        draw_hbar(56, 534, "ClaimGroundingVerifier (90-task real Java)", 0.9487, "94.9% F1 (1.1ms)", 360, "#2563eb"),
    ]
    # Panel D: Security Firewall & Resilience
    p_d = [
        draw_hbar(672, 442, "Prompt Injection Red-Team TPR (44/48, 4 evasions)", 0.9167, "91.7% (0% FPR)", 360, "#d97706"),
        draw_hbar(672, 488, "Prompt Injection F1 (96 cases, P95 0.36ms)", 0.9565, "95.7% F1", 360, "#7c3aed"),
        draw_hbar(672, 534, "Java <-> Node Outbound PII Parity (8 core rules)", 1.0, "24/24 (100%)", 360, "#059669"),
    ]

    svg = f'''<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" viewBox="0 0 {w} {h}" role="img" aria-labelledby="bmTitle bmDesc">
<title id="bmTitle">Yangbin AI Agent v1.1.0 Verified Benchmarks and Ablations</title>
<desc id="bmDesc">2x2 dashboard separating real-model hardware experiments from v1.1.0 offline deterministic benchmarks with honest sample sizes and negative boundaries.</desc>

<rect width="{w}" height="{h}" rx="18" fill="#f8fafc" stroke="#cbd5e1" stroke-width="1.2"/>

<!-- Header -->
<text x="36" y="44" font-size="24" font-weight="800" fill="#0f172a" font-family="{FONT_STACK}">Verified Benchmarks &amp; Ablations · Real-Model vs. Offline Deterministic</text>
<text x="36" y="68" font-size="13.5" fill="#475569" font-family="{FONT_STACK}">Every metric is backed by committed receipts in target/v100-*.json / target/v110-*.json — negative cases &amp; limits explicitly preserved.</text>

<!-- Card A -->
<rect x="36" y="88" width="{card_w}" height="{card_h}" rx="14" fill="#ffffff" stroke="#e2e8f0" stroke-width="1.2"/>
<rect x="36" y="88" width="{card_w}" height="42" rx="14" fill="#eff6ff"/>
<rect x="36" y="116" width="{card_w}" height="14" fill="#eff6ff"/>
<text x="56" y="115" font-size="15.5" font-weight="700" fill="#1d4ed8" font-family="{FONT_STACK}">01 · Adaptive Cascade Routing &amp; 64M GRPO-Exact</text>
{''.join(p_a)}
<text x="56" y="330" font-size="11.5" fill="#475569" font-family="{FONT_STACK}">McNemar p=2.98e-6 · 2-Pass LCP 422ms -&gt; 21ms · Prefix reuse 91.97% (200 turns)</text>

<!-- Card B -->
<rect x="652" y="88" width="{card_w}" height="{card_h}" rx="14" fill="#ffffff" stroke="#e2e8f0" stroke-width="1.2"/>
<rect x="652" y="88" width="{card_w}" height="42" rx="14" fill="#f0fdfa"/>
<rect x="652" y="116" width="{card_w}" height="14" fill="#f0fdfa"/>
<text x="672" y="115" font-size="15.5" font-weight="700" fill="#0f766e" font-family="{FONT_STACK}">02 · Coding Agent Best-of-K &amp; SWE-bench TTS</text>
{''.join(p_b)}
<text x="672" y="330" font-size="11.5" fill="#475569" font-family="{FONT_STACK}">6-lang symbol graph: 9,400 -&gt; 269 chars (-97.1%) · Keeps 10 abstentions, 12 misses</text>

<!-- Card C -->
<rect x="36" y="378" width="{card_w}" height="{card_h}" rx="14" fill="#ffffff" stroke="#e2e8f0" stroke-width="1.2"/>
<rect x="36" y="378" width="{card_w}" height="42" rx="14" fill="#f5f3ff"/>
<rect x="36" y="406" width="{card_w}" height="14" fill="#f5f3ff"/>
<text x="56" y="405" font-size="15.5" font-weight="700" fill="#6d28d9" font-family="{FONT_STACK}">03 · Adaptive HMMEM Memory, Multimodal RAG &amp; Claims</text>
{''.join(p_c)}
<text x="56" y="620" font-size="11.5" fill="#475569" font-family="{FONT_STACK}">A5000 Qwen2.5-VL-7B: 96.9% R@5 (2.0x vs OCR), 132ms TTFT · Conflict F1 88.9%</text>

<!-- Card D -->
<rect x="652" y="378" width="{card_w}" height="{card_h}" rx="14" fill="#ffffff" stroke="#e2e8f0" stroke-width="1.2"/>
<rect x="652" y="378" width="{card_w}" height="42" rx="14" fill="#fffbeb"/>
<rect x="652" y="406" width="{card_w}" height="14" fill="#fffbeb"/>
<text x="672" y="405" font-size="15.5" font-weight="700" fill="#b45309" font-family="{FONT_STACK}">04 · Cross-Stack Security Firewall &amp; Chaos Resilience</text>
{''.join(p_d)}
<text x="672" y="620" font-size="11.5" fill="#475569" font-family="{FONT_STACK}">32-thread USD cap: 0 overcharge · Chaos fixed EventBus/SSE · 4 evasions kept</text>

<!-- Honest Footnote -->
<text x="36" y="662" font-size="11.5" fill="#475569" font-family="{FONT_STACK}">Scope note: SWE-bench 500, 64M GRPO-Exact &amp; A5000 VLM are real-model runs; Cascade/BoK/HMMEM-Lite/Claims/Red-Team are offline deterministic benchmarks (not live SLA).</text>
</svg>
'''
    return validate_svg(svg)


def build_social_preview() -> str:
    w, h = 1280, 640
    highlights = [
        ("Artifacts Canvas · Visual DAG · Research", "CSP Sandbox · Cycle-free Export · Matrix + Word/PDF", "#38bdf8"),
        ("Coding Agent BoK · LSP · ACP · PR", "SWE-bench 79.4% · Graph -97.1% · Stdio JSON-RPC", "#2dd4bf"),
        ("3-Tier HMMEM &amp; AV Timestamp RAG", "Multi-hop R@3 79.2% · .srt/.vtt · Obsidian/JSON-LD", "#a78bfa"),
        ("Firewall · Scheduler · Team RBAC", "0% FPR · HMAC/DLQ · /s/:token PII Redaction", "#fbbf24"),
    ]
    cards = []
    for i, (title, sub, accent) in enumerate(highlights):
        cx = 72 + (i % 2) * 580
        cy = 342 + (i // 2) * 116
        cards.append(f'''
  <g transform="translate({cx},{cy})">
    <rect width="556" height="94" rx="16" fill="rgba(15,23,42,0.78)" stroke="rgba(148,163,184,0.24)" stroke-width="1.2"/>
    <rect x="0" y="16" width="5" height="62" rx="2.5" fill="{accent}"/>
    <text x="24" y="42" font-size="21" font-weight="700" fill="#f8fafc" font-family="{FONT_STACK}">{title}</text>
    <text x="24" y="72" font-size="15.5" font-weight="500" fill="{accent}" font-family="{MONO_STACK}">{escape(sub)}</text>
  </g>''')

    svg = f'''<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" viewBox="0 0 {w} {h}" role="img" aria-labelledby="spTitle">
<title id="spTitle">Yangbin AI Agent — GitHub Social Preview</title>
<defs>
  <linearGradient id="spBg" x1="0" y1="0" x2="1" y2="1">
    <stop offset="0%" stop-color="#050d1a"/>
    <stop offset="55%" stop-color="#0d1f3a"/>
    <stop offset="100%" stop-color="#092a3d"/>
  </linearGradient>
  <radialGradient id="spGlow" cx="78%" cy="18%" r="48%">
    <stop offset="0%" stop-color="#38bdf8" stop-opacity="0.26"/>
    <stop offset="100%" stop-color="#38bdf8" stop-opacity="0"/>
  </radialGradient>
  <linearGradient id="spGrad" x1="0" y1="0" x2="1" y2="0">
    <stop offset="0%" stop-color="#ffffff"/>
    <stop offset="70%" stop-color="#bae6fd"/>
    <stop offset="100%" stop-color="#5eead4"/>
  </linearGradient>
  <pattern id="spGrid" width="40" height="40" patternUnits="userSpaceOnUse">
    <path d="M 40 0 L 0 0 0 40" fill="none" stroke="rgba(148,163,184,0.06)" stroke-width="1"/>
  </pattern>
</defs>

<rect width="{w}" height="{h}" fill="url(#spBg)"/>
<rect width="{w}" height="{h}" fill="url(#spGrid)"/>
<rect width="{w}" height="{h}" fill="url(#spGlow)"/>

<rect x="72" y="64" width="388" height="36" rx="18" fill="rgba(56,189,248,0.14)" stroke="rgba(56,189,248,0.45)" stroke-width="1.2"/>
<circle cx="94" cy="82" r="5.5" fill="#2dd4bf"/>
<text x="110" y="88" font-size="15" font-weight="600" fill="#bae6fd" font-family="{MONO_STACK}">BStronger1/yangbin-ai-agent · v1.1.0</text>

<text x="72" y="182" font-size="68" font-weight="800" fill="url(#spGrad)" letter-spacing="-1" font-family="{FONT_STACK}">Yangbin AI Agent</text>
<text x="72" y="232" font-size="26" font-weight="500" fill="#e2e8f0" font-family="{FONT_STACK}">Full-Stack Multimodal AI Agent Platform for Chat, Work DAG &amp; Coding</text>
<text x="72" y="274" font-size="17.5" fill="#94a3b8" font-family="{MONO_STACK}">Java 21 · Spring AI · Node 24 · Vue 3 · Python 3.12 · 2,088+ Verified Tests · 0 New Deps</text>

{''.join(cards)}

<text x="72" y="600" font-size="15" fill="#64748b" font-family="{MONO_STACK}">github.com/BStronger1/yangbin-ai-agent  |  bstronger1.github.io/yangbin-demo  |  www.yangbinai.homes</text>
</svg>
'''
    return validate_svg(svg)


def main() -> int:
    IMG_DIR.mkdir(parents=True, exist_ok=True)
    outputs = {
        "hero-banner.svg": build_hero_banner(),
        "benchmarks-overview.svg": build_benchmarks_overview(),
        "social-preview.svg": build_social_preview(),
    }
    for name, content in outputs.items():
        path = IMG_DIR / name
        path.write_text(content, encoding="utf-8")
        print(f"Generated {path.relative_to(ROOT).as_posix()} ({len(content.encode('utf-8'))} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
