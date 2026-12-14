package deal.run;

import deal.codegen.Backend;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The one {@code deal run} verb, for every backend.
 *
 * <p>Targets: a compiled directory (the backend is detected from its
 * contents); an evaluation call over a compiled directory
 * ({@code <dir> <module>.<export> [-- <args>…]}); or a source entry, which is
 * compiled with the shared compile flags and then run. No backend-specific
 * verb exists; backend options carry the backend's name ({@code --llvm-*},
 * {@code --js-host}).</p>
 */
public final class RunCommand {

    private RunCommand() {}

    public static int execute(String[] args) throws IOException {
        List<String> positional = new ArrayList<>();
        List<String> trailing = new ArrayList<>();
        boolean json = false;
        String runArgs = null;
        List<String> jsHosts = new ArrayList<>();
        String backendName = null;
        // The shared compile flags: forwarded verbatim when the target is a source entry.
        List<String> compileFlags = new ArrayList<>();
        // Flags whose meaning is a compile step (they need a source entry target).
        List<String> compileOnlyFlags = new ArrayList<>();
        boolean verbose = false;
        boolean afterSeparator = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (afterSeparator) {
                trailing.add(arg);
                continue;
            }
            switch (arg) {
                case "--" -> afterSeparator = true;
                case "--json" -> json = true;
                case "--run-args" -> {
                    if (i + 1 >= args.length) throw new RunError("--run-args requires a JSON array");
                    runArgs = args[++i];
                }
                case "--js-host" -> {
                    if (i + 1 >= args.length) throw new RunError("--js-host requires a file argument");
                    jsHosts.add(args[++i]);
                }
                case "--backend" -> {
                    if (i + 1 >= args.length) throw new RunError("--backend requires a backend name");
                    backendName = args[++i];
                    compileFlags.add("--backend"); compileFlags.add(backendName);
                }
                case "--output", "-o" -> {
                    if (i + 1 >= args.length) throw new RunError("--output requires a directory argument");
                    compileFlags.add(arg); compileFlags.add(args[++i]);
                    compileOnlyFlags.add(arg);
                }
                case "--diagnostics-json" -> {
                    if (i + 1 >= args.length) throw new RunError("--diagnostics-json requires a path argument");
                    compileFlags.add(arg); compileFlags.add(args[++i]);
                    compileOnlyFlags.add(arg);
                }
                case "--verbose", "-v" -> { verbose = true; compileFlags.add(arg); }
                case "--dump-ir", "--source-map" -> { compileFlags.add(arg); compileOnlyFlags.add(arg); }
                case "--llvm-opt-level", "--llvm-product", "--llvm-host" -> {
                    if (i + 1 >= args.length) throw new RunError(arg + " requires an argument");
                    compileFlags.add(arg); compileFlags.add(args[++i]);
                    compileOnlyFlags.add(arg);
                }
                default -> {
                    if (arg.startsWith("-")) {
                        throw new RunError("unknown option '" + arg + "'");
                    }
                    positional.add(arg);
                }
            }
        }
        if (positional.isEmpty()) throw new RunError("deal run: missing target");
        // The typed argument list, shared by every backend: exact JSON types from
        // --run-args, literal-form otherwise.
        java.util.List<RunArgs.Arg> typedArgs;
        try {
            typedArgs = runArgs != null ? RunArgs.fromJson(runArgs)
                : RunArgs.fromLiterals(trailing);
        } catch (RuntimeException badArgs) {
            throw new RunError("deal run: " + badArgs.getMessage());
        }

        try {
            Path target = Path.of(positional.get(0)).toAbsolutePath().normalize();
            if (!Files.exists(target)) {
                throw new RunError("deal run: target does not exist: " + target);
            }
            if (Files.isDirectory(target)) {
                if (!compileOnlyFlags.isEmpty()) {
                    throw new RunError("deal run: " + compileOnlyFlags.get(0)
                        + " applies to a source entry (compile step); a compiled directory takes no compile flags");
                }
                return RunDirect.runDirectory(target, backendName, positional, typedArgs,
                    json, jsHosts, verbose);
            }
            // A source entry: compile with the shared compile flags, then run the output.
            return RunDirect.runSource(target, compileFlags, positional, typedArgs,
                json, jsHosts, verbose);
        } catch (RunError error) {
            System.err.println(error.getMessage());
            return 2;
        }
    }
}
