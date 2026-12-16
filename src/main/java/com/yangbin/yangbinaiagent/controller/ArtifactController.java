package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.artifacts.ArtifactSanitizer.Kind;
import com.yangbin.yangbinaiagent.artifacts.ArtifactService;
import com.yangbin.yangbinaiagent.artifacts.ArtifactService.ArtifactRecord;
import com.yangbin.yangbinaiagent.artifacts.ArtifactService.DiffReport;
import com.yangbin.yangbinaiagent.security.UserContext;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/ai/artifacts")
public class ArtifactController {
    private final ArtifactService service;

    public ArtifactController(ArtifactService service) {
        this.service = service;
    }

    public record CreateRequest(String conversationId, String kind, String title, String content, String summary) {}
    public record RevisionRequest(String content, String summary) {}
    public record PatchRequest(String target, String replacement, String summary) {}

    @ModelAttribute
    public void guard(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        try {
            UserContext.current();
        } catch (IllegalStateException missing) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
    }

    @PostMapping
    public ArtifactRecord create(@RequestBody CreateRequest req) {
        if (req == null) throw new IllegalArgumentException("Artifact payload required");
        return service.create(req.conversationId(), Kind.parse(req.kind()), req.title(), req.content(), req.summary());
    }

    @GetMapping
    public List<ArtifactRecord> list(@RequestParam(value = "conversationId", required = false) String conversationId) {
        return service.list(conversationId);
    }

    @GetMapping("/{id}")
    public ArtifactRecord get(@PathVariable("id") String id) {
        return service.get(id);
    }

    @PostMapping("/{id}/revisions")
    public ArtifactRecord addRevision(@PathVariable("id") String id, @RequestBody RevisionRequest req) {
        if (req == null) throw new IllegalArgumentException("Revision payload required");
        return service.addRevision(id, req.content(), req.summary());
    }

    @PostMapping("/{id}/patch")
    public ArtifactRecord patchRevision(@PathVariable("id") String id, @RequestBody PatchRequest req) {
        if (req == null) throw new IllegalArgumentException("Patch payload required");
        return service.patchRevision(id, req.target(), req.replacement(), req.summary());
    }

    @GetMapping("/{id}/diff")
    public DiffReport diff(@PathVariable("id") String id,
                           @RequestParam(value = "from", required = false) Integer from,
                           @RequestParam(value = "to", required = false) Integer to) {
        return service.diff(id, from, to);
    }

    @GetMapping("/{id}/export")
    public ResponseEntity<byte[]> export(@PathVariable("id") String id) {
        String html = service.exportDocument(id);
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
                .header("Content-Disposition", "attachment; filename=\"artifact-" + id + ".html\"")
                .header("X-Content-Type-Options", "nosniff")
                .header("Cache-Control", "no-store")
                .contentLength(bytes.length)
                .body(bytes);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> badRequest(IllegalArgumentException ex) {
        return Map.of("message", ex.getMessage() == null ? "Invalid artifact request" : ex.getMessage());
    }

    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> notFound() {
        return Map.of("message", "Artifact 不存在或无权限访问");
    }
}
