package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol.ToolSpec;
import com.ayywl.delveforge.application.workbench.ExternalAction;
import com.ayywl.delveforge.application.workbench.RemoteTools;
import com.ayywl.delveforge.application.workbench.RunCapabilities;
import com.ayywl.delveforge.application.workbench.RunCapabilities.Diagnostic;
import com.ayywl.delveforge.application.workbench.RunCapabilities.ExecutionPolicy;
import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.Server;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

import static com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.invalid;

/** 在宿主按连接隔离发现和会话。执行只按 Run 留存的路由查找仍获准的连接。 */
public final class McpClientManager implements RemoteTools, AutoCloseable {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final long DISCOVERY_NANOS = TimeUnit.SECONDS.toNanos(8);
    private static final int MAX_PAGES = 8;
    private static final int MAX_DISCOVERED_TOOLS = 256;
    private static final int MAX_EXPOSED_TOOLS = 32;
    private static final TypeReference<Map<String, Object>> ARGUMENTS = new TypeReference<>() {};

    public record ServerStatus(String id, boolean enabled, boolean configured, boolean ready, int toolCount,
            String reason, List<Diagnostic> tools) {}

    public record Status(String configError, List<ServerStatus> servers) {}

    public record GithubStatus(boolean enabled, boolean configured, boolean ready) {}

    private record Report(ServerStatus status, List<RemoteTool> tools) {}
    private record Inspection(Status status, Discovery discovery) {}

    private final McpConfiguration configuration;
    private final ObjectMapper json;
    private final Duration requestTimeout;
    private final Map<String, Connection> connections = new HashMap<>();
    private final ThreadPoolExecutor discovery = new ThreadPoolExecutor(
            McpConfiguration.MAX_SERVERS, McpConfiguration.MAX_SERVERS, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(McpConfiguration.MAX_SERVERS), Thread.ofVirtual().factory());
    private boolean closed;

    public McpClientManager(Path root, boolean issuesEnabled, ObjectMapper json) {
        this(root, issuesEnabled, McpConfiguration.GITHUB_ISSUES, System::getenv, json, REQUEST_TIMEOUT);
    }

    McpClientManager(Path root, boolean issuesEnabled, URI issuesEndpoint, Function<String, String> environment,
            ObjectMapper json, Duration requestTimeout) {
        this.configuration = new McpConfiguration(root, json, issuesEnabled, issuesEndpoint, environment);
        this.json = json;
        this.requestTimeout = requestTimeout;
    }

    public Status status() {
        return inspect().status();
    }

    public GithubStatus githubStatus() {
        Server server = configuration.load().servers().get(McpConfiguration.GITHUB_ID);
        if (server == null) {
            return new GithubStatus(false, false, false);
        }
        boolean configured = configured(server);
        synchronized (this) {
            Connection connection = connections.get(server.id());
            boolean ready = connection != null && connection.server.equals(server) && connection.ready;
            return new GithubStatus(server.enabled(), configured, configured && ready);
        }
    }

    @Override
    public List<RemoteTool> discover() {
        return snapshot().tools();
    }

    @Override
    public Discovery snapshot() {
        return inspect().discovery();
    }

