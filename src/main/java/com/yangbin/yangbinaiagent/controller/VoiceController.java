package com.yangbin.yangbinaiagent.controller;

import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.voice.VoiceService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@RestController
@RequestMapping("/ai/voice")
public class VoiceController {
    private final VoiceService voiceService;

    public VoiceController(VoiceService voiceService) {
        this.voiceService = voiceService;
    }

    public record SpeakRequest(String text, String endpoint, String mode) {}

    @ModelAttribute
    public void guard(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        try {
            UserContext.current();
        } catch (IllegalStateException missing) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
    }

    @GetMapping("/capabilities")
    public Map<String, Object> capabilities() {
        return voiceService.capabilities();
    }

    @PostMapping("/speak")
    public Map<String, Object> speak(@RequestBody SpeakRequest req) {
        if (req == null) throw new IllegalArgumentException("Voice payload required");
        return voiceService.prepareSpeech(req.text(), req.endpoint(), req.mode());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> bad(IllegalArgumentException ex) {
        return Map.of("message", ex.getMessage() == null ? "Invalid voice request" : ex.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> disabled(IllegalStateException ex) {
        return Map.of("message", ex.getMessage() == null ? "语音网关未开启" : ex.getMessage());
    }
}
