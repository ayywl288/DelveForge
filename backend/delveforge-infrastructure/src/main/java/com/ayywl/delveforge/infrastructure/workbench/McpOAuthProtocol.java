package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.infrastructure.workbench.McpOAuthFailure.Reason;
import com.ayywl.delveforge.infrastructure.workbench.McpConfiguration.Server;
import com.ayywl.delveforge.infrastructure.workbench.McpConnectionSettings.Registration;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.ProtocolVersions;
import org.springframework.security.oauth2.client.endpoint.AbstractOAuth2AuthorizationGrantRequest;
import org.springframework.security.oauth2.client.endpoint.DefaultOAuth2TokenRequestParametersConverter;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFailure.incompatible;
import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFailure.network;
import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFailure.reauthorize;
import static com.ayywl.delveforge.infrastructure.workbench.McpOAuthFailure.tokenResponse;

/** MCP 授权元数据与公有客户端协议。每个目的地在请求前按配置和资源来源核验。 */
final class McpOAuthProtocol {
    private static final String RESOURCE_METADATA = "/.well-known/oauth-protected-resource";
    private static final String SERVER_METADATA = "/.well-known/oauth-authorization-server";
    private static final String OPEN_ID_METADATA = "/.well-known/openid-configuration";
    private static final Pattern AUTH_PARAM = Pattern.compile(
            "([A-Za-z0-9_-]+)\\s*=\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([^\\s,\"]+))");
    private static final Pattern CHALLENGE = Pattern.compile("([A-Za-z0-9_-]+)(?:\\s+(.+))?");
    private static final Pattern SCOPE = Pattern.compile("[\\x21\\x23-\\x5B\\x5D-\\x7E]{1,128}");

    record Metadata(URI resource, URI issuer, URI authorization, URI token, ClientIdentity identity,
            boolean refreshSupported, boolean requiresResponseIssuer, Set<String> scopes) {}

    // 预注册和已发布的客户端文档直接提供 ID，只有动态注册需要访问注册端点。
    record ClientIdentity(String clientId, URI registration) {
        ClientIdentity {
            if ((clientId == null) == (registration == null)) {
                throw incompatible("OAuth 客户端身份配置无效");
            }
        }
    }

    record Client(String id, URI issuer, URI resource, URI token, URI redirect) {}

    record Tokens(String accessToken, String refreshToken, long expiresAt, Set<String> scopes) {}

    private final ObjectMapper json;
    private final McpOAuthHttp http;

    private final String clientMetadata;

    McpOAuthProtocol(ObjectMapper json, Duration timeout, String clientMetadata) {
        this.clientMetadata = clientMetadata;
        this.json = json.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.http = new McpOAuthHttp(timeout);
    }

    record Resource(Map<String, String> challenge, JsonNode document, List<String> issuers) {}

    Resource resource(Server server, List<String> challenges) {
        URI resource = server.endpoint();
        Map<String, String> challenge = bearer(challenges);
        URI resourceOrigin = origin(resource);
        String advertised = challenge.get("resource_metadata");
        JsonNode protectedResource = advertised == null
                ? discoverDocument(McpOAuthHttp.Stage.RESOURCE, List.of(resourceOrigin.resolve(RESOURCE_METADATA + resource.getRawPath()),
                        resourceOrigin.resolve(RESOURCE_METADATA)), "服务未发布 OAuth Protected Resource Metadata")
                : metadata(McpOAuthHttp.Stage.RESOURCE, requiredUri(advertised, resourceOrigin, server.entry().allowLoopbackHttp()));
        if (protectedResource == null || !resource.toString().equals(text(protectedResource, "resource"))) {
            throw incompatible("OAuth 资源元数据与 MCP 端点不匹配");
        }
        List<String> bearers = strings(protectedResource, "bearer_methods_supported");
        if (!bearers.isEmpty() && !bearers.contains("header")) {
            throw incompatible("MCP 资源不支持通过 Authorization 请求头接收 Bearer 令牌");
        }

        var issuers = strings(protectedResource, "authorization_servers").stream().distinct().toList();
        if (issuers.isEmpty()) {
            throw incompatible("MCP 资源未公布 OAuth 授权服务器");
        }
        return new Resource(challenge, protectedResource, issuers);
    }

