package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.coding.CodingRuntime;
import com.yangbin.yangbinaiagent.coding.CodingService;
import com.yangbin.yangbinaiagent.controller.CodingController;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.*;
import org.reactivestreams.Subscription;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.Disposable;
import reactor.core.publisher.BaseSubscriber;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.*;

/** Deterministic local runtime: subscriptions observe work but cannot cancel or replay it. */
class CodingStreamingEventsTest {
    private final ObjectMapper json=new ObjectMapper();
    private CodingService service;
    private CodingController controller;
    private UserContext.Scope owner;
    private Fake runtime;
    private final List<CountDownLatch> releases=new ArrayList<>();
    private final List<Disposable> connections=new ArrayList<>();

    @FunctionalInterface interface Action {
        void run(CodingRuntime.Request request,Consumer<Map<String,Object>> events,BlockingQueue<Map<String,Object>> commands)throws Exception;
    }
    static class Fake implements CodingRuntime {
        volatile Action action=(request,events,commands)->{};
        public Availability availability(){return new Availability(true,"","offline-stream-fixture");}
        public void run(Request request,Consumer<Map<String,Object>> events,BlockingQueue<Map<String,Object>> commands)throws Exception {
            action.run(request,events,commands);
        }
    }
    @BeforeEach void setup()throws Exception {
        owner=UserContext.open(TaskWorkflowTest.A);runtime=new Fake();
        Files.createDirectories(Path.of("target"));
        service=new CodingService(json,runtime,Files.createTempDirectory(Path.of("target"),"coding-stream-").toString(),false);
        controller=new CodingController(service);
    }
    @AfterEach void cleanup(){
        connections.forEach(Disposable::dispose);releases.forEach(CountDownLatch::countDown);service.close();owner.close();
    }
    private CountDownLatch release(){var latch=new CountDownLatch(1);releases.add(latch);return latch;}
    private CodingService.Session session()throws Exception {
        var project=service.createProject(new CodingService.ProjectInput("SSE 离线验证"));
        return service.createSession(new CodingService.SessionInput(project.id(),"实时工具事件","ask"));
    }
    private String submit(CodingService.Session session)throws Exception {
        String turn=UUID.randomUUID().toString();
        service.submit(session.id,new CodingService.TurnInput(turn,"解释代码并检查项目",0,"ask"));
        return turn;
    }
    private static void until(BooleanSupplier condition)throws Exception {
        long deadline=System.nanoTime()+Duration.ofSeconds(5).toNanos();
        while(!condition.getAsBoolean()){if(System.nanoTime()>deadline)throw new AssertionError("Timed out waiting for local stream");Thread.sleep(5);}
    }
    private JsonNode payload(ServerSentEvent<String> event)throws Exception{return json.readTree(event.data());}
    private void done(String sessionId)throws Exception {
        until(()->{try{return !Set.of("RUNNING","WAITING_APPROVAL").contains(service.session(sessionId).status);}catch(Exception e){throw new RuntimeException(e);}});
    }

    @Test void toolEventsApprovalAndFinalStateArriveImmediatelyInOrder()throws Exception {
        var start=release();var approvalPublished=new CountDownLatch(1);
        runtime.action=(request,events,commands)->{
            assertThat(start.await(5,TimeUnit.SECONDS)).isTrue();
            events.accept(Map.of("type","tool_start","toolName","read","toolCallId","call-1"));
            events.accept(Map.of("type","approval_required","approvalId","approval-1","toolName","write","arguments",Map.of("path","sample.txt")));
            approvalPublished.countDown();
            assertThat(commands.poll(5,TimeUnit.SECONDS)).containsEntry("type","approve").containsEntry("approved",true);
            events.accept(Map.of("type","tool_end","toolName","write","toolCallId","call-1","output","完成"));
        };
        var session=session();String turn=submit(session);
        var received=new CopyOnWriteArrayList<ServerSentEvent<String>>();
        var result=controller.turnEvents(session.projectId,turn).doOnNext(received::add).collectList().toFuture();
        start.countDown();assertThat(approvalPublished.await(5,TimeUnit.SECONDS)).isTrue();
        assertThat(received.stream().filter(e->"turn_event".equals(e.event())).map(ServerSentEvent::data)).anyMatch(data->data.contains("approval_required"));
        assertThat(received.stream().filter(e->"turn_state".equals(e.event())).map(ServerSentEvent::data)).anyMatch(data->data.contains("WAITING_APPROVAL"));
        assertThat(service.session(session.id).status).isEqualTo("WAITING_APPROVAL");
        service.approve(session.id,"approval-1",true);
        List<ServerSentEvent<String>> all=result.get(5,TimeUnit.SECONDS);
        assertThat(all.getFirst().event()).isEqualTo("turn_state");
        assertThat(payload(all.getFirst()).path("id").asText()).isEqualTo(turn);
        assertThat(payload(all.getFirst()).path("initial").asBoolean()).isTrue();
        assertThat(all.getLast().event()).isEqualTo("done");assertThat(all.getLast().data()).isEqualTo("[DONE]");
        assertThat(payload(all.get(all.size()-2)).path("status").asText()).isEqualTo("SUCCEEDED");
        var types=new ArrayList<String>();var sequences=new ArrayList<Integer>();
        for(var event:all)if("turn_event".equals(event.event())){
            JsonNode value=payload(event);types.add(value.path("type").asText());sequences.add(value.path("seq").asInt());
            assertThat(value.path("turnId").asText()).isEqualTo(turn);
        }
        assertThat(types).containsSubsequence("tool_start","approval_required","approval_resolved","tool_end","status");
        assertThat(sequences).isSorted().doesNotHaveDuplicates();
    }

