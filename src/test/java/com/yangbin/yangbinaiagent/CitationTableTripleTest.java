package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Offline deterministic attribution fixtures; these are not model/NLI accuracy measurements. */
class CitationTableTripleTest {
    private final CitationVerifier verifier = new CitationVerifier();
    private static final String TABLE = """
        | Model | Accuracy (%) | Recall (%) | Latency (ms) | Cost (USD) | Samples |
        | :--- | ---: | ---: | ---: | ---: | ---: |
        | Alpha | 96.88 | 89.50 | 42.3 | 0.12 | 320 |
        | Beta | 93.75 | 87.25 | 58.6 | 0.18 | 280 |
        | Gamma | 91.20 | 84.10 | 75.4 | 0.25 | 240 |
        """;

    private record Pair(String name, String content, String modality, String correct, String corrupt,
                        boolean tableAttribution) {
        @Override public String toString() { return name; }
        List<CitationVerifier.EvidenceChunk> evidence() {
            return List.of(new CitationVerifier.EvidenceChunk("table-1", "offline-fixture.md", content, modality, 1));
        }
    }

    static Stream<Pair> pairs() {
        var pairs = new ArrayList<Pair>();
        // Every corruption changes only the claimed scalar or its unit; the scalar still exists in the table.
        add(pairs, "row-accuracy-alpha", "Alpha Accuracy 96.88%", "Alpha Accuracy 93.75%");
        add(pairs, "row-accuracy-beta", "Beta Accuracy 93.75%", "Beta Accuracy 91.20%");
        add(pairs, "row-accuracy-gamma", "Gamma Accuracy 91.20%", "Gamma Accuracy 96.88%");
        add(pairs, "row-recall-alpha", "Alpha Recall 89.50%", "Alpha Recall 87.25%");
        add(pairs, "row-recall-beta", "Beta Recall 87.25%", "Beta Recall 84.10%");
        add(pairs, "row-latency-alpha", "Alpha Latency 42.3 ms", "Alpha Latency 58.6 ms");
        add(pairs, "row-latency-gamma", "Gamma Latency 75.4 ms", "Gamma Latency 42.3 ms");
        add(pairs, "row-cost-beta", "Beta Cost 0.18 USD", "Beta Cost 0.25 USD");
        add(pairs, "row-samples-alpha", "Alpha Samples 320", "Alpha Samples 280");
        add(pairs, "row-only-alpha", "Alpha 96.88%", "Alpha 93.75%");
        add(pairs, "row-only-gamma", "Gamma 75.4 ms", "Gamma 58.6 ms");
        add(pairs, "column-alpha-accuracy", "Alpha Accuracy 96.88%", "Alpha Accuracy 89.50%");
        add(pairs, "column-alpha-recall", "Alpha Recall 89.50%", "Alpha Recall 96.88%");
        add(pairs, "column-beta-accuracy", "Beta Accuracy 93.75%", "Beta Accuracy 87.25%");
        add(pairs, "column-beta-recall", "Beta Recall 87.25%", "Beta Recall 93.75%");
        add(pairs, "column-gamma-accuracy", "Gamma Accuracy 91.20%", "Gamma Accuracy 84.10%");
        add(pairs, "column-gamma-recall", "Gamma Recall 84.10%", "Gamma Recall 91.20%");
        add(pairs, "column-inherited-row", "Alpha Accuracy 96.88%, Recall 89.50%", "Alpha Accuracy 96.88%, Recall 96.88%");
        add(pairs, "unit-latency", "Alpha Latency 42.3 ms", "Alpha Latency 42.3%");
        add(pairs, "unit-cost", "Beta Cost 0.18 USD", "Beta Cost 0.18 ms");
        add(pairs, "unit-accuracy", "Gamma Accuracy 91.20%", "Gamma Accuracy 91.20 ms");
        add(pairs, "compare-comma", "Alpha Accuracy 96.88%, Beta Accuracy 93.75%", "Alpha Accuracy 93.75%, Beta Accuracy 96.88%");
        add(pairs, "compare-semicolon", "Alpha Recall 89.50%; Gamma Recall 84.10%", "Alpha Recall 84.10%; Gamma Recall 89.50%");
        add(pairs, "compare-inline-versus", "Alpha Accuracy 96.88% versus Beta Accuracy 93.75%", "Alpha Accuracy 96.88% versus Beta Accuracy 96.88%");
        add(pairs, "compare-inline-higher", "Alpha Accuracy 96.88% higher than Beta Accuracy 93.75%", "Alpha Accuracy 93.75% higher than Beta Accuracy 96.88%");
        add(pairs, "compare-inline-and", "Alpha Latency 42.3 ms and Beta Latency 58.6 ms", "Alpha Latency 42.3 ms and Beta Latency 42.3 ms");
        add(pairs, "compare-postposed-for", "Accuracy 96.88% for Alpha and 93.75% for Beta", "Accuracy 93.75% for Alpha and 96.88% for Beta");
        add(pairs, "compare-postposed-of", "Recall 89.50% of Alpha and 87.25% of Beta", "Recall 87.25% of Alpha and 89.50% of Beta");
        add(pairs, "compare-three-rows", "Alpha Accuracy 96.88%, Beta Accuracy 93.75%, Gamma Accuracy 91.20%", "Alpha Accuracy 96.88%, Beta Accuracy 91.20%, Gamma Accuracy 93.75%");
        String chinese = "| 模型 | 准确率（%） | 召回率（%） |\n|---|---|---|\n|甲组|96.88|89.50|\n|乙组|93.75|87.25|";
        pairs.add(new Pair("compare-chinese", chinese, "table", "甲组准确率为96.88%，高于乙组的93.75%[1]。", "甲组准确率为93.75%，高于乙组的96.88%[1]。", true));
        pairs.add(new Pair("nfkc-header-and-cells", TABLE.replace("Alpha", "Ａｌｐｈａ").replace("96.88", "９６．８８").replace("(%)", "（％）"), "table", "Alpha Accuracy 96.88%[1].", "Alpha Accuracy 93.75%[1].", true));
        pairs.add(new Pair("text-modality-table", TABLE, "text", "Alpha Accuracy 96.88%[1].", "Alpha Accuracy 93.75%[1].", true));
        pairs.add(new Pair("no-outer-pipes", TABLE.replaceAll("(?m)^\\| | \\|$", ""), null, "Beta Recall 87.25%[1].", "Beta Recall 93.75%[1].", true));
        pairs.add(new Pair("repeated-separator", TABLE.replace("| Beta", "|---|---|---|---|---|---|\n| Beta"), "table", "Alpha Accuracy 96.88%[1].", "Alpha Accuracy 93.75%[1].", true));
        pairs.add(new Pair("isolated-separator", TABLE.replace("| Beta", "|---|\n| Beta"), "table", "Beta Accuracy 93.75%[1].", "Beta Accuracy 96.88%[1].", true));
        String second = "| Model | Throughput (MB) |\n|---|---|\n|Delta|128.5|\n|Epsilon|256.5|";
        pairs.add(new Pair("multiple-separated-tables", TABLE + "\nSecond benchmark\n" + second, "text", "Delta Throughput 128.5 MB[1].", "Delta Throughput 256.5 MB[1].", true));
        pairs.add(new Pair("multiple-adjacent-tables", TABLE + second, "table", "Epsilon Throughput 256.5 MB[1].", "Epsilon Throughput 128.5 MB[1].", true));
        String comma = "| Model | Samples | Accuracy (%) |\n|---|---|---|\n|Alpha|1,280|96.88|\n|Beta|2,560|93.75|";
        pairs.add(new Pair("thousands-separator", comma, "table", "Alpha Samples 1,280[1].", "Alpha Samples 2,560[1].", true));
        String escaped = "| Model | Accuracy (%) |\n|---|---|\n|Alpha \\| Plus|96.88|\n|Beta|93.75|";
        pairs.add(new Pair("escaped-pipe-row", escaped, "table", "Alpha | Plus Accuracy 96.88%[1].", "Alpha | Plus Accuracy 93.75%[1].", true));
        // Non-table and legacy figure evidence keep the existing numeric-only behavior.
        pairs.add(new Pair("plain-text-compatibility", "Alpha Accuracy is 96.88%.", "text", "Alpha Accuracy is 96.88%[1].", "Alpha Accuracy is 93.75%[1].", false));
        pairs.add(new Pair("figure-compatibility", "Alpha Latency is 42.3 ms.", "figure", "Alpha Latency is 42.3 ms[1].", "Alpha Latency is 58.6 ms[1].", false));
        pairs.add(new Pair("invalid-pipe-text-compatibility", "Alpha | Accuracy is 96.88%.", "text", "Alpha Accuracy is 96.88%[1].", "Alpha Accuracy is 93.75%[1].", false));
        pairs.add(new Pair("table-modality-unstructured-compatibility", "Alpha Recall is 89.50%.", "table", "Alpha Recall is 89.50%[1].", "Alpha Recall is 87.25%[1].", false));
        return pairs.stream();
    }

