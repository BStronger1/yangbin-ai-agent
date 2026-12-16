package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.WorkDagNode;
import com.yangbin.yangbinaiagent.work.WorkDagTemplateRegistry;
import com.yangbin.yangbinaiagent.work.WorkDagBundleService;
import com.yangbin.yangbinaiagent.work.WorkDagBundleService.*;
import com.yangbin.yangbinaiagent.work.WorkDagDocumentExporter;
import com.yangbin.yangbinaiagent.work.WorkDagOrchestrator;
import com.yangbin.yangbinaiagent.work.WorkDagPlan;
import com.yangbin.yangbinaiagent.work.WorkDagRun;
import com.yangbin.yangbinaiagent.work.WorkDagMarkdownExporter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.Semaphore;

/** No caller-provided owner is accepted; identity is always bound by the authenticated proxy filter. */
@RestController
@RequestMapping("/ai/work")
public class WorkDagController {
    private final WorkDagOrchestrator orchestrator;
    private final WorkDagBundleService bundles;
    private final Semaphore subscriptions = new Semaphore(32);
    @org.springframework.beans.factory.annotation.Autowired
    public WorkDagController(WorkDagOrchestrator orchestrator, WorkDagBundleService bundles) {
        this.orchestrator = orchestrator;
        this.bundles = bundles;
    }
    public WorkDagController(WorkDagOrchestrator orchestrator) {
        this(orchestrator, new WorkDagBundleService());
    }

    public record Input(String requestId, String prompt, List<WorkDagNode> nodes, WorkDagPlan plan,
                        String templateId, Set<String> pauseAfterNodeIds) {
        public Input(String requestId, String prompt, List<WorkDagNode> nodes, WorkDagPlan plan) {
            this(requestId, prompt, nodes, plan, null, null);
        }
    }
    public record ReviewInput(String nodeId, String editedOutput, String decisionNote, Boolean approve) {}
    public record BundleRequest(String name, String description, List<VisualNodeSpec> nodes) {}

    @PostMapping("/dag/bundles/validate")
    public ValidationSummary validateBundle(@RequestBody BundleRequest req) {
        owner();
        if (req == null) throw new IllegalArgumentException("请提供工作流编排");
        return bundles.validate(req.name(), req.description(), req.nodes());
    }

    @PostMapping("/dag/bundles/export")
    public WorkflowBundle exportBundle(@RequestBody BundleRequest req) {
        owner();
        if (req == null) throw new IllegalArgumentException("请提供工作流编排");
        return bundles.exportBundle(req.name(), req.description(), req.nodes());
    }

    @PostMapping("/dag/bundles/import")
    public Map<String, Object> importBundle(@RequestBody WorkflowBundle bundle) {
        owner();
        WorkflowBundle verified = bundles.importBundle(bundle);
        WorkDagPlan plan = bundles.toPlan(verified.nodes());
        return Map.of("bundle", verified, "plan", plan);
    }

    @PostMapping({"/runs/{runId}/resume", "/dag/runs/{runId}/resume"})
    public WorkDagRun resume(@PathVariable String runId, @RequestBody ReviewInput input) throws IOException {
        String owner = owner();
        if (input.approve() == null || input.nodeId() == null) throw new IllegalArgumentException("请选择检查点和审批结果");
        return orchestrator.resumeAfterHumanReview(owner, runId, input.nodeId(), input.editedOutput(), input.decisionNote(), input.approve());
    }

