package com.yangbin.yangbinaiagent.scheduler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Account-isolated autonomous Cron/Webhook jobs with USD budget cap and dead-letter replay. */
@Service
public class AutonomousJobService {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record ScheduledJob(String jobId, String ownerId, String name, String cronExpr,
                               String targetMode, String promptTemplate, double maxUsdPerRun,
                               double spentUsdTotal, int maxRetries, int consecutiveFailures,
                               String state, List<Long> nextRunsMs, String webhookHmacSha256Hint,
                               String deadLetterReason, long lastRunMs, long updatedAtMs) {}

    private record StoredJob(ScheduledJob job, String secretSalt) {}

    private final SchedulerProperties props;
    private final AccountStorageRegistry.Namespace<StoredJob> store;
    private final AgentEventBus events;

    public AutonomousJobService(SchedulerProperties props, AccountStorageRegistry registry, AgentEventBus events) {
        this.props = props;
        this.events = events;
        this.store = registry.register("autonomous-jobs", new WalSegmentedStore.Codec<>() {
            @Override
            public String encode(String owner, StoredJob value) throws IOException {
                return JSON.writeValueAsString(new Envelope(owner, value));
            }

            @Override
            public StoredJob decode(String owner, String json) throws IOException {
                var node = JSON.readTree(json);
                if (!owner.equals(node.path("owner").textValue())) throw new IOException("Foreign job frame");
                return JSON.treeToValue(node.required("value"), StoredJob.class);
            }

            @Override
            public String key(StoredJob value) { return value.job().jobId(); }

            @Override
            public long timestampMs(StoredJob value) { return value.job().updatedAtMs(); }
        }, 128);
    }

    private record Envelope(String owner, StoredJob value) {}

    public Map<String, Object> capabilities() {
        return Map.of("enabled", props.isEnabled(),
                "webhookReplayWindowSec", props.getWebhookReplayWindowSec(),
                "maxUsdPerRunCap", props.getMaxUsdPerRunCap());
    }

    public ScheduledJob createJob(String name, String cronExpr, String targetMode, String promptTemplate,
                                  double maxUsdPerRun, int maxRetries, String webhookSecret) {
        String owner = UserContext.current().id();
        if (name == null || name.isBlank() || name.length() > 80) throw new IllegalArgumentException("任务名称需 1–80 字符");
        if (!Double.isFinite(maxUsdPerRun) || maxUsdPerRun <= 0 || maxUsdPerRun > props.getMaxUsdPerRunCap()) {
            throw new IllegalArgumentException("单次预算上限超出范围");
        }
        int retries = Math.max(1, Math.min(maxRetries, 5));
        CronExpressionParser parsed = CronExpressionParser.parse(cronExpr);
        long now = System.currentTimeMillis();
        List<Long> nextRuns = parsed.nextRunsEpochMs(now, 5);
        String cleanMode = Set.of("eval_ab", "deep_research", "work_dag").contains(Objects.toString(targetMode, ""))
                ? targetMode : "eval_ab";
        String secret = (webhookSecret == null || webhookSecret.isBlank())
                ? UUID.randomUUID().toString() : webhookSecret.trim();
        ScheduledJob job = new ScheduledJob(UUID.randomUUID().toString(), owner, name.trim(), parsed.normalized(),
                cleanMode, Objects.toString(promptTemplate, "").trim(), maxUsdPerRun, 0.0, retries, 0,
                "ACTIVE", nextRuns, sha256Hex(secret).substring(0, 12), "", 0L, now);
        store.open(owner).append(new StoredJob(job, secret));
        return job;
    }

    public List<ScheduledJob> list() {
        return store.open(UserContext.current().id()).records().reversed().stream().map(StoredJob::job).toList();
    }

    public ScheduledJob get(String jobId) {
        return getStored(UserContext.current().id(), jobId).job();
    }

