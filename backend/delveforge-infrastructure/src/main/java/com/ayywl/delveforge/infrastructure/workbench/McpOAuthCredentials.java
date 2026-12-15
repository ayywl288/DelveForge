package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.Server;
import com.ayywl.delveforge.infrastructure.workbench.McpOAuthProtocol.Client;
import com.ayywl.delveforge.infrastructure.workbench.McpOAuthProtocol.Tokens;
import com.ayywl.delveforge.infrastructure.workbench.McpOAuthStore.Grant;
import com.ayywl.delveforge.infrastructure.workbench.McpOAuthStore.Registration;
import com.ayywl.delveforge.infrastructure.workbench.McpOAuthStore.Stored;

import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import static com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.digest;
import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFailure.incompatible;
import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFailure.network;
import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFailure.reauthorize;

/** 本机 OAuth 授权、回调与刷新按连接串行，令牌只在宿主及保护存储中流转。 */
final class McpOAuthCredentials {
    private static final Duration ATTEMPT_LIFETIME = Duration.ofMinutes(5);
    private static final long REFRESH_AHEAD_SECONDS = 30;
    private static final long REFRESH_RETRY_SECONDS = 5;

    private record Attempt(Server server, Client client, OAuth2AuthorizationRequest request,
            boolean requiresIssuer, Instant expiry, String draftRevision, Registration registration) {}

    // 只在当前进程短期复用已验证的客户端 ID，不缓存授权码、PKCE 或用户授权。
    private record DraftRegistration(String revision, Registration registration, Instant expires) {}

    private record Notice(String revision, McpOAuthFailure failure) {}

    private static final class Slot {
        final ReentrantLock lock = new ReentrantLock();
        volatile Attempt attempt;
        DraftRegistration draft;
        volatile String authorizingRevision;
        volatile Notice notice;
        volatile Stored stored = Stored.EMPTY;
        boolean loaded;
        volatile long generation = -1;
        long nextRefresh;
        McpOAuthFailure refreshFailure;
    }

    private final McpConfiguration configuration;
    private final McpOAuthStore store;
    private final McpOAuthProtocol protocol;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Slot> slots = new ConcurrentHashMap<>();

    McpOAuthCredentials(McpConfiguration configuration, McpOAuthStore store, McpOAuthProtocol protocol, Clock clock) {
        this.configuration = configuration;
        this.store = store;
        this.protocol = protocol;
        this.clock = clock;
    }

    URI begin(Server server, int port, Supplier<List<String>> challenge) {
        return begin(server, port, null, () -> protocol.discover(server, challenge.get(), port));
    }

    URI beginDiscovered(Server server, int port, String draftRevision, McpOAuthProtocol.Metadata metadata) {
        storage();
        return begin(server, port, draftRevision, () -> metadata);
    }

    private void requireBinding(Server server, String draftRevision) {
        if (draftRevision == null) {
            requireLive(server);
        } else if (!draftRevision.equals(configuration.load().revision())) {
            throw incompatible("MCP 连接配置已更新，请刷新后重试");
        }
    }

