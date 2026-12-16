package com.yangbin.yangbinaiagent.security;

import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import org.springframework.ai.chat.messages.*;
import java.util.*;

/** Text-only outbound gate. Binary images are not OCR-inspected here. Metadata never includes prompt text. */
public final class PiiOutboundMessages {
    private PiiOutboundMessages() {}
    public record Result(List<Message> messages, PiiGuardService.Summary summary) {}
    public static Result inspect(PiiGuardService guard, List<Message> messages) {
        if (guard == null || !guard.isOutboundEnabled()) return new Result(messages, null);
        var inspector = new Inspector(guard); var safe = new ArrayList<Message>();
        for (var message : messages) {
            if (message instanceof ToolResponseMessage tool) {
                var responses = tool.getResponses().stream().map(r -> new ToolResponseMessage.ToolResponse(r.id(), r.name(), inspector.text(r.responseData()))).toList();
                safe.add(new ToolResponseMessage(responses, tool.getMetadata()));
            } else {
                String text = inspector.text(Objects.toString(message.getText(), ""));
                if (message instanceof UserMessage user) safe.add(UserMessage.builder().text(text).media(user.getMedia()).metadata(user.getMetadata()).build());
                else if (message instanceof AssistantMessage assistant) {
                    var calls = assistant.getToolCalls().stream().map(c -> new AssistantMessage.ToolCall(c.id(), c.type(), c.name(), inspector.text(c.arguments()))).toList();
                    safe.add(new AssistantMessage(text, assistant.getMetadata(), calls, assistant.getMedia()));
                } else if (message instanceof SystemMessage) safe.add(new SystemMessage(text));
                else throw new IllegalArgumentException("Unsupported outbound message type");
            }
        }
        return new Result(List.copyOf(safe), inspector.summary);
    }
    private static final class Inspector {
        final PiiGuardService guard;
        PiiGuardService.Summary summary = new PiiGuardService.Summary("pass", List.of(), 0);
        Inspector(PiiGuardService guard) { this.guard = guard; }
        String text(String text) { var result = guard.inspectOutbound(text); summary = PiiGuardService.merge(summary, result.summary()); return result.sanitizedText(); }
    }
    public static void trace(TaskTraceStore store, String requestId, PiiGuardService.Summary summary) {
        if (store == null || summary == null || "pass".equals(summary.action())) return;
        try { store.recordSpan(UserContext.current().id(), requestId, "pii_guard", "pii_guard",
                "blocked".equals(summary.action()) ? "FAILED" : "SUCCEEDED", 0,
                Map.of("action", summary.action(), "categories", summary.categories(), "redactedCount", summary.redactedCount()));
            if ("blocked".equals(summary.action())) store.completeTaskTrace(UserContext.current().id(), requestId, "FAILED", "model_call");
        }
        catch (RuntimeException ignored) { /* Optional content-free telemetry never bypasses or interrupts the gate. */ }
    }
}