    static List<String> confirmation(Server server, Resource resource) {
        for (String value : resource.issuers()) {
            validateIssuer(uri(value), server.endpoint(), server.entry().allowLoopbackHttp());
        }
        if (resource.issuers().size() == 1
                && origin(server.endpoint()).equals(origin(uri(resource.issuers().getFirst())))) {
            return List.of();
        }
        return resource.issuers();
    }

    Metadata discover(Server server, List<String> challenges, int port) {
        return discover(server, resource(server, challenges), server.oauth().issuer(), port);
    }

    Metadata discover(Server server, Resource discovered, URI selected, int port) {
        var challenge = discovered.challenge();
        var protectedResource = discovered.document();
        URI issuer = selectIssuer(server, discovered.issuers(), selected);
        String issuerPath = issuer.getRawPath().replaceFirst("/$", "");
        URI issuerOrigin = origin(issuer);
        JsonNode authorizationServer = discoverDocument(McpOAuthHttp.Stage.ISSUER, List.of(
                issuerOrigin.resolve(SERVER_METADATA + issuerPath),
                issuerOrigin.resolve(OPEN_ID_METADATA + issuerPath),
                issuerOrigin.resolve(issuerPath + OPEN_ID_METADATA)),
                "授权服务器未发布 OAuth 或 OpenID Connect 元数据");
        if (!issuer.toString().equals(text(authorizationServer, "issuer"))) {
            throw incompatible("OAuth 授权服务器的 issuer 与发现结果不匹配");
        }
        List<String> grants = strings(authorizationServer, "grant_types_supported");
        if (!strings(authorizationServer, "response_types_supported").contains("code")
                || authorizationServer.has("grant_types_supported") && !grants.contains("authorization_code")
                || !strings(authorizationServer, "code_challenge_methods_supported").contains("S256")) {
            throw incompatible("授权服务器必须公布 Authorization Code 和 PKCE S256 支持");
        }
        boolean local = server.entry().allowLoopbackHttp();
        URI authorization = requiredUri(text(authorizationServer, "authorization_endpoint"), issuerOrigin, local);
        URI token = requiredUri(text(authorizationServer, "token_endpoint"), issuerOrigin, local);
        ClientIdentity identity = selectIdentity(server, issuer, authorizationServer, port);

        List<String> requestedScopes = server.oauth().scopes();
        if (challenge.containsKey("scope")) {
            List<String> requiredScopes = scopes(challenge.get("scope"));
            if (requestedScopes.isEmpty()) {
                requestedScopes = requiredScopes;
            } else if (!requestedScopes.containsAll(requiredScopes)) {
                throw incompatible("MCP 认证挑战所需的 scope 超出连接的显式配置");
            }
        } else if (requestedScopes.isEmpty()) {
            requestedScopes = strings(protectedResource, "scopes_supported");
            if (requestedScopes.stream().anyMatch(scope -> !SCOPE.matcher(scope).matches())) {
                throw incompatible("MCP 资源返回了无效的 scope");
            }
        }
        return new Metadata(server.endpoint(), issuer, authorization, token, identity,
                grants.contains("refresh_token"),
                authorizationServer.path("authorization_response_iss_parameter_supported").asBoolean(false),
                Set.copyOf(requestedScopes));
    }

