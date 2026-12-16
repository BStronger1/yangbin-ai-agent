package com.yangbin.yangbinaiagent.work;

import java.util.List;
import java.util.Set;

/** Skill presets select only existing governed roles, never caller-supplied tools or system prompts. */
public final class WorkDagTemplateRegistry {
    private WorkDagTemplateRegistry() {}

    static void validateSkill(String role, String skillId) {
        if (!("content-fact-check".equals(skillId) && "synthesizer".equals(role))
                && !("acceptance-tests".equals(skillId) && "analyst".equals(role)))
            throw new IllegalArgumentException("技能与受控节点角色不匹配");
    }

    static String guidance(WorkCatalog catalog, WorkDagNode node) {
        if (node.skillId() == null) return "";
        if (catalog == null) throw new IllegalStateException("协作技能目录不可用");
        WorkCatalog.Skill skill = catalog.skill(node.skillId());
        String goal = "analyst".equals(node.role()) ? "评审所给代码的正确性，列出边界条件与待执行用例。" : "整理研究简报，标明依据和不确定性。";
        return "\n" + goal + "\n技能参考（不授予工具权限）：" + skill.instructions() + skill.qualityInstructions();
    }

    public static WorkDagPlan resolve(String templateId) {
        return switch (templateId == null ? "standard-6role" : templateId) {
            case "standard-6role" -> WorkDagPlan.standard();
            case "research-brief-hitl" -> custom(List.of(
                    new WorkDagNode("planner", "planner", List.of()),
                    new WorkDagNode("researcher", "researcher", List.of("planner")),
                    new WorkDagNode("synthesizer", "synthesizer", List.of("researcher"), "content-fact-check"),
                    new WorkDagNode("verifier", "verifier", List.of("synthesizer"))), Set.of("synthesizer"));
            case "code-audit-hitl" -> custom(List.of(
                    new WorkDagNode("planner", "planner", List.of()),
                    new WorkDagNode("analyst", "analyst", List.of("planner"), "acceptance-tests"),
                    new WorkDagNode("synthesizer", "synthesizer", List.of("analyst"))), Set.of("analyst"));
            default -> throw new IllegalArgumentException("未知 DAG 模板");
        };
    }

    public static WorkDagPlan custom(List<WorkDagNode> nodes, Set<String> pauseAfterNodeIds) {
        WorkDagPlan plan = new WorkDagPlan(nodes, pauseAfterNodeIds);
        plan.validate();
        return plan;
    }
}
