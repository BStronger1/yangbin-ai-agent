package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.controller.AutonomousJobController;
import com.yangbin.yangbinaiagent.scheduler.AutonomousJobService;
import com.yangbin.yangbinaiagent.scheduler.CronExpressionParser;
import com.yangbin.yangbinaiagent.scheduler.SchedulerProperties;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AutonomousSchedulerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UserContext.User ALICE = new UserContext.User("3".repeat(32), "user");
    private static final UserContext.User BOB = new UserContext.User("4".repeat(32), "user");

    @TempDir
    Path temp;

    @Test
    void cronParserNextFiveRunsAndValidation() {
        long anchor = Instant.parse("2026-12-17T00:00:00Z").toEpochMilli();
        List<Long> runs = CronExpressionParser.parse("*/15 2 * * *").nextRunsEpochMs(anchor, 5);
        assertEquals(5, runs.size());
        assertEquals("2026-12-17T02:00:00Z", Instant.ofEpochMilli(runs.get(0)).toString());
        assertEquals("2026-12-17T02:15:00Z", Instant.ofEpochMilli(runs.get(1)).toString());
        assertEquals("2026-12-18T02:00:00Z", Instant.ofEpochMilli(runs.get(4)).toString());

        assertThrows(IllegalArgumentException.class, () -> CronExpressionParser.parse("bad cron"));
        assertThrows(IllegalArgumentException.class, () -> CronExpressionParser.parse("61 * * * *"));
    }

    @Test
    void failClosedDefaultHmacWebhookReplayWindowUsdCapAndDeadLetterReplay() throws Exception {
        SchedulerProperties disabled = new SchedulerProperties();
        assertFalse(disabled.isEnabled());
        var registry = new AccountStorageRegistry(temp, 1 << 20, true);
        var disabledSvc = new AutonomousJobService(disabled, registry, null);

        var draft = UserContext.call(ALICE, () -> disabledSvc.createJob(
                "每日回归", "0 2 * * *", "eval_ab", "run", 0.25, 2, "my-webhook-secret"));
        assertThrows(IllegalStateException.class, () -> UserContext.call(ALICE,
                () -> disabledSvc.executeRun(draft.jobId(), 0.10, false, "")));

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new AutonomousJobController(disabledSvc)).build();
        mvc.perform(get("/ai/scheduler/jobs")).andExpect(status().isUnauthorized());

        SchedulerProperties enabled = new SchedulerProperties();
        enabled.setEnabled(true);
        var svc = new AutonomousJobService(enabled, new AccountStorageRegistry(temp, 1 << 20, true), null);

        // Bob cannot see Alice's job.
        assertTrue(UserContext.call(BOB, svc::list).isEmpty());

        // Over-budget stopped.
        assertThrows(IllegalArgumentException.class, () -> UserContext.call(ALICE,
                () -> svc.executeRun(draft.jobId(), 0.50, false, "")));

        // Webhook HMAC-SHA256 verification + stale timestamp replay check.
        long nowSec = System.currentTimeMillis() / 1000L;
        String sig = AutonomousJobService.signPayloadHex("my-webhook-secret", nowSec, "{\"ok\":true}");
        assertThrows(SecurityException.class, () -> UserContext.call(ALICE,
                () -> svc.verifyWebhookAndTrigger(draft.jobId(), "{\"ok\":true}", nowSec - 900, sig, 0.05)));
        assertThrows(SecurityException.class, () -> UserContext.call(ALICE,
                () -> svc.verifyWebhookAndTrigger(draft.jobId(), "{\"ok\":true}", nowSec, "deadbeef", 0.05)));
        var webhookTriggered = UserContext.call(ALICE,
                () -> svc.verifyWebhookAndTrigger(draft.jobId(), "{\"ok\":true}", nowSec, sig, 0.05));
        assertEquals(0.05, webhookTriggered.spentUsdTotal(), 1e-4);

        // Consecutive failures move job to DEAD_LETTER until explicit replay.
        UserContext.call(ALICE, () -> svc.executeRun(draft.jobId(), 0.05, true, "fail 1"));
        var dlq = UserContext.call(ALICE, () -> svc.executeRun(draft.jobId(), 0.05, true, "upstream timeout"));
        assertEquals("DEAD_LETTER", dlq.state());
        assertThrows(IllegalStateException.class, () -> UserContext.call(ALICE,
                () -> svc.executeRun(draft.jobId(), 0.05, false, "")));

        var replayed = UserContext.call(ALICE, () -> svc.replayDeadLetter(draft.jobId()));
        assertEquals("ACTIVE", replayed.state());
        assertEquals(0, replayed.consecutiveFailures());

        Path fixture = Path.of("target/v110-f06-fixture.json");
        Files.createDirectories(fixture.getParent());
        Files.writeString(fixture, JSON.writeValueAsString(Map.of("dlqJob", dlq, "replayedJob", replayed)));
    }
}