    private URI begin(Server server, int port, String draftRevision, Supplier<McpOAuthProtocol.Metadata> discovery) {
        Slot slot = slot(server.id());
        return locked(slot, () -> {
            requireBinding(server, draftRevision);
            slot.attempt = null;
            slot.authorizingRevision = server.revision();
            slot.notice = null;
            try {
                Stored stored = draftRevision == null ? load(server, slot) : Stored.EMPTY;
                var metadata = discovery.get();
                URI redirect = server.oauth().callback(server.id(), metadata.issuer(), port);
                String clientId = metadata.identity().clientId();
                if (slot.draft != null && (!slot.draft.revision().equals(draftRevision)
                        || !clock.instant().isBefore(slot.draft.expires()) || clientId != null)) {
                    slot.draft = null;
                }
                if (metadata.identity().registration() != null) {
                    String key = digest(server.endpoint() + "\n" + metadata.issuer() + "\n"
                            + metadata.identity().registration() + "\n" + redirect);
                    Registration registration = slot.draft == null ? stored.registration() : slot.draft.registration();
                    if (registration == null || !key.equals(registration.binding())) {
                        requireBinding(server, draftRevision);
                        registration = new Registration(key, protocol.register(metadata, redirect));
                        requireBinding(server, draftRevision);
                        if (draftRevision == null) {
                            save(server, slot, new Stored(registration, stored.grant()));
                        } else {
                            slot.draft = new DraftRegistration(draftRevision, registration,
                                    clock.instant().plus(ATTEMPT_LIFETIME));
                        }
                    }
                    stored = new Stored(registration, stored.grant());
                    clientId = registration.clientId();
                }
                requireBinding(server, draftRevision);
                Client client = new Client(clientId, metadata.issuer(), metadata.resource(), metadata.token(), redirect);
                OAuth2AuthorizationRequest request = McpOAuthProtocol.authorization(metadata, client, state());
                URI location;
                try {
                    location = URI.create(request.getAuthorizationRequestUri());
                } catch (IllegalArgumentException invalid) {
                    throw incompatible("OAuth 授权跳转地址构造失败")
                            .at(McpOAuthHttp.Stage.AUTHORIZE, McpOAuthFailure.Reason.REDIRECT_BUILD, 0);
                }
                slot.attempt = new Attempt(server, client, request, metadata.requiresResponseIssuer(),
                        clock.instant().plus(ATTEMPT_LIFETIME), draftRevision, stored.registration());
                return location;
            } catch (McpOAuthFailure failure) {
                slot.notice = new Notice(server.revision(), failure);
                throw failure;
            } finally {
                slot.authorizingRevision = null;
            }
        });
    }

    McpAuthorizationResult finish(String id, URI redirect, String state, String issuer, String code, boolean denied) {
        Slot slot = slots.get(id);
        if (slot == null || state == null || !state.matches("[A-Za-z0-9_-]{43}")) {
            return McpAuthorizationResult.INVALID_CALLBACK;
        }
        return locked(slot, () -> {
            Attempt attempt = slot.attempt;
            if (attempt == null || !matchesState(attempt, state) || !attempt.client().redirect().equals(redirect)) {
                return McpAuthorizationResult.INVALID_CALLBACK;
            }
            // 一个回调取得此绑定后，错误、取消与成功都只消费同一次授权。
            slot.attempt = null;
            Server server = attempt.server();
            slot.authorizingRevision = server.revision();
            McpAuthorizationResult stage = McpAuthorizationResult.CHANGED;
            try {
                requireBinding(server, attempt.draftRevision());
                if (!clock.instant().isBefore(attempt.expiry())) {
                    stage = McpAuthorizationResult.EXPIRED;
                    throw reauthorize("OAuth 授权已超时，请重新开始");
                }
                if ((issuer != null || attempt.requiresIssuer()) && !attempt.client().issuer().toString().equals(issuer)) {
                    stage = McpAuthorizationResult.ISSUER_REJECTED;
                    throw incompatible("OAuth 回调的授权服务器与当前授权不匹配");
                }
                if (denied) {
                    stage = McpAuthorizationResult.DENIED;
                    throw new McpOAuthFailure(McpConnectionState.NOT_AUTHORIZED, "OAuth 授权已取消或被拒绝");
                }
                if (code == null || !code.matches("[!-~]{1,4096}")) {
                    stage = McpAuthorizationResult.INVALID_CALLBACK;
                    throw incompatible("OAuth 回调未包含有效授权码");
                }
                stage = McpAuthorizationResult.TOKEN_REJECTED;
                Tokens tokens = protocol.exchange(attempt.client(), attempt.request(), code, clock.instant());
                if (!tokens.scopes().containsAll(server.oauth().scopes())) {
                    stage = McpAuthorizationResult.SCOPE_INSUFFICIENT;
                    throw insufficient();
                }
                stage = McpAuthorizationResult.CHANGED;
                requireBinding(server, attempt.draftRevision());
                if (attempt.draftRevision() != null) {
                    // 新连接只在授权码、权限和原配置版本都核对完成后落盘。
                    server = configuration.save(server.settings(), attempt.draftRevision(), true, true);
                }
                stage = McpAuthorizationResult.STORAGE_FAILED;
                Grant grant = new Grant(UUID.randomUUID().toString(), binding(server), attempt.client(), tokens, null);
                save(server, slot, new Stored(attempt.registration(), grant));
                slot.generation = server.generation();
                slot.draft = null;
                resetRefresh(slot);
                slot.notice = null;
                return McpAuthorizationResult.SAVED;
            } catch (WorkbenchRejection changed) {
                return McpAuthorizationResult.CHANGED;
            } catch (McpOAuthFailure failure) {
                if (stage == McpAuthorizationResult.TOKEN_REJECTED && failure.state() != McpConnectionState.NETWORK_FAILURE) {
                    slot.draft = null;
                }
                if (attempt.draftRevision() != null && stage == McpAuthorizationResult.STORAGE_FAILED) {
                    var current = configuration.load();
                    if (server.equals(current.servers().get(id))) {
                        try {
                            configuration.remove(id, current.revision());
                        } catch (WorkbenchRejection changed) {
                            return McpAuthorizationResult.STORAGE_FAILED;
                        }
                    }
                }
                slot.notice = new Notice(server.revision(), failure);
                if (stage == McpAuthorizationResult.TOKEN_REJECTED
                        && failure.state() == McpConnectionState.NETWORK_FAILURE) {
                    return McpAuthorizationResult.TOKEN_UNAVAILABLE;
                }
                return failure.resultOr(stage);
            } finally {
                slot.authorizingRevision = null;
            }
        });
    }

