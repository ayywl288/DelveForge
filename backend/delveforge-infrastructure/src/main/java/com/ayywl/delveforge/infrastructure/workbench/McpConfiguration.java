package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.RunCapabilities.ExecutionPolicy;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.infrastructure.workbench.McpConnectionSettings.Authentication;
import com.ayywl.delveforge.infrastructure.workbench.McpConnectionSettings.OAuth;
import com.ayywl.delveforge.infrastructure.workbench.McpLifecycle.Deletion;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

/** 只从宿主数据目录读取连接；配置中保存凭据引用，实际值仅用于宿主请求。 */
final class McpConfiguration {
    static final int MAX_SERVERS = 8;
    static final int MAX_ALLOWED = 16;
    static final String LEGACY_TOKEN = "DELVEFORGE_GITHUB_MCP_TOKEN";
    static final String GITHUB_ID = "github-issues";
    static final URI GITHUB_ISSUES = URI.create("https://api.githubcopilot.com/mcp/x/issues/readonly");
    private static final int MAX_FILE_BYTES = 64 * 1024;
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,39}");
    private static final Pattern HEADER = Pattern.compile("[A-Za-z][A-Za-z0-9-]{0,63}");
    private static final Set<String> RESERVED_HEADERS = Set.of("accept", "accept-encoding", "connection",
            "content-length", "content-type", "cookie", "expect", "host", "last-event-id", "mcp-protocol-version",
            "mcp-session-id", "proxy-authorization", "transfer-encoding", "upgrade");

    record Entry(boolean enabled, String transport, URI url, boolean allowLoopbackHttp, String bearerTokenEnv,
            Map<String, String> credentialHeaders, List<String> allowedTools, Map<String, ExecutionPolicy> toolPolicies,
            Map<String, Map<String, List<JsonNode>>> argumentConstraints, Map<String, McpApprovalPolicy> approvals,
            OAuth oauth, boolean discoverTools, boolean automaticAuthentication, UUID instanceId) {}

    record Server(String id, Entry entry, long generation, String revision, boolean legacy) {
        URI endpoint() {
            return entry.url();
        }

        boolean enabled() {
            return entry.enabled();
        }

        OAuth oauth() {
            return entry.oauth();
        }

        McpConnectionSettings settings() {
            Authentication authentication = oauth() != null ? Authentication.OAUTH
                    : entry.bearerTokenEnv() != null || !entry.credentialHeaders().isEmpty()
                            ? Authentication.HOST_CREDENTIALS : Authentication.NONE;
            return new McpConnectionSettings(id, enabled(), endpoint(), entry.allowLoopbackHttp(), authentication,
                    entry.bearerTokenEnv(), entry.credentialHeaders(), oauth());
        }

        ExecutionPolicy policy(String name) {
            ExecutionPolicy configured = entry.toolPolicies().getOrDefault(name,
                    entry.discoverTools() ? ExecutionPolicy.ASK : ExecutionPolicy.DENY);
            if (configured == ExecutionPolicy.ASK
                    && (entry.bearerTokenEnv() != null || !entry.credentialHeaders().isEmpty())) {
                return ExecutionPolicy.REQUIRE_APPROVAL;
            }
            return configured;
        }

        Map<String, List<JsonNode>> constraints(String name) {
            return entry.argumentConstraints().getOrDefault(name, Map.of());
        }

        McpApprovalPolicy approval(String name) {
            return entry.approvals().getOrDefault(name, McpApprovalPolicy.ARGUMENTS_ONLY);
        }
    }

    record InvalidServer(String id, boolean enabled, String reason) {}

    record Loaded(Map<String, Server> servers, List<InvalidServer> invalid, String problem, String revision) {}

    private record ConfigFile(ObjectNode root, String digest) {}

    private record Observed(ConfigFile file, McpLifecycle.Snapshot state) {
        long generation(String id) {
            return state.generations().getOrDefault(lifecycleId(id), 0L);
        }

        boolean frozen(String id) {
            return lifecycleId(id).equals(state.frozen());
        }
    }

    @FunctionalInterface
    interface FileReplacement {
        void replace(Path staged, Path target) throws IOException;
    }

    private final McpLifecycle lifecycle;
    // 管理请求串行。目录替换期间只冻结目标，发现和发送仍可读取其他连接的快照。
    private final Object snapshots = new Object();
    private final Path file;
    private final SkillInputFiles files;
    private final ObjectMapper configJson;
    private final Entry preset;
    private final Function<String, String> environment;
    private final FileReplacement replacement;

    McpConfiguration(Path root, ObjectMapper json, boolean issuesEnabled, URI issuesEndpoint,
            Function<String, String> environment, McpLifecycle lifecycle, FileReplacement replacement) {
        Path directory = root.toAbsolutePath().normalize();
        this.file = directory.resolve("mcp.json");
        this.files = SkillInputFiles.forRoot(directory);
        this.configJson = json.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        this.lifecycle = lifecycle;
        this.environment = environment;
        this.replacement = replacement;
        this.preset = new Entry(issuesEnabled, "streamable-http", issuesEndpoint, false, LEGACY_TOKEN,
                Map.of(), List.of("issue_read"), Map.of("issue_read", ExecutionPolicy.ALLOW), Map.of(), Map.of(),
                null, false, false, null);
    }

    Loaded load() {
        Observed snapshot;
        try {
            snapshot = observe();
        } catch (WorkbenchRejection failure) {
            return new Loaded(Map.of(), List.of(), failure.getMessage(), null);
        }
        JsonNode sources = snapshot.file().root().path("mcpServers");
        Map<String, Server> servers = new LinkedHashMap<>();
        var invalid = new ArrayList<InvalidServer>();
        int index = 0;
        for (var source : sources.properties()) {
            index++;
            String id = source.getKey();
            if (snapshot.frozen(id)) {
                continue;
            }
            if (!ID.matcher(id).matches()) {
                invalid.add(new InvalidServer(invalidId(index),
                        false, "连接 ID 必须由 1 到 40 个小写字母、数字、连字符或下划线组成"));
                continue;
            }
            boolean enabled = source.getValue().path("enabled").asBoolean();
            try {
                servers.put(id, server(id, parse(source.getValue()), snapshot.generation(id), false));
            } catch (WorkbenchRejection failure) {
                invalid.add(new InvalidServer(id, enabled, failure.getMessage()));
            } catch (IOException | IllegalArgumentException malformed) {
                invalid.add(new InvalidServer(id, enabled, "连接配置无效，请检查字段类型及策略值"));
            }
        }
        if (!sources.has(GITHUB_ID) && !snapshot.frozen(GITHUB_ID)) {
            servers.put(GITHUB_ID, server(GITHUB_ID, preset, snapshot.generation(GITHUB_ID), true));
        }
        return new Loaded(Map.copyOf(servers), List.copyOf(invalid), null, snapshot.state().revision());
    }

    private Observed observe() {
        synchronized (snapshots) {
            try {
                ConfigFile current;
                try {
                    current = readFile();
                } catch (WorkbenchRejection failure) {
                    if (lifecycle != null) {
                        lifecycle.unreadable();
                    }
                    throw failure;
                }
                if (lifecycle == null) {
                    return new Observed(current, new McpLifecycle.Snapshot(0L, current.digest(), Map.of(), null));
                }
                var fingerprints = new LinkedHashMap<String, String>();
                current.root().path("mcpServers").properties().forEach(field -> fingerprints.put(
                        lifecycleId(field.getKey()),
                        digest(field.getValue().toString())));
                fingerprints.putIfAbsent(GITHUB_ID, McpLifecycle.PRESET);
                return new Observed(current, lifecycle.observe(current.digest(), fingerprints,
                        () -> oauthOwners(current.root().path("mcpServers"))));
            } catch (DataAccessException | TransactionException failure) {
                throw unavailable();
            }
        }
    }

    private Map<String, McpLifecycle.Owner> oauthOwners(JsonNode sources) {
        var owners = new LinkedHashMap<String, McpLifecycle.Owner>();
        for (var field : sources.properties()) {
            String id = field.getKey();
            if (!ID.matcher(id).matches() || !field.getValue().hasNonNull("oauth")) {
                continue;
            }
            try {
                Entry entry = parse(field.getValue());
                if (entry.oauth() != null) {
                    owners.put(id, McpLifecycle.Owner.of(id, entry));
                }
            } catch (IOException | IllegalArgumentException | WorkbenchRejection invalidEntry) {
                // 文件可读但该项无有效 OAuth 配置，不允许它承接旧授权。
            }
        }
        return owners;
    }

    private static String lifecycleId(String id) {
        return ID.matcher(id).matches() ? id : "invalid:" + digest(id);
    }

    private static String invalidId(int index) {
        return "mcpServers[" + index + "]";
    }

    private ConfigFile readFile() {
        try {
            byte[] bytes = files.read(file, MAX_FILE_BYTES);
            if (bytes.length > MAX_FILE_BYTES) {
                throw invalid("宿主 mcp.json 超过 64 KiB，请减少配置项");
            }
            if (!(configJson.readTree(bytes) instanceof ObjectNode root)
                    || root.size() != 1 || !root.path("mcpServers").isObject()) {
                throw invalid("宿主 mcp.json 必须包含 mcpServers 对象");
            }
            checkCount(root.path("mcpServers"));
            return new ConfigFile(root, digest(bytes));
        } catch (NoSuchFileException absent) {
            ObjectNode root = configJson.createObjectNode();
            root.putObject("mcpServers");
            return new ConfigFile(root, McpLifecycle.ABSENT);
        } catch (IOException malformed) {
            throw invalid("无法读取宿主 mcp.json，请检查 JSON、链接和读取权限");
        }
    }

    static void atomicReplace(Path staged, Path target) throws IOException {
        Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void checkCount(JsonNode sources) {
        if (sources.size() + (sources.has(GITHUB_ID) ? 0 : 1) > MAX_SERVERS) {
            throw invalid("MCP 连接数量超过 " + MAX_SERVERS + "，请减少配置项");
        }
    }

    private Entry parse(JsonNode input) throws IOException {
        if (!input.isObject()) {
            throw invalid("连接配置必须是对象");
        }
        try {
            return normalize(configJson.treeToValue(input, Entry.class));
        } catch (McpOAuthFailure failure) {
            throw invalid(failure.getMessage());
        }
    }

    /** 仅编辑连接字段。手工维护的工具权限和审阅约束按原 JSON 保留。 */
    synchronized Server save(McpConnectionSettings settings, String expectedRevision, boolean create,
            boolean automaticAuthentication) {
        return configure(settings, expectedRevision, create, automaticAuthentication, true);
    }

    /** 快连探测与正式保存共用校验，草稿不占用连接 ID，也不推进配置版本。 */
    synchronized Server draft(McpConnectionSettings settings, String expectedRevision) {
        return configure(settings, expectedRevision, true, true, false);
    }

    private Server configure(McpConnectionSettings settings, String expectedRevision, boolean create,
            boolean automaticAuthentication, boolean commit) {
        if (settings == null || settings.authentication() == null || settings.url() == null) {
            throw invalid("请填写 MCP 端点和认证方式");
        }
        McpConnectionSettings.requireId(settings.id());
        Observed snapshot = observe();
        requireRevision(snapshot.state().revision(), expectedRevision);
        ObjectNode sources = (ObjectNode) snapshot.file().root().path("mcpServers");
        JsonNode existing = sources.get(settings.id());
        if ((create && existing != null) || (!create && existing == null)
                || existing == null && GITHUB_ID.equals(settings.id())) {
            throw invalid("连接 ID 已存在或无法编辑，请刷新连接后重试");
        }
        if (existing != null && !(existing instanceof ObjectNode)) {
            throw invalid("原连接格式无效，请在 mcp.json 中修复");
        }
        ObjectNode next = existing == null ? configJson.createObjectNode() : (ObjectNode) existing;
        Authentication auth = settings.authentication();
        if (auth == Authentication.OAUTH && settings.oauth() == null
                || auth == Authentication.HOST_CREDENTIALS && settings.bearerTokenEnv() == null
                        && (settings.credentialHeaders() == null || settings.credentialHeaders().isEmpty())) {
            throw invalid("请填写所选认证方式的配置");
        }
        if (create) {
            next.put("instanceId", UUID.randomUUID().toString());
            next.put("discoverTools", true);
        }
        if (automaticAuthentication) {
            next.put("automaticAuthentication", true);
        } else {
            next.remove("automaticAuthentication");
        }
        next.put("enabled", settings.enabled());
        next.put("transport", "streamable-http");
        next.put("url", settings.url().toString());
        next.put("allowLoopbackHttp", settings.allowLoopbackHttp());
        next.remove(List.of("bearerTokenEnv", "credentialHeaders", "oauth"));
        if (auth == Authentication.OAUTH) {
            next.set("oauth", configJson.valueToTree(settings.oauth()));
        }
        if (auth == Authentication.HOST_CREDENTIALS) {
            if (settings.bearerTokenEnv() != null) {
                next.put("bearerTokenEnv", settings.bearerTokenEnv());
            }
            if (settings.credentialHeaders() != null && !settings.credentialHeaders().isEmpty()) {
                next.set("credentialHeaders", configJson.valueToTree(settings.credentialHeaders()));
            }
        }
        sources.set(settings.id(), next);
        checkCount(sources);
        Entry entry;
        try {
            entry = parse(next);
        } catch (IOException malformed) {
            throw invalid("连接配置无效，请检查字段类型及策略值");
        }
        if (!commit) {
            return server(settings.id(), entry, snapshot.generation(settings.id()), false);
        }
        persist(snapshot, null);
        Observed current = observe();
        if (!next.equals(current.file().root().path("mcpServers").get(settings.id()))) {
            throw revisionChanged();
        }
        return server(settings.id(), entry, current.generation(settings.id()), false);
    }

    synchronized long remove(String id, String expectedRevision) {
        Observed snapshot = observe();
        requireRevision(snapshot.state().revision(), expectedRevision);
        ObjectNode sources = (ObjectNode) snapshot.file().root().path("mcpServers");
        String key = id;
        if (!ID.matcher(id).matches()) {
            // 非法键仅以当前快照中的序号展示，避免将原始键暴露给页面。
            key = null;
            int index = 0;
            for (var entry : sources.properties()) {
                index++;
                if (!ID.matcher(entry.getKey()).matches() && id.equals(invalidId(index))) {
                    key = entry.getKey();
                    break;
                }
            }
        }
        if (key == null || sources.remove(key) == null) {
            throw invalid("连接不存在或已更新，请刷新后重试");
        }
        long generation = snapshot.generation(key);
        persist(snapshot, new Deletion(lifecycleId(key), generation, expectedRevision));
        return generation;
    }

    private void persist(Observed before, Deletion deletion) {
        if (lifecycle == null) {
            throw unavailable();
        }
        Path staged = null;
        boolean reserved = false;
        boolean attempted = false;
        try {
            byte[] bytes = configJson.writerWithDefaultPrettyPrinter().writeValueAsBytes(before.file().root());
            if (bytes.length > MAX_FILE_BYTES) {
                throw invalid("MCP 配置超过 64 KiB，请减少配置项");
            }
            staged = Files.createTempFile(file.getParent(), "mcp-config-", ".tmp");
            try (var output = FileChannel.open(staged, StandardOpenOption.WRITE)) {
                var buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    output.write(buffer);
                }
                output.force(true);
            }

            String reservedRevision;
            synchronized (snapshots) {
                Observed current = observe();
                requireRevision(current.state().revision(), before.state().revision());
                reservedRevision = lifecycle.reserve(current.state(), deletion);
                reserved = true;
            }
            // 目录和数据库操作结束后再核对。普通文件 API 无法阻止随后的无锁外部写入。
            requireRevision(observe().state().revision(), reservedRevision);
            attempted = true;
            replacement.replace(staged, file);
            if (deletion != null) {
                synchronized (snapshots) {
                    lifecycle.finish(deletion);
                }
            }
        } catch (IOException failure) {
            if (reserved && deletion != null) {
                if (!originalFileVisible(before)) {
                    throw new WorkbenchRejection(WorkbenchRejection.Kind.RETRYABLE, "删除状态待确认，请刷新连接");
                }
                cancel(deletion);
            }
            throw invalid("无法保存 MCP 配置，请检查目录权限及文件系统的原子替换支持");
        } catch (WorkbenchRejection failure) {
            if (reserved && !attempted && deletion != null) {
                cancel(deletion);
            }
            throw failure;
        } catch (DataAccessException | TransactionException failure) {
            throw unavailable();
        } finally {
            if (reserved) {
                synchronized (snapshots) {
                    lifecycle.release();
                }
            }
            if (staged != null) {
                try {
                    Files.deleteIfExists(staged);
                } catch (IOException ignored) {
                    // 暂存文件只含用户可读的配置。
                }
            }
        }
    }

    private void cancel(Deletion deletion) {
        synchronized (snapshots) {
            try {
                lifecycle.cancel(deletion);
            } catch (DataAccessException | TransactionException failure) {
                throw unavailable();
            }
        }
    }

    private boolean originalFileVisible(Observed before) {
        try {
            return readFile().digest().equals(before.file().digest());
        } catch (WorkbenchRejection unavailable) {
            return false;
        }
    }

    private static void requireRevision(String current, String expected) {
        if (!current.equals(expected)) {
            throw revisionChanged();
        }
    }

    private static WorkbenchRejection revisionChanged() {
        return new WorkbenchRejection(WorkbenchRejection.Kind.BUSY, "mcp.json 已更新，请刷新后重新编辑");
    }

    private static WorkbenchRejection unavailable() {
        return new WorkbenchRejection(WorkbenchRejection.Kind.RETRYABLE, "MCP 配置状态存储不可用，请刷新连接");
    }

    private static Entry normalize(Entry entry) {
        URI url = entry.url();
        if (entry.enabled() || url != null) {
            if (!"streamable-http".equals(entry.transport())) {
                throw invalid("transport 必须为 streamable-http");
            }
            boolean loopback = url != null && ("127.0.0.1".equals(url.getHost()) || "[::1]".equals(url.getHost()));
            if (url == null || url.getHost() == null || url.getRawUserInfo() != null || url.getRawQuery() != null
                    || url.getRawFragment() != null || url.getRawPath().isEmpty()
                    || !("https".equals(url.getScheme())
                        || entry.allowLoopbackHttp() && loopback && "http".equals(url.getScheme()))) {
                throw invalid("url 必须为 HTTPS 且包含端点路径，本机 HTTP 需显式启用");
            }
        }
        String bearer = entry.bearerTokenEnv();
        if (bearer != null && !credentialReference(bearer)) {
            throw invalid("bearerTokenEnv 必须引用 DELVEFORGE_MCP_ 开头的宿主环境变量");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (entry.credentialHeaders() != null) {
            if (entry.credentialHeaders().size() > 4) {
                throw invalid("每个连接最多配置四个凭据请求头");
            }
            entry.credentialHeaders().forEach((name, reference) -> {
                String key = name.toLowerCase(Locale.ROOT);
                if (!HEADER.matcher(name).matches() || RESERVED_HEADERS.contains(key)
                        || key.equals("authorization") || !credentialReference(reference)
                        || headers.putIfAbsent(key, reference) != null) {
                    throw invalid("credentialHeaders 中有无效、保留或重复的请求头或凭据引用");
                }
            });
        }
        List<String> allowed = entry.allowedTools() == null ? List.of() : entry.allowedTools();
        if (allowed.size() > MAX_ALLOWED || allowed.stream().anyMatch(name -> name == null
                || name.isBlank() || name.length() > 128 || name.chars().anyMatch(Character::isISOControl))) {
            throw invalid("allowedTools 超出上限或包含无效的工具名");
        }
        Map<String, ExecutionPolicy> policies = entry.toolPolicies() == null ? Map.of() : entry.toolPolicies();
        Map<String, Map<String, List<JsonNode>>> constraints = entry.argumentConstraints() == null ? Map.of()
                : entry.argumentConstraints();
        if (policies.size() > MAX_ALLOWED || constraints.size() > MAX_ALLOWED
                || policies.values().stream().anyMatch(value -> value == null)
                || !entry.discoverTools() && (!allowed.containsAll(policies.keySet())
                        || !allowed.containsAll(constraints.keySet()))) {
            throw invalid("策略和参数约束必须应用到 allowedTools 中的工具");
        }
        for (var fields : constraints.values()) {
            if (fields == null || fields.size() > 16 || fields.values().stream().anyMatch(values ->
                    values == null || values.isEmpty() || values.size() > 32 || values.stream().anyMatch(value ->
                            value == null || !(value.isTextual() || value.isBoolean() || value.isNumber())))) {
                throw invalid("参数约束必须是非空的标量允许值列表");
            }
        }
        Map<String, McpApprovalPolicy> approvals = entry.approvals() == null ? Map.of() : entry.approvals();
        approvals.forEach((name, approval) -> {
            if (approval == null || policies.get(name) != ExecutionPolicy.REQUIRE_APPROVAL) {
                throw invalid("approvals 只能配置需要审批的工具");
            }
            approval.validate(policies);
        });
        OAuth oauth = entry.oauth();
        if (oauth != null) {
            if (bearer != null || !headers.isEmpty()) {
                throw invalid("OAuth 连接不能同时使用宿主令牌或凭据请求头");
            }
            if (url == null) {
                throw invalid("OAuth 连接必须配置端点");
            }
            oauth = oauth.normalized(url, entry.allowLoopbackHttp());
        }
        return new Entry(entry.enabled(), entry.transport(), url, entry.allowLoopbackHttp(), bearer,
                Map.copyOf(headers), allowed.stream().distinct().sorted().toList(), Map.copyOf(policies),
                Map.copyOf(constraints), Map.copyOf(approvals), oauth, entry.discoverTools(),
                entry.automaticAuthentication(), entry.instanceId());
    }

    Map<String, String> credentials(Server server) {
        Map<String, String> resolved = new LinkedHashMap<>();
        if (server.entry().bearerTokenEnv() != null) {
            resolved.put("Authorization", "Bearer " + credential(server.entry().bearerTokenEnv()));
        }
        server.entry().credentialHeaders().forEach((header, reference) -> resolved.put(header, credential(reference)));
        return Map.copyOf(resolved);
    }

    private String credential(String name) {
        String value = environment.apply(name);
        if (value == null || value.isBlank() || value.length() > 8192 || !value.equals(value.strip())
                || value.chars().anyMatch(c -> c < 32 || c > 126)) {
            throw invalid("缺少可用的宿主凭据，请检查后端进程的环境变量");
        }
        return value;
    }

    private Server server(String id, Entry entry, long generation, boolean legacy) {
        ObjectNode canonical = configJson.valueToTree(entry);
        if (entry.instanceId() == null) {
            canonical.remove("instanceId");
        }
        if (entry.approvals().isEmpty()) {
            // 没有审批规则的既有只读路由沿用一期的配置摘要。
            canonical.remove("approvals");
        }
        if (entry.oauth() == null) {
            canonical.remove("oauth");
        }
        String revision = digest(id + "\n" + legacy + "\n" + canonical);
        return new Server(id, entry, generation,
                generation == 0 ? revision : McpLifecycle.versioned(generation, revision), legacy);
    }

    static String digest(String value) {
        return digest(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String digest(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static boolean credentialReference(String value) {
        return value != null && (LEGACY_TOKEN.equals(value) || value.matches("DELVEFORGE_MCP_[A-Z0-9_]{1,80}"));
    }

    static void removeCredentialsFrom(Map<String, String> environment) {
        environment.keySet().removeIf(name -> LEGACY_TOKEN.equalsIgnoreCase(name)
                || "DELVEFORGE_CREDENTIAL_MASTER_KEY".equalsIgnoreCase(name)
                || name.toUpperCase(Locale.ROOT).startsWith("DELVEFORGE_MCP_"));
    }

    static WorkbenchRejection invalid(String reason) {
        return new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, reason);
    }
}
