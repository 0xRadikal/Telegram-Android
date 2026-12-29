package org.telegram.utils.proxy.lists;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

/**
 * Loads the example files the tests use: from the directory in the system property "examples.dir" (core/run-tests.sh),
 * or else from the test classpath at /proxylists/ (Telegram-Android: TMessagesProj/src/test/resources/proxylists/),
 * so the tests run unchanged in the app's Gradle build.
 */
final class Examples {
    private Examples() {}

    static byte[] bytes(String name) throws IOException {
        String dir = System.getProperty("examples.dir");
        if (dir != null) {
            return Files.readAllBytes(Paths.get(dir, name));
        }
        try (InputStream in = Examples.class.getResourceAsStream("/proxylists/" + name)) {
            if (in == null) {
                throw new IOException("example not found: set -Dexamples.dir or add /proxylists/" + name + " to test resources");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    static List<String> lines(String name) throws IOException {
        return Arrays.asList(new String(bytes(name), StandardCharsets.UTF_8).split("\n", -1));
    }
}
