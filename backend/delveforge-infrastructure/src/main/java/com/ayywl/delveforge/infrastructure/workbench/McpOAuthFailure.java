package com.ayywl.delveforge.infrastructure.workbench;

/** 仅包含能安全显示给工作台的诊断，无供应商正文、端点参数或 OAuth 凭据。 */
final class McpOAuthFailure extends RuntimeException {
    private final McpConnectionState state;

    McpOAuthFailure(McpConnectionState state, String detail) {
        super(detail);
        this.state = state;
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