    @Test void ownerAndProjectAreValidatedBeforeStreamSubscription()throws Exception {
        var gate=release();runtime.action=(request,events,commands)->gate.await(5,TimeUnit.SECONDS);
        var session=session();String turn=submit(session);
        var otherProject=service.createProject(new CodingService.ProjectInput("另一项目"));
        assertThatThrownBy(()->controller.turnEvents(otherProject.id(),turn)).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(404));
        try(var other=UserContext.open(TaskWorkflowTest.B)){
            assertThatThrownBy(()->controller.turnEvents(session.projectId,turn)).isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(404));
        }
        gate.countDown();done(session.id);
    }

    @Test void disconnectDoesNotCancelWorkerAndReconnectRestoresAuthoritativeState()throws Exception {
        var gate=release();var workerDone=new CountDownLatch(1);var command=new AtomicReference<Map<String,Object>>();
        runtime.action=(request,events,commands)->{
            gate.await(5,TimeUnit.SECONDS);command.set(commands.poll());
            events.accept(Map.of("type","text_delta","text","断开后仍完成"));workerDone.countDown();
        };
        var session=session();String turn=submit(session);
        var stream=controller.turnEvents(session.projectId,turn).subscribe();stream.dispose();
        gate.countDown();assertThat(workerDone.await(5,TimeUnit.SECONDS)).isTrue();done(session.id);
        assertThat(command.get()).isNull();assertThat(service.session(session.id).status).isEqualTo("SUCCEEDED");
        var restored=controller.turnEvents(session.projectId,turn).collectList().block(Duration.ofSeconds(5));
        assertThat(restored).extracting(ServerSentEvent::event).containsExactly("turn_state","done");
        assertThat(payload(restored.getFirst()).path("events").toString()).contains("断开后仍完成");
    }

    @Test void concurrentSubscriptionsAreBoundedAndPermitIsReleasedOnDisconnect()throws Exception {
        var gate=release();runtime.action=(request,events,commands)->gate.await(5,TimeUnit.SECONDS);
        var session=session();String turn=submit(session);
        for(int i=0;i<32;i++)connections.add(controller.turnEvents(session.projectId,turn).subscribe());
        assertThatThrownBy(()->controller.turnEvents(session.projectId,turn).blockFirst(Duration.ofSeconds(1)))
            .isInstanceOfSatisfying(ResponseStatusException.class,e->assertThat(e.getStatusCode().value()).isEqualTo(429));
        connections.removeLast().dispose();
        assertThat(controller.turnEvents(session.projectId,turn).blockFirst(Duration.ofSeconds(1)).event()).isEqualTo("turn_state");
        gate.countDown();done(session.id);
        until(()->connections.stream().allMatch(Disposable::isDisposed));
    }

    @Test void slowReaderOverflowReleasesOnlyItsSubscriptionAndNeverStopsRuntime()throws Exception {
        var gate=release();var sent=new CountDownLatch(1);var command=new AtomicReference<Map<String,Object>>();
        runtime.action=(request,events,commands)->{
            gate.await(5,TimeUnit.SECONDS);
            for(int i=0;i<100;i++)events.accept(Map.of("type","text_delta","text","片段 "+i));
            command.set(commands.poll());sent.countDown();
        };
        var session=session();String turn=submit(session);
        var slow=new BaseSubscriber<ServerSentEvent<String>>(){@Override protected void hookOnSubscribe(Subscription subscription){/* No demand. */}};
        controller.turnEvents(session.projectId,turn).subscribe(slow);connections.add(slow);
        gate.countDown();assertThat(sent.await(5,TimeUnit.SECONDS)).isTrue();done(session.id);
        assertThat(command.get()).isNull();assertThat(service.session(session.id).status).isEqualTo("SUCCEEDED");
        // The service cannot retain overflowed listeners after the durable task finishes.
        var listeners=(Map<?,?>)org.springframework.test.util.ReflectionTestUtils.getField(service,"turnListeners");
        assertThat(listeners).isEmpty();
        slow.dispose();
        assertThat(controller.turnEvents(session.projectId,turn).blockFirst(Duration.ofSeconds(1)).event()).isEqualTo("turn_state");
    }
}
