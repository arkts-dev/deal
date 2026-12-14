package deal;

import deal.codegen.Backend;
import deal.diagnostics.CompilerDiagnostic;
import deal.diagnostics.DiagnosticFormatter;
import deal.diagnostics.DiagnosticStructuredOutput;
import deal.distribution.DistributionHome;
import deal.module.CompilationOrchestrator;
import deal.project.CliOverrides;
import deal.project.ProjectContext;
import deal.project.ProjectLocator;
import deal.semantic.CompilerInvocation;
import deal.semantic.CompilerProfileProvider;
import deal.semantic.ReleaseConfiguration;
import deal.toolchain.NativeBuildException;
import deal.toolchain.NativeBuildPlan;
import deal.toolchain.NativeBuildRequest;
import deal.toolchain.NativeBuildResult;
import deal.toolchain.NativeToolchain;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

public final class Main {

    private Main() {}

    public static void main(String[] args) {
        try {
            int exitCode = run(args);
            System.exit(exitCode);
        } catch (Exception e) {
            System.err.println("deal: internal error: " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(2);
        }
    }

    public static int run(String[] args) throws IOException {
        if (args.length == 0) {
            printUsage();
            return 1;
        }

        String command = args[0];
        String[] remaining = Arrays.copyOfRange(args, 1, args.length);
        if (command.equals("compile")) {
            return compileCommand(remaining);
        }
        if (command.equals("run")) {
            return deal.run.RunCommand.execute(remaining);
        }
        System.err.println("deal: unknown command '" + command + "'");
        printUsage();
        return 1;
    }

    /**
     * The one compile verb: compiles one entry, and for {@code --backend llvm}
     * also links the product the linked step produces. Backend-specific flags
     * carry the backend's name ({@code --llvm-opt-level}, {@code --llvm-product},
     * {@code --llvm-host}) and are rejected unless that backend is selected.
     */
    /** Compile one entry with the shared compile flags; the run verb's source-target arm. */
    public static int compileOnly(String[] remaining) throws IOException {
        return compileCommand(remaining);
    }

    private static int compileCommand(String[] remaining) throws IOException {
        String entryPath = null;
        String outputOverride = null;
        String backendName = null;
        boolean verbose = false;
        boolean dumpIr = false;
        boolean sourceMap = false;
        Path diagnosticsJsonPath = null;
        // Backend-qualified options: named by their backend, rejected for any other.
        String llvmOptLevel = null;
        String llvmProduct = null;
        List<Path> llvmHostUnits = new ArrayList<>();

        int i = 0;
        while (i < remaining.length) {
            String arg = remaining[i];
            switch (arg) {
                case "--output", "-o" -> {
                    if (i + 1 >= remaining.length) {
                        System.err.println("deal: --output requires a directory argument");
                        return 1;
                    }
                    outputOverride = remaining[++i];
                }
                case "--backend" -> {
                    if (i + 1 >= remaining.length) {
                        System.err.println("deal: --backend requires a backend name (luajit|jvm|js|llvm)");
                        return 1;
                    }
                    backendName = remaining[++i];
                }
                case "--diagnostics-json" -> {
                    if (i + 1 >= remaining.length) {
                        System.err.println("deal: --diagnostics-json requires a path argument");
                        return 1;
                    }
                    diagnosticsJsonPath = Path.of(remaining[++i]);
                }
                case "--verbose", "-v" -> verbose = true;
                case "--dump-ir" -> dumpIr = true;
                case "--source-map" -> sourceMap = true;
                case "--llvm-opt-level" -> {
                    if (i + 1 >= remaining.length) {
                        System.err.println("deal: --llvm-opt-level requires 0 or 2");
                        return 1;
                    }
                    llvmOptLevel = remaining[++i];
                    if (!llvmOptLevel.equals("0") && !llvmOptLevel.equals("2")) {
                        System.err.println("deal: --llvm-opt-level accepts only 0 or 2; got '" + llvmOptLevel + "'");
                        return 1;
                    }
                }
                case "--llvm-product" -> {
                    if (i + 1 >= remaining.length) {
                        System.err.println("deal: --llvm-product requires a directory argument");
                        return 1;
                    }
                    llvmProduct = remaining[++i];
                }
                case "--llvm-host" -> {
                    if (i + 1 >= remaining.length) {
                        System.err.println("deal: --llvm-host requires a C source argument");
                        return 1;
                    }
                    llvmHostUnits.add(Path.of(remaining[++i]));
                }
                default -> {
                    if (arg.startsWith("-")) {
                        // Unqualified backend options are gone; say which spelling
                        // owns the name instead of a bare "unknown option".
                        String qualified = switch (arg) {
                            case "--opt-level" -> "--llvm-opt-level";
                            case "--product" -> "--llvm-product";
                            case "--host" -> "--llvm-host";
                            default -> null;
                        };
                        if (qualified != null) {
                            System.err.println("deal: unknown option '" + arg + "'; backend-specific options carry the backend name: " + qualified);
                        } else {
                            System.err.println("deal: unknown option '" + arg + "'");
                        }
                        return 1;
                    }
                    if (entryPath != null) {
                        System.err.println("deal: multiple entry files specified");
                        return 1;
                    }
                    entryPath = arg;
                }
            }
            i++;
        }

        if (entryPath == null) {
            System.err.println("deal: missing entry file");
            printUsage();
            return 1;
        }
        boolean llvmOptionPresent = llvmOptLevel != null || llvmProduct != null || !llvmHostUnits.isEmpty();
        if (llvmOptionPresent && !"llvm".equals(backendName)) {
            System.err.println("deal: --llvm-* options require --backend llvm");
            return 1;
        }

        // Exact-v1.6 location (D1): entry validation, ancestor-manifest
        // discovery, strict UTF-8 read/decode, strict parse, override
        // validation, root/externals conversion, effective backend and
        // output and the deployment identity.
        ProjectLocator.LocateResult located = ProjectLocator.locate(entryPath,
            new CliOverrides(backendName, outputOverride));

        if (located.e2010() != null) {
            CompilerDiagnostic e2010 = located.e2010();
            System.err.println(DiagnosticFormatter.format(e2010));
            return writeDiagnosticsJson(List.of(e2010), diagnosticsJsonPath);
        }
        if (located.cliDiagnostic() != null) {
            System.err.println(located.cliDiagnostic().message());
            return 1;
        }

        ProjectContext context = located.context();
        Backend backend = Backend.fromCliName(context.backend()).orElseThrow();
        Path entryFile = Path.of(entryPath).toAbsolutePath().normalize();
        Path outputDir = Path.of(context.outputPath().absoluteNormalizedPath());

        if (verbose) {
            System.out.println("Entry: " + entryFile);
            System.out.println("Backend: " + backend.cliName());
            System.out.println("Output: " + outputDir);
            System.out.println("Module roots: " + context.configuredModuleRoots().stream()
                .map(r -> r.configuredText() + " -> " + r.absoluteNormalizedPath())
                .toList());
            if (dumpIr) {
                System.out.println("IR dump: enabled");
            }
            System.out.println("Source maps: enabled");
        }

        CompilerInvocation invocation = CompilerProfileProvider.resolve(
            ReleaseConfiguration.CURRENT_RELEASE_STATE,
            ReleaseConfiguration.releaseCapabilityRegistry());
        CompilationOrchestrator orchestrator = new CompilationOrchestrator(
            context, entryFile, verbose, dumpIr,
            sourceMap, sourceMap, diagnosticsJsonPath, invocation);

        boolean success;
        try {
            success = orchestrator.compile();
        } catch (IOException e) {
            System.err.println("deal: cannot write output to '"
                + outputDir + "': " + e.getMessage());
            return 1;
        }
        if (!success) {
            return 1;
        }

        if (backend == Backend.LLVM) {
            return linkLlvmProduct(context, entryFile, outputDir, verbose,
                llvmProduct, llvmOptLevel == null ? 2 : Integer.parseInt(llvmOptLevel),
                llvmHostUnits, diagnosticsJsonPath, orchestrator);
        }
        return 0;
    }

    /** The link half of {@code compile --backend llvm}: the product native build made. */
    private static int linkLlvmProduct(ProjectContext context, Path entryFile, Path outputDir,
            boolean verbose, String llvmProduct, int optLevel, List<Path> llvmHostUnits,
            Path diagnosticsJsonPath, CompilationOrchestrator orchestrator) {
        Path productPath = llvmProductPath(context, entryFile, llvmProduct);
        if (verbose) {
            System.out.println("Native product: " + productPath);
        }
        NativeBuildRequest request = new NativeBuildRequest(outputDir, productPath,
            optLevel, llvmHostUnits, null);
        NativeBuildResult product;
        try {
            NativeBuildPlan plan = NativeToolchain.plan(request);
            if (verbose) {
                System.out.println("Clang: " + String.join(" ", plan.command()));
            }
            product = NativeToolchain.build(plan);
        } catch (NativeBuildException failure) {
            System.err.println(failure.diagnostic());
            if (diagnosticsJsonPath != null) {
                try {
                    DiagnosticStructuredOutput.write(diagnosticsJsonPath,
                            deal.diagnostics.DiagnosticOrder.canonical(orchestrator.diagnostics()),
                            List.of(failure.structuredDiagnostic()), orchestrator.outcome(), Path.of(context.manifestDirectory()));
                } catch (IOException e) {
                    System.err.println("deal: cannot write diagnostics JSON to '"
                        + diagnosticsJsonPath + "': " + e.getMessage());
                }
            }
            return 1;
        }
        if (verbose) {
            System.out.println("Product: " + product.productPath());
        }
        return 0;
    }

    /**
     * The product path of one {@code compile --backend llvm}: the
     * {@code --llvm-product} directory or the manifest-relative default
     * {@code <manifestDirectory>/build/native}.
     */
    private static Path llvmProductPath(ProjectContext context, Path entryFile,
            String llvmProduct) {
        Path productRoot = llvmProduct == null
            ? Path.of(context.manifestDirectory()).toAbsolutePath()
                .normalize().resolve("build/native")
            : Path.of(llvmProduct).toAbsolutePath().normalize();
        String name = entryFile.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String stem = dot <= 0 ? name : name.substring(0, dot);
        return productRoot.resolve("native").resolve(stem);
    }

    /**
     * Writes the structured diagnostics document for the manifest
     * configuration failure (D8, parent D11): a write failure is a
     * deterministic compiler I/O diagnostic on stderr with exit 1 — no
     * raw path exception escapes.
     */
    private static int writeDiagnosticsJson(List<CompilerDiagnostic> diagnostics,
                                            Path diagnosticsJsonPath) {
        if (diagnosticsJsonPath == null) {
            return 1;
        }
        try {
            DiagnosticStructuredOutput.write(diagnosticsJsonPath, diagnostics, List.of(), null);
        } catch (IOException e) {
            System.err.println("deal: cannot write diagnostics JSON to '"
                + diagnosticsJsonPath + "': " + e.getMessage());
        }
        return 1;
    }

    private static void printUsage() {
        System.err.println("Usage: deal compile <entry.deal> [--output <dir>] [--backend <luajit|jvm|js|llvm>] [--verbose] [--dump-ir] [--source-map] [--diagnostics-json <path>]");
        System.err.println("       deal run     <compiled-dir> [module.export] [-- <args>...] [--json] [--run-args <json-array>] [--js-host <file.js>]");
        System.err.println("       deal run     <entry.deal> [compile flags] [-- <args>...] [--json] [--run-args <json-array>] [--js-host <file.js>]");
        System.err.println();
        System.err.println("Options (both verbs):");
        System.err.println("  --output, -o <dir>   Output directory (default: build/luajit, build/jvm, build/js, or build/llvm per the effective backend)");
        System.err.println("  --backend <name>     Code-generation backend: luajit (default), jvm, js, or llvm");
        System.err.println("  --verbose, -v        Verbose output with per-module timing");
        System.err.println("  --dump-ir            Produce IR dump files at <outputDir>/<module-path>.ir.txt");
        System.err.println("  --source-map         Accepted (source comments and .deal.map.json sidecars are the default)");
        System.err.println("  --diagnostics-json <path>  Write the structured diagnostics document (version 3)");
        System.err.println();
        System.err.println("Backend-specific options carry the backend name and require that backend:");
        System.err.println("  --llvm-opt-level 0|2      LLVM optimization level (default: 2)");
        System.err.println("  --llvm-product <dir>      LLVM product root (default: build/native under the manifest directory)");
        System.err.println("  --llvm-host <file.c>      A host implementation unit (repeatable)");
        System.err.println();
        System.err.println("run only:");
        System.err.println("  --json                    Structured result instead of text");
        System.err.println("  --run-args <json-array>   Exact literal argument types, alternative to --");
        System.err.println("  --js-host <file.js>       Host module table for a compiled JS project (exports {hosts})");
        System.err.println("  --                        Trailing arguments for the target");
        System.err.println();
        System.err.println("compile --backend llvm also links the published set through the pinned clang");
        System.err.println("window (LLVM 14-16) into the product; without clang the command fails closed.");
    }
}
