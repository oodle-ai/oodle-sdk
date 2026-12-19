// SPDX-License-Identifier: Apache-2.0
package ai.oodle.sdk;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/** The version of this package, as the build wrote it. */
public final class Version {

    /** The package version, or {@code unknown} when the build did not record it. */
    public static final String VERSION = read();

    private Version() {}

    private static String read() {
        try (InputStream in = Version.class.getResourceAsStream("version.properties")) {
            if (in == null) {
                return "unknown";
            }
            Properties properties = new Properties();
            properties.load(in);
            return properties.getProperty("version", "unknown");
        } catch (IOException e) {
            return "unknown";
        }
    }
}
