package com.yangbin.yangbinaiagent.memory;

/**
 * Provenance-carrying Knowledge Graph triple extracted from active or superseded memory items.
 */
public record KnowledgeTriple(
        String tripleId,
        String subject,
        String relation,
        String object,
        String tValid,
        String tSupersede,
        String evidenceId,
        double confidence,
        String status
) {
    public boolean isActive() {
        return "ACTIVE".equals(status);
    }
}
