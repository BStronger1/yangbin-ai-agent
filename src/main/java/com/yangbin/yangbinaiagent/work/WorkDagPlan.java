package com.yangbin.yangbinaiagent.work;

import java.util.*;

/** Bounded, acyclic role graph. Validation is repeated when a disk checkpoint is restored. */
public record WorkDagPlan(List<WorkDagNode> nodes, Set<String> pauseAfterNodeIds) {
    public WorkDagPlan(List<WorkDagNode> nodes) { this(nodes, Set.of()); }
    public static final int MAX_NODES = 8;
    public static final Set<String> ROLES = Set.of("planner", "researcher", "analyst", "synthesizer", "verifier", "reviser");
    public WorkDagPlan {
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
        pauseAfterNodeIds = pauseAfterNodeIds == null ? Set.of() : Set.copyOf(pauseAfterNodeIds);
    }
    public static WorkDagPlan standard() {
        return new WorkDagPlan(List.of(new WorkDagNode("planner", "planner", List.of()),
                new WorkDagNode("researcher", "researcher", List.of("planner")),
                new WorkDagNode("analyst", "analyst", List.of("planner")),
                new WorkDagNode("synthesizer", "synthesizer", List.of("researcher", "analyst")),
                new WorkDagNode("verifier", "verifier", List.of("synthesizer")),
                new WorkDagNode("reviser", "reviser", List.of("verifier"))));
    }
    /** Kahn sorting rejects cycles and dangling dependencies before any work is admitted. */
    public List<WorkDagNode> validate() {
        if (nodes.isEmpty() || nodes.size() > MAX_NODES) throw new IllegalArgumentException("DAG 必须包含 1–8 个节点");
        Map<String, WorkDagNode> byId = new LinkedHashMap<>(); Set<String> roles = new HashSet<>();
        for (WorkDagNode node : nodes) {
            if (node == null || node.id() == null || !node.id().matches("[a-zA-Z][a-zA-Z0-9_-]{0,47}")
                    || !ROLES.contains(Objects.toString(node.role(), "")) || (!roles.add(node.role()) && !Set.of("analyst", "researcher").contains(node.role()))
                    || byId.putIfAbsent(node.id(), node) != null)
                throw new IllegalArgumentException("DAG 节点编号或角色无效，仅分析与检索可重复");
        }
        if (!byId.keySet().containsAll(pauseAfterNodeIds)) throw new IllegalArgumentException("检查点必须指向已有节点");
        Map<String, Integer> degrees = new LinkedHashMap<>();
        for (WorkDagNode node : nodes) {
            if (new HashSet<>(node.dependsOn()).size() != node.dependsOn().size()
                    || node.dependsOn().stream().anyMatch(id -> !byId.containsKey(id)))
                throw new IllegalArgumentException("DAG 存在悬空或重复依赖");
            degrees.put(node.id(), node.dependsOn().size());
        }
        Deque<String> ready = new ArrayDeque<>(); degrees.forEach((id, degree) -> { if (degree == 0) ready.add(id); });
        List<WorkDagNode> sorted = new ArrayList<>();
        while (!ready.isEmpty()) {
            String id = ready.remove(); sorted.add(byId.get(id));
            for (WorkDagNode node : nodes) if (node.dependsOn().contains(id)
                    && degrees.compute(node.id(), (key, value) -> value - 1) == 0) ready.add(node.id());
        }
        if (sorted.size() != nodes.size()) throw new IllegalArgumentException("DAG 不允许环路");
        Map<String, Set<String>> ancestors = new HashMap<>();
        for (WorkDagNode node : sorted) {
            Set<String> previous = new HashSet<>();
            for (String dependency : node.dependsOn()) { previous.add(byId.get(dependency).role()); previous.addAll(ancestors.get(dependency)); }
            ancestors.put(node.id(), previous);
            if (node.role().equals("verifier") && !previous.contains("synthesizer"))
                throw new IllegalArgumentException("质检节点必须依赖综合草稿节点");
            if (node.role().equals("reviser") && !previous.contains("verifier"))
                throw new IllegalArgumentException("修订节点必须依赖确定性质检节点");
        }
        return List.copyOf(sorted);
    }
}
