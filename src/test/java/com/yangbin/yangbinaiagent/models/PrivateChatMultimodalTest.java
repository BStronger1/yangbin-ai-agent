package com.yangbin.yangbinaiagent.models;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.MimeTypeUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Real Spring AI transports against loopback only; helpers are reusable by VisionMultimodalTest. */
public class PrivateChatMultimodalTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "fixture-\\key-\"quoted\"-multimodal";
    private static final String QUESTION = "请描述这张图片中的颜色。";
    private static final String PNG_BASE64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/l9sAAAAASUVORK5CYII=";
    private static final byte[] PNG = Base64.getDecoder().decode(PNG_BASE64);

    @TempDir Path profileDirectory;

    @Test void knownVisionFamiliesAndUnknownTextModelsStayConservative() {
        for (String model : List.of("gpt-4o", "gpt-4o-mini", "gpt-4.1", "gpt-5.4", "gpt-6-astra",
                "o3", "o3-pro", "o4-mini", "claude-3-5-sonnet-20241022", "claude-3-7-sonnet-latest",
                "claude-sonnet-4-6", "claude-opus-4-6", "claude-haiku-4-5", "qwen2.5-vl-72b-instruct",
                "qwen3-vl-8b-instruct", "kimi-vl-a3b-thinking", "kimi-k2.5", "kimi-k2.6", "kimi-k3",
                "glm-4v-plus", "gemini-2.5-pro", "llava-1.5-7b", "InternVL2-8B", "minicpm-v2.6",
                "Qwen/Qwen2.5-VL-72B-Instruct", "openai/gpt-4o", "anthropic/claude-sonnet-4-6",
                "google/gemini-2.5-pro", "OpenGVLab/InternVL3-8B", "openbmb/MiniCPM-V-2_6")) {
            assertThat(ModelReasoning.visionSupported("openai-compatible", model)).as(model).isTrue();
        }
        for (String model : List.of("deepseek-chat", "deepseek-reasoner", "deepseek-flash", "deepseek-v4-pro",
                "deepseek-v4.1-flash-1017", "deepseek-v4-pro-0813", "qwen3-4b", "qwen2.5-coder-32b-instruct",
                "kimi-k2", "kimi-k2.7-code-highspeed", "gpt-3.5-turbo", "Qwen/Qwen3-4B",
                "deepseek-ai/deepseek-v4-pro", "vendor/unknown", "unknown", "")) {
            assertThat(ModelReasoning.visionSupported("openai-compatible", model)).as(model).isFalse();
        }
        assertThat(ModelReasoning.visionSupported(null, null)).isFalse();
    }

    @Test void explicitCapabilitiesAndInputModalitiesOverrideModelNames() throws Exception {
        assertThat(ModelReasoning.visionSupported("openai", "gpt-4o",
                JSON.readTree("{\"capabilities\":{\"vision\":false},\"modalities\":[\"text\",\"image\"]}"))).isFalse();
        assertThat(ModelReasoning.visionSupported("openai-compatible", "custom-model",
                JSON.readTree("{\"capabilities\":{\"vision\":true}}"))).isTrue();
        assertThat(ModelReasoning.visionSupported("anthropic", "claude-sonnet-4-6",
                JSON.readTree("{\"capabilities\":{\"vision\":{\"supported\":false}}}"))).isFalse();
        for (String metadata : List.of("{\"modalities\":[\"text\",\"image\"]}",
                "{\"modalities\":{\"input\":[\"image\"],\"output\":[\"text\"]}}",
                "{\"input_modalities\":[\"text\",\"image\"]}",
                "{\"architecture\":{\"input_modalities\":[\"text\",\"image\"]}}")) {
            assertThat(ModelReasoning.visionSupported("openai-compatible", "custom-model", JSON.readTree(metadata)))
                    .as(metadata).isTrue();
        }
        assertThat(ModelReasoning.visionSupported("openai", "gpt-4o",
                JSON.readTree("{\"modalities\":[\"text\"]}"))).isFalse();
        assertThat(ModelReasoning.visionSupported("openai", "gpt-4o",
                JSON.readTree("{\"input_modalities\":[\"text\"],\"modalities\":{\"output\":[\"image\"]}}"))).isFalse();
        assertThat(ModelReasoning.visionSupported("openai-compatible", "unknown",
                JSON.readTree("{\"modalities\":{\"output\":[\"image\"]}}"))).isFalse();
    }

    @Test void legacyProfileConstructorsExposeVisionWithoutChangingOtherCapabilities() throws Exception {
        var compact = new ModelProfileService.Profile("id", "name", "openai", "url", "gpt-4o", true);
        var full = new ModelProfileService.Profile("id", "name", "openai", "url", "gpt-6-astra", true,
                "connection", List.of("high"), false, "coding unavailable");
        assertThat(compact.visionSupported()).isTrue();
        assertThat(full.visionSupported()).isTrue();
        assertThat(full.codingSupported()).isFalse();
        assertThat(full.reasoningEfforts()).containsExactly("high");
        assertThat(JSON.readTree(JSON.writeValueAsBytes(full)).path("visionSupported").asBoolean()).isTrue();
        assertThat(new ModelDiscovery.Discovered("gpt-4o", "name", List.of()).visionSupported()).isTrue();
    }

    @Test void catalogExposesConfiguredSystemVisionAndLegacyConstructorsDefaultOff() throws Exception {
        try (var owner = UserContext.open(UserContext.ADMIN)) {
            var service = new ModelProfileService(JSON, profileDirectory.toString(), "");
            assertThat(service.catalog().systemVisionSupported()).isFalse();
            ReflectionTestUtils.setField(service, "systemVisionSupported", true);
            assertThat(service.catalog().systemVisionSupported()).isTrue();
            assertThat(JSON.readTree(JSON.writeValueAsBytes(service.catalog())).path("systemVisionSupported").asBoolean()).isTrue();
            assertThat(new ModelProfileService.Catalog(List.of(), "system", ModelProfileService.PROVIDERS)
                    .systemVisionSupported()).isFalse();
            assertThat(new ModelProfileService.Catalog(List.of(), "system", ModelProfileService.PROVIDERS,
                    List.of(), List.of(), true).systemVisionSupported()).isFalse();
        }
    }

    @Test void discoveryPersistsExplicitVisionAndResetsItWhenTheEndpointChanges() throws Exception {
        var listing = Map.of("data", List.of(
                Map.of("id", "gpt-4o", "capabilities", Map.of("vision", false)),
                Map.of("id", "custom-vision", "modalities", List.of("text", "image")),
                Map.of("id", "custom-text", "modalities", List.of("text"))));
        try (var server = new Loopback(listing); var owner = UserContext.open(UserContext.ADMIN)) {
            var service = new ModelProfileService(JSON, profileDirectory.toString(), "");
            var manual = service.create(new ModelProfileService.Input("Manual", "openai", server.origin(), "gpt-4.1", KEY));
            assertThat(manual.visionSupported()).isTrue();
            assertThat(service.resolve(manual.id()).visionSupported()).isNull();
            var connection = service.createConnection(new ModelProfileService.ConnectionInput("Fixture", "openai-compatible", server.origin(), KEY))
                    .connections().getFirst();
            var discovered = service.discover(connection.id()).allProfiles();
            assertThat(byModel(discovered, "gpt-4o").visionSupported()).isFalse();
            var custom = byModel(discovered, "custom-vision");
            assertThat(custom.visionSupported()).isTrue();
            assertThat(byModel(discovered, "custom-text").visionSupported()).isFalse();
            assertThat(server.request().path()).isEqualTo("/models");
            assertThat(server.requestCount.get()).isEqualTo(1);
            service.selection(discovered.stream().map(ModelProfileService.Profile::id).toList());
            assertThat(service.resolve(byModel(discovered, "gpt-4o").id()).visionSupported()).isFalse();
            assertThat(service.resolve(custom.id()).visionSupported()).isTrue();
            assertThat(service.resolve(byModel(discovered, "custom-text").id()).visionSupported()).isFalse();

            var restored = new ModelProfileService(JSON, profileDirectory.toString(), "");
            assertThat(byModel(restored.catalog().allProfiles(), "gpt-4o").visionSupported()).isFalse();
            assertThat(byModel(restored.catalog().allProfiles(), "custom-vision").visionSupported()).isTrue();
            assertThat(restored.resolve(byModel(discovered, "gpt-4o").id()).visionSupported()).isFalse();
            assertThat(restored.resolve(custom.id()).visionSupported()).isTrue();
            assertThat(restored.update(custom.id(), new ModelProfileService.Input("Renamed", null, null,
                    custom.model(), null, connection.id())).visionSupported()).isTrue();
            restored.updateConnection(connection.id(), new ModelProfileService.ConnectionInput("Renamed", "openai-compatible", server.origin(), ""));
            assertThat(byModel(restored.catalog().allProfiles(), "custom-vision").visionSupported()).isTrue();
            restored.updateConnection(connection.id(), new ModelProfileService.ConnectionInput("Changed", "openai-compatible", server.origin() + "/other", ""));
            assertThat(byModel(restored.catalog().allProfiles(), "custom-vision").visionSupported()).isFalse();
            assertThat(byModel(restored.catalog().allProfiles(), "gpt-4o").visionSupported()).isTrue();
            assertThat(restored.resolve(custom.id()).visionSupported()).isNull();
        }
    }

    @Test void openAiImageBlocksSurviveReasoningAndResponseRedaction() throws Exception {
        assertOpenAiMultimodalContract();
    }

    @Test void anthropicImageBlocksSurviveReasoningAndResponseRedaction() throws Exception {
        assertAnthropicMultimodalContract();
    }

    public static void assertOpenAiMultimodalContract() throws Exception {
        var reply = Map.of("id", "completion", "object", "chat.completion", "created", 1, "model", "gpt-5.4",
                "choices", List.of(Map.of("index", 0, "message", Map.of("role", "assistant", "content", "看到了图片 " + KEY), "finish_reason", "stop")),
                "usage", Map.of("prompt_tokens", 12, "completion_tokens", 4, "total_tokens", 16));
        try (var server = new Loopback(reply)) {
            var user = imageMessage();
            var response = new PrivateChatModels().create(selected(server, "openai", "gpt-5.4"))
                    .call(new Prompt(user, OpenAiChatOptions.builder().maxTokens(128).build()));
            var request = server.request();
            assertTransport(request, server, "/gateway/chat/completions", "Bearer " + KEY);
            JsonNode body = JSON.readTree(request.bytes());
            assertThat(body.path("reasoning_effort").asText()).isEqualTo("high");
            assertThat(body.has("max_tokens")).isFalse();
            assertThat(body.path("max_completion_tokens").asInt()).isEqualTo(128);
            JsonNode content = body.path("messages").get(0).path("content");
            assertThat(content.isArray()).isTrue();
            assertThat(content.size()).isEqualTo(2);
            assertThat(block(content, "text").path("text").asText()).isEqualTo(QUESTION);
            String imageUrl = block(content, "image_url").path("image_url").path("url").asText();
            assertThat(imageUrl).isEqualTo("data:image/png;base64," + PNG_BASE64);
            assertThat(Base64.getDecoder().decode(imageUrl.substring(imageUrl.indexOf(',') + 1))).containsExactly(PNG);
            assertThat(user.getMedia()).hasSize(1);
            assertSafeResponse(response, 16);
        }
    }

    public static void assertAnthropicMultimodalContract() throws Exception {
        var reply = Map.of("id", "msg-multimodal", "type", "message", "role", "assistant", "model", "claude-sonnet-4-6",
                "content", List.of(Map.of("type", "text", "text", "看到了图片 " + KEY)), "stop_reason", "end_turn",
                "usage", Map.of("input_tokens", 10, "output_tokens", 5));
        try (var server = new Loopback(reply)) {
            var response = new PrivateChatModels().create(selected(server, "anthropic", "claude-sonnet-4-6"))
                    .call(new Prompt(imageMessage(), AnthropicChatOptions.builder().maxTokens(128).build()));
            var request = server.request();
            assertTransport(request, server, "/gateway/v1/messages", KEY);
            JsonNode body = JSON.readTree(request.bytes());
            assertThat(body.path("output_config").path("effort").asText()).isEqualTo("high");
            assertThat(body.path("max_tokens").asInt()).isEqualTo(128);
            JsonNode content = body.path("messages").get(0).path("content");
            assertThat(content.isArray()).isTrue();
            assertThat(content.size()).isEqualTo(2);
            assertThat(block(content, "text").path("text").asText()).isEqualTo(QUESTION);
            JsonNode source = block(content, "image").path("source");
            assertThat(source.path("type").asText()).isEqualTo("base64");
            assertThat(source.path("media_type").asText()).isEqualTo("image/png");
            assertThat(source.path("data").asText()).isEqualTo(PNG_BASE64);
            assertThat(Base64.getDecoder().decode(source.path("data").asText())).containsExactly(PNG);
            assertSafeResponse(response, 15);
        }
    }

    private static ModelProfileService.Profile byModel(List<ModelProfileService.Profile> profiles, String model) {
        return profiles.stream().filter(profile -> model.equals(profile.model())).findFirst().orElseThrow();
    }

    private static UserMessage imageMessage() {
        return UserMessage.builder().text(QUESTION).media(new Media(MimeTypeUtils.IMAGE_PNG, new ByteArrayResource(PNG))).build();
    }

    private static ModelProfileService.Resolved selected(Loopback server, String provider, String model) {
        return new ModelProfileService.Resolved(new ModelProfileService.Snapshot("multimodal", "fixture", provider,
                server.origin() + "/gateway", model, provider.equals("anthropic") ? "anthropic-messages" : "openai-completions", "high"), KEY, true);
    }

    private static JsonNode block(JsonNode content, String type) {
        for (JsonNode block : content) if (type.equals(block.path("type").asText())) return block;
        throw new AssertionError("Missing content block: " + type);
    }

    private static void assertTransport(Captured request, Loopback server, String path, String authorization) {
        assertThat(server.requestCount.get()).isEqualTo(1);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo(path);
        assertThat(request.authorization()).isEqualTo(authorization);
        assertThat(request.contentLength()).isEqualTo(Integer.toString(request.bytes().length));
    }

    private static void assertSafeResponse(ChatResponse response, int totalTokens) {
        assertThat(response.getResult().getOutput().getText()).isEqualTo("看到了图片 [REDACTED]").doesNotContain(KEY);
        assertThat(response.getMetadata().getUsage().getTotalTokens()).isEqualTo(totalTokens);
    }

    private record Captured(String method, String path, String authorization, String contentLength, byte[] bytes) {}

    private static final class Loopback implements AutoCloseable {
        private final HttpServer server;
        private final CompletableFuture<Captured> captured = new CompletableFuture<>();
        private final AtomicInteger requestCount = new AtomicInteger();

        private Loopback(Object reply) throws IOException {
            byte[] bytes = JSON.writeValueAsBytes(reply);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try {
                    byte[] request = exchange.getRequestBody().readAllBytes();
                    requestCount.incrementAndGet();
                    var headers = exchange.getRequestHeaders();
                    String authorization = headers.getFirst("Authorization");
                    if (authorization == null) authorization = headers.getFirst("x-api-key");
                    captured.complete(new Captured(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                            authorization, headers.getFirst("Content-Length"), request));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        private String origin() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        private Captured request() throws Exception { return captured.get(2, TimeUnit.SECONDS); }
        @Override public void close() { server.stop(0); }
    }
}
