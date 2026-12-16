package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.yangbin.yangbinaiagent.security.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;

@RestController
@RequestMapping("/ai/coding/projects/{projectId}/checkpoints")
public class CodingCheckpointController {
    private final CodingCheckpointService service;
    private final ObjectReader reader;

    public CodingCheckpointController(CodingCheckpointService service, ObjectMapper mapper) {
        this.service = service;
        reader = mapper.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    }
    private <T> T body(HttpServletRequest request, Class<T> type) throws IOException {
        try { UserContext.current(); }
        catch (IllegalStateException missing) { throw new ResponseStatusException(HttpStatus.UNAUTHORIZED); }
        int limit = 128 * 1024;
        byte[] bytes = request.getInputStream().readNBytes(limit + 1);
        if (bytes.length > limit) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        return reader.forType(type).readValue(bytes);
    }
    @PostMapping(consumes = "application/json")
    public CodingCheckpointService.Checkpoint save(@PathVariable String projectId, HttpServletRequest request) throws IOException {
        return service.saveCheckpoint(projectId, body(request, CodingCheckpointService.Save.class));
    }
    @PostMapping(value = "/{checkpointId}/fork", consumes = "application/json")
    public CodingCheckpointService.Checkpoint fork(@PathVariable String projectId, @PathVariable String checkpointId,
                                                   HttpServletRequest request) throws IOException {
        return service.forkFromCheckpoint(projectId, checkpointId, body(request, CodingCheckpointService.Fork.class));
    }
    @GetMapping("/{checkpointId}/lineage")
    public CodingCheckpointService.Lineage lineage(@PathVariable String projectId, @PathVariable String checkpointId) throws IOException {
        return service.listLineage(projectId, checkpointId);
    }
    @ExceptionHandler({IllegalArgumentException.class, JsonProcessingException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public void invalidInput() {}

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public void unavailable() {}
}