    public ScheduledJob executeRun(String jobId, double runCostUsd, boolean simulatedFailure, String failureNote) {
        String owner = UserContext.current().id();
        if (!props.isEnabled()) {
            throw new IllegalStateException("后台调度器默认关闭 (app.scheduler.enabled=false)");
        }
        StoredJob current = getStored(owner, jobId);
        ScheduledJob j = current.job();
        if ("DEAD_LETTER".equals(j.state())) {
            throw new IllegalStateException("任务处于死信队列，请先人工重放激活");
        }
        if (!Double.isFinite(runCostUsd) || runCostUsd < 0 || runCostUsd > j.maxUsdPerRun()) {
            throw new IllegalArgumentException("本次预计开销超过单次预算熔断阈值: $" + j.maxUsdPerRun());
        }
        long now = System.currentTimeMillis();
        List<Long> nextRuns = CronExpressionParser.parse(j.cronExpr()).nextRunsEpochMs(now, 5);
        int failures = simulatedFailure ? j.consecutiveFailures() + 1 : 0;
        String nextState = (simulatedFailure && failures >= j.maxRetries()) ? "DEAD_LETTER" : "ACTIVE";
        String dlqReason = "DEAD_LETTER".equals(nextState)
                ? (failureNote == null || failureNote.isBlank() ? "连续失败达到重试上限" : failureNote.trim()) : "";
        double nextSpent = Math.round((j.spentUsdTotal() + (simulatedFailure ? 0.0 : runCostUsd)) * 10000.0) / 10000.0;
        ScheduledJob updated = new ScheduledJob(j.jobId(), owner, j.name(), j.cronExpr(), j.targetMode(),
                j.promptTemplate(), j.maxUsdPerRun(), nextSpent, j.maxRetries(), failures, nextState,
                nextRuns, j.webhookHmacSha256Hint(), dlqReason, now, now);
        store.open(owner).append(new StoredJob(updated, current.secretSalt()));
        if (events != null) {
            events.publish(new AgentRuntimeEvent(null, null, j.jobId(), owner,
                    AgentRuntimeEvent.Workspace.SYSTEM, AgentRuntimeEvent.Stage.EXECUTION,
                    AgentRuntimeEvent.EventType.ACTION_END,
                    simulatedFailure ? AgentRuntimeEvent.Status.FAILED : AgentRuntimeEvent.Status.SUCCEEDED,
                    now, Map.of("count", failures)));
        }
        return updated;
    }

    public ScheduledJob verifyWebhookAndTrigger(String jobId, String rawBody, long timestampSec,
                                               String signatureHex, double runCostUsd) {
        String owner = UserContext.current().id();
        if (!props.isEnabled()) throw new IllegalStateException("后台调度器默认关闭");
        long nowSec = System.currentTimeMillis() / 1000L;
        if (Math.abs(nowSec - timestampSec) > props.getWebhookReplayWindowSec()) {
            throw new SecurityException("Webhook 时间戳超出重放安全窗口");
        }
        StoredJob stored = getStored(owner, jobId);
        byte[] expected = hmacSha256(stored.secretSalt(), timestampSec + "." + Objects.toString(rawBody, ""));
        byte[] actual;
        try {
            actual = HexFormat.of().parseHex(Objects.toString(signatureHex, "").trim().toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException badHex) {
            throw new SecurityException("Webhook 签名格式无效");
        }
        if (actual.length == 0 || !MessageDigest.isEqual(expected, actual)) {
            throw new SecurityException("Webhook HMAC-SHA256 验签失败");
        }
        return executeRun(jobId, runCostUsd, false, "");
    }

    public ScheduledJob replayDeadLetter(String jobId) {
        String owner = UserContext.current().id();
        StoredJob stored = getStored(owner, jobId);
        ScheduledJob j = stored.job();
        if (!"DEAD_LETTER".equals(j.state())) throw new IllegalStateException("任务未处于死信状态");
        long now = System.currentTimeMillis();
        ScheduledJob reactivated = new ScheduledJob(j.jobId(), owner, j.name(), j.cronExpr(), j.targetMode(),
                j.promptTemplate(), j.maxUsdPerRun(), j.spentUsdTotal(), j.maxRetries(), 0, "ACTIVE",
                CronExpressionParser.parse(j.cronExpr()).nextRunsEpochMs(now, 5),
                j.webhookHmacSha256Hint(), "", j.lastRunMs(), now);
        store.open(owner).append(new StoredJob(reactivated, stored.secretSalt()));
        return reactivated;
    }

    private StoredJob getStored(String owner, String jobId) {
        if (jobId == null || jobId.isBlank()) throw new IllegalArgumentException("Job ID required");
        return store.open(owner).get(jobId).orElseThrow(NoSuchElementException::new);
    }

    public static String signPayloadHex(String secret, long timestampSec, String rawBody) {
        return HexFormat.of().formatHex(hmacSha256(secret, timestampSec + "." + Objects.toString(rawBody, "")));
    }

    private static byte[] hmacSha256(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
