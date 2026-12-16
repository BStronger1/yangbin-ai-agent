package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.storage.AccountStorageRegistry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CodingBestOfKServiceTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final UserContext.User alice = new UserContext.User("a".repeat(32), "user");
    private final UserContext.User bob = new UserContext.User("b".repeat(32), "user");
    private final String proxy = UUID.randomUUID().toString();
    private final AgentEventBus events = new AgentEventBus();
    private CodingService coding;
    private TaskTraceStore traces;
    private ModelGovernance governance;
    private CodingBestOfKService service;
    private MockMvc mvc;
    private String project, url;
    private static final String PATCH = "--- a/app.js\n+++ b/app.js\n@@ -1 +1 @@\n-old\n+PRIVATE_FIX\n";

    @BeforeEach void setUp() throws Exception {
        // A rank endpoint cannot use a runtime: even a stub that accepted a request would hide that bug.
        coding = new CodingService(json, null, root.resolve("coding").toString(), false);
        try (var ignored = UserContext.open(alice)) { project = createProject(); }
        url = "/api/ai/coding/projects/" + project + "/best-of-k";
        governance = new ModelGovernance(json, root.resolve("limits"), Clock.systemUTC(),
                new ModelGovernance.Limits(2, 4, 6, 1000, 128));
        traces = new TaskTraceStore(json, root.resolve("store"), Clock.systemUTC());
        traces.setEventBus(events);
        service = restart(true, 3);
        mvc = http(service, proxy);
    }
    @AfterEach void close() { coding.close(); }
    private String createProject() throws Exception {
        return coding.createProject(new CodingService.ProjectInput("offline")).id();
    }
    private CodingBestOfKService restart(boolean enabled, int maxK) {
        var registry = new AccountStorageRegistry(root.resolve("store"), 4096, false);
        return new CodingBestOfKService(coding, governance, events, traces, json, registry, enabled, maxK);
    }
    private MockMvc http(CodingBestOfKService target, String key) {
        return MockMvcBuilders.standaloneSetup(new CodingBestOfKController(target, json))
                .addFilters(new InternalApiTokenFilter(key)).build();
    }
    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, UserContext.User user) {
        return request.contextPath("/api").header("X-Internal-Token", proxy)
                .header("X-User-Id", user.id()).header("X-User-Role", user.role());
    }
    private MockHttpServletRequestBuilder rank(JsonNode input) {
        return post(url + "/rank").contentType("application/json").content(input.toString());
    }
    private ObjectNode row(String id, String patch, String status, String effect) {
        var row = json.createObjectNode().put("id", id).put("diff", patch).put("status", "SUCCEEDED");
        row.putObject("verification").put("status", status).put("testsRun", 3);
        row.putArray("receipts").addObject().put("effect", effect);
        row.putObject("telemetry").put("requestCount", 1).put("totalTokens", 100).put("costUsd", 0.01);
        return row;
    }
    private ObjectNode good(String id) { return row(id, PATCH, "PASSED", "COMMITTED"); }
    private ObjectNode request(ObjectNode... rows) {
        var data = json.createObjectNode().put("k", rows.length);
        data.putArray("candidates").addAll(List.of(rows));
        return data;
    }

    @Test void missingAuthenticationAndDevelopmentAdminFallbackBothFailClosed() throws Exception {
        for (MockMvc client : List.of(mvc, http(service, ""))) {
            client.perform(rank(request(good("a"))).contextPath("/api")).andExpect(status().isUnauthorized());
            client.perform(get(url + "/history").contextPath("/api")).andExpect(status().isUnauthorized());
            client.perform(get(url.replace("best-of-k", "best-of-k;x=1") + "/history").contextPath("/api"))
                    .andExpect(status().isUnauthorized());
        }
        assertThatThrownBy(() -> service.history(project)).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(401));
    }

    @Test void disabledSwitchRejectsBothEndpoints() throws Exception {
        MockMvc disabled = http(restart(false, 3), proxy);
        disabled.perform(as(rank(request(good("a"))), alice)).andExpect(status().isNotFound());
        disabled.perform(as(get(url + "/history"), alice)).andExpect(status().isNotFound());
        assertThat(events.recent(alice.id(), 10)).isEmpty();
    }

    @Test void foreignProjectCannotBeRankedOrReadEvenWithForgedOwner() throws Exception {
        var input = request(good("arm-1")).put("ownerId", alice.id());
        mvc.perform(as(rank(input), alice)).andExpect(status().isOk());
        mvc.perform(as(rank(input), bob)).andExpect(status().isNotFound());
        mvc.perform(as(get(url + "/history"), bob)).andExpect(status().isNotFound());
        assertThat(events.recent(bob.id(), 10)).isEmpty();
    }

    @Test void rejectsOversizedEmptyInconsistentOrDuplicateGroupsAndHonorsLowerCeiling() throws Exception {
        for (var data : List.of(request(), request(good("a")).put("k", 4), request(good("a")).put("k", 2),
                request(good("a"), good("a")), request(good("a"),good("b"),good("c"),good("d")),
                request(good("a")).put("k", 1.5), request(good("../bad")))) {
            mvc.perform(as(rank(data), alice)).andExpect(status().isBadRequest());
        }
        http(restart(true, 1), proxy).perform(as(rank(request(good("a"),good("b"))), alice)).andExpect(status().isBadRequest());
        assertThatThrownBy(() -> restart(true, 4)).isInstanceOf(IllegalArgumentException.class);
        assertThat(events.recent(alice.id(), 10)).isEmpty();
    }

    @Test void authenticatedRankIsAdvisoryAndDoesNotTouchCodeOrBillModelCalls() throws Exception {
        var fake = row("arm-1", "", "PASSED", "COMMITTED").put("model", "PRIVATE_MODEL");
        fake.putObject("verifierScore").put("score", 100).put("recommended", true);
        var input = request(fake, good("arm-2")).put("command", "PRIVATE_COMMAND").put("maxTotalRequests", 2);
        var response = mvc.perform(as(rank(input), alice)).andExpect(status().isOk())
                .andExpect(jsonPath("$.winnerId").value("arm-2")).andExpect(jsonPath("$.recommended").value(true))
                .andExpect(jsonPath("$.advisoryOnly").value(true)).andExpect(jsonPath("$.candidates[0].id").value("arm-2"))
                .andExpect(jsonPath("$.budgetUsed.requests").value(2)).andExpect(jsonPath("$.budgetUsed.tokens").value(200))
                .andExpect(jsonPath("$.budgetUsed.usd").value(0.02)).andExpect(jsonPath("$.budgetExhausted").value(true))
                .andExpect(jsonPath("$.warnings").isNotEmpty()).andReturn().getResponse();
        assertThat(response.getContentAsString()).doesNotContain("PRIVATE_");
        try (var ignored = UserContext.open(alice)) {
            assertThat(governance.events()).isEmpty();
            assertThat(coding.files(project)).isEmpty();
        }
    }

    @Test void failedUnknownAndDeletionOnlyNeverProduceAFallbackWinner() throws Exception {
        var data = request(row("a", PATCH, "FAILED", "COMMITTED"), row("b", PATCH, "PASSED", "UNKNOWN"),
                row("c", "--- a/file\n+++ /dev/null\n@@ -1 +0,0 @@\n-bad\n", "PASSED", "COMMITTED"));
        try (var ignored = UserContext.open(alice)) {
            var result = service.rank(project, data);
            assertThat(result.recommended()).isFalse();
            assertThat(result.winnerId()).isNull();
            assertThat(result.rejectedReasons()).containsOnlyKeys("a", "b", "c");
        }
    }

    @Test void groupCapsCheckEveryDimensionEvenOnAnExactRequestBoundary() throws Exception {
        for (var data : List.of(request(good("a")).put("maxTotalRequests", 0),
                request(good("a")).put("maxTotalRequests", 1).put("maxTotalTokens", 99),
                request(good("a")).put("maxTotalUsd", 0.009999))) {
            mvc.perform(as(rank(data), alice)).andExpect(status().isTooManyRequests());
        }
        assertThat(events.recent(alice.id(), 10)).isEmpty();
    }

    @Test void accountHeadroomIncludesInflightUsageAndDoesNotChargeAnOfflineRetry() throws Exception {
        try (var ignored = UserContext.open(alice)) {
            var lease = governance.reserve("test", "fixture", 950);
            mvc.perform(as(rank(request(good("a"))), alice)).andExpect(status().isTooManyRequests());
            governance.finish(lease, 1L, 1L, "SUCCEEDED");
            assertThat(governance.events()).hasSize(1);
        }
    }

    @Test void accountUsdCapAndMissingPriceFailClosed() throws Exception {
        governance.setDailyUsdCap(0.005);
        mvc.perform(as(rank(request(good("a"))), alice)).andExpect(status().isTooManyRequests());
        var unknown = good("b"); unknown.remove("telemetry");
        mvc.perform(as(rank(request(unknown)), alice)).andExpect(status().isTooManyRequests());
        governance.setDailyUsdCap(0);
        try (var ignored = UserContext.open(alice)) {
            var result = service.rank(project, request(unknown));
            assertThat(result.budgetUsed().usd()).isNull();
            assertThat(result.budgetUsed().tokens()).isNull();
            assertThat(result.warnings()).hasSizeGreaterThan(1);
        }
    }

    @Test void contradictoryTotalsAndMalformedNumbersAreNotSilentlyClamped() throws Exception {
        var input = request(good("a")); input.putObject("budgetUsed").put("requests", 0);
        var bad = good("a"); ((ObjectNode) bad.get("telemetry")).put("costUsd", -0.01);
        for (var data : List.of(input, request(bad), request(good("a")).put("maxTotalTokens", 1.2),
                request(good("a")).put("maxTotalUsd", 0.1000001))) {
            mvc.perform(as(rank(data), alice)).andExpect(status().isBadRequest());
        }
    }

    @Test void segmentedWalReplaysNewestFirstAfterRegistryRestartAndFiltersByProject() throws Exception {
        try (var ignored = UserContext.open(alice)) {
            var first = service.rank(project, request(good("a")));
            String other = createProject();
            service.rank(other, request(good("b")));
            var latest = service.rank(project, request(good("c")));
            var reopened = restart(true, 3);
            assertThat(reopened.history(project)).extracting(CodingBestOfKService.Result::traceId)
                    .containsExactly(latest.traceId(), first.traceId());
            assertThat(reopened.history(other)).extracting(CodingBestOfKService.Result::winnerId).containsExactly("b");
            try (var files = Files.list(root.resolve("store").resolve(alice.id()).resolve("wal/coding-bok"))) {
                var segments = files.filter(p -> p.toString().endsWith(".wal")).toList();
                assertThat(segments).hasSizeGreaterThan(1);
                for (var file : segments) assertThat(Files.readString(file)).doesNotContain("PRIVATE_FIX", "app.js");
            }
        }
        mvc.perform(as(get(url + "/history"), alice)).andExpect(status().isOk()).andExpect(jsonPath("$[0].winnerId").value("c"));
    }

    @Test void walCopiedBetweenAccountsIsNotAccepted() throws Exception {
        try (var ignored = UserContext.open(alice)) { service.rank(project, request(good("a"))); }
        String bobProject;
        try (var ignored = UserContext.open(bob)) { bobProject = createProject(); }
        var file = Path.of("wal/coding-bok/seg-000001.wal");
        Path target = root.resolve("store").resolve(bob.id()).resolve(file);
        Files.createDirectories(target.getParent());
        Files.copy(root.resolve("store").resolve(alice.id()).resolve(file), target);
        var registry = new AccountStorageRegistry(root.resolve("store"), 4096, false);
        var fresh = new CodingBestOfKService(coding, governance, events, traces, json, registry, true, 3);
        try (var ignored = UserContext.open(bob)) {
            assertThat(fresh.history(bobProject)).isEmpty();
            assertThat(registry.health(bob.id()).corruptFramesSkipped()).isOne();
        }
    }

    @Test void eventAndBestOfKSpanOnlyContainCorrelationsAndSafeAggregates() throws Exception {
        try (var ignored = UserContext.open(alice)) {
            var data = request(good("PRIVATE_CANDIDATE").put("prompt", "PRIVATE_PROMPT"));
            var result = service.rank(project, data);
            var ranked = events.recent(alice.id(), 10).stream()
                    .filter(e -> e.eventType() == AgentRuntimeEvent.EventType.BEST_OF_K_RANKED).toList();
            assertThat(ranked).hasSize(1);
            var event = ranked.getFirst();
            assertThat(event.workspace()).isEqualTo(AgentRuntimeEvent.Workspace.CODING);
            assertThat(event.metrics()).containsEntry("applied", false).containsEntry("count", 1L);
            assertThat(event.traceId()).isEqualTo(result.traceId());
            var trace = traces.getTrace(alice.id(), result.traceId());
            assertThat(trace.spans()).singleElement().satisfies(span -> {
                assertThat(span.kind()).isEqualTo("verify");
                assertThat(span.name()).isEqualTo("best_of_k");
                assertThat(span.meta()).containsOnlyKeys("count", "passedCount");
            });
            assertThat(json.writeValueAsString(List.of(trace, events.recent(alice.id(), 10))))
                    .doesNotContain("PRIVATE_", "app.js", project);
            assertThat(traces.listTraces(bob.id(), null, 10)).isEmpty();
        }
    }

    @Test void actualIsolatedNodeResultCanBeSubmittedWithoutReplayingAnyWrites() throws Exception {
        Path source = Files.createDirectory(root.resolve("source"));
        Path scratch = Files.createDirectory(root.resolve("scratch"));
        Files.writeString(source.resolve("demo.txt"), "original");
        Path script = root.resolve("isolated.mjs"), output = root.resolve("observed.json");
        var module = Path.of("coding-agent/src/best-of-k.mjs").toAbsolutePath().toUri().toString();
        Files.writeString(script, """
                import {writeFile} from 'node:fs/promises';
                import {join} from 'node:path';
                import {runBestOfK} from %s;
                const result = await runBestOfK({ workspace: process.argv[2], tempRoot: process.argv[3],
                  k: 3, maxConcurrency: 1, maxTotalRequests: 2, maxTotalUsd: 0.2, requestBudget: {tokens: 80, usd: 0.1},
                  runCandidate: async ({workspace, id}) => {
                    if (id === 'arm-1') throw new Error('PRIVATE_EXCEPTION');
                    await writeFile(join(workspace, 'demo.txt'), 'PRIVATE_FIX');
                    return {verification:{status:'PASSED', testsRun:2}, receipts:[{effect:'COMMITTED'}]};
                  } });
                await writeFile(process.argv[4], JSON.stringify(result));
                """.formatted(json.writeValueAsString(module)));
        runNode(script, source, scratch, output);
        JsonNode group = json.readTree(output.toFile());
        assertThat(group.path("winnerId").asText()).isEqualTo("arm-2");
        var response = mvc.perform(as(rank(group), alice)).andExpect(status().isOk()).andReturn().getResponse();
        var actual = json.readTree(response.getContentAsByteArray());
        for (String key : List.of("k", "winnerId", "recommended", "selectionRationale", "rejectedReasons", "budgetUsed", "budgetExhausted"))
            assertThat(actual.get(key)).as(key).isEqualTo(group.get(key));
        assertThat(actual.toString()).doesNotContain("PRIVATE_", "demo.txt");
        assertThat(Files.readString(source.resolve("demo.txt"))).isEqualTo("original");
        assertThat(scratch).isEmptyDirectory();
    }

    private void runNode(Path script, Path... paths) throws Exception {
        var command = new ArrayList<>(List.of(System.getProperty("coding.test.node", "node"), script.toString()));
        for (var path : paths) command.add(path.toString());
        var child = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(root.resolve("node.log").toFile()).start();
        try {
            assertThat(child.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).isZero();
        } finally { child.destroyForcibly(); }
    }

    @Test void nodeAndServiceHaveIdenticalOrderScoresFeaturesReasonsAndWinner() throws Exception {
        var groups = List.of(request(good("arm-1")), request(good("b"), good("a")),
                request(good("b"), row("c", "", "FAILED", "NO_EFFECT"), good("a")),
                request(row("a", PATCH, "FAILED", "COMMITTED"), row("b", PATCH, "PASSED", "UNKNOWN"),
                        row("c", "--- a/x\n+++ /dev/null\n@@ -1 +0,0 @@\n-old\n", "PASSED", "COMMITTED")),
                request(good("a").put("status", "PARTIAL"), good("b").put("snapshotUnavailable", true),
                        good("c").put("recoveryRequired", true)),
                request(good("a"), good("b").put("diff", PATCH.replace("app.js", "test/x.spec.js")),
                        good("c").put("diff", PATCH + PATCH.replace("app.js", "two.js"))));
        Path script = root.resolve("rank.mjs"), input = root.resolve("input.json"), output = root.resolve("result.json");
        var module = Path.of("coding-agent/src/best-of-k.mjs").toAbsolutePath().toUri().toString();
        Files.writeString(script, """
                import {readFileSync, writeFileSync} from 'node:fs';
                import {selectBestOfK} from %s;
                const groups = JSON.parse(readFileSync(process.argv[2], 'utf8'));
                writeFileSync(process.argv[3], JSON.stringify(groups.map(g => {
                  const r = selectBestOfK(g.candidates);
                  r.candidates = r.candidates.map(({id,verifierScore}) => ({id,verifierScore}));
                  return r;
                })));
                """.formatted(json.writeValueAsString(module)));
        json.writeValue(input.toFile(), groups);
        runNode(script, input, output);
        var expected = json.readTree(output.toFile());
        try (var ignored = UserContext.open(alice)) {
            for (int i = 0; i < groups.size(); i++) {
                var actual = json.readTree(json.writeValueAsBytes(service.rank(project, groups.get(i))));
                var node = expected.get(i);
                node.fields().forEachRemaining(e -> assertThat(actual.get(e.getKey())).as(e.getKey()).isEqualTo(e.getValue()));
            }
        }
    }
}
