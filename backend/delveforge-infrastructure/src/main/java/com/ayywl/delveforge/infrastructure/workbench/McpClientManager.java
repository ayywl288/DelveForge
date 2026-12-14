package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol.ToolSpec;
import com.ayywl.delveforge.application.workbench.ExternalAction;
import com.ayywl.delveforge.application.workbench.McpToolSelection;
import com.ayywl.delveforge.application.workbench.RemoteTools;
import com.ayywl.delveforge.application.workbench.RunCapabilities;
import com.ayywl.delveforge.application.workbench.RunCapabilities.Diagnostic;
import com.ayywl.delveforge.application.workbench.RunCapabilities.ExecutionPolicy;
import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.Server;
import com.ayywl.delveforge.infrastructure.workbench.McpCredentialSource.Lease;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.client.transport.customizer.McpHttpClientTransportAuthorizationErrorHandler;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

import static com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.invalid;

/** 在宿主按连接隔离发现和会话。执行只按 Run 留存的路由查找仍获准的连接。 */
public final class McpClientManager implements RemoteTools, AutoCloseable {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final long DISCOVERY_NANOS = TimeUnit.SECONDS.toNanos(8);
    private static final int MAX_PAGES = 8;
    private static final int MAX_DISCOVERED_TOOLS = 256;
    private static final TypeReference<Map<String, Object>> ARGUMENTS = new TypeReference<>() {};
    private static final JacksonMcpJsonMapper SDK_JSON = new JacksonMcpJsonMapper(JsonMapper.builder()
            .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build());

    public record ServerStatus(String id, boolean enabled, boolean configured, boolean ready, int toolCount,
            String reason, List<Diagnostic> tools, McpConnectionState state, List<String> discoveredTools,
            McpConnectionSettings connection, String revision, boolean preset) {}

    public record Status(String configError, String configRevision, int callbackPort, List<ServerStatus> servers) {}

    public record GithubStatus(boolean enabled, boolean configured, boolean ready) {}

    private record Report(ServerStatus status, List<RemoteTool> tools, String catalogueVersion) {
        Report(ServerStatus status, List<RemoteTool> tools) {
            this(status, tools, null);
        }
    }

    private record Inspection(Status status, Discovery discovery) {}

    private record Matched(Server server, Lease lease, Report live) {}

    private static final String TOOL_DISPATCH = "delveforge.mcp.tool-dispatch";
    private final ThreadLocal<ToolDispatch> toolDispatch = new ThreadLocal<>();

    private static final class ToolDispatch {
        final String catalogueVersion;
        final SessionPermit permit;
        // 发送与取消只能有一方取走这次机会。确认未发送后，迟到的请求定制器也不能继续。
        final AtomicBoolean pending = new AtomicBoolean(true);

        ToolDispatch(String catalogueVersion, SessionPermit permit) {
            this.catalogueVersion = catalogueVersion;
            this.permit = permit;
        }
    }

    private final McpConfiguration configuration;
    private final McpCredentialSource credentials;
    private final McpOAuthCredentials oauth;
    private final ObjectMapper json;
    private final McpOAuthProtocol protocol;
    private final Duration requestTimeout;
    private final Map<String, Connection> connections = new HashMap<>();
    private final ThreadPoolExecutor discovery = new ThreadPoolExecutor(
            McpConfiguration.MAX_SERVERS, McpConfiguration.MAX_SERVERS, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(McpConfiguration.MAX_SERVERS), Thread.ofVirtual().factory());
    private boolean closed;

    public McpClientManager(Path root, boolean issuesEnabled, ObjectMapper json) {
        this(root, issuesEnabled, McpConfiguration.GITHUB_ISSUES, System::getenv, json, REQUEST_TIMEOUT);
    }

    public McpClientManager(Path root, boolean issuesEnabled, ObjectMapper json, DataSource database) {
        this(root, issuesEnabled, McpConfiguration.GITHUB_ISSUES, System::getenv, json, REQUEST_TIMEOUT,
                database, Clock.systemUTC());
    }

    McpClientManager(Path root, boolean issuesEnabled, URI issuesEndpoint, Function<String, String> environment,
            ObjectMapper json, Duration requestTimeout) {
        this(root, issuesEnabled, issuesEndpoint, environment, json, requestTimeout, null, Clock.systemUTC());
    }

    McpClientManager(Path root, boolean issuesEnabled, URI issuesEndpoint, Function<String, String> environment,
            ObjectMapper json, Duration requestTimeout, DataSource database, Clock clock) {
        this(root, issuesEnabled, issuesEndpoint, environment, json, requestTimeout, database, clock,
                McpConfiguration::atomicReplace);
    }

