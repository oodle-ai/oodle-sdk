// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** The constants class and the spec name the same proposed names. */
class SemconvTest {

    private static Path specDir() {
        String configured = System.getProperty("oodle.spec.dir");
        return Path.of(configured != null ? configured : "../spec");
    }

    private static Set<String> proposedInSpec() throws IOException {
        String text = Files.readString(specDir().resolve("mcp/attributes.md"), StandardCharsets.UTF_8);
        String section = text.split("## 11. Proposed names", 2)[1].split("### Hosts with names of their own", 2)[0];
        Set<String> names = new HashSet<>();
        Matcher matcher = Pattern.compile("(?m)^\\| `([a-z_.]+)` \\|").matcher(section);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }

    private static List<String> stringConstants() throws IllegalAccessException {
        List<String> values = new ArrayList<>();
        for (Field field : Semconv.class.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (Modifier.isPublic(modifiers) && Modifier.isStatic(modifiers) && field.getType() == String.class) {
                values.add((String) field.get(null));
            }
        }
        return values;
    }

    @Test
    void theProposedNamesEqualTheSpecTable() throws IOException {
        assertEquals(proposedInSpec(), Semconv.PROPOSED);
    }

    @Test
    void noConstantCarriesAVendorPrefix() throws IllegalAccessException {
        List<String> values = stringConstants();
        assertFalse(values.isEmpty());
        assertEquals(
                List.of(), values.stream().filter(v -> v.startsWith("oodle.")).toList());
    }

    @Test
    void everyProposedNameIsAnSdkAttributeOrASignal() {
        for (String name : Semconv.PROPOSED) {
            if (!Semconv.PROPOSED_SIGNALS.contains(name)) {
                assertTrue(Semconv.SDK_SPAN_ATTRIBUTES.contains(name), name);
            }
        }
    }

    @Test
    void theVersionComesFromTheBuild() {
        assertFalse(Version.VERSION.equals("unknown"));
        assertFalse(Version.VERSION.contains("${"));
    }
}
