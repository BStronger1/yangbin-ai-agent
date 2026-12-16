package com.yangbin.yangbinaiagent.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.MemoryController;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.*;
import java.util.*;

import static com.yangbin.yangbinaiagent.memory.MemoryService.Resolution.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class HmmemAdaptiveAndConflictTest {
    private final HmmemLiteGraph graph=new HmmemLiteGraph();
    private static final String TIME="2026-01-01T00:00:00Z";
    private static MemoryService.Item item(String id,String key,String body) {
        var i=new MemoryService.Item(); i.id=id; i.key=key; i.content=body; i.kind="FACT";
        i.status="ACTIVE"; i.version=1; i.updatedAt=TIME; return i;
    }
    private final List<MemoryService.Item> chain=List.of(
        item("a","CheckoutEdge","RelayBridge because delivery"),item("b","relay","RelayBridge depends on Kafka"),
        item("c","controller","Kafka migrated to KRaft"),item("d","audit","delivery CheckoutEdge"));
    private HmmemLiteGraph.QueryGateProfile gate(String q) { return graph.rankAdaptive(q,chain).gate(); }
    private static HmmemLiteGraph.RankedItem hit(List<HmmemLiteGraph.RankedItem> rows,String id) {
        return rows.stream().filter(r->id.equals(r.item().id)).findFirst().orElseThrow();
    }
    @Test void exactKeyAndSingleEntity() {
        assertEquals(List.of("exactKey"),gate("CheckoutEdge").matchedSignals());
        assertEquals("directLookup",gate("Kafka").mode());
        assertTrue(graph.rankAdaptive(null,null).items().isEmpty());
    }
    @Test void multilingualReasonSignals() {
        for(String cue:List.of("为什么","影响","依赖","导致","原因","because","IMPACT","chain","depends"))
            assertEquals("causalMultiHop",gate(cue+" CheckoutEdge").mode());
    }
    @Test void linkedEntitiesRouteWithoutLeakingQuery() {
        var g=gate("CheckoutEdge + Kafka");
        assertEquals("causalMultiHop",g.mode()); assertEquals(List.of("multipleEntities"),g.matchedSignals());
    }
    @Test void temporalSignalsAndMixedIntent() {
        for(String cue:List.of("目前","最新","现在","历史","之前","latest","current","migrated","changed"))
            assertEquals("temporalUpdate",gate(cue+" CheckoutEdge").mode());
        var mixed=gate("为什么现在迁移"); assertTrue(mixed.temporalBoost()>1 && mixed.causalBoost()>1);
    }
    @Test void strongerCausalPathEntersTopThree() {
        String q="why CheckoutEdge";
        // A repeated full entity is also a real 1-hop neighbour: boosting the chain does not always win.
        assertEquals(3,graph.rankAdaptive(q,chain).items().stream().map(r->r.item().id).toList().indexOf("c"));
        var lexicalNoise=new ArrayList<>(chain);
        lexicalNoise.set(3,item("d","audit","checkout edge"));
        var rows=graph.rankAdaptive(q,lexicalNoise).items();
        var fixed=graph.rank(q,lexicalNoise);
        assertEquals(3,fixed.stream().map(r->r.item().id).toList().indexOf("c"));
        var target=hit(rows.subList(0,3),"c");
        assertEquals(List.of("a","b","c"),target.evidencePath()); assertEquals(2,target.hopDepth());
    }
    @Test void exactLookupDampsDrift() {
        var fixed=graph.rank("CheckoutEdge",chain); var adaptive=graph.rankAdaptive("CheckoutEdge",chain).items();
        assertTrue(hit(adaptive,"c").score()<hit(fixed,"c").score());
        assertTrue(hit(adaptive,"a").anchorScore()>hit(fixed,"a").anchorScore());
    }
    @Test void temporalUsesFactClockNotRecordVersion() {
        var a=item("a","alpha","marker"); var b=item("b","bravo","marker"); a.version=25;
        b.factUpdatedAt="2026-03-01T00:00:00Z";
        assertEquals("b",graph.rankAdaptive("latest marker",List.of(a,b)).items().getFirst().item().id);
    }
    @Test void obsoleteCannotSeedBridgeReceiveOrAppearInLivePaths() {
        var old=item("o","slot.old","StaleKey RelayBridge Kafka");
        var live=item("n","slot.new","corrected"); live.updatedAt="2026-02-01T00:00:00Z";
        var items=List.of(old,live,item("a","start","RelayBridge"),item("b","end","Kafka"));
        for(String cue:List.of("","why ","latest ")) {
            var rows=graph.rankAdaptive(cue+"StaleKey",items).items();
            assertEquals(List.of("n"),rows.stream().filter(r->r.supersededBy()==null).map(r->r.item().id).toList());
            assertEquals(List.of("n"),hit(rows,"n").evidencePath());
            assertEquals(List.of("a"),graph.rankAdaptive(cue+"start",items).items().stream().map(r->r.item().id).toList());
        }
    }

    @TempDir Path root;
    private final ObjectMapper json=new ObjectMapper();
    private final AgentEventBus bus=new AgentEventBus();
    private final String project=uuid();
    private static String uuid(){return UUID.randomUUID().toString();}
    private MemoryService service;
    private Path file;
    private MemoryService.Item left,right;
    private static final String ROUTE="/ai/memory/resolve-conflict";
    private void fixture() throws Exception {
        service=new MemoryService(json,root.toString()); ReflectionTestUtils.setField(service,"eventBus",bus);
        var folder=Files.createDirectories(root.resolve("admin/projects").resolve(project));
        Files.writeString(folder.resolve("project.json"),"{}"); file=folder.resolve("memory.json");
        left=item(uuid(),"Delivery.mode.old","Delivery is enabled"); right=item(uuid(),"Delivery.mode.new","Delivery is disabled");
        left.sourceSessionId=uuid(); right.sourceTurnId=uuid(); right.version=3;
        var d=new MemoryService.Document(); d.ownerId="admin"; d.projectId=project; d.items.addAll(List.of(left,right));
        json.writeValue(file.toFile(),d);
    }
    private MemoryService.ResolveConflict decision(boolean reverse,MemoryService.Resolution resolution) {
        var w=reverse?right:left; var l=reverse?left:right;
        return new MemoryService.ResolveConflict(project,w.id,w.version,l.id,l.version,resolution,"private note");
    }
    private MemoryService.Document disk() throws Exception {return json.readValue(file.toFile(),MemoryService.Document.class);}
    private void submit(Object command,int expected) throws Exception {
        MockMvcBuilders.standaloneSetup(new MemoryController(service)).build().perform(post(ROUTE)
            .contentType("application/json").content(json.writeValueAsBytes(command))).andExpect(status().is(expected));
    }
    @Test void bothGraphAliasesGiveScopedEvidenceAndSearchGates() throws Exception {
        fixture(); try(var ignored=UserContext.open(UserContext.ADMIN)) {
            var mvc=MockMvcBuilders.standaloneSetup(new MemoryController(service)).build();
            for(String base:List.of("/ai/memory","/ai/projects/"+project+"/memory"))
                mvc.perform(get(base+"/graph").param("projectId",project)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.consolidations[0].leftEvidence.excerpt").isNotEmpty())
                    .andExpect(jsonPath("$.consolidations[0].rightEvidence.sourceType").value("USER_EXPLICIT"))
                    .andExpect(jsonPath("$.nodes[0].content").doesNotExist());
            assertEquals("temporalUpdate",((HmmemLiteGraph.QueryGateProfile)service.search(project,"latest Delivery").get("gateProfile")).mode());
        }
    }
    @Test void archivePreservesSourcesAndOriginalText() throws Exception {
        fixture(); try(var ignored=UserContext.open(UserContext.ADMIN)) {
            submit(decision(false,KEEP_WINNER_ARCHIVE_LOSER),200);
            var d=disk(); assertEquals(1,d.revision); var loser=d.items.getLast();
            assertEquals("ARCHIVED",loser.status); assertEquals(4,loser.version); assertEquals(left.id,loser.supersededBy);
            assertEquals(right.content,loser.content); assertEquals(right.sourceTurnId,loser.sourceTurnId);
            assertEquals(left.sourceSessionId,d.items.getFirst().sourceSessionId); assertEquals(1,service.graph(project).nodeCount());
            assertFalse(json.writeValueAsString(service.search(project,"Delivery")).contains(right.content));
        }
    }
    @Test void reverseIsExplicitAndReplayFails() throws Exception {
        fixture(); try(var ignored=UserContext.open(UserContext.ADMIN)) {
            var command=decision(true,KEEP_WINNER_ARCHIVE_LOSER); submit(command,200);
            assertEquals(right.id,disk().items.getFirst().supersededBy); submit(command,409); assertEquals(1,disk().revision);
        }
    }
    @Test void reviewSurvivesReloadAndIsVersionScoped() throws Exception {
        fixture(); try(var ignored=UserContext.open(UserContext.ADMIN)) {
            var command=decision(false,KEEP_BOTH_MARK_REVIEWED); submit(command,200);
            var reopened=new MemoryService(json,root.toString());
            assertEquals(2,reopened.graph(project).nodeCount()); assertEquals(0,reopened.graph(project).healthSummary().conflictCount());
            submit(command,409); var d=disk(); d.items.getFirst().version++; json.writeValue(file.toFile(),d);
            assertEquals(1,reopened.graph(project).healthSummary().conflictCount());
        }
    }
    private void stale(boolean winner) throws Exception {
        fixture(); try(var ignored=UserContext.open(UserContext.ADMIN)) {
            var before=Files.readAllBytes(file); if(winner)left.version++;else right.version++;
            submit(decision(false,KEEP_WINNER_ARCHIVE_LOSER),409);
            assertArrayEquals(before,Files.readAllBytes(file)); assertEquals(0,bus.stats().publishedCount());
        }
    }
    @Test void winnerDriftWritesNothing() throws Exception {stale(true);}
    @Test void loserDriftWritesNothing() throws Exception {stale(false);}
    @Test void otherAccountCannotResolve() throws Exception {
        fixture(); try(var ignored=UserContext.open(new UserContext.User("a".repeat(32),"user"))) {
            submit(decision(false,KEEP_WINNER_ARCHIVE_LOSER),404); assertEquals(0,disk().revision);
        }
    }
    @Test void outsideProjectAndForgedPairRejected() throws Exception {
        fixture(); try(var ignored=UserContext.open(UserContext.ADMIN)) {
            var other=uuid(); Files.writeString(Files.createDirectories(root.resolve("admin/projects").resolve(other)).resolve("project.json"),"{}");
            var outside=service.create(other,new MemoryService.Create(uuid(),"external","other","FACT",null,null));
            right=outside; submit(decision(false,KEEP_WINNER_ARCHIVE_LOSER),404);
            right=service.create(project,new MemoryService.Create(uuid(),"local","unrelated","FACT",null,null));
            submit(decision(false,KEEP_WINNER_ARCHIVE_LOSER),400); assertEquals(1,disk().revision);
        }
    }
    @Test void anonymousAndLocalFallbackDenied() throws Exception {
        fixture(); submit(decision(false,KEEP_WINNER_ARCHIVE_LOSER),401);
        for(String token:List.of("",uuid())) MockMvcBuilders.standaloneSetup(new MemoryController(service))
            .addFilters(new InternalApiTokenFilter(token)).build().perform(post(ROUTE).contentType("application/json").content("{}"))
            .andExpect(status().isUnauthorized());
    }
    @Test void ordinalActionAndFractionalVersionNeverAuthorizeArchival() throws Exception {
        fixture(); try(var ignored=UserContext.open(UserContext.ADMIN)) {
            com.fasterxml.jackson.databind.node.ObjectNode body=json.valueToTree(decision(false,KEEP_WINNER_ARCHIVE_LOSER));
            submit(body.put("resolution",0),400);
            submit(body.put("resolution","KEEP_WINNER_ARCHIVE_LOSER").put("winnerVersion",1.5),400);
            body.remove("winnerVersion"); submit(body,400);
            assertEquals(0,disk().revision); assertEquals(0,bus.stats().publishedCount());
        }
    }
    @Test void alreadyArchivedWithMatchingVersionCannotBeResolved() throws Exception {
        fixture(); try(var ignored=UserContext.open(UserContext.ADMIN)) {
            var d=disk(); d.items.getLast().status="ARCHIVED"; json.writeValue(file.toFile(),d);
            submit(decision(false,KEEP_WINNER_ARCHIVE_LOSER),409); assertEquals(0,disk().revision);
        }
    }
    @Test void authenticatedApiPathCanMarkBothReviewed() throws Exception {
        fixture(); String auth=uuid();
        MockMvcBuilders.standaloneSetup(new MemoryController(service)).addFilters(new InternalApiTokenFilter(auth)).build()
            .perform(post("/api"+ROUTE).contextPath("/api").header("X-Internal-Token",auth).header("X-User-Id","admin")
                .header("X-User-Role","admin").contentType("application/json")
                .content(json.writeValueAsBytes(decision(false,KEEP_BOTH_MARK_REVIEWED))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REVIEWED"));
        assertEquals(false,bus.recent("admin",1).getFirst().metrics().get("applied"));
    }
    @Test void eventContainsOnlyOwnerAndClosedMetrics() throws Exception {
        fixture(); try(var ignored=UserContext.open(UserContext.ADMIN)) {
            service.resolveConflict(decision(false,KEEP_WINNER_ARCHIVE_LOSER));
            var event=bus.recent("admin",1).getFirst(); assertEquals(AgentRuntimeEvent.EventType.MEMORY_CONFLICT_RESOLVED,event.eventType());
            assertEquals(Map.of("count",1L,"applied",true,"audited",true),event.metrics());
            for(String value:List.of(project,left.id,right.id,left.content,right.key,"private note")) assertFalse(event.toString().contains(value));
        }
    }
}
