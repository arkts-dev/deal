package coverage.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Initializes offline JaCoCo before the first production probe, even in absolute-java children. */
public final class Bootstrap {
    private static boolean initialized;

    private Bootstrap() {}

    public static synchronized void initialize() {
        if (initialized) return;
        try {
            // Resolve relative to the runtime, not the child's working directory.
            Path build = Path.of(Bootstrap.class.getProtectionDomain().getCodeSource()
                .getLocation().toURI());
            Path directory = Files.createDirectories(build.resolve("jacoco-processes"));
            Path data = Files.createTempFile(directory, "process-", ".exec");
            System.setProperty("jacoco-agent.destfile", data.toString());
            System.setProperty("jacoco-agent.append", "false");
            initialized = true;
        } catch (Exception failure) {
            throw new IllegalStateException("cannot initialize process coverage", failure);
        }
    }
}
