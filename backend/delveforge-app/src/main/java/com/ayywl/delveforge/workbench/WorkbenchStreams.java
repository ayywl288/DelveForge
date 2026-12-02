package com.ayywl.delveforge.workbench;

import com.ayywl.delveforge.application.workbench.WorkbenchChanges;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;

import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;

/** 每个页面独占一个串行写线程。发布方只合并有界的失效标记，永远不读库或写网络。 */
@Component
final class WorkbenchStreams implements WorkbenchChanges, AutoCloseable {
    interface Output {
        void send(String event, Map<String, Object> fields) throws IOException;

        void heartbeat() throws IOException;

        void complete();
    }

    private record Batch(Set<Part> parts, Set<String> runs, Set<String> tools) {}

    private static final int MAX_CONNECTIONS = 32;
    static final int MAX_DIRTY_KEYS = 64;
    private static final System.Logger LOG = System.getLogger(WorkbenchStreams.class.getName());

    private final Set<Subscription> connections = new CopyOnWriteArraySet<>();
    private final Duration heartbeat;
    private boolean stopping;

    WorkbenchStreams() {
        this(Duration.ofSeconds(15));
    }

    WorkbenchStreams(Duration heartbeat) {
        this.heartbeat = heartbeat;
    }

    synchronized Subscription register(ConversationFeed.Scope scope) {
        if (stopping || connections.size() >= MAX_CONNECTIONS) {
            throw new WorkbenchRejection(WorkbenchRejection.Kind.BUSY, "订阅连接已满，请稍后重连");
        }
        var subscription = new Subscription(scope);
        connections.add(subscription);
        return subscription;
    }

    @Override
    public void changed(Part part, String scope, String id) {
        committed(Set.of(new Change(part, scope, id)));
    }

    @Override
    public void committed(Set<Change> changes) {
        for (var subscription : connections) {
            subscription.markCommitted(changes);
        }
    }

    @Override
    @EventListener(ContextClosedEvent.class)
    public synchronized void close() {
        stopping = true;
        connections.forEach(Subscription::close);
    }

    final class Subscription {
        private final ConversationFeed.Scope scope;
        private final ArrayBlockingQueue<Boolean> wake = new ArrayBlockingQueue<>(1);
        private final EnumSet<Part> dirty = EnumSet.noneOf(Part.class);
        private final Set<String> runs = new LinkedHashSet<>();
        private final Set<String> tools = new LinkedHashSet<>();
        private volatile boolean closed;
        private Thread writer;

        private Subscription(ConversationFeed.Scope scope) {
            this.scope = scope;
        }

        private boolean interested(Part part, String target) {
            return switch (part) {
                case RECORDS, INPUTS, RUN, TOOLS, MODEL -> scope.conversation().equals(target);
                case PREVIEWS, ENVIRONMENT, CONVERSATIONS -> scope.project().equals(target);
                case FOREGROUNDS, CATALOG, INVENTORY, PROJECTS -> true;
            };
        }

        private synchronized void markCommitted(Set<Change> changes) {
            // 同一提交的回执、Run 和移除一起交给该连接；发送线程不会拆取半批标记。
            for (var change : changes) {
                if (interested(change.part(), change.scope())) {
                    mark(change.part(), change.id());
                }
            }
        }

        private synchronized void mark(Part part, String id) {
            if (closed) {
                return;
            }
            dirty.add(part);
            if (part == Part.RUN || part == Part.TOOLS) {
                Set<String> ids = part == Part.RUN ? runs : tools;
                if (runs.size() + tools.size() >= MAX_DIRTY_KEYS && !ids.contains(id)) {
                    // 慢读者失去增量追赶能力时结束本连接，由新首帧恢复。
                    closed = true;
                } else {
                    ids.add(id);
                }
            }
            wake.offer(true);
        }

        void start(ConversationFeed feed, Output output) {
            synchronized (this) {
                if (!closed) {
                    if (writer == null) {
                        writer = Thread.ofPlatform().daemon().name("workbench-sse").start(() -> drain(feed, output));
                    }
                    return;
                }
            }
            connections.remove(this);
            output.complete();
        }

        private synchronized Batch take() {
            // 取走标记与清理唤醒信号原子完成。之后提交的变化会留下下一轮信号。
            var batch = new Batch(EnumSet.copyOf(dirty), Set.copyOf(runs), Set.copyOf(tools));
            dirty.clear();
            runs.clear();
            tools.clear();
            wake.clear();
            return batch;
        }

        private void drain(ConversationFeed feed, Output output) {
            boolean disconnected = false;
            try {
                var cursor = sendSnapshot(feed, output);
                while (!closed) {
                    wake.poll(heartbeat.toMillis(), TimeUnit.MILLISECONDS);
                    Batch batch = take();
                    if (closed) {
                        break;
                    }
                    if (batch.parts().isEmpty()) {
                        output.heartbeat();
                        continue;
                    }
                    var frame = feed.update(scope, cursor, batch.parts(), batch.runs(), batch.tools());
                    if (!frame.fields().isEmpty()) {
                        output.send("update", frame.fields());
                    }
                    cursor = frame.cursor();
                    frame.more().forEach(part -> mark(part, null));
                }
            } catch (IOException gone) {
                // Servlet 容器会对写失败进行错误分派。
                disconnected = true;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException failure) {
                LOG.log(System.Logger.Level.WARNING, "工作台订阅刷新失败：" + failure.getClass().getSimpleName());
            } finally {
                closed = true;
                try {
                    if (!disconnected) {
                        output.complete();
                    }
                } finally {
                    connections.remove(this);
                }
            }
        }

        private ConversationFeed.Cursor sendSnapshot(ConversationFeed feed, Output output) throws IOException {
            var first = feed.snapshot(scope, true);
            if (!closed) {
                output.send("snapshot", first.fields());
            }
            return first.cursor();
        }

        synchronized void close() {
            closed = true;
            wake.offer(true);
            if (writer == null) {
                connections.remove(this);
            } else {
                writer.interrupt();
            }
        }
    }
}
