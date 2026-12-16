package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.MemoryController;
import com.yangbin.yangbinaiagent.memory.HmmemLiteGraph;
import com.yangbin.yangbinaiagent.memory.MemoryService;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Local synthetic engineering controls, not a production recall or external model benchmark. */
class HmmemTwoHopAndConsolidationTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private static final String OLD = "2026-01-01T00:00:00Z", NEW = "2026-02-01T00:00:00Z";
    private static final String AUTH = "wave11-loopback-fixture";
    private static MemoryService.Item item(String id, String key, String body, String time) {
        var i = new MemoryService.Item(); i.id=id; i.key=key; i.content=body; i.kind="FACT";
        i.status="ACTIVE"; i.version=1; i.createdAt=time; i.updatedAt=time; return i;
    }
    private record Question(String name, String source, String relay, String terminal, String constraint) {}
    private static final List<Question> QUESTIONS = List.of(
            new Question("order-quorum", "checkoutflow", "eventbridge", "quorumlog", "requires a three voter quorum"),
            new Question("payment-idempotence", "paymentflow", "ledgerbridge", "settlementdb", "requires idempotent transaction identifiers"),
            new Question("invoice-retention", "invoiceflow", "auditbridge", "archivevault", "retains invoices for seven years"),
            new Question("shipping-locality", "shippingflow", "routebridge", "regionstore", "must remain in the Singapore region"),
            new Question("inventory-causality", "stockflow", "changebridge", "journalqueue", "preserves ordering within each partition"),
            new Question("login-expiry", "loginflow", "identitybridge", "sessioncache", "expires sessions after thirty minutes"),
            new Question("search-schema", "lookupflow", "indexbridge", "documentstore", "requires schema revision four"),
            new Question("billing-backup", "billingflow", "snapshotbridge", "backupvault", "requires daily encrypted snapshots"),
            new Question("订单法定人数", "dingdanflow", "xiaoxibridge", "kraftlog", "已经迁移至 KRaft，必须使用三节点仲裁"),
            new Question("退款隔离", "tuikuanflow", "shenpibridge", "refundstore", "退款记录必须使用串行化隔离"),
            new Question("通知重试", "tongzhiflow", "dingshibridge", "retryqueue", "失败重试最多三次且保留幂等标识"),
            new Question("附件区域", "fujianflow", "shangchuanbridge", "blobvault", "附件必须存放在项目指定区域"),
            new Question("日志留存", "rizhiflow", "caijibridge", "logvault", "审计日志留存九十天"),
            new Question("报告快照", "baogaoflow", "huizongbridge", "snapshotstore", "汇总只能读取同一事务快照"),
            new Question("目录排序", "muluflow", "muluqiaobridge", "catalogstore", "目录必须按稳定游标分页"),
            new Question("账本持久化", "zhangbenflow", "jizhangbridge", "durableledger", "写入确认之前必须落盘")
    );
    private List<MemoryService.Item> corpus(Question q, int n) {
        return List.of(
                item("source-"+n,q.source(),"`"+q.source()+"` depends on `"+q.relay()+"`",OLD),
                item("relay-"+n,"connection-note","`"+q.relay()+"` depends on `"+q.terminal()+"` because writes need consistency",OLD),
                item("answer-"+n,"terminal-rule","`"+q.terminal()+"` "+q.constraint(),OLD),
                item("noise-a-"+n,"garden","Flowers bloom during summer",OLD),
                item("noise-b-"+n,"catering","Lunch includes bread and fruit",OLD),
                item("noise-c-"+n,"travel","Trains depart on Fridays",OLD));
    }
    private static int rankOf(List<HmmemLiteGraph.RankedItem> ranked,String id) {
        for(int n=0;n<Math.min(3,ranked.size());n++) if(ranked.get(n).item().id.equals(id))return n+1;
        return 0;
    }
    @Test void pairedSixteenQuestionTwoHopAblationAndObsoleteControls() throws Exception {
        var graph=new HmmemLiteGraph(); var rows=new ArrayList<Map<String,Object>>();
        int hits1=0,hits2=0; double rr1=0,rr2=0;
        for(int n=0;n<QUESTIONS.size();n++) {
            var q=QUESTIONS.get(n);var items=corpus(q,n);String answer="answer-"+n;
            var one=graph.rankOneHop(q.source(),items);var two=graph.rank(q.source(),items);
            int r1=rankOf(one,answer),r2=rankOf(two,answer);
            if(r1>0){hits1++;rr1+=1d/r1;} if(r2>0){hits2++;rr2+=1d/r2;}
            var target=two.stream().filter(r->r.item().id.equals(answer)).findFirst().orElseThrow();
            assertEquals(0,target.anchorScore(),0);assertEquals(2,target.hopDepth());
            assertEquals("relay-"+n,target.viaNodeId());
            assertEquals(List.of("source-"+n,"relay-"+n,answer),target.evidencePath());
            assertEquals(3,new HashSet<>(target.evidencePath()).size());
            assertEquals(graph.rank(q.source(),items),two);
            rows.add(Map.of("question",q.name(),"query",q.source(),"answerId",answer,"oneHopRankAt3",r1,"twoHopRankAt3",r2,
                    "twoHopEvidence",target.evidencePath(),"corpus",items));
        }
        int obsoleteSafe=0;var oldRows=new ArrayList<Map<String,Object>>();
        for(int n=0;n<4;n++) {
            var old=item("old-"+n,"Store"+n+".mode.old","Store"+n+" legacy zookeeper obsolete protocol backup restore",OLD);
            var now=item("new-"+n,"Store"+n+".mode.current","Store"+n+" migrated to KRaft",NEW);
            var other=item("other-"+n,"unrelated","A quiet unrelated observation",OLD);
            var items=List.of(old,now,other);String query=old.content;
            var one=graph.rankOneHop(query,items);var two=graph.rank(query,items);
            assertEquals(now.id,one.getFirst().item().id);assertEquals(now.id,two.getFirst().item().id);obsoleteSafe++;
            oldRows.add(Map.of("query",query,"oneHopTopId",one.getFirst().item().id,"twoHopTopId",two.getFirst().item().id,"expected",now.id));
        }
        assertTrue(hits2>hits1);assertEquals(16,hits2);assertEquals(4,obsoleteSafe);
        double count=QUESTIONS.size();var report=new LinkedHashMap<String,Object>();
        report.put("benchmark","wave11-paired-synthetic-v1");report.put("scope","16 controlled multi-hop questions plus 4 obsolete-fact regression controls; no model calls; not production quality");
        report.put("questionCount",QUESTIONS.size());report.put("oneHop",Map.of("hitsAt3",hits1,"recallAt3",hits1/count,"mrrAt3",rr1/count));
        report.put("twoHop",Map.of("hitsAt3",hits2,"recallAt3",hits2/count,"mrrAt3",rr2/count));
        report.put("obsoleteControls",oldRows);report.put("obsoleteSafe",obsoleteSafe);report.put("questions",rows);
        Files.createDirectories(Path.of("target"));json.writerWithDefaultPrettyPrinter().writeValue(Path.of("target/wave11-hmmem-paired-ablation.json").toFile(),report);
        System.out.printf(Locale.ROOT,"WAVE11 1-Hop vs 2-Hop n=16 Recall@3 %.4f -> %.4f; MRR@3 %.4f -> %.4f; obsolete=%d/4%n",hits1/count,hits2/count,rr1/count,rr2/count,obsoleteSafe);
    }
    @Test void twoNodeCycleCannotAmplifyAnchorOrInventSecondHop() {
        var graph=new HmmemLiteGraph();var a=item("a","checkoutflow","checkoutflow depends on `relaybox`",OLD);
        var b=item("b","relay-note","`relaybox` requires durable writes",OLD);var items=List.of(a,b);
        var one=graph.rankOneHop("checkoutflow",items);var two=graph.rank("checkoutflow",items);
        assertEquals(one.stream().map(HmmemLiteGraph.RankedItem::score).toList(),two.stream().map(HmmemLiteGraph.RankedItem::score).toList());
        assertEquals(0,two.getFirst().hopDepth());assertTrue(two.stream().noneMatch(r->r.hopDepth()==2));
        assertTrue(graph.analyze(items).edges().stream().noneMatch(e->e.from().equals(e.to())));
    }
    @Test void obsoleteAnchorAndObsoleteRelayNeverPolluteUnrelatedCurrentFacts() {
        var graph=new HmmemLiteGraph();
        var old=item("old","Queue.mode.old","`obsoleteonly` depends on `abandonedbus`",OLD);
        var now=item("new","Queue.mode.current","Queue migrated to `modernquorum`",NEW);
        var side=item("side","other-policy","`abandonedbus` depends on `unrelatedvault`",OLD);
        var end=item("end","retention","`unrelatedvault` retains records",OLD);
        for(var ranked:List.of(graph.rank("obsoleteonly",List.of(old,now,side,end)),graph.rankOneHop("obsoleteonly",List.of(old,now,side,end)))) {
            assertEquals("new",ranked.getFirst().item().id);
            assertTrue(ranked.stream().noneMatch(r->Set.of("side","end").contains(r.item().id)));
        }
        var source=item("source","entryflow","entryflow depends on `abandonedbus`",OLD);
        assertTrue(graph.rank("entryflow",List.of(source,old,now,end)).stream().noneMatch(r->r.item().id.equals("end")));
    }
    @Test void thirdHopIsNeverReachedAndArchivedRelayIsExcluded() {
        var graph=new HmmemLiteGraph();var items=new ArrayList<>(corpus(QUESTIONS.getFirst(),0));
        items.set(2,item("answer-0","terminal-rule","`quorumlog` depends on `fourthvault`",OLD));
        items.add(item("third","last-rule","`fourthvault` requires fsync",OLD));
        assertTrue(graph.rank("checkoutflow",items).stream().noneMatch(r->r.item().id.equals("third")));
        items.get(1).status="ARCHIVED";
        assertTrue(graph.rank("checkoutflow",items).stream().noneMatch(r->r.item().id.equals("answer-0")));
    }
    @Test void detectsAllThreeCategoriesDeterministicallyAndDoesNotMutateInput() throws Exception {
        var graph=new HmmemLiteGraph();var inputs=new ArrayList<MemoryService.Item>();
        inputs.add(item("obsolete","Billing.database.old","Billing uses PostgreSQL",OLD));
        inputs.add(item("current","Billing.database.current","Billing migrated to CockroachDB",NEW));
        inputs.add(item("duplicate-a","Retention.policy","`archivevault` retains billing audit records seven years",OLD));
        inputs.add(item("duplicate-b","Retention.policy","`archivevault` retains billing audit records seven years",OLD));
        inputs.add(item("conflict-a","Delivery.mode.old","Delivery mode is enabled",OLD));
        inputs.add(item("conflict-b","Delivery.mode.new","Delivery mode is disabled",OLD));
        String before=json.writeValueAsString(inputs);var found=graph.detectConsolidations(inputs);
        assertEquals(Set.of("SUPERSEDED_OBSOLETE","DUPLICATE_REDUNDANT","CONFLICTING_ACTIVE"),new HashSet<>(found.stream().map(HmmemLiteGraph.Consolidation::reasonType).toList()));
        assertEquals(before,json.writeValueAsString(inputs));Collections.reverse(inputs);
        assertEquals(found,graph.detectConsolidations(inputs));assertEquals(found.size(),found.stream().map(HmmemLiteGraph.Consolidation::candidateId).distinct().count());
        assertTrue(found.stream().allMatch(c->c.candidateId()!=null&&!c.reason().isBlank()&&!c.entities().isEmpty()));
        assertEquals(6,graph.analyze(inputs).healthSummary().activeNodeCount());
        assertEquals(1,graph.analyze(inputs).healthSummary().obsoleteCount());
        assertEquals(1,graph.analyze(inputs).healthSummary().conflictCount());
        assertEquals(1,graph.analyze(inputs).healthSummary().redundantCount());
        assertEquals(graph.analyze(inputs).edgeCount(),graph.analyze(inputs).relationCounts().values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(Set.of("ENTITY","TEMPORAL","CAUSAL","SEMANTIC"),graph.analyze(inputs).relationCounts().keySet());
    }
    @Test void equalTimestampsNeverUseUnrelatedItemVersionsToChooseTruth() {
        var a=item("a","Release.mode.old","Release mode is enabled",OLD);a.version=8;
        var b=item("b","Release.mode.new","Release mode is disabled",OLD);b.version=1;
        var graph=new HmmemLiteGraph();var result=graph.detectConsolidations(List.of(a,b));
        assertTrue(result.stream().anyMatch(c->c.reasonType().equals("CONFLICTING_ACTIVE")));
        assertTrue(graph.analyze(List.of(a,b)).nodes().stream().allMatch(n->n.supersededBy()==null));
    }
    @Test void ordinaryDifferentPropertiesAndDifferentKindsAreNotDuplicateOrConflict() {
        var a=item("a","Checkout.database","Checkout uses PostgreSQL durable replica ledger database",OLD);
        var b=item("b","Checkout.rate-limit","Checkout uses PostgreSQL durable replica ledger limits",NEW);
        assertTrue(new HmmemLiteGraph().detectConsolidations(List.of(a,b)).isEmpty());
        b=item("b",a.key,a.content,OLD);b.kind="PREFERENCE";
        assertTrue(new HmmemLiteGraph().detectConsolidations(List.of(a,b)).isEmpty());
    }
    @Test void identicalContentWithNegatedSettingIsConflictNotRedundancy() {
        String prefix="`checkout` production stable durable transactional event processing mode ";
        var a=item("a","checkout.mode.old",prefix+"is enabled",OLD);
        var b=item("b","checkout.mode.new",prefix+"is disabled",OLD);
        var found=new HmmemLiteGraph().detectConsolidations(List.of(a,b));
        assertTrue(found.stream().anyMatch(c->c.reasonType().equals("CONFLICTING_ACTIVE")));
        assertTrue(found.stream().noneMatch(c->c.reasonType().equals("DUPLICATE_REDUNDANT")));
    }
    private String project(String owner) throws Exception {
        String p=UUID.randomUUID().toString();Path folder=root.resolve(owner).resolve("projects").resolve(p);
        Files.createDirectories(folder);Files.writeString(folder.resolve("project.json"),"{}");return p;
    }
    private MemoryService service(){return new MemoryService(json,root.toString());}
    private MemoryService.Item save(MemoryService s,String p,String key,String content) throws Exception {
        return s.create(p,new MemoryService.Create(UUID.randomUUID().toString(),key,content,"FACT",null,null));
    }
    private List<MemoryService.Item> pair(MemoryService s,String p) throws Exception {
        var old=save(s,p,"Billing.database.old","Billing uses PostgreSQL LEGACY_BODY_WAVE11");
        var now=save(s,p,"Billing.database.current","Billing migrated to CockroachDB CURRENT_BODY_WAVE11");
        // Fixed fixture times avoid relying on host clock resolution for a versioned correction.
        Path file=s.runtimeFile(p);var d=json.readValue(file.toFile(),MemoryService.Document.class);
        d.items.stream().filter(i->i.id.equals(old.id)).forEach(i->{i.createdAt=OLD;i.updatedAt=OLD;i.factUpdatedAt=OLD;});
        d.items.stream().filter(i->i.id.equals(now.id)).forEach(i->{i.createdAt=NEW;i.updatedAt=NEW;i.factUpdatedAt=NEW;});
        json.writeValue(file.toFile(),d);return List.of(old,now);
    }
    private Map<String,Object> command(List<MemoryService.Item> pair,int version) {
        return Map.of("keepId",pair.get(1).id,"archiveId",pair.get(0).id,"archiveVersion",version,"keepVersion",pair.get(1).version,"reasonType","SUPERSEDED_OBSOLETE");
    }
    private MockMvc mvc(MemoryService s,String token){return MockMvcBuilders.standaloneSetup(new MemoryController(s)).addFilters(new InternalApiTokenFilter(token)).build();}
    private JsonNode postOk(MockMvc mvc,String route,Map<String,Object> body) throws Exception {
        var result=mvc.perform(post(route).header("X-Internal-Token",AUTH).header("X-User-Id","admin").header("X-User-Role","admin")
                .contentType("application/json").content(json.writeValueAsBytes(body))).andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray());
    }
    @Test void bothHttpRoutesArchiveNonDestructivelyAndRejectReplayAs409() throws Exception {
        try(var scope=UserContext.open(UserContext.ADMIN)) {
            var s=service();var mvc=mvc(s,AUTH);
            for(String prefix:List.of("/ai/coding/projects/","/ai/projects/")) {
                String p=project("admin"),route=prefix+p+"/memory/consolidate";var pair=pair(s,p);Path file=s.runtimeFile(p);
                byte[] before=Files.readAllBytes(file);s.graph(p);assertArrayEquals(before,Files.readAllBytes(file));
                JsonNode result=postOk(mvc,route,command(pair,1));
                assertEquals("ARCHIVED",result.path("archiveItem").path("status").asText());
                assertEquals(pair.get(1).id,result.path("archiveItem").path("supersededBy").asText());
                assertEquals(2,result.path("archiveItem").path("version").asInt());
                assertTrue(Files.readString(file).contains("LEGACY_BODY_WAVE11"));assertEquals(1,s.graph(p).nodeCount());
                mvc.perform(post(route).header("X-Internal-Token",AUTH).header("X-User-Id","admin").header("X-User-Role","admin")
                        .contentType("application/json").content(json.writeValueAsBytes(command(pair,1)))).andExpect(status().isConflict());
                assertEquals(2,json.valueToTree(service().list(p)).path("items").size());
                assertFalse(json.writeValueAsString(service().search(p,"Billing")).contains("LEGACY_BODY_WAVE11"));
            }
        }
    }
    @Test void staleArchiveAndKeepVersionsBothReturn409WithoutWriting() throws Exception {
        try(var scope=UserContext.open(UserContext.ADMIN)) {
            var s=service();String p=project("admin");var pair=pair(s,p);var mvc=mvc(s,AUTH);String route="/ai/projects/"+p+"/memory/consolidate";
            for(Map<String,Object> body:List.of(command(pair,99),new HashMap<>(command(pair,1)))) {
                if((int)body.get("archiveVersion")==1)body.put("keepVersion",99);
                byte[] before=Files.readAllBytes(s.runtimeFile(p));
                mvc.perform(post(route).header("X-Internal-Token",AUTH).header("X-User-Id","admin").header("X-User-Role","admin")
                        .contentType("application/json").content(json.writeValueAsBytes(body))).andExpect(status().isConflict());
                assertArrayEquals(before,Files.readAllBytes(s.runtimeFile(p)));
            }
        }
    }
    @Test void anonymousAndCrossOwnerRequestsCannotConsolidateOnEitherRoute() throws Exception {
        try(var scope=UserContext.open(UserContext.ADMIN)) {
            var s=service();String p=project("admin");var pair=pair(s,p);byte[] before=Files.readAllBytes(s.runtimeFile(p));
            for(String prefix:List.of("/ai/coding/projects/","/ai/projects/")) {
                String route=prefix+p+"/memory/consolidate";
                mvc(s,AUTH).perform(post(route).contentType("application/json").content(json.writeValueAsBytes(command(pair,1)))).andExpect(status().isUnauthorized());
                mvc(s,"").perform(post(route).contentType("application/json").content(json.writeValueAsBytes(command(pair,1)))).andExpect(status().isUnauthorized());
                var response=mvc(s,AUTH).perform(post(route).header("X-Internal-Token",AUTH).header("X-User-Id","b".repeat(32)).header("X-User-Role","user")
                        .contentType("application/json").content(json.writeValueAsBytes(command(pair,1)))).andReturn().getResponse();
                assertTrue(Set.of(403,404).contains(response.getStatus()),"cross account: "+response.getStatus());
            }
            assertArrayEquals(before,Files.readAllBytes(s.runtimeFile(p)));
        }
    }
    @Test void crossProjectIdsAndConflictingOrForgedCandidatesAreRejected() throws Exception {
        try(var scope=UserContext.open(UserContext.ADMIN)) {
            var s=service();String p=project("admin"),other=project("admin");var pair=pair(s,p);var outside=save(s,other,"outside","Unrelated content");
            assertThrows(RuntimeException.class,()->s.consolidate(p,new MemoryService.Consolidate(outside.id,pair.get(0).id,1,"SUPERSEDED_OBSOLETE")));
            assertThrows(RuntimeException.class,()->s.consolidate(p,new MemoryService.Consolidate(pair.get(1).id,pair.get(0).id,1,"CONFLICTING_ACTIVE")));
            assertThrows(RuntimeException.class,()->s.consolidate(p,new MemoryService.Consolidate(pair.get(1).id,pair.get(0).id,1,"DUPLICATE_REDUNDANT")));
            assertThrows(RuntimeException.class,()->s.consolidate(p,new MemoryService.Consolidate(pair.get(0).id,pair.get(0).id,1,"SUPERSEDED_OBSOLETE")));
            assertEquals(2,s.graph(p).nodeCount());
        }
    }
    @Test void redundantCandidateCanBeArchivedButARealConflictCannotBeReclassified() throws Exception {
        try(var scope=UserContext.open(UserContext.ADMIN)) {
            var s=service();String p=project("admin");
            save(s,p,"retention-note-a","`archivevault` retains billing audit records seven years");
            save(s,p,"retention-note-b","`archivevault` retains billing audit records seven years");
            var candidate=s.graph(p).consolidations().getFirst();assertEquals("DUPLICATE_REDUNDANT",candidate.reasonType());
            var response=s.consolidate(p,new MemoryService.Consolidate(candidate.keepItemId(),candidate.archiveItemId(),candidate.archiveVersion(),candidate.reasonType()));
            assertEquals("ARCHIVED",response.get("status"));assertEquals(1,s.graph(p).nodeCount());
            assertThrows(IllegalStateException.class,()->s.consolidate(p,new MemoryService.Consolidate(candidate.keepItemId(),candidate.archiveItemId(),candidate.archiveVersion()+1,candidate.reasonType())));
            String conflictProject=project("admin");
            var a=save(s,conflictProject,"Delivery.mode.old","Delivery mode is enabled");
            var b=save(s,conflictProject,"Delivery.mode.new","Delivery mode is disabled");
            Path f=s.runtimeFile(conflictProject);var d=json.readValue(f.toFile(),MemoryService.Document.class);
            d.items.forEach(i->{i.createdAt=OLD;i.updatedAt=OLD;i.factUpdatedAt=OLD;});json.writeValue(f.toFile(),d);
            assertEquals("CONFLICTING_ACTIVE",s.graph(conflictProject).consolidations().getFirst().reasonType());
            byte[] before=Files.readAllBytes(f);
            for(String reason:List.of("CONFLICTING_ACTIVE","DUPLICATE_REDUNDANT","SUPERSEDED_OBSOLETE"))
                assertThrows(IllegalArgumentException.class,()->s.consolidate(conflictProject,new MemoryService.Consolidate(a.id,b.id,1,reason)));
            assertArrayEquals(before,Files.readAllBytes(f));
        }
    }
    @Test void unauthenticatedEncodedAndMatrixPathsAlsoRejectInsteadOfDevelopmentAdmin() throws Exception {
        var mvc=mvc(service(),"");String p=UUID.randomUUID().toString();
        for(String route:List.of("/ai/projects/"+p+"/memory;ignored/consolidate","/ai/coding/projects/"+p+"/memory/consolidate;ignored",
                "/ai/projects/"+p+"/memory/%63onsolidate","/ai/coding/projects/"+p+"/memory/%63onsolidate"))
            mvc.perform(post(java.net.URI.create(route)).contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
    }
    @Test void graphAndSearchResponsesExposeAdditiveDiagnosticsWithoutHistoryLeaks() throws Exception {
        try(var scope=UserContext.open(UserContext.ADMIN)) {
            var s=service();String p=project("admin");for(var i:corpus(QUESTIONS.getFirst(),0))save(s,p,i.key,i.content);
            var result=json.valueToTree(s.search(p,"checkoutflow"));
            var target=new ArrayList<JsonNode>();result.path("items").forEach(i->{if(i.path("hopDepth").asInt()==2)target.add(i);});
            assertEquals(1,target.size());assertEquals(3,target.getFirst().path("evidencePath").size());
            for(String prefix:List.of("/ai/coding/projects/","/ai/projects/"))
                mvc(s,AUTH).perform(get(prefix+p+"/memory/graph").header("X-Internal-Token",AUTH).header("X-User-Id","admin").header("X-User-Role","admin"))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.nodeCount").value(6)).andExpect(jsonPath("$.relationCounts.ENTITY").exists())
                        .andExpect(jsonPath("$.consolidations").isArray()).andExpect(jsonPath("$.healthSummary.activeNodeCount").value(6))
                        .andExpect(jsonPath("$.nodes[0].content").doesNotExist()).andExpect(jsonPath("$.nodes[0].retiredHashes").doesNotExist());
        }
    }
    @Test void consolidatedHistorySurvivesSeparateJvmReopening() throws Exception {
        String p;
        try(var scope=UserContext.open(UserContext.ADMIN)) {
            var s=service();p=project("admin");var pair=pair(s,p);s.consolidate(p,new MemoryService.Consolidate(pair.get(1).id,pair.get(0).id,1,"SUPERSEDED_OBSOLETE"));
        }
        Path log=root.resolve("reopened.log");String executable=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString();
        var child=new ProcessBuilder(executable,"-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),getClass().getName(),root.toString(),p)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();boolean done=child.waitFor(25,TimeUnit.SECONDS);if(!done)child.destroyForcibly();
        assertTrue(done);assertEquals(0,child.exitValue(),()->{try{return Files.readString(log);}catch(Exception e){return e.toString();}});
    }
    public static void main(String[] args) throws Exception {
        try(var scope=UserContext.open(UserContext.ADMIN)) {
            var json=new ObjectMapper();var service=new MemoryService(json,args[0]);var list=json.valueToTree(service.list(args[1]));
            int archived=0,active=0;for(var i:list.path("items")){if(i.path("status").asText().equals("ARCHIVED")){archived++;if(i.path("supersededBy").asText().isBlank()||!i.path("content").asText().contains("LEGACY_BODY_WAVE11"))throw new AssertionError("lost history");}else active++;}
            if(archived!=1||active!=1||service.graph(args[1]).nodeCount()!=1||json.writeValueAsString(service.search(args[1],"Billing")).contains("LEGACY_BODY_WAVE11"))throw new AssertionError("invalid recovery");
        }
    }
}
