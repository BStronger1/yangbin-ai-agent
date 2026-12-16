package com.yangbin.yangbinaiagent.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.yangbin.yangbinaiagent.eval.EvalStudioService;
import com.yangbin.yangbinaiagent.eval.EvalStudioService.*;
import com.yangbin.yangbinaiagent.security.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/ai/eval")
public class EvalStudioController {
    private static final JsonMapper INPUT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).build();
    private final EvalStudioService studio;
    public EvalStudioController(EvalStudioService studio) { this.studio = studio; }
    public record FreezeRequest(List<Sample> samples) {}
    public record AbRequest(String datasetId, Policy baselineConfig, Policy candidateConfig) {}

    // Run before request-body conversion, including malformed or empty POSTs.
    @ModelAttribute
    public void guard(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        try { UserContext.current(); }
        catch (IllegalStateException missing) { throw new ResponseStatusException(HttpStatus.UNAUTHORIZED); }
        if (!request.getParameterMap().isEmpty()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    @PostMapping("/datasets/freeze")
    public DatasetInfo freeze(@RequestBody(required=false) JsonNode body) throws JsonProcessingException {
        if (body == null || (body.isObject() && body.isEmpty())) return studio.freezeDataset(null).info();
        if (!body.path("samples").isArray() || body.path("samples").size() > EvalStudioService.MAX_SAMPLES)
            throw new IllegalArgumentException();
        return studio.freezeDataset(INPUT.treeToValue(body, FreezeRequest.class).samples()).info();
    }
    @GetMapping("/datasets") public List<DatasetInfo> datasets() { return studio.listDatasets(); }
    @GetMapping("/datasets/{id}") public EvalDataset dataset(@PathVariable("id") String id) { return studio.getDataset(id); }
    @PostMapping("/runs/ab")
    public EvalRun replay(@RequestBody JsonNode body) throws JsonProcessingException {
        if (!body.isObject()) throw new IllegalArgumentException();
        var input = INPUT.treeToValue(body, AbRequest.class);
        return studio.runAbReplay(input.datasetId(), input.baselineConfig(), input.candidateConfig());
    }
    @GetMapping("/runs") public List<RunInfo> runs() { return studio.listRuns(); }
    @GetMapping("/runs/{runId}") public EvalRun run(@PathVariable("runId") String id) { return studio.getRun(id); }

    @ExceptionHandler({IllegalArgumentException.class, JsonProcessingException.class, HttpMessageNotReadableException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST) public void invalid() {}
    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND) public void missing() {}
    @ExceptionHandler(ReplayTimeout.class)
    @ResponseStatus(HttpStatus.GATEWAY_TIMEOUT) public void timeout() {}
    @ExceptionHandler({ReplayUnavailable.class, IllegalStateException.class})
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE) public void unavailable() {}
}