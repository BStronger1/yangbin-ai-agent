# Yangbin AI Agent v2.0.0 技术报告：面向降本增效的 Knowledge × Capability 双图谱检索、联合强化学习路由与 C++17 CSR 引擎

> **验证原则声明**：本报告所有数据均来自冻结 dev / heldout 数据集的离线真实测量，**0 外部付费 API 调用（\$0.00）**，严格保留负例、零迁移损失与失败边界。

---

## 1. 摘要与核心贡献

面向大模型 Agent 生产系统“**多跳召回断点、旧事实污染、云端模型高成本与视觉黑盒路由**”四大痛点，Yangbin AI Agent v2.0.0 构建并开源了全栈耦合架构：

1. **检索天花板审计与双图谱形式化（R01–R04）**：在真实 LoCoMo-10（`dev2=302`, `heldout8=1238`）及零词表重叠压力集（`dev=48`, `heldout=96`）证明 `Flat_Hybrid_RRF` 在多证据聚合题（`k_min ≥ 2`）上 `All-Gold@5 = 4.71%`，因果多跳 `Flat_BM25 R@3 = 0.0%`、时序 drift 旧事实污染 `100%`。提出 **Knowledge Graph × Capability Graph** 跨域协同桥接，并默认执行 fail-closed 租户隔离。
2. **纯 PyTorch Query-Conditioned HetGAT 与拉格朗日凸预算剪枝（R05–R08）**：strictly 在 `dev (N=48)` 训练的 3 层 `QueryConditionedHetGAT` 在盲测 `heldout (N=96)` 上实现 **100% 总体 Recall@3 / Causal R@3**（相对 `Iter07` 自适应规则的 `50%`、`Flat_Hybrid_RRF` 的 `0%`，McNemar $p = 0.0$），同时保持 **100% 旧事实零污染**。拉格朗日对偶坐标上升在 `0.55` 预算比下实现 **100% Gold Recall、−49.18% Token 消耗、0 硬约束违约**，并导出 `92,542 B` 纯 NumPy `.npz` 边车权重（与 PyTorch 最大绝对误差 `3.0402e-6`）。
3. **小模型蒸馏 + 12 动作 Joint GRPO-Exact v2 + 神经级联飞轮（R09–R12）**：
   - 将结构化 KG 与能力意图抽取蒸馏至 `617,363` 参数轻量化 BiGRU（100% Schema 合法率，heldout `entityMicroF1 0.5352` vs 正则 `0.4267`，`capabilityIntentAcc 0.6697` vs 正则 `0.2185`，CPU `10.96 ms/doc`，成本比 Cloud Pro 降 **−99.997%**）。
   - 在 Stage 1 冻结 `1,060 × 3` 矩阵上提出 12 动作联合空间 $\{ \text{No-RAG, Flat-RAG, DualGraph-1Hop, DualGraph-GNN-2Hop} \} \times \{ \text{Qwen3-4B, Flash, Pro} \}$ 的 **Joint GRPO-Exact v2 + 温度校准 EU-Decode**：相比采样版 `GRPO-Sample (77.98%)` 与静态规则 `(69.72%)`，**Balanced 模式达成 `87.16%` 通过率且成本降低 `−76.46%`**；Quality 模式达 **`91.74%`**（成本 `−44.29%`），ECE `0.0422`，AUCA `0.8962`。
   - 校准神经级联门控（AUROC `0.9570`）将草稿后恢复成功率从纯规则 `89.45%` 提升至 `94.50%`（PyTorch-NumPy 误差 `1.381e-7`），并与 McNemar/Bootstrap 飞轮（安全退化一票否决 `REJECT_REGRESSION`）闭环集成。
4. **C++17 CSR 异构引擎与多模态双图谱（R13–R15）**：零外部依赖 C++17 CSR 图传播 + RRF/Top-K 引擎跨 Windows `.dll` 与 Turing Linux `.so` 双端编译验证；在 **100K 节点 / 1M 边** 上两跳查询 P95 延迟仅 **`2.61 ms`（ctypes）/ `3.19 ms`（原生）**，较 NumPy 加速 **19.76×**、较纯 Python 加速 **24.78×–30.3×**。多模态路由实现 **100% 准确率、0 模糊幻觉（vs Always-Cloud 2/6 幻觉）** 且视觉推理成本降低 **−53.44%**。

---

## 2. 系统架构与核心实验结果

![HetGAT Ablation & Convex Budget Optimization](assets/v200-hetgat-ablation.svg)

### 2.1 检索消融与凸优化剪枝（R01, R06, R07）

