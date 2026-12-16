package com.yangbin.yangbinaiagent;

import com.yangbin.yangbinaiagent.memory.HmmemLiteGraph;
import com.yangbin.yangbinaiagent.memory.MemoryService;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Small adversarial contracts in addition to the exported paired Wave 11 benchmark. */
class HmmemGraphSafetyTest {
    private static final String TIME="2026-12-01T00:00:00Z";

    private static MemoryService.Item item(String id,String key,String content) {
        var item=new MemoryService.Item();item.id=id;item.key=key;item.content=content;
        item.kind="FACT";item.status="ACTIVE";item.version=1;item.createdAt=TIME;item.updatedAt=TIME;
        return item;
    }

    @Test void twoHopIsBoundedAndExplainsOnlySimplePaths() {
        var graph=new HmmemLiteGraph();
        var source=item("source","entry-point","CheckoutEdge depends on RelayBridge because delivery is durable.");
        var relay=item("relay","relay-config","RelayBridge depends on Kafka.");
        var target=item("target","cluster-mode","Kafka migrated to KRaft.");
        var beyond=item("beyond","controller-rule","KRaft depends on QuorumGate.");
        var items=List.of(source,relay,target,beyond);
        var oneHop=graph.rankOneHop("CheckoutEdge",items);
        var twoHop=graph.rank("CheckoutEdge",items);
        assertFalse(oneHop.stream().anyMatch(r->r.item().id.equals("target")));
        var hit=twoHop.stream().filter(r->r.item().id.equals("target")).findFirst().orElseThrow();
        assertEquals(0,hit.anchorScore());assertEquals(2,hit.hopDepth());assertEquals("relay",hit.viaNodeId());
        assertEquals(List.of("source","relay","target"),hit.evidencePath());
        double seed=twoHop.stream().filter(r->r.item().id.equals("source")).findFirst().orElseThrow().anchorScore();
        assertEquals(seed*.12,hit.score(),1e-12);
        assertFalse(twoHop.stream().anyMatch(r->r.item().id.equals("beyond")));
        for(var ranked:twoHop)assertEquals(ranked.evidencePath().size(),new HashSet<>(ranked.evidencePath()).size());
        assertEquals(seed,twoHop.stream().filter(r->r.item().id.equals("source")).findFirst().orElseThrow().score(),1e-12);
    }

    @Test void obsoleteNodesNeverSeedOrBridgeIntoUnrelatedFacts() {
        var graph=new HmmemLiteGraph();
        var old=item("old","CheckoutEdge.policy.old","CheckoutEdge depends on RetiredRelay.");
        var latest=item("latest","CheckoutEdge.policy.current","The policy was migrated to ReplacementRelay.");
        latest.updatedAt="2026-12-02T00:00:00Z";
        var staleBranch=item("branch","retired-constraint","RetiredRelay depends on LostVault.");
        var leaf=item("leaf","vault-rule","LostVault requires obsolete plaintext backups.");
        var items=List.of(old,latest,staleBranch,leaf);
        for(var ranked:List.of(graph.rank("CheckoutEdge",items),graph.rankOneHop("CheckoutEdge",items))) {
            assertEquals("latest",ranked.getFirst().item().id);
            assertFalse(ranked.stream().anyMatch(r->Set.of("branch","leaf").contains(r.item().id)));
        }
        var external=item("external","inbound","IncomingGate depends on CheckoutEdge.");
        var inbound=graph.rank("IncomingGate",List.of(external,old,latest,staleBranch,leaf));
        assertFalse(inbound.stream().anyMatch(r->Set.of("branch","leaf").contains(r.item().id)));
        assertEquals("ACTIVE",old.status);assertEquals(1,old.version);
    }

    @Test void equalTimestampsAndRecordVersionsNeverChooseAConflictingWinner() {
        var graph=new HmmemLiteGraph();
        var first=item("first","Kafka.mode.old","Kafka migrated to ZooKeeper.");
        var second=item("second","Kafka.mode.current","Kafka migrated to KRaft.");second.version=7;
        var summary=graph.analyze(List.of(second,first));
        assertTrue(summary.nodes().stream().allMatch(n->n.supersededBy()==null));
        assertEquals(1,summary.consolidations().size());
        assertEquals("CONFLICTING_ACTIVE",summary.consolidations().getFirst().reasonType());
        assertEquals(1,summary.healthSummary().conflictCount());
        assertEquals(0,summary.healthSummary().obsoleteCount());
        assertEquals(summary,graph.analyze(List.of(first,second)));
    }

    @Test void duplicateCandidatesAreDeterministicAndDistinctPropertiesStaySeparate() {
        var graph=new HmmemLiteGraph();
        var first=item("a","kafka-note-a","Kafka requires quorum durable acknowledgements.");
        var second=item("b","kafka-note-b","Kafka requires quorum durable acknowledgements.");
        var candidates=graph.detectConsolidations(List.of(second,first));
        assertEquals(1,candidates.size());assertEquals("DUPLICATE_REDUNDANT",candidates.getFirst().reasonType());
        assertEquals("a",candidates.getFirst().keepItemId());assertEquals("b",candidates.getFirst().archiveItemId());
        assertEquals(candidates,graph.detectConsolidations(List.of(first,second)));
        assertEquals(1,candidates.getFirst().archiveVersion());
        var database=item("db","CheckoutService.database","CheckoutService uses PostgreSQL durable replica ledger database");
        var limit=item("limit","CheckoutService.rate-limit","CheckoutService uses Redis durable replica ledger limits");
        assertTrue(graph.detectConsolidations(List.of(database,limit)).isEmpty());
        second.status="ARCHIVED";assertTrue(graph.detectConsolidations(List.of(first,second)).isEmpty());
    }

