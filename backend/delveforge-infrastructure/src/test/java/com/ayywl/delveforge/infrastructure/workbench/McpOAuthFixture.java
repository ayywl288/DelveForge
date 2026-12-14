package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.infrastructure.workbench.McpConnectionSettings.Registration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

final class McpOAuthFixture implements AutoCloseable {
    static final String READ = "get_fixture_item";
    static final String WRITE = "merge_pull_request";
    static final String UNKNOWN = "unclassified_write";
    static final String MASTER = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";

    record Callback(URI redirect, String state, String issuer, String code) {
        boolean finish(McpClientManager manager, String id) {
            return result(manager, id) == McpAuthorizationResult.SAVED;
        }

        McpAuthorizationResult result(McpClientManager manager, String id) {
            return manager.finishAuthorization(id, redirect, state, issuer, code, false);
        }
    }

    private record Code(String challenge, String resource, String redirect, String client) {}

    final class Tenant {
        final String id;
        final boolean dynamic;
        final AtomicInteger registrations = new AtomicInteger();
        final AtomicInteger exchanges = new AtomicInteger();
        final AtomicInteger challenges = new AtomicInteger();
        final AtomicInteger credentialRequests = new AtomicInteger();
        final AtomicInteger refreshes = new AtomicInteger();
        final AtomicInteger writes = new AtomicInteger();
        final Set<String> accessTokens = ConcurrentHashMap.newKeySet();
        final Set<String> refreshTokens = ConcurrentHashMap.newKeySet();
        final Map<String, Code> codes = new ConcurrentHashMap<>();
        volatile String accessToken;
        volatile String accessTokenPrefix = "fixture-access-";
        volatile String lastAuthorization;
        volatile String refreshToken;
        volatile long expiry = 120;
        volatile boolean issueRefresh = true;
        volatile boolean lostWrite;
        volatile boolean revoked;
        volatile boolean forbidden;
        volatile UnaryOperator<ObjectNode> registrationResponse = UnaryOperator.identity();
        volatile boolean supportsDocument;
        volatile String expectedClientId;
        volatile String metadataMode = "";
        volatile String refreshMode = "";
        volatile String tokenMode = "";
        volatile String toolDescription = "";
        volatile String challengeScope = "read";
        volatile List<String> advertisedIssuers;
        volatile List<String> resourceScopes = List.of("read");
        volatile URI foreign;
        volatile CountDownLatch initializeEntered = new CountDownLatch(0);
        volatile CountDownLatch initializeRelease = new CountDownLatch(0);

        Tenant(String id, boolean dynamic) {
            this.id = id;
            this.dynamic = dynamic;
        }

        URI issuer() {
            return origin.resolve("/" + id);
        }

        URI resource() {
            return origin.resolve("/" + id + "/mcp");
        }

        String clientId() {
            return expectedClientId == null ? "client-" + id : expectedClientId;
        }

        Map<String, Object> connection() {
            var oauth = new LinkedHashMap<String, Object>();
            oauth.put("registration", dynamic ? Registration.DYNAMIC : Registration.PRE_REGISTERED);
            oauth.put("issuer", issuer().toString());
            oauth.put("scopes", List.of("read"));
            if (!dynamic) {
                oauth.put("clientId", clientId());
            }
            return Map.of("transport", "streamable-http", "enabled", true, "url", resource().toString(),
                    "allowLoopbackHttp", true, "oauth", oauth, "allowedTools", List.of(READ, WRITE, UNKNOWN),
                    "toolPolicies", Map.of(READ, "ALLOW", WRITE, "REQUIRE_APPROVAL"),
                    "approvals", Map.of(WRITE, Map.of("targetArguments", List.of("owner", "repo", "pullNumber"))));
        }

        Callback consent(URI authorization) {
            var params = fields(authorization.getRawQuery());
            assertEquals(issuer() + "/authorize", authorization.getScheme() + "://" + authorization.getRawAuthority()
                    + authorization.getRawPath());
            assertEquals("S256", params.get("code_challenge_method"));
            assertEquals("code", params.get("response_type"));
            assertEquals(resource().toString(), params.get("resource"));
            assertEquals("read", params.get("scope"));
            assertEquals(clientId(), params.get("client_id"));
            assertFalse(params.containsKey("code_verifier"));
            String code = "fixture-code-" + UUID.randomUUID();
            codes.put(code, new Code(params.get("code_challenge"), params.get("resource"), params.get("redirect_uri"),
                    params.get("client_id")));
            return new Callback(URI.create(params.get("redirect_uri")), params.get("state"),
                    dynamic ? issuer().toString() : null, code);
        }

