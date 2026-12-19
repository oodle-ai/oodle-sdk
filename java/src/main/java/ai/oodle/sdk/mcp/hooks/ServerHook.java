// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp.hooks;

import ai.oodle.sdk.mcp.ServerCore;

/** A server wrapper of the SDK. It gives the core it feeds, for the host API. */
public interface ServerHook {
    ServerCore core();
}
