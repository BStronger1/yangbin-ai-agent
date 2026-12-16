package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.coding.CodingPrReviewService;
import com.yangbin.yangbinaiagent.coding.CodingPrReviewService.HunkComment;
import com.yangbin.yangbinaiagent.coding.CodingPrReviewService.PrReviewRecord;
import com.yangbin.yangbinaiagent.security.UserContext;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/ai/coding/projects/{projectId}/pr-reviews")
public class CodingPrReviewController {
    private final CodingPrReviewService service;

    public CodingPrReviewController(CodingPrReviewService service) {
        this.service = service;
    }

    public record SaveReviewRequest(int issueNumber, String issueTitle, String branchName,
                                    int riskScore, boolean approvedForDraftPr,
                                    List<HunkComment> comments, String draftMarkdown) {}
    public record ApprovePushRequest(Boolean approve) {}

    @ModelAttribute
    public void guard(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        try {
            UserContext.current();
        } catch (IllegalStateException missing) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
    }

    @PostMapping
    public PrReviewRecord save(@PathVariable("projectId") String projectId, @RequestBody SaveReviewRequest req) {
        if (req == null) throw new IllegalArgumentException("PR review payload required");
        return service.saveReview(projectId, req.issueNumber(), req.issueTitle(), req.branchName(),
                req.riskScore(), req.approvedForDraftPr(), req.comments(), req.draftMarkdown());
    }

    @GetMapping
    public List<PrReviewRecord> list(@PathVariable("projectId") String projectId) {
        return service.list(projectId);
    }

    @PostMapping("/{reviewId}/approve-push")
    public PrReviewRecord approvePush(@PathVariable("projectId") String projectId,
                                      @PathVariable("reviewId") String reviewId,
                                      @RequestBody ApprovePushRequest req) {
        if (req == null || req.approve() == null) throw new IllegalArgumentException("请明确选择是否批准推送");
        return service.approvePush(projectId, reviewId, req.approve());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> bad(IllegalArgumentException ex) {
        return Map.of("message", ex.getMessage() == null ? "Invalid PR review request" : ex.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> conflict(IllegalStateException ex) {
        return Map.of("message", ex.getMessage() == null ? "高风险问题未解决" : ex.getMessage());
    }

    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> missing() {
        return Map.of("message", "PR 审阅记录不存在");
    }
}
