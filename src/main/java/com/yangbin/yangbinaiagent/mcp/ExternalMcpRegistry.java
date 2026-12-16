package com.yangbin.yangbinaiagent.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.governance.TaskTraceStore;
import com.yangbin.yangbinaiagent.models.ModelEndpointPolicy;
import com.yangbin.yangbinaiagent.models.ModelProfileService;
import com.yangbin.yangbinaiagent.models.SecretRedactor;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** Owner-scoped MCP configuration; no credentials or tool arguments/results enter history or traces. */
@Service
public class ExternalMcpRegistry {
    public record Tool(String name, String description, JsonNode inputSchema) {}
    public record Server(String id, String name, String endpointUrl, boolean enabled, boolean hasToken,
                         List<String> headerNames, List<String> allowedTools, List<Tool> tools, String discoveredAt) {}
    public record Input(String id, String name, String endpointUrl, String bearerToken, Map<String,String> headers,
                        Boolean enabled, List<String> allowedTools, Boolean clearCredentials) {
        @Override public String toString() { return "ExternalMcpInput[credentials=REDACTED]"; }
    }
    public record CallInput(String name, JsonNode arguments) {
        @Override public String toString() { return "ExternalMcpCall[arguments=REDACTED]"; }
    }
    public record CallResult(String serverId, String name, boolean success, String status, JsonNode result,
                             long durationMs, String traceId) {}
    /** Closed public failure; cancellation/timeout after dispatch must never claim no remote effect. */
    public static final class CodingCallException extends IOException {
        private final String effect;
        public CodingCallException(boolean dispatched) {
            super("外部 MCP 调用失败或被安全策略拒绝；不会自动重试");
            effect = dispatched ? "UNKNOWN_EFFECT" : "NO_EFFECT";
        }
        public String effect() { return effect; }
    }
    public static final class Stored {
        public String id, name, endpointUrl, ciphertext, discoveredAt;
        public boolean enabled;
        public List<String> allowedTools = new ArrayList<>();
        public List<Tool> tools = new ArrayList<>();
        public Stored() {}
    }
    private record Credentials(String bearerToken, Map<String,String> headers) {
        @Override public String toString() { return "McpCredentials[REDACTED]"; }
    }
    private record Snapshot(Stored server, Credentials credentials) {}
    private static final int MAX_SERVERS = 10, MAX_TOOLS = 100, MAX_PAGES = 5;
    private static final long MAX_STORE_BYTES = 4L * 1024 * 1024;
    private static final Set<String> FORBIDDEN_HEADERS = Set.of("host", "content-length", "transfer-encoding",
            "connection", "cookie", "proxy-authorization", "proxy-connection", "upgrade", "accept", "content-type",
            "mcp-session-id", "mcp-protocol-version", "origin", "referer", "te", "trailer", "expect");
    private static final ScheduledExecutorService DEADLINES = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "external-mcp-deadline"); thread.setDaemon(true); return thread;
    });
    private final ObjectMapper json;
    private final ModelProfileService vault;
    private final TaskTraceStore traces;
    private final Path root;
    private final boolean allowLoopback;
    private final long timeoutMs;
    private final int maxResponseBytes;
    private final Semaphore inFlight = new Semaphore(4);

    public ExternalMcpRegistry(ObjectMapper json, ModelProfileService vault, TaskTraceStore traces,
            @Value("${app.mcp.servers-dir:tmp/mcp-servers}") String directory,
            @Value("${app.mcp.allow-loopback:false}") boolean allowLoopback,
            @Value("${app.mcp.external-timeout-ms:10000}") long timeoutMs,
            @Value("${app.mcp.max-response-bytes:1048576}") int maxResponseBytes) throws IOException {
        this.json = json; this.vault = vault; this.traces = traces;
        this.root = Path.of(directory).toAbsolutePath().normalize(); this.allowLoopback = allowLoopback;
        this.timeoutMs = Math.max(100, Math.min(30000, timeoutMs));
        this.maxResponseBytes = Math.max(1024, Math.min(2 * 1024 * 1024, maxResponseBytes));
        checkPath(root); Files.createDirectories(root); checkPath(root); privatePermissions(root, true);
    }

    public synchronized Map<String,Object> catalog() throws IOException {
        return Map.of("servers", read().stream().map(this::view).toList(), "maxServers", MAX_SERVERS,
                "allowLoopback", allowLoopback);
    }
    public synchronized Server save(Input input) throws IOException {
        owner(); if (input == null) throw new IllegalArgumentException("缺少 MCP 服务配置");
        List<Stored> all = read(); Stored previous = input.id() == null ? null : find(all, input.id());
        if (previous == null && all.size() >= MAX_SERVERS) throw new IllegalStateException("每个账号最多挂载10个外部 MCP 服务");
        Stored next = new Stored(); next.id = previous == null ? UUID.randomUUID().toString() : previous.id;
        next.name = bounded(input.name(), 80, "请输入1–80字服务名称");
        next.endpointUrl = validateEndpoint(input.endpointUrl(), allowLoopback).toASCIIString();
        next.enabled = input.enabled() != null ? input.enabled() : previous == null || previous.enabled;
        Credentials old = previous == null || Boolean.TRUE.equals(input.clearCredentials())
                ? new Credentials("", Map.of()) : credentials(previous);
        String token = input.bearerToken() == null || input.bearerToken().isBlank() ? old.bearerToken()
                : bounded(input.bearerToken(), 8192, "Token 格式无效");
        Map<String,String> headers = input.headers() == null ? old.headers() : validateHeaders(input.headers());
        if (!token.isEmpty() && headers.keySet().stream().anyMatch(h -> h.equalsIgnoreCase("Authorization")))
            throw new IllegalArgumentException("Bearer Token 与 Authorization Header 只能设置一个");
        // Endpoint changes must never silently forward an old credential to a different server.
        if (previous != null && !previous.endpointUrl.equals(next.endpointUrl)
                && (!old.bearerToken().isEmpty() || !old.headers().isEmpty()) && !Boolean.TRUE.equals(input.clearCredentials()))
            throw new IllegalArgumentException("修改端点前请清空凭据，再为新端点配置凭据");
        Credentials nextCredentials = new Credentials(token, headers);
        if (containsSecret(next.name, nextCredentials) || containsSecret(next.endpointUrl, nextCredentials))
            throw new IllegalArgumentException("服务名称或端点不得包含凭据，请仅通过凭据字段配置");
        next.ciphertext = vault.encryptExternalMcpCredential(next.id, json.writeValueAsString(nextCredentials));
        boolean sameEndpoint = previous != null && previous.endpointUrl.equals(next.endpointUrl);
        if (sameEndpoint) { next.tools = previous.tools; next.discoveredAt = previous.discoveredAt; }
        List<String> requested = input.allowedTools() == null ? sameEndpoint ? previous.allowedTools : List.of() : input.allowedTools();
        if (requested.size() > MAX_TOOLS) throw new IllegalArgumentException("允许工具数量超过上限");
        var allowed = new LinkedHashSet<String>();
        for (String name : requested) {
            if (!toolName(name) || next.tools.stream().noneMatch(t -> t.name().equals(name)))
                throw new IllegalArgumentException("仅可允许本次服务已发现的工具，请先发现工具");
            allowed.add(name);
        }
        next.allowedTools = List.copyOf(allowed);
        if (previous == null) all.add(next); else all.set(all.indexOf(previous), next);
        write(all); return view(next);
    }
    public synchronized void delete(String id) throws IOException {
        var all = read(); all.remove(find(all, id)); write(all);
    }
    public Server discover(String id) throws IOException {
        Snapshot snapshot = snapshot(id, true);
        if (!inFlight.tryAcquire()) throw new IllegalStateException("MCP 操作繁忙，请稍后重试");
        try (Session session = new Session(snapshot)) {
            session.initialize();
            var tools = new LinkedHashMap<String,Tool>(); Set<String> cursors = new HashSet<>(); String cursor = null;
            for (int page = 0; page < MAX_PAGES; page++) {
                JsonNode result = session.rpc("tools/list", cursor == null ? Map.of() : Map.of("cursor", cursor));
                if (!result.path("tools").isArray()) throw protocolError();
                for (JsonNode item : result.path("tools")) {
                    String name = item.path("name").asText("");
                    JsonNode schema = item.path("inputSchema");
                    if (!toolName(name) || !schema.isObject() || schema.toString().length() > 16000
                            || containsSecret(item.toString(), snapshot.credentials())) throw protocolError();
                    String description = item.path("description").asText("");
                    if (description.length() > 2000) description = description.substring(0, 2000);
                    if (tools.putIfAbsent(name, new Tool(name, description, schema.deepCopy())) != null) throw protocolError();
                    if (tools.size() > MAX_TOOLS) throw new IOException("MCP 工具数量超过100个上限");
                }
                cursor = result.path("nextCursor").asText("");
                if (cursor.isEmpty()) {
                    synchronized (this) {
                        var all = read(); Stored current = find(all, id); requireUnchanged(snapshot.server(), current);
                        current.tools = List.copyOf(tools.values()); current.discoveredAt = Instant.now().toString();
                        current.allowedTools = current.allowedTools.stream().filter(tools::containsKey).toList();
                        write(all); return view(current);
                    }
                }
                if (cursor.length() > 1024 || !cursors.add(cursor)) throw protocolError();
            }
            throw new IOException("MCP 工具发现分页超过上限");
        } finally { inFlight.release(); }
    }
    public CallResult call(String id, CallInput input) throws IOException { return callInternal(id, input, false); }
    /** The caller must restore its captured authenticated UserContext; no identity comes from tool input. */
    public Map<String,Object> callForCoding(String id, CallInput input) throws IOException {
        CallResult result = callInternal(id, input, true);
        String text = result.result().toString(); boolean truncated = text.length() > 12000;
        int end = Math.min(text.length(), 12000);
        if (end > 0 && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return Map.of("result", text.substring(0,end), "durationMs", result.durationMs(), "truncated", truncated,
                "success", result.success(), "serverId", id);
    }
    private CallResult callInternal(String id, CallInput input, boolean coding) throws IOException {
        String account = owner(); String traceId = UUID.randomUUID().toString(); long start = System.nanoTime();
        boolean success = false; boolean acquired = false; boolean dispatched = false;
        try {
            Snapshot snapshot = snapshot(id, true);
            if (input == null || !toolName(input.name())) throw new IllegalArgumentException("请输入有效工具名称");
            if (!snapshot.server().allowedTools.contains(input.name()))
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "工具不在当前服务的允许白名单内");
            Tool tool = snapshot.server().tools.stream().filter(t -> t.name().equals(input.name())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("工具未发现，请重新发现工具"));
            McpArguments.validate(tool.inputSchema(), input.arguments());
            if (!inFlight.tryAcquire()) throw new IllegalStateException("MCP 操作繁忙，请稍后重试");
            acquired = true;
            try (Session session = new Session(snapshot)) {
                session.initialize();
                // A concurrent disable, deletion, credential or whitelist change cancels the pending call.
                synchronized (this) { requireUnchanged(snapshot.server(), find(read(), id)); }
                if (Thread.currentThread().isInterrupted()) throw new IOException("MCP 请求已取消");
                dispatched = true;
                JsonNode result = session.rpc("tools/call", Map.of("name", input.name(), "arguments", input.arguments()));
                success = !result.path("isError").asBoolean(false);
                return new CallResult(id, input.name(), success, success ? "SUCCEEDED" : "FAILED",
                        coding ? redactCoding(redact(result, snapshot.credentials()), snapshot.server().endpointUrl) : redact(result, snapshot.credentials()), elapsed(start), traceId);
            }
        } catch (IOException | RuntimeException failure) {
            if (coding) throw new CodingCallException(dispatched);
            throw failure;
        } finally {
            if (acquired) inFlight.release();
            // Only closed-schema counters and status; even arbitrary remote tool names are excluded.
            traces.recordSpan(account, traceId, "tool", "tool_call", success ? "SUCCEEDED" : "FAILED", elapsed(start),
                    Map.of("toolCount", 1, "passed", success));
            traces.completeTaskTrace(account, traceId, success ? "SUCCEEDED" : "FAILED", "work");
        }
    }

    private synchronized Snapshot snapshot(String id, boolean enabled) throws IOException {
        Stored stored = find(read(), id);
        if (enabled && !stored.enabled) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "此 MCP 服务已停用");
        validateEndpoint(stored.endpointUrl, allowLoopback);
        return new Snapshot(stored, credentials(stored));
    }
    private void requireUnchanged(Stored snapshot, Stored current) throws IOException {
        if (!json.valueToTree(snapshot).equals(json.valueToTree(current)))
            throw new IllegalStateException("MCP 服务配置已变化，请重新操作");
    }
    private Server view(Stored stored) {
        Credentials credentials = credentials(stored);
        return new Server(stored.id, stored.name, stored.endpointUrl, stored.enabled, !credentials.bearerToken().isEmpty(),
                List.copyOf(credentials.headers().keySet()), List.copyOf(stored.allowedTools), List.copyOf(stored.tools), stored.discoveredAt);
    }
    private Credentials credentials(Stored stored) {
        try { return json.readValue(vault.decryptExternalMcpCredential(stored.id, stored.ciphertext), Credentials.class); }
        catch (Exception ignored) { throw new IllegalStateException("MCP 凭据无法解密，请检查主密钥或重新配置"); }
    }
    private static Map<String,String> validateHeaders(Map<String,String> input) {
        if (input.size() > 12) throw new IllegalArgumentException("自定义 Header 最多12项");
        Map<String,String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        input.forEach((name,value) -> {
            if (name == null || !name.matches("[A-Za-z][A-Za-z0-9-]{0,63}")
                    || FORBIDDEN_HEADERS.contains(name.toLowerCase(Locale.ROOT))
                    || name.toLowerCase(Locale.ROOT).startsWith("proxy-") || name.toLowerCase(Locale.ROOT).startsWith("x-forwarded-"))
                throw new IllegalArgumentException("Header 名称无效或受安全策略保护");
            if (headers.put(name, bounded(value, 8192, "Header 值无效")) != null)
                throw new IllegalArgumentException("Header 名称重复");
        });
        return Collections.unmodifiableMap(headers);
    }
    public static URI validateEndpoint(String raw, boolean allowLoopback) {
        if (raw == null || raw.isBlank() || raw.length() > 2048) throw new IllegalArgumentException("请输入有效 MCP HTTP(S) 端点");
        try {
            URI uri = URI.create(raw.strip());
            if (!Set.of("http", "https").contains(Objects.toString(uri.getScheme(), "")) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || uri.getPort() == 0 || uri.getPort() < -1 || uri.getPort() > 65535 || raw.contains("\\"))
                throw new IllegalArgumentException();
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            // Do not accept localhost aliases or IPv4-in-IPv6 forms as a loopback policy escape.
            if (host.endsWith(".") || host.contains(":")) throw new IllegalArgumentException();
            InetAddress[] addresses = resolve(host, allowLoopback);
            if (Arrays.stream(addresses).anyMatch(InetAddress::isLoopbackAddress) && uri.getPort() < 1024)
                throw new IllegalArgumentException();
            return uri;
        } catch (Exception ignored) {
            throw new IllegalArgumentException("MCP 端点被安全策略拒绝：仅允许 HTTP(S) 公网地址；回环须管理员开启且端口为1024–65535，禁止内网和云元数据地址");
        }
    }
    /** This resolver is also used by the socket connection manager, closing DNS rebinding races. */
    private static InetAddress[] resolve(String host, boolean allowLoopback) throws UnknownHostException {
        boolean loopbackName = host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1");
        if (loopbackName && !allowLoopback) throw new UnknownHostException("Loopback disabled");
        InetAddress[] addresses = host.equalsIgnoreCase("localhost")
                ? new InetAddress[]{InetAddress.getByAddress(new byte[]{127,0,0,1})} : InetAddress.getAllByName(host);
        if (addresses.length == 0) throw new UnknownHostException("Empty MCP host");
        for (InetAddress address : addresses) {
            if (loopbackName && allowLoopback && address.isLoopbackAddress()) continue;
            if (!ModelEndpointPolicy.publicAddress(address)) throw new UnknownHostException("Private MCP address denied");
        }
        return addresses;
    }

    private final class Session implements AutoCloseable {
        private final Snapshot snapshot;
        private final CloseableHttpClient client;
        private final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        private String sessionId, version = "2025-03-26";
        Session(Snapshot snapshot) {
            this.snapshot = snapshot;
            DnsResolver dns = new DnsResolver() {
                public InetAddress[] resolve(String host) throws UnknownHostException { return ExternalMcpRegistry.resolve(host, allowLoopback); }
                public String resolveCanonicalHostname(String host) throws UnknownHostException { resolve(host); return host; }
            };
            var manager = PoolingHttpClientConnectionManagerBuilder.create().setDnsResolver(dns)
                    .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofMilliseconds(timeoutMs))
                            .setSocketTimeout(Timeout.ofMilliseconds(timeoutMs)).build()).build();
            // No system properties, proxies, redirects, automatic retries, cookies, or ambient credentials.
            client = HttpClients.custom().setConnectionManager(manager).disableRedirectHandling()
                    .disableAutomaticRetries().disableCookieManagement().disableAuthCaching().build();
        }
        void initialize() throws IOException {
            JsonNode result = rpc("initialize", Map.of("protocolVersion", version, "capabilities", Map.of(),
                    "clientInfo", Map.of("name", "yangbin-mcp-workbench", "version", "0.6.0")));
            String negotiated = result.path("protocolVersion").asText("");
            if (!Set.of("2024-11-05", "2025-03-26", "2025-06-18").contains(negotiated)) throw protocolError();
            version = negotiated;
            if (!result.path("capabilities").has("tools")) throw new IOException("MCP 服务未声明工具能力");
            exchange("notifications/initialized", Map.of(), null);
        }
        JsonNode rpc(String method, Object params) throws IOException { return exchange(method, params, UUID.randomUUID().toString()); }
        private JsonNode exchange(String method, Object params, String id) throws IOException {
            if (Thread.currentThread().isInterrupted()) throw new IOException("MCP 请求已取消");
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) throw new IOException("MCP 请求超时，不会自动重试");
            var envelope = json.createObjectNode().put("jsonrpc", "2.0").put("method", method);
            envelope.set("params", json.valueToTree(params)); if (id != null) envelope.put("id", id);
            HttpPost request = new HttpPost(snapshot.server().endpointUrl);
            request.setConfig(RequestConfig.custom().setResponseTimeout(Timeout.ofMilliseconds(remaining))
                    .setConnectionRequestTimeout(Timeout.ofMilliseconds(remaining)).build());
            request.setHeader("Accept", "application/json, text/event-stream");
            request.setHeader("MCP-Protocol-Version", version);
            if (sessionId != null) request.setHeader("Mcp-Session-Id", sessionId);
            snapshot.credentials().headers().forEach(request::setHeader);
            if (!snapshot.credentials().bearerToken().isEmpty()) request.setHeader("Authorization", "Bearer " + snapshot.credentials().bearerToken());
            request.setEntity(new StringEntity(envelope.toString(), ContentType.APPLICATION_JSON));
            var abort = DEADLINES.schedule(request::cancel, remaining, TimeUnit.MILLISECONDS);
            Thread caller = Thread.currentThread();
            // Future.cancel(true) must abort a blocking socket read, not merely mark the host task cancelled.
            var interruption = DEADLINES.scheduleAtFixedRate(() -> { if (caller.isInterrupted()) request.cancel(); }, 10, 10, TimeUnit.MILLISECONDS);
            ClassicHttpResponse response = null;
            try {
                response = client.executeOpen(null, request, null);
                int status = response.getCode();
                if (status >= 300 && status < 400) throw new IOException("MCP 禁止重定向，端点必须直接响应");
                if (status < 200 || status >= 300) throw new IOException("MCP 服务拒绝请求，请检查配置与权限");
                if (method.equals("initialize") && response.getFirstHeader("Mcp-Session-Id") != null) {
                    String value = response.getFirstHeader("Mcp-Session-Id").getValue();
                    if (value == null || !value.matches("[\\x21-\\x7E]{1,256}")) throw protocolError();
                    sessionId = value;
                }
                if (id == null) {
                    if (status != 202 && status != 204) throw protocolError();
                    // Notifications are acknowledged without a response body. Read at most one byte,
                    // then abort in finally: HttpClient's handler API would silently drain arbitrary data.
                    if (response.getEntity() != null && response.getEntity().getContent().read() != -1) throw protocolError();
                    return json.nullNode();
                }
                if (response.getEntity() == null || response.getEntity().getContentLength() > maxResponseBytes) throw protocolError();
                String type = Objects.toString(response.getEntity().getContentType(), "").toLowerCase(Locale.ROOT);
                InputStream body = response.getEntity().getContent();
                JsonNode message;
                if (type.startsWith("text/event-stream")) message = readEvent(body, id);
                else if (type.startsWith("application/json")) {
                    byte[] bytes = body.readNBytes(maxResponseBytes + 1);
                    if (bytes.length > maxResponseBytes) throw new IOException("MCP 响应超过大小限制");
                    message = json.readTree(bytes);
                } else throw protocolError();
                if (message == null || !message.isObject() || !message.path("jsonrpc").asText().equals("2.0")
                        || !message.path("id").asText().equals(id) || message.has("error") || !message.has("result")
                        || !message.get("result").isObject()) throw protocolError();
                return message.get("result");
            } catch (IOException failure) {
                // Never leak a vendor response body, URL, credential, or transport exception cause.
                if ("MCP 禁止重定向，端点必须直接响应".equals(failure.getMessage())) throw failure;
                throw new IOException("MCP 请求失败、超时或响应不符合有界 JSON-RPC 协议；不会自动重试");
            } finally {
                // Cancel before close to prevent automatic entity draining. A complete SSE RPC response is
                // sufficient even if the stream stays open. The intentional abort may make close throw;
                // that cleanup exception must not replace a valid result or the original protocol failure.
                request.cancel();
                if (response != null) try { response.close(); } catch (IOException ignored) {}
                abort.cancel(false);
                interruption.cancel(false);
            }
        }
        private JsonNode readEvent(InputStream input, String id) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream(); StringBuilder data = new StringBuilder(); int read = 0, next;
            while ((next = input.read()) != -1) {
                if (++read > maxResponseBytes || System.nanoTime() >= deadline) throw protocolError();
                if (next != '\n') { line.write(next); continue; }
                String text = line.toString(StandardCharsets.UTF_8).replaceFirst("\\r$", ""); line.reset();
                if (text.isEmpty() && !data.isEmpty()) {
                    JsonNode event = json.readTree(data.toString()); data.setLength(0);
                    if (event != null && event.path("id").asText().equals(id)) return event;
                } else if (text.startsWith("data:")) {
                    if (!data.isEmpty()) data.append('\n'); data.append(text.substring(5).stripLeading());
                }
            }
            throw protocolError();
        }
        @Override public void close() throws IOException { client.close(); }
    }

    private static IOException protocolError() { return new IOException("MCP 响应协议无效或超过安全限制"); }
    private static boolean toolName(String name) { return name != null && name.matches("[A-Za-z0-9_][A-Za-z0-9_.:/-]{0,127}"); }
    private static String bounded(String text, int max, String error) {
        if (text == null || text.isBlank() || text.length() > max || text.chars().anyMatch(c -> c < 32 || c == 127))
            throw new IllegalArgumentException(error);
        return text.strip();
    }
    private static String owner() {
        try { return UserContext.current().id(); }
        catch (IllegalStateException ignored) { throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录"); }
    }
    private static Stored find(List<Stored> all, String id) {
        return all.stream().filter(s -> Objects.equals(s.id, id)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "MCP 服务不存在"));
    }
    private List<Stored> read() throws IOException {
        Path file = file(); checkPath(file);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return new ArrayList<>();
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_STORE_BYTES) throw new IOException("MCP 配置文件无效");
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            List<Stored> all = json.readValue(input, json.getTypeFactory().constructCollectionType(ArrayList.class, Stored.class));
            if (all == null || all.size() > MAX_SERVERS || all.stream().anyMatch(s -> s == null || s.id == null
                    || !s.id.matches("[a-f0-9-]{36}") || s.tools == null || s.allowedTools == null || s.tools.size() > MAX_TOOLS))
                throw new IOException("MCP 配置文件无效");
            return all;
        }
    }
    private Path file() { return root.resolve(owner()).resolve("servers.json"); }
    private void write(List<Stored> all) throws IOException {
        Path file = file(); checkPath(file); Files.createDirectories(file.getParent()); checkPath(file);
        privatePermissions(file.getParent(), true); Path temporary = Files.createTempFile(file.getParent(), ".servers-", ".tmp");
        try {
            byte[] bytes = json.writeValueAsBytes(all);
            if (bytes.length > MAX_STORE_BYTES) throw new IOException("MCP 配置总大小超过4MB上限");
            privatePermissions(temporary, false); Files.write(temporary, bytes); checkPath(file);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            privatePermissions(file, false);
        } finally { Files.deleteIfExists(temporary); }
    }
    private static void checkPath(Path path) throws IOException {
        Path current = path.getRoot();
        for (Path piece : path) {
            current = current.resolve(piece);
            if (Files.isSymbolicLink(current) || Files.exists(current, LinkOption.NOFOLLOW_LINKS)
                    && Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther())
                throw new IOException("MCP 配置路径不安全");
        }
    }
    private static void privatePermissions(Path path, boolean directory) throws IOException {
        try { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------")); }
        catch (UnsupportedOperationException ignored) { /* Windows uses the containing account directory ACL. */ }
    }
    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
    private static List<String> secrets(Credentials credentials) {
        var result = new ArrayList<>(credentials.headers().values());
        credentials.headers().forEach((name,value) -> {
            if (name.equalsIgnoreCase("Authorization") && value.regionMatches(true, 0, "Bearer ", 0, 7)
                    && value.length() > 7) result.add(value.substring(7).strip());
        });
        if (!credentials.bearerToken().isEmpty()) result.add(credentials.bearerToken());
        return result;
    }
    private static boolean containsSecret(String text, Credentials credentials) {
        return !redactText(text, credentials).equals(text);
    }
    private static String redactText(String text, Credentials credentials) {
        String safe = text;
        for (String secret : secrets(credentials)) safe = SecretRedactor.redact(safe, secret);
        return safe;
    }
    private JsonNode redact(JsonNode result, Credentials credentials) {
        // Work on decoded values/keys, never replace JSON structural quotes for an unusual token.
        if (result.isObject()) {
            var safe = json.createObjectNode();
            result.fields().forEachRemaining(field -> safe.set(redactText(field.getKey(), credentials), redact(field.getValue(), credentials)));
            return safe;
        }
        if (result.isArray()) {
            var safe = json.createArrayNode(); result.forEach(item -> safe.add(redact(item, credentials))); return safe;
        }
        if (result.isTextual()) return json.getNodeFactory().textNode(redactText(result.asText(), credentials));
        return containsSecret(result.toString(), credentials) ? json.getNodeFactory().textNode("[REDACTED]") : result.deepCopy();
    }
    private JsonNode redactCoding(JsonNode value, String endpoint) {
        if (value.isObject()) {
            var safe = json.createObjectNode();
            value.fields().forEachRemaining(field -> {
                String key = field.getKey();
                if (key.toLowerCase(Locale.ROOT).matches(".*(authorization|credential|password|secret|token|api.?key|endpoint|headers).*"))
                    safe.put("[REDACTED_FIELD]", "[REDACTED]");
                else safe.set(codingText(key,endpoint), redactCoding(field.getValue(), endpoint));
            }); return safe;
        }
        if (value.isArray()) { var safe = json.createArrayNode(); value.forEach(item -> safe.add(redactCoding(item,endpoint))); return safe; }
        if (value.isTextual()) return json.getNodeFactory().textNode(codingText(value.asText(),endpoint));
        return value.deepCopy();
    }
    private static String codingText(String text, String endpoint) {
        String safe = SecretRedactor.redact(text,endpoint);
        // Remote diagnostics and echoed endpoints cannot reveal internal addresses to the worker/UI.
        safe = safe.replaceAll("(?i)https?://[^\\s\\\"<>]+", "[REDACTED_ENDPOINT]");
        return safe.replaceAll("(?i)(authorization|bearer|api[-_]?key|password|token|secret)\\s*[:= ]\\s*[^\\s,;]+", "$1 [REDACTED]");
    }
}
