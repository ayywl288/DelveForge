package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.RunCapabilities.ExecutionPolicy;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
            Map<String, Map<String, List<JsonNode>>> argumentConstraints, Map<String, McpApprovalPolicy> approvals) {}

    record Server(String id, Entry entry, String revision, boolean legacy) {
        URI endpoint() {
            return entry.url();
        }

        boolean enabled() {
            return entry.enabled();
        }

        ExecutionPolicy policy(String name) {
            return entry.toolPolicies().getOrDefault(name, ExecutionPolicy.DENY);
        }

        Map<String, List<JsonNode>> constraints(String name) {
            return entry.argumentConstraints().getOrDefault(name, Map.of());
        }

        McpApprovalPolicy approval(String name) {
            return entry.approvals().getOrDefault(name, McpApprovalPolicy.ARGUMENTS_ONLY);
        }
    }

    record InvalidServer(String id, boolean enabled, String reason) {}

    record Loaded(Map<String, Server> servers, List<InvalidServer> invalid, String problem) {}

    private final Path file;
    private final SkillInputFiles files;
    private final ObjectMapper configJson;
    private final Server preset;
    private final Function<String, String> environment;

    McpConfiguration(Path root, ObjectMapper json, boolean issuesEnabled, URI issuesEndpoint,
            Function<String, String> environment) {
        Path directory = root.toAbsolutePath().normalize();
        this.file = directory.resolve("mcp.json");
        this.files = SkillInputFiles.forRoot(directory);
        this.configJson = json.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        this.environment = environment;
        Entry legacy = new Entry(issuesEnabled, "streamable-http", issuesEndpoint, false, LEGACY_TOKEN,
                Map.of(), List.of("issue_read"), Map.of("issue_read", ExecutionPolicy.ALLOW), Map.of(), Map.of());
        this.preset = server(GITHUB_ID, legacy, true);
    }

    Loaded load() {
        JsonNode root;
        try {
            byte[] bytes = files.read(file, MAX_FILE_BYTES);
            if (bytes.length > MAX_FILE_BYTES) {
                return problem("宿主 mcp.json 超过 64 KiB，请减少配置项");
            }
            root = configJson.readTree(bytes);
        } catch (NoSuchFileException absent) {
            return new Loaded(Map.of(preset.id(), preset), List.of(), null);
        } catch (IOException malformed) {
            return problem("无法读取宿主 mcp.json，请检查 JSON、链接和读取权限");
        }
        if (root == null || !root.isObject() || root.size() != 1 || !root.path("mcpServers").isObject()) {
            return problem("宿主 mcp.json 必须包含 mcpServers 对象");
        }
        JsonNode sources = root.path("mcpServers");
        if (sources.size() + (sources.has(GITHUB_ID) ? 0 : 1) > MAX_SERVERS) {
            return problem("MCP 连接数量超过 " + MAX_SERVERS + "，请减少配置项");
        }
        Map<String, Server> servers = new LinkedHashMap<>();
        var invalid = new ArrayList<InvalidServer>();
        for (var source : sources.properties()) {
            String id = source.getKey();
            if (!ID.matcher(id).matches()) {
                invalid.add(new InvalidServer("mcpServers[" + (servers.size() + invalid.size() + 1) + "]",
                        false, "连接 ID 必须由 1 到 40 个小写字母、数字、连字符或下划线组成"));
                continue;
            }
            boolean enabled = source.getValue().path("enabled").asBoolean();
            try {
                Entry entry = configJson.treeToValue(source.getValue(), Entry.class);
                if (entry == null) {
                    throw invalid("连接配置必须是对象");
                }
                servers.put(id, server(id, normalize(entry), false));
            } catch (WorkbenchRejection failure) {
                invalid.add(new InvalidServer(id, enabled, failure.getMessage()));
            } catch (IOException | IllegalArgumentException malformed) {
                invalid.add(new InvalidServer(id, enabled, "连接配置无效，请检查字段类型及策略值"));
            }
        }
        if (!sources.has(preset.id())) {
            servers.put(preset.id(), preset);
        }
        return new Loaded(Map.copyOf(servers), List.copyOf(invalid), null);
    }

    private static Loaded problem(String reason) {
        return new Loaded(Map.of(), List.of(), reason);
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
        if (!allowed.containsAll(policies.keySet()) || policies.values().stream().anyMatch(value -> value == null)
                || !allowed.containsAll(constraints.keySet())) {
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
        return new Entry(entry.enabled(), entry.transport(), url, entry.allowLoopbackHttp(), bearer,
                Map.copyOf(headers), allowed.stream().distinct().sorted().toList(), Map.copyOf(policies),
                Map.copyOf(constraints), Map.copyOf(approvals));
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

    private Server server(String id, Entry entry, boolean legacy) {
        ObjectNode canonical = configJson.valueToTree(entry);
        if (entry.approvals().isEmpty()) {
            // 没有审批规则的既有只读路由沿用一期的配置摘要。
            canonical.remove("approvals");
        }
        return new Server(id, entry, digest(id + "\n" + legacy + "\n" + canonical), legacy);
    }

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static boolean credentialReference(String value) {
        return value != null && (LEGACY_TOKEN.equals(value) || value.matches("DELVEFORGE_MCP_[A-Z0-9_]{1,80}"));
    }

    static void removeCredentialsFrom(Map<String, String> environment) {
        environment.keySet().removeIf(name -> LEGACY_TOKEN.equalsIgnoreCase(name)
                || name.toUpperCase(Locale.ROOT).startsWith("DELVEFORGE_MCP_"));
    }

    static WorkbenchRejection invalid(String reason) {
        return new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, reason);
    }
}