    /** 刷新与交互换授权串行。取出一次不可变的凭据租约，供 MCP 建立会话及执行前复核。 */
    McpCredentialSource.Lease acquire(Server server) {
        Slot slot = slot(server.id());
        return locked(slot, () -> {
            requireLive(server);
            Stored stored = load(server, slot);
            Grant grant = stored.grant();
            if (grant == null) {
                if (authorizing(server)) {
                    throw new McpOAuthFailure(McpConnectionState.AUTHORIZING, "正在等待浏览器完成 OAuth 授权");
                }
                if (notice(server) != null) {
                    throw slot.notice.failure();
                }
                throw new McpOAuthFailure(McpConnectionState.NOT_AUTHORIZED, "请在工作台授权此 MCP 连接");
            }
            if (grant.blocked() == McpConnectionState.INSUFFICIENT_PERMISSIONS) {
                throw insufficient();
            }
            if (grant.blocked() != null) {
                throw reauthorize("OAuth 授权已失效，请重新授权");
            }

            Tokens tokens = grant.tokens();
            Instant now = clock.instant();
            long remaining = tokens.expiresAt() == 0 ? Long.MAX_VALUE : tokens.expiresAt() - now.getEpochSecond();
            if (tokens.refreshToken() != null && remaining <= REFRESH_AHEAD_SECONDS) {
                if (now.getEpochSecond() >= slot.nextRefresh) {
                    tokens = refresh(server, slot, stored, grant, now);
                } else if (slot.refreshFailure != null) {
                    throw slot.refreshFailure;
                }
            }
            if (tokens.expiresAt() != 0 && tokens.expiresAt() <= clock.instant().getEpochSecond()) {
                block(server, slot, grant, McpConnectionState.REAUTHORIZATION_REQUIRED);
                throw reauthorize("OAuth 令牌已过期，请重新授权");
            }
            return lease(grant.id(), tokens);
        });
    }

