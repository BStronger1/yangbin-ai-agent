package com.yangbin.yangbinaiagent.resilience;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.app.LoveApp;
import com.yangbin.yangbinaiagent.controller.AiController;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.router.*;
import com.yangbin.yangbinaiagent.runtime.*;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.WalSegmentedStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.reactivestreams.Subscription;
import org.slf4j.MDC;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(15)
class ChaosResilienceTest {
    private static final UserContext.User USER = new UserContext.User("a".repeat(32), "user");
    private static final String MODEL = "deepseek-v4.1-flash";
    private static final Instant START = Instant.parse("2026-12-16T10:00:00Z");
    private static final Clock FIXED = Clock.fixed(START, ZoneOffset.UTC);
    @TempDir Path root;

    private ModelGovernance ledger(Clock clock) {
        return new ModelGovernance(new ObjectMapper(), root, clock,
                new ModelGovernance.Limits(32, 64, 1000, 100_000_000, 128));
    }

    private PipelineContext context() {
        return new PipelineContext(USER.id(), null, null, Workspace.CHAT, Stage.EXECUTION);
    }

    @Test void escalationTimeoutKeepsDraftAndInitialFailureUnwindsPipeline() {
        var bus = new AgentEventBus();
        var pipeline = new AgentExecutionPipeline(bus, List.of());
        var properties = new RouterProperties();
        properties.setCascadeEnabled(true);
        var cascade = new SpeculativeCascadeService(properties, new CascadeQualityGate(new CitationVerifier()),
                bus, new TaskTraceStore(new ObjectMapper(), root, FIXED));
        var request = new SpeculativeCascadeService.CascadeRequest("local", List.of(), true, .9, true);
        var governance = ledger(FIXED);
        var calls = new AtomicInteger();
        ChatModel upstream = governance.govern(prompt -> {
            calls.incrementAndGet();
            throw new CompletionException(new TimeoutException("injected"));
        }, "fixture", MODEL);
        try (var scope = UserContext.open(USER); var previous = MDC.putCloseable("traceId", "b".repeat(32))) {
            var prompt = new Prompt("fixture");
            var result = org.junit.jupiter.api.Assertions.assertTimeout(Duration.ofSeconds(3), () ->
                    pipeline.execute(context(), () -> cascade.execute(request, tier -> {
                        if (tier.equals("local")) return "not json";
                        upstream.call(prompt);
                        throw new AssertionError();
                    }, () -> true)).value());
            assertThat(result.answer()).isEqualTo("not json");
            assertThat(result.fallbackReason()).isEqualTo("escalation_failed");
            assertThat(calls).hasValue(1);
            var failed = context();
            assertThatThrownBy(() -> pipeline.execute(failed, () -> cascade.execute(request, tier -> {
                upstream.call(prompt);
                throw new AssertionError();
            }, () -> true))).isInstanceOf(RuntimeException.class).hasMessageNotContaining("injected");
            assertThat(calls).hasValue(2);
            assertThat(failed.status()).isEqualTo(Status.FAILED);
            assertThat(bus.recent(USER.id(), 1).getFirst().eventType()).isEqualTo(EventType.PIPELINE_END);
            assertThat(MDC.get("traceId")).isEqualTo("b".repeat(32));
            assertThat(governance.summary().active()).isZero();
            assertThat(governance.inFlightUsdReserved()).isZero();
        }
    }

    // Admission and settlement are separate waves: no slot can be reused during the race.
    private void race32(Consumer<Integer> action) throws Exception {
        var gate = new CyclicBarrier(32);
        try (var pool = Executors.newFixedThreadPool(32)) {
            var jobs = IntStream.range(0, 32).mapToObj(i -> pool.submit(() -> {
                try (var scope = UserContext.open(USER)) {
                    gate.await(5, SECONDS);
                    action.accept(i);
                }
                return null;
            })).toList();
            for (var job : jobs) job.get(6, SECONDS);
        }
    }