    @PostMapping("/dag/runs") public WorkDagRun submit(@RequestBody Input input) throws IOException {
        String owner = owner();
        if (input == null) throw new IllegalArgumentException("请输入 DAG 任务");
        if (input.nodes() != null && input.plan() != null) throw new IllegalArgumentException("nodes 与 plan 不能同时提交");
        if (input.templateId() != null && (input.plan() != null || input.nodes() != null || input.pauseAfterNodeIds() != null)
                || input.plan() != null && input.pauseAfterNodeIds() != null)
            throw new IllegalArgumentException("预设模板、自定义计划与独立节点配置不可混用");
        WorkDagPlan plan = input.plan();
        if (plan == null && (input.nodes() != null || input.pauseAfterNodeIds() != null)) {
            List<WorkDagNode> nodes = input.nodes() == null ? WorkDagPlan.standard().nodes() : input.nodes();
            plan = WorkDagTemplateRegistry.custom(nodes, input.pauseAfterNodeIds());
        }
        if (plan == null) plan = WorkDagTemplateRegistry.resolve(input.templateId());
        return orchestrator.submit(owner, input.requestId(), input.prompt(), plan);
    }
    @GetMapping("/dag/runs") public List<WorkDagRun> list() throws IOException { return orchestrator.list(owner()); }
    @GetMapping("/dag/runs/{runId}") public WorkDagRun get(@PathVariable String runId) throws IOException {
        return orchestrator.get(owner(), runId);
    }
    @GetMapping(value = "/dag/runs/{runId}/events", produces = "text/event-stream;charset=UTF-8")
    public ResponseEntity<Flux<ServerSentEvent<Object>>> eventStream(@PathVariable String runId) throws IOException {
        // MVC's reactive SSE adapter ignores produces' charset unless the actual response declares it.
        return ResponseEntity.ok().contentType(new MediaType("text", "event-stream", StandardCharsets.UTF_8))
                .header("Cache-Control", "no-store").header("X-Accel-Buffering", "no")
                .body(events(runId));
    }
    public Flux<ServerSentEvent<Object>> events(String runId) throws IOException {
        var events = orchestrator.events(owner(), runId);
        return Flux.defer(() -> {
            if (!subscriptions.tryAcquire()) return Flux.error(new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS, "DAG 订阅连接已满，请稍后刷新"));
            return events.map(event -> {
                        var frame = ServerSentEvent.builder(event.data()).event(event.event());
                        if (event.data() instanceof WorkDagOrchestrator.DagState state) frame.id(Long.toString(state.seq()));
                        return frame.build();
                    })
                    .takeUntil(event -> "done".equals(event.event()))
                    .take(Duration.ofMinutes(5))
                    .doFinally(signal -> subscriptions.release());
        });
    }
    public int activeEventSubscriptions() { return 32 - subscriptions.availablePermits(); }

    @GetMapping("/dag/runs/{runId}/export")
    public ResponseEntity<byte[]> exportReport(@PathVariable String runId,
                                                @RequestParam(defaultValue = "markdown") String format) throws IOException {
        WorkDagRun run = orchestrator.get(owner(), runId);
        if (format != null && !"markdown".equals(format)) throw new IllegalArgumentException("仅支持 markdown 报告格式");
        return attachment(run, "md");
    }
    @GetMapping("/runs/{runId}/export")
    public ResponseEntity<byte[]> exportDocument(@PathVariable String runId,
            @RequestParam(defaultValue = "md") String format) throws IOException {
        return attachment(orchestrator.get(owner(), runId), "markdown".equals(format) ? "md" : format);
    }
    private ResponseEntity<byte[]> attachment(WorkDagRun run, String format) throws IOException {
        String type;
        byte[] document;
        switch (format) {
            case "md" -> {
                type = "text/markdown;charset=UTF-8";
                document = WorkDagMarkdownExporter.render(run).getBytes(StandardCharsets.UTF_8);
            }
            case "docx" -> {
                type = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
                document = WorkDagDocumentExporter.docx(run);
            }
            case "pdf" -> { type = "application/pdf"; document = WorkDagDocumentExporter.pdf(run); }
            default -> throw new IllegalArgumentException("仅支持 md、docx、pdf 格式");
        }
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(type))
                .header("Content-Disposition", "attachment; filename=\"work-dag-" + run.runId() + "." + format + "\"")
                .header("X-Content-Type-Options", "nosniff").header("Cache-Control", "no-store")
                .contentLength(document.length).body(document);
    }
    @PostMapping("/dag/runs/{runId}/nodes/{nodeId}/retry") public WorkDagRun retry(@PathVariable String runId,
                                                                          @PathVariable String nodeId) throws IOException {
        return orchestrator.retry(owner(), runId, nodeId);
    }
    @PostMapping("/dag/runs/{runId}/cancel") public WorkDagRun cancel(@PathVariable String runId) throws IOException {
        return orchestrator.cancel(owner(), runId);
    }

    private static String owner() {
        try { return UserContext.current().id(); }
        catch (IllegalStateException missing) { throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录"); }
    }
    @ExceptionHandler(NoSuchElementException.class) public ResponseEntity<?> missing(NoSuchElementException ignored) {
        return ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON).body(Map.of("message", "DAG 任务不存在或不可访问"));
    }
    @ExceptionHandler(ResponseStatusException.class) public ResponseEntity<?> authentication(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON).body(Map.of("message",
                error.getStatusCode().value() == 401 ? "请先登录" : "DAG 订阅连接已满，请稍后刷新"));
    }
    @ExceptionHandler(IllegalArgumentException.class) public ResponseEntity<?> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(Map.of("message", error.getMessage() == null ? "DAG 参数无效" : error.getMessage()));
    }
    @ExceptionHandler(IllegalStateException.class) public ResponseEntity<?> conflict(IllegalStateException error) {
        return ResponseEntity.status(409).contentType(MediaType.APPLICATION_JSON).body(Map.of("message", error.getMessage() == null ? "DAG 当前状态不允许此操作" : error.getMessage()));
    }
    @ExceptionHandler(IOException.class) public ResponseEntity<?> unavailable(IOException ignored) {
        return ResponseEntity.status(503).contentType(MediaType.APPLICATION_JSON).body(Map.of("message", "DAG 快照暂不可用，请查询任务状态；不会自动重新执行。"));
    }
}