    McpClientManager(Path root, boolean issuesEnabled, URI issuesEndpoint, Function<String, String> environment,
            ObjectMapper json, Duration requestTimeout, DataSource database, Clock clock,
            McpConfiguration.FileReplacement replacement) {
        configuration = new McpConfiguration(root, json, issuesEnabled, issuesEndpoint, environment,
                database == null ? null : new McpLifecycle(database), replacement);
        var store = database == null ? null : new McpOAuthStore(database, json, environment);
        Duration oauthTimeout = requestTimeout.compareTo(Duration.ofSeconds(5)) < 0
                ? requestTimeout : Duration.ofSeconds(5);
        protocol = new McpOAuthProtocol(json, oauthTimeout, environment.apply("DELVEFORGE_MCP_CLIENT_METADATA"));
        oauth = new McpOAuthCredentials(configuration, store, protocol, clock);
        credentials = new McpCredentialSource(configuration, oauth);
        this.json = json.copy().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.requestTimeout = requestTimeout;
    }

    public Status status() {
        return status(0);
    }

    public Status status(int callbackPort) {
        Status status = inspect().status();
        return new Status(status.configError(), status.configRevision(), callbackPort, status.servers());
    }

    public void saveConnection(McpConnectionSettings settings, String expectedRevision, boolean create) {
        if (settings == null) {
            throw invalid("请填写 MCP 连接配置");
        }
        McpConnectionSettings.requireId(settings.id());
        try {
            var observed = activeConnections();
            oauth.edit(settings.id(), () -> configuration.save(settings, expectedRevision, create, false));
            retireChanged(observed, configuration.load().servers());
        } catch (McpOAuthFailure failure) {
            throw invalid(failure.getMessage());
        }
    }

    public record QuickConnection(URI redirect, List<String> issuers, URI resource) {
        URI confirmedRedirect() {
            if (!issuers.isEmpty()) {
                throw invalid("请确认 MCP 资源公布的 OAuth 授权服务器");
            }
            return redirect;
        }
    }

    public URI connect(URI endpoint, String revision, boolean local, int callbackPort) {
        return connect(endpoint, revision, local, callbackPort, null).confirmedRedirect();
    }

    /** 未确认前只读取服务自身的认证挑战和受保护资源文档，确认时重新发现并精确匹配。 */
    public QuickConnection connect(URI endpoint, String expectedRevision, boolean allowLoopbackHttp,
            int callbackPort, URI selectedIssuer) {
        if (endpoint == null || endpoint.getHost() == null) {
            throw invalid("请输入有效的 MCP 服务 URL");
        }
        String id = slug(endpoint.getHost(), 25) + "-"
                + McpConfiguration.digest(endpoint.toString()).substring(0, 10);
        var oauthSettings = new McpConnectionSettings.OAuth(McpConnectionSettings.Registration.AUTO,
                null, selectedIssuer, List.of(), "127.0.0.1");
        var settings = new McpConnectionSettings(id, true, endpoint, allowLoopbackHttp,
                McpConnectionSettings.Authentication.OAUTH, null, Map.of(), oauthSettings);
        long started = System.nanoTime();
        try {
            Server server = configuration.draft(settings, expectedRevision);
            var challenge = probe(server, expectedRevision);
            if (challenge.isEmpty()) {
                if (selectedIssuer != null) {
                    throw invalid("认证要求已变化，请重新连接");
                }
                var direct = new McpConnectionSettings(id, true, endpoint, allowLoopbackHttp,
                        McpConnectionSettings.Authentication.NONE, null, Map.of(), null);
                saveConnection(direct, expectedRevision, true);
                return new QuickConnection(null, List.of(), endpoint);
            }
            return discoverOAuth(server, challenge.get(), expectedRevision, callbackPort, selectedIssuer);
        } catch (McpOAuthFailure failure) {
            throw invalid(failure.quickConnectDetail(started));
        }
    }

    private QuickConnection discoverOAuth(Server server, List<String> challenge, String draftRevision,
            int callbackPort, URI selectedIssuer) {
        var resource = protocol.resource(server, challenge);
        if (selectedIssuer == null) {
            var candidates = McpOAuthProtocol.confirmation(server, resource);
            if (!candidates.isEmpty()) {
                return new QuickConnection(null, candidates, server.endpoint());
            }
        }
        var metadata = protocol.discover(server, resource, selectedIssuer, callbackPort);
        URI redirect = oauth.beginDiscovered(server, callbackPort, draftRevision, metadata);
        return new QuickConnection(redirect, List.of(), server.endpoint());
    }

    public URI authorize(String id, String revision, int callbackPort) {
        return authorize(id, revision, callbackPort, null).confirmedRedirect();
    }

