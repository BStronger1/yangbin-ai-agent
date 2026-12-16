package com.yangbin.yangbinaiagent.memory;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KnowledgeGraphBuilderTest {
    @Test
    void buildsCausalAndSupersessionTriplesAndResolvesAliases() {
        EntityAliasResolver resolver = new EntityAliasResolver();
        assertEquals("cedar engine", resolver.register("CedarEngine.old"));
        assertEquals("cedar engine", resolver.resolve("cedar_engine.v2"));

        MemoryService.Item i1 = new MemoryService.Item();
        i1.id = "11111111-1111-1111-1111-111111111111";
        i1.key = "CedarEngine.old";
        i1.content = "CedarEngine depends on RelayAlpha";
        i1.kind = "FACT";
        i1.status = "ACTIVE";
        i1.version = 1;
        i1.createdAt = "2025-01-01T00:00:00Z";
        i1.updatedAt = "2025-01-01T00:00:00Z";
        i1.factUpdatedAt = "2025-01-01T00:00:00Z";

        MemoryService.Item i2 = new MemoryService.Item();
        i2.id = "22222222-2222-2222-2222-222222222222";
        i2.key = "CedarEngine.new";
        i2.content = "CedarEngine depends on RelayBeta and RelayBeta causes OutcomeGamma";
        i2.kind = "FACT";
        i2.status = "ACTIVE";
        i2.version = 1;
        i2.createdAt = "2026-01-01T00:00:00Z";
        i2.updatedAt = "2026-01-01T00:00:00Z";
        i2.factUpdatedAt = "2026-01-01T00:00:00Z";

        KnowledgeGraphBuilder builder = new KnowledgeGraphBuilder();
        var snap = builder.build(List.of(i1, i2));
        assertTrue(snap.activeTripleCount() >= 2);
        assertTrue(snap.supersededTripleCount() >= 1);
        assertTrue(snap.relationCounts().getOrDefault("DEPENDS_ON", 0) >= 2);
        assertTrue(snap.relationCounts().getOrDefault("CAUSES", 0) >= 1);
    }
}
