package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.controller.CodingController;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.rag.HybridRetrievalEngine;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CodingVerifierAndRagToolTest {
    @TempDir Path root;
    final ObjectMapper json=new ObjectMapper();
    final UserContext.User owner=new UserContext.User("a".repeat(32),"user"),stranger=new UserContext.User("b".repeat(32),"user");
    CodingService service;UserContext.Scope scope;Fake runtime;MockMvc mvc;HybridRetrievalEngine index;TaskTraceStore traces;
    interface Action {void run(CodingRuntime.Request request,Consumer<Map<String,Object>> sink)throws Exception;}
    static class Fake implements CodingRuntime {
        volatile Request request;Action action=(r,e)->{};
        public Availability availability(){return new Availability(true,"","offline-fixture");}
        public void run(Request request,Consumer<Map<String,Object>> sink,BlockingQueue<Map<String,Object>> commands)throws Exception{this.request=request;action.run(request,sink);}
    }
    @BeforeEach void setup()throws Exception {
        scope=UserContext.open(owner);runtime=new Fake();service=new CodingService(json,runtime,root.resolve("coding").toString(),false);
        index=new HybridRetrievalEngine();traces=new TaskTraceStore(json,root.resolve("traces"),Clock.systemUTC());
        ReflectionTestUtils.setField(service,"retrievalEngine",index);ReflectionTestUtils.setField(service,"traceStore",traces);
        mvc=MockMvcBuilders.standaloneSetup(new CodingController(service)).build();
    }
    @AfterEach void close(){service.close();scope.close();}
    static String id(){return UUID.randomUUID().toString();}
    CodingService.Session fresh()throws Exception {var p=service.createProject(new CodingService.ProjectInput("fixture"));return service.createSession(new CodingService.SessionInput(p.id(),"fixture","allow"));}
    CodingService.Session done(String session)throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(System.nanoTime()<end){var state=service.session(session);if(!Set.of("RUNNING","WAITING_APPROVAL").contains(state.status))return state;Thread.sleep(10);}
        throw new AssertionError("fixture worker did not finish");
    }
    CodingService.Session run(CodingService.Session session)throws Exception {service.submit(session.id,new CodingService.TurnInput(id(),"update fixture",session.revision,"allow"));return done(session.id);}
    static String patch(){return "diff --git a/a.js b/a.js\n--- a/a.js\n+++ b/a.js\n@@ -1 +1 @@\n-const a = 1;\n+const a = 2;\n";}
    static Map<String,Object> passing(String id){return Map.of("id",id,"diff",patch(),"verification",Map.of("status","PASSED","testsRun",4,"failures",0,"errors",0),"receipts",List.of(Map.of("effect","COMMITTED")),"visualCheck",Map.of("passed",true,"issueCount",0));}

    @Test void emptyPatchFailsClosedAndScoresStayInRange() {
        var empty=PatchVerifierScore.evaluate(Map.of("diff","","verification",Map.of("status","PASSED","testsRun",100)));
        assertThat(empty.tier()).isEqualTo("REJECT");assertThat(empty.score()).isBetween(0,15);assertThat(empty.recommended()).isFalse();
        var good=PatchVerifierScore.evaluate(passing("a"));assertThat(good.score()).isBetween(0,100);assertThat(good.verifierVersion()).isEqualTo("exec-verifier-v1");
        assertThat(good.signals()).isNotEmpty();assertThat(good.features().values()).allSatisfy(n->assertThat(Double.isFinite(n.doubleValue())).isTrue());
    }
    @Test void failuresUnknownAndVisualProblemsAreExplicitlyPenalized() {
        int baseline=PatchVerifierScore.evaluate(passing("a")).score();
        for(var entry:List.of(Map.entry("verification",(Object)Map.of("status","FAILED","testsRun",4,"failures",1)),Map.entry("receipts",(Object)List.of(Map.of("effect","UNKNOWN"))),Map.entry("visualCheck",(Object)Map.of("passed",false,"issueCount",1)))) {
            var input=new HashMap<>(passing("a"));input.put(entry.getKey(),entry.getValue());var result=PatchVerifierScore.evaluate(input);
            assertThat(result.score()).isLessThan(baseline-15);assertThat(result.warnings()).isNotEmpty();assertThat(result.recommended()).isFalse();
        }
    }
    @Test void consensusIsPermutationInvariantAndIgnoresArmOrSelfReportedScore() {
        var first=new HashMap<>(passing("a"));first.put("arm","best");first.put("score",100);
        var second=new HashMap<>(passing("b"));second.put("arm","worst");second.put("score",0);
        var ranked=PatchVerifierScore.rankCandidates(List.of(first,second));
        assertThat(ranked).isEqualTo(PatchVerifierScore.rankCandidates(List.of(second,first)));
        assertThat(PatchVerifierScore.evaluate(first).score()).isEqualTo(PatchVerifierScore.evaluate(second).score());
        assertThat(ranked.getFirst()).containsKey("verifierScore");assertThat(first).doesNotContainKey("verifierScore");
    }
    @Test void staleVerificationCannotClaimAValidatedPatch() {
        var input=new HashMap<>(passing("a"));input.put("verification",Map.of("status","STALE","testsRun",100));
        assertThat(PatchVerifierScore.evaluate(input).score()).isLessThan(PatchVerifierScore.evaluate(passing("a")).score());
        input.put("snapshotUnavailable",true);assertThat(PatchVerifierScore.evaluate(input).tier()).isEqualTo("REJECT");
    }
    @Test void historyMissingNewFieldsDeserializesToNull()throws Exception {
        var turn=json.readValue("{\"id\":\"old\",\"status\":\"SUCCEEDED\",\"future\":true}",CodingService.Turn.class);
        assertThat(turn.verifierScore).isNull();assertThat(turn.candidateId).isNull();
    }
    @Test void completedTurnsPersistScoresAndIndependentImmutableCandidates()throws Exception {
        var session=fresh();runtime.action=(request,sink)->{Files.writeString(request.workspace().resolve("a.js"),"const a = 1;\n");sink.accept(Map.of("type","repair_verification","status","PASSED","testsRun",2,"failures",0,"errors",0));};
        var first=run(session);assertThat(first.turns.getLast().verifierScore).isNotNull();assertThat(first.turns.getLast().candidateId).isEqualTo(first.turns.getLast().id);
        runtime.action=(request,sink)->{Files.writeString(request.workspace().resolve("a.js"),"const a = 2;\n");sink.accept(Map.of("type","repair_verification","status","FAILED","testsRun",2,"failures",1,"errors",0));};
        var second=run(first);String saved=json.writeValueAsString(second);
        var comparison=service.compareCandidates(session.projectId,null);assertThat(comparison.candidates()).hasSize(2);
        assertThat(comparison.candidates().getFirst().turnId()).isEqualTo(first.turns.getLast().id);
        assertThat(json.writeValueAsString(service.session(session.id))).isEqualTo(saved);
        assertThat(service.file(session.projectId,"a.js").content()).isEqualTo("const a = 2;\n");
        assertThat(json.writeValueAsString(comparison)).doesNotContain("const a", "update fixture",owner.id());
        assertThat(traces.listTraces(owner.id(),null,20)).anySatisfy(trace->assertThat(trace.spans()).anySatisfy(span->assertThat(span.name()).isEqualTo("candidate_compare")));
    }
    @Test void compareHttpIsOwnerAndProjectScoped()throws Exception {
        var session=fresh();runtime.action=(r,e)->Files.writeString(r.workspace().resolve("a.js"),"a=1\n");var complete=run(session);String candidate=complete.turns.getLast().id;
        mvc.perform(post("/ai/coding/projects/{id}/candidates/compare",session.projectId).contentType("application/json").content("{\"candidateIds\":[\""+candidate+"\"]}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.candidates[0].candidateId").value(candidate));
        var another=fresh();mvc.perform(post("/ai/coding/projects/{id}/candidates/compare",another.projectId).contentType("application/json").content("{\"candidateIds\":[\""+candidate+"\"]}"))
            .andExpect(status().isNotFound());
        try(var ignored=UserContext.open(stranger)){mvc.perform(post("/ai/coding/projects/{id}/candidates/compare",session.projectId).contentType("application/json").content("{}"))
            .andExpect(status().isNotFound());}
    }
    @Test void legacySealedCandidatesCompareWithoutRewritingHistory()throws Exception {
        var session=fresh();var turn=new CodingService.Turn();turn.id=id();turn.status="SUCCEEDED";turn.workPurpose="PROPOSE_PATCH";session.turns.add(turn);
        Path record=root.resolve("coding").resolve(owner.id()).resolve("sessions").resolve(session.id+".json");json.writeValue(record.toFile(),session);
        Path sealed=root.resolve("coding").resolve(owner.id()).resolve("runtime").resolve(session.id).resolve("turns").resolve(turn.id).resolve("candidate-changes.json");Files.createDirectories(sealed.getParent());json.writeValue(sealed.toFile(),List.of(new CodingService.Change("legacy.js","a=1","a=2","modified")));
        byte[] original=Files.readAllBytes(record);assertThat(service.compareCandidates(session.projectId,null).candidates()).hasSize(1);
        assertThat(Files.readAllBytes(record)).isEqualTo(original);assertThat(service.session(session.id).turns.getFirst().verifierScore).isNull();
    }
    @Test void missingCandidateIdsAndInvalidInputsAreBounded()throws Exception {
        var session=fresh();assertThat(service.compareCandidates(session.projectId,null).candidates()).isEmpty();
        mvc.perform(post("/ai/coding/projects/{id}/candidates/compare",session.projectId).contentType("application/json").content("{\"candidateIds\":[\"../bad\"]}"))
            .andExpect(status().isBadRequest());
        String candidate=id();assertThatThrownBy(()->service.compareCandidates(session.projectId,new CodingService.CandidateCompareInput(List.of(candidate,candidate)))).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void actualRuntimeUnknownOutcomeIsAWriteWarningAndRequestsAreDeduplicated()throws Exception {
        var session=fresh();runtime.action=(request,sink)->{
            Files.writeString(request.workspace().resolve("a.js"),"const a = 1;\n");
            for(String phase:List.of("CREATED","DISPATCHED","RESPONSE_HEADERS","SETTLED"))sink.accept(Map.of("type","model_attempt","attemptId","attempt-1","phase",phase,"sent",!phase.equals("CREATED")));
            sink.accept(Map.of("type","usage","status","SUCCEEDED"));
            sink.accept(Map.of("type","tool_settlement","toolName","edit","toolCallId","edit-1","dispatched",true,"outcome","UNKNOWN_EFFECT","errorClass","UNKNOWN_EFFECT"));
        };
        var result=run(session).turns.getLast().verifierScore;
        assertThat(result.features().get("requestCount").intValue()).isEqualTo(1);
        assertThat(result.features().get("unknownReceipts").intValue()).isEqualTo(1);
        assertThat(result.warnings()).anySatisfy(w->assertThat(w).contains("UNKNOWN"));assertThat(result.recommended()).isFalse();
    }
    @Test void snapshotPersistenceFailureNeverAdvertisesAComparableCandidate()throws Exception {
        var session=fresh();runtime.action=(request,sink)->{
            Files.writeString(request.workspace().resolve("a.js"),"const a = 1;\n");
            String turn=Objects.toString(((Map<?,?>)request.execution().get("identity")).get("taskId"));
            Files.createDirectories(request.sessionDir().resolve("turns").resolve(turn).resolve("verifier-input.json"));
        };
        var turn=run(session).turns.getLast();assertThat(turn.verifierScore.tier()).isEqualTo("REJECT");assertThat(turn.candidateId).isNull();
        assertThat(service.compareCandidates(session.projectId,null).candidates()).isEmpty();
    }
    @Test void javaAndNodeScoresMatchForRealProductEvidence()throws Exception {
        Path script=root.resolve("parity.mjs"),result=root.resolve("parity.json"),inputs=root.resolve("inputs.json");
        Path module=Path.of("coding-agent/src/patch-verifier.mjs").toAbsolutePath();
        Files.writeString(script,"import {readFileSync,writeFileSync} from 'node:fs'; import {rankPatchCandidates} from "+json.writeValueAsString(module.toUri().toString())+";writeFileSync(process.argv[3],JSON.stringify(rankPatchCandidates(JSON.parse(readFileSync(process.argv[2],'utf8')))));\n");
        var failed=new HashMap<>(passing("b"));failed.put("verification",Map.of("status","FAILED","testsRun",3,"errors",1));
        var unknown=new HashMap<>(passing("c"));unknown.put("receipts",List.of(Map.of("effect","UNKNOWN")));
        List<Map<String,Object>> data=List.of(passing("a"),failed,unknown,Map.of("id","empty","diff",""));json.writeValue(inputs.toFile(),data);
        var process=new ProcessBuilder(System.getProperty("coding.test.node","node"),script.toString(),inputs.toString(),result.toString()).redirectErrorStream(true).redirectOutput(root.resolve("parity.log").toFile()).start();
        assertThat(process.waitFor(20,TimeUnit.SECONDS)).isTrue();assertThat(process.exitValue()).isZero();
        assertThat(json.readTree(result.toFile())).isEqualTo(json.readTree(json.writeValueAsBytes(PatchVerifierScore.rankCandidates(data))));
    }
    @Test void hostResponseDropsExtraFieldsAndBoundsMalformedOrHugeHits() {
        var input=new LinkedHashMap<String,Object>();input.put("hits",List.of(Map.of("citation","c","documentId","d","title","x".repeat(2000),"excerpt","x".repeat(5000),"ownerId",stranger.id(),"pageNo",-1,"score",Double.NaN,"modality","private")));
        var hit=NodeCodingRuntime.boundedKnowledgeHits(input,1).getFirst();
        assertThat(hit).doesNotContainKey("ownerId");assertThat(hit.get("title").toString()).hasSize(120);assertThat(hit.get("excerpt").toString()).hasSize(600);
        assertThat(hit.get("pageNo")).isNull();assertThat(hit).containsEntry("score",0d).containsEntry("modality","text");
        var unicode=NodeCodingRuntime.boundedKnowledgeHits(Map.of("hits",List.of(Map.of("title","x".repeat(119)+"😀","excerpt","x".repeat(599)+"😀"))),1).getFirst();
        assertThat(unicode.get("title").toString()).hasSize(119);assertThat(unicode.get("excerpt").toString()).hasSize(599);
    }
    @Test void partialAndRecoveryRequiredTurnsCannotBeRecommended() {
        var partial=new HashMap<>(passing("a"));partial.put("status","PARTIAL");assertThat(PatchVerifierScore.evaluate(partial).recommended()).isFalse();
        var recovery=new HashMap<>(passing("a"));recovery.put("recoveryRequired",true);assertThat(PatchVerifierScore.evaluate(recovery).recommended()).isFalse();
    }
    @Test void oppositeNewlinePatchesDoNotInventShaConsensus() {
        String add=CodingCandidateVerifier.diff(List.of(new CodingService.Change("a.js","a","a\n","modified")));
        String remove=CodingCandidateVerifier.diff(List.of(new CodingService.Change("a.js","a\n","a","modified")));
        String crlf=CodingCandidateVerifier.diff(List.of(new CodingService.Change("a.js","a\r\n","a\n","modified")));
        assertThat(add).isNotEqualTo(remove).isNotEqualTo(crlf);assertThat(remove).isNotEqualTo(crlf);
        assertThat(add).contains("\\ No newline at end of file");
        var score=PatchVerifierScore.evaluate(Map.of("id","a","diff",add),List.of(Map.of("id","b","diff",remove)));
        assertThat(score.features().get("identicalPatchVotes").intValue()).isEqualTo(1);
    }
    @Test void oldVisualPassIsNotReusedAfterAWriteOrForBeforeOnlyChecks() {
        var session=new CodingService.Session();var turn=new CodingService.Turn();turn.id=id();turn.status="SUCCEEDED";
        var before=new VisualSelfHealSummary.Check("before","index.html","static_dom_audit",true,List.of(),0,0,0);
        var after=new VisualSelfHealSummary.Check("after","index.html","static_dom_audit",true,List.of(),0,0,0);
        turn.visualSelfHeal=VisualSelfHealSummary.empty().add(before);
        var changes=List.of(new CodingService.Change("a.js","a=1","a=2","modified"));
        var input=CodingCandidateVerifier.input(session,turn,changes,false);
        assertThat(((Map<?,?>)input.get("visualCheck")).get("stale")).isEqualTo(true);
        turn.visualSelfHeal=turn.visualSelfHeal.add(after);session.events.add(Map.of("type","visual_check","turnId",turn.id,"phase","after"));
        assertThat(((Map<?,?>)CodingCandidateVerifier.input(session,turn,changes,false).get("visualCheck")).get("stale")).isEqualTo(false);
        session.events.add(Map.of("type","tool_end","turnId",turn.id,"toolName","edit","ok",true));
        var score=PatchVerifierScore.evaluate(CodingCandidateVerifier.input(session,turn,changes,false));
        assertThat(score.features().get("visualStale").intValue()).isEqualTo(1);assertThat(score.recommended()).isFalse();
    }
    void document(String id,String owner,String modality,String text) {
        var doc=new Document(id+"-chunk",text,Map.of("documentId",id,"filename",id+".md","owner",owner,"modality",modality,"pageNo",3,"offset",0));index.upsertDocument(id,List.of(doc));
    }
    @SuppressWarnings("unchecked") List<Map<String,Object>> hits(Map<String,Object> result){return (List<Map<String,Object>>)result.get("hits");}
    @Test void knowledgeSearchReturnsOnlyPublicAndCurrentAccountWithSafeMetadata()throws Exception {
        var session=fresh();document("mine",owner.id(),"table","needle "+"long ".repeat(1000));document("public","public","text","needle common");document("other",stranger.id(),"table","needle secret");
        var found=hits(service.knowledgeSearch(session.projectId,id(),"needle",5,"all"));assertThat(found).hasSize(2);
        assertThat(found).extracting(h->h.get("documentId")).containsExactlyInAnyOrder("mine","public");
        assertThat(found).allSatisfy(h->{assertThat(h).containsOnlyKeys("citation","documentId","title","modality","pageNo","score","excerpt");assertThat(h.get("excerpt").toString().length()).isLessThanOrEqualTo(1200);});
        assertThat(hits(service.knowledgeSearch(session.projectId,id(),"needle",5,"table"))).extracting(h->h.get("documentId")).containsExactly("mine");
        try(var ignored=UserContext.open(stranger)){assertThatThrownBy(()->service.knowledgeSearch(session.projectId,id(),"needle",5,"all")).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);}
    }
    @Test void knowledgeCallbackKeepsCapturedOwnerEvenOnAnotherThreadWithAnotherIdentity()throws Exception {
        var session=fresh();document("mine",owner.id(),"text","needle");document("other",stranger.id(),"text","needle");
        runtime.action=(request,sink)->{try(var ignored=UserContext.open(stranger)){assertThat(hits(request.knowledgeSearch().search("needle",5,"all"))).extracting(h->h.get("documentId")).containsExactly("mine");}};
        assertThat(run(session).status).isEqualTo("SUCCEEDED");
        var trace=traces.listTraces(owner.id(),null,10).getFirst();assertThat(trace.spans()).anySatisfy(span->assertThat(span.name()).isEqualTo("knowledge_search"));
        assertThat(json.writeValueAsString(trace)).doesNotContain("needle","mine.md","other.md");assertThat(traces.listTraces(stranger.id(),null,10)).isEmpty();
    }
    @Test void emptyOrUnavailableKnowledgeIndexGracefullyReturnsEmptyHits()throws Exception {
        var session=fresh();assertThat(hits(service.knowledgeSearch(session.projectId,id(),"needle",5,"all"))).isEmpty();
        ReflectionTestUtils.setField(service,"retrievalEngine",null);assertThat(hits(service.knowledgeSearch(session.projectId,id(),"needle",5,"all"))).isEmpty();
        for(String query:List.of(""," ","x".repeat(4001)))assertThatThrownBy(()->service.knowledgeSearch(session.projectId,id(),query,5,"all")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->service.knowledgeSearch(session.projectId,id(),"q",11,"all")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->service.knowledgeSearch(session.projectId,id(),"q",5,"private")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void realNodeJsonlKnowledgeRequestRoundTripsWithoutTrustingOwner()throws Exception {
        Path entry=root.resolve("host-fixture/src/main.mjs");Files.createDirectories(entry.getParent());Files.createDirectories(entry.getParent().getParent().resolve("node_modules"));
        Files.writeString(entry,"""
            import readline from 'node:readline';
            if(process.argv.includes('--check')){console.log('{"ok":true}');process.exit(0);}
            console.log('{"type":"ready"}'); let session;
            readline.createInterface({input:process.stdin}).on('line',line=>{
              const m=JSON.parse(line);
              if(m.type==='start') {session=m.sessionId; if(!m.hostCapabilities?.knowledgeSearch)process.exit(2);
                console.log(JSON.stringify({type:'knowledge_search',requestId:'query-1',query:'needle',ownerId:'attacker'}));}
              if(m.type==='knowledge_search_result') {console.log(JSON.stringify({type:'event',event:{type:'knowledge-fixture',...m}}));
                console.log(JSON.stringify({type:'response',id:session,ok:true}));}
            });
            """);
        var node=new NodeCodingRuntime(json,true,System.getProperty("coding.test.node","node"),entry.toString(),"fixture-key","http://127.0.0.1","fixture","custom",30,"","","");
        var events=new ArrayList<Map<String,Object>>();
        var request=new CodingRuntime.Request("fixture",root,root.resolve("host-state"),"fixture","allow",false,null,null,Map.of(),null,
            (query,topK,modality)->{assertThat(query).isEqualTo("needle");assertThat(topK).isEqualTo(5);assertThat(modality).isEqualTo("all");return Map.of("hits",List.of(Map.of("citation","mine")));});
        node.run(request,events::add,new LinkedBlockingQueue<>());assertThat(events).hasSize(1);assertThat(events.getFirst()).containsEntry("ok",true);
        assertThat(hits(events.getFirst())).extracting(h->h.get("citation")).containsExactly("mine");
    }
}
