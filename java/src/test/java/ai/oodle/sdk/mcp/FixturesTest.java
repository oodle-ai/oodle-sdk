// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk.mcp;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** Every golden fixture in spec/fixtures runs through the core. */
class FixturesTest {

    @Test
    void theSpecDirectoryHasFixtures() throws IOException {
        assertFalse(Harness.fixturePaths().isEmpty(), "no fixtures found in " + Harness.specDir());
    }

    @TestFactory
    Stream<DynamicTest> goldenFixtures() throws IOException {
        List<Path> paths = Harness.fixturePaths();
        return paths.stream().map(path -> {
            String name = path.getFileName().toString().replace(".json", "");
            return DynamicTest.dynamicTest(name, () -> {
                Map<String, Object> fixture = Harness.readFixture(path);
                Harness.check(fixture, Harness.runFixture(fixture));
            });
        });
    }
}
