package com.yangbin.yangbinaiagent.router;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.rag.CitationVerifier.EvidenceChunk;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** Purely local checks. Lack of evidence is not evidence of correctness. */
@Component
public class CascadeQualityGate {
    public record CascadePolicy(double minFaithfulness, double confidenceReviewFloor) {
        public CascadePolicy {
            if (!(minFaithfulness >= 0 && minFaithfulness <= 1
                    && confidenceReviewFloor >= 0 && confidenceReviewFloor <= 1))
                throw new IllegalArgumentException("Invalid cascade thresholds");
        }
    }

    public record GateVerdict(boolean passed, String triggerReason, double faithfulnessScore,
                              int invalidCitationCount, int unsupportedNumericCount, int misboundTableCount,
                              long gateLatencyNanos) {}

    private static final JsonFactory JSON = JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private static final Pattern BARE_REFUSAL = Pattern.compile(
            "(?i)(?:(?:抱歉|对不起|很抱歉)[，, ]*)?(?:不(?:知道|清楚)|无法(?:回答|提供|确定)|不能回答|不确定)"
            + "[。.!！]?|(?:抱歉|对不起|很抱歉|sorry|i don['’]t know|i can(?:not|['’]t) answer)[。.!！]?");
    private static final Pattern CUT_OFF = Pattern.compile("(?:\\.\\.\\.|…|[,，:：\\uFFFD]|\\[(?:资料)?\\d*|\\[truncated])$",
            Pattern.CASE_INSENSITIVE);
    private final CitationVerifier verifier;

    public CascadeQualityGate(CitationVerifier verifier) { this.verifier = verifier; }

    public GateVerdict evaluate(String answer, List<EvidenceChunk> evidence, boolean requireJson,
                                double routerConfidence, String currentTier, CascadePolicy policy) {
        long started = System.nanoTime();
        Objects.requireNonNull(currentTier); // No tier, including pro, is exempt from verification.
        String text = answer == null ? "" : answer.strip();
        String reason = null;
        if (text.isEmpty()) reason = "empty_or_truncated";
        else if (requireJson) {
            if (!validJson(answer)) reason = "invalid_json";
        } else if (incomplete(text)) reason = "empty_or_truncated";

        double faithfulness = 0;
        int invalid = 0, unsupported = 0, misbound = 0, supported = 0;
        if (evidence != null && !evidence.isEmpty()) {
            var report = verifier.verify(answer, evidence);
            faithfulness = report.faithfulnessScore();
            invalid = report.invalidCitations().size();
            supported = report.supportedSentenceCount();
            for (var span : report.evidenceSpans()) {
                unsupported += span.unsupportedNumericValues().size();
                misbound += span.misboundTableClaims().size();
            }
            if (reason == null) {
                if (invalid + unsupported + misbound > 0) reason = "citation_tampering_or_misbind";
                else if (report.citedSentenceCount() > 0 && faithfulness < policy.minFaithfulness())
                    reason = "low_faithfulness";
            }
        }
        if (reason == null && supported == 0 && (!Double.isFinite(routerConfidence)
                || routerConfidence < policy.confidenceReviewFloor() || routerConfidence > 1))
            reason = "low_confidence_unverified";
        return new GateVerdict(reason == null, reason, faithfulness, invalid, unsupported, misbound,
                System.nanoTime() - started);
    }

    private static boolean incomplete(String text) {
        if ((text.length() <= 32 && BARE_REFUSAL.matcher(text).matches())
                || CUT_OFF.matcher(text).find() || Character.isHighSurrogate(text.charAt(text.length() - 1))) return true;
        boolean open = false;
        for (int i = text.indexOf("```"); i >= 0; i = text.indexOf("```", i + 3)) open = !open;
        return open;
    }

    private static boolean validJson(String text) {
        try (var parser = JSON.createParser(text)) {
            JsonToken root = parser.nextToken();
            if (root != JsonToken.START_OBJECT && root != JsonToken.START_ARRAY) return false;
            parser.skipChildren();
            return parser.nextToken() == null;
        } catch (IOException invalid) {
            return false;
        }
    }
}
