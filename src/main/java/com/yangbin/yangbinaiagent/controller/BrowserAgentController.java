package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.browser.BrowserAgentService;
import com.yangbin.yangbinaiagent.browser.BrowserAgentService.BrowserTask;
import com.yangbin.yangbinaiagent.security.UserContext;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/ai/browser-agent")
public class BrowserAgentController {
    private final BrowserAgentService service;

    public BrowserAgentController(BrowserAgentService service) {
        this.service = service;
    }

    public record CreateTaskRequest(String url, List<Map<String, String>> steps) {}
    public record ApprovalRequest(int stepIndex, Boolean approve, String decisionNote) {}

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

    @GetMapping("/tasks")
    public List<BrowserTask> list() {
        return service.list();
    }

    @PostMapping("/tasks")
    public BrowserTask create(@RequestBody CreateTaskRequest req) {
        if (req == null) throw new IllegalArgumentException("Browser task payload required");
        return service.createTask(req.url(), req.steps());
    }

    @PostMapping("/tasks/{id}/approve")
    public BrowserTask approve(@PathVariable("id") String id, @RequestBody ApprovalRequest req) {
        if (req == null || req.approve() == null) throw new IllegalArgumentException("请明确选择审批或拒绝");
        return service.approveStep(id, req.stepIndex(), req.approve(), req.decisionNote());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> bad(IllegalArgumentException ex) {
        return Map.of("message", ex.getMessage() == null ? "Invalid browser task" : ex.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> conflict(IllegalStateException ex) {
        return Map.of("message", ex.getMessage() == null ? "受控浏览器操作未开启或状态不允许" : ex.getMessage());
    }

    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> missing() {
        return Map.of("message", "浏览器任务不存在");
    }
}
