package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.WorkbenchRejection;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** SQLite 按连接保留代次和删除意图。文件仍是设置来源，历史审批只引用当时的版本。 */
final class McpLifecycle {
    static final String ABSENT = "absent";
    static final String PRESET = "preset";

    record Snapshot(long sequence, String digest, Map<String, Long> generations, String frozen) {
        String revision() {
            return versioned(sequence, digest);
        }
    }

    record Deletion(String id, long generation, String expectedRevision) {}

    // 启停及工具策略仅改变路由代次。OAuth 授权另外绑定端点、认证配置和连接实例。
    record Owner(String key, boolean explicitInstance) {
        static Owner of(String id, McpConfiguration.Entry entry) {
            String key = McpConfiguration.digest(id + "\n" + entry.url() + "\n" + entry.allowLoopbackHttp()
                    + "\n" + entry.oauth() + "\n" + entry.instanceId());
            return new Owner(key, entry.instanceId() != null);
        }
    }

    private record Entry(String id, String fingerprint, long generation, String deletingRevision, String owner) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    // 由 McpConfiguration 的快照锁保护。只跳过同一进程仍在进行的删除意图。
    private Deletion activeDeletion;
    private Snapshot cached;

    McpLifecycle(DataSource database) {
        jdbc = new JdbcTemplate(database);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(database));
    }

    Snapshot observe(String digest, Map<String, String> fingerprints, Supplier<Map<String, Owner>> readOwners) {
        if (cached != null && digest.equals(cached.digest())) {
            return cached;
        }
        Map<String, Owner> owners = readOwners.get();
        cached = transactions.execute(status -> {
            observeDigest(digest);
            var generations = new HashMap<String, Long>();
            var unseen = new HashMap<>(fingerprints);
            for (Entry entry : jdbc.query("""
                    SELECT id,fingerprint,generation,deleting_revision,oauth_owner FROM mcp_connection_lifecycle
                    """, (rs, i) -> new Entry(rs.getString(1), rs.getString(2), rs.getLong(3),
                            rs.getString(4), rs.getString(5)))) {
                String current = unseen.remove(entry.id());
                if (current == null) {
                    current = ABSENT;
                }
                long generation = entry.generation();
                if (activeDeletion == null || !activeDeletion.id().equals(entry.id())) {
                    boolean changed = !entry.fingerprint().equals(current);
                    Owner owner = owners.get(entry.id());
                    String key = owner == null ? null : owner.key();
                    // 从 V16 升级时尚无归属摘要，只有原配置指纹仍匹配才能继承。
                    boolean changedOwner = entry.owner() == null ? changed : !entry.owner().equals(key);
                    if (changedOwner || changed && entry.deletingRevision() != null) {
                        clearGrant(entry.id());
                    }
                    if (!Objects.equals(entry.owner(), key)) {
                        jdbc.update("UPDATE mcp_connection_lifecycle SET oauth_owner=? WHERE id=?", key, entry.id());
                    }
                    if (changed || entry.deletingRevision() != null) {
                        generation++;
                        jdbc.update("""
                                UPDATE mcp_connection_lifecycle SET fingerprint=?,generation=?,deleting_revision=NULL
                                WHERE id=?
                                """, current, generation, entry.id());
                    }
                }
                generations.put(entry.id(), generation);
            }
            unseen.forEach((id, fingerprint) -> {
                // 保留旧版内置预设的只读路由。手工/用户连接从新代次开始，涵盖升级时缺失的条目。
                long generation = fingerprint.equals(PRESET) ? 0 : 1;
                Owner owner = owners.get(id);
                // V15 没有 instanceId。新指定的实例不得承接旧版同名记录。
                if (owner != null && owner.explicitInstance()) {
                    clearGrant(id);
                }
                jdbc.update("""
                        INSERT INTO mcp_connection_lifecycle(id,fingerprint,generation,oauth_owner) VALUES(?,?,?,?)
                        """, id, fingerprint, generation, owner == null ? null : owner.key());
                generations.put(id, generation);
            });
            // 旧版孤立授权可能从来没有生命周期行，须从授权表反向核对。文件不可读时不会进入此事务。
            jdbc.update("""
                    DELETE FROM workbench_mcp_oauth WHERE NOT EXISTS (
                        SELECT 1 FROM mcp_connection_lifecycle c
                        WHERE c.id=workbench_mcp_oauth.connection AND c.oauth_owner IS NOT NULL)
                    """);
            long sequence = jdbc.queryForObject("SELECT sequence FROM mcp_config_revision WHERE singleton=1", Long.class);
            String frozen = activeDeletion == null ? null : activeDeletion.id();
            return new Snapshot(sequence, digest, Map.copyOf(generations), frozen);
        });
        return cached;
    }

    void unreadable() {
        observeDigest("unreadable");
        cached = null;
    }

    private void observeDigest(String digest) {
        jdbc.update("UPDATE mcp_config_revision SET digest=?,sequence=sequence+1 WHERE singleton=1 AND digest<>?",
                digest, digest);
    }

    /** 先取得 SQLite 写锁。准入与冻结不能同时成功，远端 I/O 和文件替换在事务外执行。 */
    String reserve(Snapshot snapshot, Deletion deletion) {
        cached = null;
        transactions.executeWithoutResult(status -> {
            if (jdbc.update("""
                    UPDATE mcp_config_revision SET sequence=sequence+1 WHERE singleton=1 AND sequence=? AND digest=?
                    """, snapshot.sequence(), snapshot.digest()) != 1) {
                throw busy("mcp.json 已更新，请刷新后重新编辑");
            }
            if (deletion == null) {
                return;
            }
            if (jdbc.update("""
                    UPDATE mcp_connection_lifecycle SET deleting_revision=?
                    WHERE id=? AND generation=? AND deleting_revision IS NULL AND fingerprint NOT IN ('absent','preset')
                    """, deletion.expectedRevision(), deletion.id(), deletion.generation()) != 1) {
                throw busy("连接已更新，请刷新后重试");
            }
            if (jdbc.queryForObject("""
                    SELECT count(*) FROM external_approval a WHERE a.server=?
                    AND a.state IN ('EXECUTING','UNKNOWN') AND (a.state='EXECUTING' OR NOT EXISTS (
                        SELECT 1 FROM external_action_resolution x WHERE x.invocation_id=a.invocation_id))
                    """, Integer.class, deletion.id()) != 0) {
                throw busy("连接仍有在途或结果未知的外部操作");
            }
        });
        activeDeletion = deletion;
        return versioned(snapshot.sequence() + 1, snapshot.digest());
    }

    /**
     * 文件替换成功后原子提交墓碑和授权清理。失败时，后续观察实际配置并恢复遗留意图。
     * 同名预设回到其固定端点，并取得独立的新版本。
     */
    void finish(Deletion deletion) {
        transactions.executeWithoutResult(status -> {
            String fingerprint = McpConfiguration.GITHUB_ID.equals(deletion.id()) ? PRESET : ABSENT;
            if (jdbc.update("""
                    UPDATE mcp_connection_lifecycle SET fingerprint=?,generation=generation+1,deleting_revision=NULL,oauth_owner=NULL
                    WHERE id=? AND generation=? AND deleting_revision=?
                    """, fingerprint, deletion.id(), deletion.generation(), deletion.expectedRevision()) != 1) {
                throw busy("删除状态已更新，请刷新连接");
            }
            clearGrant(deletion.id());
        });
    }

    void cancel(Deletion deletion) {
        jdbc.update("""
                UPDATE mcp_connection_lifecycle SET deleting_revision=NULL
                WHERE id=? AND generation=? AND deleting_revision=?
                """, deletion.id(), deletion.generation(), deletion.expectedRevision());
    }

    void release() {
        activeDeletion = null;
        cached = null;
    }

    private void clearGrant(String id) {
        jdbc.update("DELETE FROM workbench_mcp_oauth WHERE connection=?", id);
        jdbc.update("UPDATE mcp_connection_lifecycle SET refresh_pending=0 WHERE id=?", id);
    }

    static String versioned(long generation, String digest) {
        return generation + ":" + digest;
    }

    static boolean isCurrent(JdbcTemplate jdbc, String id, String revision) {
        int separator = revision == null ? -1 : revision.indexOf(':');
        long generation = separator < 0 ? 0 : Long.parseLong(revision.substring(0, separator));
        return isCurrent(jdbc, id, generation);
    }

    static boolean isCurrent(JdbcTemplate jdbc, String id, long generation) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM mcp_connection_lifecycle WHERE id=? AND generation=?
                AND deleting_revision IS NULL AND fingerprint<>'absent'
                """, Integer.class, id, generation) == 1;
    }

    static void requireInstance(JdbcTemplate jdbc, String id, String revision) {
        if (!isCurrent(jdbc, id, revision)) {
            throw busy("MCP 连接已变更或正在删除，操作未发送");
        }
    }

    private static WorkbenchRejection busy(String message) {
        return new WorkbenchRejection(WorkbenchRejection.Kind.BUSY, message);
    }
}
