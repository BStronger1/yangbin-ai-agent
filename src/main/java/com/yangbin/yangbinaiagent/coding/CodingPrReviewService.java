package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.*;

/** Account-isolated WAL store for hunk-anchored automated code review comments and Draft PR checklists. */
@Service
public class CodingPrReviewService {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record HunkComment(String file, String hunk, int line, String severity, String rule, String message) {}

    public record PrReviewRecord(String reviewId, String ownerId, String projectId, int issueNumber,
                                 String issueTitle, String branchName, int riskScore, boolean approvedForDraftPr,
                                 boolean pushApprovedByHuman, List<HunkComment> comments,
                                 String draftMarkdown, long updatedAtMs) {}

    private final AccountStorageRegistry.Namespace<PrReviewRecord> store;

    public CodingPrReviewService(AccountStorageRegistry registry) {
        this.store = registry.register("coding-pr-reviews", new WalSegmentedStore.Codec<>() {
            @Override
            public String encode(String owner, PrReviewRecord value) throws IOException {
                return JSON.writeValueAsString(new Envelope(owner, value));
            }

            @Override
            public PrReviewRecord decode(String owner, String json) throws IOException {
                var node = JSON.readTree(json);
                if (!owner.equals(node.path("owner").textValue())) throw new IOException("Foreign PR review frame");
                return JSON.treeToValue(node.required("value"), PrReviewRecord.class);
            }

            @Override
            public String key(PrReviewRecord value) { return value.reviewId(); }

            @Override
            public long timestampMs(PrReviewRecord value) { return value.updatedAtMs(); }
        }, 128);
    }

    private record Envelope(String owner, PrReviewRecord value) {}

    public PrReviewRecord saveReview(String projectId, int issueNumber, String issueTitle, String branchName,
                                     int riskScore, boolean approvedForDraftPr, List<HunkComment> comments,
                                     String draftMarkdown) {
        String owner = UserContext.current().id();
        if (projectId == null || projectId.isBlank()) throw new IllegalArgumentException("Project ID required");
        if (issueNumber < 1) throw new IllegalArgumentException("Invalid issue number");
        List<HunkComment> clean = comments == null ? List.of() : List.copyOf(comments);
        var record = new PrReviewRecord(UUID.randomUUID().toString(), owner, projectId.trim(), issueNumber,
                Objects.toString(issueTitle, "").trim(), Objects.toString(branchName, "").trim(),
                Math.max(0, Math.min(100, riskScore)), approvedForDraftPr, false, clean,
                Objects.toString(draftMarkdown, ""), System.currentTimeMillis());
        store.open(owner).append(record);
        return record;
    }

    public PrReviewRecord approvePush(String projectId, String reviewId, boolean approve) {
        String owner = UserContext.current().id();
        PrReviewRecord existing = get(projectId, reviewId);
        if (approve && !existing.approvedForDraftPr()) {
            throw new IllegalStateException("高风险 Hunk 未清零，禁止放行推送");
        }
        PrReviewRecord updated = new PrReviewRecord(existing.reviewId(), owner, existing.projectId(),
                existing.issueNumber(), existing.issueTitle(), existing.branchName(), existing.riskScore(),
                existing.approvedForDraftPr(), approve, existing.comments(), existing.draftMarkdown(),
                System.currentTimeMillis());
        store.open(owner).append(updated);
        return updated;
    }

    public List<PrReviewRecord> list(String projectId) {
        String owner = UserContext.current().id();
        return store.open(owner).records().reversed().stream()
                .filter(r -> projectId == null || projectId.equals(r.projectId())).toList();
    }

    public PrReviewRecord get(String projectId, String reviewId) {
        String owner = UserContext.current().id();
        PrReviewRecord found = store.open(owner).get(reviewId).orElseThrow(NoSuchElementException::new);
        if (!Objects.equals(projectId, found.projectId())) throw new NoSuchElementException();
        return found;
    }
}