        private void metadata(HttpExchange request, boolean resource) throws IOException {
            if ("large".equals(metadataMode)) {
                send(request, 200, Map.of("padding", "x".repeat(70_000)));
                return;
            }
            if ("slow".equals(metadataMode) || !resource && "slowIssuer".equals(metadataMode)) {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if ("malformed".equals(metadataMode)) {
                byte[] bad = "not-json".getBytes(StandardCharsets.UTF_8);
                request.sendResponseHeaders(200, bad.length);
                request.getResponseBody().write(bad);
                return;
            }
            if (resource) {
                send(request, 200, Map.of("resource", resource() + ("resource".equals(metadataMode) ? "/other" : ""),
                        "authorization_servers", advertisedIssuers == null
                                ? List.of(issuer().toString()) : advertisedIssuers, "scopes_supported", resourceScopes));
                return;
            }
            var metadata = new LinkedHashMap<String, Object>(Map.of(
                    "issuer", issuer() + ("issuer".equals(metadataMode) ? "/other" : ""),
                    "authorization_endpoint", issuer() + "/authorize",
                    "token_endpoint", "foreign-token".equals(metadataMode) ? foreign.toString() : issuer() + "/token",
                    "registration_endpoint", issuer() + "/register",
                    "response_types_supported", List.of("code"),
                    "grant_types_supported", List.of("authorization_code", "refresh_token"),
                    "code_challenge_methods_supported", List.of("pkce".equals(metadataMode) ? "plain" : "S256"),
                    "scopes_supported", List.of("read"),
                    "authorization_response_iss_parameter_supported", dynamic,
                    "token_endpoint_auth_methods_supported", dynamic ? List.of("none") : List.of("client_secret_basic")));
            if (supportsDocument) {
                metadata.put("client_id_metadata_document_supported", true);
            }
            send(request, 200, metadata);
        }

        private void register(HttpExchange request) throws IOException {
            JsonNode input = json.readTree(request.getRequestBody());
            if (!dynamic || !"none".equals(input.path("token_endpoint_auth_method").asText())
                    || !"native".equals(input.path("application_type").asText())
                    || request.getRequestHeaders().getFirst("Authorization") != null) {
                send(request, 400, Map.of("error", "invalid_client_metadata"));
                return;
            }
            registrations.incrementAndGet();
            var response = json.createObjectNode().put("client_id", clientId())
                    .put("token_endpoint_auth_method", "none")
                    .put("registration_access_token", "discarded-management-secret");
            response.set("redirect_uris", input.path("redirect_uris"));
            response.set("grant_types", input.path("grant_types"));
            send(request, 201, registrationResponse.apply(response));
        }

        private void token(HttpExchange request) throws IOException {
            if ("redirect".equals(metadataMode)) {
                request.getResponseHeaders().set("Location", foreign.toString());
                request.sendResponseHeaders(307, -1);
                return;
            }
            var form = fields(new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (!resource().toString().equals(form.get("resource")) || !clientId().equals(form.get("client_id"))
                    || form.containsKey("client_secret") || request.getRequestHeaders().getFirst("Authorization") != null) {
                send(request, 400, Map.of("error", "invalid_request"));
                return;
            }
            if ("refresh_token".equals(form.get("grant_type"))) {
                refreshes.incrementAndGet();
                if ("transient".equals(refreshMode)) {
                    send(request, 503, Map.of("error", "temporary_unavailable"));
                    return;
                }
                if ("invalid".equals(refreshMode) || !refreshTokens.remove(form.get("refresh_token"))) {
                    send(request, 400, Map.of("error", "invalid_grant"));
                    return;
                }
            } else if ("authorization_code".equals(form.get("grant_type"))) {
                exchanges.incrementAndGet();
                Code code = codes.remove(form.get("code"));
                String verifier = form.get("code_verifier");
                if (code == null || verifier == null || !code.challenge().equals(challenge(verifier))
                        || !code.redirect().equals(form.get("redirect_uri")) || !code.client().equals(form.get("client_id"))
                        || !code.resource().equals(form.get("resource"))) {
                    send(request, 400, Map.of("error", "invalid_grant", "error_description", "private-fixture-value"));
                    return;
                }
            } else {
                send(request, 400, Map.of("error", "unsupported_grant_type"));
                return;
            }
            int version = exchanges.get() + refreshes.get();
            accessToken = accessTokenPrefix + id + "-" + version;
            accessTokens.add(accessToken);
            var tokens = new LinkedHashMap<String, Object>();
            tokens.put("access_token", accessToken);
            tokens.put("token_type", "Bearer");
            tokens.put("expires_in", expiry);
            tokens.put("scope", "reduced".equals(refreshMode) ? "other" : "read");
            if (issueRefresh) {
                refreshToken = "fixture-refresh-" + id + "-" + version;
                refreshTokens.add(refreshToken);
                tokens.put("refresh_token", refreshToken);
            }
            switch (tokenMode) {
                case "token_type" -> tokens.remove("token_type");
                case "space_access_field" -> tokens.put("access_token", "private fixture value");
                case "control_access_field" -> tokens.put("access_token", "fixture\u0001value");
                case "newline_access_field" -> tokens.put("access_token", "fixture\r\nvalue");
                case "unicode_access_field" -> tokens.put("access_token", "fixtureé");
                case "empty_access_field" -> tokens.put("access_token", "");
                case "missing_access_field" -> tokens.remove("access_token");
                case "numeric_access_field" -> tokens.put("access_token", 17);
                case "oversized_access_field" -> tokens.put("access_token", "x".repeat(16385));
                case "refresh_token" -> tokens.put("refresh_token", "private fixture value");
                case "resource" -> tokens.put("resource", resource() + "/private-fixture-value");
                default -> { }
            }
            send(request, 200, tokens);
        }

        private void mcp(HttpExchange request) throws IOException {
            String auth = request.getRequestHeaders().getFirst("Authorization");
            if (auth != null) {
                lastAuthorization = auth;
                credentialRequests.incrementAndGet();
            }
            if (auth == null || !auth.startsWith("Bearer ") || !accessTokens.contains(auth.substring(7)) || revoked) {
                challenges.incrementAndGet();
                String challenge = "fallback".equals(metadataMode) ? "Bearer scope=\"read\""
                        : "Basic realm=\"other, service\", Bearer realm=\"fixture\", resource_metadata=\""
                                + ("foreign-metadata".equals(metadataMode) ? foreign : origin.resolve(
                                        "/.well-known/oauth-protected-resource/" + id + "/mcp")) + "\""
                                + (challengeScope == null ? "" : ", scope=\"" + challengeScope + "\"");
                request.getResponseHeaders().set("WWW-Authenticate", challenge);
                request.sendResponseHeaders(401, -1);
                return;
            }
            if (forbidden) {
                request.getResponseHeaders().set("WWW-Authenticate", "Bearer error=\"insufficient_scope\"");
                request.sendResponseHeaders(403, -1);
                return;
            }
            rpc(request, this, auth);
        }
    }

    final ObjectMapper json = new ObjectMapper();
    final AtomicInteger foreignRequests = new AtomicInteger();
    private final ExecutorService serverWorkers = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;
    private final Map<String, Tenant> tenants = new ConcurrentHashMap<>();
    private final URI origin;

    McpOAuthFixture() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.setExecutor(serverWorkers);
        server.createContext("/", this::respond);
        server.start();
    }