    private Inspection inspect() {
        var loaded = configuration.load();
        Map<String, Server> servers = new TreeMap<>(loaded.servers());
        retireChanged(servers);
        var reports = new TreeMap<String, Report>();
        var pending = new LinkedHashMap<String, Future<Report>>();
        long deadline = System.nanoTime() + DISCOVERY_NANOS;
        for (Server server : servers.values()) {
            boolean configured = configured(server);
            if (!server.enabled() || !configured || server.entry().allowedTools().isEmpty()) {
                reports.put(server.id(), unavailable(server, configured, !server.enabled() ? "连接未启用"
                        : !configured ? "缺少可用的宿主凭据，请检查后端进程的环境变量"
                        : "未配置工具允许列表"));
                continue;
            }
            try {
                pending.put(server.id(), discovery.submit(() -> discover(server)));
            } catch (RejectedExecutionException busy) {
                reports.put(server.id(), unavailable(server, true, "发现队列繁忙，请重试"));
            }
        }
        for (var entry : pending.entrySet()) {
            Server server = servers.get(entry.getKey());
            Future<Report> future = entry.getValue();
            try {
                reports.put(server.id(), future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
            } catch (InterruptedException interrupted) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                reports.put(server.id(), unavailable(server, true, "发现已中断"));
            } catch (TimeoutException timeout) {
                future.cancel(true);
                reports.put(server.id(), unavailable(server, true, "发现超时，请检查连接及远端响应"));
            } catch (ExecutionException | CancellationException failure) {
                reports.put(server.id(), unavailable(server, true, "无法完成发现，请检查 MCP 连接"));
            }
        }

        var diagnostics = new ArrayList<Diagnostic>();
        if (loaded.problem() != null) {
            diagnostics.add(new Diagnostic("mcp:config", loaded.problem()));
        }
        for (var invalid : loaded.invalid()) {
            var status = new ServerStatus(invalid.id(), invalid.enabled(), false, false, 0, invalid.reason(), List.of());
            reports.put(invalid.id(), new Report(status, List.of()));
        }
        var tools = new ArrayList<RemoteTool>();
        var names = new HashSet<String>();
        var statuses = new ArrayList<ServerStatus>();
        for (Report report : reports.values()) {
            ServerStatus status = report.status();
            var toolDiagnostics = new ArrayList<>(status.tools());
            int count = 0;
            for (RemoteTool tool : report.tools()) {
                if (tools.size() < MAX_EXPOSED_TOOLS && names.add(tool.definition().name())) {
                    tools.add(tool);
                    count++;
                } else {
                    toolDiagnostics.add(toolProblem(status.id(), tool.name(), "工具名重复或已达到全局公开数量上限"));
                }
            }
            if (status.reason() != null) {
                diagnostics.add(new Diagnostic("mcp:" + status.id(), status.reason()));
            }
            // 详细的逐工具诊断在设置可见，冻结提示中的诊断维持小上限。
            diagnostics.addAll(toolDiagnostics.stream().limit(2).toList());
            statuses.add(new ServerStatus(status.id(), status.enabled(), status.configured(), status.ready(),
                    count, status.reason(), List.copyOf(toolDiagnostics)));
        }
        return new Inspection(new Status(loaded.problem(), List.copyOf(statuses)), new Discovery(tools, diagnostics));
    }

    private boolean configured(Server server) {
        try {
            configuration.credentials(server);
            return true;
        } catch (WorkbenchRejection missing) {
            return false;
        }
    }

    private static Report unavailable(Server server, boolean configured, String reason) {
        return new Report(new ServerStatus(server.id(), server.enabled(), configured, false, 0, reason, List.of()),
                List.of());
    }

    private Report discover(Server server) {
        Connection connection = null;
        Session session = null;
        RuntimeException failure = null;
        try {
            connection = connection(server);
            session = connection.acquire(configuration.credentials(server));
            initialise(session);
            Map<String, McpSchema.Tool> listed = new HashMap<>();
            Set<String> duplicates = new HashSet<>();
            Set<String> cursors = new HashSet<>();
            String cursor = null;
            int total = 0;
            do {
                if (!cursors.add(cursor) || cursors.size() > MAX_PAGES
                        || cursor != null && cursor.length() > 1024) {
                    throw invalid("远端工具目录超过分页上限或游标重复");
                }
                var page = session.sdk.listTools(cursor);
                total += page.tools().size();
                if (total > MAX_DISCOVERED_TOOLS) {
                    throw invalid("远端工具目录超过数量上限，请缩小服务端工具范围");
                }
                for (var tool : page.tools()) {
                    if (tool != null && tool.name() != null && server.entry().allowedTools().contains(tool.name())
                            && listed.putIfAbsent(tool.name(), tool) != null) {
                        duplicates.add(tool.name());
                    }
                }
                cursor = page.nextCursor();
            } while (cursor != null && !cursor.isEmpty());
            return adapt(server, session.headers, listed, duplicates);
        } catch (RuntimeException error) {
            failure = error;
            return unavailable(server, configured(server), sanitized(error).getMessage());
        } finally {
            if (session != null) {
                connection.release(session, failure, true);
            }
        }
    }

