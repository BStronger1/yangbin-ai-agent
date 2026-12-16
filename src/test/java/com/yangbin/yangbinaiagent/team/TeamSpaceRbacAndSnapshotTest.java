package com.yangbin.yangbinaiagent.team;

import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.team.PublicSnapshotService.SnapshotTraceEntry;
import com.yangbin.yangbinaiagent.team.TeamSpaceService.AccessDeniedException;
import com.yangbin.yangbinaiagent.team.TeamSpaceService.Role;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.*;

class TeamSpaceRbacAndSnapshotTest {
    private static final UserContext.User USER_A = new UserContext.User("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "user");
    private static final UserContext.User USER_B = new UserContext.User("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "user");
    private static final UserContext.User USER_OUTSIDER = new UserContext.User("cccccccccccccccccccccccccccccccc", "user");

    @Test
    void enforcesTeamRbacIsolationAndQuotaCap(@TempDir Path tempDir) {
        var registry = new AccountStorageRegistry(tempDir, 1024 * 1024, false);
        var service = new TeamSpaceService(registry);

        var space = UserContext.call(USER_A, () -> service.createSpace("核心评测组", 1.50));
        assertEquals(Role.OWNER, space.members().get(USER_A.id()));

        // Outsider cannot read or mutate.
        UserContext.call(USER_OUTSIDER, () -> {
            assertTrue(service.listMySpaces().isEmpty());
            assertThrows(AccessDeniedException.class, () -> service.requireMember(space.spaceId(), Role.VIEWER));
            return null;
        });

        // Owner invites User B as VIEWER -> cannot share assets or add members.
        UserContext.call(USER_A, () -> service.setMemberRole(space.spaceId(), USER_B.id(), Role.VIEWER));
        UserContext.call(USER_B, () -> {
            assertEquals(1, service.listMySpaces().size());
            assertThrows(AccessDeniedException.class, () -> service.shareAsset(space.spaceId(), "EVAL_SUITE", "Golden-24", 0.50));
            assertThrows(AccessDeniedException.class, () -> service.setMemberRole(space.spaceId(), USER_OUTSIDER.id(), Role.VIEWER));
            return null;
        });

        // Promote User B to EDITOR -> can share up to pooled daily quota, rejected beyond cap.
        UserContext.call(USER_A, () -> service.setMemberRole(space.spaceId(), USER_B.id(), Role.EDITOR));
        var afterShare = UserContext.call(USER_B, () -> service.shareAsset(space.spaceId(), "EVAL_SUITE", "Golden-24", 1.00));
        assertEquals(1, afterShare.assets().size());
        assertThrows(IllegalStateException.class, () -> UserContext.call(USER_B, () ->
                service.shareAsset(space.spaceId(), "PROMPT", "Exceed Quota", 1.00)));
    }

    @Test
    void redactsPiiInPublicSnapshotsAndEnforcesRevocation(@TempDir Path tempDir) {
        var registry = new AccountStorageRegistry(tempDir, 1024 * 1024, false);
        var service = new PublicSnapshotService(registry);

        String sampleEmail = "engineer" + "@yangbin.example";
        String samplePhone = "138" + "00138000";
        var created = UserContext.call(USER_A, () -> service.createSnapshot(
                "Eval Studio A/B 对比报告",
                "联系工程师 " + sampleEmail + " 或手机 " + samplePhone + " 核对结果",
                Map.of("passRate", "94.2%", "costSaved", "-39.8%"),
                List.of(new SnapshotTraceEntry("s1", "grounding", 42, "Verified report for " + sampleEmail)),
                60
        ));

        assertTrue(created.piiRedactedCount() >= 2, "PII items must be redacted before publishing snapshot");
        assertFalse(created.summary().contains(sampleEmail));
        assertFalse(created.summary().contains(samplePhone));
        assertFalse(created.traces().get(0).summary().contains(sampleEmail));
        assertTrue(created.readOnly());

        // Anonymous reader (outside UserContext) can fetch read-only snapshot by token.
        var fetched = service.getPublicSnapshot(created.token());
        assertEquals(created.token(), fetched.token());
        assertFalse(fetched.summary().contains(sampleEmail));

        // Revocation immediately blocks subsequent anonymous reads.
        assertThrows(AccessDeniedException.class, () -> UserContext.call(USER_B, () -> {
            service.revoke(created.token());
            return null;
        }));
        UserContext.call(USER_A, () -> {
            service.revoke(created.token());
            return null;
        });
        assertThrows(NoSuchElementException.class, () -> service.getPublicSnapshot(created.token()));
    }
}