    @Test void thirtyTwoContendersAndRacingDuplicateSettlementsStayWithinCap() throws Exception {
        var g = ledger(FIXED);
        double budget = .48;
        g.setDailyUsdCap(budget);
        var accepted = new CopyOnWriteArrayList<ModelGovernance.Lease>();
        var denied = new AtomicInteger();
        race32(i -> {
            try { accepted.add(g.reserve("fixture", MODEL, 100_000)); }
            catch (ModelGovernance.Denied error) {
                assertThat(error).hasMessageContaining("预扣");
                denied.incrementAndGet();
            }
            assertThat(g.inFlightUsdReserved() + g.estimatedUsdSpent()).isLessThanOrEqualTo(budget);
        });
        assertThat(accepted).hasSize(4);
        assertThat(denied).hasValue(28);
        try (var scope = UserContext.open(USER)) {
            assertThat(g.inFlightUsdReserved()).isEqualTo(budget);
            race32(i -> {
                int slot = i % accepted.size();
                if (slot < 2) g.finish(accepted.get(slot), null, null, "FAILED");
                else g.finish(accepted.get(slot), 0L, 100_000L, "SUCCEEDED");
                assertThat(g.estimatedUsdSpent()).isLessThanOrEqualTo(budget);
            });
            assertThat(g.inFlightUsdReserved()).isZero();
            assertThat(g.summary().active()).isZero();
            assertThat(g.summary().failures()).isEqualTo(2);
            assertThat(g.estimatedUsdSpent()).isEqualTo(.24);
            var first = g.reserve("fixture", MODEL, 100_000);
            var second = g.reserve("fixture", MODEL, 100_000);
            assertThatThrownBy(() -> g.reserve("fixture", MODEL, 1)).isInstanceOf(ModelGovernance.Denied.class);
            for (var lease : List.of(first, second)) g.finish(lease, 0L, 100_000L, "SUCCEEDED");
            var restarted = ledger(FIXED);
            assertThat(restarted.estimatedUsdSpent()).isEqualTo(budget);
            assertThat(restarted.events()).hasSize(6).extracting(ModelGovernance.Event::traceId).doesNotHaveDuplicates();
            assertThat(restarted.summary().knownTokens()).isEqualTo(400_000);
        }
    }

    private WalSegmentedStore<Integer> openWal(String name, int size) {
        return new WalSegmentedStore<>(root, USER.id(), name, new WalSegmentedStore.Codec<Integer>() {
            public String encode(String owner, Integer n) { return n.toString(); }
            public Integer decode(String owner, String data) { return Integer.valueOf(data); }
            public String key(Integer n) { return n.toString(); }
            public long timestampMs(Integer n) { return n; }
            public String category(Integer n) { return "group" + n % 2; }
            public Set<String> tags(Integer n) { return Set.of("tag" + n % 3); }
        }, size, true, 100);
    }

    @Test void tornPayloadBitFlipAndInterruptedRolloverPreserveAllIndexes() throws Exception {
        var committed = IntStream.range(100, 112).boxed().toList();
        for (String fault : List.of("partial", "flip", "roll", "empty")) {
            int size = Set.of("roll", "empty").contains(fault) ? 112 : 4096; // four 28-byte frames
            var store = openWal(fault, size);
            committed.forEach(store::append);
            store.append(112);
            var dir = root.resolve(USER.id()).resolve("wal").resolve(fault);
            Path tail;
            try (var files = Files.list(dir)) { tail = files.max(Comparator.naturalOrder()).orElseThrow(); }
            byte[] bytes = Files.readAllBytes(tail);
            int prefix = bytes.length - 28;
            if (fault.equals("flip")) {
                var rng = new Random(12001);
                bytes[prefix + 24 + rng.nextInt(3)] ^= (byte)(1 << rng.nextInt(8));
            } else {
                int remaining = switch (fault) { case "partial" -> 25; case "roll" -> 7; default -> 0; };
                bytes = Arrays.copyOf(bytes, prefix + remaining);
            }
            Files.write(tail, bytes);
            var recovered = openWal(fault, size);
            assertThat(recovered.health().corruptFramesSkipped()).isEqualTo(fault.equals("empty") ? 0 : 1);
            assertThat(Files.size(tail)).isEqualTo(prefix);
            assertThat(recovered.records()).containsExactlyElementsOf(committed);
            for (int key : committed) assertThat(recovered.get("" + key)).contains(key);
            assertThat(recovered.get("112")).isEmpty();
            assertThat(recovered.query("group0", Set.of("tag1"), 0, 100)).containsExactly(106, 100);
            recovered.append(118);
            var twice = openWal(fault, size);
            assertThat(twice.health().corruptFramesSkipped()).isZero();
            assertThat(twice.query("group0", Set.of("tag1"), 0, 100)).containsExactly(118, 106, 100);
            assertThat(twice.records()).hasSize(13).containsAll(committed);
        }
    }

