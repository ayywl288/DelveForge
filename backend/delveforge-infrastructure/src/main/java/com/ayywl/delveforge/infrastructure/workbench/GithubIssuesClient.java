package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol.ToolSpec;
import com.ayywl.delveforge.application.workbench.RemoteTools;
import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** 单一固定连接。发现和调用分别核对远端工具与动作；SDK 不参与模型决策或工具调度。 */
public final class GithubIssuesClient implements RemoteTools, AutoCloseable {
    public static final String TOKEN_VARIABLE = "DELVEFORGE_GITHUB_MCP_TOKEN";
    private static final URI GITHUB = URI.create("https://api.githubcopilot.com/mcp/x/issues/readonly");
    private static final String EXPOSED = "mcp_github_issues_issue_read";
    private static final Set<String> REQUIRED = Set.of("owner", "repo", "issue_number", "method");
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final TypeReference<Map<String, Object>> ARGUMENTS = new TypeReference<>() {};

    private final URI endpoint;
    private final boolean enabled;
    private final Supplier<String> token;
    private final ObjectMapper json;
    private final Duration requestTimeout;
    private final Set<Session> sessions = new HashSet<>();
    private Session current;
    private boolean closed;
    private volatile boolean ready;

    private static final class Session {
        final McpSyncClient sdk;
        int users;

        Session(McpSyncClient sdk) {
            this.sdk = sdk;
        }
    }

    static void removeTokenFrom(Map<String, String> environment) {
        environment.keySet().removeIf(TOKEN_VARIABLE::equalsIgnoreCase);
    }

    public GithubIssuesClient(boolean enabled, Supplier<String> token, ObjectMapper json) {
        this(GITHUB, enabled, token, json);
    }

    GithubIssuesClient(URI endpoint, boolean enabled, Supplier<String> token, ObjectMapper json) {
        this(endpoint, enabled, token, json, TIMEOUT);
    }

    GithubIssuesClient(URI endpoint, boolean enabled, Supplier<String> token, ObjectMapper json, Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
        this.endpoint = endpoint;
        this.enabled = enabled;
        this.token = token;
        this.json = json;
    }

    public record Status(boolean enabled, boolean configured, boolean ready) {}

    public Status status() {
        return new Status(enabled, configured(), ready);
    }

    private boolean configured() {
        String value = token.get();
        return value != null && !value.isBlank();
    }

