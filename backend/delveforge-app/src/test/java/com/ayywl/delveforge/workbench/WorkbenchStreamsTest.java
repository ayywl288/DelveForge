package com.ayywl.delveforge.workbench;

import com.ayywl.delveforge.application.workbench.WorkbenchChanges.Part;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(10)
class WorkbenchStreamsTest {
    private static final ConversationFeed.Scope A = new ConversationFeed.Scope("A", "P");
    private static final ConversationFeed.Scope B = new ConversationFeed.Scope("B", "P");
    private static final ConversationFeed.Cursor CURSOR = new ConversationFeed.Cursor(0, 0, Map.of());

    private record Sent(String name, Map<String, Object> data) {}

    private static class Output implements WorkbenchStreams.Output {
        final BlockingQueue<Sent> events = new LinkedBlockingQueue<>();
        final CountDownLatch ended = new CountDownLatch(1);
        volatile Consumer<String> beforeSend = name -> {};

        @Override
        public void send(String name, Map<String, Object> data) {
            beforeSend.accept(name);
            events.add(new Sent(name, data));
        }

        @Override
        public void heartbeat() {
            send("heartbeat", Map.of());
        }

        @Override
        public void complete() {
            ended.countDown();
        }

        Sent next(String name) throws InterruptedException {
            var event = events.poll(3, TimeUnit.SECONDS);
            assertNotNull(event);
            assertEquals(name, event.name());
            return event;
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(3, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static ConversationFeed reader() {
        var feed = mock(ConversationFeed.class);
        when(feed.snapshot(any(), anyBoolean())).thenReturn(new ConversationFeed.Frame(
                Map.of("messages", List.of()), CURSOR, Set.of()));
        when(feed.update(any(), any(), anySet(), anySet(), anySet())).thenAnswer(call ->
                new ConversationFeed.Frame(Map.of("parts", call.getArgument(2, Set.class),
                        "runs", call.getArgument(3, Set.class), "calls", call.getArgument(4, Set.class)), CURSOR, Set.of()));
        return feed;
    }

    @Test
    void registerReadSendAndBackToIdleKeepEveryDirtyScope() throws Exception {
        var feed = reader();
        var reading = new CountDownLatch(1);
        var resumeRead = new CountDownLatch(1);
        when(feed.snapshot(A, true)).thenAnswer(call -> {
            reading.countDown();
            await(resumeRead);
            return new ConversationFeed.Frame(Map.of("messages", List.of()), CURSOR, Set.of());
        });
        var writing = new CountDownLatch(1);
        var resumeWrite = new CountDownLatch(1);
        var output = new Output();
        output.beforeSend = name -> {
            if ("snapshot".equals(name)) {
                writing.countDown();
                await(resumeWrite);
            }
        };
        try (var streams = new WorkbenchStreams()) {
            var subscription = streams.register(A);
            streams.changed(Part.INPUTS, "A");
            subscription.start(feed, output);
            await(reading);
            streams.changed(Part.RECORDS, "A");
            streams.changed(Part.RUN, "B", "private-run");
            resumeRead.countDown();
            await(writing);
            streams.changed(Part.TOOLS, "A", "one");
            streams.changed(Part.ENVIRONMENT, "P");
            streams.changed(Part.PREVIEWS, "other-project");
            streams.changed(Part.FOREGROUNDS, null);
            resumeWrite.countDown();
            output.next("snapshot");
            var update = output.next("update").data();
            assertEquals(Set.of(Part.INPUTS, Part.RECORDS, Part.TOOLS, Part.ENVIRONMENT, Part.FOREGROUNDS),
                    update.get("parts"));
            assertEquals(Set.of(), update.get("runs"));
            assertEquals(Set.of("one"), update.get("calls"));

            // 在最后一次写入内再次提交，此时工作线程即将回到等待。
            output.beforeSend = name -> {
                output.beforeSend = unused -> {};
                streams.changed(Part.MODEL, "A");
            };
            streams.changed(Part.CATALOG, null);
            assertEquals(Set.of(Part.CATALOG), output.next("update").data().get("parts"));
            output.beforeSend = name -> {};
            assertEquals(Set.of(Part.MODEL), output.next("update").data().get("parts"));
            subscription.close();
        }
    }

    @Test
    void idleHeartbeatDoesNotReadBusinessStateAndFailureClosesStaleConnection() throws Exception {
        var feed = reader();
        var output = new Output();
        try (var streams = new WorkbenchStreams(Duration.ofMillis(5))) {
            streams.register(A).start(feed, output);
            output.next("snapshot");
            output.next("heartbeat");
            output.next("heartbeat");
            verify(feed, never()).update(any(), any(), anySet(), anySet(), anySet());
            when(feed.update(eq(A), any(), anySet(), anySet(), anySet())).thenThrow(new IllegalStateException());
            streams.changed(Part.RECORDS, "A");
            await(output.ended);
            var next = new Output();
            streams.register(A).start(feed, next);
            next.next("snapshot");
        }
    }

    @Test
    void slowReaderKeepsOnlyBoundedKeysAndDoesNotBlockAnotherReader() throws Exception {
        var feed = reader();
        var stalled = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var slow = new Output();
        slow.beforeSend = name -> {
            if ("update".equals(name)) {
                stalled.countDown();
                await(resume);
            }
        };
        var fast = new Output();
        try (var streams = new WorkbenchStreams()) {
            streams.register(A).start(feed, slow);
            streams.register(B).start(feed, fast);
            slow.next("snapshot");
            fast.next("snapshot");
            streams.changed(Part.TOOLS, "A", "call");
            await(stalled);
            for (int i = 0; i < 1000; i++) {
                streams.changed(Part.TOOLS, "A", "call");
            }
            streams.changed(Part.RUN, "B", "B1");
            assertEquals(Set.of("B1"), fast.next("update").data().get("runs"));
            assertEquals(1, slow.ended.getCount());
            for (int i = 0; i <= WorkbenchStreams.MAX_DIRTY_KEYS; i++) {
                streams.changed(Part.RUN, "A", "run-" + i);
            }
            resume.countDown();
            await(slow.ended);
            streams.changed(Part.INPUTS, "B");
            assertEquals(Set.of(Part.INPUTS), fast.next("update").data().get("parts"));
        }
    }
}