    @Test void blockedAndThrowingObserversCannotStallPipelineOrGrowRing() throws Exception {
        var bus = new AgentEventBus(8);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var fast = new CountDownLatch(1);
        var slowCalls = new AtomicInteger();
        try (var slow = bus.subscribe(e -> {
                 slowCalls.incrementAndGet();
                 entered.countDown();
                 try { release.await(5, SECONDS); }
                 catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
             });
             var broken = bus.subscribe(e -> { throw new IllegalStateException("injected"); });
             var good = bus.subscribe(e -> fast.countDown());
             var pool = Executors.newSingleThreadExecutor()) {
            try {
                var result = pool.submit(() -> new AgentExecutionPipeline(bus, List.of()).execute(context(), () -> 42));
                assertThat(entered.await(2, SECONDS)).isTrue();
                assertThat(fast.await(1, SECONDS)).isTrue();
                assertThat(result.get(1, SECONDS).value()).isEqualTo(42);
                for (int i = 0; i < 128; i++) bus.publish(new AgentRuntimeEvent(null, null, null, USER.id(),
                        Workspace.CHAT, Stage.EXECUTION, EventType.ACTION_END, Status.SUCCEEDED, i, Map.of()));
                assertThat(bus.recent(USER.id(), 1000)).extracting(AgentRuntimeEvent::timestampMs)
                        .containsExactly(120L, 121L, 122L, 123L, 124L, 125L, 126L, 127L);
                assertThat(slowCalls).hasValue(1);
                assertThat(slow.droppedCount()).isEqualTo(bus.stats().publishedCount() - 1 - bus.capacity());
                assertThat(good.droppedCount()).isZero();
                assertThat(bus.stats(USER.id()).subscriberErrorCount()).isPositive();
            } finally { release.countDown(); }
        }
        assertThat(bus.stats().subscriberCount()).isZero();
    }