    private ClientIdentity selectIdentity(Server server, URI issuer, JsonNode metadata, int port) {
        var settings = server.oauth();
        if (settings.registration() == Registration.PRE_REGISTERED) {
            return new ClientIdentity(settings.clientId(), null);
        }
        boolean publicClient = strings(metadata, "token_endpoint_auth_methods_supported").contains("none");
        boolean supportsDocument = metadata.path("client_id_metadata_document_supported").booleanValue();
        if (settings.registration() == Registration.AUTO && supportsDocument && publicClient
                && clientMetadata != null && !clientMetadata.isBlank()) {
            String id = documentIdentity(settings.callback(server.id(), issuer, port));
            if (id != null) {
                return new ClientIdentity(id, null);
            }
        }
        if (publicClient && metadata.has("registration_endpoint")) {
            return new ClientIdentity(null, requiredUri(text(metadata, "registration_endpoint"), origin(issuer),
                    server.entry().allowLoopbackHttp()));
        }
        if ("api.githubcopilot.com".equalsIgnoreCase(server.endpoint().getHost())) {
            throw incompatible("GitHub MCP 不支持动态注册。OAuth 需要预注册应用与匹配的回调地址。"
                    + "工作台仅支持公有客户端，PAT 属于宿主凭据，不能验证 OAuth。");
        }
        throw incompatible("未找到可用的公有客户端身份。请在手动配置中选择预注册，"
                + "使用已注册的公有应用 Client ID 和对应回调地址。");
    }

    // 仅使用部署方配置的公开文档副本，不从 MCP 服务器接受客户端身份或下载任意文档。
    private String documentIdentity(URI redirect) {
        try {
            if (clientMetadata.length() <= 65536) {
                JsonNode doc = json.readTree(clientMetadata);
                String id = text(doc, "client_id");
                URI url = uri(id);
                validateUri(url, false);
                if (id.matches("[!-~]{1,512}") && url.getRawPath().length() > 1
                        && text(doc, "client_name") != null && !text(doc, "client_name").isBlank()
                        && "none".equals(text(doc, "token_endpoint_auth_method")) && !doc.has("client_secret")) {
                    return strings(doc, "redirect_uris").contains(redirect.toString()) ? id : null;
                }
            }
        } catch (IOException | McpOAuthFailure invalid) {
            // 不回显部署配置、URL 或解析异常。
        }
        throw incompatible("工作台公有客户端元数据配置无效，请核对 HTTPS 文档和认证方式");
    }

    private static URI selectIssuer(Server server, List<String> advertised, URI configured) {
        if (server.oauth().issuer() != null && !server.oauth().issuer().toString().equals(String.valueOf(configured))) {
            throw incompatible("请使用连接指定的 OAuth issuer");
        }
        if (configured != null) {
            if (!advertised.contains(configured.toString())) {
                throw incompatible("MCP 资源未公布配置指定的 OAuth issuer");
            }
            validateIssuer(configured, server.endpoint(), server.entry().allowLoopbackHttp());
            return configured;
        }
        List<URI> candidates = advertised.stream().distinct().map(McpOAuthProtocol::uri).toList();
        if (candidates.size() != 1 || !origin(server.endpoint()).equals(origin(candidates.getFirst()))) {
            throw incompatible("请显式配置 MCP 资源公布的 OAuth issuer");
        }
        URI issuer = candidates.getFirst();
        validateIssuer(issuer, server.endpoint(), server.entry().allowLoopbackHttp());
        return issuer;
    }

    static void validateIssuer(URI issuer, URI resource, boolean allowLoopbackHttp) {
        validateUri(issuer, allowLoopbackHttp);
        if (!"https".equalsIgnoreCase(issuer.getScheme()) && !origin(issuer).equals(origin(resource))) {
            throw incompatible("本机 HTTP 授权服务器必须与 MCP 资源同源");
        }
    }

    private static URI requiredUri(String value, URI trustedOrigin, boolean allowLoopbackHttp) {
        URI uri = uri(value);
        validateUri(uri, allowLoopbackHttp);
        if (!trustedOrigin.equals(origin(uri))) {
            throw incompatible("OAuth 元数据指向另一来源，请检查资源或授权服务器配置");
        }
        return uri;
    }

