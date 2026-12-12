package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.Server;
import com.ayywl.delveforge.infrastructure.workbench.McpOAuthProtocol.Client;
import com.ayywl.delveforge.infrastructure.workbench.McpOAuthProtocol.Tokens;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DataAccessException;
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

    record Grant(String id, String configuration, Client client, Tokens tokens, McpConnectionState blocked) {
        Grant blockedForRefresh() {
            return new Grant(id, configuration, client, null, McpConnectionState.REAUTHORIZATION_REQUIRED);
        }
    }

    private record Ciphertext(byte[] bytes, boolean refreshing) {}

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

    Stored read(Server server) {
        return read(server.id(), McpLifecycle.Owner.of(server.id(), server.entry()).key(), server.generation());
    }

    Stored read(String connection) {
        return read(connection, null, null);
    }

    private Stored read(String connection, String owner, Long generation) {
        try {
            var records = jdbc.query("""
                    SELECT o.ciphertext,c.refresh_pending FROM workbench_mcp_oauth o
                    JOIN mcp_connection_lifecycle c ON c.id=o.connection
                    WHERE o.connection=? AND c.oauth_owner IS NOT NULL AND c.deleting_revision IS NULL
                    AND (? IS NULL OR (c.oauth_owner=? AND c.generation=?))
                    """, (rs, index) -> new Ciphertext(rs.getBytes(1), rs.getBoolean(2)),
                    connection, owner, owner, generation);
            if (records.isEmpty()) {
                return Stored.EMPTY;
            }
            Ciphertext record = records.getFirst();
            byte[] plain = protection.transform(record.bytes(), scope(connection), false);
            try {
                Stored stored = json.readValue(plain, Stored.class);
                if (record.refreshing() && stored.grant() != null) {
                    return new Stored(stored.registration(), stored.grant().blockedForRefresh());
                }
                return stored;
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        } catch (IOException | RuntimeException unavailable) {
            throw inaccessible();
        }
    }

    /** 先持久化轮换标记。仅网络暂时失败允许恢复原授权，成功时随新密文一起提交。 */
    void refreshing(Server server, boolean pending) {
        try {
            if (jdbc.update("""
                    UPDATE mcp_connection_lifecycle SET refresh_pending=?
                    WHERE id=? AND generation=? AND deleting_revision IS NULL AND oauth_owner=? AND refresh_pending=?
                    """, pending, server.id(), server.generation(),
                    McpLifecycle.Owner.of(server.id(), server.entry()).key(), !pending) != 1) {
                throw incompatible("OAuth 授权或连接已变更，请重新核对授权");
            }
        } catch (DataAccessException unavailable) {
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
                if (jdbc.update("""
                        UPDATE mcp_connection_lifecycle SET refresh_pending=0
                        WHERE id=? AND generation=? AND deleting_revision IS NULL AND oauth_owner=?
                        """, id, server.generation(), McpLifecycle.Owner.of(id, server.entry()).key()) != 1) {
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