    public QuickConnection authorize(String id, String revision, int callbackPort, URI selectedIssuer) {
        Server server = oauthServer(id, revision);
        if (server.oauth().needsClientId()) {
            throw invalid(McpConnectionSettings.CLIENT_ID_REQUIRED);
        }
        try {
            if (!server.entry().automaticAuthentication() || !automaticOAuth(server.oauth())) {
                if (selectedIssuer != null) {
                    throw invalid("手动连接请使用已保存的授权服务器");
                }
                URI redirect = oauth.begin(server, callbackPort, () -> challenge(server));
                return new QuickConnection(redirect, List.of(), server.endpoint());
            }
            var challenge = probe(server);
            if (challenge.isPresent()) {
                return discoverOAuth(server, challenge.get(), null, callbackPort, selectedIssuer);
            }
            if (selectedIssuer != null) {
                throw invalid("认证要求已变化，请重新连接");
            }
            var current = configuration.load();
            if (!server.equals(current.servers().get(server.id()))) {
                throw invalid("连接配置已更新，请刷新后重试");
            }
            var settings = new McpConnectionSettings(server.id(), true, server.endpoint(),
                    server.entry().allowLoopbackHttp(), McpConnectionSettings.Authentication.NONE,
                    null, Map.of(), null);
            saveConnection(settings, current.revision(), false);
            return new QuickConnection(null, List.of(), server.endpoint());
        } catch (McpOAuthFailure failure) {
            throw invalid(failure.getMessage());
        }
    }

    private static boolean automaticOAuth(McpConnectionSettings.OAuth settings) {
        return settings.registration() != McpConnectionSettings.Registration.PRE_REGISTERED
                && settings.issuer() == null && settings.scopes().isEmpty();
    }

    public McpAuthorizationResult finishAuthorization(String id, URI redirect, String state, String issuer,
            String code, boolean denied) {
        Connection previous = activeConnection(id);
        McpAuthorizationResult outcome = oauth.finish(id, redirect, state, issuer, code, denied);
        if (outcome == McpAuthorizationResult.SAVED) {
            retireConnection(previous);
        }
        return outcome;
    }

    public void removeConnection(String id, String configRevision) {
        try {
            long removed = oauth.remove(id, configRevision);
            Connection previous = activeConnection(id);
            if (previous != null && previous.server.generation() <= removed) {
                retireConnection(previous);
            }
        } catch (McpOAuthFailure failure) {
            throw invalid(failure.getMessage());
        }
    }

    public void disconnect(String id, String revision) {
        try {
            Connection previous = activeConnection(id);
            oauth.disconnect(oauthServer(id, revision));
            retireConnection(previous);
        } catch (McpOAuthFailure failure) {
            throw invalid(failure.getMessage());
        }
    }

    private Server oauthServer(String id, String revision) {
        McpConnectionSettings.requireId(id);
        Server server = configuration.load().servers().get(id);
        if (server == null || server.oauth() == null || !server.revision().equals(revision)) {
            throw invalid("OAuth 连接不存在或已更新，请刷新后重试");
        }
        return server;
    }

    private List<String> challenge(Server server) {
        return probe(server).orElse(List.of());
    }

    private Optional<List<String>> probe(Server server) {
        return probe(server, null);
    }

    private Optional<List<String>> probe(Server server, String draftRevision) {
        Session probe = newSession(server, null, draftRevision);
        try {
            initialise(probe);
            return Optional.empty();
        } catch (RuntimeException failure) {
            int status = httpStatus(failure);
            if (status == 401 || status == 403) {
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                    if (cause instanceof McpHttpClientTransportAuthorizationException challenge) {
                        return Optional.of(challenge.getResponseInfo().headers().allValues("WWW-Authenticate"));
                    }
                }
            }
            throw McpOAuthFailure.network("无法获取 MCP 认证要求，请检查远端端点及网络");
        } finally {
            closeSession(probe);
        }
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

    @Override
    public Catalogue catalogue(Set<String> servers, boolean refresh) {
        var result = inspect(servers, refresh);
        var issues = new TreeMap<String, CatalogueIssue>();
        for (String server : servers) {
            var status = result.status().servers().stream().filter(item -> item.id().equals(server)).findFirst();
            if (status.isEmpty()) {
                issues.put(server, result.status().configError() == null ? CatalogueIssue.CHANGED
                        : CatalogueIssue.UNAVAILABLE);
            } else if (!status.get().ready()) {
                issues.put(server, switch (status.get().state()) {
                    case DISCOVERY_TIMEOUT -> CatalogueIssue.TIMEOUT;
                    case DISABLED, INVALID_CONFIGURATION -> CatalogueIssue.CHANGED;
                    default -> CatalogueIssue.UNAVAILABLE;
                });
            }
        }
        return new Catalogue(result.discovery().tools(), issues);
    }