    private Report adapt(Server server, Map<String, String> headers, Map<String, McpSchema.Tool> listed,
            Set<String> duplicates) {
        Set<String> secrets = knownSecrets(headers);
        var tools = new ArrayList<RemoteTool>();
        var problems = new ArrayList<Diagnostic>();
        for (String name : server.entry().allowedTools()) {
            if (server.policy(name) == ExecutionPolicy.DENY) {
                problems.add(toolProblem(server.id(), name, "执行策略禁止调用该工具"));
                continue;
            }
            if (!listed.containsKey(name) || duplicates.contains(name)) {
                problems.add(toolProblem(server.id(), name, "服务端未发现唯一的同名工具"));
                continue;
            }
            try {
                var tool = listed.get(name);
                JsonNode raw = json.valueToTree(tool.inputSchema());
                McpToolSchema.checkSize(raw);
                boolean preset = server.legacy() && GithubIssuesPreset.TOOL.equals(name);
                ObjectNode schema = preset ? GithubIssuesPreset.schema(json, raw)
                        : McpToolSchema.adapt(json, raw, server.constraints(name));
                requireVersionedMerge(server, name, schema);
                if (server.policy(name) == ExecutionPolicy.REQUIRE_APPROVAL) {
                    server.approval(name).requireApprovalFields(schema);
                }
                McpToolSchema.checkSize(schema);
                String description = preset ? GithubIssuesPreset.DESCRIPTION
                        : "远端工具 " + server.id() + " / " + name + "。说明作为资料："
                                + McpToolSchema.boundedText(redact(tool.description(), secrets), 440);
                String encoded = schema.toString();
                if (!redactTree(schema, secrets).equals(schema) || !redact(name, secrets).equals(name)) {
                    throw invalid("工具 schema 含宿主凭据，已排除");
                }
                String exposed = preset ? GithubIssuesPreset.EXPOSED : exposedName(server.id(), name);
                tools.add(new RemoteTool(server.id(), name, new ToolSpec(exposed, description, encoded),
                        server.revision(), server.policy(name)));
            } catch (WorkbenchRejection unsupported) {
                problems.add(toolProblem(server.id(), redact(name, secrets), unsupported.getMessage()));
            } catch (IllegalArgumentException unsupported) {
                problems.add(toolProblem(server.id(), name, "工具参数 schema 无法解析"));
            }
        }
        String reason = tools.isEmpty() ? "连接已响应，未发现获准且兼容的工具" : null;
        return new Report(new ServerStatus(server.id(), true, true, true, tools.size(), reason, List.copyOf(problems)),
                List.copyOf(tools));
    }

    private static Diagnostic toolProblem(String server, String name, String reason) {
        return new Diagnostic("mcp:" + server + "/" + name, reason);
    }

    private static void requireVersionedMerge(Server server, String name, ObjectNode schema) {
        if (!"merge_pull_request".equals(name) || !"api.githubcopilot.com".equalsIgnoreCase(server.endpoint().getHost())) {
            return;
        }
        var guard = server.approval(name).versionGuard();
        if (server.policy(name) != ExecutionPolicy.REQUIRE_APPROVAL || guard == null
                || !"expectedHeadSha".equals(guard.expectedHeadArgument())
                || guard.successPointer() == null
                || schema.path("required").valueStream().noneMatch(value -> "merge_method".equals(value.asText()))) {
            throw invalid("GitHub 合并需要显式审批、预期提交和合并方式，工具未启用");
        }
    }

    private static String exposedName(String server, String name) {
        return "mcp_" + slug(server, 17) + "_" + slug(name, 24) + "_"
                + McpConfiguration.digest(server + "\n" + name).substring(0, 16);
    }

    private static String slug(String name, int max) {
        String normalized = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_");
        return normalized.substring(0, Math.min(max, normalized.length()));
    }

    @Override
    public boolean valid(RemoteTool tool, JsonNode arguments) {
        try {
            return arguments != null && arguments.toString().length() <= 64 * 1024
                    && McpToolSchema.valid(json.readTree(tool.definition().schema()), arguments)
                    && (!GithubIssuesPreset.EXPOSED.equals(tool.definition().name())
                        || GithubIssuesPreset.namesAreValid(arguments));
        } catch (IOException | IllegalArgumentException malformed) {
            return false;
        }
    }

