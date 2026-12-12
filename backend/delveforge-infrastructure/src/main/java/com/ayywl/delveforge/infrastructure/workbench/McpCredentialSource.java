package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.Server;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.digest;
import static com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.invalid;

/** MCP 会话统一取得宿主凭据租约，OAuth、环境变量凭据和无认证共享同一个发送边界。 */
final class McpCredentialSource {
    record Lease(String grant, Map<String, String> headers, Set<String> secrets) {
        String revision(Server server) {
            // 审批和 Run 保存同一个路由摘要。正常刷新不改变其授权身份。
            if (grant == null) {
                return server.revision();
            }
            return McpLifecycle.versioned(server.generation(), digest(server.revision() + "\n" + grant));
        }
    }

    private final McpConfiguration configuration;
    private final McpOAuthCredentials oauth;

    McpCredentialSource(McpConfiguration configuration, McpOAuthCredentials oauth) {
        this.configuration = configuration;
        this.oauth = oauth;
    }

    Lease acquire(Server server) {
        if (server.oauth() != null) {
            return oauth.acquire(server);
        }
        Map<String, String> headers = configuration.credentials(server);
        // 宿主凭据没有 OAuth 授权 ID。按稳定请求头顺序绑定身份，替换凭据后旧 Run 不得复用。
        String identity = null;
        if (!headers.isEmpty() && !server.legacy()) {
            var material = new StringBuilder();
            new TreeMap<>(headers).forEach((name, value) -> material.append(name).append(':').append(value).append('\n'));
            identity = digest(material.toString());
        }
        return new Lease(identity, headers, headerSecrets(headers));
    }

    void requireCurrent(Server server, Lease lease) {
        if (server.oauth() != null) {
            oauth.requireCurrent(server, lease);
        } else if (!configuration.credentials(server).equals(lease.headers())) {
            throw invalid("宿主凭据在发送前变更，调用未发送");
        }
    }

    Set<String> knownSecrets(Lease lease) {
        var secrets = new HashSet<>(lease.secrets());
        secrets.addAll(oauth.knownSecrets());
        for (Server server : configuration.load().servers().values()) {
            if (server.oauth() == null) {
                try {
                    secrets.addAll(headerSecrets(configuration.credentials(server)));
                } catch (WorkbenchRejection missing) {
                    // 当前请求自己的租约仍用于去敏。
                }
            }
        }
        return secrets;
    }

    private static Set<String> headerSecrets(Map<String, String> headers) {
        var secrets = new HashSet<String>();
        headers.forEach((name, value) -> secrets.add("Authorization".equals(name) ? value.substring(7) : value));
        return Set.copyOf(secrets);
    }
}