    private Inspection inspect() {
        return inspect(null, true);
    }

    private Inspection inspect(Set<String> scope, boolean refresh) {
        var observed = activeConnections();
        var loaded = configuration.load();
        Map<String, Server> servers = new TreeMap<>(loaded.servers());
        retireChanged(observed, servers);
        var reports = new TreeMap<String, Report>();
        var pending = new LinkedHashMap<String, Future<Report>>();
        long deadline = System.nanoTime() + DISCOVERY_NANOS;
        for (Server server : servers.values()) {
            if (scope != null && !scope.contains(server.id())) {
                continue;
            }
            boolean configured = configured(server);
            if (!server.enabled()) {
                reports.put(server.id(), unavailable(server, configured, McpConnectionState.DISABLED, "连接未启用"));
                continue;
            }
            if (server.oauth() != null && server.oauth().needsClientId()) {
                reports.put(server.id(), unavailable(server, false, McpConnectionState.NEEDS_CLIENT_ID,
                        McpConnectionSettings.CLIENT_ID_REQUIRED));
                continue;
            }
            if (!configured) {
                reports.put(server.id(), unavailable(server, false, McpConnectionState.NOT_AUTHORIZED,
                        "缺少可用的宿主凭据，请检查后端进程的环境变量"));
                continue;
            }
            if (oauth.authorizing(server)) {
                reports.put(server.id(), unavailable(server, true, McpConnectionState.AUTHORIZING,
                        "正在等待浏览器完成 OAuth 授权"));
                continue;
            }
            try {
                pending.put(server.id(), discovery.submit(() -> discover(server, refresh)));
            } catch (RejectedExecutionException busy) {
                reports.put(server.id(), unavailable(server, true, McpConnectionState.NETWORK_FAILURE,
                        "发现队列繁忙，请重试"));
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
                reports.put(server.id(), unavailable(server, true, McpConnectionState.NETWORK_FAILURE,
                        "发现已中断"));
            } catch (TimeoutException timeout) {
                future.cancel(true);
                invalidateCatalogue(server);
                reports.put(server.id(), unavailable(server, true, McpConnectionState.DISCOVERY_TIMEOUT,
                        "发现超时，请检查连接及远端响应"));
            } catch (ExecutionException | CancellationException failure) {
                reports.put(server.id(), unavailable(server, true, McpConnectionState.NETWORK_FAILURE,
                        "无法完成发现，请检查 MCP 连接"));
            }
        }

        var diagnostics = new ArrayList<Diagnostic>();
        if (loaded.problem() != null) {
            diagnostics.add(new Diagnostic("mcp:config", loaded.problem()));
        }
        for (var invalid : loaded.invalid()) {
            var status = new ServerStatus(invalid.id(), invalid.enabled(), false, false, 0, invalid.reason(),
                    List.of(), McpConnectionState.INVALID_CONFIGURATION, List.of(), null, null, false);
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
                if (names.add(tool.definition().name())) {
                    tools.add(tool);
                    count++;
                } else {
                    toolDiagnostics.add(toolProblem(status.id(), tool.name(), "工具名重复"));
                }
            }
            if (status.reason() != null) {
                diagnostics.add(new Diagnostic("mcp:" + status.id(), status.reason()));
            }
            // 详细的逐工具诊断在设置可见，冻结提示中的诊断维持小上限。
            diagnostics.addAll(toolDiagnostics.stream().limit(2).toList());
            statuses.add(new ServerStatus(status.id(), status.enabled(), status.configured(), status.ready(),
                    count, status.reason(), List.copyOf(toolDiagnostics), status.state(), status.discoveredTools(),
                    status.connection(), status.revision(), status.preset()));
        }
        return new Inspection(new Status(loaded.problem(), loaded.revision(), 0, List.copyOf(statuses)),
                new Discovery(tools, diagnostics));
    }

    private boolean configured(Server server) {
        if (server.oauth() != null) {
            return !server.oauth().needsClientId();
        }
        try {
            configuration.credentials(server);
            return true;
        } catch (WorkbenchRejection missing) {
            return false;
        }
    }

    private static Report unavailable(Server server, boolean configured, McpConnectionState state, String reason) {
        return new Report(new ServerStatus(server.id(), server.enabled(), configured, false, 0, reason, List.of(),
                state, List.of(), server.settings(), server.revision(), server.legacy()), List.of());
    }

    private Report discover(Server server, boolean refresh) {
        Connection connection = null;
        Session session = null;
        RuntimeException failure = null;
        try {
            Lease lease = credentials.acquire(server);
            connection = connection(server);
            if (!refresh) {
                Report cached = connection.cached(lease);
                if (cached != null) {
                    return cached;
                }
            }
            session = connection.acquire(lease);
            long epoch = connection.catalogueEpoch();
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
                    if (tool != null && displayableName(tool.name()) && listed.putIfAbsent(tool.name(), tool) != null) {
                        duplicates.add(tool.name());
                    }
                }
                cursor = page.nextCursor();
            } while (cursor != null && !cursor.isEmpty());
            Report adapted = adapt(server, lease, listed, duplicates);
            credentials.requireCurrent(server, lease);
            return connection.recordCatalogue(session, epoch, adapted);
        } catch (RuntimeException error) {
            failure = error;
            RuntimeException safe = connectionFailure(server, session, error);
            for (Throwable cause = safe; cause != null; cause = cause.getCause()) {
                if (cause instanceof TimeoutException || cause instanceof HttpTimeoutException) {
                    return unavailable(server, configured(server), McpConnectionState.DISCOVERY_TIMEOUT,
                            "工具目录读取超时，请重试");
                }
            }
            return unavailable(server, configured(server), state(safe), sanitized(safe).getMessage());
        } finally {
            if (session != null) {
                connection.release(session, failure, true);
            }
        }
    }

    private static boolean displayableName(String name) {
        return name != null && !name.isBlank() && name.length() <= 128
                && name.chars().noneMatch(Character::isISOControl);
    }

    private Report adapt(Server server, Lease lease, Map<String, McpSchema.Tool> listed, Set<String> duplicates) {
        Set<String> secrets = credentials.knownSecrets(lease);
        var tools = new ArrayList<RemoteTool>();
        var problems = new ArrayList<Diagnostic>();
        var candidates = new java.util.LinkedHashSet<>(server.entry().allowedTools());
        if (server.entry().discoverTools()) {
            listed.keySet().stream().sorted().forEach(candidates::add);
        }
        for (String name : candidates) {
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
                if (server.policy(name).requiresApproval()) {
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
                        lease.revision(server), server.policy(name)));
            } catch (WorkbenchRejection unsupported) {
                problems.add(toolProblem(server.id(), redact(name, secrets), unsupported.getMessage()));
            } catch (IllegalArgumentException unsupported) {
                problems.add(toolProblem(server.id(), name, "工具参数 schema 无法解析"));
            }
        }
        String reason = oauth.notice(server);
        if (reason == null && tools.isEmpty()) {
            reason = !server.entry().discoverTools() && server.entry().allowedTools().isEmpty()
                    ? "在 mcp.json 中配置允许 Agent 调用的工具"
                    : "连接已响应，未发现获准且兼容的工具";
        }
        List<String> discovered = listed.keySet().stream().filter(name -> redact(name, secrets).equals(name))
                .sorted().toList();
        return new Report(new ServerStatus(server.id(), true, true, true, tools.size(), reason, List.copyOf(problems),
                McpConnectionState.READY, discovered, server.settings(), server.revision(), server.legacy()),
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

    private Matched matching(RemoteTool tool, ExecutionPolicy expected) {
        Server server = configuration.load().servers().get(tool.server());
        if (server == null || !server.enabled()) {
            throw invalid("远端连接 " + tool.server() + " 已禁用、移除或不可读取，调用未发送");
        }
        if ((!server.entry().discoverTools() && !server.entry().allowedTools().contains(tool.name()))
                || server.policy(tool.name()) != expected || tool.policy() != expected) {
            throw invalid("远端连接 " + tool.server() + " 的配置或执行权限已变更，请使用新的 Run");
        }
        Lease lease;
        try {
            lease = credentials.acquire(server);
        } catch (McpOAuthFailure failure) {
            throw invalid(failure.getMessage());
        }
        // 旧预设记录可以回放，但缺少凭据身份的路由不能继承当前宿主的访问权限。
        if (!lease.revision(server).equals(tool.revision())) {
            throw invalid("远端连接 " + tool.server() + " 的配置或授权已变更，请使用新的 Run");
        }
        // 在读操作、审批和已批准发送前核对远端最新定义。固定只读预设继续使用其专用约束。
        Report live = server.legacy() ? null : discover(server, true);
        if (live != null && !live.tools().contains(tool)) {
            throw invalid("远端工具定义或授权已失效，调用未发送");
        }
        return new Matched(server, lease, live);
    }

    @Override
    public Map<String, Object> execute(RemoteTool tool, JsonNode args) {
        return invoke(matching(tool, ExecutionPolicy.ALLOW), tool, args);
    }

    private Matched matchingForApproval(RemoteTool tool) {
        if (!tool.policy().requiresApproval()) {
            throw invalid("此工具没有可审批的执行策略");
        }
        return matching(tool, tool.policy());
    }

    @Override
    public ExternalAction approval(RemoteTool tool, JsonNode args, RunCapabilities capabilities) {
        Matched matched = matchingForApproval(tool);
        Server server = matched.server();
        String arguments = approvedArguments(matched.lease(), tool, args);
        McpApprovalPolicy policy = server.approval(tool.name());
        ObjectNode target = policy.target(json, args);
        var review = policy.review(json, args, target, (probe, readArgs) -> {
            String readServer = probe.server() == null ? tool.server() : probe.server();
            RemoteTool read = McpToolSelection.current(capabilities, this, false).stream()
                    .filter(candidate -> candidate.server().equals(readServer) && candidate.name().equals(probe.tool())
                            && candidate.policy() == ExecutionPolicy.ALLOW)
                    .findFirst().orElseThrow(() -> invalid("当前 Run 缺少审阅依赖的只读工具"));
            return execute(read, readArgs);
        });
        return new ExternalAction(server.id(), tool.name(), matched.lease().revision(server), arguments,
                target.isEmpty() ? arguments : target.toString(), review);
    }

    @Override
    public Map<String, Object> executeApproved(RemoteTool tool, JsonNode args, ExternalAction approved) {
        return executeApproved(tool, args, approved, null);
    }

    @Override
    public Map<String, Object> executeSessionApproved(RemoteTool tool, JsonNode args, ExternalAction approved,
            SessionPermit permit) {
        if (tool.policy() != ExecutionPolicy.ASK || permit == null) {
            throw new NotDispatched();
        }
        return executeApproved(tool, args, approved, permit);
    }

    private Map<String, Object> executeApproved(RemoteTool tool, JsonNode args, ExternalAction approved,
            SessionPermit permit) {
        Matched matched;
        try {
            matched = confirmedRoute(tool, args, approved);
        } catch (RuntimeException changed) {
            throw new NotDispatched(sanitized(changed).getMessage());
        }
        Map<String, Object> result = invoke(matched, tool, args, permit);
        matched.server().approval(tool.name()).confirmResult(json, result);
        return result;
    }

    private Matched confirmedRoute(RemoteTool tool, JsonNode args, ExternalAction approved) {
        Matched matched = matchingForApproval(tool);
        Server server = matched.server();
        String arguments = approvedArguments(matched.lease(), tool, args);
        var policy = server.approval(tool.name());
        ObjectNode target = policy.target(json, args);
        var guard = policy.versionGuard();
        if (approved == null || !server.id().equals(approved.server()) || !tool.name().equals(approved.tool())
                || !matched.lease().revision(server).equals(approved.revision())
                || !arguments.equals(approved.arguments())
                || !(target.isEmpty() ? arguments : target.toString()).equals(approved.target())
                || guard != null && (approved.review() == null || !guard.atomicExpectedHeadVerified()
                    || !approved.review().head().equals(args.path(guard.expectedHeadArgument()).asText()))) {
            throw invalid("操作参数、目标或预期版本与审批不符，调用未发送");
        }
        return matched;
    }

    @Override
    public SessionScope sessionScope(RemoteTool tool, RunCapabilities capabilities) {
        Matched matched = matching(tool, ExecutionPolicy.ASK);
        Report live = matched.live();
        var pinned = capabilities.remoteTools().stream()
                .filter(candidate -> candidate.server().equals(tool.server())
                        && candidate.policy() == ExecutionPolicy.ASK)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        if (live.catalogueVersion() == null || !pinned.contains(tool) || !live.tools().containsAll(pinned)) {
            throw invalid("远端工具或授权已变更，请重新发起任务");
        }
        return new SessionScope(tool.server(), live.catalogueVersion(), pinned);
    }

    @Override
    public boolean sessionScopeCurrent(String server, String version) {
        Connection active;
        synchronized (this) {
            active = connections.get(server);
        }
        return active != null && active.catalogueCurrent(version);
    }

    private String approvedArguments(Lease lease, RemoteTool tool, JsonNode args) {
        if (!valid(tool, args)) {
            throw invalid("此远端工具或参数未获准，调用未发送");
        }
        if (!redactTree(args, credentials.knownSecrets(lease)).equals(args)) {
            throw invalid("操作参数含宿主凭据，调用未发送");
        }
        return McpApprovalPolicy.canonical(json, args).toString();
    }

    private Map<String, Object> invoke(Matched matched, RemoteTool tool, JsonNode args) {
        return invoke(matched, tool, args, null);
    }

    private Map<String, Object> invoke(Matched matched, RemoteTool tool, JsonNode args, SessionPermit permit) {
        Server server = matched.server();
        Lease lease = matched.lease();
        Connection connection = null;
        Session session = null;
        RuntimeException failure = null;
        ToolDispatch dispatch = matched.live() == null ? null
                : new ToolDispatch(matched.live().catalogueVersion(), permit);
        try {
            if (!valid(tool, args)) {
                throw invalid("此远端工具或参数未获准，调用未发送");
            }
            connection = connection(server);
            if (!redactTree(args, credentials.knownSecrets(lease)).equals(args)) {
                throw invalid("工具参数含宿主凭据，调用未发送");
            }
            session = connection.acquire(lease);
            initialise(session);
            requireSessionPermit(server.id(), permit);
            var request = new McpSchema.CallToolRequest(tool.name(), json.convertValue(args, ARGUMENTS), null);
            if (dispatch != null) {
                toolDispatch.set(dispatch);
            }
            var result = session.sdk.callTool(request);
            return result(result, credentials.knownSecrets(lease));
        } catch (RuntimeException error) {
            failure = error;
            if (dispatch != null && dispatch.pending.compareAndSet(true, false) && tool.policy().requiresApproval()) {
                for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                    if (cause instanceof NotDispatched stale) {
                        throw stale;
                    }
                }
                throw new NotDispatched(sanitized(connectionFailure(server, session, error)).getMessage());
            }
            throw sanitized(connectionFailure(server, session, error));
        } finally {
            toolDispatch.remove();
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

    private static int httpStatus(RuntimeException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof McpHttpClientTransportAuthorizationException auth) {
                return auth.getResponseInfo().statusCode();
            }
        }
        return 0;
    }

    private RuntimeException connectionFailure(Server server, Session session, RuntimeException failure) {
        int status = httpStatus(failure);
        if (server.oauth() != null && session != null && status == 401) {
            try {
                oauth.rejected(server, session.lease);
            } catch (McpOAuthFailure storageFailure) {
                return storageFailure;
            }
            return McpOAuthFailure.reauthorize("MCP 服务拒绝当前 OAuth 令牌，请重新授权");
        }
        return failure;
    }

    private static McpConnectionState state(RuntimeException failure) {
        if (failure instanceof McpOAuthFailure oauth) {
            return oauth.state();
        }
        if (httpStatus(failure) == 403) {
            return McpConnectionState.INSUFFICIENT_PERMISSIONS;
        }
        if (httpStatus(failure) == 401) {
            return McpConnectionState.NOT_AUTHORIZED;
        }
        return failure instanceof WorkbenchRejection ? McpConnectionState.INVALID_CONFIGURATION
                : McpConnectionState.NETWORK_FAILURE;
    }

    private static String redact(String text, Set<String> secrets) {
        String result = text == null ? "" : text;
        for (String secret : secrets) {
            result = result.replace(secret, "[已隐藏]");
        }
        return result;
    }

    private void requireSessionPermit(String server, SessionPermit permit) {
        if (permit != null && (!permit.active().getAsBoolean() || !sessionScopeCurrent(server, permit.version()))) {
            throw new NotDispatched();
        }
    }

    private Session newSession(Server server, Lease lease) {
        return newSession(server, lease, null);
    }

    private Session newSession(Server server, Lease lease, String draftRevision) {
        URI endpoint = server.endpoint();
        var transport = HttpClientStreamableHttpTransport.builder(endpoint.resolve("/").toString())
                .jsonMapper(SDK_JSON)
                .endpoint(endpoint.getRawPath()).resumableStreams(false).openConnectionOnStartup(false)
                .clientBuilder(HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER))
                .requestBuilder(HttpRequest.newBuilder().timeout(requestTimeout))
                .authorizationErrorHandler(McpHttpClientTransportAuthorizationErrorHandler.NOOP)
                .addHttpRequestCustomizer((request, method, uri, body, context) -> {
                    if (draftRevision != null) {
                        // 仅草稿探测可在落盘前初始化，不携带租约，不允许工具派发。
                        if (lease != null || !endpoint.equals(uri) || context.get(TOOL_DISPATCH) != null
                                || !draftRevision.equals(configuration.load().revision())) {
                            throw invalid("待连接配置已更新，请刷新后重试");
                        }
                        return;
                    }
                    Server live = configuration.load().servers().get(server.id());
                    if (!endpoint.equals(uri) || live == null || !live.enabled()
                            || !live.revision().equals(server.revision())) {
                        throw invalid("远端连接或凭据在发送前变更，调用未发送");
                    }
                    if (lease != null) {
                        credentials.requireCurrent(live, lease);
                        lease.headers().forEach(request::setHeader);
                    }
                    if (context.get(TOOL_DISPATCH) instanceof ToolDispatch dispatch) {
                        if (!sessionScopeCurrent(server.id(), dispatch.catalogueVersion)) {
                            throw new NotDispatched("远端工具目录已变更，操作未发送");
                        }
                        requireSessionPermit(server.id(), dispatch.permit);
                        if (!dispatch.pending.compareAndSet(true, false)) {
                            throw new NotDispatched();
                        }
                    }
                })
                .connectTimeout(requestTimeout).maxResponseSize(512 * 1024).build();
        var explicit = new ExplicitDiscoveryTransport(transport, () -> invalidateCatalogue(server));
        return new Session(McpClient.sync(explicit)
                .requestTimeout(requestTimeout).initializationTimeout(requestTimeout)
                .transportContextProvider(() -> {
                    ToolDispatch dispatch = toolDispatch.get();
                    return dispatch == null ? McpTransportContext.EMPTY
                            : McpTransportContext.create(Map.of(TOOL_DISPATCH, dispatch));
                })
                .enableCallToolSchemaCaching(false).build(), lease);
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
            if (cause instanceof McpOAuthFailure oauth) {
                return invalid(oauth.getMessage());
            }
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
            if (prior != null) {
                if (prior.server.generation() > server.generation()) {
                    throw invalid("MCP 连接已更新，调用未发送");
                }
                if (prior.server.revision().equals(server.revision())) {
                    return prior;
                }
            }
            replacement = new Connection(server);
            connections.put(server.id(), replacement);
        }
        if (prior != null) {
            prior.retire();
        }
        return replacement;
    }

    private synchronized Connection activeConnection(String id) {
        return connections.get(id);
    }

    private synchronized List<Connection> activeConnections() {
        return List.copyOf(connections.values());
    }

    private void retireConnection(Connection previous) {
        if (previous != null) {
            synchronized (this) {
                connections.remove(previous.server.id(), previous);
            }
            previous.retire();
        }
    }

    private void invalidateCatalogue(Server server) {
        synchronized (this) {
            Connection active = connections.get(server.id());
            if (active != null && active.server.revision().equals(server.revision())) {
                active.invalidateCatalogue();
            }
        }
    }

    private void retireChanged(List<Connection> observed, Map<String, Server> current) {
        for (Connection connection : observed) {
            Server server = current.get(connection.server.id());
            if (server == null || !server.revision().equals(connection.server.revision()) || !server.enabled()
                    || !configured(server)) {
                retireConnection(connection);
            }
        }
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
        final Lease lease;
        final ReentrantLock initializing = new ReentrantLock();
        int users;

        Session(McpSyncClient sdk, Lease lease) {
            this.sdk = sdk;
            this.lease = lease;
        }
    }

    private final class Connection {
        final Server server;
        Session current;
        Report catalogue;
        long epoch;
        boolean retired;
        volatile boolean ready;

        Connection(Server server) {
            this.server = server;
        }

        synchronized Report cached(Lease lease) {
            if (retired || catalogue == null || catalogue.tools().isEmpty()
                    || !catalogue.tools().getFirst().revision().equals(lease.revision(server))) {
                return null;
            }
            return catalogue;
        }

        synchronized long catalogueEpoch() {
            return epoch;
        }

        synchronized Report recordCatalogue(Session session, long observedEpoch, Report report) {
            if (retired || current != session || epoch != observedEpoch) {
                throw invalid("发现期间连接或目录已变更");
            }
            String version = catalogue == null ? UUID.randomUUID().toString() : catalogue.catalogueVersion();
            if (catalogue != null && !catalogue.tools().equals(report.tools())) {
                // 同一连接上较早开始的发现不能覆盖已经观察到的变化。
                epoch++;
                version = UUID.randomUUID().toString();
            }
            catalogue = new Report(report.status(), report.tools(), version);
            return catalogue;
        }

        synchronized boolean catalogueCurrent(String version) {
            return !retired && catalogue != null && catalogue.catalogueVersion().equals(version);
        }

        synchronized void invalidateCatalogue() {
            epoch++;
            catalogue = null;
        }

        Session acquire(Lease lease) {
            Session old = null;
            Session acquired;
            synchronized (this) {
                if (retired) {
                    throw invalid("宿主 MCP 连接已退役");
                }
                if (current == null || !current.lease.equals(lease)) {
                    old = idleCurrent();
                    current = newSession(server, lease);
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
                    if (discovering && failure != null) {
                        invalidateCatalogue();
                    }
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
