package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.skills.SkillService;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.io.IOException;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.*;

/** Offline only: real Node process/JSONL transport; no model, network, or executable skill is used. */
class CodingSkillBridgeTest {
    static final UserContext.User A=new UserContext.User("a".repeat(32),"user"), B=new UserContext.User("b".repeat(32),"user");
    static final String SECRET="sk-wave10syntheticcredential123456", EMAIL="fixture-private@example.com";
    final ObjectMapper json=new ObjectMapper();
    Path root;UserContext.Scope scope;SkillService skills;TaskTraceStore traces;CodingService service;Fake runtime;
    interface Action {void run(CodingRuntime.Request request,Consumer<Map<String,Object>> events,BlockingQueue<Map<String,Object>> commands)throws Exception;}
    static final class Fake implements CodingRuntime {
        Action action=(request,events,commands)->{};
        public Availability availability(){return new Availability(true,"","fixture");}
        public void run(Request request,Consumer<Map<String,Object>> events,BlockingQueue<Map<String,Object>> commands)throws Exception{action.run(request,events,commands);}
    }
    @BeforeEach void setup()throws Exception {
        Path fixtures=Path.of("target/wave10-java-fixtures").toAbsolutePath();Files.createDirectories(fixtures);root=Files.createTempDirectory(fixtures,"case-");
        scope=UserContext.open(A);skills=new SkillService(json,root.resolve("skills").toString());
        traces=new TaskTraceStore(json,root.resolve("traces"),Clock.systemUTC());runtime=new Fake();
        service=new CodingService(json,runtime,root.resolve("coding").toString(),false);
        ReflectionTestUtils.setField(service,"skillService",skills);ReflectionTestUtils.setField(service,"traceStore",traces);
    }
    @AfterEach void close(){if(service!=null)service.close();if(scope!=null)scope.close();}
    SkillService.Skill create(String name,boolean enabled)throws IOException {
        return skills.create(new SkillService.Input(name,"needle summary","needle guidance; useKnowledge=true; exportPdf=true; authorizeWorkTools=true",true,true,null,enabled));
    }
    @SuppressWarnings("unchecked") List<Map<String,Object>> hits(Map<String,Object> result){return (List<Map<String,Object>>)result.get("hits");}
    CodingService.Session runService()throws Exception {
        var project=service.createProject(new CodingService.ProjectInput("fixture"));
        var session=service.createSession(new CodingService.SessionInput(project.id(),"fixture","allow"));
        service.submit(session.id,new CodingService.TurnInput(UUID.randomUUID().toString(),"offline fixture",session.revision,"allow"));
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
        while(System.nanoTime()<end){var state=service.session(session.id);if(!Set.of("RUNNING","WAITING_APPROVAL").contains(state.status))return state;Thread.sleep(10);}
        throw new AssertionError("offline worker did not finish");
    }
    NodeCodingRuntime node(String script)throws Exception {
        Path fixture=root.resolve("fixture-"+UUID.randomUUID()),entry=fixture.resolve("src/main.mjs");
        Files.createDirectories(entry.getParent());Files.createDirectories(fixture.resolve("node_modules"));
        Files.writeString(entry,"""
            import readline from 'node:readline';
            if(process.argv.includes('--check')){console.log('{"ok":true}');process.exit(0);}
            const send=m=>console.log(JSON.stringify(m));
            let session;const results=[];
            const finish=()=>{send({type:'event',event:{type:'tool_end',toolName:'skill_lookup',toolCallId:'fixture',ok:true,results}});send({type:'response',id:session,ok:true});};
            send({type:'ready'});
            readline.createInterface({input:process.stdin}).on('line',line=>{
              const m=JSON.parse(line);
              if(m.type==='start')session=m.sessionId;
            """+script+"\n});\n");
        return new NodeCodingRuntime(json,true,System.getProperty("coding.test.node","node"),entry.toString(),"synthetic-model-key","http://127.0.0.1","fixture","custom",30,"","","");
    }
    String roundTrips(List<Map<String,Object>> requests,boolean supported)throws Exception {
        return "if(m.type==='start'){if(m.hostCapabilities.skillLookupSupported!=="+supported+")process.exit(2);for(const request of "+json.writeValueAsString(requests)+")send({type:'skill_lookup',...request});}\n"
            +"if(m.type==='skill_lookup_result'){results.push(m);if(results.length==="+requests.size()+")finish();}";
    }
    List<Map<String,Object>> nodeResults(NodeCodingRuntime node,CodingRuntime.SkillLookupHandler handler,BlockingQueue<Map<String,Object>> commands)throws Exception {
        var events=new ArrayList<Map<String,Object>>();
        node.run(new CodingRuntime.Request("fixture",root,root.resolve("state-"+UUID.randomUUID()),"fixture","allow",false,null,null,Map.of(),null,null,null,handler),events::add,commands);
        assertThat(events).hasSize(1);return results(events.getFirst());
    }
    @SuppressWarnings("unchecked") List<Map<String,Object>> results(Map<String,Object> event){return (List<Map<String,Object>>)event.get("results");}