    private static void validateUri(URI uri, boolean allowLoopbackHttp) {
        boolean local = allowLoopbackHttp && "http".equalsIgnoreCase(uri.getScheme())
                && ("127.0.0.1".equals(uri.getHost()) || "[::1]".equals(uri.getHost()));
        if (uri.getHost() == null || uri.getPort() == 0 || uri.getPort() > 65535
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !uri.equals(uri.normalize()) || !("https".equalsIgnoreCase(uri.getScheme()) || local)) {
            throw incompatible("OAuth 元数据端点必须使用有效的 HTTPS URL，本机 HTTP 需显式启用");
        }
    }

    private static URI uri(String value) {
        try {
            if (value != null && value.length() <= 2048) {
                URI uri = URI.create(value);
                if (uri.isAbsolute() && uri.getHost() != null) {
                    return uri;
                }
            }
        } catch (IllegalArgumentException malformed) {
            // 诊断不返回远端提供的 URL。
        }
        throw incompatible("OAuth 元数据缺少有效的资源或端点 URL");
    }

    private static URI origin(URI uri) {
        return uri.resolve("/");
    }

    private JsonNode discoverDocument(McpOAuthHttp.Stage stage, List<URI> candidates, String unavailable) {
        for (URI candidate : new LinkedHashSet<>(candidates)) {
            JsonNode document = metadata(stage, candidate);
            if (document != null) {
                return document;
            }
        }
        throw incompatible(unavailable);
    }

    private JsonNode metadata(McpOAuthHttp.Stage stage, URI uri) {
        var request = HttpRequest.newBuilder(uri).header("Accept", "application/json")
                .header("MCP-Protocol-Version", ProtocolVersions.MCP_2025_11_25).GET();
        var response = http.send(stage, request);
        int status = response.statusCode();
        if (status == 404 || status == 410) {
            return null;
        }
        if (status != 200) {
            throw responseFailure(response, "OAuth 元数据不可用，请检查服务配置及重定向")
                    .at(stage, Reason.HTTP_ERROR, status);
        }
        try {
            return document(response);
        } catch (McpOAuthFailure malformed) {
            throw malformed.at(stage, Reason.INVALID_JSON, status);
        }
    }

