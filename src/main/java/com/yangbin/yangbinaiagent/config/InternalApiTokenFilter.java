package com.yangbin.yangbinaiagent.config;
import jakarta.servlet.FilterChain;
import com.yangbin.yangbinaiagent.security.UserContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Component
public class InternalApiTokenFilter extends OncePerRequestFilter {
    private static final PathPattern EVAL_PATH = PathPatternParser.defaultInstance.parse("/ai/eval/**");
    private static final PathPattern EXTERNAL_MCP_PATH = PathPatternParser.defaultInstance.parse("/ai/mcp/servers/**");
    private static final PathPattern WORK_RUNS_PATH = PathPatternParser.defaultInstance.parse("/ai/work/runs/{id}/{action:resume|export}");
    private static final PathPattern WORK_DAG_PATH = PathPatternParser.defaultInstance.parse("/ai/work/dag/**");
    private static final PathPattern INFERENCE_SLA_PATH = PathPatternParser.defaultInstance.parse("/ai/inference/sla");
    private static final PathPattern ARCHITECTURE_PATH = PathPatternParser.defaultInstance.parse("/ai/architecture/status");
    private static final PathPattern DUAL_GRAPH_PATH = PathPatternParser.defaultInstance.parse("/ai/dual-graph/**");
    private static final PathPattern TRACE_QUERY_PATH = PathPatternParser.defaultInstance.parse("/ai/governance/traces/query");
    private static final PathPattern ANALYTICS_PATH = PathPatternParser.defaultInstance.parse("/ai/governance/analytics/**");
    private static final PathPattern ROUTER_SIMULATOR_PATH = PathPatternParser.defaultInstance.parse("/ai/governance/router/simulate");
    private static final PathPattern CODING_CHECKPOINTS_PATH = PathPatternParser.defaultInstance.parse("/ai/coding/projects/{projectId}/checkpoints/**");
    private static final PathPattern CODING_HUNKS_PATH = PathPatternParser.defaultInstance.parse("/ai/coding/projects/{projectId}/hunks/**");
    private static final PathPattern CODING_BOK_PATH = PathPatternParser.defaultInstance.parse("/ai/coding/projects/{projectId}/best-of-k/**");
    private static final PathPattern CODING_MEMORY_CONSOLIDATE_PATH = PathPatternParser.defaultInstance.parse("/ai/coding/projects/{projectId}/memory/consolidate");
    private static final PathPattern KNOWLEDGE_UPLOAD = PathPatternParser.defaultInstance.parse("/ai/knowledge");
    private static final PathPattern KNOWLEDGE_INGEST = PathPatternParser.defaultInstance.parse("/ai/knowledge/ingest/**");
    private static final PathPattern MEMORY_API = PathPatternParser.defaultInstance.parse("/ai/memory/**");
    private static final PathPattern MEMORY_CONSOLIDATE_PATH = PathPatternParser.defaultInstance.parse("/ai/projects/{projectId}/memory/consolidate");
    private final String token;
    public InternalApiTokenFilter(@Value("${app.internal-api-token:}") String token){this.token=token;}
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws ServletException,IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if(request.getMethod().equals("GET") && (path.equals("/health") ||
                path.matches("/open/blog/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))) {
            chain.doFilter(request,response);return;
        }
        org.springframework.http.server.PathContainer applicationPath;
        try {
            applicationPath = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
            if (EVAL_PATH.matches(applicationPath)) {
                response.setHeader("Cache-Control", "no-store");
                if (token.isBlank()) { response.setStatus(401); return; }
            }
        } catch (IllegalArgumentException invalidPath) { response.setStatus(401); return; }
        UserContext.User user;
        if(token.isBlank()) {
            // External mounts, DAG runs and diagnostics never inherit unauthenticated local-development admin.
            // Use Spring MVC's decoded per-segment, matrix-free application path, not the raw URI.
            // Otherwise /mcp;ignored/servers or /mcp/%73ervers can route while bypassing this guard.
            try {
                if(("POST".equals(request.getMethod()) && (KNOWLEDGE_UPLOAD.matches(applicationPath)
                        || KNOWLEDGE_INGEST.matches(applicationPath)))
                        || MEMORY_API.matches(applicationPath) || EXTERNAL_MCP_PATH.matches(applicationPath) || WORK_DAG_PATH.matches(applicationPath) || WORK_RUNS_PATH.matches(applicationPath)
                        || INFERENCE_SLA_PATH.matches(applicationPath) || ARCHITECTURE_PATH.matches(applicationPath) || DUAL_GRAPH_PATH.matches(applicationPath) || TRACE_QUERY_PATH.matches(applicationPath) || ANALYTICS_PATH.matches(applicationPath)
                        || ROUTER_SIMULATOR_PATH.matches(applicationPath) || CODING_BOK_PATH.matches(applicationPath) || CODING_HUNKS_PATH.matches(applicationPath)
                        || CODING_CHECKPOINTS_PATH.matches(applicationPath)
                        || CODING_MEMORY_CONSOLIDATE_PATH.matches(applicationPath) || MEMORY_CONSOLIDATE_PATH.matches(applicationPath)) {
                    response.sendError(401);return;
                }
            } catch(IllegalArgumentException invalidPath) {response.sendError(401);return;}
            // Local development only: production sets an internal proxy token.
            user=UserContext.ADMIN;
        } else {
            String supplied=request.getHeader("X-Internal-Token");
            if(supplied==null || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),supplied.getBytes(StandardCharsets.UTF_8))) {response.sendError(401);return;}
            try {user=new UserContext.User(request.getHeader("X-User-Id"),request.getHeader("X-User-Role"));}
            catch(Exception e){response.sendError(401);return;}
        }
        String suppliedId=request.getHeader("X-Request-Id");String requestId=!token.isBlank()&&suppliedId!=null&&suppliedId.matches("[a-f0-9]{32}")?suppliedId:java.util.UUID.randomUUID().toString().replace("-","");
        response.setHeader("X-Request-Id",requestId);
        try(var ignored=UserContext.open(user);var trace=org.slf4j.MDC.putCloseable("requestId",requestId)){chain.doFilter(request,response);}
    }
}