| 方法 | Stress Heldout Overall R@3 | Causal Multi-Hop R@3 | Single-Hop Do-No-Harm | Old-Fact Zero Pollution |
|---|---:|---:|---:|---:|
| `Flat_BM25` | 41.67% | 0.00% | 100.00% | 16.67% |
| `Flat_Hybrid_RRF` | 41.67% | 0.00% | 100.00% | 21.88% |
| `Static_2Hop` | 58.33% | 0.00% | 100.00% | 100.00% |
| `Adaptive_Rule_Iter07` | 54.17% | 50.00% | 100.00% | 100.00% |
| **`PyTorch_HetGAT` (dev-only trained)** | **100.00%** | **100.00%** | **100.00%** | **100.00%** |

* **R07 拉格朗日凸预算剪枝**：在 `budgetRatio = 0.55` 处取得峰值净效用 **`0.849265`**（全量预算 `0.809944`），维持 **100% Gold Recall** 的同时削减 **`49.18%`** Token 开销，KKT 硬约束违约次数为 **`0`**。

### 2.2 12 动作联合强化学习路由前沿（R10）

![Joint GRPO-Exact v2 Pareto Frontier](assets/v200-joint-grpo-pareto.svg)

| 策略臂（Stage 1 Blind Test, `n=109`） | Pass Rate | Avg Cost (USD) | Cost Reduction vs Pro | ECE ↓ | AUCA ↑ |
|---|---:|---:|---:|---:|---:|
| `Always_Pro_FullRAG` | 95.41% | \$0.002758 | 0.00% | — | — |
| `Static_Rule_Router` | 69.72% | \$0.000497 | −81.98% | — | — |
| `Joint_GRPO_Sample (G=4)` | 77.98% | \$0.000519 | −81.19% | 0.0391 | 0.8577 |
| `Joint_SFT` | 83.49% | \$0.000531 | −80.75% | 0.0383 | 0.8886 |
| `Joint_CA_DPO` | 85.32% | \$0.000559 | −79.73% | 0.0394 | 0.8849 |
| `Joint_GRPO_Exact_v2_EU (Economy)` | 85.32% | \$0.000581 | **−78.93%** | 0.0422 | **0.8962** |
| **`Joint_GRPO_Exact_v2_EU (Balanced)`** | **87.16%** | **\$0.000649** | **−76.46%** | 0.0422 | **0.8962** |
| **`Joint_GRPO_Exact_v2_EU (Quality)`** | **91.74%** | \$0.001536 | −44.29% | 0.0422 | **0.8962** |

### 2.3 C++17 CSR 百万边扩展性基准（R14）

![C++17 CSR Scale Latency](assets/v200-cpp-scale-latency.svg)

| 图规模（Nodes / Edges） | Pure Python P95 | NumPy Scatter P95 | C++17 CSR (`ctypes`) P95 | C++17 Native P95 | 加速比（vs NumPy / Python） |
|---|---:|---:|---:|---:|---:|
| `100K / 1M`（两跳传播 + Top-5） | `79.14 ms` | `51.65 ms` | **`2.61 ms`** | **`3.19 ms`** | **19.76× / 24.78×–30.3×** |

---

## 3. 诚实负结果与适用边界（Failure Analysis）

为了指导工程上线门禁而不盲目部署，我们保留并明确以下实测边界：

1. **LoCoMo 零样本跨域迁移下跌（R06）**：仅在 Stress Dev（`N=48`）训练的 `PyTorch_HetGAT` 在未经微调直接零样本迁移至长对话 `LoCoMo heldout8 (n=160)` 时，Recall@5 为 **`46.88%`**，低于基线 `Flat_Hybrid_RRF (51.88%)` 约 **−5.0 个百分点**。这说明自由对话实体共现噪声会干扰未域适应的 GAT 注意力，因此生产环境**必须开启 Regime-Gated 开关**（仅在检测到结构化因果/状态覆写查询或实体密度达标时激活 HetGAT）。
2. **零词表重叠下小模型三元组 F1 退化（R09）**：`0.62M` 蒸馏学生模型虽在 **实体边界 F1（0.5352 vs 0.4267）** 与 **能力意图分类（66.97% vs 21.85%）** 大幅超越正则基线，但在完全未见实体名的严格盲测上 `tripleMicroF1` 为 **`0.1308`**（低于确定性正则 `0.3084`）。因此在 Java 生产链路中采用 **混合架构（Hybrid：确定性规则提取高精度三元组 + 轻量化神经网络提取隐式实体与能力意图）**。
3. **极端模糊图像与过置信幻觉（R11 / R15）**：在 R11 神经级联测试集中仍存在 4 例“高置信度但答案含事实错误”的漏网负例（`hybridFailureRecall = 92.06%`）；R15 实验亦验证 `VLM_Always_Cloud` 在 6 个不可读扫描件上产生 **2 例幻觉输出**，因此显式保留 `ocr_confidence < 0.25` 强制 `abstain -> UNREADABLE` 护栏。

---

## 4. 一键离线复现

```bash
python -B algo/reproduce_all.py --quick
```
