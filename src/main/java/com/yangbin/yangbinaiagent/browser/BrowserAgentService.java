package com.yangbin.yangbinaiagent.browser;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.browser.BrowserActionPolicy.ActionKind;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.*;

/** Account-isolated, WAL-backed Browser Action Agent with explicit HITL gates for side effects. */
@Service
public class BrowserAgentService {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record DomTarget(int boxId, String tag, String label, int x, int y, int width, int height) {}

    public record PlannedStep(int index, ActionKind kind, String target, String valuePreview,
                              String status, boolean hitlRequired, String decisionNote) {}

    public record BrowserTask(String taskId, String ownerId, String targetUrl, String status,
                              int pausedStepIndex, List<PlannedStep> steps,
                              List<DomTarget> domTargets, List<List<String>> extractedTable,
                              long createdAtMs, long updatedAtMs) {}

    private final BrowserAgentProperties props;
    private final AccountStorageRegistry.Namespace<BrowserTask> store;
    private final AgentEventBus events;

    public BrowserAgentService(BrowserAgentProperties props, AccountStorageRegistry registry, AgentEventBus events) {
        this.props = props;
        this.events = events;
        this.store = registry.register("browser-agent", new WalSegmentedStore.Codec<>() {
            @Override
            public String encode(String owner, BrowserTask value) throws IOException {
                return JSON.writeValueAsString(new Envelope(owner, value));
            }

            @Override
            public BrowserTask decode(String owner, String json) throws IOException {
                var node = JSON.readTree(json);
                if (!owner.equals(node.path("owner").textValue())) throw new IOException("Foreign browser task frame");
                return JSON.treeToValue(node.required("value"), BrowserTask.class);
            }

            @Override
            public String key(BrowserTask value) { return value.taskId(); }

            @Override
            public long timestampMs(BrowserTask value) { return value.updatedAtMs(); }
        }, 128);
    }

    private record Envelope(String owner, BrowserTask value) {}

    public Map<String, Object> capabilities() {
        return Map.of("enabled", props.isEnabled(), "maxSteps", props.getMaxSteps(),
                "allowedHostCount", props.getAllowedHosts().size());
    }

    public BrowserTask createTask(String rawUrl, List<Map<String, String>> rawSteps) {
        String owner = UserContext.current().id();
        if (!props.isEnabled()) {
            throw new IllegalStateException("受控浏览器操作默认关闭 (app.browser-agent.enabled=false)");
        }
        String url = BrowserActionPolicy.validatePublicHttpsUrl(rawUrl, props.getAllowedHosts());
        if (rawSteps == null || rawSteps.isEmpty() || rawSteps.size() > props.getMaxSteps()) {
            throw new IllegalArgumentException("步骤数须为 1–" + props.getMaxSteps());
        }
        List<PlannedStep> planned = new ArrayList<>(rawSteps.size());
        int paused = -1;
        for (int i = 0; i < rawSteps.size(); i++) {
            var item = rawSteps.get(i);
            ActionKind kind = ActionKind.parse(item.get("kind"));
            String target = Objects.toString(item.get("target"), "").trim();
            String val = Objects.toString(item.get("valuePreview"), "").trim();
            boolean hitl = kind.requiresHitl();
            String st;
            if (paused >= 0) {
                st = "PENDING";
            } else if (hitl) {
                st = "AWAITING_HITL";
                paused = i;
            } else {
                st = "COMPLETED";
            }
            planned.add(new PlannedStep(i, kind, target, val.length() > 120 ? val.substring(0, 120) : val, st, hitl, ""));
        }
        long now = System.currentTimeMillis();
        String taskId = UUID.randomUUID().toString();
        String taskStatus = paused >= 0 ? "AWAITING_HITL" : "COMPLETED";
        BrowserTask task = new BrowserTask(taskId, owner, url, taskStatus, paused, List.copyOf(planned),
                List.of(), List.of(), now, now);
        store.open(owner).append(task);
        emitAudit(owner, taskId, taskStatus);
        return task;
    }

    public BrowserTask approveStep(String taskId, int stepIndex, boolean approve, String decisionNote) {
        String owner = UserContext.current().id();
        BrowserTask existing = get(taskId);
        if (!"AWAITING_HITL".equals(existing.status()) || existing.pausedStepIndex() != stepIndex) {
            throw new IllegalStateException("当前任务或步骤不处于等待人工审批状态");
        }
        List<PlannedStep> updated = new ArrayList<>(existing.steps());
        PlannedStep cur = updated.get(stepIndex);
        String note = decisionNote == null ? "" : decisionNote.trim();
        if (!approve) {
            updated.set(stepIndex, new PlannedStep(cur.index(), cur.kind(), cur.target(), cur.valuePreview(),
                    "REJECTED", true, note.isEmpty() ? "人工拒绝执行高风险操作" : note));
            BrowserTask rejected = new BrowserTask(existing.taskId(), owner, existing.targetUrl(), "CANCELLED",
                    -1, List.copyOf(updated), existing.domTargets(), existing.extractedTable(),
                    existing.createdAtMs(), System.currentTimeMillis());
            store.open(owner).append(rejected);
            emitAudit(owner, taskId, "CANCELLED");
            return rejected;
        }
        updated.set(stepIndex, new PlannedStep(cur.index(), cur.kind(), cur.target(), cur.valuePreview(),
                "COMPLETED", true, note.isEmpty() ? "人工审批通过" : note));
        int nextPaused = -1;
        for (int i = stepIndex + 1; i < updated.size(); i++) {
            PlannedStep s = updated.get(i);
            if (s.hitlRequired()) {
                updated.set(i, new PlannedStep(s.index(), s.kind(), s.target(), s.valuePreview(),
                        "AWAITING_HITL", true, ""));
                nextPaused = i;
                break;
            }
            updated.set(i, new PlannedStep(s.index(), s.kind(), s.target(), s.valuePreview(),
                    "COMPLETED", false, ""));
        }
        String nextStatus = nextPaused >= 0 ? "AWAITING_HITL" : "COMPLETED";
        BrowserTask resumed = new BrowserTask(existing.taskId(), owner, existing.targetUrl(), nextStatus,
                nextPaused, List.copyOf(updated), existing.domTargets(), existing.extractedTable(),
                existing.createdAtMs(), System.currentTimeMillis());
        store.open(owner).append(resumed);
        emitAudit(owner, taskId, nextStatus);
        return resumed;
    }

    public List<BrowserTask> list() {
        return store.open(UserContext.current().id()).records().reversed();
    }

    public BrowserTask get(String taskId) {
        if (taskId == null || taskId.isBlank()) throw new IllegalArgumentException("Task ID required");
        return store.open(UserContext.current().id()).get(taskId).orElseThrow(NoSuchElementException::new);
    }

    private void emitAudit(String owner, String taskId, String statusLabel) {
        if (events == null) return;
        events.publish(new AgentRuntimeEvent(null, null, taskId, owner,
                AgentRuntimeEvent.Workspace.AGENT, AgentRuntimeEvent.Stage.SECURITY,
                AgentRuntimeEvent.EventType.SECURITY_AUDIT,
                "CANCELLED".equals(statusLabel) ? AgentRuntimeEvent.Status.BLOCKED : AgentRuntimeEvent.Status.SUCCEEDED,
                System.currentTimeMillis(), Map.of("sourceType", "tool")));
    }
}
