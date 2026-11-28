package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yangbin.yangbinaiagent.models.ModelProfileService;
import com.yangbin.yangbinaiagent.models.PrivateChatModels;
import com.yangbin.yangbinaiagent.router.RouterProperties;
import com.yangbin.yangbinaiagent.router.SmartRouterClient;
import com.yangbin.yangbinaiagent.router.SmartRouterService;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CanaryRouterTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UserContext.User CANARY = new UserContext.User("admin", "admin");
    private static final UserContext.User REGULAR = new UserContext.User("a".repeat(32), "user");

    @Test
    void canaryUsersParsingSanitizesAndDeduplicates() {
        var props = new RouterProperties();
        props.setShadowOnly(true);
        props.setCanaryUsers(" admin , user_01 ; invalid space , ../hack , admin ");
        assertThat(props.getCanaryUserIds()).containsExactly("admin", "user_01");
        assertThat(props.isCanaryUser("admin")).isTrue();
        assertThat(props.isCanaryUser("user_01")).isTrue();
        assertThat(props.isCanaryUser("other")).isFalse();
        assertThat(props.effectiveShadowOnly("admin")).isFalse();
        assertThat(props.effectiveShadowOnly("other")).isTrue();
        assertThat(props.effectiveShadowOnly(null)).isTrue();
    }

    @Test
    void canaryAccountExecutesLiveTierWhileRegularAccountStaysShadowOnly() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/route", ex -> {
            byte[] body = ("{\"intent\":\"general_chat_qa\",\"raw_model_id\":\"deepseek-v4.1-flash-1017\","
                    + "\"chosen_model\":\"deepseek-v4.1-flash-1017\",\"tier\":\"flash\",\"route_confidence\":0.95,"
                    + "\"joint_confidence\":0.92,\"router_latency_ms\":22.0,\"budget_mode\":\"balanced\","
                    + "\"estimated_saving_pct\":57.1,\"promoted\":false,"
                    + "\"candidate_probs\":{\"Qwen/Qwen3-4B\":0.04,\"deepseek-v4.1-flash-1017\":0.92,\"deepseek-v4-pro-0813\":0.03,\"abstain\":0.01},"
                    + "\"fallback_reason\":null}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            var props = new RouterProperties();
            props.setEnabled(true);
            props.setShadowOnly(true);
            props.setCanaryUsers("admin");
            props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            props.setTimeoutMs(2000);
            var flashTier = new RouterProperties.Tier();
            flashTier.setModel("deepseek-v4.1-flash-1017");
            flashTier.setBaseUrl("https://api.example.test/v1");
            flashTier.setApiKey("fixture-key");
            props.getTiers().put("flash", flashTier);

            ChatModel defaultModel = p -> new ChatResponse(List.of(new Generation(new AssistantMessage("default"))));
            ChatModel routedModel = p -> new ChatResponse(List.of(new Generation(new AssistantMessage("routed-flash"))));
            PrivateChatModels factory = mock(PrivateChatModels.class);
            when(factory.create(any(ModelProfileService.Resolved.class))).thenReturn(routedModel);

            try (var client = new SmartRouterClient(props, JSON)) {
                var service = new SmartRouterService(props, client, factory,
                        Clock.fixed(Instant.parse("2026-11-28T10:00:00Z"), ZoneOffset.UTC));

                // 1. Regular user stays strictly in shadow-only mode -> defaultModel untouched
                try (var scope = UserContext.open(REGULAR)) {
                    var out = service.route("你好", "chat", "balanced", defaultModel);
                    assertThat(out.model()).isSameAs(defaultModel);
                    assertThat(out.decision().shadowOnly()).isTrue();
                    assertThat(out.decision().applied()).isFalse();
                    var st = service.status();
                    assertThat(st.get("shadowOnly")).isEqualTo(true);
                    assertThat(st.get("canaryActive")).isEqualTo(false);
                    assertThat(st.get("canaryUserCount")).isEqualTo(1);
                    // Never leak canary user IDs in status payload
                    assertThat(JSON.writeValueAsString(st)).doesNotContain("admin");
                }

                // 2. Canary user executes live routed tier -> routedModel selected
                try (var scope = UserContext.open(CANARY)) {
                    var out = service.route("你好", "chat", "balanced", defaultModel);
                    assertThat(out.model()).isSameAs(routedModel);
                    assertThat(out.decision().shadowOnly()).isFalse();
                    assertThat(out.decision().applied()).isTrue();
                    assertThat(out.snapshot()).isNotNull();
                    assertThat(out.snapshot().model()).isEqualTo("deepseek-v4.1-flash-1017");
                    var st = service.status();
                    assertThat(st.get("shadowOnly")).isEqualTo(false);
                    assertThat(st.get("globalShadowOnly")).isEqualTo(true);
                    assertThat(st.get("canaryActive")).isEqualTo(true);
                    assertThat(st.get("shadowObservedCount")).isEqualTo(1L);
                    assertThat(st.get("canaryAppliedCount")).isEqualTo(1L);
                    assertThat(st.get("appliedCount")).isEqualTo(1L);
                }
            }
        } finally {
            server.stop(0);
        }
    }
}
