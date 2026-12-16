package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.coding.CodingService;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.*;

@RestController
@RequestMapping("/ai/coding")
public class CodingController {
    private final CodingService service;
    private final Semaphore subscriptions=new Semaphore(32);
    public CodingController(CodingService service){this.service=service;}
    public record Approval(boolean approved) {}
    @PostMapping(value="/images",consumes="multipart/form-data") public Object uploadImage(@RequestParam("file") org.springframework.web.multipart.MultipartFile file)throws Exception{return service.uploadImage(file);}
    @GetMapping("/images/{id}/content") public ResponseEntity<byte[]> imageContent(@PathVariable String id)throws Exception{
        var image=service.imageContent(id);return ResponseEntity.ok().header("X-Content-Type-Options","nosniff").header("Cache-Control","no-store")
            .contentType(org.springframework.http.MediaType.parseMediaType(image.ref().mime())).body(image.bytes());
    }
    @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class) public ResponseEntity<?> imageError(org.springframework.web.server.ResponseStatusException e){return ResponseEntity.status(e.getStatusCode()).body(Map.of("message",Objects.toString(e.getReason(),"截图不可用")));}
    @GetMapping("/capabilities") public Map<String,Object> capabilities(@RequestParam(required=false) String modelProfileId)throws Exception{return service.capabilities(modelProfileId);}
    @GetMapping("/projects") public Object projects()throws Exception{return service.projects();}
    @GetMapping(value="/projects/{projectId}/turns/{turnId}/events",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> turnEvents(@PathVariable String projectId,@PathVariable String turnId)throws Exception {
        var events=service.turnEvents(projectId,turnId); // Capture the authenticated owner before reactive dispatch.
        return Flux.defer(()->{
            if(!subscriptions.tryAcquire())return Flux.error(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"订阅连接已满，请稍后刷新"));
            return events.map(event->ServerSentEvent.builder(event.data()).event(event.event()).build())
                .takeUntil(event->"done".equals(event.event()))
                .take(Duration.ofMinutes(5))
                .doFinally(signal->subscriptions.release());
        });
    }
    @PostMapping("/projects/{projectId}/candidates/compare") public Object compareCandidates(@PathVariable String projectId,@RequestBody(required=false) CodingService.CandidateCompareInput input)throws Exception{return service.compareCandidates(projectId,input);}
    @GetMapping("/projects/{id}/recovery") public Object recovery(@PathVariable String id)throws Exception{return service.recovery(id);}
    @PostMapping("/projects/{id}/recovery/accept") public Object acceptRecovery(@PathVariable String id,@RequestBody CodingService.RecoveryAcceptance input)throws Exception{return service.acceptRecovery(id,input);}
    @PostMapping("/projects") public Object createProject(@RequestBody CodingService.ProjectInput input)throws Exception{return service.createProject(input);}
    @GetMapping("/projects/{id}/files") public Object files(@PathVariable String id)throws Exception{return service.files(id);}
    @GetMapping("/projects/{id}/file") public Object file(@PathVariable String id,@RequestParam String path)throws Exception{return service.file(id,path);}
    @PutMapping("/projects/{id}/file") public Object putFile(@PathVariable String id,@RequestBody CodingService.FileInput input)throws Exception{return service.putFile(id,input);}
    @GetMapping("/recent") public Object recent()throws Exception{return service.recent();}
    @GetMapping("/sessions/{id}/events") public Object events(@PathVariable String id,@RequestParam int after)throws Exception{return service.updates(id,after);}
    @GetMapping("/sessions") public Object sessions()throws Exception{return service.sessions();}
    @PostMapping("/sessions") public Object createSession(@RequestBody CodingService.SessionInput input)throws Exception{return service.createSession(input);}
    @GetMapping("/sessions/{id}") public Object session(@PathVariable String id)throws Exception{return service.session(id);}
    @PostMapping("/sessions/{id}/turns") public ResponseEntity<?> submit(@PathVariable String id,@RequestBody CodingService.TurnInput input)throws Exception{return ResponseEntity.accepted().body(service.submit(id,input));}
    @PostMapping("/sessions/{id}/approvals/{approvalId}") public Object approve(@PathVariable String id,@PathVariable String approvalId,@RequestBody Approval input)throws Exception{return service.approve(id,approvalId,input.approved());}
    @PostMapping("/sessions/{id}/cancel") public Object cancel(@PathVariable String id)throws Exception{return service.cancel(id);}
    @PostMapping("/sessions/{id}/children/{taskId}/cancel") public Object cancelChild(@PathVariable String id,@PathVariable String taskId)throws Exception{return service.cancelChild(id,taskId);}
    @GetMapping("/sessions/{id}/turns/{turnId}/artifacts/{artifactId}") public Object artifact(@PathVariable String id,@PathVariable String turnId,@PathVariable String artifactId)throws Exception{return service.teamArtifact(id,turnId,artifactId);}
    public record LocalClaim(String clientId,String requestId,int protocol) {}
    @GetMapping("/sessions/{id}/local-files") public Object localRequests(@PathVariable String id,@RequestHeader("X-Local-Client") String clientId)throws Exception{return service.localRequests(id,clientId);}
    @PostMapping("/sessions/{id}/local-files/claim") public Object claimLocal(@PathVariable String id,@RequestBody LocalClaim input)throws Exception{return service.claimLocal(id,input.clientId(),input.requestId(),input.protocol());}
    @GetMapping("/sessions/{id}/local-receipts") public Object localReceipts(@PathVariable String id,@RequestHeader(value="X-Local-Client",required=false) String device)throws Exception{return service.localReceiptList(id,device);}
    @PostMapping("/sessions/{id}/local-receipts") public Object reconcileLocal(@PathVariable String id,@RequestBody CodingService.LocalResult result)throws Exception{return Map.of("confirmed",service.observeLocal(id,result));}
    @GetMapping("/sessions/{id}/local-receipts/{operation}/candidate") public Object candidate(@PathVariable String id,@PathVariable String operation)throws Exception{return service.localCandidate(id,operation);}
    @PostMapping("/sessions/{id}/local-files/result") public Object completeLocal(@PathVariable String id,@RequestBody CodingService.LocalResult input)throws Exception{service.completeLocal(id,input);return Map.of("ok",true);}
    @GetMapping("/sessions/{id}/turns/{turnId}/applications") public Object applications(@PathVariable String id,@PathVariable String turnId)throws Exception{return service.applications(id,turnId);}
    @PostMapping("/sessions/{id}/turns/{turnId}/applications") public Object applyCandidate(@PathVariable String id,@PathVariable String turnId,@RequestBody CodingService.ApplyCandidate input)throws Exception{return service.applyCandidate(id,turnId,input);}
    @GetMapping("/sessions/{id}/turns/{turnId}/candidate") public Object serverCandidate(@PathVariable String id,@PathVariable String turnId)throws Exception{return service.candidate(id,turnId);}
    @GetMapping("/sessions/{id}/diff") public Object diff(@PathVariable String id)throws Exception{return service.diff(id);}
    @ExceptionHandler(IllegalArgumentException.class) public ResponseEntity<?> invalid(IllegalArgumentException e){return ResponseEntity.badRequest().body(Map.of("message",e.getMessage()));}
    @ExceptionHandler(IllegalStateException.class) public ResponseEntity<?> conflict(IllegalStateException e){return ResponseEntity.status(409).body(Map.of("message",e.getMessage()));}
    @ExceptionHandler(Exception.class) public ResponseEntity<?> error(Exception e){return ResponseEntity.status(503).body(Map.of("message","Coding Agent 服务暂不可用，请刷新查看已保存的任务状态。"));}
}
