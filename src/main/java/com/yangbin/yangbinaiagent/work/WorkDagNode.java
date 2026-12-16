package com.yangbin.yangbinaiagent.work;

import java.util.List;

/** A role is selected from a closed catalogue; custom graphs cannot add tools or instructions. */
public record WorkDagNode(String id, String role, List<String> dependsOn, String skillId) {
    public WorkDagNode(String id, String role, List<String> dependsOn) { this(id, role, dependsOn, null); }
    public WorkDagNode {
        dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
        if (skillId != null) WorkDagTemplateRegistry.validateSkill(role, skillId);
    }
}