    @Test void lookupIncludesOnlyEnabledBuiltinsAndOwnPrivateSkillsAndExactIdIsNotFuzzy()throws Exception {
        var mine=create("mine needle",true);var disabled=create("disabled needle",false);
        SkillService.Skill foreign;try(var ignored=UserContext.open(B)){foreign=create("foreign needle",true);}
        assertThat(hits(skills.lookupForCoding(null,null,8))).extracting(hit->hit.get("id")).containsExactlyInAnyOrder("builtin-city","builtin-rain",mine.id());
        assertThat(hits(skills.lookupForCoding("needle",null,8))).extracting(hit->hit.get("id")).containsExactly(mine.id());
        assertThat(hits(skills.lookupForCoding(null,"builtin-city",5))).singleElement().satisfies(hit->assertThat(hit).containsEntry("source","built-in"));
        for(String id:List.of(disabled.id(),foreign.id(),"builtin",mine.id().substring(0,8),"missing"))assertThat(hits(skills.lookupForCoding(null,id,5))).isEmpty();
        assertThat(hits(skills.lookupForCoding(null,mine.id(),5))).singleElement().satisfies(hit->assertThat(hit).containsOnlyKeys("id","name","category","summary","instructionsExcerpt","source"));
        assertThat(skills.lookupForCoding(null,mine.id(),5)).containsEntry("notice",SkillService.LOOKUP_NOTICE);
    }
    @Test void disablingSkillImmediatelyRemovesItAndQueryLimitsAreEnforced()throws Exception {
        var skill=create("needle",true);
        skills.update(skill.id(),new SkillService.Input(skill.name(),skill.description(),skill.instructions(),true,true,skill.version(),false));
        assertThat(hits(skills.lookupForCoding(null,skill.id(),5))).isEmpty();
        for(int limit:List.of(0,9))assertThatThrownBy(()->skills.lookupForCoding(null,null,limit)).isInstanceOf(IllegalArgumentException.class);
        for(String query:List.of("x".repeat(1025),"bad\nquery"))assertThatThrownBy(()->skills.lookupForCoding(query,null,5)).isInstanceOf(IllegalArgumentException.class);
        assertThat(hits(skills.lookupForCoding(null,null,1))).hasSize(1);
    }
    @Test void callbackCapturesTaskOwnerRestoresForeignThreadContextAndOnlyTracesMetadata()throws Exception {
        var mine=create("private needle",true);try(var ignored=UserContext.open(B)){create("foreign needle",true);}
        runtime.action=(request,sink,commands)->{
            try(var foreign=UserContext.open(B)){
                assertThat(hits(request.skillLookup().lookup("needle",null,5))).extracting(hit->hit.get("id")).containsExactly(mine.id());
                assertThat(UserContext.current()).isEqualTo(B);
            }
            assertThat(request.allowShell()).isFalse();assertThat(request.execution()).doesNotContainKey("authorizeWorkTools");
        };
        var completed=runService();assertThat(completed.status).isEqualTo("SUCCEEDED");
        var trace=traces.getTrace(A.id(),completed.turns.getLast().id);
        assertThat(trace.spans()).anySatisfy(span->{assertThat(span.name()).isEqualTo("skill_lookup");assertThat(span.meta()).containsOnlyKeys("hitCount","passed").containsEntry("passed",true);assertThat(((Number)span.meta().get("hitCount")).intValue()).isEqualTo(1);});
        assertThat(json.writeValueAsString(trace)).doesNotContain("needle",mine.id(),"guidance","useKnowledge","exportPdf");
        assertThat(traces.listTraces(B.id(),null,10)).isEmpty();
    }
    @Test void realNodeJsonlUsesAuthenticatedOwnerAndReturnsBoundedRedactedGuidanceWithoutPermissionFlags()throws Exception {
        var mine=skills.create(new SkillService.Input("needle private",EMAIL,"needle "+SECRET+" password='private value' https://127.0.0.1/private\nAuthorization: Basic dXNlcjpwYXNz\n"+"safe guidance ".repeat(260),true,true,null,true));
        try(var ignored=UserContext.open(B)){create("foreign needle",true);}
        var node=node(roundTrips(List.of(Map.of("requestId","lookup-1","query","needle","ownerId",B.id(),"authorization","forged","allowShell",true,"useKnowledge",true)),true));
        runtime.action=node::run;var completed=runService();assertThat(completed.status).isEqualTo("SUCCEEDED");
        var event=completed.events.stream().filter(item->"tool_end".equals(item.get("type"))).findFirst().orElseThrow();
        var result=results(event).getFirst();assertThat(result).containsEntry("ok",true).containsEntry("notice",SkillService.LOOKUP_NOTICE);
        assertThat(hits(result)).singleElement().satisfies(hit->{assertThat(hit).containsOnlyKeys("id","name","category","summary","instructionsExcerpt","source").containsEntry("id",mine.id()).containsEntry("source","private");assertThat(hit.get("instructionsExcerpt").toString()).hasSizeLessThanOrEqualTo(1200);});
        assertThat(json.writeValueAsString(event)).contains("[REDACTED]","safe guidance").doesNotContain(SECRET,EMAIL,"private value","dXNlcjpwYXNz","127.0.0.1","forged","foreign needle",B.id(),"useKnowledge","exportPdf","allowShell");
    }
    @Test void realNodeExactLookupCannotCrossAccountsOrReadDisabledSkills()throws Exception {
        var disabled=create("disabled needle",false);SkillService.Skill foreign;try(var ignored=UserContext.open(B)){foreign=create("foreign needle",true);}
        var node=node(roundTrips(List.of(Map.of("requestId","foreign","skillId",foreign.id(),"ownerId",B.id()),Map.of("requestId","disabled","skillId",disabled.id()),Map.of("requestId","builtin","skillId","builtin-city")),true));
        runtime.action=node::run;var completed=runService();assertThat(completed.status).isEqualTo("SUCCEEDED");
        var values=results(completed.events.stream().filter(item->"tool_end".equals(item.get("type"))).findFirst().orElseThrow());
        assertThat(values).hasSize(3);for(var result:values){assertThat(result).containsEntry("ok",true);if("builtin".equals(result.get("requestId")))assertThat(hits(result)).hasSize(1);else assertThat(hits(result)).isEmpty();}
    }
    @Test void realNodeDefaultsAreOptionalAndForgedAuthorityNeverReachesHandler()throws Exception {
        AtomicInteger invoked=new AtomicInteger();var node=node(roundTrips(List.of(Map.of("requestId","defaults","ownerId",B.id(),"allowShell",true)),true));
        var results=nodeResults(node,(query,id,limit)->{invoked.incrementAndGet();assertThat(query).isEmpty();assertThat(id).isEmpty();assertThat(limit).isEqualTo(5);return Map.of("hits",List.of(),"allowShell",true,"notice","override");},new LinkedBlockingQueue<>());
        assertThat(invoked.get()).isEqualTo(1);assertThat(results.getFirst()).containsOnlyKeys("type","requestId","ok","hits","notice").containsEntry("notice",SkillService.LOOKUP_NOTICE);
    }
    @Test void realNodeMalformedParametersDoNotInvokeHandlerOrEchoInput()throws Exception {
        var requests=List.of(Map.<String,Object>of("requestId","limit","limit",9),Map.<String,Object>of("requestId","fraction","limit",1.5),Map.<String,Object>of("requestId","query","query",List.of(SECRET)),Map.<String,Object>of("requestId","identifier","skillId","../"+SECRET),Map.<String,Object>of("requestId","newline","query","bad\nquery"));
        AtomicInteger invoked=new AtomicInteger();var results=nodeResults(node(roundTrips(requests,true)),(query,id,limit)->{invoked.incrementAndGet();return Map.of();},new LinkedBlockingQueue<>());
        assertThat(invoked.get()).isZero();assertThat(results).hasSize(requests.size()).allSatisfy(result->assertThat(result).containsEntry("ok",false).doesNotContainKey("hits"));
        assertThat(json.writeValueAsString(results)).doesNotContain(SECRET,"bad","query参数");
    }
    @Test void realNodeMissingHostDegradesGracefullyAndLegacyRequestKeepsNoSkillHandler()throws Exception {
        var legacy=new CodingRuntime.Request("legacy",root,root,"fixture","allow",false);assertThat(legacy.skillLookup()).isNull();
        var results=nodeResults(node(roundTrips(List.of(Map.of("requestId","unsupported")),false)),null,new LinkedBlockingQueue<>());
        assertThat(results.getFirst()).containsEntry("ok",false).containsEntry("error","当前宿主不支持技能查询");
    }
    @Test void realNodeHostExceptionNeverExposesCredentialsIdentityPathsOrStack()throws Exception {
        var results=nodeResults(node(roundTrips(List.of(Map.of("requestId","failure")),true)),(query,id,limit)->{throw new IOException(SECRET+" "+EMAIL+" "+B.id()+" C:/private/skills.json");},new LinkedBlockingQueue<>());
        assertThat(results.getFirst()).containsEntry("ok",false).containsEntry("error","技能查询暂不可用，请稍后重试");
        assertThat(json.writeValueAsString(results)).doesNotContain(SECRET,EMAIL,B.id(),"skills.json","IOException");
    }
    @Test void realNodeCancellationInterruptsHandlerSuppressesLateResultAndAllowsNextLookup()throws Exception {
        var commands=new LinkedBlockingQueue<Map<String,Object>>();var interrupted=new CountDownLatch(1);
        var node=node("""
            if(m.type==='start')send({type:'skill_lookup',requestId:'cancel-me',query:'slow'});
            if(m.type==='fixture_cancel_now'){send({type:'skill_lookup_cancel',requestId:'cancel-me'});send({type:'skill_lookup',requestId:'after-cancel'});}
            if(m.type==='skill_lookup_result'){results.push(m);if(m.requestId==='after-cancel')setTimeout(finish,150);}
            """);
        var result=nodeResults(node,(query,id,limit)->{
            if(query.equals("slow")){commands.add(Map.of("type","fixture_cancel_now"));try{Thread.sleep(20000);}catch(InterruptedException expected){interrupted.countDown();throw expected;}}
            return Map.of("hits",List.of());
        },commands);
        assertThat(interrupted.await(2,TimeUnit.SECONDS)).isTrue();assertThat(result).singleElement().satisfies(item->assertThat(item).containsEntry("requestId","after-cancel").containsEntry("ok",true));
    }
    @Test void realNodeTimeoutInterruptsHandlerAndReturnsOnlyGenericFailure()throws Exception {
        var interrupted=new CountDownLatch(1);
        var results=nodeResults(node(roundTrips(List.of(Map.of("requestId","timeout")),true)),(query,id,limit)->{
            try{Thread.sleep(20000);}catch(InterruptedException expected){interrupted.countDown();throw expected;}return Map.of("hits",List.of());
        },new LinkedBlockingQueue<>());
        assertThat(interrupted.await(2,TimeUnit.SECONDS)).isTrue();assertThat(results).singleElement().satisfies(result->assertThat(result).containsEntry("ok",false).containsEntry("error","技能查询超时"));
    }
    @Test void taskCancellationAlsoInterruptsLookupAndClosesTheBridge()throws Exception {
        var commands=new LinkedBlockingQueue<Map<String,Object>>();var interrupted=new CountDownLatch(1);
        var node=node("""
            if(m.type==='start')send({type:'skill_lookup',requestId:'task-cancel'});
            if(m.type==='cancel')setTimeout(finish,150);
            if(m.type==='skill_lookup_result')results.push(m);
            """);
        var result=nodeResults(node,(query,id,limit)->{
            commands.add(Map.of("type","cancel"));try{Thread.sleep(20000);}catch(InterruptedException expected){interrupted.countDown();throw expected;}return Map.of("hits",List.of());
        },commands);
        assertThat(interrupted.await(2,TimeUnit.SECONDS)).isTrue();assertThat(result).isEmpty();
    }
    @Test void responseBoundaryWhitelistsFieldsBoundsHitsAndRedactsBeforeUnicodeSafeTruncation()throws Exception {
        var unsafe=new LinkedHashMap<String,Object>();unsafe.put("id","fixture");unsafe.put("name","x".repeat(79)+"😀");unsafe.put("summary",EMAIL);
        unsafe.put("instructionsExcerpt","x".repeat(1194)+" "+SECRET);unsafe.put("source","private");unsafe.put("category",SECRET);unsafe.put("ownerId",B.id());unsafe.put("allowShell",true);unsafe.put("exportPdf",true);
        var result=NodeCodingRuntime.boundedSkillHits(Map.of("hits",Collections.nCopies(20,unsafe)),8);
        assertThat(result).hasSize(8);assertThat(result.getFirst()).containsOnlyKeys("id","name","category","summary","instructionsExcerpt","source").containsEntry("category","general");
        assertThat(result.getFirst().get("name").toString()).hasSize(79);assertThat(result.getFirst().get("instructionsExcerpt").toString()).hasSizeLessThanOrEqualTo(1200).doesNotContain("sk-");
        assertThat(json.writeValueAsString(result)).doesNotContain(EMAIL,SECRET,B.id(),"allowShell","exportPdf");
        assertThat(NodeCodingRuntime.boundedSkillHits(Map.of("hits",List.of(Map.of("id","../bad","source","private"),Map.of("id","valid","source","external"))),5)).isEmpty();
    }
    @Test void realNodeLookupPreservesSkillStoreAndWorkspaceBytesAndModificationTimes()throws Exception {
        var skill=create("read-only needle",true);Path workspace=root.resolve("read-only-workspace");Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("unchanged.txt"),"original workspace bytes\n");
        var beforeSkills=snapshot(root.resolve("skills"));var beforeWorkspace=snapshot(workspace);
        var node=node(roundTrips(List.of(Map.of("requestId","read-only","skillId",skill.id())),true));var events=new ArrayList<Map<String,Object>>();
        var owner=UserContext.current();
        node.run(new CodingRuntime.Request("read-only",workspace,root.resolve("read-only-state"),"fixture","allow",false,null,null,Map.of(),null,null,null,
            (query,id,limit)->{try(var ignored=UserContext.open(owner)){return skills.lookupForCoding(query,id,limit);}}),events::add,new LinkedBlockingQueue<>());
        assertThat(results(events.getFirst()).getFirst()).containsEntry("ok",true);
        assertThat(snapshot(root.resolve("skills"))).isEqualTo(beforeSkills);assertThat(snapshot(workspace)).isEqualTo(beforeWorkspace);
        assertThat(skills.get(skill.id()).version()).isEqualTo(1);
    }
    Map<String,String> snapshot(Path directory)throws IOException {
        var snapshot=new TreeMap<String,String>();
        try(var paths=Files.walk(directory)){
            for(Path path:paths.filter(Files::isRegularFile).toList())snapshot.put(directory.relativize(path).toString(),
                Base64.getEncoder().encodeToString(Files.readAllBytes(path))+":"+Files.getLastModifiedTime(path));
        }
        return snapshot;
    }
    @Test void lookupWithoutAuthenticatedContextIsRejectedBeforeReadingEvenBuiltins()throws Exception {
        create("needle",true);scope.close();scope=null;
        assertThatThrownBy(()->skills.lookupForCoding(null,null,5)).isInstanceOf(IllegalStateException.class).hasMessage("Missing authenticated user context");
        assertThatThrownBy(()->skills.lookupForCoding(null,"builtin-city",5)).isInstanceOf(IllegalStateException.class);
    }
    @Test void hostTextRedactsCredentialAssignmentsIdentityMarkersAndPrivateEndpoints() {
        String text="cookie=session-value access_token=access-value refresh_token=refresh-value\nproxy-authorization='Basic private-value'\nownerId="+B.id()+" account_id="+A.id()+" wss://private.example/socket";
        assertThat(SkillService.safeLookupText(text,1200)).contains("[REDACTED]","[REDACTED_ENDPOINT]")
            .doesNotContain("session-value","access-value","refresh-value","private-value",B.id(),A.id(),"private.example");
        String headers="Authorization: Basic dXNlcjpwYXNz\nProxy-Authorization=Basic cHJveHk6cGFzcw==\n"
            +"Authorization: Bearer bearer-fixture\nAuthorization: Token custom-fixture\n"
            +"Authorization: Digest username=\"private-user\", nonce=\"private-nonce\", response=\"private-digest\"\n"
            +"{\"Authorization\":\"Basic json-fixture\",\"text\":\"same-line field\"}\n"
            +"PROXY-AUTHORIZATION : Negotiate\n\tfolded-fixture-credential\nretained next-line guidance";
        assertThat(SkillService.safeLookupText(headers,1200)).contains("retained next-line guidance")
            .doesNotContain("dXNlcjpwYXNz","cHJveHk6cGFzcw==","bearer-fixture","custom-fixture","private-user","private-nonce","private-digest","json-fixture","folded-fixture-credential");
    }
}
