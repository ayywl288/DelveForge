package com.ayywl.delveforge.infrastructure.workbench;

import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 仅包含能安全显示给工作台的诊断，无供应商正文、端点参数或 OAuth 凭据。 */
final class McpOAuthFailure extends RuntimeException {
    enum Reason {
        TIMEOUT, INTERRUPTED, TRANSPORT, TOO_LARGE, HTTP_ERROR, INVALID_JSON, CLIENT_ID,
        AUTH_METHOD_MISSING, AUTH_METHOD_MISMATCH, REDIRECT_URIS_MISSING, REDIRECT_URIS_EMPTY,
        REDIRECT_URIS_MALFORMED, REDIRECT_URIS_NO_MATCH, GRANT_TYPES, RESPONSE_TYPES, REDIRECT_BUILD
    }

    private final McpConnectionState state;
    private final McpAuthorizationResult result;

    McpOAuthFailure(McpConnectionState state, String detail) {
        this(state, detail, null);
    }

    private McpOAuthFailure(McpConnectionState state, String detail, McpAuthorizationResult result) {
        super(detail);
        this.state = state;
        this.result = result;
    }

    // 只在手动发起的快连失败时记录。日志不接受异常、消息、请求或响应对象。
    private McpOAuthHttp.Stage stage;
    private Reason reason;
    private int status;

    McpOAuthFailure at(McpOAuthHttp.Stage stage, Reason reason, int status) {
        this.stage = stage;
        this.reason = reason;
        this.status = status;
        return this;
    }

    String quickConnectDetail(long started) {
        if (stage == null) {
            return getMessage();
        }
        UUID diagnosticId = UUID.randomUUID();
        LoggerFactory.getLogger(McpOAuthFailure.class).warn(
                "mcp_oauth_failure id={} stage={} reason={} http={} elapsed_ms={}",
                diagnosticId, stage, reason, status == 0 ? "NONE" : status,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        return getMessage() + "（诊断 ID " + diagnosticId + "）";
    }

    McpAuthorizationResult resultOr(McpAuthorizationResult fallback) {
        return result == null ? fallback : result;
    }

    static McpOAuthFailure tokenResponse(McpAuthorizationResult result) {
        return tokenResponse(result, result.title() + "。" + result.detail());
    }

    static McpOAuthFailure tokenResponse(McpAuthorizationResult result, String detail) {
        return new McpOAuthFailure(McpConnectionState.AUTHORIZATION_FAILED, detail, result);
    }

    McpConnectionState state() {
        return state;
    }

    static McpOAuthFailure incompatible(String detail) {
        return new McpOAuthFailure(McpConnectionState.INVALID_CONFIGURATION, detail);
    }

    static McpOAuthFailure network(String detail) {
        return new McpOAuthFailure(McpConnectionState.NETWORK_FAILURE, detail);
    }

    static McpOAuthFailure reauthorize(String detail) {
        return new McpOAuthFailure(McpConnectionState.REAUTHORIZATION_REQUIRED, detail);
    }
}