    private Tokens refresh(Server server, Slot slot, Stored stored, Grant grant, Instant now) {
        if (slot.refreshFailure != null
                && slot.refreshFailure.state() != McpConnectionState.NETWORK_FAILURE) {
            throw slot.refreshFailure;
        }
        storage().refreshing(server, true);
        // 暂停旧租约。若新凭据未提交，进程内和重启后均只能重新授权或明确清理。
        slot.stored = new Stored(stored.registration(), grant.blockedForRefresh());
        slot.nextRefresh = now.getEpochSecond() + REFRESH_RETRY_SECONDS;
        Tokens tokens;
        try {
            tokens = protocol.refresh(grant.client(), grant.tokens(), now);
        } catch (McpOAuthFailure failure) {
            slot.refreshFailure = failure;
            if (failure.state() == McpConnectionState.NETWORK_FAILURE) {
                storage().refreshing(server, false);
                slot.stored = stored;
            } else if (failure.state() == McpConnectionState.REAUTHORIZATION_REQUIRED) {
                block(server, slot, grant, failure.state());
            }
            throw failure;
        }
        slot.refreshFailure = reauthorize("已刷新 OAuth 令牌但无法保存，请重新授权");
        requireLive(server);
        if (!tokens.scopes().containsAll(grant.tokens().scopes())) {
            block(server, slot, grant, McpConnectionState.INSUFFICIENT_PERMISSIONS);
            throw insufficient();
        }
        Grant refreshed = new Grant(grant.id(), grant.configuration(), grant.client(), tokens, null);
        try {
            save(server, slot, new Stored(stored.registration(), refreshed));
        } catch (McpOAuthFailure unavailable) {
            throw slot.refreshFailure;
        }
        slot.refreshFailure = null;
        return tokens;
    }

    void requireCurrent(Server server, McpCredentialSource.Lease lease) {
        Slot slot = slots.get(server.id());
        Grant current = slot == null ? null : slot.stored.grant();
        if (!isCurrent(current, lease) || slot.generation != server.generation()
                || !binding(server).equals(current.configuration())
                || current.tokens().expiresAt() != 0 && current.tokens().expiresAt() <= clock.instant().getEpochSecond()) {
            throw reauthorize("OAuth 授权或令牌在发送前变更，调用未发送");
        }
    }

    void rejected(Server server, McpCredentialSource.Lease lease) {
        Slot slot = slots.get(server.id());
        if (slot == null) {
            return;
        }
        locked(slot, () -> {
            Grant grant = slot.stored.grant();
            // 滞后的 401 只影响发出该请求的令牌。
            if (slot.generation == server.generation() && isCurrent(grant, lease)) {
                block(server, slot, grant, McpConnectionState.REAUTHORIZATION_REQUIRED);
            }
            return null;
        });
    }

    private static boolean isCurrent(Grant grant, McpCredentialSource.Lease lease) {
        return grant != null && grant.blocked() == null && grant.id().equals(lease.grant())
                && ("Bearer " + grant.tokens().accessToken()).equals(lease.headers().get("Authorization"));
    }

    void disconnect(Server server) {
        Slot slot = slot(server.id());
        locked(slot, () -> {
            requireRevision(server);
            slot.attempt = null;
            slot.draft = null;
            slot.notice = null;
            Stored current;
            try {
                current = load(server, slot);
            } catch (McpOAuthFailure unavailable) {
                current = Stored.EMPTY;
            }
            save(server, slot, new Stored(current.registration(), null));
            resetRefresh(slot);
            return null;
        });
    }

    boolean authorizing(Server server) {
        Slot slot = slots.get(server.id());
        if (slot == null) {
            return false;
        }
        Attempt attempt = slot.attempt;
        return server.revision().equals(slot.authorizingRevision)
                || attempt != null && server.revision().equals(attempt.server().revision())
                        && clock.instant().isBefore(attempt.expiry());
    }

    String notice(Server server) {
        Slot slot = slots.get(server.id());
        Notice notice = slot == null ? null : slot.notice;
        return notice != null && server.revision().equals(notice.revision()) ? notice.failure().getMessage() : null;
    }

    Set<String> knownSecrets() {
        var secrets = new HashSet<String>();
        for (Slot slot : slots.values()) {
            Grant grant = slot.stored.grant();
            if (grant != null && grant.tokens() != null) {
                secrets.add(grant.tokens().accessToken());
                if (grant.tokens().refreshToken() != null) {
                    secrets.add(grant.tokens().refreshToken());
                }
            }
            Attempt attempt = slot.attempt;
            if (attempt != null) {
                secrets.add(attempt.request().getAttribute("code_verifier"));
            }
        }
        return secrets;
    }

    long remove(String id, String revision) {
        Slot slot = slot(id);
        return locked(slot, () -> {
            long removed = configuration.remove(id, revision);
            slot.stored = Stored.EMPTY;
            slot.loaded = false;
            slot.attempt = null;
            slot.draft = null;
            slot.notice = null;
            resetRefresh(slot);
            return removed;
        });
    }

