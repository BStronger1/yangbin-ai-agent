package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.coding.*;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

class CodingLocalFilesTest {
    @TempDir Path root; CodingService service; CodingServiceTest.Fake runtime; UserContext.Scope scope;
    @BeforeEach void setup()throws Exception {scope=UserContext.open(TaskWorkflowTest.A);runtime=new CodingServiceTest.Fake();service=new CodingService(new ObjectMapper(),runtime,root.toString(),true);}
    @AfterEach void close() throws InterruptedException {
        try {
            service.close();
            // close signals cancellation asynchronously; wait for final persistence before
            // JUnit removes @TempDir, otherwise the worker can recreate its sessions folder.
            var executor=(ExecutorService)org.springframework.test.util.ReflectionTestUtils.getField(service,"executor");
            assertThat(executor.awaitTermination(10,TimeUnit.SECONDS)).as("local file worker terminated").isTrue();
        } finally {scope.close();}
    }
    static String id(){return UUID.randomUUID().toString();}
    CodingService.Session fresh()throws Exception {var p=service.createProject(new CodingService.ProjectInput("local","local"));return service.createSession(new CodingService.SessionInput(p.id(),"local test","on-risk"));}
    CodingService.TurnInput turn(String client,String mode,String policy){return new CodingService.TurnInput(id(),"inspect local project",0,policy,null,null,mode,client);}
    @Test void localProjectsCannotFallBackToServerFilesOrTeamOrShell()throws Exception {
        var s=fresh();assertThat(service.projects().getFirst().source()).isEqualTo("local");
        assertThatThrownBy(()->service.files(s.projectId)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->service.file(s.projectId,"a.txt")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->service.putFile(s.projectId,new CodingService.FileInput("a.txt","x"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->service.diff(s.id)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->service.submit(s.id,turn(null,"auto","on-risk"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->service.submit(s.id,turn(id(),"team","on-risk"))).isInstanceOf(IllegalArgumentException.class);
        service.submit(s.id,turn(id(),"auto","on-risk"));
        for(int i=0;i<100&&runtime.request==null;i++)Thread.sleep(10);
        assertThat(runtime.request.execution()).containsEntry("localFiles",true);assertThat(runtime.request.allowShell()).isFalse();
    }
    @Test void explicitAllowIsPassedToLocalRuntimeWithoutEnablingServerShell()throws Exception {
        var s=fresh();service.submit(s.id,turn(id(),"auto","allow"));
        for(int i=0;i<100&&runtime.request==null;i++)Thread.sleep(10);
        assertThat(runtime.request).isNotNull();assertThat(runtime.request.approvalMode()).isEqualTo("allow");
        assertThat(runtime.request.execution()).containsEntry("localFiles",true);assertThat(runtime.request.allowShell()).isFalse();
        assertThat(service.session(s.id).turns.getLast().approvalMode).isEqualTo("allow");
    }
    @Test void requestsAreOwnerClientAndTurnBoundWithSingleClaimAndIdempotentReceipt()throws Exception {
        var s=fresh();String client=id(),request=id();var ready=new CountDownLatch(1);var done=new CountDownLatch(1);var release=new CountDownLatch(1);
        runtime.action=(r,e,q)->{e.accept(Map.of("type","local_fs","requestId",request,"operation","read","arguments",Map.of("path","a.txt")));ready.countDown();var result=q.poll(5,TimeUnit.SECONDS);assertThat(result).containsEntry("output","from local").containsEntry("type","local_fs_result");done.countDown();release.await(5,TimeUnit.SECONDS);};
        try {
            var turn=turn(client,"react","on-risk");service.submit(s.id,turn);assertThat(ready.await(5,TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(()->service.localRequests(s.id,id())).isInstanceOf(IllegalStateException.class);
            try(var other=UserContext.open(TaskWorkflowTest.B)){assertThatThrownBy(()->service.localRequests(s.id,client)).isInstanceOf(IllegalArgumentException.class);}
            var pending=service.localRequests(s.id,client);assertThat(pending).hasSize(1);assertThat(pending.getFirst()).containsEntry("turnId",turn.requestId()).containsEntry("claimed",false);
            var result=new CodingService.LocalResult(client,request,true,"from local");
            assertThatThrownBy(()->service.completeLocal(s.id,result)).isInstanceOf(IllegalStateException.class);
            service.claimLocal(s.id,client,request);assertThatThrownBy(()->service.claimLocal(s.id,client,request)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(()->service.completeLocal(s.id,new CodingService.LocalResult(client,request,true,"x".repeat(65537)))).isInstanceOf(IllegalArgumentException.class);
            service.completeLocal(s.id,result);service.completeLocal(s.id,result);assertThat(done.await(5,TimeUnit.SECONDS)).isTrue();assertThat(service.localRequests(s.id,client)).isEmpty();
            assertThat(service.session(s.id).events).noneMatch(e->"local_fs".equals(e.get("type"))); // transient operations never replay from history
        } finally {release.countDown();}
    }
    @Test void cancellationRevokesPendingOperations()throws Exception {
        var s=fresh();String client=id(),request=id();var ready=new CountDownLatch(1);
        runtime.action=(r,e,q)->{e.accept(Map.of("type","local_fs","requestId",request,"operation","write","arguments",Map.of("path","a","content","b")));ready.countDown();q.poll(5,TimeUnit.SECONDS);};
        service.submit(s.id,turn(client,"react","on-risk"));assertThat(ready.await(5,TimeUnit.SECONDS)).isTrue();service.cancel(s.id);
        assertThatThrownBy(()->service.claimLocal(s.id,client,request)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->service.completeLocal(s.id,new CodingService.LocalResult(client,request,true,"written"))).isInstanceOf(IllegalStateException.class);
    }
    @Test void policyBridgeIsOwnerBoundReadOnlyAndDoesNotCreateCandidateReceipts()throws Exception {
        var s=fresh();String client=id();var ready=new CountDownLatch(1);var done=new CountDownLatch(1);var release=new CountDownLatch(1);
        var ids=List.of(id(),id(),id());
        runtime.action=(r,e,q)->{
            for(int i=0;i<3;i++)e.accept(Map.of("type","local_fs","requestId",ids.get(i),"operation",List.of("ping","policy_snapshot","policy_prepare").get(i),"arguments",i==2?Map.of("operation","write","arguments",Map.of("path","a.txt","content","x")):Map.of()));
            ready.countDown();for(int i=0;i<3;i++)assertThat(q.poll(5,TimeUnit.SECONDS)).containsEntry("type","local_fs_result");
            done.countDown();release.await(5,TimeUnit.SECONDS);
        };
        try {
            service.submit(s.id,turn(client,"react","allow"));assertThat(ready.await(5,TimeUnit.SECONDS)).isTrue();
            try(var other=UserContext.open(TaskWorkflowTest.B)){assertThatThrownBy(()->service.localRequests(s.id,client)).isInstanceOf(IllegalArgumentException.class);}
            for(String request:ids){service.claimLocal(s.id,client,request,1);service.completeLocal(s.id,new CodingService.LocalResult(client,request,true,"{}"));}
            assertThat(done.await(5,TimeUnit.SECONDS)).isTrue();
            assertThat(service.localReceiptList(s.id,client)).isEmpty();
            assertThat(service.session(s.id).events).noneMatch(e->"local_fs".equals(e.get("type")));
        } finally {release.countDown();}
    }
    @Test void mutationReceiptIsValidatedAndForwardedWithoutBeingACandidateReceipt()throws Exception {
        var s=fresh();String client=id(),request=id();var ready=new CountDownLatch(1);var done=new CountDownLatch(1);var release=new CountDownLatch(1);
        var receipt=Map.<String,Object>of("effect","NO_EFFECT","phase","VALIDATING");
        runtime.action=(r,e,q)->{
            e.accept(Map.of("type","local_fs","requestId",request,"operation","edit","arguments",Map.of("path","a.txt","oldText","missing","newText","x")));
            ready.countDown();var result=q.poll(5,TimeUnit.SECONDS);
            assertThat(result).containsEntry("ok",false).containsEntry("mutationReceipt",receipt).doesNotContainKey("receipt");
            done.countDown();release.await(5,TimeUnit.SECONDS);
        };
        try {
            service.submit(s.id,turn(client,"react","allow"));assertThat(ready.await(5,TimeUnit.SECONDS)).isTrue();
            service.claimLocal(s.id,client,request);
            assertThatThrownBy(()->service.completeLocal(s.id,new CodingService.LocalResult(client,request,false,"failed",null,Map.of("effect","NO_EFFECT","phase","COMMITTED")))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->service.completeLocal(s.id,new CodingService.LocalResult(client,request,true,"written",null,receipt))).isInstanceOf(IllegalArgumentException.class);
            assertThat(service.localRequests(s.id,client)).hasSize(1);
            var result=new CodingService.LocalResult(client,request,false,"edit predicate failed",null,receipt);
            // Jackson must preserve the new field across the actual HTTP DTO shape.
            var mapper=new ObjectMapper();result=mapper.readValue(mapper.writeValueAsBytes(result),CodingService.LocalResult.class);
            service.completeLocal(s.id,result);assertThat(done.await(5,TimeUnit.SECONDS)).isTrue();
        } finally {release.countDown();}
    }
    @Test void mutationReceiptCannotBeUsedForARead()throws Exception {
        var s=fresh();String client=id(),request=id();var ready=new CountDownLatch(1);
        runtime.action=(r,e,q)->{e.accept(Map.of("type","local_fs","requestId",request,"operation","read","arguments",Map.of("path","a.txt")));ready.countDown();q.poll(5,TimeUnit.SECONDS);};
        service.submit(s.id,turn(client,"react","allow"));assertThat(ready.await(5,TimeUnit.SECONDS)).isTrue();service.claimLocal(s.id,client,request);
        assertThatThrownBy(()->service.completeLocal(s.id,new CodingService.LocalResult(client,request,false,"failed",null,Map.of("effect","NO_EFFECT","phase","VALIDATING")))).isInstanceOf(IllegalArgumentException.class);
        assertThat(service.localRequests(s.id,client)).hasSize(1);
        service.completeLocal(s.id,new CodingService.LocalResult(client,request,false,"read failed"));
    }
}