    private Server matching(RemoteTool tool, ExecutionPolicy expected) {
        Server server = configuration.load().servers().get(tool.server());
        if (server == null || !server.enabled()) {
            throw invalid("远端连接 " + tool.server() + " 已禁用、移除或不可读取，调用未发送");
        }
        boolean legacy = tool.revision() == null && server.legacy()
                && GithubIssuesPreset.EXPOSED.equals(tool.definition().name()) && GithubIssuesPreset.TOOL.equals(tool.name());
        if ((!legacy && !server.revision().equals(tool.revision()))
                || !server.entry().allowedTools().contains(tool.name())
                || server.policy(tool.name()) != expected || tool.policy() != expected) {
            throw invalid("远端连接 " + tool.server() + " 的配置或执行权限已变更，请使用新的 Run");
        }
        return server;
    }

    @Override
    public Map<String, Object> execute(RemoteTool tool, JsonNode args) {
        return invoke(matching(tool, ExecutionPolicy.ALLOW), tool, args);
    }

    @Override
    public ExternalAction approval(RemoteTool tool, JsonNode args, RunCapabilities capabilities) {
        Server server = matching(tool, ExecutionPolicy.REQUIRE_APPROVAL);
        String arguments = approvedArguments(server, tool, args);
        McpApprovalPolicy policy = server.approval(tool.name());
        ObjectNode target = policy.target(json, args);
        var review = policy.review(json, args, target, (probe, readArgs) -> {
            String readServer = probe.server() == null ? tool.server() : probe.server();
            RemoteTool read = capabilities.remoteTools().stream()
                    .filter(candidate -> candidate.server().equals(readServer) && candidate.name().equals(probe.tool())
                            && candidate.policy() == ExecutionPolicy.ALLOW)
                    .findFirst().orElseThrow(() -> invalid("当前 Run 缺少审阅依赖的只读工具"));
            return execute(read, readArgs);
        });
        return new ExternalAction(server.id(), tool.name(), server.revision(), arguments,
                target.isEmpty() ? arguments : target.toString(), review);
    }

    @Override
    public Map<String, Object> executeApproved(RemoteTool tool, JsonNode args, ExternalAction approved) {
        Server server = matching(tool, ExecutionPolicy.REQUIRE_APPROVAL);
        String arguments = approvedArguments(server, tool, args);
        var policy = server.approval(tool.name());
        ObjectNode target = policy.target(json, args);
        var guard = policy.versionGuard();
        if (approved == null || !server.id().equals(approved.server()) || !tool.name().equals(approved.tool())
                || !server.revision().equals(approved.revision()) || !arguments.equals(approved.arguments())
                || !(target.isEmpty() ? arguments : target.toString()).equals(approved.target())
                || guard != null && (approved.review() == null || !guard.atomicExpectedHeadVerified()
                    || !approved.review().head().equals(args.path(guard.expectedHeadArgument()).asText()))) {
            throw invalid("操作参数、目标或预期版本与审批不符，调用未发送");
        }
        Map<String, Object> result = invoke(server, tool, args);
        policy.confirmResult(json, result);
        return result;
    }

    private String approvedArguments(Server server, RemoteTool tool, JsonNode args) {
        if (!valid(tool, args)) {
            throw invalid("此远端工具或参数未获准，调用未发送");
        }
        if (!redactTree(args, knownSecrets(configuration.credentials(server))).equals(args)) {
            throw invalid("操作参数含宿主凭据，调用未发送");
        }
        return McpApprovalPolicy.canonical(json, args).toString();
    }

    private Map<String, Object> invoke(Server server, RemoteTool tool, JsonNode args) {
        if (!valid(tool, args)) {
            throw invalid("此远端工具或参数未获准，调用未发送");
        }
        Connection connection = connection(server);
        Session session = null;
        RuntimeException failure = null;
        try {
            session = connection.acquire(configuration.credentials(server));
            initialise(session);
            var result = session.sdk.callTool(new McpSchema.CallToolRequest(tool.name(),
                    json.convertValue(args, ARGUMENTS), null));
            return result(result, knownSecrets(session.headers));
        } catch (RuntimeException error) {
            failure = error;
            throw sanitized(error);
        } finally {
            if (session != null) {
                connection.release(session, failure, false);
            }
        }
    }

