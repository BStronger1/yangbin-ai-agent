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
@RequestMapping(value = "/ai/coding/projects/{projectId}/hunks", consumes = "application/json")
public class CodingHunkController {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private final HunkDiffService service;
    private final ObjectReader reader;

    public CodingHunkController(HunkDiffService service, ObjectMapper mapper) {
        this.service = service;
        reader = mapper.readerFor(HunkDiffService.Input.class).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }
    private HunkDiffService.Input input(HttpServletRequest request) throws IOException {
        try { UserContext.current(); }
        catch (IllegalStateException missing) { throw new ResponseStatusException(HttpStatus.UNAUTHORIZED); }
        byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        return reader.readValue(bytes);
    }
    @PostMapping("/parse")
    public HunkDiffService.Parsed parse(@PathVariable String projectId, HttpServletRequest request) throws IOException {
        return service.parse(projectId, input(request));
    }
    @PostMapping("/preview")
    public HunkDiffService.Preview preview(@PathVariable String projectId, HttpServletRequest request) throws IOException {
        return service.preview(projectId, input(request));
    }
    @ExceptionHandler({IllegalArgumentException.class, JsonProcessingException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public void invalidInput() {}

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public void unavailableCandidate() {}
}
