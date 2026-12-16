package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.List;

@RestController
@RequestMapping("/ai/coding/projects/{projectId}/best-of-k")
public class CodingBestOfKController {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private final CodingBestOfKService service;
    private final ObjectReader reader;

    public CodingBestOfKController(CodingBestOfKService service, ObjectMapper json) {
        this.service = service;
        reader = json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    @PostMapping(value = "/rank", consumes = MediaType.APPLICATION_JSON_VALUE)
    public CodingBestOfKService.Result rank(@PathVariable String projectId, HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        try {
            return service.rank(projectId, reader.readTree(bytes));
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "候选请求格式错误");
        }
    }

    @GetMapping("/history")
    public List<CodingBestOfKService.Result> history(@PathVariable String projectId) throws IOException {
        try { return service.history(projectId); }
        catch (IllegalArgumentException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "项目编号无效"); }
    }
}
