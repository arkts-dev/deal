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
            List<RunArgs.Arg> typedArgs, boolean json, List<String> jsHosts,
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
        String export = positional.size() > 1 ? positional.get(1) : null;
        if (detected == Backend.JS) {
            return JsRunner.run(dir, export, typedArgs, json, jsHosts);
        }
        if (detected == Backend.LLVM) {
            // A linked product is a program, not a module surface: a positional
            // export name is misuse, named as such instead of becoming argv.
            if (positional.size() > 1) {
                throw new RunError("deal run: " + dir + " is a linked llvm product;"
                    + " pass program arguments after --, not an export name '"
                    + positional.get(1) + "'");
            }
            return LlvmRunner.run(dir, typedArgs, json);
        }
        if (detected == Backend.LUAJIT) {
            return LuaJitRunner.run(dir, export, typedArgs, json);
        }
        if (detected == Backend.JVM) {
            return JvmRunner.run(dir, export, typedArgs, json);
        }
        throw new RunError("deal run: unknown backend for " + dir);
    }

    /** A source entry: the shared compile verb compiles it, then the output is run. */
    static int runSource(Path entry, List<String> compileFlags, List<String> positional,
            List<RunArgs.Arg> typedArgs, boolean json, List<String> jsHosts,
            boolean verbose)
            throws IOException {
        java.util.List<String> argv = new java.util.ArrayList<>();
        argv.add(entry.toString());
        argv.addAll(compileFlags);
        String output = null;
        String llvmProduct = null;
        String backendFlag = null;
        for (int i = 0; i < compileFlags.size() - 1; i++) {
            if (compileFlags.get(i).equals("--output") || compileFlags.get(i).equals("-o")) {
                output = compileFlags.get(i + 1);
            }
            if (compileFlags.get(i).equals("--llvm-product")) llvmProduct = compileFlags.get(i + 1);
            if (compileFlags.get(i).equals("--backend")) backendFlag = compileFlags.get(i + 1);
        }
        // The effective backend and manifest directory resolve from the entry,
        // exactly as the compile verb resolves them.
        deal.project.ProjectLocator.LocateResult located = deal.project.ProjectLocator.locate(
            entry.toString(), new deal.project.CliOverrides(backendFlag, output));
        if (located.context() == null) {
            int status = deal.Main.compileOnly(argv.toArray(String[]::new));
            return status != 0 ? status : 2;
        }
        String effectiveBackend = located.context().backend();
        int status = deal.Main.compileOnly(argv.toArray(String[]::new));
        if (status != 0) return status;
        Path dir;
        if ("llvm".equals(effectiveBackend)) {
            // The linked product lives on the product path, not in the publication root.
            Path product = deal.Main.llvmProductPath(located.context(), entry, llvmProduct);
            if (!Files.isExecutable(product)) {
                throw new RunError("deal run: the linked llvm product is absent: " + product);
            }
            dir = product.getParent();
        } else {
            if (output == null) {
                output = located.context().outputPath().absoluteNormalizedPath();
            }
            dir = Path.of(output).toAbsolutePath().normalize();
        }
        // The export call form carries the export after the target, before `--`.
        List<String> call = positional.size() > 1
            ? List.of(dir.toString(), positional.get(1)) : List.of(dir.toString());
        return runDirectory(dir, null, call, typedArgs, json, jsHosts, verbose);
    }
}
