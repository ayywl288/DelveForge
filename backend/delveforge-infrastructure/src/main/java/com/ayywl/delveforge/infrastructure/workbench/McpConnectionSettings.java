package com.ayywl.delveforge.infrastructure.workbench;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.digest;
import static com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.invalid;

/** 工作台可编辑的连接字段。工具允许列表与执行策略由 mcp.json 管理。 */
public record McpConnectionSettings(String id, boolean enabled, URI url, boolean allowLoopbackHttp,
        Authentication authentication, String bearerTokenEnv, Map<String, String> credentialHeaders, OAuth oauth) {
    public static final String CALLBACK_PREFIX = "/api/workbench/mcp/oauth/callback/";
    static final String CLIENT_ID_REQUIRED = "复制回调 URI，填入服务已注册的公有应用 Client ID 后再授权";

    public enum Authentication {
        NONE, HOST_CREDENTIALS, OAUTH
    }

    public enum Registration {
        DYNAMIC, PRE_REGISTERED, AUTO
    }

    public record OAuth(Registration registration, String clientId, URI issuer, List<String> scopes,
            String redirectHost) {
        OAuth normalized(URI resource, boolean allowLoopbackHttp) {
            if (registration == null) {
                throw invalid("请选择 OAuth 客户端注册方式");
            }
            String registeredId = clientId;
            if (registration == Registration.PRE_REGISTERED) {
                if (issuer == null) {
                    throw invalid("预注册公有客户端必须配置授权服务器 issuer");
                }
                // 旧验收配置里的占位值和空白字段都表示尚未配置 Application ID。
                if (clientId == null || clientId.isBlank() || "replace-in-workbench".equals(clientId.trim())) {
                    registeredId = null;
                } else if (!clientId.matches("[!-~]{1,512}")) {
                    throw invalid("Client ID 必须为 1 到 512 个可见 ASCII 字符");
                }
            }
            if (registration != Registration.PRE_REGISTERED && clientId != null) {
                throw invalid("仅预注册连接可手动指定 Client ID");
            }
            if (issuer != null) {
                McpOAuthProtocol.validateIssuer(issuer, resource, allowLoopbackHttp);
            }
            if (scopes != null && (scopes.size() > 32 || scopes.stream().anyMatch(
                    scope -> scope == null || !scope.matches("[\\x21\\x23-\\x5B\\x5D-\\x7E]{1,128}")))) {
                throw invalid("OAuth scope 无效");
            }
            String host = redirectHost == null ? "127.0.0.1" : redirectHost;
            if (!"127.0.0.1".equals(host) && !"localhost".equals(host)) {
                throw invalid("OAuth 回调主机必须为 127.0.0.1 或 localhost");
            }
            return new OAuth(registration, registeredId, issuer,
                    scopes == null ? List.of() : scopes.stream().distinct().sorted().toList(), host);
        }

        boolean needsClientId() {
            return registration == Registration.PRE_REGISTERED && clientId == null;
        }

        URI callback(String id, URI issuer, int port) {
            // 即使授权服务器未返回 iss，来自不同 issuer 的授权也有不同回调 URI。
            return URI.create("http://" + redirectHost + ":" + port + CALLBACK_PREFIX + id + "/"
                    + digest(issuer.toString()).substring(0, 32));
        }
    }

    static void requireId(String id) {
        if (id == null || !id.matches("[a-z0-9][a-z0-9_-]{0,39}")) {
            throw invalid("连接 ID 必须由 1 到 40 个小写字母、数字、连字符或下划线组成");
        }
    }
}
