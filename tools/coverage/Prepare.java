package coverage.prepare;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;
import org.jacoco.cli.internal.core.instr.Instrumenter;
import org.jacoco.cli.internal.core.runtime.OfflineInstrumentationAccessGenerator;
import org.jacoco.cli.internal.asm.Opcodes;

/** Gate-only offline instrumentation; original production bytes remain the report denominator. */
public final class Prepare {
    public static void main(String[] args) throws Exception {
        Path build = Path.of(args[0]).toAbsolutePath();
        Path production = build.resolve("deal");
        Path originals = build.resolve("coverage-original/deal");
        var offline = new OfflineInstrumentationAccessGenerator();
        var instrumenter = new Instrumenter((id, name, count, visitor) -> {
            visitor.visitMethodInsn(Opcodes.INVOKESTATIC, "coverage/runtime/Bootstrap",
                "initialize", "()V", false);
            return offline.generateDataAccessor(id, name, count, visitor);
        });
        // Install the exact agent runtime beside production classes. A child carrying
        // only JvmRuntime's code-source root therefore has all runtime dependencies.
        try (var jar = new ZipFile(args[1])) {
            for (var entry : jar.stream().filter(e -> !e.isDirectory()
                    && e.getName().startsWith("org/jacoco/agent/rt/")).toList()) {
                Path target = build.resolve(entry.getName());
                Files.createDirectories(target.getParent());
                try (var input = jar.getInputStream(entry)) { Files.copy(input, target); }
            }
        }
        int count = 0;
        try (var paths = Files.walk(production)) {
            for (Path file : paths.filter(p -> p.toString().endsWith(".class")).toList()) {
                byte[] original = Files.readAllBytes(file);
                Path saved = originals.resolve(production.relativize(file));
                Files.createDirectories(saved.getParent());
                Files.write(saved, original);
                Files.write(file, instrumenter.instrument(original, file.toString()));
                count++;
            }
        }
        if (count == 0) throw new IllegalStateException("no production classes to instrument");
        System.out.println("=== Pre-instrumented " + count + " production classes ===");
    }
}
