package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.yangbin.yangbinaiagent.router.RouterProperties;
import com.yangbin.yangbinaiagent.router.SmartRouterClient;
import org.junit.jupiter.api.*;
import java.net.InetSocketAddress;
import static org.assertj.core.api.Assertions.*;

/** Actual Java HTTP client contract against calibrated serving responses, no external traffic. */
class SmartRouterEuCompatibilityTest {
    final ObjectMapper json = new ObjectMapper();
    HttpServer server;
    SmartRouterClient client;
    ObjectNode body;

    @BeforeEach void setup() throws Exception {
        body = json.createObjectNode();
        body.put("intent", "general_chat_qa").put("raw_model_id", SmartRouterClient.MODELS.get(0))
            .put("chosen_model", SmartRouterClient.MODELS.get(2)).put("tier", "pro").put("promoted", true)
            .put("route_confidence", .9).put("joint_confidence", .9).put("router_latency_ms", 4)
            .put("budget_mode", "balanced").put("estimated_saving_pct", 25)
            .put("decoding_policy", "eu_decode").put("calibration_temperature", 4.0);
        body.putNull("fallback_reason");
        var raw = body.putObject("candidate_probs");
        var calibrated = body.putObject("calibrated_probs");
        for (String candidate : SmartRouterClient.MODELS) { raw.put(candidate, .25); calibrated.put(candidate, .25); }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/route", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = json.writeValueAsBytes(body);
            try { exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); }
            finally { exchange.close(); }
        });
        server.start();
        var properties = new RouterProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setTimeoutMs(5000);
        client = new SmartRouterClient(properties, json);
    }

    @AfterEach void close() { if (client != null) client.close(); if (server != null) server.stop(0); }

    @Test void acceptsEuPromotionThatLegacyThresholdWouldReject() throws Exception {
        assertThat(client.route("fixture", "balanced").tier()).isEqualTo("pro");
    }

    @Test void euCanSelectCheaperModelWithoutClaimingPromotion() throws Exception {
        body.put("raw_model_id", SmartRouterClient.MODELS.get(2)).put("chosen_model", SmartRouterClient.MODELS.get(0))
            .put("tier", "local").put("promoted", false);
        assertThat(client.route("fixture", "balanced").tier()).isEqualTo("local");
    }

    @Test void acceptsExactNonuniformTemperatureScalingAndRejectsUnscaledValues() throws Exception {
        double temperature = 4.18340745390001;
        double[] probabilities = {.60, .25, .14, .01};
        double total = 0;
        for (double value : probabilities) total += Math.pow(value, 1.0 / temperature);
        body.put("calibration_temperature", temperature);
        var raw = (ObjectNode)body.path("candidate_probs");
        var calibrated = (ObjectNode)body.path("calibrated_probs");
        for (int i = 0; i < probabilities.length; i++) {
            String candidate = SmartRouterClient.MODELS.get(i);
            raw.put(candidate, probabilities[i]);
            calibrated.put(candidate, Math.pow(probabilities[i], 1.0 / temperature) / total);
        }
        assertThat(client.route("fixture", "balanced").tier()).isEqualTo("pro");
        for (int i = 0; i < probabilities.length; i++) calibrated.put(SmartRouterClient.MODELS.get(i), probabilities[i]);
        rejected();
    }

    @Test void preservesBothAbstainSafetyCases() throws Exception {
        body.put("intent", "out_of_scope_or_unsafe");
        rejected();
        body.put("chosen_model", "abstain").put("tier", "abstain").put("promoted", false);
        body.putObject("calibrated_probs");
        assertThat(client.route("fixture", "balanced").tier()).isEqualTo("abstain");
        body.put("intent", "general_chat_qa").put("raw_model_id", "abstain");
        assertThat(client.route("fixture", "balanced").tier()).isEqualTo("abstain");
        body.put("chosen_model", SmartRouterClient.MODELS.get(2)).put("tier", "pro");
        rejected();
    }

    @Test void rejectsUnknownPolicyMissingTemperatureAndIncorrectCalibration() {
        body.put("decoding_policy", "unrecognized"); rejected();
        body.put("decoding_policy", "eu_decode").remove("calibration_temperature"); rejected();
        body.put("calibration_temperature", 0); rejected();
        body.put("calibration_temperature", 4);
        ((ObjectNode)body.path("calibrated_probs")).put("abstain", .5); rejected();
    }

    @Test void keepsLegacyThresholdContractWhenPolicyAbsentOrExplicit() throws Exception {
        body.remove("decoding_policy"); rejected();
        body.put("chosen_model", SmartRouterClient.MODELS.get(0)).put("tier", "local").put("promoted", false);
        assertThat(client.route("fixture", "balanced").tier()).isEqualTo("local");
        body.put("decoding_policy", "threshold");
        assertThat(client.route("fixture", "balanced").tier()).isEqualTo("local");
    }

    void rejected() {
        assertThatThrownBy(() -> client.route("fixture", "balanced"))
            .isInstanceOf(SmartRouterClient.Failure.class).hasMessage("invalid_schema");
    }
}
