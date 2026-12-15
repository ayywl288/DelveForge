package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.McpApprovalSessions;
import com.ayywl.delveforge.application.workbench.McpToolSelection;
import com.ayywl.delveforge.application.workbench.RemoteTools;
import com.ayywl.delveforge.application.workbench.RunCapabilities;
import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.infrastructure.workbench.McpConnectionSettings.Authentication;
import com.ayywl.delveforge.infrastructure.workbench.McpOAuthFixture.Callback;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFixture.MASTER;
import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFixture.READ;
import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFixture.UNKNOWN;
import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFixture.WRITE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class McpOAuthWorkbenchTest {
    private static final int CALLBACK_PORT = 43876;

    @TempDir Path root;
    private McpOAuthFixture fixture;
    private McpOAuthFixture.Tenant alpha;
    private McpOAuthFixture.Tenant beta;
    private MutableClock clock;
    private SQLiteDataSource database;
    private McpClientManager manager;
    private String clientMetadata;

    @BeforeEach
    void start() throws IOException {
        LoggingSystem.get(getClass().getClassLoader()).setLogLevel("io.modelcontextprotocol", LogLevel.OFF);
        fixture = new McpOAuthFixture();
        alpha = fixture.tenant("alpha", true);
        beta = fixture.tenant("beta", false);
        clock = new MutableClock();
        var sqlite = new SQLiteConfig();
        sqlite.setBusyTimeout(5000);
        database = new SQLiteDataSource(sqlite);
        database.setUrl("jdbc:sqlite:" + root.resolve("control.db"));
        Flyway.configure().dataSource(database).locations("classpath:db/workbench").load().migrate();
        fixture.json.writeValue(root.resolve("mcp.json").toFile(), Map.of("mcpServers", Map.of(
                "alpha", alpha.connection(), "beta", beta.connection(), "public", Map.of(
                        "url", fixture.url("/public"), "enabled", true, "transport", "streamable-http",
                        "allowLoopbackHttp", true, "allowedTools", List.of(READ), "toolPolicies", Map.of(READ, "ALLOW")))));
        manager = manager(Duration.ofSeconds(3));
    }

    @AfterEach
    void stop() {
        manager.close();
        fixture.close();
    }

    @Test
    void runCatalogueSurvivesRefreshAndColdDiscoveryButRejectsReplacementAndDisconnect() {
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertTrue(begin(beta).finish(manager, "beta"));
        var original = manager.discover();
        var selection = new McpToolSelection((messages, tools) -> tools.size() * 100L, 1200);
        var frozen = selection.initial(new RunCapabilities("", List.of(), original));
        assertTrue(frozen.searchable());
        int before = alpha.credentialRequests.get();
        assertEquals(original, McpToolSelection.current(frozen, manager, false));
        assertEquals(before, alpha.credentialRequests.get());
        clock.advance(100);
        assertEquals(original, McpToolSelection.current(frozen, manager, false));
        assertEquals(1, alpha.refreshes.get());
        manager.close();
        manager = manager(Duration.ofSeconds(3));
        assertEquals(original, McpToolSelection.current(frozen, manager, false));
        assertEquals(1, alpha.exchanges.get());

        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertEquals(original.stream().filter(tool -> !tool.server().equals("alpha")).toList(),
                McpToolSelection.current(frozen, manager, false));
        manager.disconnect("beta", server("beta").revision());
        assertEquals(original.stream().filter(tool -> tool.server().equals("public")).toList(),
                McpToolSelection.current(frozen, manager, false));
    }

    @Test
    void bothRegistrationsRemainIsolatedAndRestartWithEncryptedAuthorization() throws Exception {
        beta.metadataMode = "fallback";
        assertEquals(McpConnectionState.NOT_AUTHORIZED, server("alpha").state());
        assertEquals(Set.of("public"), manager.snapshot().tools().stream().map(RemoteTool::server)
                .collect(java.util.stream.Collectors.toSet()));

        Callback left;
        Callback right;
        try (var concurrent = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = concurrent.submit(() -> begin(alpha));
            var second = concurrent.submit(() -> begin(beta));
            left = first.get(10, TimeUnit.SECONDS);
            right = second.get(10, TimeUnit.SECONDS);
            assertNotEquals(left.redirect(), right.redirect());
            assertEquals(McpConnectionState.AUTHORIZING, server("alpha").state());
            assertFalse(left.finish(manager, "beta"));
            assertFalse(right.finish(manager, "alpha"));
            var one = concurrent.submit(() -> left.finish(manager, "alpha"));
            var two = concurrent.submit(() -> right.finish(manager, "beta"));
            assertTrue(one.get(10, TimeUnit.SECONDS));
            assertTrue(two.get(10, TimeUnit.SECONDS));
        }
        assertFalse(left.finish(manager, "alpha"));
        assertEquals(1, alpha.exchanges.get());
        assertEquals(1, beta.exchanges.get());
        assertEquals(1, alpha.registrations.get());
        assertEquals(0, beta.registrations.get());
        assertEquals(McpConnectionState.READY, server("alpha").state());
        assertTrue(server("alpha").discoveredTools().contains(UNKNOWN));
        assertTrue(manager.discover().stream().noneMatch(tool -> UNKNOWN.equals(tool.name())));

        RemoteTool original = tool("alpha", READ);
        var output = manager.execute(original, fixture.json.createObjectNode());
        assertEquals("alpha", ((JsonNode) output.get("structuredContent")).path("item").asText());
        assertEquals("[已隐藏]", ((JsonNode) output.get("structuredContent")).path("access").asText());
        assertEquals("[已隐藏]", ((JsonNode) output.get("structuredContent")).path("refresh").asText());

        String publicData = fixture.json.writeValueAsString(manager.status())
                + fixture.json.writeValueAsString(manager.snapshot()) + fixture.json.writeValueAsString(output)
                + Files.readString(root.resolve("mcp.json"));
        byte[] encrypted = new JdbcTemplate(database).queryForObject(
                "SELECT ciphertext FROM workbench_mcp_oauth WHERE connection='alpha'", byte[].class);
        String rawStorage = new String(encrypted, StandardCharsets.ISO_8859_1);
        for (String secret : List.of(alpha.accessToken, alpha.refreshToken, beta.accessToken, beta.refreshToken,
                "discarded-management-secret", left.code(), right.code())) {
            assertFalse(publicData.contains(secret));
            assertFalse(rawStorage.contains(secret));
        }
        manager.close();
        manager = manager(Duration.ofSeconds(3));
        assertEquals(original, tool("alpha", READ));
        assertEquals("beta", ((JsonNode) manager.execute(tool("beta", READ), fixture.json.createObjectNode())
                .get("structuredContent")).path("item").asText());
        assertEquals(0, alpha.refreshes.get());
        assertEquals(1, alpha.exchanges.get());
        var another = begin(alpha);
        assertEquals(1, alpha.registrations.get());
        assertTrue(another.finish(manager, "alpha"));
        assertNotEquals(original.revision(), tool("alpha", READ).revision());
        assertThrows(WorkbenchRejection.class, () -> manager.execute(original, fixture.json.createObjectNode()));
    }

    @Test
    void missingOrLegacyPlaceholderClientIdStaysLocalUntilConfigured() throws Exception {
        var path = root.resolve("mcp.json");
        var configuration = (ObjectNode) fixture.json.readTree(path.toFile());
        var oauth = (ObjectNode) configuration.at("/mcpServers/beta/oauth");
        for (String missing : List.of("", "replace-in-workbench")) {
            oauth.put("clientId", missing);
            fixture.json.writeValue(path.toFile(), configuration);
            var status = server("beta");
            assertEquals(McpConnectionState.NEEDS_CLIENT_ID, status.state());
            assertFalse(status.configured());
            assertFalse(status.ready());
            assertEquals(null, status.connection().oauth().clientId());
            var rejected = assertThrows(WorkbenchRejection.class,
                    () -> manager.authorize("beta", status.revision(), CALLBACK_PORT));
            assertEquals(McpConnectionSettings.CLIENT_ID_REQUIRED, rejected.getMessage());
            assertEquals(0, beta.challenges.get());
            assertEquals(0, beta.registrations.get());
            assertEquals(0, beta.exchanges.get());
            assertEquals(McpConnectionState.READY, server("public").state());
        }
    }

    @Test
    void rejectsInvalidTokenFieldsWithDistinctSafeReasonsAndNoGrant() throws Exception {
        var cases = Map.ofEntries(
                Map.entry("token_type", McpAuthorizationResult.TOKEN_TYPE_INVALID),
                Map.entry("space_access_field", McpAuthorizationResult.ACCESS_TOKEN_FORMAT),
                Map.entry("control_access_field", McpAuthorizationResult.ACCESS_TOKEN_FORMAT),
                Map.entry("newline_access_field", McpAuthorizationResult.ACCESS_TOKEN_FORMAT),
                Map.entry("unicode_access_field", McpAuthorizationResult.ACCESS_TOKEN_FORMAT),
                Map.entry("empty_access_field", McpAuthorizationResult.ACCESS_TOKEN_LENGTH),
                Map.entry("missing_access_field", McpAuthorizationResult.ACCESS_TOKEN_MISSING),
                Map.entry("numeric_access_field", McpAuthorizationResult.ACCESS_TOKEN_TYPE),
                Map.entry("oversized_access_field", McpAuthorizationResult.ACCESS_TOKEN_LENGTH),
                Map.entry("refresh_token", McpAuthorizationResult.REFRESH_TOKEN_INVALID),
                Map.entry("resource", McpAuthorizationResult.TOKEN_RESOURCE_MISMATCH));
        for (var entry : cases.entrySet()) {
            alpha.tokenMode = entry.getKey();
            var callback = begin(alpha);
            assertEquals(entry.getValue(), callback.result(manager, "alpha"));
            assertEquals(McpAuthorizationResult.INVALID_CALLBACK, callback.result(manager, "alpha"));
            var status = server("alpha");
            assertEquals(McpConnectionState.AUTHORIZATION_FAILED, status.state());
            assertTrue(status.reason().contains(entry.getValue().title()));
            assertFalse(status.reason().contains("private"));
            assertFalse(status.ready());
            assertTrue(status.discoveredTools().isEmpty());
        }
        assertEquals(cases.size(), alpha.exchanges.get());
        assertEquals(0, alpha.credentialRequests.get());
        alpha.tokenMode = "";
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertEquals(McpConnectionState.READY, server("alpha").state());
    }

    @Test
    void previouslySavedAutomaticConnectionAlsoOffersIssuerChoice() throws Exception {
        Path file = root.resolve("mcp.json");
        var document = (ObjectNode) fixture.json.readTree(file.toFile());
        var entry = (ObjectNode) document.at("/mcpServers/alpha");
        entry.put("automaticAuthentication", true);
        ((ObjectNode) entry.path("oauth")).remove(List.of("issuer", "scopes"));
        fixture.json.writeValue(file.toFile(), document);
        String revision = server("alpha").revision();
        alpha.advertisedIssuers = List.of(beta.issuer().toString(), alpha.issuer().toString());
        var choice = manager.authorize("alpha", revision, CALLBACK_PORT, null);
        assertEquals(alpha.advertisedIssuers, choice.issuers());
        assertEquals(0, alpha.registrations.get());
        var result = manager.authorize("alpha", revision, CALLBACK_PORT, alpha.issuer());
        assertTrue(alpha.consent(result.redirect()).finish(manager, "alpha"));
        assertEquals(revision, server("alpha").revision());
        assertThrows(WorkbenchRejection.class, () -> manager.authorize("beta", server("beta").revision(),
                CALLBACK_PORT, alpha.issuer()));
    }

    @Test
    void quickConnectWaitsForExplicitChoiceAndRechecksItBeforeRegistration() throws Exception {
        String revision = manager.status().configRevision();
        String original = Files.readString(root.resolve("mcp.json"));
        var other = fixture.tenant("other", true);
        alpha.advertisedIssuers = List.of(other.issuer().toString(), alpha.issuer().toString());
        var offer = manager.connect(alpha.resource(), revision, true, CALLBACK_PORT, null);
        assertEquals(alpha.advertisedIssuers, offer.issuers());
        assertEquals(null, offer.redirect());
        assertEquals(0, alpha.registrations.get() + other.registrations.get());
        assertEquals(original, Files.readString(root.resolve("mcp.json")));

        alpha.advertisedIssuers = List.of(other.issuer().toString());
        assertThrows(WorkbenchRejection.class,
                () -> manager.connect(alpha.resource(), revision, true, CALLBACK_PORT, alpha.issuer()));
        assertEquals(0, alpha.registrations.get() + other.registrations.get());
        alpha.advertisedIssuers = offer.issuers();
        var login = manager.connect(alpha.resource(), revision, true, CALLBACK_PORT, alpha.issuer());
        var callback = alpha.consent(login.redirect());
        String id = callback.redirect().getPath().split("/")[6];
        assertEquals(original, Files.readString(root.resolve("mcp.json")));
        assertTrue(callback.finish(manager, id));
        assertEquals(alpha.issuer(), server(id).connection().oauth().issuer());
        assertEquals(0, other.registrations.get());
        assertEquals(McpConnectionState.READY, server(id).state());
    }

    @Test
    void retryReusesOnlyTheRegisteredClientAndRotatesAuthorizationParameters() {
        String revision = manager.status().configRevision();
        URI first = manager.connect(alpha.resource(), revision, true, CALLBACK_PORT);
        var denied = alpha.consent(first);
        String id = denied.redirect().getPath().split("/")[6];
        assertEquals(McpAuthorizationResult.DENIED, manager.finishAuthorization(id, denied.redirect(),
                denied.state(), denied.issuer(), null, true));
        assertEquals(revision, manager.status().configRevision());
        URI again = manager.connect(alpha.resource(), revision, true, CALLBACK_PORT);
        var retry = alpha.consent(again);
        assertEquals(1, alpha.registrations.get());
        assertFalse(denied.state().equals(retry.state()));
        assertFalse(McpOAuthFixture.fields(first.getRawQuery()).get("code_challenge")
                .equals(McpOAuthFixture.fields(again.getRawQuery()).get("code_challenge")));
        assertFalse(denied.finish(manager, id));
        assertTrue(retry.finish(manager, id));
        assertEquals(1, alpha.exchanges.get());
        assertNotNull(manager.authorize(id, server(id).revision(), CALLBACK_PORT));
        assertEquals(1, alpha.registrations.get());
    }

    @Test
    void draftRegistrationIsBoundToPortLifetimeAndConfiguration() throws Exception {
        String revision = manager.status().configRevision();
        manager.connect(alpha.resource(), revision, true, CALLBACK_PORT);
        manager.connect(alpha.resource(), revision, true, CALLBACK_PORT + 1);
        assertEquals(2, alpha.registrations.get());
        clock.advance(301);
        manager.connect(alpha.resource(), revision, true, CALLBACK_PORT + 1);
        assertEquals(3, alpha.registrations.get());
        Files.writeString(root.resolve("mcp.json"), Files.readString(root.resolve("mcp.json")) + " ");
        manager.connect(alpha.resource(), manager.status().configRevision(), true, CALLBACK_PORT + 1);
        assertEquals(4, alpha.registrations.get());
    }

    @Test
    void automaticIdentityUsesTrustedDocumentOnlyForAdvertisedSupportAndExactCallback() throws Exception {
        String revision = manager.status().configRevision();
        var first = alpha.consent(manager.connect(alpha.resource(), revision, true, CALLBACK_PORT));
        String id = first.redirect().getPath().split("/")[6];
        manager.close();
        String url = "https://client.example/delveforge.json";
        clientMetadata = fixture.json.writeValueAsString(Map.of("client_id", url, "client_name", "DelveForge",
                "redirect_uris", List.of(first.redirect().toString()), "token_endpoint_auth_method", "none"));
        manager = manager(Duration.ofSeconds(3));
        manager.connect(alpha.resource(), revision, true, CALLBACK_PORT);
        assertEquals(2, alpha.registrations.get());
        alpha.supportsDocument = true;
        manager.connect(alpha.resource(), revision, true, CALLBACK_PORT + 1);
        assertEquals(3, alpha.registrations.get());
        alpha.expectedClientId = url;
        var callback = alpha.consent(manager.connect(alpha.resource(), revision, true, CALLBACK_PORT));
        assertTrue(callback.finish(manager, id));
        assertEquals(3, alpha.registrations.get());
        assertEquals(McpConnectionSettings.Registration.AUTO, server(id).connection().oauth().registration());
    }

    @Test
    void invalidDocumentFailsClosedAndExplicitClientChoicesStillWork() {
        manager.close();
        clientMetadata = "{\"client_id\":\"http://private.invalid/doc\"}";
        manager = manager(Duration.ofSeconds(3));
        alpha.supportsDocument = beta.supportsDocument = true;
        var failure = assertThrows(WorkbenchRejection.class,
                () -> manager.connect(alpha.resource(), manager.status().configRevision(), true, CALLBACK_PORT));
        assertFalse(failure.getMessage().contains("private.invalid"));
        assertEquals(0, alpha.registrations.get());
        assertTrue(begin(beta).finish(manager, "beta"));
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertEquals(1, alpha.registrations.get());
    }

    @Test
    void quickConnectOffersCrossOriginWithoutFollowingItAndDiscardsUnfinishedDrafts() throws Exception {
        String revision = manager.status().configRevision();
        String original = Files.readString(root.resolve("mcp.json"));
        alpha.advertisedIssuers = List.of("https://issuer.example/tenant");
        var offer = manager.connect(alpha.resource(), revision, true, CALLBACK_PORT, null);
        assertEquals(alpha.advertisedIssuers, offer.issuers());
        assertEquals(null, offer.redirect());
        alpha.advertisedIssuers = null;
        var failure = assertThrows(WorkbenchRejection.class,
                () -> manager.connect(beta.resource(), revision, true, CALLBACK_PORT));
        assertTrue(failure.getMessage().contains("预注册"));
        assertEquals(0, beta.registrations.get());
        var denied = alpha.consent(manager.connect(alpha.resource(), revision, true, CALLBACK_PORT));
        String id = denied.redirect().getPath().split("/")[6];
        assertEquals(McpAuthorizationResult.DENIED, manager.finishAuthorization(id, denied.redirect(),
                denied.state(), denied.issuer(), null, true));
        assertFalse(denied.finish(manager, id));
        var expired = alpha.consent(manager.connect(alpha.resource(), revision, true, CALLBACK_PORT));
        clock.advance(301);
        assertEquals(McpAuthorizationResult.EXPIRED, expired.result(manager, id));
        assertEquals(0, alpha.exchanges.get());
        assertEquals(original, Files.readString(root.resolve("mcp.json")));
        var pending = alpha.consent(manager.connect(alpha.resource(), revision, true, CALLBACK_PORT));
        Files.writeString(root.resolve("mcp.json"), original + " ");
        assertEquals(McpAuthorizationResult.CHANGED, pending.result(manager, id));
        assertEquals(0, alpha.exchanges.get());
        assertEquals(original + " ", Files.readString(root.resolve("mcp.json")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void registrationUsesOnlyExactLocalCallback(boolean first) {
        var requested = new AtomicReference<String>();
        alpha.registrationResponse = response -> {
            String local = response.path("redirect_uris").get(0).asText();
            requested.set(local);
            String other = "https://other.invalid/callback";
            response.putArray("redirect_uris").add(first ? local : other).add(first ? other : local);
            return response;
        };
        var callback = alpha.consent(manager.connect(alpha.resource(), manager.status().configRevision(), true, CALLBACK_PORT));
        assertEquals(requested.get(), callback.redirect().toString());
        assertTrue(callback.finish(manager, callback.redirect().getPath().split("/")[6]));
        assertEquals(1, alpha.registrations.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "empty", "scheme", "host", "port", "path", "query", "malformed"})
    void rejectsRegistrationWithoutExactCallback(String variant) {
        alpha.registrationResponse = response -> {
            String local = response.path("redirect_uris").get(0).asText();
            var values = response.putArray("redirect_uris");
            switch (variant) {
                case "missing" -> response.remove("redirect_uris");
                case "empty" -> { }
                case "scheme" -> values.add(local.replace("http:", "https:"));
                case "host" -> values.add(local.replace("127.0.0.1", "localhost"));
                case "port" -> values.add(local.replace(":" + CALLBACK_PORT, ":12345"));
                case "path" -> values.add(local + "/");
                case "query" -> values.add(local + "?extra=1");
                case "malformed" -> values.add(local).addNull();
            }
            return response;
        };
        var revision = manager.status().configRevision();
        var failure = assertThrows(WorkbenchRejection.class,
                () -> manager.connect(alpha.resource(), revision, true, CALLBACK_PORT));
        assertTrue(failure.getMessage().contains("redirect_uris"));
        assertEquals(1, alpha.registrations.get());
        assertEquals(revision, manager.status().configRevision());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void acceptsPublicRegistrationWithOrWithoutExplicitCodeDefaults(boolean explicit) {
        alpha.registrationResponse = response -> {
            if (explicit) {
                response.putArray("response_types").add("code");
            } else {
                response.remove("grant_types");
            }
            return response;
        };
        URI login = manager.connect(alpha.resource(), manager.status().configRevision(), true, CALLBACK_PORT);
        assertNotNull(login);
        assertTrue(login.getQuery().contains("code_challenge_method=S256"));
        assertEquals(1, alpha.registrations.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"client_id", "token_endpoint_auth_method", "redirect_uris", "grant_types",
            "response_types", "missingAuth", "badJson"})
    void rejectsInvalidRegistrationWithoutEchoingProviderData(String field) {
        alpha.registrationResponse = response -> {
            switch (field) {
                case "badJson" -> { return null; }
                case "missingAuth" -> response.remove("token_endpoint_auth_method");
                case "client_id" -> response.put(field, "private value");
                case "token_endpoint_auth_method" -> response.put(field, "client_secret_basic");
                case "redirect_uris" -> response.putArray(field).add("https://private.invalid/callback");
                case "grant_types" -> response.putArray(field).add("private-grant");
                default -> response.put(field, "private-response");
            }
            return response;
        };
        var revision = manager.status().configRevision();
        var failure = assertThrows(WorkbenchRejection.class,
                () -> manager.connect(alpha.resource(), revision, true, CALLBACK_PORT));
        String expected = switch (field) {
            case "badJson" -> "响应解析失败";
            case "missingAuth" -> "缺少 token_endpoint_auth_method";
            default -> field;
        };
        assertTrue(failure.getMessage().contains(expected));
        assertFalse(failure.getMessage().contains("private"));
        assertFalse(failure.getMessage().contains("client_secret_basic"));
        assertFalse(failure.getMessage().contains("discarded-management-secret"));
        assertEquals(1, alpha.registrations.get());
        assertEquals(revision, manager.status().configRevision());
    }

    @Test
    void connectsFromUrlWithDcrAndAutomaticAskToolsWithoutChangingLegacyPolicy() throws Exception {
        alpha.challengeScope = "read";
        URI login = manager.connect(alpha.resource(), manager.status().configRevision(), true, CALLBACK_PORT);
        var callback = alpha.consent(login);
        String id = callback.redirect().getPath().split("/")[6];
        assertTrue(manager.status().servers().stream().noneMatch(item -> item.id().equals(id)));
        assertTrue(callback.finish(manager, id));
        assertEquals(McpConnectionState.READY, server(id).state());
        assertEquals(RunCapabilities.ExecutionPolicy.ASK, tool(id, UNKNOWN).policy());
        assertEquals(RunCapabilities.ExecutionPolicy.ASK, tool(id, READ).policy());
        assertEquals(RunCapabilities.ExecutionPolicy.ALLOW, tool("public", READ).policy());
        assertThrows(WorkbenchRejection.class, () -> manager.execute(tool(id, READ), arguments()));

        URI anonymous = manager.connect(fixture.url("/public"), manager.status().configRevision(), true, CALLBACK_PORT);
        assertEquals(null, anonymous);
        assertEquals(2, manager.discover().stream().map(RemoteTool::server)
                .filter(candidate -> candidate.startsWith("127_")).distinct().count());
    }

    @Test
    void sessionSignatureSurvivesSameGrantRefreshAndRejectsRevocationBeforeDispatch() throws Exception {
        alpha.challengeScope = "read";
        URI login = manager.connect(alpha.resource(), manager.status().configRevision(), true, CALLBACK_PORT);
        var callback = alpha.consent(login);
        String id = callback.redirect().getPath().split("/")[6];
        assertTrue(manager.status().servers().stream().noneMatch(item -> item.id().equals(id)));
        assertTrue(callback.finish(manager, id));
        var frozen = new RunCapabilities("", List.of(), manager.discover());
        var write = tool(id, WRITE);
        var before = manager.sessionScope(write, frozen);
        var approval = manager.approval(write, arguments(), frozen);
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        var revokedAtSend = new RemoteTools.SessionPermit(before.version(), () -> checks.incrementAndGet() == 1);
        assertThrows(RemoteTools.NotDispatched.class,
                () -> manager.executeSessionApproved(write, arguments(), approval, revokedAtSend));
        assertEquals(0, alpha.writes.get());
        assertEquals(2, checks.get());

        clock.advance(100);
        assertEquals(before, manager.sessionScope(write, frozen));
        assertEquals(1, alpha.refreshes.get());
        manager.executeSessionApproved(write, arguments(), approval,
                new RemoteTools.SessionPermit(before.version(), () -> true));
        assertEquals(1, alpha.writes.get());

        alpha.toolDescription = " revised";
        assertThrows(WorkbenchRejection.class, () -> manager.sessionScope(write, frozen));
        assertFalse(manager.sessionScopeCurrent(id, before.version()));
        assertThrows(RemoteTools.NotDispatched.class, () -> manager.executeSessionApproved(write, arguments(),
                approval, new RemoteTools.SessionPermit(before.version(), () -> true)));
        assertEquals(1, alpha.writes.get());
    }

    @Test
    void sessionPermitsExpireEndAndNeverCoverUnpinnedTools() {
        var sessions = new McpApprovalSessions(clock);
        var first = new RemoteTool("fixture", "first",
                new com.ayywl.delveforge.application.agent.AgentProtocol.ToolSpec("first", "Read", "{}"),
                "revision", RunCapabilities.ExecutionPolicy.ASK);
        var second = new RemoteTool("fixture", "second",
                new com.ayywl.delveforge.application.agent.AgentProtocol.ToolSpec("second", "Read", "{}"),
                "revision", RunCapabilities.ExecutionPolicy.ASK);
        String client = java.util.UUID.randomUUID().toString();
        var granted = new RemoteTools.SessionScope("fixture", "catalogue", Set.of(first));
        var live = new RemoteTools.SessionScope("fixture", "catalogue", Set.of(first, second));
        sessions.bind("run", "conversation", client);
        sessions.grant("run", "conversation", client, granted);
        var permit = sessions.permit("run", "conversation", first, live).orElseThrow();
        assertTrue(permit.active().getAsBoolean());
        assertTrue(sessions.permit("run", "conversation", second, live).isEmpty());
        clock.advance(1801);
        assertFalse(permit.active().getAsBoolean());
        sessions.bind("next", "conversation", client);
        assertTrue(sessions.permit("next", "conversation", first, live).isEmpty());
        sessions.grant("next", "conversation", client, granted);
        var replacement = sessions.permit("next", "conversation", first, live).orElseThrow();
        sessions.end(client);
        assertFalse(replacement.active().getAsBoolean());
    }

    @Test
    void usesChallengeScopeAbsentFromBothAdvertisedLists() {
        alpha.challengeScope = "issues:read";
        URI login = manager.connect(alpha.resource(), manager.status().configRevision(), true, CALLBACK_PORT);

        assertEquals("issues:read", McpOAuthFixture.fields(login.getRawQuery()).get("scope"));
        assertEquals(1, alpha.registrations.get());
        assertEquals(0, alpha.exchanges.get());
    }

    @Test
    void missingChallengeScopeFallsBackOnlyToProtectedResourceMetadata() {
        alpha.challengeScope = null;
        alpha.resourceScopes = List.of("issues:read");
        URI fallback = manager.connect(alpha.resource(), manager.status().configRevision(), true, CALLBACK_PORT);
        assertEquals("issues:read", McpOAuthFixture.fields(fallback.getRawQuery()).get("scope"));

        var noScopes = fixture.tenant("no-scopes", true);
        noScopes.challengeScope = null;
        noScopes.resourceScopes = List.of();
        URI noFallback = manager.connect(noScopes.resource(), manager.status().configRevision(), true, CALLBACK_PORT);
        assertFalse(McpOAuthFixture.fields(noFallback.getRawQuery()).containsKey("scope"));
    }

    @Test
    void challengeCannotWidenExplicitScopes() {
        alpha.challengeScope = "read write";
        assertThrows(WorkbenchRejection.class,
                () -> manager.authorize("alpha", server("alpha").revision(), CALLBACK_PORT));
        assertEquals(0, alpha.registrations.get());

        alpha.challengeScope = "read";
        alpha.resourceScopes = List.of("write");
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertEquals(McpConnectionState.READY, server("alpha").state());
    }

    @Test
    void opaqueAccessTokenIsSentUnchangedAfterExchangeAndRefresh() {
        alpha.accessTokenPrefix = "fixture:access:";
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertEquals(McpConnectionState.READY, server("alpha").state());
        RemoteTool read = tool("alpha", READ);
        String firstToken = alpha.accessToken;
        assertEquals("Bearer " + firstToken, alpha.lastAuthorization);

        assertTrue(manager.execute(read, arguments()).get("text").toString().contains("alpha"));
        clock.advance(100);
        assertTrue(manager.execute(read, arguments()).get("text").toString().contains("alpha"));

        assertEquals(1, alpha.refreshes.get());
        assertNotEquals(firstToken, alpha.accessToken);
        assertEquals("Bearer " + alpha.accessToken, alpha.lastAuthorization);
    }

    @Test
    void rejectedOpaqueTokenDoesNotExposeToolsOrAffectOtherConnections() {
        alpha.accessTokenPrefix = "fixture:access:";
        alpha.revoked = true;
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertTrue(begin(beta).finish(manager, "beta"));

        var rejected = server("alpha");
        assertTrue(alpha.credentialRequests.get() > 0);
        assertFalse(rejected.ready());
        assertTrue(rejected.discoveredTools().isEmpty());
        assertTrue(manager.discover().stream().noneMatch(tool -> "alpha".equals(tool.server())));
        assertEquals(McpConnectionState.READY, server("beta").state());
        assertTrue(manager.execute(tool("beta", READ), arguments()).get("text").toString().contains("beta"));
    }

    @Test
    void rejectsUnboundExpiredCancelledDuplicateAndObsoleteCallbacks() throws Exception {
        Callback first = begin(alpha);
        assertEquals(McpAuthorizationResult.INVALID_CALLBACK,
                manager.finishAuthorization("alpha", first.redirect(), null, first.issuer(), first.code(), false));
        assertEquals(McpAuthorizationResult.INVALID_CALLBACK, manager.finishAuthorization(
                "alpha", first.redirect(), "A".repeat(43), first.issuer(), first.code(), false));
        URI wrongCallback = URI.create(first.redirect().toString().replace("127.0.0.1", "localhost"));
        assertEquals(McpAuthorizationResult.INVALID_CALLBACK, manager.finishAuthorization(
                "alpha", wrongCallback, first.state(), first.issuer(), first.code(), false));
        assertEquals(0, alpha.exchanges.get());

        assertEquals(McpAuthorizationResult.ISSUER_REJECTED, manager.finishAuthorization(
                "alpha", first.redirect(), first.state(), beta.issuer().toString(), first.code(), false));
        assertFalse(first.finish(manager, "alpha"));
        Callback expired = begin(alpha);
        clock.advance(301);
        assertEquals(McpAuthorizationResult.EXPIRED, expired.result(manager, "alpha"));
        Callback cancelled = begin(alpha);
        assertEquals(McpAuthorizationResult.DENIED, manager.finishAuthorization(
                "alpha", cancelled.redirect(), cancelled.state(), cancelled.issuer(), null, true));
        assertEquals(McpConnectionState.NOT_AUTHORIZED, server("alpha").state());
        assertFalse(cancelled.finish(manager, "alpha"));

        Callback previous = begin(alpha);
        Callback later = begin(alpha);
        assertFalse(previous.finish(manager, "alpha"));
        assertEquals(McpAuthorizationResult.TOKEN_REJECTED, manager.finishAuthorization(
                "alpha", later.redirect(), later.state(), later.issuer(), previous.code(), false));
        assertEquals(1, alpha.exchanges.get());
        assertFalse(later.finish(manager, "alpha"));

        Callback obsolete = begin(alpha);
        ObjectNode configuration = (ObjectNode) fixture.json.readTree(root.resolve("mcp.json").toFile());
        ((ObjectNode) configuration.at("/mcpServers/alpha")).put("enabled", false);
        fixture.json.writeValue(root.resolve("mcp.json").toFile(), configuration);
        assertEquals(McpAuthorizationResult.CHANGED, obsolete.result(manager, "alpha"));
        assertEquals(1, alpha.exchanges.get());
        assertEquals(McpConnectionState.DISABLED, server("alpha").state());
    }

    @Test
    void rejectsMalformedUntrustedOversizedMetadataAndDoesNotFollowTokenRedirects() throws Exception {
        try (var anotherOrigin = new McpOAuthFixture()) {
            alpha.foreign = anotherOrigin.url("/foreign");
            for (String mode : List.of("malformed", "resource", "issuer", "pkce", "large",
                    "foreign-metadata", "foreign-token")) {
                alpha.metadataMode = mode;
                assertThrows(WorkbenchRejection.class, () -> begin(alpha), mode);
                assertEquals(McpConnectionState.INVALID_CONFIGURATION, server("alpha").state(), mode);
                assertEquals(McpConnectionState.READY, server("public").state(), mode);
            }
            assertEquals(0, alpha.registrations.get());
            assertEquals(0, anotherOrigin.foreignRequests.get());
            alpha.metadataMode = "redirect";
            assertFalse(begin(alpha).finish(manager, "alpha"));
            assertEquals(0, alpha.exchanges.get());
            assertEquals(0, anotherOrigin.foreignRequests.get());
        }
        manager.close();
        manager = manager(Duration.ofMillis(700));
        alpha.metadataMode = "slow";
        var resource = assertThrows(WorkbenchRejection.class, () -> begin(alpha));
        assertTrue(resource.getMessage().startsWith("资源元数据阶段"));
        assertEquals(McpConnectionState.NETWORK_FAILURE, server("alpha").state());
        alpha.metadataMode = "slowIssuer";
        var issuer = assertThrows(WorkbenchRejection.class, () -> begin(alpha));
        assertTrue(issuer.getMessage().startsWith("授权服务器元数据阶段"));
        assertEquals(McpConnectionState.NETWORK_FAILURE, server("alpha").state());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "non-oauth", "invalid", "new-instance"})
    void firstReadableConfigurationReconcilesV15GrantsAndPreservesHistory(String replacement) throws Exception {
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertTrue(begin(beta).finish(manager, "beta"));
        manager.close();
        var jdbc = migrateLegacyGrants("15");
        jdbc.update("INSERT INTO project(id,name,state,created_at) VALUES('p','fixture','READY','1')");
        jdbc.update("INSERT INTO conversation(id,project_id,title,created_at) VALUES('c','p','fixture','1')");
        jdbc.update("""
                INSERT INTO run(id,conversation_id,project_id,state,started_at,allowance)
                VALUES('r','c','p','COMPLETED','1',10)
                """);
        jdbc.update("""
                INSERT INTO record(seq,conversation_id,run_id,role,recorded_at) VALUES(1,'c','r','assistant','1')
                """);
        jdbc.update("""
                INSERT INTO invocation(id,run_id,assistant_seq,position,provider_id,name,arguments,state,executor,result)
                VALUES('i','r',1,0,'call','fixture','{}','COMPLETED','MCP','historical receipt')
                """);
        jdbc.update("""
                INSERT INTO external_approval(invocation_id,run_id,server,remote_tool,connection_revision,
                    normalized_args,target,state,requested_at)
                VALUES('i','r','beta','fixture','legacy','{}','{}','SUCCEEDED','1')
                """);
        Flyway.configure().dataSource(database).locations("classpath:db/workbench").load().migrate();
        Path file = root.resolve("mcp.json");
        ObjectNode document = (ObjectNode) fixture.json.readTree(file.toFile());
        Files.writeString(file, "{");
        manager = manager(Duration.ofSeconds(3));
        assertNotNull(manager.status().configError());
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM workbench_mcp_oauth", Integer.class));

        ObjectNode servers = (ObjectNode) document.path("mcpServers");
        ((ObjectNode) servers.get("alpha")).put("enabled", false);
        switch (replacement) {
            case "missing" -> servers.remove("beta");
            case "non-oauth" -> servers.putObject("beta").put("enabled", false);
            case "invalid" -> servers.put("beta", 42);
            case "new-instance" -> ((ObjectNode) servers.get("beta")).put("instanceId", UUID.randomUUID().toString());
            default -> throw new AssertionError();
        }
        fixture.json.writeValue(file.toFile(), document);
        assertEquals(McpConnectionState.DISABLED, server("alpha").state());
        assertEquals(List.of("alpha"), jdbc.queryForList("SELECT connection FROM workbench_mcp_oauth", String.class));
        assertEquals("historical receipt", jdbc.queryForObject("""
                SELECT i.result FROM invocation i JOIN external_approval a ON a.invocation_id=i.id
                WHERE a.server='beta' AND a.state='SUCCEEDED'
                """, String.class));

        ((ObjectNode) servers.get("alpha")).put("enabled", true);
        servers.set("beta", fixture.json.valueToTree(beta.connection()));
        fixture.json.writeValue(file.toFile(), document);
        assertEquals(McpConnectionState.READY, server("alpha").state());
        assertEquals(McpConnectionState.NOT_AUTHORIZED, server("beta").state());
        assertEquals(1, alpha.exchanges.get());
    }

    private JdbcTemplate migrateLegacyGrants(String version) {
        // V15 的加密记录格式与当前格式相同，夹具使用原宿主密钥和真实的回环授权结果。
        var source = new JdbcTemplate(database);
        database = new SQLiteDataSource();
        database.setUrl("jdbc:sqlite:" + root.resolve("upgrade.db"));
        Flyway.configure().dataSource(database).locations("classpath:db/workbench").target(version).load().migrate();
        var legacy = new JdbcTemplate(database);
        for (String id : List.of("alpha", "beta")) {
            byte[] record = source.queryForObject("SELECT ciphertext FROM workbench_mcp_oauth WHERE connection=?",
                    byte[].class, id);
            legacy.update("INSERT INTO workbench_mcp_oauth(connection,ciphertext) VALUES(?,?)", id, record);
            if (version.equals("16")) {
                String hash = source.queryForObject("SELECT fingerprint FROM mcp_connection_lifecycle WHERE id=?",
                        String.class, id);
                legacy.update("INSERT INTO mcp_connection_lifecycle(id,fingerprint,generation) VALUES(?,?,1)", id, hash);
            }
        }
        return legacy;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void offlineInstanceReplacementRetainsOnlyUnchangedOwners(boolean upgradeV16) throws Exception {
        Path file = root.resolve("mcp.json");
        ObjectNode document = (ObjectNode) fixture.json.readTree(file.toFile());
        ((ObjectNode) document.at("/mcpServers/alpha")).put("instanceId", UUID.randomUUID().toString());
        ((ObjectNode) document.at("/mcpServers/beta")).put("instanceId", UUID.randomUUID().toString());
        fixture.json.writeValue(file.toFile(), document);
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertTrue(begin(beta).finish(manager, "beta"));
        manager.close();
        if (upgradeV16) {
            migrateLegacyGrants("16");
            Flyway.configure().dataSource(database).locations("classpath:db/workbench").load().migrate();
        }
        ((ObjectNode) document.at("/mcpServers/alpha")).put("instanceId", UUID.randomUUID().toString());
        fixture.json.writeValue(file.toFile(), document);
        manager = manager(Duration.ofSeconds(3));
        assertEquals(McpConnectionState.NOT_AUTHORIZED, server("alpha").state());
        assertEquals(McpConnectionState.READY, server("beta").state());
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertEquals(2, alpha.registrations.get());
        assertEquals(McpConnectionState.READY, server("alpha").state());
        assertEquals(1, beta.exchanges.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedRotationRequiresNewConsentOrCleanupAcrossEditsAndRestart(boolean disconnect) throws Exception {
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertTrue(begin(beta).finish(manager, "beta"));
        var jdbc = new JdbcTemplate(database);
        jdbc.execute("""
                CREATE TRIGGER fail_rotation BEFORE UPDATE OF ciphertext ON workbench_mcp_oauth
                WHEN NEW.connection='alpha' BEGIN SELECT RAISE(ABORT,'fixture write unavailable'); END
                """);
        int previousRequests = alpha.credentialRequests.get();
        clock.advance(100);
        assertEquals(McpConnectionState.REAUTHORIZATION_REQUIRED, server("alpha").state());
        assertEquals(1, alpha.refreshes.get());
        assertEquals(McpConnectionState.READY, server("beta").state());
        assertEquals(McpAuthorizationResult.STORAGE_FAILED, begin(alpha).result(manager, "alpha"));
        assertEquals(McpConnectionState.REAUTHORIZATION_REQUIRED, server("alpha").state());
        jdbc.execute("DROP TRIGGER fail_rotation");

        var original = server("alpha").connection();
        var disabled = new McpConnectionSettings(original.id(), false, original.url(), true, Authentication.OAUTH,
                null, Map.of(), original.oauth());
        manager.saveConnection(disabled, manager.status().configRevision(), false);
        assertEquals(McpConnectionState.DISABLED, server("alpha").state());
        manager.saveConnection(original, manager.status().configRevision(), false);
        clock.advance(10);
        assertEquals(McpConnectionState.REAUTHORIZATION_REQUIRED, server("alpha").state());
        manager.close();
        manager = manager(Duration.ofSeconds(3));
        assertEquals(McpConnectionState.REAUTHORIZATION_REQUIRED, server("alpha").state());
        assertEquals(previousRequests, alpha.credentialRequests.get());
        assertEquals(1, alpha.refreshes.get());
        assertEquals(1, jdbc.queryForObject(
                "SELECT refresh_pending FROM mcp_connection_lifecycle WHERE id='alpha'", Integer.class));
        if (disconnect) {
            manager.disconnect("alpha", server("alpha").revision());
            assertEquals(McpConnectionState.NOT_AUTHORIZED, server("alpha").state());
        }
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertEquals(McpConnectionState.READY, server("alpha").state());
        assertEquals(0, jdbc.queryForObject(
                "SELECT refresh_pending FROM mcp_connection_lifecycle WHERE id='alpha'", Integer.class));
        clock.advance(100);
        assertEquals(McpConnectionState.READY, server("alpha").state());
        assertEquals(2, alpha.refreshes.get());
    }

    @Test
    void refreshRotationIsSerializedAndPreservesFrozenRouteAndApproval() throws Exception {
        assertTrue(begin(alpha).finish(manager, "alpha"));
        RemoteTool read = tool("alpha", READ);
        RemoteTool write = tool("alpha", WRITE);
        JsonNode args = arguments();
        var approval = manager.approval(write, args, new RunCapabilities("", List.of(), manager.discover()));
        clock.advance(100);
        try (var concurrent = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = IntStream.range(0, 6).mapToObj(i -> concurrent.submit(
                    () -> manager.execute(read, fixture.json.createObjectNode()))).toList();
            for (var call : calls) {
                assertTrue(call.get(10, TimeUnit.SECONDS).get("text").toString().contains("alpha"));
            }
        }
        assertEquals(1, alpha.refreshes.get());
        assertEquals(write, tool("alpha", WRITE));
        manager.executeApproved(write, args, approval);
        assertEquals(1, alpha.writes.get());

        manager.close();
        manager = manager(Duration.ofSeconds(3));
        clock.advance(100);
        manager.execute(read, fixture.json.createObjectNode());
        assertEquals(2, alpha.refreshes.get());
        assertEquals(write.revision(), tool("alpha", WRITE).revision());
    }

    @Test
    void transientRefreshExpiryRevocationAndPermissionReductionHaveDistinctOutcomes() {
        beta.issueRefresh = false;
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertTrue(begin(beta).finish(manager, "beta"));
        clock.advance(100);
        alpha.refreshMode = "transient";
        assertEquals(McpConnectionState.NETWORK_FAILURE, server("alpha").state());
        assertEquals(McpConnectionState.READY, server("beta").state());
        assertEquals(1, alpha.refreshes.get());
        clock.advance(6);
        alpha.refreshMode = "";
        assertEquals(McpConnectionState.READY, server("alpha").state());
        assertEquals(2, alpha.refreshes.get());

        alpha.forbidden = true;
        assertEquals(McpConnectionState.INSUFFICIENT_PERMISSIONS, server("alpha").state());
        alpha.forbidden = false;
        assertEquals(McpConnectionState.READY, server("alpha").state());

        clock.advance(101);
        alpha.refreshMode = "reduced";
        assertEquals(McpConnectionState.INSUFFICIENT_PERMISSIONS, server("alpha").state());
        assertEquals(McpConnectionState.REAUTHORIZATION_REQUIRED, server("beta").state());
        assertEquals(0, beta.refreshes.get());
        assertEquals(McpConnectionState.READY, server("public").state());

        alpha.refreshMode = "";
        assertTrue(begin(alpha).finish(manager, "alpha"));
        clock.advance(100);
        alpha.refreshMode = "invalid";
        assertEquals(McpConnectionState.REAUTHORIZATION_REQUIRED, server("alpha").state());
        alpha.refreshMode = "";
        assertTrue(begin(alpha).finish(manager, "alpha"));
        alpha.revoked = true;
        assertEquals(McpConnectionState.REAUTHORIZATION_REQUIRED, server("alpha").state());
        alpha.revoked = false;
        assertEquals(McpConnectionState.REAUTHORIZATION_REQUIRED, server("alpha").state());
    }

    @Test
    void replacementGrantCannotTakeOverAnApprovedDispatch() throws Exception {
        assertTrue(begin(alpha).finish(manager, "alpha"));
        RemoteTool frozen = tool("alpha", WRITE);
        var approval = manager.approval(frozen, arguments(), new RunCapabilities("", List.of(), manager.discover()));
        String revision = server("alpha").revision();

        manager.close();
        manager = manager(Duration.ofSeconds(4));
        alpha.initializeEntered = new CountDownLatch(1);
        alpha.initializeRelease = new CountDownLatch(1);
        try (var call = Executors.newVirtualThreadPerTaskExecutor()) {
            var old = call.submit(() -> manager.executeApproved(frozen, arguments(), approval));
            try {
                assertTrue(alpha.initializeEntered.await(5, TimeUnit.SECONDS));
                assertTrue(begin(alpha, revision).finish(manager, "alpha"));
            } finally {
                alpha.initializeRelease.countDown();
            }
            var failure = assertThrows(ExecutionException.class, () -> old.get(5, TimeUnit.SECONDS));
            assertInstanceOf(RemoteTools.NotDispatched.class, failure.getCause());
        }
        assertEquals(0, alpha.writes.get());
        RemoteTool replacement = tool("alpha", WRITE);
        assertNotEquals(frozen.revision(), replacement.revision());
        assertThrows(RemoteTools.NotDispatched.class, () -> manager.executeApproved(replacement, arguments(), approval));
        manager.disconnect("alpha", revision);
        assertEquals(McpConnectionState.NOT_AUTHORIZED, server("alpha").state());
        assertThrows(RemoteTools.NotDispatched.class, () -> manager.executeApproved(replacement, arguments(), approval));
        assertEquals(0, alpha.writes.get());
    }

    @Test
    void staleConfigurationEditsPreserveExternalChangesAndPolicies() throws IOException {
        var before = manager.status();
        var old = server("alpha").connection();
        JsonNode policies = fixture.json.readTree(root.resolve("mcp.json").toFile()).at("/mcpServers/alpha/toolPolicies");
        var updated = new McpConnectionSettings(old.id(), false, old.url(), true, Authentication.OAUTH,
                null, Map.of(), old.oauth());
        manager.saveConnection(updated, before.configRevision(), false);
        byte[] saved = Files.readAllBytes(root.resolve("mcp.json"));
        assertEquals(policies, fixture.json.readTree(saved).at("/mcpServers/alpha/toolPolicies"));
        assertEquals(McpConnectionState.DISABLED, server("alpha").state());
        assertThrows(WorkbenchRejection.class, () -> manager.saveConnection(old, before.configRevision(), false));

        Files.writeString(root.resolve("mcp.json"), new String(saved, StandardCharsets.UTF_8) + "\n ");
        var externallyEdited = Files.readString(root.resolve("mcp.json"));
        String oldFile = McpConfiguration.digest(new String(saved, StandardCharsets.UTF_8));
        assertThrows(WorkbenchRejection.class, () -> manager.saveConnection(old, oldFile, false));
        assertEquals(externallyEdited, Files.readString(root.resolve("mcp.json")));
    }

    @Test
    void removingConnectionInvalidatesPendingConsentAndOnlyItsGrant() throws Exception {
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertTrue(begin(beta).finish(manager, "beta"));
        var read = tool("alpha", READ);
        JsonNode exported = fixture.json.readTree(read.definition().schema());
        assertEquals(fixture.json.valueToTree(0), exported.at("/properties/pullNumber/exclusiveMinimum"));
        assertEquals("date", exported.at("/properties/fixtureDate/format").textValue());
        assertThrows(WorkbenchRejection.class, () -> manager.execute(read, arguments().put("pullNumber", 0)));
        var old = server("alpha");
        Callback pending = begin(alpha);
        manager.removeConnection("alpha", manager.status().configRevision());
        assertFalse(pending.finish(manager, "alpha"));
        assertThrows(WorkbenchRejection.class, () -> manager.execute(read, arguments()));
        var store = new McpOAuthStore(database, fixture.json, name -> MASTER);
        assertEquals(McpOAuthStore.Stored.EMPTY, store.read("alpha"));
        assertTrue(store.read("beta").grant() != null);
        manager.saveConnection(old.connection(), manager.status().configRevision(), true);
        assertNotEquals(old.revision(), server("alpha").revision());
        assertThrows(WorkbenchRejection.class, () -> manager.authorize("alpha", old.revision(), CALLBACK_PORT));
        assertEquals(McpConnectionState.NOT_AUTHORIZED, server("alpha").state());
        assertThrows(WorkbenchRejection.class, () -> manager.execute(read, arguments()));
        manager.removeConnection("alpha", manager.status().configRevision());
        assertEquals(McpConnectionState.READY, server("beta").state());
    }

    @Test
    void exactDiscoveryBoundsReachFrozenDefinitionAndDispatch() throws Exception {
        RemoteTool route = tool("public", READ);
        var exact = fixture.json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        JsonNode schema = exact.readTree(route.definition().schema());
        for (var bound : Map.of("large", "9007199254740993.0", "huge", "1e400",
                "fraction", "0.99999999999999999").entrySet()) {
            JsonNode minimum = schema.at("/properties/" + bound.getKey() + "/exclusiveMinimum");
            assertTrue(minimum.isNumber());
            assertEquals(0, minimum.decimalValue().compareTo(new java.math.BigDecimal(bound.getValue())));
            JsonNode equal = exact.readTree("{\"" + bound.getKey() + "\":" + bound.getValue() + "}");
            assertThrows(WorkbenchRejection.class, () -> manager.execute(route, equal));
        }
        assertThrows(WorkbenchRejection.class, () -> manager.execute(route, exact.readTree("{\"huge\":1}")));
        assertThrows(WorkbenchRejection.class, () -> manager.execute(route, exact.readTree("{\"fixtureDate\":1}")));
        assertTrue(manager.execute(route, exact.readTree("{\"fraction\":1,\"fixtureDate\":\"annotation\"}"))
                .containsKey("structuredContent"));
    }

    @Test
    void restoredFileCannotRestoreConfigRevisionOrFrozenRoute() throws Exception {
        var original = manager.status();
        var route = tool("public", READ);
        Path file = root.resolve("mcp.json");
        byte[] old = Files.readAllBytes(file);
        var settings = server("public").connection();
        manager.removeConnection("public", original.configRevision());
        Files.write(file, old);
        assertNotEquals(original.configRevision(), manager.status().configRevision());
        assertThrows(WorkbenchRejection.class, () -> manager.execute(route, arguments()));
        manager.close();
        manager = manager(Duration.ofSeconds(3));
        assertThrows(WorkbenchRejection.class, () -> manager.execute(route, arguments()));
        assertThrows(WorkbenchRejection.class, () -> manager.saveConnection(settings, original.configRevision(), true));
        assertTrue(manager.execute(tool("public", READ), arguments()).containsKey("structuredContent"));
    }

    @Test
    void preservesFormatAnnotationAndChecksExclusiveBounds() throws Exception {
        var exact = fixture.json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        var raw = (ObjectNode) exact.readTree("""
                {"type":"object","properties":{"quantity":{"type":"number","exclusiveMinimum":0.5},
                "label":{"type":"string","format":"date"}}}
                """);
        var schema = McpToolSchema.adapt(fixture.json, raw, Map.of());
        assertEquals(raw.get("properties"), schema.get("properties"));
        assertFalse(McpToolSchema.valid(schema, exact.readTree("{\"quantity\":0.5}")));
        assertTrue(McpToolSchema.valid(schema, exact.readTree("{\"quantity\":0.51,\"label\":\"sample\"}")));
        raw.put("$schema", 2020);
        assertThrows(WorkbenchRejection.class, () -> McpToolSchema.adapt(fixture.json, raw, Map.of()));
        raw.put("$schema", "https://example.invalid/assertion-dialect");
        assertThrows(WorkbenchRejection.class, () -> McpToolSchema.adapt(fixture.json, raw, Map.of()));
        raw.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        assertEquals(schema, McpToolSchema.adapt(fixture.json, raw, Map.of()));
        var property = (ObjectNode) raw.at("/properties/label");
        property.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        assertThrows(WorkbenchRejection.class, () -> McpToolSchema.adapt(fixture.json, raw, Map.of()));
        property.remove("$schema");
        property.put("format", 1);
        assertThrows(WorkbenchRejection.class, () -> McpToolSchema.adapt(fixture.json, raw, Map.of()));
        ((ObjectNode) schema.at("/properties/quantity")).put("exclusiveMinimum", "Infinity");
        assertFalse(McpToolSchema.valid(schema, exact.readTree("{\"quantity\":1}")));
    }

    @Test
    void staleCreateCannotReplayEvenWhenDeletionRestoresExactlyTheSameFile() throws Exception {
        Path file = root.resolve("mcp.json");
        byte[] before = fixture.json.writerWithDefaultPrettyPrinter().writeValueAsBytes(
                fixture.json.readTree(file.toFile()));
        Files.write(file, before);
        String revision = manager.status().configRevision();
        var settings = new McpConnectionSettings("new", false, fixture.url("/public"), true,
                Authentication.NONE, null, Map.of(), null);
        manager.saveConnection(settings, revision, true);
        manager.removeConnection("new", manager.status().configRevision());

        assertArrayEquals(before, Files.readAllBytes(file));
        manager.close();
        manager = manager(Duration.ofSeconds(3));
        assertNotEquals(revision, manager.status().configRevision());
        assertEquals(WorkbenchRejection.Kind.BUSY, assertThrows(WorkbenchRejection.class,
                () -> manager.saveConnection(settings, revision, true)).kind());
    }

    @Test
    void fileReplacementFailureKeepsConfigurationAndGrantAndPermitsAnExplicitRetry() throws Exception {
        manager.close();
        manager = manager(Duration.ofSeconds(3), database, (staged, target) -> {
            throw new IOException("fixture atomic move failure");
        });
        assertTrue(begin(alpha).finish(manager, "alpha"));
        Path file = root.resolve("mcp.json");
        byte[] before = Files.readAllBytes(file);
        var frozen = tool("alpha", READ);
        String revision = manager.status().configRevision();

        assertThrows(WorkbenchRejection.class, () -> manager.removeConnection("alpha", revision));
        assertArrayEquals(before, Files.readAllBytes(file));
        assertEquals(frozen, tool("alpha", READ));
        assertNotEquals(revision, manager.status().configRevision());
        manager.close();
        manager = manager(Duration.ofSeconds(3));
        assertEquals(frozen, tool("alpha", READ));

        manager.removeConnection("alpha", manager.status().configRevision());
        assertEquals(McpOAuthStore.Stored.EMPTY, new McpOAuthStore(database, fixture.json, name -> MASTER).read("alpha"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveringAPersistedDeletionUsesTheVisibleFileAndNeverRestoresOldRoutes(boolean moved) throws Exception {
        manager.close();
        manager = manager(Duration.ofSeconds(3), database, (staged, target) -> {
            if (moved) {
                McpConfiguration.atomicReplace(staged, target);
            }
            throw new AssertionError("fixture interruption at the file replacement");
        });
        assertTrue(begin(alpha).finish(manager, "alpha"));
        assertTrue(begin(beta).finish(manager, "beta"));
        RemoteTool before = tool("alpha", READ);
        RemoteTool unrelated = tool("beta", READ);
        String revision = manager.status().configRevision();
        assertThrows(AssertionError.class, () -> manager.removeConnection("alpha", revision));

        manager.close();
        manager = manager(Duration.ofSeconds(3));
        var status = manager.status();
        assertNotEquals(revision, status.configRevision());
        var grants = new McpOAuthStore(database, fixture.json, name -> MASTER);
        if (moved) {
            assertTrue(status.servers().stream().noneMatch(connection -> connection.id().equals("alpha")));
            assertEquals(McpOAuthStore.Stored.EMPTY, grants.read("alpha"));
        } else {
            assertEquals(McpConnectionState.READY, server("alpha").state());
            assertNotEquals(before.revision(), tool("alpha", READ).revision());
        }
        assertEquals(unrelated, tool("beta", READ));
        assertThrows(WorkbenchRejection.class, () -> manager.execute(before, arguments()));
        assertTrue(manager.execute(unrelated, arguments()).containsKey("structuredContent"));
        assertEquals(0L, new JdbcTemplate(database).queryForObject(
                "SELECT count(*) FROM mcp_connection_lifecycle WHERE deleting_revision IS NOT NULL", Long.class));
    }

    @Test
    void externalEditWhileWaitingOnReservationIsPreservedByTheFinalRevisionCheck() throws Exception {
        var entered = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var armed = new AtomicBoolean();
        var gated = new DelegatingDataSource(database) {
            @Override
            public Connection getConnection() throws SQLException {
                if (armed.compareAndSet(true, false)) {
                    entered.countDown();
                    try {
                        if (!proceed.await(5, TimeUnit.SECONDS)) {
                            throw new SQLException("fixture did not release reservation");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new SQLException("fixture reservation interrupted", interrupted);
                    }
                }
                return super.getConnection();
            }
        };
        manager.close();
        manager = manager(Duration.ofSeconds(3), gated, McpConfiguration::atomicReplace);
        assertTrue(begin(alpha).finish(manager, "alpha"));
        RemoteTool before = tool("alpha", READ);
        String revision = manager.status().configRevision();
        Path file = root.resolve("mcp.json");
        var document = (ObjectNode) fixture.json.readTree(file.toFile());
        ((ObjectNode) document.at("/mcpServers/beta")).put("enabled", false);
        byte[] external = fixture.json.writeValueAsBytes(document);

        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            armed.set(true);
            var removal = tasks.submit(() -> assertThrows(WorkbenchRejection.class,
                    () -> manager.removeConnection("alpha", revision)));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                Files.write(file, external);
            } finally {
                proceed.countDown();
            }
            assertEquals(WorkbenchRejection.Kind.BUSY, removal.get(5, TimeUnit.SECONDS).kind());
        }
        assertArrayEquals(external, Files.readAllBytes(file));
        assertEquals(before, tool("alpha", READ));
        assertEquals(McpConnectionState.DISABLED, server("beta").state());
    }

    @Test
    void deletingAnExplicitGithubIssuesEntryRevealsOnlyTheBuiltinPreset() throws Exception {
        Path file = root.resolve("mcp.json");
        var document = (ObjectNode) fixture.json.readTree(file.toFile());
        ((ObjectNode) document.path("mcpServers")).putObject("github-issues").put("enabled", false);
        fixture.json.writeValue(file.toFile(), document);
        assertFalse(server("github-issues").preset());
        manager.removeConnection("github-issues", manager.status().configRevision());
        var fallback = server("github-issues");
        assertTrue(fallback.preset());
        assertEquals(McpConnectionState.DISABLED, fallback.state());
        assertThrows(WorkbenchRejection.class,
                () -> manager.removeConnection("github-issues", manager.status().configRevision()));
    }

    private McpClientManager manager(Duration timeout) {
        return manager(timeout, database, McpConfiguration::atomicReplace);
    }

    private McpClientManager manager(Duration timeout, DataSource source, McpConfiguration.FileReplacement replacement) {
        return new McpClientManager(root, false, McpConfiguration.GITHUB_ISSUES,
                name -> switch (name) {
                    case "DELVEFORGE_CREDENTIAL_MASTER_KEY" -> MASTER;
                    case "DELVEFORGE_MCP_CLIENT_METADATA" -> clientMetadata;
                    default -> null;
                }, fixture.json, timeout, source, clock, replacement);
    }

    private Callback begin(McpOAuthFixture.Tenant tenant) {
        return begin(tenant, server(tenant.id).revision());
    }

    private Callback begin(McpOAuthFixture.Tenant tenant, String revision) {
        return tenant.consent(manager.authorize(tenant.id, revision, CALLBACK_PORT));
    }

    private RemoteTool tool(String id, String name) {
        return manager.discover().stream().filter(tool -> tool.server().equals(id) && tool.name().equals(name))
                .findFirst().orElseThrow();
    }

    private McpClientManager.ServerStatus server(String id) {
        return manager.status().servers().stream().filter(server -> id.equals(server.id())).findFirst().orElseThrow();
    }

    private ObjectNode arguments() {
        return fixture.json.createObjectNode().put("owner", "fixture").put("repo", "test").put("pullNumber", 7);
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));

        void advance(long seconds) {
            now.updateAndGet(value -> value.plusSeconds(seconds));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
