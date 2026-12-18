// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The HTTP request (server side) or the server URL (client side) of one message. */
public final class HttpInfo {

    private static final Pattern FORWARDED_FOR =
            Pattern.compile("(?:^|[;,]\\s*)for=(\"?)([^;,\"]+)\\1", Pattern.CASE_INSENSITIVE);

    private final Map<String, String> headers;
    private final String httpVersion;
    private final String url;
    private final String peerAddress;

    /**
     * @param headers the request headers; the names are kept in lowercase
     * @param httpVersion the HTTP version ({@code 1.1}, {@code 2}), or {@code null}
     * @param url client side: the server URL
     * @param peerAddress server side: the address of the connection peer, when the transport
     *     gives it. It is the client only when no proxy sits in between.
     */
    public HttpInfo(Map<String, String> headers, String httpVersion, String url, String peerAddress) {
        Map<String, String> lower = new LinkedHashMap<>();
        if (headers != null) {
            headers.forEach((k, v) -> lower.put(k.toLowerCase(Locale.ROOT), v));
        }
        this.headers = Collections.unmodifiableMap(lower);
        this.httpVersion = httpVersion;
        this.url = url;
        this.peerAddress = peerAddress;
    }

    /** Client side: only the server URL is known. */
    public static HttpInfo forUrl(String url) {
        return new HttpInfo(Map.of(), null, url, null);
    }

    public Map<String, String> headers() {
        return headers;
    }

    public String httpVersion() {
        return httpVersion;
    }

    public String url() {
        return url;
    }

    public String peerAddress() {
        return peerAddress;
    }

    public String header(String name) {
        return headers.get(name.toLowerCase(Locale.ROOT));
    }

    /** The client behind any proxy: X-Forwarded-For, then Forwarded, then the peer. */
    public String clientAddress() {
        String forwardedFor = header("x-forwarded-for");
        if (forwardedFor != null && !forwardedFor.isEmpty()) {
            String first = forwardedFor.split(",", 2)[0].trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        String forwarded = header("forwarded");
        if (forwarded != null && !forwarded.isEmpty()) {
            String address = forwardedForNode(forwarded);
            if (address != null && !address.isEmpty()) {
                return address;
            }
        }
        return peerAddress == null || peerAddress.isEmpty() ? null : peerAddress;
    }

    /** The host and the port of a server; either can be {@code null}. */
    public record ServerAddress(String host, Long port) {}

    /** The host and port of the server URL; the port is the scheme default when not given. */
    public ServerAddress serverAddress() {
        if (url == null || url.isEmpty()) {
            return new ServerAddress(null, null);
        }
        URI parsed;
        try {
            parsed = new URI(url);
        } catch (Exception e) {
            return new ServerAddress(null, null);
        }
        String host = parsed.getHost();
        if (host != null && host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        Long port = parsed.getPort() >= 0 ? Long.valueOf(parsed.getPort()) : null;
        String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
        if (port == null && (scheme.equals("http") || scheme.equals("https"))) {
            port = scheme.equals("https") ? 443L : 80L;
        }
        return new ServerAddress(host == null || host.isEmpty() ? null : host, port);
    }

    /** The first {@code for=} node of a Forwarded header, without its port. */
    static String forwardedForNode(String value) {
        Matcher match = FORWARDED_FOR.matcher(value);
        if (!match.find()) {
            return null;
        }
        String node = match.group(2).trim();
        if (node.startsWith("[")) {
            // An IPv6 node is bracketed; the port follows the closing bracket.
            int end = node.indexOf(']');
            return end > 0 ? node.substring(1, end) : null;
        }
        int colon = node.lastIndexOf(':');
        if (colon == -1) {
            return node;
        }
        String host = node.substring(0, colon);
        return host.isEmpty() ? node : host;
    }
}
