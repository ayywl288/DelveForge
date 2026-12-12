package com.ayywl.delveforge.application.workbench;

import com.ayywl.delveforge.application.workbench.ExternalAction.SessionAccess;
import com.ayywl.delveforge.application.workbench.RemoteTools.SessionPermit;
import com.ayywl.delveforge.application.workbench.RemoteTools.SessionScope;
import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 进程内的浏览器会话授权。Run 只在首次受理时绑定，重试或继续不能改绑。 */
public final class McpApprovalSessions {
    private static final Duration LIFETIME = Duration.ofMinutes(30);
    private static final int MAX_SESSIONS = 64;
    private static final int MAX_RUNS = 512;

    private record ScopeKey(String conversation, String server) {}

    private record Grant(SessionScope scope) {}

    private record BrowserSession(String id, Instant expiresAt, Map<ScopeKey, Grant> grants) {}

    private record Binding(String conversation, BrowserSession session) {}

    private final Clock clock;
    private final Map<String, BrowserSession> sessions = new HashMap<>();
    private final Map<String, Binding> byRun = new LinkedHashMap<>();

    public McpApprovalSessions(Clock clock) {
        this.clock = clock;
    }

    public synchronized void bind(String run, String conversation, String client) {
        if (client == null || !client.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            return;
        }
        prune();
        BrowserSession session = sessions.get(client);
        if (session == null && sessions.size() < MAX_SESSIONS) {
            session = new BrowserSession(client, clock.instant().plus(LIFETIME), new HashMap<>());
            sessions.put(client, session);
        }
        if (session != null && byRun.size() < MAX_RUNS) {
            byRun.putIfAbsent(run, new Binding(conversation, session));
        }
    }

    public synchronized boolean owns(String run, String conversation, String client) {
        Binding binding = byRun.get(run);
        return binding != null && binding.conversation().equals(conversation)
                && binding.session().id().equals(client) && current(binding.session());
    }

    public synchronized void grant(String run, String conversation, String client, SessionScope scope) {
        if (owns(run, conversation, client)) {
            byRun.get(run).session().grants().put(new ScopeKey(conversation, scope.server()), new Grant(scope));
        }
    }

    public synchronized Optional<SessionPermit> permit(String run, String conversation, RemoteTool route,
            SessionScope live) {
        Binding binding = byRun.get(run);
        if (binding == null || !binding.conversation().equals(conversation) || !current(binding.session())) {
            return Optional.empty();
        }
        BrowserSession session = binding.session();
        ScopeKey key = new ScopeKey(conversation, route.server());
        Grant grant = session.grants().get(key);
        if (grant == null) {
            return Optional.empty();
        }
        if (!key.server().equals(live.server()) || !grant.scope().version().equals(live.version())) {
            session.grants().remove(key);
            return Optional.empty();
        }
        if (!grant.scope().tools().contains(route) || !live.tools().contains(route)) {
            return Optional.empty();
        }
        return Optional.of(new SessionPermit(live.version(), () -> active(session, key, grant)));
    }

    public synchronized List<SessionAccess> grants(String conversation, String client, RemoteTools remote) {
        BrowserSession session = sessions.get(client);
        if (session == null || !current(session)) {
            return List.of();
        }
        session.grants().entrySet().removeIf(entry ->
                !remote.sessionScopeCurrent(entry.getKey().server(), entry.getValue().scope().version()));
        return session.grants().entrySet().stream()
                .filter(entry -> entry.getKey().conversation().equals(conversation))
                .map(entry -> new SessionAccess(entry.getKey().server(), entry.getValue().scope().tools().size(),
                        session.expiresAt().toString()))
                .sorted(java.util.Comparator.comparing(SessionAccess::server))
                .toList();
    }

    public synchronized void revoke(String conversation, String client, String server) {
        BrowserSession session = sessions.get(client);
        if (session != null) {
            session.grants().remove(new ScopeKey(conversation, server));
        }
    }

    public synchronized void end(String client) {
        sessions.remove(client);
        prune();
    }

    private synchronized boolean active(BrowserSession session, ScopeKey key, Grant grant) {
        return current(session) && session.grants().get(key) == grant;
    }

    private boolean current(BrowserSession session) {
        return sessions.get(session.id()) == session && clock.instant().isBefore(session.expiresAt());
    }

    private void prune() {
        sessions.values().removeIf(session -> !clock.instant().isBefore(session.expiresAt()));
        byRun.values().removeIf(binding -> !current(binding.session()));
    }
}
