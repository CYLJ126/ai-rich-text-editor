package com.arte.core.constant;

/**
 * 服务端写入的 MCP 传输上下文属性名。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/18 20:26 ✾
 */
public final class McpRequestAttributes {

    public static final String AUTHENTICATED_REQUEST = "arte.authenticatedRequest";
    public static final String RECHECK_REQUEST_SESSION = "arte.recheckRequestSession";

    private McpRequestAttributes() {
    }
}
