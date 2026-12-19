// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import ai.oodle.sdk.mcp.hooks.HttpContext;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpTransportContextExtractor;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The transport context extractor for the servlet transports of the MCP Java SDK.
 *
 * <p>Give it to the transport builder ({@code .contextExtractor(OodleMcpServlet.contextExtractor())})
 * so the SDK sees the HTTP request of each message: the {@code traceparent} header that chooses
 * the parent, the {@code User-Agent} that names the client, the {@code X-Forwarded-For} that
 * gives the client address, and the HTTP version. Without it the SDK still traces every message,
 * with the ambient context as the HTTP parent.
 */
public final class OodleMcpServlet {

    private OodleMcpServlet() {}

    /** An extractor that records the HTTP request for the SDK. */
    public static McpTransportContextExtractor<HttpServletRequest> contextExtractor() {
        return contextExtractor(request -> McpTransportContext.EMPTY);
    }

    /** An extractor that runs {@code own} and adds the HTTP request for the SDK to its result. */
    public static McpTransportContextExtractor<HttpServletRequest> contextExtractor(
            McpTransportContextExtractor<HttpServletRequest> own) {
        return request -> {
            McpTransportContext context = own.extract(request);
            if (context == null) {
                context = McpTransportContext.EMPTY;
            }
            return context.putAll(Map.of(HttpContext.KEY, httpInfo(request)));
        };
    }

    static HttpInfo httpInfo(HttpServletRequest request) {
        Map<String, String> headers = new LinkedHashMap<>();
        Enumeration<String> names = request.getHeaderNames();
        while (names != null && names.hasMoreElements()) {
            String name = names.nextElement();
            // Repeated headers join with a comma, as HTTP allows.
            Enumeration<String> values = request.getHeaders(name);
            StringBuilder joined = new StringBuilder();
            while (values != null && values.hasMoreElements()) {
                if (joined.length() > 0) {
                    joined.append(", ");
                }
                joined.append(values.nextElement());
            }
            headers.put(name.toLowerCase(Locale.ROOT), joined.toString());
        }
        return new HttpInfo(headers, httpVersion(request.getProtocol()), null, request.getRemoteAddr());
    }

    /** {@code HTTP/1.1} gives {@code 1.1}, {@code HTTP/2.0} gives {@code 2}. */
    static String httpVersion(String protocol) {
        if (protocol == null || !protocol.toUpperCase(Locale.ROOT).startsWith("HTTP/")) {
            return null;
        }
        String version = protocol.substring(5);
        return version.equals("2.0") ? "2" : version.equals("3.0") ? "3" : version;
    }
}