    @Test void circuitRejectsBurstAndAllowsExactlyOneProbeAtCooldown() throws Exception {
        var now = new AtomicLong(START.toEpochMilli());
        Clock clock = new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
            public Instant instant() { return Instant.ofEpochMilli(now.get()); }
        };
        var g = ledger(clock);
        var api = new AiController();
        try (var scope = UserContext.open(USER)) {
            for (int i = 0; i < 3; i++) g.finish(g.reserve("fixture", MODEL, 20), null, null, "FAILED");
            var rejected = new AtomicInteger();
            var probes = new CopyOnWriteArrayList<ModelGovernance.Lease>();
            Consumer<Integer> attempt = i -> {
                try { probes.add(g.reserve("fixture", MODEL, 20)); }
                catch (ModelGovernance.Denied denied) {
                    assertThat(denied).hasMessageContaining("熔断等待");
                    var response = api.limited(denied);
                    assertThat(response.getStatusCode().value()).isEqualTo(429);
                    assertThat(response.getBody().toString()).contains("稍后重试");
                    rejected.incrementAndGet();
                }
            };
            now.addAndGet(29_999);
            race32(attempt);
            assertThat(rejected).hasValue(32);
            assertThat(g.summary().requests()).isEqualTo(3);
            now.incrementAndGet();
            race32(attempt);
            assertThat(probes).hasSize(1);
            assertThat(rejected).hasValue(63);
            g.finish(probes.getFirst(), 1L, 1L, "SUCCEEDED");
            g.finish(g.reserve("fixture", MODEL, 20), 1L, 1L, "SUCCEEDED");
            assertThat(g.summary().requests()).isEqualTo(5);
            assertThat(g.summary().failures()).isEqualTo(3);
            assertThat(g.summary().active()).isZero();
        }
    }

    @Test void saturatedTraceSideChannelDoesNotLoseAnswerOrTerminalEvent() throws Exception {
        var app = mock(LoveApp.class);
        var api = new AiController();
        ReflectionTestUtils.setField(api, "loveApp", app);
        var emitted = new CountDownLatch(1);
        var received = new ArrayList<ServerSentEvent<Object>>();
        var completed = new CountDownLatch(1);
        var client = new BaseSubscriber<ServerSentEvent<Object>>() {
            @Override protected void hookOnSubscribe(Subscription subscription) { /* no demand yet */ }
            @Override protected void hookOnNext(ServerSentEvent<Object> item) { received.add(item); }
            @Override protected void hookOnComplete() { completed.countDown(); }
        };
        when(app.doChatByStream(eq("fixture"), eq("id"), eq("rag"), any())).thenAnswer(call -> {
            Consumer<Map<String, Object>> trace = call.getArgument(3);
            return Flux.defer(() -> {
                for (int i = 0; i < 1000; i++) trace.accept(Map.of("index", i));
                emitted.countDown();
                return Flux.just("answer");
            });
        });
        try (var scope = UserContext.open(USER)) {
            api.events("fixture", "id", "rag").subscribe(client);
            assertThat(emitted.await(3, SECONDS)).isTrue();
            client.requestUnbounded();
            assertThat(completed.await(3, SECONDS)).isTrue();
            assertThat(received.stream().filter(e -> "trace".equals(e.event())).count()).isBetween(1L, 17L);
            assertThat(received.stream().filter(e -> e.event() == null).map(ServerSentEvent::data))
                    .containsExactly("answer", "[DONE]");
            assertThat(received.getLast().data()).isEqualTo("[DONE]");
        } finally { client.cancel(); }
    }

    @Test void slowSseDemandIsBoundedAndCancellationSettlesModelExactlyOnce() throws Exception {
        var governance = ledger(FIXED);
        var raw = mock(ChatModel.class);
        var generated = new AtomicInteger();
        var demand = new AtomicLong();
        var stopped = new CountDownLatch(1);
        var response = new ChatResponse(List.of());
        when(raw.stream(any(Prompt.class))).thenReturn(Flux.range(0, 10_000)
                .doOnRequest(demand::addAndGet)
                .map(i -> { generated.incrementAndGet(); return response; })
                .concatWith(Flux.never()).doOnCancel(stopped::countDown));
        var model = governance.govern(raw, "fixture", MODEL);
        var app = mock(LoveApp.class);
        var api = new AiController();
        ReflectionTestUtils.setField(api, "loveApp", app);
        var first = new CountDownLatch(1);
        var client = new BaseSubscriber<ServerSentEvent<Object>>() {
            @Override protected void hookOnSubscribe(Subscription subscription) { request(1); }
            @Override protected void hookOnNext(ServerSentEvent<Object> item) { first.countDown(); }
        };
        try (var scope = UserContext.open(USER)) {
            when(app.doChatByStream(eq("fixture"), eq("id"), eq("chat"), any()))
                    .thenReturn(model.stream(new Prompt("fixture")).map(chunk -> "part"));
            try {
                api.events("fixture", "id", "chat").subscribe(client);
                assertThat(first.await(3, SECONDS)).isTrue();
                assertThat(governance.summary().active()).isOne();
                assertThat(governance.inFlightUsdReserved()).isPositive();
                assertThat(demand.get()).isBetween(1L, 2L);
                assertThat(generated.get()).isBetween(1, 2);
            } finally { client.cancel(); client.cancel(); }
            assertThat(stopped.await(2, SECONDS)).isTrue();
            assertThat(governance.summary().active()).isZero();
            assertThat(governance.inFlightUsdReserved()).isZero();
            assertThat(governance.events()).singleElement().extracting(ModelGovernance.Event::status).isEqualTo("CANCELLED");
        }
    }
}
