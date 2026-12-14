package deal.run;

import deal.codegen.Backend;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Target detection and dispatch for {@code deal run}: a compiled directory is
 * identified by its contents, an evaluation call names the export on it, and
 * a source entry is compiled first through the shared compile path.
 */
final class RunDirect {

    private RunDirect() {}

    /** The backend a compiled directory carries, or {@code null} when none matches. */
    static Backend detect(Path dir) {
        if (Files.exists(dir.resolve("deal/runtime.js"))
                || !list(dir, ".js").isEmpty()) return Backend.JS;
        if (Files.exists(dir.resolve("deal/runtime.lua"))
                || !list(dir, ".lua").isEmpty()) return Backend.LUAJIT;
        if (Files.exists(dir.resolve("deal/runtime.jar"))
                || Files.exists(dir.resolve("Main.java"))
                || Files.isDirectory(dir.resolve("deal/codegen"))) return Backend.JVM;
        if (!list(dir, "").stream().filter(p -> Files.isExecutable(p)).toList().isEmpty()) {
            return Backend.LLVM;
        }
        return null;
    }

    private static List<Path> list(Path dir, String suffix) {
        try (var s = Files.list(dir)) {
            return s.filter(p -> Files.isRegularFile(p)
                    && (suffix.isEmpty() || p.getFileName().toString().endsWith(suffix)))
                .toList();
        } catch (IOException e) {
            throw new RunError("deal run: cannot read directory " + dir + ": " + e.getMessage());
        }
    }

    static int runDirectory(Path dir, String backendName, List<String> positional,
            List<String> trailing, String runArgs, boolean json, List<String> jsHosts,
            boolean verbose)
            throws IOException {
        Backend detected = detect(dir);
        if (detected == null) {
            throw new RunError("deal run: " + dir + " carries no compiled output for a known backend");
        }
        if (backendName != null) {
            Backend requested = Backend.fromCliName(backendName).orElseThrow(
                () -> new RunError("deal run: unknown backend '" + backendName + "'"));
            if (requested != detected) {
                throw new RunError("deal run: --backend " + backendName
                    + " disagrees with the compiled output of " + dir + " (" + detected.cliName() + ")");
            }
        }
        if (verbose) {
            System.out.println("Backend: " + detected.cliName());
            System.out.println("Target: " + dir);
        }
        if (detected == Backend.JS) {
            return JsRunner.run(dir, positional.size() > 1 ? positional.get(1) : null,
                trailing, runArgs, json, jsHosts);
        }
        if (detected == Backend.LLVM) {
            return LlvmRunner.run(dir, trailing);
        }
        if (detected == Backend.LUAJIT) {
            return LuaJitRunner.run(dir, positional.size() > 1 ? positional.get(1) : null,
                positional.size() > 2 ? positional.subList(2, positional.size()) : List.of(),
                trailing, runArgs, json);
        }
        if (detected == Backend.JVM) {
            return JvmRunner.run(dir, positional.size() > 1 ? positional.get(1) : null,
                positional.size() > 2 ? positional.subList(2, positional.size()) : List.of(),
                trailing, runArgs, json);
        }
        throw new RunError("deal run: unknown backend for " + dir);
    }

    /** A source entry: the shared compile verb compiles it, then the output is run. */
    static int runSource(Path entry, List<String> compileFlags, List<String> positional,
            List<String> trailing, String runArgs, boolean json, List<String> jsHosts,
            boolean verbose)
            throws IOException {
        java.util.List<String> argv = new java.util.ArrayList<>();
        argv.add(entry.toString());
        argv.addAll(compileFlags);
        String output = null;
        for (int i = 0; i < compileFlags.size() - 1; i++) {
            if (compileFlags.get(i).equals("--output") || compileFlags.get(i).equals("-o")) {
                output = compileFlags.get(i + 1);
            }
        }
        int status = deal.Main.compileOnly(argv.toArray(String[]::new));
        if (status != 0) return status;
        if (output == null) {
            throw new RunError("deal run: a source entry needs --output to locate the compiled output");
        }
        Path dir = Path.of(output).toAbsolutePath().normalize();
        // The export call form carries the export after the target, before `--`.
        List<String> call = positional.size() > 1
            ? List.of(dir.toString(), positional.get(1)) : List.of(dir.toString());
        return runDirectory(dir, null, call, trailing, runArgs, json, jsHosts, verbose);
    }
}