    private Map<String, Object> result(McpSchema.CallToolResult result, Set<String> secrets) {
        if (Boolean.TRUE.equals(result.isError())) {
            throw invalid("远端返回工具错误，请检查参数和服务权限");
        }
        var text = new ArrayList<String>();
        for (var content : result.content()) {
            if (!(content instanceof McpSchema.TextContent item)) {
                throw invalid("远端返回了暂不支持的非文本内容，无法确认完整结果");
            }
            text.add(redact(item.text(), secrets));
        }
        var value = new LinkedHashMap<String, Object>();
        value.put("text", String.join("\n", text));
        if (result.structuredContent() != null) {
            JsonNode structured = redactTree(json.valueToTree(result.structuredContent()), secrets);
            value.put("structuredContent", structured);
            if (text.isEmpty()) {
                value.put("text", structured.toString());
            }
        }
        return value;
    }

    private JsonNode redactTree(JsonNode node, Set<String> secrets) {
        if (node.isObject()) {
            var object = json.createObjectNode();
            for (var field : node.properties()) {
                String key = redact(field.getKey(), secrets);
                if (object.has(key)) {
                    throw invalid("远端结构化内容的字段在去敏后冲突，无法保留完整结果");
                }
                object.set(key, redactTree(field.getValue(), secrets));
            }
            return object;
        }
        if (node.isArray()) {
            var array = json.createArrayNode();
            node.forEach(item -> array.add(redactTree(item, secrets)));
            return array;
        }
        if (node.isTextual()) {
            return json.getNodeFactory().textNode(redact(node.textValue(), secrets));
        }
        String original = node.asText();
        String sanitized = redact(original, secrets);
        return original.equals(sanitized) ? node : json.getNodeFactory().textNode(sanitized);
    }

    private Set<String> knownSecrets(Map<String, String> current) {
        var secrets = new HashSet<String>();
        addSecrets(secrets, current);
        for (Server server : configuration.load().servers().values()) {
            try {
                addSecrets(secrets, configuration.credentials(server));
            } catch (WorkbenchRejection missing) {
                // 当前连接自己的在途凭据仍参与去敏。
            }
        }
        return secrets;
    }

    private static void addSecrets(Set<String> secrets, Map<String, String> headers) {
        for (var header : headers.entrySet()) {
            secrets.add(header.getKey().equals("Authorization") ? header.getValue().substring(7) : header.getValue());
        }
    }

    private static String redact(String text, Set<String> secrets) {
        String result = text == null ? "" : text;
        for (String secret : secrets) {
            result = result.replace(secret, "[已隐藏]");
        }
        return result;
    }

