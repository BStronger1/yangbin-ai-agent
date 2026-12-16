package com.yangbin.yangbinaiagent.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.channel.ChannelGatewayService;
import com.yangbin.yangbinaiagent.channel.ChannelGatewayService.ChannelCardReply;
import com.yangbin.yangbinaiagent.channel.ChannelGatewayService.ChannelInboundEvent;
import com.yangbin.yangbinaiagent.channel.ChannelGatewayService.GatewayDisabledException;
import com.yangbin.yangbinaiagent.channel.ChannelGatewayService.UnauthorizedWebhookException;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@RestController
@RequestMapping("/ai/channels")
public class ChannelWebhookController {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ChannelGatewayService gateway;

    public ChannelWebhookController(ChannelGatewayService gateway) {
        this.gateway = gateway;
    }

    @ModelAttribute
    public void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @GetMapping("/capabilities")
    public Map<String, Object> capabilities() {
        return gateway.capabilities();
    }

    @PostMapping("/webhook/{platform}")
    public ChannelCardReply receiveWebhook(
            @PathVariable String platform,
            @RequestHeader(value = "X-Yangbin-Timestamp", defaultValue = "0") long timestampSec,
            @RequestHeader(value = "X-Yangbin-Nonce", defaultValue = "") String nonce,
            @RequestHeader(value = "X-Yangbin-Signature", defaultValue = "") String signature,
            @RequestBody String rawBody) {
        try {
            JsonNode root = JSON.readTree(rawBody == null || rawBody.isBlank() ? "{}" : rawBody);
            ChannelInboundEvent event = new ChannelInboundEvent(
                    platform,
                    root.path("threadId").asText("default-thread"),
                    root.path("actorId").asText("bot-user"),
                    root.path("text").asText("")
            );
            return gateway.handleSignedWebhook(platform, timestampSec, nonce, signature, rawBody, event);
        } catch (GatewayDisabledException disabled) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, disabled.getMessage());
        } catch (UnauthorizedWebhookException unauth) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, unauth.getMessage());
        } catch (IllegalArgumentException bad) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, bad.getMessage());
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed webhook payload");
        }
    }
}
