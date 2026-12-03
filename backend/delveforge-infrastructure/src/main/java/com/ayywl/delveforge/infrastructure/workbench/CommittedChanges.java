package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.WorkbenchChanges;
import com.ayywl.delveforge.application.workbench.WorkbenchChanges.Change;
import com.ayywl.delveforge.application.workbench.WorkbenchChanges.Part;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashSet;
import java.util.Set;

/** 聚合本事务的公开变化；回滚时与业务行一起丢弃，提交回调只唤醒观察者。 */
public final class CommittedChanges {
    private final WorkbenchChanges sink;

    public CommittedChanges(WorkbenchChanges sink) {
        this.sink = sink;
    }

    public void mark(Part part, String scope) {
        mark(part, scope, null);
    }

    public void mark(Part part, String scope, String id) {
        if (sink == WorkbenchChanges.NONE) {
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            // 自动提交语句必须在 JDBC 成功返回后调用。
            sink.changed(part, scope, id);
            return;
        }
        Batch batch = (Batch) TransactionSynchronizationManager.getResource(this);
        if (batch == null) {
            batch = new Batch();
            TransactionSynchronizationManager.bindResource(this, batch);
            TransactionSynchronizationManager.registerSynchronization(batch);
        }
        batch.changes.add(new Change(part, scope, id));
    }

    private final class Batch implements TransactionSynchronization {
        private final Set<Change> changes = new LinkedHashSet<>();

        @Override
        public void suspend() {
            TransactionSynchronizationManager.unbindResource(CommittedChanges.this);
        }

        @Override
        public void resume() {
            TransactionSynchronizationManager.bindResource(CommittedChanges.this, this);
        }

        @Override
        public void afterCommit() {
            sink.committed(changes);
        }

        @Override
        public void afterCompletion(int status) {
            TransactionSynchronizationManager.unbindResource(CommittedChanges.this);
        }
    }
}
