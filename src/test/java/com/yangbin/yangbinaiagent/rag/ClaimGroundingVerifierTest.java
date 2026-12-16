package com.yangbin.yangbinaiagent.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.controller.GroundingController;
import com.yangbin.yangbinaiagent.rag.CitationVerifier.EvidenceChunk;
import com.yangbin.yangbinaiagent.rag.ClaimGroundingVerifier.ClaimVerdict;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Arrays;
import java.util.List;

import static com.yangbin.yangbinaiagent.rag.ClaimGroundingVerifier.Status.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ClaimGroundingVerifierTest {
    private final ClaimGroundingVerifier verifier = new ClaimGroundingVerifier(new CitationVerifier());
    private static final String TABLE = "| Model | Accuracy (%) | Recall (%) |\n|---|---|---|\n|Alpha|96|90|\n|Beta|88|83|";
    private static final String URL = "/api/ai/rag/verify-claims";
    private static EvidenceChunk doc(String id, String content) { return new EvidenceChunk(id, id + ".md", content); }
    private ClaimVerdict single(String answer, String content) {
        var claims = verifier.verify(answer, List.of(doc("one", content))).claims();
        assertThat(claims).hasSize(1);
        return claims.getFirst();
    }
    private List<ClaimGroundingVerifier.SourceContradiction> compare(String a, String b) {
        return verifier.detectCrossDocumentContradictions(List.of(doc("left", a), doc("right", b)));
    }

    @Test void mixedTruthAndOriginalOffsets() {
        var answer = "  🔍网关 P95 为 49ms，但网关 P99 为 180ms。[资料1]";
        var report = verifier.verify(answer, List.of(doc("trace", "🔍网关 P95 为 49ms，网关 P99 为 70ms。")));
        assertThat(report.claims()).extracting(ClaimVerdict::status).containsExactly(SUPPORTED, CONTRADICTED);
        assertThat(report.claims()).allSatisfy(c -> {
            assertThat(answer.substring(c.start(), c.end())).isEqualTo(c.claimText());
            assertThat(c.citationIds()).containsExactly("trace");
        });
        assertThat(report.claims().getLast().unsupportedNumbers()).containsExactly("180ms");
        assertThat(report.faithfulnessScore()).isEqualTo(0.5);
    }
    @Test void localCitationsDoNotPoolOrLeakAcrossSentences() {
        var report = verifier.verify("搜索已启用[1]，因此缓存已开启[2]。搜索已启用。",
                List.of(doc("search", "搜索已启用"), doc("cache", "缓存已开启")));
        assertThat(report.claims()).extracting(ClaimVerdict::citationIds)
                .containsExactly(List.of("search"), List.of("cache"), List.of());
        assertThat(report.claims()).extracting(ClaimVerdict::status).containsExactly(SUPPORTED, SUPPORTED, UNSUPPORTED);
    }
    @Test void groupedDecimalsRemainAtomic() {
        assertThat(single("网关成本为 1,234.50 元[1]。", "网关成本为 1,234.50 元").status()).isEqualTo(SUPPORTED);
    }
    @Test void negativeBeforePositive() {
        assertThat(single("审计服务已启用[1]", "审计服务未启用").status()).isEqualTo(CONTRADICTED);
        assertThat(single("审计服务未启用[1]", "审计服务已启用").status()).isEqualTo(CONTRADICTED);
        assertThat(single("审计服务未启用[1]", "审计服务未启用").status()).isEqualTo(SUPPORTED);
    }
    @Test void permissionObjectIsPartOfKey() {
        assertThat(single("网关允许匿名访问[1]", "网关禁止匿名访问").status()).isEqualTo(CONTRADICTED);
        assertThat(compare("网关允许匿名访问", "网关禁止写入")).isEmpty();
    }
    @Test void otherMetricCannotSupplySwappedValue() {
        var c = single("Atlas P95 is 180ms [1]", "Atlas P95 is 49ms and Atlas P99 is 180ms");
        assertThat(c.status()).isEqualTo(CONTRADICTED);
        assertThat(c.contradictionDetails()).anyMatch(d -> d.contains("49ms"));
    }
    @Test void plainIntegerAndUnitTampering() {
        assertThat(single("网关配额为 30 [1]", "网关配额为 20").status()).isEqualTo(CONTRADICTED);
        assertThat(single("Gateway latency 49s [1]", "Gateway latency 49ms").status()).isEqualTo(CONTRADICTED);
    }
    @Test void tableRowAndColumnSwaps() {
        for (String value : List.of("88", "90")) {
            var c = single("Alpha Accuracy " + value + "% [1]", TABLE);
            assertThat(c.status()).isEqualTo(CONTRADICTED);
            assertThat(c.misboundTableClaims()).isNotEmpty();
        }
    }
    @Test void tableRowInheritsAcrossClauses() {
        var report = verifier.verify("Alpha Accuracy 96%, Recall 83% [1]", List.of(doc("grid", TABLE)));
        assertThat(report.claims()).extracting(ClaimVerdict::status).containsExactly(SUPPORTED, CONTRADICTED);
        assertThat(report.claims().getLast().misboundTableClaims()).isNotEmpty();
    }
    @Test void inheritedUnitsDoNotReduceLexicalSupport() {
        var grid = "|服务|P95 (ms)|价格 (元)|\n|---|---|---|\n|订单|49|120|";
        assertThat(single("订单 P95 49ms[1]", grid).status()).isEqualTo(SUPPORTED);
        assertThat(single("订单价格为120元[1]", grid).status()).isEqualTo(SUPPORTED);
        assertThat(compare(grid, "订单 P95 为 180ms")).hasSize(1);
    }
    @Test void customTableColumnAndStatusAreBound() {
        var grid = "|服务|库存|状态|\n|---|---|---|\n|订单|49|已禁用|\n|支付|90|已启用|";
        assertThat(single("订单库存为49[1]", grid).status()).isEqualTo(SUPPORTED);
        assertThat(single("订单库存为33[1]", grid).status()).isEqualTo(CONTRADICTED);
        assertThat(single("订单已启用[1]", grid).status()).isEqualTo(CONTRADICTED);
        assertThat(compare(grid, grid.replace("已禁用", "已启用"))).hasSize(1);
    }
    @Test void conjunctionInheritsSubjectWithoutSplittingConcurrency() {
        var report = verifier.verify("并发服务 P95 为49ms和P99为180ms[1]", List.of(doc("data", "并发服务 P95 为49ms，P99为90ms")));
        assertThat(report.claims()).extracting(ClaimVerdict::status).containsExactly(SUPPORTED, CONTRADICTED);
    }
    @Test void competingCitedSourcesSurfaceBothConflictAndVerdict() {
        var report = verifier.verify("支付 P95 为 49ms[1][2]", List.of(doc("a", "支付 P95 为49ms"), doc("b", "支付 P95 为80ms")));
        var c = report.claims().getFirst();
        assertThat(c.status()).isEqualTo(CONTRADICTED);
        assertThat(c.citationIds()).containsExactly("a", "b");
        assertThat(c.unsupportedNumbers()).isEmpty();
        assertThat(report.crossDocumentContradictions()).hasSize(1);
    }
    @Test void unsupportedAndPartialAreNotContradictions() {
        assertThat(single("蓝鲸在海洋中生活[1]", "网关延迟为10ms").status()).isEqualTo(UNSUPPORTED);
        assertThat(single("Atlas stores encrypted backups permanently [1]", "Atlas stores backups").status()).isEqualTo(PARTIAL);
        assertThat(single("支付 P95 为 22ms[1]", "天气晴朗").status()).isEqualTo(UNSUPPORTED);
    }
    @Test void badReferencesFailClosed() {
        for (String bad : List.of("[0]", "[1][2]", "[9999999999999999999999999]", "[abc]", ""))
            assertThat(single("缓存已开启" + bad, "缓存已开启").status()).isEqualTo(UNSUPPORTED);
    }
    @Test void nullChunksPreservePositions() {
        var report = verifier.verify("日志已启用[1]。日志已启用[3]。", Arrays.asList(null, doc("x", null), doc("log", "日志已启用")));
        assertThat(report.claims()).extracting(ClaimVerdict::status).containsExactly(UNSUPPORTED, SUPPORTED);
        assertThat(report.claims().getLast().citationIds()).containsExactly("log");
    }
    @Test void emptyInputsAndBrokenTable() {
        assertThat(verifier.verify(null, null).claims()).isEmpty();
        assertThat(verifier.verify(" [1] 。", null).faithfulnessScore()).isZero();
        assertThat(verifier.detectCrossDocumentContradictions(null)).isEmpty();
        assertThat(compare("a|b\n|--|\n|x|1|", "a|b\n|---|---|\n|x|2|")).isEmpty();
    }
    @Test void structuredNumericDisagreement() {
        assertThat(compare("支付服务的 P95 为 49ms。", "支付服务 P95 为 180ms")).containsExactly(
                new ClaimGroundingVerifier.SourceContradiction("支付服务", "p95", "left", "49ms", "right", "180ms", "NUMERIC"));
    }
    @Test void polarityDisagreement() {
        assertThat(compare("登录服务已禁用", "登录服务已启用")).extracting("kind").containsExactly("POLARITY");
        assertThat(compare("Export is not allowed", "Export is allowed")).hasSize(1);
    }
    @Test void cellDisagreementAndCanonicalValues() {
        assertThat(compare(TABLE, TABLE.replace("|96|90|", "|96.0|78|"))).singleElement().satisfies(c -> {
            assertThat(c.kind()).isEqualTo("TABLE");
            assertThat(c.entityKey()).isEqualTo("alpha");
            assertThat(c.metricOrAspect()).isEqualTo("recall");
            assertThat(c.valueA()).isEqualTo("90%");
        });
    }
    @Test void sameValuesDistinctSubjectsAndSameDocumentAreNotConflicts() {
        assertThat(compare("网关 P95 为 49.0 毫秒", "网关 P95 为 49ms")).isEmpty();
        assertThat(compare("网关 P95 为 49ms", "网关 P99 为 50ms")).isEmpty();
        assertThat(compare("备份已开启", "日志已关闭")).isEmpty();
        assertThat(compare("日志已开启", "日志已启用")).isEmpty();
        assertThat(verifier.detectCrossDocumentContradictions(List.of(doc("left", "日志已开启"),
                new EvidenceChunk("other", "left.md", "日志已关闭")))).isEmpty();
    }
    @Test void uncitedConflictDoesNotChangeVerdict() {
        var r = verifier.verify("日志已开启[1]", List.of(doc("a", "日志已开启"), doc("b", "日志已关闭")));
        assertThat(r.claims().getFirst().status()).isEqualTo(SUPPORTED);
        assertThat(r.crossDocumentContradictions()).hasSize(1);
    }
    @Test void unauthenticatedRequestReturns401AndNoEvent() throws Exception {
        var bus = new AgentEventBus();
        var mvc = MockMvcBuilders.standaloneSetup(new GroundingController(verifier, bus)).build();
        mvc.perform(post(URL).contextPath("/api").contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());
        assertThat(bus.recent("admin", 5)).isEmpty();
    }
    @Test void authenticatedApiPublishesOnlyOwnerScopedCounters() throws Exception {
        var bus = new AgentEventBus();
        var mvc = MockMvcBuilders.standaloneSetup(new GroundingController(verifier, bus)).build();
        var user = new UserContext.User("a".repeat(32), "user");
        try (var ignored = UserContext.open(user)) {
            var request = new GroundingController.Request("PrivateCache is enabled [1]",
                    List.of(doc("sensitive", "PrivateCache is enabled"), doc("other", "PrivateCache is disabled")));
            mvc.perform(post(URL).contextPath("/api").contentType("application/json").content(new ObjectMapper().writeValueAsBytes(request)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.claims[0].status").value("SUPPORTED"))
                    .andExpect(jsonPath("$.crossDocumentContradictions[0].kind").value("POLARITY"))
                    .andExpect(jsonPath("$.durationMs").isNumber()).andExpect(jsonPath("$.faithfulnessScore").value(1.0));
        }
        assertThat(bus.recent("admin", 1)).isEmpty();
        assertThat(bus.recent(user.id(), 5)).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo(AgentRuntimeEvent.EventType.CLAIM_GROUNDING_VERIFIED);
            assertThat(e.metrics()).containsOnlyKeys("durationMs", "spanCount", "hitCount", "chunkCount");
            assertThat(e.toString()).doesNotContainIgnoringCase("privatecache", "sensitive", "other.md");
        });
    }
    @Test void rejectsBadAndOversizedBodiesBeforeEvents() {
        var bus = new AgentEventBus();
        var controller = new GroundingController(verifier, bus);
        try (var ignored = UserContext.open(UserContext.ADMIN)) {
            assertThat(controller.verifyClaims(null).getStatusCode().value()).isEqualTo(400);
            assertThat(controller.verifyClaims(new GroundingController.Request("x".repeat(8193), List.of()))
                    .getStatusCode().value()).isEqualTo(413);
        }
        assertThat(bus.recent("admin", 1)).isEmpty();
    }
}
