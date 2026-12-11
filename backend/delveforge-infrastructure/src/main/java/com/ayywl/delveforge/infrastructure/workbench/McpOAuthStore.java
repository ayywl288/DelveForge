package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.infrastructure.workbench.McpOAuthProtocol.Client;
import com.ayywl.delveforge.infrastructure.workbench.McpOAuthProtocol.Tokens;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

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
    private final ObjectMapper json;
    private final HostCredentialProtection protection;

    McpOAuthStore(DataSource database, ObjectMapper json, Function<String, String> environment) {
        this.jdbc = new JdbcTemplate(database);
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

    void write(String connection, Stored value) {
        try {
            if (Stored.EMPTY.equals(value)) {
                jdbc.update("DELETE FROM workbench_mcp_oauth WHERE connection=?", connection);
                return;
            }
            byte[] encrypted = protection.transform(json.writeValueAsBytes(value), scope(connection), true);
            jdbc.update("""
                    INSERT INTO workbench_mcp_oauth(connection, ciphertext) VALUES(?, ?)
                    ON CONFLICT(connection) DO UPDATE SET ciphertext=excluded.ciphertext
                    """, connection, encrypted);
        } catch (IOException | RuntimeException unavailable) {
            throw inaccessible();
        }
    }

    void removeConnection(String id) {
        int active = jdbc.queryForObject("""
                SELECT count(*) FROM external_approval a WHERE a.server=?
                AND (a.state='EXECUTING' OR (a.state='UNKNOWN' AND NOT EXISTS (
                    SELECT 1 FROM external_action_resolution x WHERE x.invocation_id=a.invocation_id)))
                """, Integer.class, id);
        if (active != 0) {
            throw new WorkbenchRejection(WorkbenchRejection.Kind.BUSY, "连接仍有在途或结果未知的外部操作");
        }
        write(id, Stored.EMPTY);
    }

    private static String scope(String connection) {
        return "mcp-oauth-v1:" + connection;
    }

    private static McpOAuthFailure inaccessible() {
        return incompatible("无法使用宿主 OAuth 凭据存储，请检查 Windows 用户或宿主主密钥");
    }
}