    String register(Metadata metadata, URI redirect) {
        var request = json.createObjectNode();
        request.put("client_name", "DelveForge");
        request.put("token_endpoint_auth_method", "none");
        request.put("application_type", "native");
        request.putArray("redirect_uris").add(redirect.toString());
        request.putArray("response_types").add("code");
        var grants = request.putArray("grant_types").add("authorization_code");
        if (metadata.refreshSupported()) {
            grants.add("refresh_token");
        }
        var response = http.send(McpOAuthHttp.Stage.REGISTER, HttpRequest.newBuilder(metadata.identity().registration()).header("Accept", "application/json")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(request.toString())));
        int status = response.statusCode();
        if (status != 201 && status != 200) {
            throw responseFailure(response, "OAuth 动态注册被拒绝，请检查公有客户端和回调要求")
                    .at(McpOAuthHttp.Stage.REGISTER, Reason.HTTP_ERROR, status);
        }
        JsonNode client;
        try {
            client = document(response);
        } catch (McpOAuthFailure malformed) {
            throw incompatible("OAuth 动态注册响应解析失败，预期 JSON 对象")
                    .at(McpOAuthHttp.Stage.REGISTER, Reason.INVALID_JSON, status);
        }
        String id = text(client, "client_id");
        if (id == null || !id.matches("[!-~]{1,512}")) {
            throw incompatible("OAuth 动态注册响应校验失败，client_id 缺失或格式无效")
                    .at(McpOAuthHttp.Stage.REGISTER, Reason.CLIENT_ID, status);
        }
        if (!client.has("token_endpoint_auth_method")) {
            throw incompatible("OAuth 动态注册响应校验失败，缺少 token_endpoint_auth_method")
                    .at(McpOAuthHttp.Stage.REGISTER, Reason.AUTH_METHOD_MISSING, status);
        }
        if (!"none".equals(text(client, "token_endpoint_auth_method"))) {
            throw incompatible("OAuth 动态注册响应校验失败，token_endpoint_auth_method 必须为 none")
                    .at(McpOAuthHttp.Stage.REGISTER, Reason.AUTH_METHOD_MISMATCH, status);
        }
        if (!client.has("redirect_uris")) {
            throw incompatible("OAuth 动态注册响应校验失败，缺少 redirect_uris")
                    .at(McpOAuthHttp.Stage.REGISTER, Reason.REDIRECT_URIS_MISSING, status);
        }
        var redirects = registrationValues(client, "redirect_uris", Reason.REDIRECT_URIS_MALFORMED, status);
        if (redirects.isEmpty()) {
            throw incompatible("OAuth 动态注册响应校验失败，redirect_uris 为空列表")
                    .at(McpOAuthHttp.Stage.REGISTER, Reason.REDIRECT_URIS_EMPTY, status);
        }
        // RFC 6749 §3.1.2.3：可注册多个回调，授权和换码只使用本机生成的完整地址。
        if (!redirects.contains(redirect.toString())) {
            throw incompatible("OAuth 动态注册响应校验失败，redirect_uris 未精确匹配指定回调")
                    .at(McpOAuthHttp.Stage.REGISTER, Reason.REDIRECT_URIS_NO_MATCH, status);
        }
        if (client.has("grant_types") && !registrationValues(client, "grant_types", Reason.GRANT_TYPES, status).contains("authorization_code")) {
            throw incompatible("OAuth 动态注册响应校验失败，grant_types 不含 authorization_code")
                    .at(McpOAuthHttp.Stage.REGISTER, Reason.GRANT_TYPES, status);
        }
        if (client.has("response_types") && !registrationValues(client, "response_types", Reason.RESPONSE_TYPES, status).contains("code")) {
            throw incompatible("OAuth 动态注册响应校验失败，response_types 不含 code")
                    .at(McpOAuthHttp.Stage.REGISTER, Reason.RESPONSE_TYPES, status);
        }
        // 公有客户端只需注册 ID。服务端返回的管理凭据无需保存。
        return id;
    }

    private static List<String> registrationValues(JsonNode client, String field, Reason reason, int status) {
        try {
            return strings(client, field);
        } catch (McpOAuthFailure malformed) {
            throw incompatible("OAuth 动态注册响应校验失败，" + field + " 格式无效")
                    .at(McpOAuthHttp.Stage.REGISTER, reason, status);
        }
    }

    static OAuth2AuthorizationRequest authorization(Metadata metadata, Client client, String state) {
        try {
            var builder = OAuth2AuthorizationRequest.authorizationCode().clientId(client.id()).state(state)
                    .authorizationUri(metadata.authorization().toString()).redirectUri(client.redirect().toString())
                    .scopes(metadata.scopes())
                    .additionalParameters(values -> values.put("resource", client.resource().toString()));
            OAuth2AuthorizationRequestCustomizers.withPkce().accept(builder);
            return builder.build();
        } catch (IllegalArgumentException invalid) {
            throw incompatible("无法生成 OAuth 授权请求，请检查客户端注册配置")
                    .at(McpOAuthHttp.Stage.AUTHORIZE, Reason.REDIRECT_BUILD, 0);
        }
    }

    Tokens exchange(Client client, OAuth2AuthorizationRequest request, String code, Instant now) {
        var response = OAuth2AuthorizationResponse.success(code).state(request.getState())
                .redirectUri(client.redirect().toString()).build();
        var grant = new OAuth2AuthorizationCodeGrantRequest(registration(client),
                new OAuth2AuthorizationExchange(request, response));
        return tokens(client, grant, request.getScopes(), now);
    }

    Tokens refresh(Client client, Tokens previous, Instant now) {
        var access = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, previous.accessToken(),
                null, null, previous.scopes());
        var grant = new OAuth2RefreshTokenGrantRequest(registration(client), access,
                new OAuth2RefreshToken(previous.refreshToken(), null), Set.of());
        Tokens response = tokens(client, grant, previous.scopes(), now);
        return response.refreshToken() == null
                ? new Tokens(response.accessToken(), previous.refreshToken(), response.expiresAt(), response.scopes())
                : response;
    }

    private static ClientRegistration registration(Client client) {
        return ClientRegistration.withRegistrationId("mcp").clientId(client.id())
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationUri(client.issuer().toString()).tokenUri(client.token().toString())
                .redirectUri(client.redirect().toString()).build();
    }

    private Tokens tokens(Client client, AbstractOAuth2AuthorizationGrantRequest grant,
            Set<String> defaultScopes, Instant now) {
        var parameters = new DefaultOAuth2TokenRequestParametersConverter<>().convert(grant);
        parameters.set("resource", client.resource().toString());
        String body = parameters.entrySet().stream().flatMap(field -> field.getValue().stream()
                .map(value -> form(field.getKey()) + "=" + form(value))).collect(Collectors.joining("&"));
        var response = http.send(McpOAuthHttp.Stage.TOKEN, HttpRequest.newBuilder(client.token()).header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)));
        if (response.statusCode() != 200) {
            if ((response.statusCode() == 400 || response.statusCode() == 401)
                    && "invalid_grant".equals(errorCode(response))) {
                throw reauthorize("OAuth 授权码或刷新授权已失效，请重新授权");
            }
            throw responseFailure(response, "OAuth 令牌请求被拒绝，请检查客户端、回调和权限");
        }
        JsonNode document;
        try {
            document = document(response);
        } catch (McpOAuthFailure invalidJson) {
            throw tokenResponse(McpAuthorizationResult.TOKEN_RESPONSE_INVALID);
        }
        if (!"Bearer".equalsIgnoreCase(text(document, "token_type"))) {
            throw tokenResponse(McpAuthorizationResult.TOKEN_TYPE_INVALID);
        }
        String access = accessToken(document);
        String refresh = text(document, "refresh_token");
        if (document.has("refresh_token") && (refresh == null || !refresh.matches("[!-~]{1,16384}"))) {
            throw tokenResponse(McpAuthorizationResult.REFRESH_TOKEN_INVALID);
        }
        if (document.has("resource")) {
            URI resource;
            try {
                resource = uri(text(document, "resource"));
            } catch (McpOAuthFailure invalidResource) {
                throw tokenResponse(McpAuthorizationResult.TOKEN_RESOURCE_MISMATCH);
            }
            if (!client.resource().equals(resource)) {
                throw tokenResponse(McpAuthorizationResult.TOKEN_RESOURCE_MISMATCH);
            }
        }
        long expiry = 0;
        if (document.has("expires_in")) {
            String seconds = document.path("expires_in").asText();
            if (!seconds.matches("[0-9]{1,10}")) {
                throw tokenResponse(McpAuthorizationResult.TOKEN_RESPONSE_INVALID, "OAuth 令牌有效期无效");
            }
            expiry = now.plusSeconds(Long.parseLong(seconds)).getEpochSecond();
        }
        String scope = text(document, "scope");
        Set<String> grantedScopes = defaultScopes;
        try {
            if (document.has("scope")) {
                if (scope == null) {
                    throw incompatible("OAuth 响应包含无效的 scope");
                }
                grantedScopes = Set.copyOf(scopes(scope));
            }
        } catch (McpOAuthFailure invalidScope) {
            throw tokenResponse(McpAuthorizationResult.TOKEN_RESPONSE_INVALID, "OAuth 响应包含无效的 scope");
        }
        return new Tokens(access, refresh, expiry, grantedScopes);
    }

    private static String accessToken(JsonNode document) {
        JsonNode field = document.get("access_token");
        if (field == null) {
            throw tokenResponse(McpAuthorizationResult.ACCESS_TOKEN_MISSING);
        }
        if (!field.isTextual()) {
            throw tokenResponse(McpAuthorizationResult.ACCESS_TOKEN_TYPE);
        }
        String access = field.textValue();
        if (access.isEmpty() || access.length() > 16384) {
            throw tokenResponse(McpAuthorizationResult.ACCESS_TOKEN_LENGTH);
        }
        // 不透明令牌原样进入 Authorization 请求头，范围限于可安全发送的非空白 ASCII。
        if (!access.matches("[!-~]+")) {
            throw tokenResponse(McpAuthorizationResult.ACCESS_TOKEN_FORMAT);
        }
        return access;
    }

    private JsonNode document(HttpResponse<byte[]> response) {
        try {
            JsonNode parsed = json.readTree(response.body());
            if (parsed != null && parsed.isObject()) {
                return parsed;
            }
        } catch (IOException malformed) {
            // 响应可能包含密钥或注册凭据。
        }
        throw incompatible("OAuth 服务返回了无效的 JSON");
    }

    private String errorCode(HttpResponse<byte[]> response) {
        try {
            return text(document(response), "error");
        } catch (McpOAuthFailure malformed) {
            return null;
        }
    }

    private static McpOAuthFailure responseFailure(HttpResponse<byte[]> response, String message) {
        int status = response.statusCode();
        return status == 408 || status == 429 || status >= 500
                ? network("OAuth 服务暂时不可用，请稍后重试") : incompatible(message);
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).textValue();
    }

    private static List<String> strings(JsonNode document, String key) {
        JsonNode node = document.get(key);
        if (node == null) {
            return List.of();
        }
        if (!node.isArray() || node.size() > 128) {
            throw incompatible("OAuth 元数据字段格式无效");
        }
        var values = new ArrayList<String>();
        for (JsonNode item : node) {
            if (!item.isTextual() || item.textValue().length() > 2048) {
                throw incompatible("OAuth 元数据字段格式无效");
            }
            values.add(item.textValue());
        }
        return values;
    }

    private static List<String> scopes(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        List<String> result = Arrays.asList(value.strip().split(" +"));
        if (result.size() > 128 || result.stream().anyMatch(scope -> !SCOPE.matcher(scope).matches())) {
            throw incompatible("OAuth 服务返回了无效的 scope");
        }
        return result;
    }

    private static String form(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static List<String> challengeFields(String header) {
        // 引号内的逗号属于当前参数，不能开启另一条 challenge。
        var fields = new ArrayList<String>();
        boolean quoted = false;
        int start = 0;
        for (int offset = 0; offset < header.length(); offset++) {
            char character = header.charAt(offset);
            if (character == '\\' && quoted) {
                offset++;
            } else if (character == '"') {
                quoted = !quoted;
            } else if (character == ',' && !quoted) {
                fields.add(header.substring(start, offset));
                start = offset + 1;
            }
        }
        if (quoted) {
            throw incompatible("MCP 认证要求包含不完整的引号");
        }
        fields.add(header.substring(start));
        return fields;
    }

    static Map<String, String> bearer(List<String> headers) {
        for (String header : headers) {
            var params = new LinkedHashMap<String, String>();
            boolean bearer = false;
            if (header.length() > 8192) {
                throw incompatible("MCP 认证要求超过请求头上限");
            }
            for (String field : challengeFields(header)) {
                String part = field.strip();
                if (!AUTH_PARAM.matcher(part).matches()) {
                    if (bearer) {
                        return params;
                    }
                    var challenge = CHALLENGE.matcher(part);
                    if (!challenge.matches() || !"Bearer".equalsIgnoreCase(challenge.group(1))) {
                        continue;
                    }
                    bearer = true;
                    part = challenge.group(2) == null ? "" : challenge.group(2);
                }
                var parameter = AUTH_PARAM.matcher(part);
                if (bearer && parameter.matches()) {
                    String value = parameter.group(2) == null ? parameter.group(3)
                            : parameter.group(2).replaceAll("\\\\(.)", "$1");
                    String name = parameter.group(1).toLowerCase(Locale.ROOT);
                    if (params.putIfAbsent(name, value) != null) {
                        throw incompatible("MCP Bearer 认证要求重复，请检查远端配置");
                    }
                }
            }
            if (bearer) {
                return params;
            }
        }
        return Map.of();
    }
}
