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

    public enum Authentication {
        NONE, HOST_CREDENTIALS, OAUTH
    }

    public enum Registration {
        DYNAMIC, PRE_REGISTERED
    }

    public record OAuth(Registration registration, String clientId, URI issuer, List<String> scopes,
            String redirectHost) {
        OAuth normalized(URI resource, boolean allowLoopbackHttp) {
            if (registration == null) {
                throw invalid("请选择 OAuth 客户端注册方式");
            }
            if (registration == Registration.PRE_REGISTERED
                    && (issuer == null || clientId == null || !clientId.matches("[!-~]{1,512}"))) {
                throw invalid("预注册公有客户端必须配置授权服务器 issuer 和 Client ID");
            }
            if (registration == Registration.DYNAMIC && clientId != null) {
                throw invalid("动态注册连接由服务端分配 Client ID");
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
            return new OAuth(registration, clientId, issuer,
                    scopes == null ? List.of() : scopes.stream().distinct().sorted().toList(), host);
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
