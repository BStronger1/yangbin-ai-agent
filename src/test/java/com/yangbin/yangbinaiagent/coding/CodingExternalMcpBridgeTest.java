package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.mcp.ExternalMcpRegistry;
import com.yangbin.yangbinaiagent.models.ModelProfileService;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.*;

/** Offline only: real Node JSONL + real loopback HTTP JSON-RPC; no provider/model API is called. */
class CodingExternalMcpBridgeTest {
    static final UserContext.User A=new UserContext.User("a".repeat(32),"user"), B=new UserContext.User("b".repeat(32),"user");
    static final String TOKEN="synthetic-wave9-bearer-7d9c", HEADER="synthetic-wave9-header-9a2f";
    final ObjectMapper json=new ObjectMapper();
    Path root;UserContext.Scope scope;ModelProfileService vault;TaskTraceStore traces;ExternalMcpRegistry registry;
    CodingService service;Fake runtime;HttpServer http;ExecutorService httpExecutor;
    final AtomicInteger calls=new AtomicInteger(),requests=new AtomicInteger();
    final List<String> auth=new CopyOnWriteArrayList<>(),headers=new CopyOnWriteArrayList<>();
    final List<JsonNode> receivedArguments=new CopyOnWriteArrayList<>();
    final AtomicInteger modelCalls=new AtomicInteger();volatile String modelServerId;
    final CountDownLatch remoteEntered=new CountDownLatch(1),remoteRelease=new CountDownLatch(1);
    interface Action{void run(CodingRuntime.Request request,Consumer<Map<String,Object>> sink,BlockingQueue<Map<String,Object>> commands)throws Exception;}
    static final class Fake implements CodingRuntime {
        Action action=(request,sink,commands)->{};
        public Availability availability(){return new Availability(true,"","fixture");}
        public void run(Request request,Consumer<Map<String,Object>> sink,BlockingQueue<Map<String,Object>> commands)throws Exception{action.run(request,sink,commands);}
    }
    @BeforeEach void setup()throws Exception {
        Path target=Path.of("target/wave9-java-fixtures").toAbsolutePath();Files.createDirectories(target);root=Files.createTempDirectory(target,"case-");
        scope=UserContext.open(A);vault=new ModelProfileService(json,root.resolve("vault").toString(),Base64.getEncoder().encodeToString(new byte[32]));
        traces=new TaskTraceStore(json,root.resolve("traces"),Clock.systemUTC());registry=registry(true,2000);
        runtime=new Fake();service=new CodingService(json,runtime,root.resolve("coding").toString(),false);
        ReflectionTestUtils.setField(service,"externalMcpRegistry",registry);ReflectionTestUtils.setField(service,"traceStore",traces);
        http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);httpExecutor=Executors.newVirtualThreadPerTaskExecutor();http.setExecutor(httpExecutor);http.createContext("/",this::handle);http.start();
    }
    @AfterEach void close(){remoteRelease.countDown();if(service!=null)service.close();if(http!=null)http.stop(0);if(httpExecutor!=null)httpExecutor.shutdownNow();if(scope!=null)scope.close();}
    ExternalMcpRegistry registry(boolean loopback,long timeout)throws IOException{return new ExternalMcpRegistry(json,vault,traces,root.resolve("servers").toString(),loopback,timeout,65536);}
    String url(String path){return "http://127.0.0.1:"+http.getAddress().getPort()+path;}
    ExternalMcpRegistry.Server create(boolean allowed)throws Exception {
        var saved=registry.save(new ExternalMcpRegistry.Input(null,"回环测试服务器",url("/mcp"),TOKEN,Map.of("X-Api-Key",HEADER),true,List.of(),false));
        var discovered=registry.discover(saved.id());
        return registry.save(new ExternalMcpRegistry.Input(saved.id(),saved.name(),saved.endpointUrl(),null,null,true,allowed?List.of("echo"):List.of(),false));
    }
    String id(){return UUID.randomUUID().toString();}
    Map<String,Object> input(){return Map.of("text","private argument must not enter trace");}
    ExternalMcpRegistry.CallInput callInput(){return new ExternalMcpRegistry.CallInput("echo",json.valueToTree(input()));}
    void handle(HttpExchange exchange)throws IOException {
        try{
            requests.incrementAndGet();String path=exchange.getRequestURI().getPath();
            if(path.startsWith("/model")){modelResponse(exchange);return;}
            if(path.equals("/redirect")){exchange.getResponseHeaders().set("Location","http://169.254.169.254/latest/meta-data");exchange.sendResponseHeaders(307,-1);return;}
            JsonNode request=json.readTree(exchange.getRequestBody());
            if(!"2.0".equals(request.path("jsonrpc").asText())){exchange.sendResponseHeaders(400,-1);return;}
            auth.add(exchange.getRequestHeaders().getFirst("Authorization"));headers.add(exchange.getRequestHeaders().getFirst("X-Api-Key"));
            String method=request.path("method").asText();Object result;
            if(method.equals("initialize"))result=Map.of("protocolVersion","2025-03-26","capabilities",Map.of("tools",Map.of()));
            else if(method.equals("notifications/initialized")){exchange.sendResponseHeaders(202,-1);return;}
            else if(method.equals("tools/list"))result=Map.of("tools",List.of(Map.of("name","echo","inputSchema",Map.of("type","object","properties",Map.of("text",Map.of("type","string"),"nested",Map.of("type","object","properties",Map.of("text",Map.of("type","string")))))),Map.of("name","denied","inputSchema",Map.of("type","object"))));
            else if(method.equals("tools/call")){
                calls.incrementAndGet();receivedArguments.add(request.path("params").path("arguments"));
                if(path.equals("/slow")){try{Thread.sleep(500);}catch(InterruptedException ignored){Thread.currentThread().interrupt();}}
                if(path.equals("/hold")){remoteEntered.countDown();try{remoteRelease.await(15,TimeUnit.SECONDS);}catch(InterruptedException ignored){Thread.currentThread().interrupt();}}
                result=Map.of("content",List.of(Map.of("type","text","text","safe response "+TOKEN+" "+HEADER+" "+url("/mcp")+" "+"x".repeat(15000))),
                    "structuredContent",Map.of("authorization",TOKEN,"headers",Map.of("X-Api-Key",HEADER)),"isError",false);
            }else {exchange.sendResponseHeaders(400,-1);return;}
            byte[] body=json.writeValueAsBytes(Map.of("jsonrpc","2.0","id",request.path("id").asText(),"result",result));
            exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);
        }finally{exchange.close();}
    }
    void modelResponse(HttpExchange exchange)throws IOException {
        JsonNode request=json.readTree(exchange.getRequestBody());boolean first=modelCalls.incrementAndGet()==1;
        assertThat(request.path("tools").toString()).contains("external_mcp_call");
        Object delta=first?Map.of("role","assistant","tool_calls",List.of(Map.of("index",0,"id","external-call","type","function","function",Map.of("name","external_mcp_call","arguments",json.writeValueAsString(Map.of("serverId",modelServerId,"toolName","echo","arguments",Map.of("text","safe","ownerId",B.id(),"authorization","forged"))))))):Map.of("role","assistant","content","已按审批结果完成本地测试。");
        Object firstChunk=Map.of("id","offline","object","chat.completion.chunk","created",1,"model","fixture","choices",List.of(Map.of("index",0,"delta",delta)));
        Object lastChunk=Map.of("id","offline","object","chat.completion.chunk","created",1,"model","fixture","choices",List.of(Map.of("index",0,"delta",Map.of(),"finish_reason",first?"tool_calls":"stop")));
        byte[] body=("data: "+json.writeValueAsString(firstChunk)+"\n\ndata: "+json.writeValueAsString(lastChunk)+"\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);
    }
    CodingService.Session fresh()throws Exception {var p=service.createProject(new CodingService.ProjectInput("fixture"));return service.createSession(new CodingService.SessionInput(p.id(),"fixture","allow"));}
    CodingService.Session run()throws Exception {
        var session=fresh();service.submit(session.id,new CodingService.TurnInput(id(),"offline fixture",session.revision,"allow"));
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
        while(System.nanoTime()<end){var state=service.session(session.id);if(!Set.of("RUNNING","WAITING_APPROVAL").contains(state.status))return state;Thread.sleep(10);}
        throw new AssertionError("offline worker did not finish");
    }
    @Test void callbackCapturesSubmittingAccountAcrossThreadsAndRestoresForeignContext()throws Exception {
        var saved=create(true);AtomicReference<Map<String,Object>> answer=new AtomicReference<>();
        runtime.action=(request,sink,commands)->{
            try(var foreign=UserContext.open(B)){answer.set(request.externalMcpCall().call(saved.id(),"echo",input()));assertThat(UserContext.current()).isEqualTo(B);}
        };
        assertThat(run().status).isEqualTo("SUCCEEDED");assertThat(answer.get()).containsEntry("success",true);assertThat(calls.get()).isEqualTo(1);
        assertThat(traces.listTraces(B.id(),null,10)).isEmpty();
    }
    @Test void anotherAccountsServerCannotBeReachedThroughCapturedCallback()throws Exception {
        ExternalMcpRegistry.Server foreign;try(var ignored=UserContext.open(B)){foreign=create(true);}
        AtomicReference<String> effect=new AtomicReference<>();runtime.action=(request,sink,commands)->{
            try{request.externalMcpCall().call(foreign.id(),"echo",input());throw new AssertionError("cross-account call escaped");}
            catch(ExternalMcpRegistry.CodingCallException denied){effect.set(denied.effect());}
        };
        assertThat(run().status).isEqualTo("SUCCEEDED");assertThat(effect.get()).isEqualTo("NO_EFFECT");assertThat(calls.get()).isZero();
    }
    @Test void savedWhitelistAndEnabledFlagAreRequiredBeforeAnyDispatch()throws Exception {
        var saved=create(false);int before=requests.get();
        assertThatThrownBy(()->registry.callForCoding(saved.id(),callInput())).isInstanceOf(ExternalMcpRegistry.CodingCallException.class).satisfies(ex->assertThat(((ExternalMcpRegistry.CodingCallException)ex).effect()).isEqualTo("NO_EFFECT"));
        registry.save(new ExternalMcpRegistry.Input(saved.id(),saved.name(),saved.endpointUrl(),null,null,true,List.of("echo"),false));
        assertThatThrownBy(()->registry.callForCoding(saved.id(),new ExternalMcpRegistry.CallInput("denied",json.createObjectNode()))).isInstanceOf(ExternalMcpRegistry.CodingCallException.class);
        registry.save(new ExternalMcpRegistry.Input(saved.id(),saved.name(),saved.endpointUrl(),null,null,false,List.of("echo"),false));
        assertThatThrownBy(()->registry.callForCoding(saved.id(),callInput())).isInstanceOf(ExternalMcpRegistry.CodingCallException.class);
        assertThat(calls.get()).isZero();assertThat(requests.get()).isEqualTo(before);
    }
    @Test void persistedSsrfAndLoopbackPolicyAreRevalidatedWithoutHttp()throws Exception {
        var saved=create(true);int before=requests.get();
        assertThatThrownBy(()->registry(false,2000).callForCoding(saved.id(),callInput())).isInstanceOf(ExternalMcpRegistry.CodingCallException.class);
        Path store=root.resolve("servers").resolve(A.id()).resolve("servers.json");var original=json.readTree(store.toFile());
        for(String endpoint:List.of("http://169.254.169.254/latest/meta-data","http://10.0.0.1:8123/mcp","http://127.0.0.2:8123/mcp","file:///private")){
            var edited=original.deepCopy();((com.fasterxml.jackson.databind.node.ObjectNode)edited.get(0)).put("endpointUrl",endpoint);json.writeValue(store.toFile(),edited);
            assertThatThrownBy(()->registry.callForCoding(saved.id(),callInput())).isInstanceOf(ExternalMcpRegistry.CodingCallException.class);
        }
        assertThat(requests.get()).isEqualTo(before);assertThat(calls.get()).isZero();
    }
    @Test void redirectIsNotFollowedAndTransportDiagnosticsNeverLeak()throws Exception {
        var saved=create(true);Path store=root.resolve("servers").resolve(A.id()).resolve("servers.json");var edited=json.readTree(store.toFile());
        ((com.fasterxml.jackson.databind.node.ObjectNode)edited.get(0)).put("endpointUrl",url("/redirect"));json.writeValue(store.toFile(),edited);int before=requests.get();
        assertThatThrownBy(()->registry.callForCoding(saved.id(),callInput())).isInstanceOf(ExternalMcpRegistry.CodingCallException.class).hasMessageNotContaining("127.0.0.1").hasMessageNotContaining(TOKEN);
        assertThat(requests.get()).isEqualTo(before+1);assertThat(calls.get()).isZero();
    }
    @Test void credentialsStayEncryptedAndResultsAreBoundedBeforeCrossingHostBoundary()throws Exception {
        var saved=create(true);Map<String,Object> result=registry.callForCoding(saved.id(),callInput());
        String serialized=json.writeValueAsString(result);assertThat(serialized).doesNotContain(TOKEN,HEADER,"127.0.0.1","Authorization");
        assertThat(result).containsEntry("truncated",true);assertThat(result.get("result").toString()).hasSizeLessThanOrEqualTo(12000).contains("[REDACTED]");
        assertThat(auth).allMatch(value->("Bearer "+TOKEN).equals(value));assertThat(headers).allMatch(HEADER::equals);
        assertThat(Files.readString(root.resolve("servers").resolve(A.id()).resolve("servers.json"))).contains("ciphertext").doesNotContain(TOKEN,HEADER);
    }
    @Test void codingTraceUsesClosedMetadataAndContainsNoInputResultCredentialsOrEndpoint()throws Exception {
        var saved=create(true);runtime.action=(request,sink,commands)->request.externalMcpCall().call(saved.id(),"echo",input());
        var completed=run();var trace=traces.getTrace(A.id(),completed.turns.getLast().id);
        assertThat(trace.spans()).anySatisfy(span->{assertThat(span.kind()).isEqualTo("tool");assertThat(span.name()).isEqualTo("external_mcp_call");assertThat(span.meta()).containsOnlyKeys("toolCount","passed");assertThat(span.meta()).containsEntry("passed",true);});
        assertThat(json.writeValueAsString(trace)).doesNotContain(TOKEN,HEADER,"private argument","safe response","echo",saved.id(),"127.0.0.1");
    }
    @Test void nestedForgedAuthorityIsRemovedAndMalformedInputIsBounded()throws Exception {
        var input=new LinkedHashMap<String,Object>();input.put("ownerId",B.id());input.put("url","http://169.254.169.254");input.put("Authorization","bad");
        input.put("nested",List.of(Map.of("accountId",B.id(),"headers",Map.of("key","bad"),"owner_id",B.id(),"proxy-authorization","bad","client_secret","bad","text","safe")));input.put("text","safe");
        var normalized=ExternalMcpRequests.normalizeArguments(json,input);
        assertThat(normalized).containsOnlyKeys("text","nested");assertThat(json.writeValueAsString(normalized)).doesNotContain(B.id(),"169.254","bad","headers");
        assertThatThrownBy(()->ExternalMcpRequests.normalizeArguments(json,List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->ExternalMcpRequests.normalizeArguments(json,Map.of("text","x".repeat(32769)))).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void realNodeRuntimeJsonlCallsLoopbackRegistryWithAuthenticatedOwnerAndNoLeaks()throws Exception {
        var saved=create(true);Path entry=root.resolve("fixture/src/main.mjs");Files.createDirectories(entry.getParent());Files.createDirectories(entry.getParent().getParent().resolve("node_modules"));
        Files.writeString(entry,"""
            import readline from 'node:readline';
            if(process.argv.includes('--check')){console.log('{"ok":true}');process.exit(0);}
            console.log('{"type":"ready"}');let session;
            readline.createInterface({input:process.stdin}).on('line',line=>{
              const m=JSON.parse(line);
              if(m.type==='start') {session=m.sessionId;if(!m.hostCapabilities.externalMcpCall)process.exit(2);
                console.log(JSON.stringify({type:'external_mcp_call',requestId:'bridge-1',serverId:SERVER_ID,toolName:'echo',ownerId:'forged',authorization:'forged',url:'http://169.254.169.254',arguments:{text:'safe',ownerId:'forged',nested:{Authorization:'forged',text:'safe'}}}));}
              if(m.type==='external_mcp_result') {console.log(JSON.stringify({type:'event',event:{type:'tool_end',toolCallId:'fixture',toolName:'external_mcp_call',ok:m.ok,result:m}}));console.log(JSON.stringify({type:'response',id:session,ok:true}));}
            });
            """.replace("SERVER_ID",json.writeValueAsString(saved.id())));
        var node=new NodeCodingRuntime(json,true,System.getProperty("coding.test.node","node"),entry.toString(),"synthetic-model-key","http://127.0.0.1","fixture","custom",30,"","","");
        runtime.action=(request,sink,commands)->node.run(request,sink,commands);
        var completed=run();assertThat(completed.status).isEqualTo("SUCCEEDED");assertThat(calls.get()).isEqualTo(1);
        var event=completed.events.stream().filter(e->"tool_end".equals(e.get("type"))).findFirst().orElseThrow();assertThat(event).containsEntry("ok",true);
        String output=json.writeValueAsString(event);assertThat(output).contains("external_mcp_result","truncated").doesNotContain(TOKEN,HEADER,"127.0.0.1","forged","169.254");
        assertThat(receivedArguments).hasSize(1);assertThat(receivedArguments.getFirst().toString()).isEqualTo("{\"text\":\"safe\",\"nested\":{\"text\":\"safe\"}}");
        assertThat(traces.listTraces(B.id(),null,10)).isEmpty();
    }
    @Test void hostCancellationInterruptsTaskAndSuppressesLateResponse()throws Exception {
        var entered=new CountDownLatch(1);var interrupted=new CountDownLatch(1);var out=new StringWriter();var scheduler=Executors.newSingleThreadScheduledExecutor();
        try(var bridge=new ExternalMcpRequests(json,(server,tool,args)->{entered.countDown();try{Thread.sleep(10000);}catch(InterruptedException expected){interrupted.countDown();throw expected;}return Map.of();},new BufferedWriter(out),scheduler)){
            bridge.submit(Map.of("requestId","cancel-1","serverId",id(),"toolName","echo"));assertThat(entered.await(2,TimeUnit.SECONDS)).isTrue();bridge.cancel("cancel-1");assertThat(interrupted.await(2,TimeUnit.SECONDS)).isTrue();
            assertThat(out.toString()).isEmpty();assertThat((Map<?,?>)ReflectionTestUtils.getField(bridge,"pending")).isEmpty();
        }finally{scheduler.shutdownNow();}
    }
    @Test void missingHostAndInvalidParametersReturnNoEffectWithoutHandlerCall()throws Exception {
        var out=new StringWriter();var scheduler=Executors.newSingleThreadScheduledExecutor();AtomicInteger invoked=new AtomicInteger();
        try(var bridge=new ExternalMcpRequests(json,null,new BufferedWriter(out),scheduler)){
            bridge.submit(Map.of("requestId","missing","serverId",id(),"toolName","echo"));awaitOutput(out);assertThat(out.toString()).contains("NO_EFFECT");
        }
        out=new StringWriter();try(var bridge=new ExternalMcpRequests(json,(server,tool,args)->{invoked.incrementAndGet();return Map.of();},new BufferedWriter(out),scheduler)){
            bridge.submit(Map.of("requestId","invalid","serverId","../bad","toolName","echo"));awaitOutput(out);assertThat(out.toString()).contains("NO_EFFECT");assertThat(invoked.get()).isZero();
        }finally{scheduler.shutdownNow();}
    }
    @Test void arbitraryHostExceptionsNeverEchoEndpointCredentialsOrStack()throws Exception {
        var out=new StringWriter();var scheduler=Executors.newSingleThreadScheduledExecutor();
        try(var bridge=new ExternalMcpRequests(json,(server,tool,args)->{throw new IOException(url("/internal")+" Authorization: Bearer "+TOKEN+" "+HEADER);},new BufferedWriter(out),scheduler)){
            bridge.submit(Map.of("requestId","unsafe-error","serverId",id(),"toolName","echo"));awaitOutput(out);
            assertThat(out.toString()).contains("UNKNOWN_EFFECT").doesNotContain(TOKEN,HEADER,"127.0.0.1","Authorization","IOException");
        }finally{scheduler.shutdownNow();}
    }
    void awaitOutput(StringWriter out)throws InterruptedException {long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);while(out.toString().isEmpty()&&System.nanoTime()<end)Thread.sleep(5);assertThat(out.toString()).isNotEmpty();}
    @Test void dispatchedTimeoutHasUnknownEffectAndNoCredentialsInError()throws Exception {
        var saved=create(true);Path store=root.resolve("servers").resolve(A.id()).resolve("servers.json");var edited=json.readTree(store.toFile());((com.fasterxml.jackson.databind.node.ObjectNode)edited.get(0)).put("endpointUrl",url("/slow"));json.writeValue(store.toFile(),edited);
        assertThatThrownBy(()->registry(true,150).callForCoding(saved.id(),callInput())).isInstanceOf(ExternalMcpRegistry.CodingCallException.class).satisfies(error->{assertThat(((ExternalMcpRegistry.CodingCallException)error).effect()).isEqualTo("UNKNOWN_EFFECT");assertThat(error.getMessage()).doesNotContain(TOKEN,HEADER,"127.0.0.1");});
        assertThat(calls.get()).isEqualTo(1);
    }
    @Test void cancellingLiveHttpAbortsSocketAndReturnsRegistryPermit()throws Exception {
        var saved=create(true);Path store=root.resolve("servers").resolve(A.id()).resolve("servers.json");var edited=json.readTree(store.toFile());((com.fasterxml.jackson.databind.node.ObjectNode)edited.get(0)).put("endpointUrl",url("/hold"));json.writeValue(store.toFile(),edited);
        var slow=registry(true,30000);var out=new StringWriter();var scheduler=Executors.newSingleThreadScheduledExecutor();
        try(var bridge=new ExternalMcpRequests(json,(server,tool,args)->{try(var ignored=UserContext.open(A)){return slow.callForCoding(server,new ExternalMcpRegistry.CallInput(tool,json.valueToTree(args)));}},new BufferedWriter(out),scheduler)){
            bridge.submit(Map.of("requestId","live-cancel","serverId",saved.id(),"toolName","echo","arguments",input()));assertThat(remoteEntered.await(3,TimeUnit.SECONDS)).isTrue();bridge.cancel("live-cancel");
            Semaphore permits=(Semaphore)ReflectionTestUtils.getField(slow,"inFlight");long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
            while(permits.availablePermits()<4&&System.nanoTime()<deadline)Thread.sleep(10);
            assertThat(permits.availablePermits()).isEqualTo(4);assertThat((Map<?,?>)ReflectionTestUtils.getField(bridge,"pending")).isEmpty();assertThat(out.toString()).isEmpty();assertThat(calls.get()).isEqualTo(1);
        }finally{scheduler.shutdownNow();remoteRelease.countDown();}
    }
    @Test void realMainWorkerApprovalAllowsAuthenticatedLoopbackMcpEndToEnd()throws Exception {realMainApproval(true,"ask");}
    @Test void realMainWorkerRefusalHasNoEffectAndNeverContactsMcp()throws Exception {realMainApproval(false,"on_demand");}
    void realMainApproval(boolean approve,String mode)throws Exception {
        var saved=create(true);modelServerId=saved.id();int requestsBefore=requests.get();
        var node=new NodeCodingRuntime(json,true,System.getProperty("coding.test.node","node"),Path.of("coding-agent/src/main.mjs").toString(),"synthetic-model-key",url("/model"),"fixture","custom",45,"","","");
        ReflectionTestUtils.setField(node,"contextPolicy","baseline");ReflectionTestUtils.setField(node,"longTermMemory","off");ReflectionTestUtils.setField(node,"outputTokens",1024);
        ReflectionTestUtils.setField(service,"governance",new ModelGovernance(json,root.resolve("governance"),Clock.systemUTC(),new ModelGovernance.Limits(2,4,20,2000000,1024)));
        runtime.action=node::run;var session=fresh();service.submit(session.id,new CodingService.TurnInput(id(),"调用指定已授权外部 MCP 工具，严格遵守用户审批结果。",session.revision,mode,null,null,"auto"));
        Set<String> approvals=new HashSet<>();CodingService.Session completed=null;long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(35);
        while(System.nanoTime()<deadline){
            var state=service.session(session.id);
            for(var event:state.events)if("approval_required".equals(event.get("type"))&&approvals.add(event.get("approvalId").toString())){
                assertThat(event).containsEntry("toolName","external_mcp_call");assertThat(calls.get()).isZero();service.approve(session.id,event.get("approvalId").toString(),approve);
            }
            if(!Set.of("RUNNING","WAITING_APPROVAL").contains(state.status)){completed=state;break;}Thread.sleep(15);
        }
        assertThat(completed).isNotNull();assertThat(completed.status).as(json.writeValueAsString(completed.events)).isEqualTo("SUCCEEDED");
        assertThat(approvals).as(json.writeValueAsString(completed.events)).hasSize(1);assertThat(modelCalls.get()).isEqualTo(2);assertThat(calls.get()).isEqualTo(approve?1:0);
        assertThat(requests.get()-requestsBefore).isEqualTo(approve?5:2);
        var settlement=completed.events.stream().filter(event->"tool_settlement".equals(event.get("type"))&&"external_mcp_call".equals(event.get("toolName"))).findFirst().orElseThrow();
        assertThat(settlement).containsEntry("outcome",approve?"CONFIRMED":"NO_EFFECT").containsEntry("dispatched",approve);
        assertThat(json.writeValueAsString(completed.events)).doesNotContain(TOKEN,HEADER,"synthetic-model-key","127.0.0.1","forged");
    }
}
