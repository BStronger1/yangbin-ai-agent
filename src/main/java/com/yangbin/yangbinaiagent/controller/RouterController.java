package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.router.SmartRouterService;
import com.yangbin.yangbinaiagent.router.RouterFeedbackStore;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/ai/router")
public class RouterController {
    private final SmartRouterService router;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private RouterFeedbackStore feedbackStore;
    public void setFeedbackStore(RouterFeedbackStore feedbackStore) { this.feedbackStore = feedbackStore; }
    public RouterController(SmartRouterService router) { this.router = router; }
    @GetMapping("/status")
    public Map<String,Object> status() { return router.status(); }
    public record FeedbackRequest(String requestId, String traceId, String originalTier, String requestedTier,
                                  String intent, String budgetMode, String reason) {}
    @PostMapping("/feedback")
    public Map<String,Object> feedback(@RequestBody FeedbackRequest request) {
        String owner = UserContext.current().id();
        var store = feedbackRequired();
        RouterFeedbackStore.FeedbackEntry entry;
        try {
            entry = store.record(owner, request.requestId(), request.traceId(), request.originalTier(),
                    request.requestedTier(), request.intent(), request.budgetMode(), request.reason());
        } catch (IllegalArgumentException invalid) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "Invalid feedback metadata");
        }
        return Map.of("id", entry.id(), "status", "recorded", "escalationFeedbackCount", store.summary(owner).get("escalationFeedbackCount"));
    }
    @GetMapping("/feedback")
    public Map<String,Object> feedback() {
        String owner = UserContext.current().id(); var store = feedbackRequired();
        var result = new java.util.LinkedHashMap<String,Object>(store.summary(owner));
        result.put("entries", store.recent(owner)); return result;
    }
    private RouterFeedbackStore feedbackRequired() {
        if (feedbackStore == null) throw new IllegalStateException("Router feedback unavailable");
        return feedbackStore;
    }
}
