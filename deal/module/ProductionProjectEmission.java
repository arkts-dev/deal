package deal.module;

import deal.ast.ImportDeclaration;
import deal.ast.StatementNode;
import deal.checker.BuiltinErrorDeclaration;
import deal.codegen.Backend;
import deal.codegen.SourceMapGenerator;
import deal.codegen.SourceMapPaths;
import deal.codegen.SourceMapRecorder;
import deal.codegen.SharedEmissionFailure;
import deal.codegen.js.JsEmissionInput;
import deal.codegen.js.JsModuleArtifact;
import deal.codegen.js.JsProjectEmission;
import deal.codegen.js.JsSemanticEmitter;
import deal.codegen.js.JsSourceFile;
import deal.codegen.js.RuntimeDeclarationProjection;
import deal.codegen.js.RuntimeDeclarationSurface;
import deal.codegen.jvm.JvmNames;
import deal.codegen.llvm.LlvmEmissionInput;
import deal.codegen.llvm.LlvmProjectEmission;
import deal.codegen.llvm.LlvmSemanticEmitter;
import deal.codegen.jvm.JvmSemanticEmitter;
import deal.codegen.lua.LuaSemanticEmitter;
import deal.diagnostics.CompilerDiagnostic;
import deal.diagnostics.DiagnosticCode;
import deal.diagnostics.DiagnosticRange;
import deal.distribution.DistributionHome;
import deal.identity.CanonicalModuleIdentity;
import deal.module.ModuleIdentityResolver;
import deal.publication.PublicationStager;
import deal.semantic.CheckedModuleInput;
import deal.semantic.CheckedModuleKind;
import deal.semantic.CheckedProjectInput;
import deal.semantic.CompilerInvocation;
import deal.semantic.HostDeclarationSurface;
import deal.semantic.SemanticLowerer;
import deal.semantic.SemanticRequirementManifest;
import deal.semantic.ir.DiagnosticOriginCarrier;
import deal.semantic.ir.ExecutableLoweredProject;
import deal.semantic.ir.ExternalModuleKind;
import deal.semantic.ir.FailureContractRegistry;
import deal.semantic.ir.LoweredModuleUnit;
import deal.semantic.ir.LoweringFailureDetail;
import deal.semantic.ir.ModuleId;
import deal.semantic.ir.ProjectInterfaceIndex;
import deal.semantic.ir.ResolvedImport;
import deal.semantic.ir.SemanticCapability;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public final class ProductionProjectEmission {

    /** The registered rule ID of every emitter-coverage failure. */
    public static final String SHARED_EMITTER_COVERAGE = "SHARED_EMITTER_COVERAGE";

    public static final String HOST_MODULE_IMPORT = "HOST_MODULE_IMPORT";
    /** The unchanged LuaJIT runtime deployment copy source name. */
    private static final String RUNTIME_LUA = "deal/runtime.lua";

    /** The unchanged JavaScript runtime deployment copy source name. */
    private static final String RUNTIME_JS = "deal/runtime.js";

    private ProductionProjectEmission() {
        // Static production entry only; no instances.
    }

    /** The two outcomes of one production arm run. */
    public enum Outcome {
        /** The one project artifact and the target's deployment copies staged. */
        EMITTED,
        /** Nothing staged; the carried E6005/E6000 is the compile failure. */
        FAILED
    }

    /**
     * The outcome of one production arm run: {@link Outcome#EMITTED} with
     * the one staged project artifact's relative path, the produced
     * project, and no diagnostic, or {@link Outcome#FAILED} with exactly
     * the first diagnostic, no produced project, and no staged artifact.
     *
     */
    public record Result(
            Outcome outcome,
            List<CompilerDiagnostic> diagnostics,
            ExecutableLoweredProject producedProject,
            String artifactRelativePath) {

        public Result {
            Objects.requireNonNull(outcome, "outcome must not be null");
            Objects.requireNonNull(diagnostics, "diagnostics must not be null");
            diagnostics = List.copyOf(diagnostics);
            if (outcome == Outcome.EMITTED
                    && (!diagnostics.isEmpty() || artifactRelativePath == null
                        || producedProject == null)) {
                throw new IllegalArgumentException(
                    "an emitted production run carries the one project artifact"
                        + " path, its produced project, and no diagnostic");
            }
            if (outcome == Outcome.FAILED
                    && (diagnostics.isEmpty() || artifactRelativePath != null
                        || producedProject != null)) {
                throw new IllegalArgumentException(
                    "a failed production run carries at least one diagnostic,"
                        + " no produced project, and no artifact path");
            }
        }

        /** Whether the run staged the one project artifact. */
        public boolean emitted() {
            return outcome == Outcome.EMITTED;
        }

        /** The first diagnostic, or {@code null} when the run emitted. */
        public CompilerDiagnostic firstDiagnostic() {
            return diagnostics.isEmpty() ? null : diagnostics.get(0);
        }
    }


    /**
     * The production arm over the compile's declared inputs when the caller
     * has no project context: the native arm's display projection keeps the
     * compiled file's own name (never an absolute path).
     */
    public static Result run(
            CompilerInvocation invocation,
            CheckedProjectInput checkedProject,
            ProjectInterfaceIndex interfaceIndex,
            List<SemanticRequirementManifest> requirementManifests,
            HostDeclarationSurface declarationSurface,
            Map<ModuleId, CanonicalModuleIdentity> declarationModuleIdentities,
            BuiltinErrorDeclaration builtinError,
            Set<String> callbackExports,
            Backend backend,
            boolean sourceMap,
            DistributionHome distributionHome,
            PublicationStager stager) throws IOException {
        return run(invocation, checkedProject, interfaceIndex,
            requirementManifests, declarationSurface,
            declarationModuleIdentities, builtinError, callbackExports, backend,
            sourceMap, null, distributionHome, stager);
    }

    /**
     * The production arm over the compile's declared inputs with the
     * resolved project root available to the one native arm's display
     * projection.
     *
     * <p>{@code projectRoot} is the resolved project root of the compile
     * (the manifest directory, {@code ProjectContext.projectRoot()}). The
     * native arm derives every source's display name from it
     * ({@code llvm-native-codegen-cfg-ssa} C8), so the same project renders
     * the same {@code DIFile} and origin spellings whatever output root it
     * publishes to. The other arms keep their {@link SourceMapPaths}
     * sidecar spelling. A {@code null} root (a direct seam caller that has
     * no project context) keeps the compiled file's own name, never a
     * layout-dependent absolute path.</p>
     */
    public static Result run(
            CompilerInvocation invocation,
            CheckedProjectInput checkedProject,
            ProjectInterfaceIndex interfaceIndex,
            List<SemanticRequirementManifest> requirementManifests,
            HostDeclarationSurface declarationSurface,
            Map<ModuleId, CanonicalModuleIdentity> declarationModuleIdentities,
            BuiltinErrorDeclaration builtinError,
            Set<String> callbackExports,
            Backend backend,
            boolean sourceMap,
            String projectRoot,
            DistributionHome distributionHome,
            PublicationStager stager) throws IOException {
        Objects.requireNonNull(invocation, "invocation must not be null");
        Objects.requireNonNull(checkedProject, "checkedProject must not be null");
        Objects.requireNonNull(interfaceIndex, "interfaceIndex must not be null");
        Objects.requireNonNull(requirementManifests,
            "requirementManifests must not be null");
        Objects.requireNonNull(declarationSurface,
            "declarationSurface must not be null");
        Objects.requireNonNull(declarationModuleIdentities,
            "declarationModuleIdentities must not be null");
        Objects.requireNonNull(builtinError, "builtinError must not be null");
        Objects.requireNonNull(callbackExports, "callbackExports must not be null");
        Objects.requireNonNull(backend, "backend must not be null");
        Objects.requireNonNull(distributionHome, "distributionHome must not be null");
        Objects.requireNonNull(stager, "stager must not be null");
        if (backend != Backend.LUAJIT && backend != Backend.JVM
                && backend != Backend.JS && backend != Backend.LLVM) {
            throw new IllegalArgumentException(
                "the production project emission targets LuaJIT, JVM, JS or"
                    + " LLVM only; got " + backend);
        }

        Optional<CompilerDiagnostic> hostImport =
            hostImportGuard(checkedProject, declarationSurface, invocation);
        if (hostImport.isPresent()) {
            return new Result(Outcome.FAILED, List.of(hostImport.get()), null, null);
        }


        // (3) The one project lowering over the compile's declared inputs.
        // A failure returns the lowering's first E6005 and stages nothing;
        // no retry and no fallback exist.
        long loweringStarted = System.nanoTime();
        SemanticLowerer.ProjectLoweringResult lowering;
        try {
            lowering = SemanticLowerer.lowerProject(
                invocation, checkedProject, interfaceIndex, requirementManifests,
                declarationSurface, declarationModuleIdentities,
                builtinError, callbackExports);
        } finally { CompilationTiming.record("lowering", loweringStarted); }
        if (lowering.hasErrors()) {
            return new Result(Outcome.FAILED, lowering.diagnostics(), null, null);
        }
        ExecutableLoweredProject project = lowering.project();

        if (backend == Backend.JS) {
            return emitJsProject(project, lowering, checkedProject,
                declarationSurface, declarationModuleIdentities, invocation,
                distributionHome, stager);
        }

        if (backend == Backend.LLVM) {
            return emitLlvmProject(project, lowering, checkedProject,
                declarationSurface, declarationModuleIdentities, invocation,
                projectRoot, distributionHome, stager);
        }

        // (4) The one emission per target — with the one source-map
        // recorder (the v1.4 default debugging artifacts; the accepted
        // {@code sourceMap} spelling selects nothing) — then the one
        // staged project artifact and its per-module source-map sidecars.
        // An emitter gap is E6005 SHARED_EMITTER_COVERAGE and stages
        // nothing.
        String jvmClassName = backend == Backend.JVM
            ? JvmNames.classNameFor(project.entryModule().path())
            : null;
        String artifactRelativePath = backend == Backend.JVM
            ? jvmClassName + ".java"
            : project.entryModule().path().replace('.', '/') + ".lua";
        SourceMapRecorder sourceMapRecorder =
            sourceMapRecorder(checkedProject, artifactRelativePath, stager);
        String artifactSource;
        if (backend == Backend.JVM) {
            JvmSemanticEmitter.EmissionResult emission;
            try {
                emission = JvmSemanticEmitter.emitProductionProject(project,
                    lowering.tables(), lowering.registries(), jvmClassName,
                    declarationSurface, sourceMapRecorder);
            } catch (IllegalStateException emitterGap) {
                return new Result(Outcome.FAILED,
                    List.of(sharedEmitterCoverage(project.entryModule().path(),
                        emitterGap, invocation)), null, null);
            }
            artifactSource = emission.source();
        } else {
            String source;
            try {
                source = LuaSemanticEmitter.emitProductionProject(project,
                    lowering.tables(), lowering.registries(),
                    declarationSurface,
                    sourceMapRecorder);
            } catch (IllegalStateException emitterGap) {
                return new Result(Outcome.FAILED,
                    List.of(sharedEmitterCoverage(project.entryModule().path(),
                        emitterGap, invocation)), null, null);
            }
            artifactSource = source;
        }
        stager.stage(artifactRelativePath,
            artifactSource.getBytes(StandardCharsets.UTF_8));
        stageSourceMapSidecars(project, sourceMapRecorder,
            artifactRelativePath, stager);

        // (5) The complete LuaJIT deployment copies, staged from the
        // resolved distribution surface after the one project artifact. A
        // missing runtime is missing required deployment content: E6000 with
        // nothing published. The JVM target stages no deployment copy.
        if (backend == Backend.LUAJIT) {
            Optional<CompilerDiagnostic> deployment =
                stageDeploymentCopies(RUNTIME_LUA, "lua", distributionHome,
                    stager);
            if (deployment.isPresent()) {
                return new Result(Outcome.FAILED, List.of(deployment.get()),
                    null, null);
            }
        }
        return new Result(Outcome.EMITTED, List.of(), project,
            artifactRelativePath);
    }

    /**
     * The JavaScript arm of the one production project emission (design
     * source {@code wiki:javascript-semantic-ir-production-migration},
     * "production_owner" and "artifact_layout"): the one
     * {@link JsSemanticEmitter#emitProductionProject} invocation over the
     * already-lowered project returns every implementation module's CommonJS
     * artifact and coordinate list, then this owner stages the complete set
     * in the existing exclusive-root transaction — one artifact per
     * implementation unit at its own {@code moduleId.path().replace('.',
     * '/') + ".js"} path, that module's own version-1 {@code .deal.map.json}
     * sidecar, and the JavaScript runtime deployment
     * copies.
     *
     * <p>{@code Result.artifactRelativePath} names the entry module's own
     * artifact; it does not enumerate the staged set. The renderer runs once
     * and is never re-invoked, re-lowered, or routed to an alternate emitter;
     * an invalid input shape or a fail-closed emitter rejection becomes one
     * E6005 {@link #SHARED_EMITTER_COVERAGE} carrying the offending
     * operation's range when the signal identified one, and nothing is
     * published.</p>
     *
     */
    private static Result emitJsProject(
            ExecutableLoweredProject project,
            SemanticLowerer.ProjectLoweringResult lowering,
            CheckedProjectInput checkedProject,
            HostDeclarationSurface declarationSurface,
            Map<ModuleId, CanonicalModuleIdentity> declarationModuleIdentities,
            CompilerInvocation invocation,
            DistributionHome distributionHome,
            PublicationStager stager) throws IOException {
        JsEmissionInput input;
        JsProjectEmission emission;
        try {
            input = jsEmissionInput(project, lowering, checkedProject,
                declarationSurface, declarationModuleIdentities, stager);
            emission = JsSemanticEmitter.emitProductionProject(input);
        } catch (IllegalStateException emitterGap) {
            // A SharedEmissionFailure carries the rejected op's own copied
            // origin; a genuinely originless signal keeps the canonical
            // synthetic projection.
            return new Result(Outcome.FAILED,
                List.of(sharedEmitterCoverage(project.entryModule().path(),
                    emitterGap, invocation)), null, null);
        } catch (IllegalArgumentException invalidInput) {
            // An invalid or incomplete structural input shape is the same
            // fail-closed classification: one E6005 with no artifact.
            return new Result(Outcome.FAILED,
                List.of(sharedEmitterCoverage(project.entryModule().path(),
                    new SharedEmissionFailure(invalidInput.getMessage(),
                        invalidInput, null), invocation)), null, null);
        }

        for (JsModuleArtifact artifact : emission.modules()) {
            stager.stage(artifact.artifactRelativePath(),
                artifact.source().getBytes(StandardCharsets.UTF_8));
            if (artifact.hasMappings()) {
                stager.stage(sidecarPathOf(artifact.moduleId()),
                    jsSourceMapSidecar(artifact,
                        input.sourceFiles().get(artifact.moduleId()), stager)
                        .getBytes(StandardCharsets.UTF_8));
            }
        }

        // The host specifiers the emitted modules require, recorded beside the
        // output so a runner resolves exactly what the compiler resolved
        // instead of guessing from the emitted text.
        stager.stage(JS_HOSTS_SIDECAR, jsHostsSidecar(project)
            .getBytes(StandardCharsets.UTF_8));

        // The JavaScript runtime is required deployment content; an unresolved
        // copy is E6000 with nothing published.
        Optional<CompilerDiagnostic> deployment =
            stageDeploymentCopies(RUNTIME_JS, "js", distributionHome, stager);
        if (deployment.isPresent()) {
            return new Result(Outcome.FAILED, List.of(deployment.get()), null,
                null);
        }
        return new Result(Outcome.EMITTED, List.of(), project,
            emission.entryArtifactRelativePath());
    }

    /** The sidecar name, beside the runtime under the output's {@code deal/} root. */
    public static final String JS_HOSTS_SIDECAR = "deal/hosts.json";

    /**
     * The host imports of the emitted modules, in the exact require strings the
     * modules carry: one row per (emitted module, require text, host module).
     * The loader of a compiled project resolves the host side from this list
     * instead of re-deriving each module's relative spelling. Rows are sorted,
     * so the bytes are deterministic.
     */
    private static String jsHostsSidecar(ExecutableLoweredProject project) {
        java.util.TreeSet<String> rows = new java.util.TreeSet<>();
        String entryModule = project.entryModule().path();
        for (LoweredModuleUnit unit : project.modules().values()) {
            String modulePath = unit.moduleId().path();
            for (deal.semantic.ir.SemanticOp op : unit.ops()) {
                if (op.payload()
                        instanceof deal.semantic.ir.KindPayload.ModuleImportPayload importPayload
                        && importPayload.kind()
                            == deal.semantic.ir.ModuleImportKind.HOST) {
                    // The emitted require spelling: a relative host specifier
                    // keeps its own text, any other is spelled relative to the
                    // importing module's artifact directory.
                    String requireText = hostRequireText(modulePath,
                        importPayload.rawSpecifier());
                    rows.add(modulePath + '\t' + requireText + '\t'
                        + importPayload.resolvedModule().path());
                }
            }
        }
        StringBuilder text = new StringBuilder();
        text.append("#entry\t").append(entryModule).append('\n');
        for (String row : rows) {
            text.append(row).append('\n');
        }
        return text.toString();
    }

    /** The emitted require text of one host import of {@code modulePath}. */
    private static String hostRequireText(String modulePath, String rawSpecifier) {
        if (rawSpecifier.startsWith("./") || rawSpecifier.startsWith("../")) {
            return rawSpecifier;
        }
        String moduleArtifact = modulePath == null ? "" : modulePath.replace('.', '/');
        int last = moduleArtifact.lastIndexOf('/');
        String dir = last < 0 ? "" : moduleArtifact.substring(0, last);
        int depth = dir.isEmpty() ? 0 : dir.split("/", -1).length;
        if (depth == 0) {
            return "./" + rawSpecifier.replace('.', '/');
        }
        return "../".repeat(depth) + rawSpecifier.replace('.', '/');
    }

    /**
     * The native arm of the one production project emission
     * ({@code llvm-native-backend-integration} D2/D6, {@code llvm-native-
     * codegen-cfg-ssa} {@code EmitNativeProject}): one
     * {@link LlvmSemanticEmitter} invocation over the already-lowered project
     * produces the one textual module, then this owner stages exactly that
     * artifact and the complete closed C11 runtime deployment set in the
     * existing exclusive-root transaction.
     *
     * <p>The published set is exactly {@code <entry module path>.ll} plus
     * every file of {@code NativeRuntime.FILES}: no per-module artifact, no
     * source-map sidecar (C8), no generated registry, driver or product. A
     * runtime file the distribution surface does not provide is the pinned
     * E6000 {@code Runtime library not found: <path>} with nothing published;
     * an emitter rejection is the one E6005 carrying the offending origin. No
     * external tool runs here (D3), and no build product is created, modified
     * or removed.</p>
     */
    private static Result emitLlvmProject(
            ExecutableLoweredProject project,
            SemanticLowerer.ProjectLoweringResult lowering,
            CheckedProjectInput checkedProject,
            HostDeclarationSurface declarationSurface,
            Map<ModuleId, CanonicalModuleIdentity> declarationModuleIdentities,
            CompilerInvocation invocation,
            String projectRoot,
            DistributionHome distributionHome,
            PublicationStager stager) throws IOException {
        LlvmEmissionInput input;
        LlvmProjectEmission emission;
        try {
            input = llvmEmissionInput(project, lowering, checkedProject,
                declarationSurface, declarationModuleIdentities, projectRoot);
            emission = LlvmSemanticEmitter.emitProductionProject(input);
        } catch (IllegalStateException emitterGap) {
            return new Result(Outcome.FAILED,
                List.of(sharedEmitterCoverage(project.entryModule().path(),
                    emitterGap, invocation)), null, null);
        } catch (IllegalArgumentException invalidInput) {
            return new Result(Outcome.FAILED,
                List.of(sharedEmitterCoverage(project.entryModule().path(),
                    new SharedEmissionFailure(invalidInput.getMessage(),
                        invalidInput, null), invocation)), null, null);
        }
        stager.stage(emission.artifactRelativePath(),
            emission.source().getBytes(StandardCharsets.UTF_8));
        // The generated declaration header of every imported host declaration
        // module (H1): one `<host module path>.h` inside the same transaction,
        // so the build seam resolves it through the published include path and
        // pairs it with the supplied host unit of the same stem.
        for (LlvmProjectEmission.GeneratedSource generated
                : emission.generatedSources()) {
            stager.stage(generated.relativePath(),
                generated.source().getBytes(StandardCharsets.UTF_8));
        }

        // The complete closed C11 runtime deployment set (D6), resolved
        // through the one distribution precedence. The set is staged in its
        // pinned order after the one project artifact.
        for (String relativeName : deal.toolchain.NativeRuntime.FILES) {
            if (stager.stageRuntimeCopy(relativeName, distributionHome).isEmpty()) {
                return new Result(Outcome.FAILED,
                    List.of(runtimeLibraryMissing(relativeName)), null, null);
            }
        }
        return new Result(Outcome.EMITTED, List.of(), project,
            emission.artifactRelativePath());
    }

    /**
     * The canonical rendering input of the native arm: the lowered project,
     * its companions and the project-relative display name of every compiled
     * source (the one file spelling the debug metadata and the emitted origin
     * records carry).
     */
    private static LlvmEmissionInput llvmEmissionInput(
            ExecutableLoweredProject project,
            SemanticLowerer.ProjectLoweringResult lowering,
            CheckedProjectInput checkedProject,
            HostDeclarationSurface declarationSurface,
            Map<ModuleId, CanonicalModuleIdentity> declarationModuleIdentities,
            String projectRoot) {
        java.util.Map<String, String> displayNames = new LinkedHashMap<>();
        for (CheckedModuleInput module : checkedProject.modules()) {
            displayNames.put(module.sourceId(),
                llvmSourceDisplay(projectRoot, module.sourceId()));
        }
        return new LlvmEmissionInput(project, lowering.tables(),
            lowering.registries(), displayNames, declarationSurface);
    }

    /**
     * The project-relative display name the native arm's debug metadata and
     * origin records carry ({@code llvm-native-codegen-cfg-ssa} C8: a
     * project-relative spelling, never an absolute path, and independent of
     * the publication root so the same project always renders the same
     * module).
     *
     * <p>The name is the compiled source relativized against the resolved
     * project root — never against the live output root, which is why the
     * documented {@code --output <artifactsDir>} form keeps the identical
     * {@code DIFile}, origin atoms and IR bytes. A source outside the
     * project root, and a caller with no project context, keep the compiled
     * file's own name: both spellings stay local and deterministic. The
     * output-root projection {@link SourceMapPaths#sourceDisplay} stays the
     * JavaScript arm's sidecar spelling.</p>
     */
    private static String llvmSourceDisplay(String projectRoot,
                                            String sourceId) {
        Path source = Path.of(sourceId).toAbsolutePath().normalize();
        if (projectRoot != null) {
            try {
                Path relative = Path.of(projectRoot).toAbsolutePath()
                    .normalize().relativize(source);
                if (!relative.startsWith("..") && !relative.isAbsolute()) {
                    return relative.toString().replace('\\', '/');
                }
            } catch (IllegalArgumentException notRelativizable) {
                // Different path roots: keep the local file spelling below.
            }
        }
        return source.getFileName().toString();
    }

    /**
     * The canonical rendering input of the JavaScript production arm over the
     * one lowered project: the project's own admitted companions (body
     * tables, class-factory registries, registration seeds and namespace
     * registrations), the one structural declaration projection built from
     * the shared declaration facts and class seeds, and one authoritative
     * source identity per implementation unit. The renderer receives no AST,
     * checker object, or default-expression AST: the declaration surface is
     * the structural projection, and the source identities are the checked
     * source facts projected through {@link SourceMapPaths} against the live
     * output root.
     *
     */
    private static JsEmissionInput jsEmissionInput(
            ExecutableLoweredProject project,
            SemanticLowerer.ProjectLoweringResult lowering,
            CheckedProjectInput checkedProject,
            HostDeclarationSurface declarationSurface,
            Map<ModuleId, CanonicalModuleIdentity> declarationModuleIdentities,
            PublicationStager stager) {
        Path root = stager.publicationRoot();
        Map<ModuleId, JsSourceFile> sourceFiles = new LinkedHashMap<>();
        for (CheckedModuleInput module : checkedProject.modules()) {
            if (module.kind() != CheckedModuleKind.IMPLEMENTATION) {
                continue;
            }
            sourceFiles.put(module.moduleId(), new JsSourceFile(
                module.sourceId(),
                SourceMapPaths.sourceDisplay(module.sourceId(), root)));
        }
        RuntimeDeclarationSurface declarations =
            RuntimeDeclarationProjection.project(declarationSurface,
                declarationModuleIdentities, lowering.seeds());
        return new JsEmissionInput(project, lowering.tables(),
            lowering.registries(), lowering.seeds(), lowering.namespaces(),
            declarations, sourceFiles, true);
    }

    /** The version-1 sidecar path of one implementation artifact. */
    private static String sidecarPathOf(ModuleId module) {
        return module.path().replace('.', '/') + ".deal.map.json";
    }

    /**
     * The one version-1 sidecar of one implementation artifact: the module's
     * own recorded coordinate list serialized with the existing
     * {@link SourceMapGenerator}, its {@code source} string exactly the
     * renderer's owner-supplied display name (so the emitted comment and the
     * sidecar never disagree) and its {@code generated} string the
     * {@link SourceMapPaths} live-root projection of the module's own
     * artifact — never a private-stage path.
     *
     */
    private static String jsSourceMapSidecar(JsModuleArtifact artifact,
            JsSourceFile sourceFile, PublicationStager stager) {
        SourceMapGenerator generator = new SourceMapGenerator();
        for (SourceMapGenerator.Mapping mapping : artifact.mappings()) {
            generator.emitStatement(mapping.generatedLine(),
                mapping.generatedColumn(), mapping.sourceLine(),
                mapping.sourceColumn());
        }
        Path root = stager.publicationRoot();
        String generatedDisplay = SourceMapPaths.generatedDisplay(root,
            root.resolve(artifact.artifactRelativePath()));
        return generator.toJson(sourceFile.displayName(), generatedDisplay);
    }

    /**
     * Stages the complete deployment copies of one deployed-runtime target in
     * the existing transaction, resolved through {@link DistributionHome}'s
     * classpath, distribution-home and checkout-fallback tiers. Missing
     * runtime content yields E6000 without publishing.
     *
     */
    private static Optional<CompilerDiagnostic> stageDeploymentCopies(
            String runtimeFileName, String extension,
            DistributionHome distributionHome, PublicationStager stager)
            throws IOException {
        Optional<DistributionHome.ResolvedSource> runtime =
            stager.stageRuntimeCopy(runtimeFileName, distributionHome);
        if (runtime.isEmpty()) {
            return Optional.of(runtimeLibraryMissing(runtimeFileName));
        }
        if (extension.equals("lua")
                && stager.stageRuntimeCopy("deal/json.lua", distributionHome).isEmpty()) {
            return Optional.of(runtimeLibraryMissing("deal/json.lua"));
        }
        return Optional.empty();
    }

    /**
     * The one source-map recorder of a production run: one
     * {@link SourceMapGenerator} per constituent module with the shared
     * project-relative display source name ({@link SourceMapPaths}, the same
     * normalization the JavaScript orchestrator arm consumes), so the emitted
     * source comments and the staged sidecars carry one file spelling and a
     * single mapping authority owns the emission. The v1.4 default debugging
     * artifacts always install it; the accepted {@code sourceMap} request
     * spelling does not select a recorder-less emission.
     */
    private static SourceMapRecorder sourceMapRecorder(
            CheckedProjectInput checkedProject, String artifactRelativePath,
            PublicationStager stager) {
        Path root = stager.publicationRoot();
        Path generated = root.resolve(artifactRelativePath);
        Map<ModuleId, String> displaySourceNames = new LinkedHashMap<>();
        for (CheckedModuleInput module : checkedProject.modules()) {
            displaySourceNames.put(module.moduleId(),
                SourceMapPaths.sourceDisplay(module.sourceId(), root));
        }
        return new SourceMapRecorder(displaySourceNames);
    }

    /**
     * Stages the project's source-map sidecars into the same publication
     * transaction as the artifact: one {@code <module>.deal.map.json} per
     * constituent module — its own source file as {@code source}, the one
     * shared artifact as {@code generated} — carrying the mappings recorded
     * for that module's ops. A module that recorded no mappable op still
     * receives its sidecar with an empty mappings array, so every
     * constituent source file keeps exactly one sidecar. The stager publishes
     * the whole set atomically, so a failure anywhere before the swap leaves
     * the prior artifacts and maps untouched.
     */
    private static void stageSourceMapSidecars(ExecutableLoweredProject project,
            SourceMapRecorder recorder, String artifactRelativePath,
            PublicationStager stager) throws IOException {
        Path root = stager.publicationRoot();
        String generatedDisplay = SourceMapPaths.generatedDisplay(root,
            root.resolve(artifactRelativePath));
        for (ModuleId module : project.modules().keySet()) {
            SourceMapGenerator generator = recorder.generatorFor(module);
            if (generator == null) {
                generator = new SourceMapGenerator();
            }
            String json = generator.toJson(
                recorder.displayName(module, module.path()), generatedDisplay);
            stager.stage(module.path().replace('.', '/') + ".deal.map.json",
                json.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static Optional<CompilerDiagnostic> hostImportGuard(
            CheckedProjectInput checkedProject,
            HostDeclarationSurface declarationSurface,
            CompilerInvocation invocation) {
        for (CheckedModuleInput module : checkedProject.modules()) {
            for (ResolvedImport importFact : module.imports()) {
                if (importFact.kind() != ExternalModuleKind.HOST) {
                    continue;
                }
                if (!declarationSurface.modules()
                        .containsKey(importFact.resolvedModuleId())) {
                    // An uncovered declaration import: the lowering's
                    // declaration-fact agreement reports it; this guard
                    // never defaults a missing fact.
                    continue;
                }

            }
        }
        return Optional.empty();
    }
    /**
     * The importing declaration's own statement range: the module's recorded
     * import declaration whose alias and raw specifier are the resolved
     * import's, never a guessed coordinate or another import's span. A
     * producer defect that records no such declaration keeps the canonical
     * anchorless synthetic shape instead of inventing a coordinate.
     *
     */
    private static DiagnosticRange importStatementRange(
            CheckedModuleInput module, ResolvedImport importFact) {
        for (StatementNode statement : module.ast().statements()) {
            if (statement instanceof ImportDeclaration declaration
                    && declaration.alias().equals(importFact.alias())
                    && declaration.modulePath()
                        .equals(importFact.modulePath())) {
                return declaration.span().range();
            }
        }
        return DiagnosticRange.synthetic(module.sourceId());
    }

    private static CompilerDiagnostic hostModuleImportFailure(ModuleId emitting,
            String rawSpecifier, String resolvedModulePath,
            CompilerInvocation invocation) {
        return FailureContractRegistry.e6005(new LoweringFailureDetail(
            emitting.path(), SemanticCapability.MODULES, SHARED_EMITTER_COVERAGE,
            invocation.semanticProfile(), LoweredModuleUnit.FORMAT_VERSION,
            "ProductionProjectEmission " + SHARED_EMITTER_COVERAGE + " "
                + HOST_MODULE_IMPORT + " (emitting module '" + emitting.path()
                + "', import '" + rawSpecifier + "' resolved to '"
                + resolvedModulePath + "')"));
    }

    private static CompilerDiagnostic sharedEmitterCoverage(
            String entryModulePath, IllegalStateException gap,
            CompilerInvocation invocation) {
        // The production arm owns classification and projection, not source
        // selection: a source-bearing emitter rejection signal carries the
        // range of its explicit rejected op (or detached body), and an
        // ordinary genuinely originless signal keeps the canonical empty-file
        // synthetic range.
        DiagnosticRange carried = gap instanceof DiagnosticOriginCarrier carrier
            ? carrier.diagnosticRange() : null;

        return FailureContractRegistry.e6005(new LoweringFailureDetail(
            entryModulePath, SemanticCapability.MODULES, SHARED_EMITTER_COVERAGE,
            invocation.semanticProfile(), LoweredModuleUnit.FORMAT_VERSION,
            "ProductionProjectEmission " + SHARED_EMITTER_COVERAGE + " ("
                + gap.getMessage() + ")"), carried);
    }



    /**
     * The pinned missing-runtime E6000 of the deployment copies of one
     * deployed-runtime target (unchanged text and shape: an anchorless
     * synthetic error with the runtime path note).
     */
    private static CompilerDiagnostic runtimeLibraryMissing(
            String runtimeFileName) {
        return CompilerDiagnostic.syntheticError(DiagnosticCode.E6000,
            "Runtime library not found: " + runtimeFileName, "",
            "missing anchor: runtime library path '" + runtimeFileName + "'");
    }
}