    @Test void allFourRelationsAndLegacyRecordConstructorsRemainAvailable() {
        var graph=new HmmemLiteGraph();
        var item=item("a","Kafka","Kafka requires quorum.");
        var summary=graph.analyze(List.of(item));
        assertEquals(Set.of("ENTITY","TEMPORAL","CAUSAL","SEMANTIC"),summary.relationCounts().keySet());
        assertEquals(0,summary.relationCounts().values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(1,new HmmemLiteGraph.Summary(summary.nodes(),summary.edges(),1,0).nodeCount());
        assertEquals(0,new HmmemLiteGraph.RankedItem(item,1,1,null).hopDepth());
    }

    @Test void factClockSurvivesLifecycleTimestampChangesAndInvalidatesWarmSnapshot() {
        var graph=new HmmemLiteGraph();
        var old=item("old","Kafka.mode.old","Kafka uses ZooKeeper.");
        old.factUpdatedAt=TIME;old.updatedAt="2026-12-05T00:00:00Z";
        var current=item("current","Kafka.mode.current","Kafka migrated to KRaft.");
        current.factUpdatedAt="2026-12-02T00:00:00Z";current.updatedAt=current.factUpdatedAt;
        var items=List.of(old,current);
        assertEquals("current",graph.analyze(items).nodes().stream().filter(n->n.id().equals("old")).findFirst().orElseThrow().supersededBy());
        // A true later factual correction is a cache-key change even if lifecycle timestamps stay put.
        old.factUpdatedAt="2026-12-06T00:00:00Z";
        assertEquals("old",graph.analyze(items).nodes().stream().filter(n->n.id().equals("current")).findFirst().orElseThrow().supersededBy());
    }

    @Test void newerPreferenceNeverReplacesAFactJustBecauseItsKeyIsInTheSameFamily() {
        var graph=new HmmemLiteGraph();
        var fact=item("fact","Kafka.mode.old","Kafka uses quorum acknowledgements.");
        var preference=item("preference","Kafka.mode.current",fact.content);
        preference.kind="PREFERENCE";preference.updatedAt="2026-12-02T00:00:00Z";
        var summary=graph.analyze(List.of(fact,preference));
        assertTrue(summary.nodes().stream().allMatch(node->node.supersededBy()==null));
        assertTrue(summary.consolidations().isEmpty());assertEquals(0,summary.healthSummary().obsoleteCount());
    }

    @Test void negationAndChangedNegationScopeCannotBecomeDuplicateArchiveSuggestions() {
        var graph=new HmmemLiteGraph();
        String tail=" during ordinary production traffic with durable replicas and immutable audit records";
        for(var pair:List.of(
                List.of("Kafka stores backups"+tail,"Kafka never stores backups"+tail),
                List.of("Kafka caching disabled and logging enabled"+tail,"Kafka caching enabled and logging disabled"+tail),
                List.of("Kafka backups are not disabled"+tail,"Kafka backups are not not disabled"+tail))) {
            var a=item("a","Kafka.policy",pair.get(0));var b=item("b","Kafka.policy",pair.get(1));
            var suggestions=graph.detectConsolidations(List.of(a,b));
            assertEquals(1,suggestions.size());assertEquals("CONFLICTING_ACTIVE",suggestions.getFirst().reasonType());
        }
    }

    @Test void signedAndBoundedNumericDifferencesRequireReviewButEqualPositiveValuesDoNot() {
        var graph=new HmmemLiteGraph();
        String prefix="Kafka retains ",suffix=" records during ordinary production traffic with durable replicas and immutable audit logs";
        for(var pair:List.of(List.of("-1","1"),List.of("<10",">10"),List.of("<=10",">=10"))) {
            var a=item("a","Kafka.retention",prefix+pair.get(0)+suffix);
            var b=item("b","Kafka.retention",prefix+pair.get(1)+suffix);
            var suggestions=graph.detectConsolidations(List.of(a,b));
            assertEquals(1,suggestions.size());assertEquals("CONFLICTING_ACTIVE",suggestions.getFirst().reasonType());
        }
        var a=item("a","Kafka.retention",prefix+"10"+suffix);
        var b=item("b","Kafka.retention",prefix+"+10"+suffix);
        assertEquals("DUPLICATE_REDUNDANT",graph.detectConsolidations(List.of(a,b)).getFirst().reasonType());
    }

    @Test void unknownFactTimeNeverInventsAReplacementAndCandidateIdsStayStable() {
        var graph=new HmmemLiteGraph();
        var a=item("a","Kafka.mode.old","Kafka migrated to ZooKeeper.");
        a.createdAt=null;a.updatedAt=null;
        var b=item("b","Kafka.mode.current","Kafka migrated to KRaft.");
        var summary=graph.analyze(List.of(a,b));
        assertTrue(summary.nodes().stream().allMatch(node->node.supersededBy()==null));
        assertEquals("CONFLICTING_ACTIVE",summary.consolidations().getFirst().reasonType());
        assertEquals(summary.consolidations(),graph.detectConsolidations(List.of(b,a)));
    }
}
