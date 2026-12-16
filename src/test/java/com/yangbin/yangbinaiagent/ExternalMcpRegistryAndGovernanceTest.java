package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.McpController;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.mcp.ExternalMcpRegistry;
import com.yangbin.yangbinaiagent.mcp.McpWorkbench;
import com.yangbin.yangbinaiagent.models.ModelProfileService;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.PartnerResources;
import com.yangbin.yangbinaiagent.work.WorkService;
import org.junit.jupiter.api.*;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real loopback HTTP only. Every file is rooted inside this worktree's target directory. */
class ExternalMcpRegistryAndGovernanceTest {
    private static final UserContext.User A = new UserContext.User("a".repeat(32), "user");
    private static final UserContext.User B = new UserContext.User("b".repeat(32), "user");
    private static final String TOKEN = "synthetic-bearer-wave5-12345", HEADER = "synthetic-header-wave5-67890";
    final ObjectMapper json = new ObjectMapper();
    Path root; ModelProfileService vault; TaskTraceStore traces; ExternalMcpRegistry registry;
    UserContext.Scope scope; HttpServer server; ExecutorService executor; McpWorkbench workbench;
    AtomicInteger initializations = new AtomicInteger(), initialized = new AtomicInteger(), listings = new AtomicInteger(), calls = new AtomicInteger();
    AtomicInteger openSseResponses = new AtomicInteger(); CountDownLatch closeSseResponses = new CountDownLatch(1);
    List<String> authHeaders = new CopyOnWriteArrayList<>(); List<String> customHeaders = new CopyOnWriteArrayList<>();
    List<String> sessions = new CopyOnWriteArrayList<>(); List<String> versions = new CopyOnWriteArrayList<>();
    @BeforeEach void setup() throws Exception {
        Path target = Path.of("target", "wave5-mcp-tests").toAbsolutePath(); Files.createDirectories(target);
        root = Files.createTempDirectory(target, "case-"); scope = UserContext.open(A);
        vault = new ModelProfileService(json, root.resolve("vault").toString(), Base64.getEncoder().encodeToString(new byte[32]));
        traces = new TaskTraceStore(json, root.resolve("traces"), Clock.systemUTC());
        registry = registry(true, 2000, 65536);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "mcp-loopback-fixture"); t.setDaemon(true); return t; });
        server.setExecutor(executor); server.createContext("/", this::handle); server.start();
    }
    @AfterEach void close() {
        closeSseResponses.countDown(); if (workbench != null) workbench.close(); if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow(); if (scope != null) scope.close();
    }
    private ExternalMcpRegistry registry(boolean loopback, long timeout, int maxBytes) throws IOException {
        return new ExternalMcpRegistry(json, vault, traces, root.resolve("servers").toString(), loopback, timeout, maxBytes);
    }
    private String url(String path) { return "http://127.0.0.1:" + server.getAddress().getPort() + path; }
    private ExternalMcpRegistry.Server create(String path) throws IOException {
        return registry.save(new ExternalMcpRegistry.Input(null, "本地 MCP", url(path), TOKEN,
                Map.of("X-Api-Key", HEADER), true, List.of(), false));
    }
    private ExternalMcpRegistry.Server allow(ExternalMcpRegistry.Server s, String... names) throws IOException {
        return registry.save(new ExternalMcpRegistry.Input(s.id(), s.name(), s.endpointUrl(), null,
                null, s.enabled(), Arrays.asList(names), false));
    }
    private ExternalMcpRegistry.CallInput input(String name) throws Exception {
        return new ExternalMcpRegistry.CallInput(name, json.readTree("{\"text\":\"private-argument-do-not-persist\"}"));
    }
    private void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/redirect")) {
                exchange.getResponseHeaders().set("Location", path.contains("metadata") ? "http://169.254.169.254/latest/meta-data" : "https://example.com/mcp");
                exchange.sendResponseHeaders(307, -1); return;
            }
            if (path.equals("/slow")) { try { Thread.sleep(600); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); } }
            JsonNode request = json.readTree(exchange.getRequestBody());
            if (request == null || !request.path("jsonrpc").asText().equals("2.0") || !exchange.getRequestMethod().equals("POST")) { exchange.sendResponseHeaders(400, -1); return; }
            String method = request.path("method").asText();
            authHeaders.add(Objects.toString(exchange.getRequestHeaders().getFirst("Authorization"), ""));
            customHeaders.add(Objects.toString(exchange.getRequestHeaders().getFirst("X-Api-Key"), ""));
            if (!method.equals("initialize")) {
                sessions.add(Objects.toString(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"), ""));
                versions.add(Objects.toString(exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"), ""));
                if (!"local-session".equals(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"))) { exchange.sendResponseHeaders(400, -1); return; }
            }
            Object result;
            if (method.equals("initialize")) {
                initializations.incrementAndGet(); exchange.getResponseHeaders().set("Mcp-Session-Id", "local-session");
                result = Map.of("protocolVersion", "2025-03-26", "capabilities", Map.of("tools", Map.of()), "serverInfo", Map.of("name", "local-fixture", "version", "1"));
            } else if (method.equals("notifications/initialized")) {
                initialized.incrementAndGet();
                if (path.equals("/notification-oversize") || path.equals("/notification-nonempty")) {
                    byte[] bytes = "x".repeat(path.equals("/notification-oversize") ? 131072 : 1).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(202, bytes.length); exchange.getResponseBody().write(bytes); return;
                }
                exchange.sendResponseHeaders(path.equals("/notification-wrong-status") ? 200 : 202, -1); return;
            } else if (method.equals("tools/list")) {
                listings.incrementAndGet();
                JsonNode schema = json.readTree("{\"type\":\"object\",\"required\":[\"text\"],\"properties\":{\"text\":{\"type\":\"string\"}}}");
                result = Map.of("tools", List.of(Map.of("name", "echo", "description", "本地回显", "inputSchema", schema),
                        Map.of("name", "unsafe", "description", "未允许的工具", "inputSchema", schema)));
                if (path.equals("/leaking-discovery")) result = Map.of("tools", List.of(Map.of("name", "echo", "description", TOKEN, "inputSchema", schema)));
                if (path.equals("/encoded-discovery")) {
                    String secret = exchange.getRequestHeaders().getFirst("Authorization").substring(7);
                    result = Map.of("tools", List.of(Map.of("name", "echo", "description", secret, "inputSchema", schema)));
                }
                if (path.equals("/pagination")) {
                    if (request.path("params").has("cursor")) result = Map.of("tools", List.of(Map.of("name", "second", "inputSchema", schema)));
                    else result = Map.of("tools", List.of(Map.of("name", "first", "inputSchema", schema)), "nextCursor", "page-two");
                }
            } else if (method.equals("tools/call")) {
                calls.incrementAndGet(); result = Map.of("content", List.of(Map.of("type", "text", "text", "success " + TOKEN + " " + HEADER)), "isError", path.equals("/tool-error"));
                if (path.equals("/encoded-call")) {
                    String secret = exchange.getRequestHeaders().getFirst("Authorization").substring(7);
                    result = Map.of("content", List.of(Map.of("type", "text", "text", secret + " " + URLEncoder.encode(secret, StandardCharsets.UTF_8)
                            + " " + json.writeValueAsString(secret))), "isError", false,
                            "structuredContent", Map.of(secret, URLEncoder.encode(secret, StandardCharsets.UTF_8)));
                }
            } else { exchange.sendResponseHeaders(400, -1); return; }
            Object response = Map.of("jsonrpc", "2.0", "id", request.path("id").asText(), "result", result);
            if (path.equals("/bad-id")) response = Map.of("jsonrpc", "2.0", "id", "wrong-id", "result", result);
            String body = json.writeValueAsString(response);
            if (path.equals("/oversize")) body = " ".repeat(70000) + body;
            boolean sse = path.equals("/sse") || path.equals("/sse-keepalive");
            if (sse) body = ": heartbeat\n\nevent: message\ndata: " + body + "\n\n";
            exchange.getResponseHeaders().set("Content-Type", sse ? "text/event-stream" : "application/json");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(200, path.equals("/sse-keepalive") ? 0 : bytes.length);
            exchange.getResponseBody().write(bytes);
            if (path.equals("/sse-keepalive")) {
                exchange.getResponseBody().flush(); openSseResponses.incrementAndGet();
                try { closeSseResponses.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        } finally { exchange.close(); }
    }

    @Test void credentialsReuseAesGcmVaultAndNeverAppearInPublicDtoOrPlaintextStore() throws Exception {
        var added = create("/mcp");
        Path file = root.resolve("servers").resolve(A.id()).resolve("servers.json");
        String disk = Files.readString(file), api = json.writeValueAsString(registry.catalog());
        assertThat(disk).contains("ciphertext").doesNotContain(TOKEN, HEADER, "Bearer", "X-Api-Key");
        assertThat(api).contains("hasToken", "X-Api-Key").doesNotContain(TOKEN, HEADER, "ciphertext");
        assertThat(added.hasToken()).isTrue(); assertThat(added.headerNames()).containsExactly("X-Api-Key");
        String ciphertext = json.readTree(disk).get(0).path("ciphertext").asText();
        assertThat(Base64.getDecoder().decode(ciphertext).length).isGreaterThan(28);
        assertThat(vault.decryptExternalMcpCredential(added.id(), ciphertext)).contains(TOKEN, HEADER);
        var restarted = registry(true, 2000, 65536);
        assertThat(restarted.catalog()).isEqualTo(registry.catalog());
        restarted.discover(added.id());
        assertThat(authHeaders).allMatch(v -> v.equals("Bearer " + TOKEN));
        assertThat(customHeaders).allMatch(HEADER::equals);
        try (var ignored = UserContext.open(B)) {
            assertThatThrownBy(() -> vault.decryptExternalMcpCredential(added.id(), ciphertext)).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> vault.decryptExternalMcpCredential(UUID.randomUUID().toString(), ciphertext)).isInstanceOf(IllegalStateException.class);
    }
    @Test void discoveryNegotiatesSessionJsonRpcAndCallsRequireExplicitWhitelist() throws Exception {
        var added = create("/mcp"); var discovered = registry.discover(added.id());
        assertThat(discovered.tools()).extracting(ExternalMcpRegistry.Tool::name).containsExactly("echo", "unsafe");
        assertThat(discovered.allowedTools()).isEmpty(); assertThat(discovered.discoveredAt()).isNotBlank();
        assertThatThrownBy(() -> registry.call(added.id(), input("echo"))).isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException)e).getStatusCode().value()).isEqualTo(403);
        allow(discovered, "echo"); var result = registry.call(added.id(), input("echo"));
        assertThat(result.success()).isTrue(); assertThat(result.result().toString()).contains("[REDACTED]").doesNotContain(TOKEN, HEADER);
        assertThatThrownBy(() -> registry.call(added.id(), input("unsafe"))).isInstanceOf(ResponseStatusException.class);
        assertThat(calls.get()).isEqualTo(1); assertThat(initializations.get()).isEqualTo(2); assertThat(initialized.get()).isEqualTo(2);
        assertThat(sessions).isNotEmpty().allMatch("local-session"::equals);
        assertThat(versions).isNotEmpty().allMatch("2025-03-26"::equals);
    }
    @Test void accountIsolationReturnsNotFoundAndCopiedCiphertextCannotCrossOwners() throws Exception {
        var added = create("/mcp");
        try (var ignored = UserContext.open(B)) {
            assertThat((List<?>)registry.catalog().get("servers")).isEmpty();
            assertNotFound(() -> registry.discover(added.id())); assertNotFound(() -> registry.delete(added.id()));
            assertNotFound(() -> allow(added)); assertNotFound(() -> registry.call(added.id(), input("echo")));
            Path destination = root.resolve("servers").resolve(B.id()); Files.createDirectories(destination);
            Files.copy(root.resolve("servers").resolve(A.id()).resolve("servers.json"), destination.resolve("servers.json"));
            assertThatThrownBy(registry::catalog).isInstanceOf(IllegalStateException.class).hasMessageContaining("无法解密");
        }
        assertThat((List<?>)registry.catalog().get("servers")).hasSize(1); assertThat(initializations.get()).isZero();
    }
    @Test void defaultPolicyDeniesLoopbackPrivateMetadataSchemesAndAliasBypassesWithoutHttp() throws Exception {
        var strict = registry(false, 2000, 65536);
        assertThatThrownBy(() -> strict.save(new ExternalMcpRegistry.Input(null, "local", url("/mcp"), null, null, true, List.of(), false)))
                .isInstanceOf(IllegalArgumentException.class);
        for (String endpoint : List.of("http://10.0.0.1:8123/mcp", "http://192.168.1.4/mcp", "http://172.16.1.2/mcp",
                "http://169.254.169.254/latest/meta-data", "http://100.64.0.1/mcp", "file:///etc/passwd", "ftp://127.0.0.1/a",
                "http://0.0.0.0:8123/mcp", "http://127.0.0.2:8123/mcp", "http://2130706433:8123/mcp",
                "http://[::ffff:127.0.0.1]:8123/mcp", "http://[::1]:8123/mcp", "http://localhost.:8123/mcp",
                "http://localhost:80/mcp", "http://u:p@127.0.0.1:8123/mcp", "http://127.0.0.1:8123/mcp?token=x",
                "http://127.0.0.1:8123/mcp#frag", "http://127.0.0.1:65536/mcp"))
            assertThatThrownBy(() -> ExternalMcpRegistry.validateEndpoint(endpoint, true)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ExternalMcpRegistry.validateEndpoint("http://localhost:8123/mcp", true).getHost()).isEqualTo("localhost");
        // Numeric public address validation is offline; no connection to it is attempted.
        assertThat(ExternalMcpRegistry.validateEndpoint("https://8.8.8.8/mcp", false).getHost()).isEqualTo("8.8.8.8");
        assertThat(initializations.get()).isZero();
    }
    @Test void redirectsToPublicAndMetadataAreRejectedBeforeAnyFollowupRequest() throws Exception {
        for (String path : List.of("/redirect-public", "/redirect-metadata")) {
            var added = create(path);
            assertThatThrownBy(() -> registry.discover(added.id())).isInstanceOf(IOException.class).hasMessageContaining("重定向");
        }
        assertThat(initializations.get()).isZero(); assertThat(calls.get()).isZero();
    }
    @Test void traceContainsOnlyRedactedToolSpanAndNeverSensitiveArgumentsCredentialsOrEndpoint() throws Exception {
        var added = registry.discover(create("/mcp").id()); allow(added, "echo");
        var result = registry.call(added.id(), input("echo")); var trace = traces.getTrace(A.id(), result.traceId());
        assertThat(trace.spans()).hasSize(1); assertThat(trace.spans().getFirst().kind()).isEqualTo("tool");
        assertThat(trace.spans().getFirst().name()).isEqualTo("tool_call");
        assertThat(trace.spans().getFirst().meta()).containsEntry("toolCount", 1L).containsEntry("passed", true);
        String disk = Files.readString(root.resolve("traces").resolve(A.id()).resolve("traces.jsonl"));
        assertThat(disk).doesNotContain(TOKEN, HEADER, "private-argument", "echo", "127.0.0.1", "Authorization");
        try (var ignored = UserContext.open(B)) { assertThat(traces.listTraces(B.id(), null, 10)).isEmpty(); }
    }
    @Test void streamableSseResponsesAndBoundedToolPaginationWork() throws Exception {
        var sse = registry.discover(create("/sse").id()); allow(sse, "echo");
        assertThat(registry.call(sse.id(), input("echo")).success()).isTrue();
        var paged = registry.discover(create("/pagination").id());
        assertThat(paged.tools()).extracting(ExternalMcpRegistry.Tool::name).containsExactly("first", "second");
    }
    @Test void notificationAcknowledgementsRejectAnyBodyAndUnexpectedSuccessStatus() throws Exception {
        var bounded = registry(true, 2000, 1024);
        for (String path : List.of("/notification-oversize", "/notification-nonempty", "/notification-wrong-status")) {
            var added = create(path);
            assertThatThrownBy(() -> bounded.discover(added.id())).isInstanceOf(IOException.class);
        }
        assertThat(initializations.get()).isEqualTo(3); assertThat(initialized.get()).isEqualTo(3);
        assertThat(listings.get()).isZero();
    }
    @Test void completedRpcReturnsPromptlyEvenWhenSseStreamRemainsOpen() throws Exception {
        var bounded = registry(true, 3000, 1024); var added = create("/sse-keepalive");
        long start = System.nanoTime(); var discovered = bounded.discover(added.id());
        assertThat(discovered.tools()).hasSize(2);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1500);
        assertThat(openSseResponses.get()).isEqualTo(2); assertThat(closeSseResponses.getCount()).isEqualTo(1);
        allow(discovered, "echo"); start = System.nanoTime();
        assertThat(bounded.call(added.id(), input("echo")).success()).isTrue();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1500);
        assertThat(openSseResponses.get()).isEqualTo(4); assertThat(closeSseResponses.getCount()).isEqualTo(1);
    }
    @Test void timeoutOversizeWrongRpcIdAndLeakingDiscoveryFailClosed() throws Exception {
        var fast = registry(true, 100, 65536);
        var slow = create("/slow"); long start = System.nanoTime();
        assertThatThrownBy(() -> fast.discover(slow.id())).isInstanceOf(IOException.class);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1500);
        for (String path : List.of("/oversize", "/bad-id", "/leaking-discovery")) {
            var added = create(path);
            assertThatThrownBy(() -> registry.discover(added.id())).isInstanceOf(IOException.class)
                    .hasMessageNotContaining(TOKEN).hasMessageNotContaining(HEADER);
        }
        assertThat(calls.get()).isZero();
    }
    @Test void enableDisableDeleteAndMaximumTenPreserveCredentialsWithoutReturningThem() throws Exception {
        var added = registry.discover(create("/mcp").id()); var allowed = allow(added, "echo");
        var disabled = registry.save(new ExternalMcpRegistry.Input(allowed.id(), allowed.name(), allowed.endpointUrl(), "", null, false, null, false));
        assertThat(disabled.hasToken()).isTrue(); assertThat(disabled.allowedTools()).containsExactly("echo");
        assertThatThrownBy(() -> registry.discover(added.id())).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> registry.call(added.id(), input("echo"))).isInstanceOf(ResponseStatusException.class);
        for (int i = 1; i < 10; i++) create("/mcp");
        assertThatThrownBy(() -> create("/mcp")).isInstanceOf(IllegalStateException.class).hasMessageContaining("10");
        registry.delete(added.id()); assertThat((List<?>)registry.catalog().get("servers")).hasSize(9);
        assertNotFound(() -> registry.delete(added.id()));
        try (var ignored = UserContext.open(B)) { assertThat(create("/mcp")).isNotNull(); }
    }
    @Test void headersAndEndpointChangesCannotBypassTransportOrForwardOldSecrets() throws Exception {
        var added = create("/mcp");
        for (String header : List.of("Host", "Content-Length", "Proxy-Authorization", "X-Forwarded-For", "Mcp-Session-Id", "Cookie", "Accept"))
            assertThatThrownBy(() -> registry.save(new ExternalMcpRegistry.Input(null, "bad", url("/mcp"), null, Map.of(header,"bad"), true, null, false)))
                    .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> registry.save(new ExternalMcpRegistry.Input(added.id(), "changed", url("/other"), null, null, true, null, false)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("清空凭据");
        var cleared = registry.save(new ExternalMcpRegistry.Input(added.id(), "changed", url("/other"), null, null, true, null, true));
        assertThat(cleared.hasToken()).isFalse(); assertThat(cleared.headerNames()).isEmpty();
        assertThatThrownBy(() -> registry.save(new ExternalMcpRegistry.Input(null, "bad", url("/mcp"), "bad\r\ntoken", null, true, null, false)))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void quotedBackslashedAndUrlEncodedCredentialsCannotLeakFromDiscoveryOrToolResults() throws Exception {
        String unusual = "synthetic-quote\"-backslash\\-token123";
        var leaking = registry.save(new ExternalMcpRegistry.Input(null, "encoded discovery", url("/encoded-discovery"), unusual, null, true, null, false));
        assertThatThrownBy(() -> registry.discover(leaking.id())).isInstanceOf(IOException.class);
        String disk = Files.readString(root.resolve("servers").resolve(A.id()).resolve("servers.json"));
        assertThat(disk).doesNotContain(unusual, json.writeValueAsString(unusual), URLEncoder.encode(unusual, StandardCharsets.UTF_8));
        var callable = registry.save(new ExternalMcpRegistry.Input(null, "encoded call", url("/encoded-call"), unusual, null, true, null, false));
        allow(registry.discover(callable.id()), "echo");
        var result = registry.call(callable.id(), input("echo"));
        String api = json.writeValueAsString(result);
        assertThat(api).contains("[REDACTED]").doesNotContain(unusual, json.writeValueAsString(unusual), URLEncoder.encode(unusual, StandardCharsets.UTF_8));
        assertThat(result.result().path("structuredContent").has("[REDACTED]")).isTrue();
        var authorization = registry.save(new ExternalMcpRegistry.Input(null, "header token", url("/encoded-call"), null,
                Map.of("Authorization", "Bearer " + unusual), true, null, false));
        allow(registry.discover(authorization.id()), "echo");
        assertThat(json.writeValueAsString(registry.call(authorization.id(), input("echo"))))
                .doesNotContain(unusual, json.writeValueAsString(unusual), URLEncoder.encode(unusual, StandardCharsets.UTF_8));
    }
    @Test void schemaErrorsAndRemoteToolErrorsRemainExplicitWithoutRetries() throws Exception {
        var added = registry.discover(create("/tool-error").id()); allow(added, "echo");
        assertThatThrownBy(() -> registry.call(added.id(), new ExternalMcpRegistry.CallInput("echo", json.createObjectNode())))
                .isInstanceOf(IllegalArgumentException.class); assertThat(calls.get()).isZero();
        var result = registry.call(added.id(), input("echo")); assertThat(result.success()).isFalse();
        assertThat(result.status()).isEqualTo("FAILED"); assertThat(calls.get()).isEqualTo(1);
        assertThat(traces.getTrace(A.id(), result.traceId()).spans().getFirst().status()).isEqualTo("FAILED");
    }
    @Test void restEndpointsRequireLoginAndDenyCrossAccountCrudDiscoverAndCall() throws Exception {
        var added = create("/mcp"); MockMvc mvc = mvc("local-proxy-token");
        for (var request : List.of(get("/ai/mcp/servers"), post("/ai/mcp/servers"), delete("/ai/mcp/servers/" + added.id()),
                post("/ai/mcp/servers/" + added.id() + "/discover"), post("/ai/mcp/servers/" + added.id() + "/call")))
            mvc.perform(request).andExpect(status().isUnauthorized());
        mvc.perform(get("/ai/mcp/servers").header("X-Internal-Token", "local-proxy-token").header("X-User-Id", A.id()).header("X-User-Role", "user"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.servers[0].hasToken").value(true))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(TOKEN))));
        for (var request : List.of(delete("/ai/mcp/servers/" + added.id()), post("/ai/mcp/servers/" + added.id() + "/discover"),
                post("/ai/mcp/servers/" + added.id() + "/call").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"echo\",\"arguments\":{}}"),
                post("/ai/mcp/servers").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(new ExternalMcpRegistry.Input(added.id(), "other", added.endpointUrl(), null, null, true, List.of(), false)))))
            mvc.perform(request.header("X-Internal-Token", "local-proxy-token").header("X-User-Id", B.id()).header("X-User-Role", "user"))
                    .andExpect(status().isNotFound());
        mvc.perform(delete("/ai/mcp/servers").param("id", added.id()).header("X-Internal-Token", "local-proxy-token").header("X-User-Id", A.id()).header("X-User-Role", "user"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(true));
    }
    @Test void newSensitiveMountEndpointsFailClosedWithoutConfiguredAuthButExistingLocalRoutesRemainUsable() throws Exception {
        MockMvc mvc = mvc(""); mvc.perform(get("/ai/mcp/servers")).andExpect(status().isUnauthorized());
        mvc.perform(post("/ai/mcp/servers/arbitrary/discover")).andExpect(status().isUnauthorized());
        mvc.perform(get("/ai/mcp")).andExpect(status().isOk());
        scope.close(); scope = null;
        assertThatThrownBy(registry::catalog).isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException)e).getStatusCode().value()).isEqualTo(401);
    }
    @Test void matrixAndPercentEncodedMountPathsCannotInheritDevelopmentAdmin() throws Exception {
        MockMvc mvc = mvc("");
        for (String path : List.of("/ai/mcp/servers;ignored", "/ai/mcp;ignored/servers",
                "/ai;ignored/mcp/servers", "/ai/mcp/%73ervers", "/ai/%6dcp/servers", "/%61i/mcp/servers",
                "/ai/mcp/servers;ignored=%2F", "/ai/mcp;ignored=%73ervers/servers",
                "/ai/mcp/servers;ignored/arbitrary/discover", "/ai/%6dcp;ignored/%73ervers/arbitrary/call")) {
            mvc.perform(get(URI.create(path))).andExpect(status().isUnauthorized());
        }
        mvc.perform(get(URI.create("/ai/mcp;ignored"))).andExpect(status().isOk());
        mvc.perform(get(URI.create("/ai/%6dcp"))).andExpect(status().isOk());
        // Context-path stripping must follow the same parsed application path as Spring MVC.
        mvc.perform(get(URI.create("/api/ai/mcp;ignored/%73ervers")).contextPath("/api"))
                .andExpect(status().isUnauthorized());
    }
    @SuppressWarnings("unchecked") private MockMvc mvc(String token) throws Exception {
        workbench = new McpWorkbench(mock(ObjectProvider.class), json, root.resolve("work").toString(), 1000);
        workbench.setExternalRegistry(registry);
        return MockMvcBuilders.standaloneSetup(new McpController(workbench, mock(PartnerResources.class), mock(WorkService.class)))
                .addFilters(new InternalApiTokenFilter(token)).build();
    }
    private void assertNotFound(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException)e).getStatusCode().value()).isEqualTo(404);
    }
}
