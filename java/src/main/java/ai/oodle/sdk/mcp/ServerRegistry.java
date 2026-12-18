// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * What the server has registered. It feeds the cardinality guard.
 *
 * <p>The tool and prompt names are suppliers, so a server that registers tools after start is read
 * at call time. When they are not given (a server whose list cannot be read at call time), the
 * registry learns the names from the server's own listings, as the client side does: before the
 * first listing every name passes the guard.
 */
public final class ServerRegistry {

    private final Supplier<? extends Iterable<String>> tools;
    private final Supplier<? extends Iterable<String>> prompts;
    private final String instructions;
    private volatile Set<String> learnedTools;
    private volatile Set<String> learnedPrompts;

    /** A registry that learns every name from the listings. */
    public ServerRegistry() {
        this(null, null, null);
    }

    /**
     * @param tools the registered tool names, read at call time; {@code null} to learn them
     * @param prompts the registered prompt names, read at call time; {@code null} to learn them
     * @param instructions the server instructions, or {@code null}
     */
    public ServerRegistry(
            Supplier<? extends Iterable<String>> tools,
            Supplier<? extends Iterable<String>> prompts,
            String instructions) {
        this.tools = tools;
        this.prompts = prompts;
        this.instructions = instructions;
    }

    public String instructions() {
        return instructions;
    }

    /** The tool names, or {@code null} when they are not known yet. */
    public Set<String> knownTools() {
        return tools == null ? learnedTools : namesOf(tools);
    }

    /** The prompt names, or {@code null} when they are not known yet. */
    public Set<String> knownPrompts() {
        return prompts == null ? learnedPrompts : namesOf(prompts);
    }

    void learnTools(Set<String> names) {
        this.learnedTools = Set.copyOf(names);
    }

    void learnPrompts(Set<String> names) {
        this.learnedPrompts = Set.copyOf(names);
    }

    private static Set<String> namesOf(Supplier<? extends Iterable<String>> source) {
        Set<String> out = new LinkedHashSet<>();
        Iterable<String> names = source.get();
        if (names != null) {
            names.forEach(out::add);
        }
        return out;
    }
}
