package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.controller.CodingPrReviewController;
import com.yangbin.yangbinaiagent.coding.CodingPrReviewService.HunkComment;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CodingPrReviewServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UserContext.User ALICE = new UserContext.User("5".repeat(32), "user");
    private static final UserContext.User BOB = new UserContext.User("6".repeat(32), "user");

    @TempDir
    Path temp;

    @Test
    void persistsHunkAnchoredReviewsEnforcesHumanPushGateAndIsolatesOwners() throws Exception {
        var svc = new CodingPrReviewService(new AccountStorageRegistry(temp, 1 << 20, true));

        var risky = UserContext.call(ALICE, () -> svc.saveReview(
                "proj-1", 41, "Blocked high-risk diff", "fix/issue-41",
                50, false,
                List.of(new HunkComment("src/app.js", "@@ -1,2 +1,3 @@", 3, "CRITICAL", "secret_hint", "禁止硬编码密钥")),
                "# [Draft PR] Blocked"
        ));
        assertFalse(risky.approvedForDraftPr());
        assertThrows(IllegalStateException.class,
                () -> UserContext.call(ALICE, () -> svc.approvePush("proj-1", risky.reviewId(), true)));

        var clean = UserContext.call(ALICE, () -> svc.saveReview(
                "proj-1", 42, "Nullish fix", "fix/issue-42",
                0, true, List.of(), "# [Draft PR] (#42) Nullish fix"
        ));
        var approved = UserContext.call(ALICE, () -> svc.approvePush("proj-1", clean.reviewId(), true));
        assertTrue(approved.pushApprovedByHuman());

        assertThrows(java.util.NoSuchElementException.class,
                () -> UserContext.call(BOB, () -> svc.get("proj-1", clean.reviewId())));

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new CodingPrReviewController(svc)).build();
        mvc.perform(get("/ai/coding/projects/proj-1/pr-reviews")).andExpect(status().isUnauthorized());

        UserContext.call(ALICE, () -> {
            try {
                mvc.perform(post("/ai/coding/projects/proj-1/pr-reviews")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(JSON.writeValueAsString(Map.of(
                                        "issueNumber", 43,
                                        "issueTitle", "Clean patch",
                                        "branchName", "fix/issue-43",
                                        "riskScore", 0,
                                        "approvedForDraftPr", true,
                                        "comments", List.of(),
                                        "draftMarkdown", "# Draft 43"
                                ))))
                        .andExpect(status().isOk());
                return null;
            } catch (Exception e) { throw new RuntimeException(e); }
        });
    }
}
