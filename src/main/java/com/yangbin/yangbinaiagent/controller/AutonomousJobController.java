package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.scheduler.AutonomousJobService;
import com.yangbin.yangbinaiagent.scheduler.AutonomousJobService.ScheduledJob;
import com.yangbin.yangbinaiagent.security.UserContext;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/ai/scheduler")
public class AutonomousJobController {
    private final AutonomousJobService service;

    public AutonomousJobController(AutonomousJobService service) {
        this.service = service;
    }

    public record CreateJobRequest(String name, String cronExpr, String targetMode, String promptTemplate,
                                   double maxUsdPerRun, int maxRetries, String webhookSecret) {}
    public record TriggerRequest(double costUsd, boolean simulateFailure, String note) {}
    public record WebhookTriggerRequest(String rawBody, long timestampSec, String signatureHex, double costUsd) {}

    @ModelAttribute
    public void guard(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        try {
            UserContext.current();
        } catch (IllegalStateException missing) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
    }

    @GetMapping("/capabilities")
    public Map<String, Object> capabilities() {
        return service.capabilities();
    }

    @GetMapping("/jobs")
    public List<ScheduledJob> list() {
        return service.list();
    }

    @PostMapping("/jobs")
    public ScheduledJob create(@RequestBody CreateJobRequest req) {
        if (req == null) throw new IllegalArgumentException("Job payload required");
        return service.createJob(req.name(), req.cronExpr(), req.targetMode(), req.promptTemplate(),
                req.maxUsdPerRun(), req.maxRetries(), req.webhookSecret());
    }

    @PostMapping("/jobs/{id}/trigger")
    public ScheduledJob trigger(@PathVariable("id") String id, @RequestBody TriggerRequest req) {
        if (req == null) throw new IllegalArgumentException("Trigger payload required");
        return service.executeRun(id, req.costUsd(), req.simulateFailure(), req.note());
    }

    @PostMapping("/jobs/{id}/webhook")
    public ScheduledJob webhook(@PathVariable("id") String id, @RequestBody WebhookTriggerRequest req) {
        if (req == null) throw new IllegalArgumentException("Webhook payload required");
        return service.verifyWebhookAndTrigger(id, req.rawBody(), req.timestampSec(), req.signatureHex(), req.costUsd());
    }

    @PostMapping("/jobs/{id}/replay")
    public ScheduledJob replay(@PathVariable("id") String id) {
        return service.replayDeadLetter(id);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> bad(IllegalArgumentException ex) {
        return Map.of("message", ex.getMessage() == null ? "Invalid scheduler request" : ex.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> conflict(IllegalStateException ex) {
        return Map.of("message", ex.getMessage() == null ? "调度器未开启或状态受限" : ex.getMessage());
    }

    @ExceptionHandler(SecurityException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String, String> forbidden(SecurityException ex) {
        return Map.of("message", ex.getMessage() == null ? "Webhook 验签失败" : ex.getMessage());
    }

    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> missing() {
        return Map.of("message", "定时任务不存在");
    }
}
