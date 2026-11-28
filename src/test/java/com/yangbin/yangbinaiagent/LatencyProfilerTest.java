package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.router.RouterProperties;
import com.yangbin.yangbinaiagent.router.SmartRouterClient;
import com.yangbin.yangbinaiagent.router.SmartRouterService;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.MDC;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class LatencyProfilerTest {
    @TempDir Path dir;
    final ObjectMapper json = new ObjectMapper();
    final UserContext.User user = new UserContext.User("c".repeat(32), "user");

    static final class SteppedClock extends Clock {
        private final AtomicLong millis;
        SteppedClock(long initial) { this.millis = new AtomicLong(initial); }
        void advance(long deltaMs) { millis.addAndGet(deltaMs); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
        @Override public long millis() { return millis.get(); }
    }

    private static ChatResponse chunk(String text, Integer input, Integer output) {
        var meta = input == null && output == null
                ? ChatResponseMetadata.builder().build()
                : ChatResponseMetadata.builder().usage(new DefaultUsage(input, output)).build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))), meta);
    }

    @Test
    void streamingCapturesExactTtftAndTpotAndComputesSummaryPercentiles() {
        var clock = new SteppedClock(Instant.parse("2026-11-28T10:00:00Z").toEpochMilli());
        var gov = new ModelGovernance(json, dir, clock, new ModelGovernance.Limits(2, 4, 50, 100000, 512));

        // Stream 1: TTFT = 200ms (first visible token), total = 1100ms, outputTokens = 10 -> TPOT = (1100-200)/9 = 100.0ms/tok
        ChatModel stream1 = new ChatModel() {
            @Override public ChatResponse call(Prompt p) { return chunk("ok", 10, 10); }
            @Override public Flux<ChatResponse> stream(Prompt p) {
                return Flux.create(sink -> {
                    clock.advance(50);
                    sink.next(chunk("", null, null)); // empty prelude chunk must NOT trigger TTFT
                    clock.advance(150);               // total elapsed = 200ms
                    sink.next(chunk("Hello", null, null));
                    clock.advance(900);               // total elapsed = 1100ms
                    sink.next(chunk(" world", 100, 10));
                    sink.complete();
                });
            }
        };

        // Stream 2: TTFT = 400ms, total = 600ms, outputTokens = 5 -> TPOT = (600-400)/4 = 50.0ms/tok
        ChatModel stream2 = new ChatModel() {
            @Override public ChatResponse call(Prompt p) { return chunk("ok", 10, 5); }
            @Override public Flux<ChatResponse> stream(Prompt p) {
                return Flux.create(sink -> {
                    clock.advance(400);
                    sink.next(chunk("Hi", null, null));
                    clock.advance(200);
                    sink.next(chunk("!", 50, 5));
                    sink.complete();
                });
            }
        };

        String req1 = "1".repeat(32);
        try (var scope = UserContext.open(user)) {
            MDC.put("requestId", req1);
            gov.recordRouterLatency(req1, 26.6);
            gov.govern(stream1, "deepseek", "deepseek-v4.1-flash-1017").stream(new Prompt("test1")).collectList().block();

            MDC.remove("requestId");
            gov.govern(stream2, "deepseek", "deepseek-v4.1-flash-1017").stream(new Prompt("test2")).collectList().block();

            var events = gov.events();
            assertThat(events).hasSize(2);
            // Reverse chronological: events[0] is stream2, events[1] is stream1
            var ev1 = events.get(1);
            assertThat(ev1.requestId()).isEqualTo(req1);
            assertThat(ev1.durationMs()).isEqualTo(1100L);
            assertThat(ev1.ttftMs()).isEqualTo(200L);
            assertThat(ev1.tpotMs()).isEqualTo(100.0);
            assertThat(ev1.routerLatencyMs()).isEqualTo(26.6);

            var ev2 = events.get(0);
            assertThat(ev2.durationMs()).isEqualTo(600L);
            assertThat(ev2.ttftMs()).isEqualTo(400L);
            assertThat(ev2.tpotMs()).isEqualTo(50.0);
            assertThat(ev2.routerLatencyMs()).isNull();

            var profile = gov.summary().latency();
            assertThat(profile.sampleCount()).isEqualTo(2);
            assertThat(profile.ttftSampleCount()).isEqualTo(2);
            assertThat(profile.tpotSampleCount()).isEqualTo(2);
            assertThat(profile.routerSampleCount()).isEqualTo(1);
            assertThat(profile.p50DurationMs()).isEqualTo(850L);
            assertThat(profile.p50TtftMs()).isEqualTo(300L);
            assertThat(profile.avgTpotMs()).isEqualTo(75.0);
            assertThat(profile.avgRouterLatencyMs()).isEqualTo(26.6);
        } finally {
            MDC.remove("requestId");
        }
    }

    @Test
    void nonStreamingAndUnknownUsageNeverFabricateTtftOrTpot() {
        var clock = new SteppedClock(Instant.parse("2026-11-28T10:00:00Z").toEpochMilli());
        var gov = new ModelGovernance(json, dir, clock, new ModelGovernance.Limits(2, 4, 50, 100000, 512));

        ChatModel syncModel = prompt -> { clock.advance(500); return chunk("sync", 20, 15); };
        ChatModel unknownUsageStream = new ChatModel() {
            @Override public ChatResponse call(Prompt p) { return chunk("ok", null, null); }
            @Override public Flux<ChatResponse> stream(Prompt p) {
                return Flux.create(sink -> {
                    clock.advance(120);
                    sink.next(chunk("hello", null, null));
                    clock.advance(300);
                    sink.complete();
                });
            }
        };

        try (var scope = UserContext.open(user)) {
            gov.govern(syncModel, "openai", "fixture").call(new Prompt("hi"));
            gov.govern(unknownUsageStream, "openai", "fixture").stream(new Prompt("hi")).collectList().block();

            var events = gov.events();
            assertThat(events.get(1).ttftMs()).isNull();
            assertThat(events.get(1).tpotMs()).isNull();
            assertThat(events.get(0).ttftMs()).isEqualTo(120L);
            assertThat(events.get(0).tpotMs()).isNull(); // outputTokens unknown -> never fabricate TPOT
        }
    }

    @Test
    void legacyTwelveFieldLedgerJsonDeserializesCleanly() throws Exception {
        Path file = dir.resolve(user.id()).resolve("2026-11-28.json");
        Files.createDirectories(file.getParent());
        String legacy = "{\"events\":[{\"traceId\":\"t1\",\"requestId\":null,\"provider\":\"openai\",\"model\":\"m\",\"status\":\"SUCCEEDED\",\"startedAt\":1000,\"durationMs\":450,\"reservedTokens\":100,\"inputTokens\":10,\"outputTokens\":20,\"chargedTokens\":100,\"costStatus\":\"UNKNOWN\"}]}";
        Files.writeString(file, legacy, StandardCharsets.UTF_8);

        var clock = Clock.fixed(Instant.parse("2026-11-28T10:00:00Z"), ZoneOffset.UTC);
        var gov = new ModelGovernance(json, dir, clock, new ModelGovernance.Limits(2, 4, 50, 100000, 512));
        try (var scope = UserContext.open(user)) {
            var ev = gov.events().getFirst();
            assertThat(ev.durationMs()).isEqualTo(450L);
            assertThat(ev.ttftMs()).isNull();
            assertThat(ev.tpotMs()).isNull();
            assertThat(ev.routerLatencyMs()).isNull();
            assertThat(gov.summary().latency().sampleCount()).isEqualTo(1);
            assertThat(gov.summary().latency().p50DurationMs()).isEqualTo(450L);
            assertThat(gov.summary().latency().p50TtftMs()).isNull();
        }
    }

    @Test
    void smartRouterClientPropagatesMdcRequestIdAndServiceRecordsRouterLatency() throws Exception {
        AtomicReference<String> receivedHeader = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/route", ex -> {
            receivedHeader.set(ex.getRequestHeaders().getFirst("X-Request-Id"));
            byte[] body = ("{\"intent\":\"coding_debug_repair\",\"raw_model_id\":\"deepseek-v4.1-flash-1017\","
                    + "\"chosen_model\":\"deepseek-v4.1-flash-1017\",\"tier\":\"flash\",\"route_confidence\":0.96,"
                    + "\"joint_confidence\":0.91,\"router_latency_ms\":24.5,\"budget_mode\":\"balanced\","
                    + "\"estimated_saving_pct\":57.1,\"promoted\":false,"
                    + "\"candidate_probs\":{\"Qwen/Qwen3-4B\":0.05,\"deepseek-v4.1-flash-1017\":0.91,\"deepseek-v4-pro-0813\":0.03,\"abstain\":0.01},"
                    + "\"fallback_reason\":null}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            RouterProperties props = new RouterProperties();
            props.setEnabled(true);
            props.setShadowOnly(true);
            props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            props.setTimeoutMs(2000);
            try (SmartRouterClient client = new SmartRouterClient(props, json)) {
                var clock = new SteppedClock(Instant.parse("2026-11-28T10:00:00Z").toEpochMilli());
                var gov = new ModelGovernance(json, dir, clock, new ModelGovernance.Limits(2, 4, 50, 100000, 512));
                var service = new SmartRouterService(props, client, null, clock);
                service.setGovernance(gov);

                String reqId = "f".repeat(32);
                MDC.put("requestId", reqId);
                try (var scope = UserContext.open(user)) {
                    ChatModel dummy = p -> chunk("ok", 10, 10);
                    var outcome = service.route("fix NPE", "chat", "balanced", dummy);
                    assertThat(outcome.decision()).isNotNull();
                    assertThat(receivedHeader.get()).isEqualTo(reqId);

                    var lease = gov.reserve("deepseek", "deepseek-v4.1-flash-1017", 100);
                    clock.advance(350);
                    gov.finish(lease, 10L, 10L, "SUCCEEDED", 120L);
                    assertThat(gov.events().getFirst().routerLatencyMs()).isEqualTo(24.5);
                } finally {
                    MDC.remove("requestId");
                }
            }
        } finally {
            server.stop(0);
        }
    }
}
