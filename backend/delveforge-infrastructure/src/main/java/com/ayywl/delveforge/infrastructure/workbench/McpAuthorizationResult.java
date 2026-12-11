package com.ayywl.delveforge.infrastructure.workbench;

/** 可以在浏览器结果页及日志中公开的固定授权结果。 */
public enum McpAuthorizationResult {
    SAVED("complete", "授权已保存", "返回工作台查看连接状态和工具。"),
    INVALID_CALLBACK("failed", "无法验证这次授权", "返回工作台，从对应连接重新开始授权。"),
    EXPIRED("expired", "这次授权已超时", "返回工作台，从对应连接重新开始授权。"),
    CHANGED("configuration-changed", "连接配置已变更", "返回工作台，确认当前连接配置后再授权。"),
    ISSUER_REJECTED("issuer-rejected", "无法验证授权服务器", "返回工作台检查该连接的授权服务器和回调地址。"),
    DENIED("denied", "授权未获同意", "返回工作台。需要使用此连接时可重新授权。"),
    TOKEN_REJECTED("token-rejected", "授权码交换失败", "返回工作台，检查客户端注册、回调地址和授权权限。"),
    TOKEN_UNAVAILABLE("token-unavailable", "暂时无法联系授权服务", "返回工作台，等待服务恢复后再重新授权。"),
    TOKEN_RESPONSE_INVALID("token-response-invalid", "无法验证令牌响应", "返回工作台查看具体校验项。请确认服务支持兼容的 OAuth 流程。"),
    TOKEN_TYPE_INVALID("token-type-invalid", "令牌类型不受支持", "授权服务未确认 Bearer 令牌类型。请核对服务的 OAuth 兼容性。"),
    ACCESS_TOKEN_INVALID("access-token-invalid", "无法验证访问令牌", "返回工作台查看授权状态。"),
    ACCESS_TOKEN_MISSING("access-token-missing", "令牌响应缺少访问令牌", "请确认授权服务支持标准 OAuth 令牌响应。"),
    ACCESS_TOKEN_TYPE("access-token-type", "访问令牌字段类型无效", "授权服务应以文本字段返回访问令牌。"),
    ACCESS_TOKEN_LENGTH("access-token-length", "访问令牌长度未通过校验", "请联系服务提供方确认令牌响应格式。"),
    ACCESS_TOKEN_FORMAT("access-token-format", "访问令牌格式未通过校验", "请联系服务提供方确认 Bearer 令牌格式。"),
    REFRESH_TOKEN_INVALID("refresh-token-invalid", "刷新令牌格式无效", "授权服务的刷新令牌格式未通过验证。请核对服务的 OAuth 兼容性。"),
    TOKEN_RESOURCE_MISMATCH("token-resource-mismatch", "令牌资源与连接不匹配", "请按服务文档核对 MCP 端点和资源。"),
    SCOPE_INSUFFICIENT("scope-insufficient", "授权范围不足", "返回工作台检查 scope，并确认当前账户可授予所需权限。"),
    STORAGE_FAILED("storage-failed", "无法保存授权", "返回工作台检查本机凭据存储，恢复后重新授权。");

    private final String slug;
    private final String title;
    private final String detail;

    McpAuthorizationResult(String slug, String title, String detail) {
        this.slug = slug;
        this.title = title;
        this.detail = detail;
    }

    public String slug() {
        return slug;
    }

    public String title() {
        return title;
    }

    public String detail() {
        return detail;
    }
}