    Server edit(String id, Supplier<Server> edit) {
        Slot slot = slot(id);
        return locked(slot, () -> {
            Server before = configuration.load().servers().get(id);
            Server after = edit.get();
            if (before == null || !before.revision().equals(after.revision())) {
                slot.attempt = null;
                slot.draft = null;
                slot.notice = null;
            }
            return after;
        });
    }

    private Stored load(Server server, Slot slot) {
        if (!slot.loaded || slot.generation != server.generation()) {
            Grant previous = slot.stored.grant();
            Stored current = storage().read(server);
            if (previous == null || current.grant() == null || !previous.id().equals(current.grant().id())) {
                resetRefresh(slot);
            } else if (previous.blocked() != null) {
                // 同一授权的配置代次变化不能撤销本进程已知的失效状态。
                current = new Stored(current.registration(), previous);
            }
            slot.stored = current;
            slot.generation = server.generation();
            slot.loaded = true;
        }
        Stored value = slot.stored;
        Grant grant = value.grant();
        if (grant != null && (!binding(server).equals(grant.configuration())
                || !server.endpoint().equals(grant.client().resource())
                || server.oauth().issuer() != null && !server.oauth().issuer().equals(grant.client().issuer())
                || server.oauth().clientId() != null && !server.oauth().clientId().equals(grant.client().id()))) {
            value = new Stored(value.registration(), null);
            save(server, slot, value);
            resetRefresh(slot);
        }
        return value;
    }

    private void block(Server server, Slot slot, Grant grant, McpConnectionState state) {
        Grant blocked = new Grant(grant.id(), grant.configuration(), grant.client(), null, state);
        var next = new Stored(slot.stored.registration(), blocked);
        // 即使持久化失败，当前进程也立即拒绝继续使用已失效的授权。
        slot.stored = next;
        save(server, slot, next);
    }

    private void save(Server server, Slot slot, Stored value) {
        storage().write(server, value);
        slot.stored = value;
        slot.loaded = true;
    }

    private McpOAuthStore storage() {
        if (store == null) {
            throw incompatible("宿主 OAuth 凭据存储不可用");
        }
        return store;
    }

    private void requireRevision(Server server) {
        Server live = configuration.load().servers().get(server.id());
        if (live == null || !live.revision().equals(server.revision())) {
            throw incompatible("MCP 连接配置已更新，请刷新后重试");
        }
    }

    private void requireLive(Server server) {
        requireRevision(server);
        if (!server.enabled() || server.oauth() == null) {
            throw incompatible("请启用并保存 OAuth 连接配置");
        }
    }

    private static String binding(Server server) {
        return digest(server.id() + "\n" + server.endpoint() + "\n" + server.entry().allowLoopbackHttp()
                + "\n" + server.oauth());
    }

    private Slot slot(String id) {
        return slots.computeIfAbsent(id, ignored -> new Slot());
    }

    private static <T> T locked(Slot slot, Supplier<T> work) {
        try {
            slot.lock.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw network("OAuth 操作已中断");
        }
        try {
            return work.get();
        } finally {
            slot.lock.unlock();
        }
    }

    private String state() {
        byte[] value = new byte[32];
        random.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static boolean matchesState(Attempt attempt, String state) {
        return MessageDigest.isEqual(attempt.request().getState().getBytes(StandardCharsets.US_ASCII),
                state.getBytes(StandardCharsets.US_ASCII));
    }

    private static McpCredentialSource.Lease lease(String grant, Tokens tokens) {
        var secrets = new HashSet<String>();
        secrets.add(tokens.accessToken());
        if (tokens.refreshToken() != null) {
            secrets.add(tokens.refreshToken());
        }
        return new McpCredentialSource.Lease(grant, Map.of("Authorization", "Bearer " + tokens.accessToken()),
                Set.copyOf(secrets));
    }

    private static void resetRefresh(Slot slot) {
        slot.nextRefresh = 0;
        slot.refreshFailure = null;
    }

    private static McpOAuthFailure insufficient() {
        return new McpOAuthFailure(McpConnectionState.INSUFFICIENT_PERMISSIONS,
                "OAuth 授权缺少所需权限，请核对 scope 并重新授权");
    }
}
