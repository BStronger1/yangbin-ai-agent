package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yangbin.yangbinaiagent.controller.AssistantController;
import com.yangbin.yangbinaiagent.evaluation.ExecutionProvenance;
import com.yangbin.yangbinaiagent.governance.ModelGovernance;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real loopback OpenAI streaming transport, governed model and controller Flux; no external services. */
class StreamingSseAndCodingEventsTest {
    @Nested class CodingEvents extends CodingStreamingEventsTest {}

    static void until(BooleanSupplier condition)throws Exception {
        long end=System.nanoTime()+Duration.ofSeconds(8).toNanos();
        while(!condition.getAsBoolean()){if(System.nanoTime()>end)throw new AssertionError("Local stream timed out");Thread.sleep(5);}
    }
    static String id(){return UUID.randomUUID().toString();}

    @Nested class AssistantEvents {
        final ObjectMapper json=new ObjectMapper();
        final List<Disposable> subscriptions=new ArrayList<>();
        PartnerChatService service; AssistantController api; ModelGovernance governance;
        UserContext.Scope owner; Path root; HttpServer provider; ExecutorService providerExecutor;
        final CountDownLatch first=new CountDownLatch(1),second=new CountDownLatch(1),finish=new CountDownLatch(1);
        final AtomicInteger requests=new AtomicInteger(); final AtomicReference<Throwable> providerFailure=new AtomicReference<>();
        @BeforeEach void setup()throws Exception {
            owner=UserContext.open(TaskWorkflowTest.A);Files.createDirectories(Path.of("target"));
            root=Files.createTempDirectory(Path.of("target"),"streaming-sse-");
            governance=new ModelGovernance(json,root.resolve("governance"),Clock.systemUTC(),new ModelGovernance.Limits(4,8,20,1000000,256));
        }
        @AfterEach void cleanup(){
            first.countDown();second.countDown();finish.countDown();subscriptions.forEach(Disposable::dispose);
            if(service!=null)service.close();if(provider!=null)provider.stop(0);if(providerExecutor!=null)providerExecutor.shutdownNow();owner.close();
        }
        void create(ChatModel raw)throws Exception {
            var model=governance.govern(raw,"loopback","fixture");var catalog=new WorkCatalog(json);
            var provenance=new ExecutionProvenance("wave4-fixture","mock","fixture","");
            var work=new WorkService(json,model,catalog,provenance,root.toString());
            service=new PartnerChatService(json,model,catalog,work,provenance,root.toString());api=new AssistantController(service);
        }
        PartnerChatService.Input input(String mode){return new PartnerChatService.Input(id(),id(),0,"整理本地测试材料","auto",List.of(),null,mode,
            mode.equals("work")?new PartnerChatService.Brief("整理测试材料","简短文稿","仅本地"):null,mode.equals("work"));}
        PartnerChatService.Conversation settled(String cid)throws Exception {
            until(()->{try{return !"RUNNING".equals(service.get("office",cid).turns().getLast().status());}catch(Exception e){throw new RuntimeException(e);}});
            return service.get("office",cid);
        }
        void loopback()throws Exception {
            provider=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);providerExecutor=Executors.newVirtualThreadPerTaskExecutor();provider.setExecutor(providerExecutor);
            provider.createContext("/v1/chat/completions",exchange->{
                try{
                    var body=json.readTree(exchange.getRequestBody());assertThat(body.path("stream").asBoolean()).isTrue();requests.incrementAndGet();
                    exchange.getResponseHeaders().set("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0);
                    var out=exchange.getResponseBody();
                    // Spring AI 1.0 uses a one-chunk lookahead (buffer(2,1)). Empty control
                    // chunks let the test gate the next visible token without deadlocking that SDK.
                    assertThat(first.await(8,TimeUnit.SECONDS)).isTrue();chunk(out,"第一段。");chunk(out,"");
                    assertThat(second.await(8,TimeUnit.SECONDS)).isTrue();chunk(out,"第二段。");chunk(out,"");
                    assertThat(finish.await(8,TimeUnit.SECONDS)).isTrue();
                    out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));out.flush();
                }catch(Throwable failure){providerFailure.set(failure);}finally{exchange.close();}
            });provider.start();
            var api=OpenAiApi.builder().baseUrl("http://127.0.0.1:"+provider.getAddress().getPort()).apiKey("offline-fixture-only").build();
            var transport=OpenAiChatModel.builder().openAiApi(api).retryTemplate(org.springframework.retry.support.RetryTemplate.builder().maxAttempts(1).build()).build();
            create(new ChatModel(){
                public ChatResponse call(Prompt prompt){return transport.call(prompt);}
                public Flux<ChatResponse> stream(Prompt prompt){return transport.stream(prompt).doOnError(providerFailure::set);}
            });
        }
        void chunk(java.io.OutputStream out,String content)throws Exception {
            var payload=Map.of("id","fixture","object","chat.completion.chunk","created",1,"model","fixture",
                "choices",List.of(Map.of("index",0,"delta",Map.of("role","assistant","content",content))));
            out.write(("data: "+json.writeValueAsString(payload)+"\n\n").getBytes(StandardCharsets.UTF_8));out.flush();
        }
        @ParameterizedTest @ValueSource(strings={"chat","work"})
        void actualGovernedHttpChunksReachSseBeforeModelCompletesWithTtftAndFinalState(String mode)throws Exception {
            loopback();var in=input(mode);api.submit("office",in,mode);
            var events=new CopyOnWriteArrayList<ServerSentEvent<Object>>();
            var result=api.events("office",in.conversationId(),mode).doOnNext(events::add).collectList().toFuture();
            until(()->events.stream().anyMatch(e->"state".equals(e.event())));first.countDown();
            until(()->{
                assertThat(providerFailure.get()).as("loopback transport failure; requests="+requests.get()).isNull();
                assertThat(result.isDone()).as("stream terminated before first delta: "+events).isFalse();
                return events.stream().anyMatch(e->"delta".equals(e.event()));
            });
            var delta=(PartnerChatService.Delta)events.stream().filter(e->"delta".equals(e.event())).findFirst().orElseThrow().data();
            assertThat(delta.seq()).isEqualTo(1);assertThat(delta.delta()).isEqualTo("第一段。");
            assertThat(delta.ttftMs()).isNotNull().isGreaterThanOrEqualTo(0);assertThat(delta.elapsedMs()).isGreaterThanOrEqualTo(delta.ttftMs());
            var running=service.page("office",in.conversationId(),null,8,mode);
            assertThat(running.turns().getLast().status()).isEqualTo("RUNNING");assertThat(running.turns().getLast().answer()).isEqualTo("第一段。");
            assertThat(running.streamProgress().get(in.requestId()).seq()).isEqualTo(1);
            second.countDown();until(()->events.stream().filter(e->"delta".equals(e.event())).count()==2);finish.countDown();
            var all=result.get(8,TimeUnit.SECONDS);assertThat(all.getLast().event()).isEqualTo("done");
            var chunks=all.stream().filter(e->"delta".equals(e.event())).map(e->(PartnerChatService.Delta)e.data()).toList();
            assertThat(chunks).extracting(PartnerChatService.Delta::seq).containsExactly(1L,2L);assertThat(chunks.getLast().ttftMs()).isNull();
            var finalState=(PartnerChatService.Page)all.get(all.size()-2).data();assertThat(finalState.turns().getLast().status()).isEqualTo("SUCCEEDED");
            assertThat(finalState.turns().getLast().answer()).isEqualTo("第一段。第二段。");assertThat(finalState.streamProgress()).isEmpty();
            assertThat(service.activeStreamCount()).isZero();assertThat(governance.summary().requests()).isEqualTo(1);assertThat(requests).hasValue(1);assertThat(providerFailure.get()).isNull();
        }
        @Test void nonStreamingClientFallsBackToStateAndDoneWithoutDoubleCharge()throws Exception {
            var raw=mock(ChatModel.class);when(raw.call(any(Prompt.class))).thenReturn(PartnerChatServiceTest.answer("非流式正文"));create(raw);
            var in=input("chat");service.send("office",in);
            var events=api.events("office",in.conversationId(),"chat").collectList().block(Duration.ofSeconds(3));
            assertThat(events).extracting(ServerSentEvent::event).containsExactly("state","done");
            assertThat(service.get("office",in.conversationId()).turns().getLast().answer()).isEqualTo("非流式正文");
            verify(raw,times(1)).call(any(Prompt.class));assertThat(governance.summary().requests()).isEqualTo(1);assertThat(service.activeStreamCount()).isZero();
        }
        @Test void crossAccountPartnerAndModeRejectedBeforeSubscribing()throws Exception {
            var raw=mock(ChatModel.class);when(raw.call(any(Prompt.class))).thenReturn(PartnerChatServiceTest.answer("完成"));create(raw);
            var in=input("chat");service.send("office",in);
            try(var other=UserContext.open(TaskWorkflowTest.B)){assertThatThrownBy(()->api.events("office",in.conversationId(),"chat")).isInstanceOf(IllegalArgumentException.class);}
            assertThatThrownBy(()->api.events("content",in.conversationId(),"chat")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->api.events("office",in.conversationId(),"work")).isInstanceOf(IllegalArgumentException.class);
        }
        @Test void disconnectNeverCancelsWorkerAndReconnectIncludesCursor()throws Exception {
            var source=Sinks.many().unicast().<ChatResponse>onBackpressureBuffer();var cancelled=new AtomicBoolean();var started=new CountDownLatch(1);
            var raw=mock(ChatModel.class);when(raw.stream(any(Prompt.class))).thenReturn(source.asFlux().doOnSubscribe(s->started.countDown()).doOnCancel(()->cancelled.set(true)));create(raw);
            var in=input("chat");api.submit("office",in,"chat");assertThat(started.await(3,TimeUnit.SECONDS)).isTrue();
            assertThat(api.events("office",in.conversationId(),"chat").blockFirst(Duration.ofSeconds(3)).event()).isEqualTo("state");
            source.tryEmitNext(PartnerChatServiceTest.answer("断开后生成。"));
            until(()->{try{return service.page("office",in.conversationId(),null,8,"chat").streamProgress().get(in.requestId()).seq()==1;}catch(Exception e){return false;}});
            var resumed=api.events("office",in.conversationId(),"chat").blockFirst(Duration.ofSeconds(3));
            var state=(PartnerChatService.Page)resumed.data();assertThat(state.turns().getLast().answer()).isEqualTo("断开后生成。");assertThat(state.streamProgress().get(in.requestId()).seq()).isEqualTo(1);
            // Both browser subscriptions have disconnected while the worker's upstream is still live.
            // Closing the worker-owned Java Stream after completion may invoke Reactor's cancel hook.
            assertThat(cancelled).isFalse();
            assertThat(source.tryEmitComplete()).isEqualTo(Sinks.EmitResult.OK);
            assertThat(settled(in.conversationId()).turns().getLast().status()).isEqualTo("SUCCEEDED");
            assertThat(service.activeStreamCount()).isZero();verify(raw,never()).call(any(Prompt.class));
        }
        @Test void subscriptionsAreBoundedAndDisconnectReleasesPermit()throws Exception {
            var raw=mock(ChatModel.class);when(raw.stream(any(Prompt.class))).thenReturn(Flux.never());create(raw);var in=input("chat");api.submit("office",in,"chat");
            for(int i=0;i<32;i++)subscriptions.add(api.events("office",in.conversationId(),"chat").subscribe());
            assertThatThrownBy(()->api.events("office",in.conversationId(),"chat").blockFirst(Duration.ofSeconds(1))).isInstanceOf(IllegalStateException.class).hasMessageContaining("已满");
            subscriptions.removeLast().dispose();assertThat(api.events("office",in.conversationId(),"chat").blockFirst(Duration.ofSeconds(3)).event()).isEqualTo("state");
        }
        @Test void splitSecretsAreRedactedBeforeAnyDeltaOrFinalAnswer()throws Exception {
            var raw=mock(ChatModel.class);when(raw.stream(any(Prompt.class))).thenReturn(Flux.just("开头。sk-","abcdefgh","12345678"," 结束。").map(PartnerChatServiceTest::answer));create(raw);
            var in=input("chat");var result=service.send("office",in);
            assertThat(result.turns().getLast().status()).isEqualTo("SUCCEEDED");assertThat(result.turns().getLast().answer()).isEqualTo("开头。[REDACTED] 结束。");
        }
        @Test void upstreamErrorAfterPartialTextIsNotRetriedAndCleansBus()throws Exception {
            var raw=mock(ChatModel.class);when(raw.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(PartnerChatServiceTest.answer("第一段。")),Flux.error(new IllegalStateException("private-provider-error"))));create(raw);
            var result=service.send("office",input("chat"));assertThat(result.turns().getLast().status()).isEqualTo("FAILED");assertThat(result.turns().getLast().error()).doesNotContain("private");
            verify(raw,never()).call(any(Prompt.class));assertThat(service.activeStreamCount()).isZero();assertThat(governance.summary().active()).isZero();
        }
        @Test void multipleSplitPrivateKeysCannotInvalidatePublishedPrefix()throws Exception {
            var raw=mock(ChatModel.class);when(raw.stream(any(Prompt.class))).thenReturn(Flux.just(
                "第一把。-----BEGIN PRIVATE KEY-----\nsecret\n-----END PRIVATE KEY-----\n第二把。",
                "-----BEGIN ","PRIVATE ","KEY-----\nsecret2\n","-----END PRIVATE KEY-----\n完成。"
            ).map(PartnerChatServiceTest::answer));create(raw);
            var result=service.send("office",input("chat"));assertThat(result.turns().getLast().status()).isEqualTo("SUCCEEDED");
            assertThat(result.turns().getLast().answer()).isEqualTo("第一把。[REDACTED]\n第二把。[REDACTED]\n完成。");
        }
        @Test void oversizedOutputCancelsOnlyItsUpstreamAndReleasesGovernanceLease()throws Exception {
            var cancelled=new AtomicBoolean();var raw=mock(ChatModel.class);
            when(raw.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(PartnerChatServiceTest.answer("字".repeat(40001))),Flux.<ChatResponse>never()).doOnCancel(()->cancelled.set(true)));create(raw);
            var result=service.send("office",input("chat"));assertThat(result.turns().getLast().status()).isEqualTo("FAILED");
            assertThat(cancelled).isTrue();assertThat(governance.summary().active()).isZero();assertThat(service.activeStreamCount()).isZero();
        }
    }
}
