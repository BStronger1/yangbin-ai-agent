package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.research.DeepResearchService;
import com.yangbin.yangbinaiagent.research.DeepResearchService.EvidenceInput;
import com.yangbin.yangbinaiagent.research.DeepResearchService.ResearchSession;
import com.yangbin.yangbinaiagent.security.UserContext;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/ai/research")
public class DeepResearchController {
    private final DeepResearchService service;

    public DeepResearchController(DeepResearchService service) {
        this.service = service;
    }

    public record CreateResearchRequest(String topic, List<String> subQueries, List<EvidenceInput> sources,
                                        String draftSynthesis, Integer maxDepth, Integer maxBranches) {}

    @ModelAttribute
    public void guard(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        try {
            UserContext.current();
        } catch (IllegalStateException missing) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
    }

    @PostMapping("/sessions")
    public ResearchSession create(@RequestBody CreateResearchRequest req) {
        if (req == null) throw new IllegalArgumentException("Research payload required");
        return service.runResearch(req.topic(), req.subQueries(), req.sources(), req.draftSynthesis(),
                req.maxDepth(), req.maxBranches());
    }

    @GetMapping("/sessions")
    public List<ResearchSession> list() {
        return service.list();
    }

    @GetMapping("/sessions/{id}")
    public ResearchSession get(@PathVariable("id") String id) {
        return service.get(id);
    }

    @GetMapping("/sessions/{id}/export")
    public ResponseEntity<byte[]> export(@PathVariable("id") String id,
                                         @RequestParam(value = "format", defaultValue = "md") String format) throws IOException {
        byte[] bytes = service.export(id, format);
        String mime = switch (format.toLowerCase()) {
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "pdf" -> "application/pdf";
            default -> "text/markdown;charset=UTF-8";
        };
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(mime))
                .header("Content-Disposition", "attachment; filename=\"research-" + id + "." + format + "\"")
                .header("X-Content-Type-Options", "nosniff")
                .header("Cache-Control", "no-store")
                .contentLength(bytes.length)
                .body(bytes);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> bad(IllegalArgumentException ex) {
        return Map.of("message", ex.getMessage() == null ? "Invalid research request" : ex.getMessage());
    }

    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> missing() {
        return Map.of("message", "深度研究会话不存在");
    }
}