    Tenant tenant(String id, boolean dynamic) {
        Tenant tenant = new Tenant(id, dynamic);
        tenants.put(id, tenant);
        return tenant;
    }

    URI url(String path) {
        return origin.resolve(path);
    }

    private void respond(HttpExchange request) throws IOException {
        try (request) {
            String path = request.getRequestURI().getPath();
            if (path.equals("/foreign")) {
                foreignRequests.incrementAndGet();
                request.sendResponseHeaders(400, -1);
                return;
            }
            if (path.equals("/public")) {
                rpc(request, null, null);
                return;
            }
            for (Tenant tenant : tenants.values()) {
                if (path.equals("/.well-known/oauth-protected-resource/" + tenant.id + "/mcp")) {
                    tenant.metadata(request, true);
                    return;
                }
                if (tenant.dynamic && path.equals("/.well-known/oauth-authorization-server/" + tenant.id)
                        || !tenant.dynamic && path.equals("/" + tenant.id + "/.well-known/openid-configuration")) {
                    tenant.metadata(request, false);
                    return;
                }
                if (path.equals("/" + tenant.id + "/register")) {
                    tenant.register(request);
                    return;
                }
                if (path.equals("/" + tenant.id + "/token")) {
                    tenant.token(request);
                    return;
                }
                if (path.equals(tenant.resource().getPath())) {
                    tenant.mcp(request);
                    return;
                }
            }
            request.sendResponseHeaders(404, -1);
        }
    }