    private static void add(List<Pair> pairs, String name, String correct, String corrupt) {
        pairs.add(new Pair(name, TABLE, "table", correct + "[1].", corrupt + "[1].", true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("pairs")
    void pairedAttributionRegressions(Pair pair) {
        var good = verifier.verify(pair.correct(), pair.evidence());
        var bad = verifier.verify(pair.corrupt(), pair.evidence());
        assertThat(good.citedSentenceCount()).as(pair.name()).isEqualTo(1);
        assertThat(good.evidenceSpans()).as(pair.name() + " valid: " + good).allSatisfy(span -> {
            assertThat(span.misboundTableClaims()).isEmpty();
            assertThat(span.supported()).isTrue();
        });
        assertThat(bad.supportedSentenceCount()).as(pair.name()).isZero();
        if (pair.tableAttribution()) {
            assertThat(bad.evidenceSpans().getFirst().misboundTableClaims()).as(pair.name()).isNotEmpty();
            assertThat(bad.evidenceSpans().getFirst().unsupportedNumericValues()).as("The corrupt scalar is present, so the flat check alone misses " + pair.name()).isEmpty();
        } else {
            assertThat(bad.evidenceSpans().getFirst().misboundTableClaims()).isEmpty();
            assertThat(bad.evidenceSpans().getFirst().unsupportedNumericValues()).isNotEmpty();
        }
    }

    @Test void pairedTableBenchmarkReportsPerfectFixturePrecisionRecallAndNoComparisonFalsePositives() {
        var fixtures = pairs().filter(Pair::tableAttribution).toList();
        assertThat(fixtures).hasSizeGreaterThanOrEqualTo(24);
        int tp = 0, fp = 0, fn = 0, tn = 0;
        for (var pair : fixtures) {
            var good = verifier.verify(pair.correct(), pair.evidence()).evidenceSpans().getFirst();
            var bad = verifier.verify(pair.corrupt(), pair.evidence()).evidenceSpans().getFirst();
            if (!bad.misboundTableClaims().isEmpty()) tp++; else fn++;
            if (!good.misboundTableClaims().isEmpty()) fp++; else tn++;
        }
        double precision = tp / (double) (tp + fp), recall = tp / (double) (tp + fn);
        double f1 = 2 * precision * recall / (precision + recall);
        System.out.printf(java.util.Locale.ROOT,
            "CITATION_TABLE_TRIPLE_BENCHMARK pairs=%d TP=%d FP=%d FN=%d TN=%d precision=%.6f recall=%.6f F1=%.6f%n",
            fixtures.size(), tp, fp, fn, tn, precision, recall, f1);
        assertThat(fp).isZero(); assertThat(fn).isZero();
        assertThat(tp).isEqualTo(fixtures.size()); assertThat(tn).isEqualTo(fixtures.size());
        assertThat(precision).isEqualTo(1); assertThat(recall).isEqualTo(1); assertThat(f1).isEqualTo(1);
    }

    @Test void legacyEvidenceSpanConstructorsAndJsonDefaultToEmptyAttributionList() throws Exception {
        var six = new CitationVerifier.EvidenceSpan("claim", List.of("1"), 1, true, 0, 5);
        var seven = new CitationVerifier.EvidenceSpan("claim", List.of("1"), 1, true, 0, 5, List.of("99%"));
        assertThat(six.misboundTableClaims()).isEmpty(); assertThat(seven.misboundTableClaims()).isEmpty();
        var old = new ObjectMapper().readValue("""
            {"sentence":"claim","citationIds":["1"],"supportScore":1,"supported":true,"start":0,"end":5,"unsupportedNumericValues":[]}
            """, CitationVerifier.EvidenceSpan.class);
        assertThat(old.misboundTableClaims()).isEmpty();
    }

    @Test void lexicalNormalizationRetainsLegacyCamelCaseParts() {
        var chunks = List.of(new CitationVerifier.EvidenceChunk("1", "router.md", "SmartRouterService"));
        assertThat(verifier.verify("Smart Router Service[1].", chunks).supportedSentenceCount()).isEqualTo(1);
    }

    @Test void ambiguousParallelListsAndUnknownRowLabelsAbstainFromAttribution() {
        for (String answer : List.of("Alpha / Beta Accuracy 96.88% / 93.75%[1].", "Alpha and Beta Accuracy 96.88%, 93.75%[1].",
            "Alpha 与 Beta 的 Accuracy 分别为 96.88%、93.75%[1]。", "Unknown Accuracy 96.88%[1].")) {
            assertThat(verifier.verify(answer, List.of(new CitationVerifier.EvidenceChunk("1", "x", TABLE)))
                .evidenceSpans().getFirst().misboundTableClaims()).isEmpty();
        }
    }

    @Test void repeatedValuesAndRowNamePrefixesDoNotCauseFalseRejection() {
        String table = "| Model | Accuracy (%) |\n|---|---|\n|Alpha|96.88|\n|Alpha Plus|93.75|\n|Beta|96.88|";
        var chunks = List.of(new CitationVerifier.EvidenceChunk("1", "x", table));
        assertThat(verifier.verify("Beta Accuracy 96.88%[1].", chunks).supportedSentenceCount()).isEqualTo(1);
        assertThat(verifier.verify("Alpha Plus Accuracy 93.75%[1].", chunks).supportedSentenceCount()).isEqualTo(1);
        assertThat(verifier.verify("Alpha Plus Accuracy 96.88%[1].", chunks).evidenceSpans().getFirst().misboundTableClaims()).isNotEmpty();
    }

    @Test void nonCitedTablesCannotSupplyAttributionAndOffsetsRemainOriginal() {
        String answer = "Alpha Accuracy 93.75%[1].";
        var chunks = List.of(new CitationVerifier.EvidenceChunk("1", "a", TABLE),
            new CitationVerifier.EvidenceChunk("2", "b", TABLE.replace("96.88", "93.75")));
        var report = verifier.verify(answer, chunks);var span = report.evidenceSpans().getFirst();
        assertThat(span.supported()).isFalse();assertThat(span.misboundTableClaims()).containsExactly("row=alpha, col=accuracy, value=93.75%");
        assertThat(answer.substring(span.start(), span.end()).trim()).isEqualTo(span.sentence());
        assertThat(verifier.verify("Alpha Accuracy 93.75%[1][2].", chunks).supportedSentenceCount()).isEqualTo(1);
    }
}
