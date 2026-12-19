// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.hooks;

import ai.oodle.sdk.mcp.HttpInfo;
import io.modelcontextprotocol.common.McpTransportContext;

/**
 * The HTTP facts of one request, as the SDK's context extractor puts them in the library's {@link
 * McpTransportContext}.
 *
 * <p>The MCP library gives a handler only what the transport's context extractor put in the
 * transport context; by default that is nothing. {@code OodleMcpServlet.contextExtractor()} puts
 * the headers, the HTTP version and the peer address there, so the core can choose the HTTP
 * parent, name the client and record the client address.
 */
public final class HttpContext {

    /** The key of the {@link HttpInfo} in the transport context. */
    public static final String KEY = "oodle_sdk.mcp.http";

    private HttpContext() {}

    /** The HTTP facts of the request, or {@code null} when the extractor did not run. */
    public static HttpInfo of(McpTransportContext context) {
        if (context == null) {
            return null;
        }
        Object value = context.get(KEY);
        return value instanceof HttpInfo info ? info : null;
    }
}
