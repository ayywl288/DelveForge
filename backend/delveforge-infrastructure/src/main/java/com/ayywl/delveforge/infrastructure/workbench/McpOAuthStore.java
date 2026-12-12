package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.Server;
import com.ayywl.delveforge.infrastructure.workbench.McpOAuthProtocol.Client;
import com.ayywl.delveforge.infrastructure.workbench.McpOAuthProtocol.Tokens;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.util.Arrays;
import java.util.function.Function;

import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFailure.incompatible;

/** 一个连接的注册和授权使用同一条加密记录，轮换时原子替换整条记录。 */
final class McpOAuthStore {
    record Registration(String binding, String clientId) {}

    record Grant(String id, String configuration, Client client, Tokens tokens, McpConnectionState blocked) {}

    record Stored(Registration registration, Grant grant) {
        static final Stored EMPTY = new Stored(null, null);
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final HostCredentialProtection protection;

    McpOAuthStore(DataSource database, ObjectMapper json, Function<String, String> environment) {
        this.jdbc = new JdbcTemplate(database);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(database));
        this.json = json;
        this.protection = new HostCredentialProtection(environment);
    }

    Stored read(String connection) {
        try {
            var records = jdbc.query("SELECT ciphertext FROM workbench_mcp_oauth WHERE connection=?",
                    (rs, index) -> rs.getBytes(1), connection);
            if (records.isEmpty()) {
                return Stored.EMPTY;
            }
            byte[] plain = protection.transform(records.getFirst(), scope(connection), false);
            try {
                return json.readValue(plain, Stored.class);
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        } catch (IOException | RuntimeException unavailable) {
            throw inaccessible();
        }
    }

    void write(Server server, Stored value) {
        String id = server.id();
        try {
            byte[] encrypted = Stored.EMPTY.equals(value) ? null
                    : protection.transform(json.writeValueAsBytes(value), scope(id), true);
            transactions.executeWithoutResult(status -> {
                // 文件变化可能先于滞后的刷新或 401 回执。只允许当前代次保存凭据。
                if (!McpLifecycle.isCurrent(jdbc, id, server.generation())) {
                    throw incompatible("MCP 连接配置已更新，请刷新后重试");
                }
                if (encrypted == null) {
                    jdbc.update("DELETE FROM workbench_mcp_oauth WHERE connection=?", id);
                } else {
                    jdbc.update("""
                            INSERT INTO workbench_mcp_oauth(connection, ciphertext) VALUES(?, ?)
                            ON CONFLICT(connection) DO UPDATE SET ciphertext=excluded.ciphertext
                            """, id, encrypted);
                }
            });
        } catch (McpOAuthFailure changed) {
            throw changed;
        } catch (IOException | RuntimeException unavailable) {
            throw inaccessible();
        }
    }

    private static String scope(String connection) {
        return "mcp-oauth-v1:" + connection;
    }

    private static McpOAuthFailure inaccessible() {
        return incompatible("无法使用宿主 OAuth 凭据存储，请检查 Windows 用户或宿主主密钥");
    }
}