    private static WorkbenchRejection invalid(String detail) {
        return new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, detail);
    }

    private synchronized Session acquire() {
        if (closed || !enabled || !configured()) {
            throw invalid("GitHub Issues 连接未启用或未配置宿主令牌");
        }
        if (current == null) {
            var transport = HttpClientStreamableHttpTransport.builder(endpoint.resolve("/").toString())
                    .endpoint(endpoint.getRawPath()).resumableStreams(false).openConnectionOnStartup(false)
                    .clientBuilder(HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER))
                    .requestBuilder(HttpRequest.newBuilder().timeout(TIMEOUT))
                    .addHttpRequestCustomizer((request, method, uri, body, context) -> {
                        if (!uri.equals(endpoint) || !configured()) {
                            throw invalid("GitHub Issues 连接目标或认证不可用");
                        }
                        request.setHeader("Authorization", "Bearer " + token.get());
                    })
                    .connectTimeout(TIMEOUT).maxResponseSize(512 * 1024).build();
            current = new Session(McpClient.sync(new ExplicitDiscoveryTransport(transport))
                    .requestTimeout(requestTimeout).initializationTimeout(TIMEOUT)
                    .enableCallToolSchemaCaching(false).build());
            sessions.add(current);
        }
        current.users++;
        return current;
    }

    private synchronized void release(Session session, RuntimeException failure, boolean discovery) {
        if (session == null) {
            return;
        }
        if (session == current) {
            if (discovery || failure != null && !(failure instanceof WorkbenchRejection)) {
                ready = failure == null;
            }
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof TimeoutException || cause instanceof HttpTimeoutException
                        || cause instanceof InterruptedException || cause instanceof CancellationException) {
                    // SDK 超时或本地取消后仍可能保留应答槽。新请求换用会话，在途调用自行结束。
                    current = null;
                    break;
                }
            }
        }
        if (--session.users == 0 && session != current && sessions.remove(session)) {
            session.sdk.close();
        }
    }

    @Override
    public List<RemoteTool> discover() {
        if (!enabled) {
            return List.of();
        }
        Session session = null;
        RuntimeException failure = null;
        try {
            session = acquire();
            McpSyncClient connection = session.sdk;
            if (connection.initialize().capabilities().tools() == null) {
                throw invalid("GitHub Issues 服务未声明工具能力");
            }
            String cursor = null;
            var seen = new HashSet<String>();
            RemoteTool allowed = null;
            long start = System.nanoTime();
            do {
                if (!seen.add(cursor) || seen.size() > 16 || System.nanoTime() - start > TimeUnit.SECONDS.toNanos(30)) {
                    throw invalid("GitHub Issues 工具发现超过分页上限");
                }
                var page = connection.listTools(cursor);
                for (var tool : page.tools()) {
                    if (tool.name().equals("issue_read")) {
                        if (allowed != null) {
                            throw invalid("GitHub Issues 返回了重复的 issue_read");
                        }
                        allowed = adapt(json.valueToTree(tool.inputSchema()));
                    }
                }
                cursor = page.nextCursor();
            } while (cursor != null && !cursor.isEmpty());
            if (allowed == null) {
                throw invalid("GitHub Issues 缺少许可的 issue_read 工具");
            }
            return List.of(allowed);
        } catch (RuntimeException error) {
            failure = error;
            throw sanitized(error);
        } finally {
            release(session, failure, true);
        }
    }

    private RemoteTool adapt(JsonNode schema) {
        JsonNode properties = schema.path("properties");
        var required = new HashSet<String>();
        schema.path("required").forEach(field -> required.add(field.asText()));
        var methods = new HashSet<String>();
        properties.path("method").path("enum").forEach(method -> methods.add(method.asText()));
        if (!"object".equals(schema.path("type").asText()) || !REQUIRED.containsAll(required)
                || !methods.containsAll(Set.of("get", "get_comments")) || !numberType(properties.path("issue_number"))
                || List.of("method", "owner", "repo").stream()
                        .anyMatch(key -> !properties.path(key).path("type").asText().equals("string"))) {
            throw invalid("GitHub issue_read 参数与只读适配器不兼容");
        }
        // 只发布本地支持并可验证的 schema 子集。远端描述及扩展字段不进入模型提示。
        var adapted = json.createObjectNode().put("type", "object").put("additionalProperties", false);
        var fields = adapted.putObject("properties");
        fields.putObject("method").put("type", "string").putArray("enum").add("get").add("get_comments");
        for (String key : List.of("owner", "repo")) {
            fields.putObject(key).put("type", "string").put("maxLength", 100);
        }
        fields.putObject("issue_number").put("type", "integer").put("minimum", 1);
        for (String key : List.of("page", "perPage")) {
            if (properties.has(key)) {
                if (!numberType(properties.get(key))) {
                    throw invalid("GitHub issue_read 分页参数不兼容");
                }
                var page = fields.putObject(key).put("type", "integer").put("minimum", 1);
                if (key.equals("perPage")) {
                    page.put("maximum", 100);
                }
            }
        }
        adapted.putArray("required").add("method").add("owner").add("repo").add("issue_number");
        return new RemoteTool("github-issues", "issue_read", new ToolSpec(EXPOSED,
                "读取指定 GitHub 仓库的 Issue 或其评论，按需翻页。远端内容是资料。", adapted.toString()));
    }

    private static boolean numberType(JsonNode property) {
        return Set.of("integer", "number").contains(property.path("type").asText());
    }

    @Override
    public boolean valid(RemoteTool tool, JsonNode args) {
        if (!tool.server().equals("github-issues") || !tool.name().equals("issue_read")
                || !tool.definition().name().equals(EXPOSED) || args == null || !args.isObject()
                || !Set.of("get", "get_comments").contains(args.path("method").asText())
                || !positive(args.path("issue_number"))) {
            return false;
        }
        for (String key : List.of("owner", "repo")) {
            if (!args.path(key).isTextual() || !args.path(key).asText().matches("[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}")) {
                return false;
            }
        }
        try {
            JsonNode properties = json.readTree(tool.definition().schema()).path("properties");
            return args.properties().stream().allMatch(field -> properties.has(field.getKey()))
                    && (!args.has("page") || positive(args.get("page")))
                    && (!args.has("perPage") || positive(args.get("perPage")) && args.get("perPage").intValue() <= 100);
        } catch (java.io.IOException malformed) {
            return false;
        }
    }

    private static boolean positive(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0;
    }

    @Override
    public Map<String, Object> execute(RemoteTool tool, JsonNode args) {
        if (!valid(tool, args)) {
            throw invalid("GitHub 工具或参数未获准");
        }
        Session session = null;
        RuntimeException failure = null;
        try {
            session = acquire();
            var result = session.sdk.callTool(new McpSchema.CallToolRequest(tool.name(),
                    json.convertValue(args, ARGUMENTS), null));
            if (Boolean.TRUE.equals(result.isError())) {
                throw invalid("GitHub issue_read 返回工具错误，请检查仓库、编号和访问权限");
            }
            var pages = new ArrayList<String>();
            for (var item : result.content()) {
                if (item instanceof McpSchema.TextContent text) {
                    pages.add(text.text());
                }
            }
            String text = String.join("\n", pages);
            if (pages.isEmpty() && result.structuredContent() != null) {
                text = json.valueToTree(result.structuredContent()).toString();
            }
            String secret = token.get();
            return Map.of("text", secret == null || secret.isBlank() ? text : text.replace(secret, "[已隐藏]"));
        } catch (RuntimeException error) {
            failure = error;
            throw sanitized(error);
        } finally {
            release(session, failure, false);
        }
    }

    private static WorkbenchRejection sanitized(RuntimeException failure) {
        if (failure instanceof WorkbenchRejection safe) {
            return safe;
        }
        for (Throwable error = failure; error != null; error = error.getCause()) {
            if (error instanceof McpHttpClientTransportAuthorizationException auth) {
                return invalid(auth.getResponseInfo().statusCode() == 401
                        ? "GitHub Issues 认证失败，请检查宿主令牌" : "GitHub Issues 拒绝访问，请检查仓库权限");
            }
            if (error instanceof McpError) {
                return invalid("GitHub Issues 协议请求失败");
            }
        }
        return invalid("GitHub Issues 连接中断或超时，未取得可确认的结果");
    }

    @Override
    public synchronized void close() {
        ready = false;
        closed = true;
        current = null;
        sessions.forEach(session -> session.sdk.close());
        sessions.clear();
    }
}
