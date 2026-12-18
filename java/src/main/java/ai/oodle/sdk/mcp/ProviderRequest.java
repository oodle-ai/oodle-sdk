// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import java.util.Map;

/**
 * What an {@link McpConfig.AttributesProvider} sees for one message.
 *
 * <p>{@code params} has the intent value already removed. {@code headers} is empty on stdio and
 * on the client side; its names are in lowercase. The maps are read-only views.
 */
public record ProviderRequest(
        String method,
        Map<String, Object> params,
        Map<String, Object> meta,
        String toolName,
        String promptName,
        String clientName,
        String clientVersion,
        String sessionId,
        Map<String, String> headers) {}