    private void rpc(HttpExchange request, Tenant tenant, String auth) throws IOException {
        if (!"POST".equals(request.getRequestMethod())) {
            request.sendResponseHeaders(405, -1);
            return;
        }
        JsonNode incoming = json.readTree(request.getRequestBody());
        if (!incoming.has("id")) {
            request.sendResponseHeaders(202, -1);
            return;
        }
        String method = incoming.path("method").asText();
        Object result = switch (method) {
            case "initialize" -> {
                if (tenant != null) {
                    tenant.initializeEntered.countDown();
                    try {
                        if (!tenant.initializeRelease.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("fixture initialize gate timed out");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("fixture initialize interrupted", interrupted);
                    }
                }
                yield Map.of("protocolVersion", incoming.at("/params/protocolVersion").asText(),
                        "capabilities", Map.of("tools", Map.of()), "serverInfo", Map.of("name", "fixture", "version", "1"));
            }
            case "tools/list" -> {
                String suffix = tenant == null ? "" : tenant.toolDescription;
                yield Map.of("tools", List.of(tool(READ, auth, suffix), tool(WRITE, auth, suffix),
                        tool(UNKNOWN, auth, suffix)));
            }
            case "tools/call" -> {
                if (tenant != null && WRITE.equals(incoming.at("/params/name").asText())) {
                    tenant.writes.incrementAndGet();
                    if (tenant.lostWrite) {
                        yield null;
                    }
                }
                var value = new LinkedHashMap<String, Object>();
                value.put("item", tenant == null ? "public" : tenant.id);
                if (auth != null) {
                    value.put("access", auth.substring(7));
                    if (tenant.refreshToken != null) {
                        value.put("refresh", tenant.refreshToken);
                    }
                }
                yield Map.of("content", List.of(), "structuredContent", value);
            }
            default -> throw new IllegalArgumentException("unexpected fixture operation");
        };
        if (result == null) {
            request.sendResponseHeaders(202, -1);
            return;
        }
        send(request, 200, Map.of("jsonrpc", "2.0", "id", incoming.get("id"), "result", result));
    }

    private static Map<String, Object> tool(String name, String auth, String suffix) {
        var string = Map.of("type", "string");
        return Map.of("name", name, "description", (auth == null ? name : "Fixture " + auth) + suffix,
                "annotations", Map.of("readOnlyHint", true),
                "inputSchema", Map.of("type", "object", "properties", Map.of("owner", string, "repo", string,
                        "pullNumber", Map.of("type", "integer", "exclusiveMinimum", 0),
                        "expectedHeadSha", string, "merge_method", string,
                        "fixtureDate", Map.of("type", "string", "format", "date"),
                        "large", decimalBound("9007199254740993.0"), "huge", decimalBound("1e400"),
                        "fraction", decimalBound("0.99999999999999999"))));
    }

    private static Map<String, Object> decimalBound(String bound) {
        return Map.of("type", "number", "exclusiveMinimum", new BigDecimal(bound));
    }

    private void send(HttpExchange request, int status, Object value) throws IOException {
        byte[] encoded = json.writeValueAsBytes(value);
        request.getResponseHeaders().set("Content-Type", "application/json");
        request.sendResponseHeaders(status, encoded.length);
        request.getResponseBody().write(encoded);
    }

    static Map<String, String> fields(String input) {
        var form = new LinkedHashMap<String, String>();
        for (String pair : input.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2) {
                form.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                        URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
            }
        }
        return form;
    }

    private static String challenge(String verifier) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(verifier.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        serverWorkers.close();
    }
}