    private Session newSession(Server server, Map<String, String> headers) {
        URI endpoint = server.endpoint();
        var transport = HttpClientStreamableHttpTransport.builder(endpoint.resolve("/").toString())
                .endpoint(endpoint.getRawPath()).resumableStreams(false).openConnectionOnStartup(false)
                .clientBuilder(HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER))
                .requestBuilder(HttpRequest.newBuilder().timeout(requestTimeout))
                .addHttpRequestCustomizer((request, method, uri, body, context) -> {
                    Server live = configuration.load().servers().get(server.id());
                    if (!endpoint.equals(uri) || live == null || !live.enabled()
                            || !live.revision().equals(server.revision()) || !configuration.credentials(live).equals(headers)) {
                        throw invalid("远端连接或凭据在发送前变更，调用未发送");
                    }
                    headers.forEach(request::setHeader);
                })
                .connectTimeout(requestTimeout).maxResponseSize(512 * 1024).build();
        return new Session(McpClient.sync(new ExplicitDiscoveryTransport(transport))
                .requestTimeout(requestTimeout).initializationTimeout(requestTimeout)
                .enableCallToolSchemaCaching(false).build(), headers);
    }

    private static void initialise(Session session) {
        try {
            session.initializing.lockInterruptibly();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        }
        try {
            var initial = session.sdk.getCurrentInitializationResult();
            if (initial == null) {
                initial = session.sdk.initialize();
            }
            if (initial.capabilities().tools() == null) {
                throw invalid("服务未声明 MCP 工具能力");
            }
        } finally {
            session.initializing.unlock();
        }
    }

    private static WorkbenchRejection sanitized(RuntimeException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof WorkbenchRejection safe) {
                return safe;
            }
            if (cause instanceof McpHttpClientTransportAuthorizationException auth) {
                return invalid(auth.getResponseInfo().statusCode() == 401
                        ? "远端认证失败，请检查宿主凭据" : "远端拒绝访问，请检查服务端权限");
            }
            if (cause instanceof McpError && !interrupted(failure)) {
                return invalid("远端 MCP 协议请求失败");
            }
        }
        return invalid("远端连接失败、超时或中断，未取得可确认的结果");
    }

    private static boolean interrupted(RuntimeException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof TimeoutException || cause instanceof HttpTimeoutException
                    || cause instanceof InterruptedException || cause instanceof CancellationException) {
                return true;
            }
        }
        return false;
    }

    private Connection connection(Server server) {
        Connection prior;
        Connection replacement;
        synchronized (this) {
            if (closed) {
                throw invalid("宿主 MCP 客户端已关闭");
            }
            prior = connections.get(server.id());
            if (prior != null && prior.server.revision().equals(server.revision())) {
                return prior;
            }
            replacement = new Connection(server);
            connections.put(server.id(), replacement);
        }
        if (prior != null) {
            prior.retire();
        }
        return replacement;
    }

    private void retireChanged(Map<String, Server> current) {
        var stale = new ArrayList<Connection>();
        synchronized (this) {
            connections.values().removeIf(connection -> {
                Server server = current.get(connection.server.id());
                if (server == null || !server.revision().equals(connection.server.revision()) || !server.enabled()
                        || !configured(server)) {
                    stale.add(connection);
                    return true;
                }
                return false;
            });
        }
        stale.forEach(Connection::retire);
    }

    @Override
    public void close() {
        List<Connection> active;
        synchronized (this) {
            closed = true;
            active = List.copyOf(connections.values());
            connections.clear();
        }
        discovery.shutdownNow();
        active.forEach(Connection::retire);
    }

    private static final class Session {
        final McpSyncClient sdk;
        final Map<String, String> headers;
        final ReentrantLock initializing = new ReentrantLock();
        int users;

        Session(McpSyncClient sdk, Map<String, String> headers) {
            this.sdk = sdk;
            this.headers = headers;
        }
    }

    private final class Connection {
        final Server server;
        Session current;
        boolean retired;
        volatile boolean ready;

        Connection(Server server) {
            this.server = server;
        }

        Session acquire(Map<String, String> headers) {
            Session old = null;
            Session acquired;
            synchronized (this) {
                if (retired) {
                    throw invalid("宿主 MCP 连接已退役");
                }
                if (current == null || !current.headers.equals(headers)) {
                    old = idleCurrent();
                    current = newSession(server, headers);
                }
                current.users++;
                acquired = current;
            }
            closeSession(old);
            return acquired;
        }

        void release(Session session, RuntimeException failure, boolean discovering) {
            Session close = null;
            synchronized (this) {
                if (session == current && (discovering || failure != null)) {
                    ready = failure == null;
                    if (interrupted(failure) || failure != null && session.sdk.getCurrentInitializationResult() == null) {
                        current = null;
                    }
                }
                if (--session.users == 0 && session != current) {
                    close = session;
                }
            }
            closeSession(close);
        }

        void retire() {
            Session idle;
            synchronized (this) {
                retired = true;
                ready = false;
                idle = idleCurrent();
                current = null;
            }
            closeSession(idle);
        }

        private Session idleCurrent() {
            return current != null && current.users == 0 ? current : null;
        }
    }

    private static void closeSession(Session session) {
        if (session != null) {
            try {
                session.sdk.close();
            } catch (RuntimeException ignored) {
                // 退役连接不能影响其他服务器的发现或覆盖工具回执。
            }
        }
    }
}
