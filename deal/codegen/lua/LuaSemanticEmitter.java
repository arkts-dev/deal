package deal.codegen.lua;

import deal.codegen.EmitterSessionBase;
import deal.codegen.SourceMapRecorder;
import deal.codegen.SharedEmissionFailure;
import deal.diagnostics.DiagnosticRange;
import deal.semantic.ClassRegistrationSeeds;
import deal.semantic.DescriptorService;
import deal.semantic.HostDeclarationSurface;
import deal.semantic.StdlibFunctionCatalog;
import deal.semantic.ir.AdaptSourceRef;
import deal.semantic.ir.AsyncLinkKind;
import deal.semantic.ir.AsyncTokenId;
import deal.semantic.ir.BindingCellKind;
import deal.semantic.ir.BindingGeneration;
import deal.semantic.ir.BindingId;
import deal.semantic.ir.BlockId;
import deal.semantic.ir.BoundaryKind;
import deal.semantic.ir.ChainOperandCompletion;
import deal.semantic.ir.ClassFactoryRegistry;
import deal.semantic.ir.ClassId;
import deal.semantic.ir.ClassLayout;
import deal.semantic.ir.ConstructionProvider;
import deal.semantic.ir.ExecutableLoweredProject;
import deal.semantic.ir.FailureArm;
import deal.semantic.ir.FailureArmId;
import deal.semantic.ir.FailureContractRegistry;
import deal.semantic.ir.ExternalAsyncLink;
import deal.semantic.ir.FailurePolicyId;
import deal.semantic.ir.FunctionAllocationIdentity;
import deal.semantic.ir.FunctionExecutionBinding;
import deal.semantic.ir.FunctionId;
import deal.semantic.ir.IterationMode;
import deal.semantic.ir.KindPayload;
import deal.semantic.ir.LoweredFunction;
import deal.semantic.ir.LoweredModuleUnit;
import deal.semantic.ir.ModuleId;
import deal.semantic.ir.ModuleImportKind;
import deal.semantic.ir.OpId;
import deal.semantic.ir.ParameterBoundaryMode;
import deal.semantic.ir.RuntimeDescriptor;
import deal.semantic.ir.ScalarValue;
import deal.semantic.ir.SemanticOp;
import deal.semantic.ir.SemanticOpKind;
import deal.semantic.ir.SourceSpan;
import deal.semantic.ir.StructuredBodyTable;
import deal.semantic.ir.ValueId;
import deal.types.Type;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static deal.codegen.SemanticEmitterShared.descriptorText;
import static deal.codegen.SemanticEmitterShared.staticKind;

public final class LuaSemanticEmitter {

    /**
     * The chunk's hoisted shared scratch temps (goto can never jump into a
     * local's scope, so every check/return temp is a top-level
     * assignment). The chunk declares them for the module-init walk, and
     * every emitted body function re-declares the same names as its own
     * locals so a body never captures them as upvalues: LuaJIT binds a
     * closure with more than 60 upvalues, and the large bodies of the
     * corpus would otherwise cross that limit through the chunk's helper
     * functions, factories, and temps alone.
     */
    private static final String HOISTED_TEMPS =
        "__chk, __rvT, __rvcT, __okT, __resT, __terrT, "
            + "__cerrT, __wrappedT, __itT, __itnT, __elemT, __okB, __chkB, "
            + "__okD, __chkD, "
            + "__instT, __fT, __eT, __jokT, __jresT, __jarmT, __jcparT, __jfactT, "
            + "__hbT, "
            + "__dynC, __dynK, __dynM, __dynN, __dynS, __dynSK, __dynA, "
            + "__dynE, __tA, __okH, __errH, __oA";

    /**
     * The chunk's one factory store: every function factory
     * ({@code __factories.F<id>}), detached class-default function
     * ({@code __factories.D<opId>}), and adapter thunk re-executor
     * ({@code __factories.T<opId>}) is a field of this single chunk-level
     * local table. LuaJIT bounds one function at 200 locals, so the
     * factories MUST NOT be pre-declared as one chunk local per factory:
     * a growing program would cross the limit (the skill example already
     * does). The table is declared before every assignment and every
     * reference, so a body emitted before a factory's assignment still
     * resolves the field at call time — never a nil global — and each
     * body captures the one table instead of one upvalue per factory.
     * The host prelude's chunk-bound host-crossing helpers
     * ({@code __factories.__hostDeclKind/__hostParamAdmit})
     * are fields of the same store: a helper assigned to a global name is
     * clobbered when a second chunk of the same process loads, while a
     * field of the owning chunk's store keeps a retained export on its own
     * chunk's helpers and sentinels without spending a main-chunk local.
     */
    private static final String FACTORY_TABLE = "__factories";

    /**
     * The number of state slots one emitted save/restore statement
     * carries. LuaJIT rejects a single multi-assignment with more than 200
     * variable names and an over-long expression, so a body with hundreds
     * of state slots is written in bounded statements.
     */
    private static final int STATE_CHUNK = 40;

    private LuaSemanticEmitter() {
    }

    /** Emits the complete LuaJIT module artifact for the validated unit. */
    public static String emitModule(LoweredModuleUnit unit, StructuredBodyTable table) {
        Objects.requireNonNull(unit, "unit must not be null");
        Objects.requireNonNull(table, "table must not be null");
        return new Session(unit, table, true, true).emit();
    }

    /**
     * Emits the combined trace artifact of a validated executable
     * project (the cross-module CLASSES surface): one chunk carries the
     * prelude once, every module's function factories, adapter thunks,
     * and detached class-default functions, then each module's init walk
     * in dependency order (each under its own {@code __module} tag). A
     * caller's {@code CLASS_NEW(SHARED_FACTORY)} arm resolves the
     * owner's factory op and default blocks through the closure, so the
     * owner-side events carry the owner's module path and the factory's
     * cross-unit parent. Single-unit sessions are the singleton closure
     * of the same machinery.
     *
     */
    public static String emitProject(ExecutableLoweredProject project,
                                     Map<ModuleId, StructuredBodyTable> tables,
                                     Map<ModuleId, ClassFactoryRegistry> registries) {
        Objects.requireNonNull(project, "project must not be null");
        Objects.requireNonNull(tables, "tables must not be null");
        Objects.requireNonNull(registries, "registries must not be null");
        return new Session(project, tables, registries, true, null).emit();
    }

    public static String emitProject(ExecutableLoweredProject project,
                                     Map<ModuleId, StructuredBodyTable> tables,
                                     Map<ModuleId, ClassFactoryRegistry> registries,
                                     HostDeclarationSurface declarationSurface) {
        Objects.requireNonNull(project, "project must not be null");
        Objects.requireNonNull(tables, "tables must not be null");
        Objects.requireNonNull(registries, "registries must not be null");
        Objects.requireNonNull(declarationSurface,
            "declarationSurface must not be null");
        return new Session(project, tables, registries, true,
            declarationSurface).emit();
    }

    public static String emitProductionProject(ExecutableLoweredProject project,
                                               Map<ModuleId, StructuredBodyTable> tables,
                                               Map<ModuleId, ClassFactoryRegistry> registries,
                                               HostDeclarationSurface declarationSurface) {
        return emitProductionProject(project, tables, registries,
            declarationSurface, null);
    }
    /**
     * The source-mapping production entry (the v1.4 default debugging
     * artifacts): identical emission to the overload above with one
     * {@link SourceMapRecorder} installed, so every mapped op entry emits its
     * source comment before the generated statement group and records the
     * generated position in its owning module's mapper. The caller serializes
     * the recorders into the project's {@code .deal.map.json} sidecars and
     * stages them atomically with the artifact. The production path always
     * installs the recorder — the accepted {@code --source-map} request
     * spelling selects nothing — while a direct {@code null}-recorder call
     * stays the recorder-less emission (byte-identical to the overload
     * above), never a product route.
     */
    public static String emitProductionProject(ExecutableLoweredProject project,
                                               Map<ModuleId, StructuredBodyTable> tables,
                                               Map<ModuleId, ClassFactoryRegistry> registries,
                                               HostDeclarationSurface declarationSurface,
                                               SourceMapRecorder sourceMapRecorder) {
        Objects.requireNonNull(project, "project must not be null");
        Objects.requireNonNull(tables, "tables must not be null");
        Objects.requireNonNull(registries, "registries must not be null");
        Objects.requireNonNull(declarationSurface,
            "declarationSurface must not be null");
        return new Session(project, tables, registries, false,
            declarationSurface, sourceMapRecorder).emit();
    }

    public static String emitProductionModule(LoweredModuleUnit unit,
                                              StructuredBodyTable table,
                                              boolean entryModule) {
        Objects.requireNonNull(unit, "unit must not be null");
        Objects.requireNonNull(table, "table must not be null");
        return new Session(unit, table, false, entryModule).emit();
    }

    // =========================================================================
    // Session
    // =========================================================================

    private static final class Session extends EmitterSessionBase {
        /** Production mode: no trace protocol, DEAL_ERROR_CODE terminal. */
        final boolean trace;
        /**
         * Whether the session carries a whole validated closure (the
         * project entries) or one module (the per-unit entries). The
         * read's emit-time ownership guard applies to a project session
         * only: a COMPILED read whose owner module is not among the
         * session's units is a producer defect there (the one lowering
         * resolves every COMPILED import to a closure module), while a
         * per-unit session resolves the owner's published surface of the
         * same program at execution and never fails closed for a foreign
         * owner.
         */
        final boolean projectSession;
        /**
         * The compile's host declaration surface (the declared-map source
         * of the {@code MODULE_IMPORT(HOST)} load): non-null in the
         * production project session, null in the trace/unit sessions.
         */
        final HostDeclarationSurface hostSurface;

        final Map<ClassId, ModuleId> hostClassModules = new LinkedHashMap<>();

        /**
         * The compile's class registration seeds (the declaration classes'
         * {@link ClassLayout}s and the compiler-owned builtin
         * {@code Error}), or {@code null} outside a project session. The
         * host-carrier metadata reads the declared layout here (the class layouts of the units carry only
         * the project's own DEAL declarations).
         */
        final ClassRegistrationSeeds classSeeds;
        /**
         * The declaration modules whose load this session's walk already
         * emitted into the chunk-global {@code __exportSurfaces} registry
         * (the {@code load_host} loads, in emission
         * order). The provider-binding predicate admits a declaration
         * provider exactly when its load was emitted before the binding
         * position: the binding captures the registry entry by value, so
         * a load emitted later creates a second surface object the
         * captured binding never observes.
         */
        final java.util.Set<ModuleId> emittedDeclarationLoads =
            new java.util.LinkedHashSet<>();

        /** The selected entry module runs the ENTRY_INVOKE delegation. */
        final boolean entryModule;
        /** The function id of the factory currently being emitted (the
         *  per-function return-trampoline label suffix): every RETURN of
         *  the body jumps to the function's trampoline label — the last
         *  statement of the closure body — because a raw Lua return
         *  followed by a structure's closing label (a return inside a
         *  branch/loop/for-each block) or by the trampoline label itself
         *  (a top-level return before the tail) is invalid Lua. */
        FunctionId currentFunctionId = null;
        /** Structure ancestors are computed statically from the block tree
         *  per transfer (never a runtime-sensitive stack). */

        Session(LoweredModuleUnit unit, StructuredBodyTable table, boolean trace,
                boolean entryModule) {
            super(unit, table);
            this.trace = trace;
            this.projectSession = false;
            this.hostSurface = null;
            this.classSeeds = null;

            this.entryModule = entryModule;
            registerUnit(unit, table, new ClassFactoryRegistry(Map.of()));
            if (!entryModule) {
                // Non-entry modules skip ENTRY_INVOKE and its delegated CALL.
                markSkippedEntryOps(unit);
            }
        }

        /**
         * The project-mode session (the cross-module factory surface):
         * every module's unit, table, and class-factory registry in one
         * combined artifact — the CLASS_NEW(SHARED_FACTORY) arm resolves
         * the owner's factory op and default blocks through the closure.
         */
        Session(ExecutableLoweredProject project, Map<ModuleId, StructuredBodyTable> tables,
                Map<ModuleId, ClassFactoryRegistry> registries, boolean trace) {
            this(project, tables, registries, trace, null);
        }

        Session(ExecutableLoweredProject project, Map<ModuleId, StructuredBodyTable> tables,
                Map<ModuleId, ClassFactoryRegistry> registries, boolean trace,
                HostDeclarationSurface hostSurface) {
            this(project, tables, registries, trace, hostSurface, null);
        }


        Session(ExecutableLoweredProject project, Map<ModuleId, StructuredBodyTable> tables,
                Map<ModuleId, ClassFactoryRegistry> registries, boolean trace,
                HostDeclarationSurface hostSurface,
                SourceMapRecorder sourceMapRecorder) {
            super(project.modules().get(project.entryModule()),
                tables.get(project.entryModule()));

            if (unit == null || table == null) {
                throw new IllegalArgumentException(
                    "the entry module is not in the executable closure");
            }
            this.hostSurface = hostSurface;
            this.classSeeds = project.classSeeds();
            for (var registration : classSeeds.registrations().values()) {
                if (registration.owner() == ConstructionProvider.HOST_DECLARATION) {
                    ClassLayout layout = registration.layout();
                    jsonPlanLayouts.put(layout.classId(), layout);
                }
            }

            this.projectSession = true;
            this.trace = trace;
            this.entryModule = true;
            this.sourceMapRecorder = sourceMapRecorder;
            registerDeclarationClasses();
            for (Map.Entry<ModuleId, LoweredModuleUnit> entry
                    : project.modules().entrySet()) {
                registerUnit(entry.getValue(), tables.get(entry.getKey()),
                    registries.getOrDefault(entry.getKey(),
                        new ClassFactoryRegistry(Map.of())));
                if (!entry.getKey().equals(project.entryModule())) {
                    // A non-entry module never runs its ENTRY_INVOKE
                    // delegation: skip the entry op and its delegated
                    // CALL in the combined walk.
                    markSkippedEntryOps(entry.getValue());
                }
            }
        }

        private void registerDeclarationClasses() {
            if (hostSurface == null) {
                return;
            }
            for (ModuleId declarationModule : hostSurface.moduleIds()) {
                HostDeclarationSurface.DeclarationFacts facts =
                    hostSurface.require(declarationModule);
                for (Map.Entry<String, Type> export : facts.exports().entrySet()) {
                    if (!(export.getValue() instanceof Type.Class)) {
                        continue;
                    }
                    RuntimeDescriptor descriptor =
                        DescriptorService.describe(export.getValue());
                    if (descriptor instanceof RuntimeDescriptor.Class classDescriptor) {

                            hostClassModules.put(classDescriptor.classId(),
                                declarationModule);

                    }
                }
            }
        }

        /** Whether one class identity is a declared host class of the compile. */
        private boolean isHostClass(ClassId classId) {
            return hostClassModules.containsKey(classId);
        }


        /**
         * The host-carrier declaration metadata (ISSUE-0849): exactly three
         * fields of the chunk's one factory store, emitted once per
         * host-binding chunk before the crossing helpers and every crossing
         * site:
         *
         * <ul>
         *   <li>{@code __hostClassFields} — canonical class identity to its
         *       {@code {field = canonical field descriptor}} map in
         *       declaration order, for every HOST-kind declared class (the
         *       declaration surface's {@code DeclaredClass.fields}) and for
         *       every declared host and DEAL
         *       class of the compile (the class layouts);</li>
         *   <li>{@code __hostClassKinds} — the same identities to
         *       {@code "host"}, {@code "deal"}, or {@code "extc"};</li>
         *   <li>{@code __hostFnShapes} — the canonical function signature to
         *       {@code {ret = canonical return descriptor, cells = {{internal
         *       descriptor dialect, static kind, canonical descriptor}, ...}}},
         *       the one-based declared parameter-entry cells in exactly the
         *       {@link #hostParamCellsOf} literal shape the host-facing
         *       function adapter runs.</li>
         * </ul>
         *
         * <p>The builtin {@code Error} identity is never a key, and every
         * identity, field descriptor, signature, return descriptor, and cell
         * text is the compiler's one canonical spelling. The assignments are
         * expression statements over the already-declared factory store: no
         * main-chunk local and no per-factory local is added (LuaJIT bounds
         * one function at 200 locals). The emission order is deterministic —
         * the declaration classes in declaration-module and declaration
         * order, then the project's own classes in class-layout registration
         * order, and the shapes in first-encounter order — so a repeated
         * production emission of one project is byte-identical.</p>
         */
        private void emitJsonClassOrder() {
            out.append("__factories.__jsonClassOrder = {\n");
            for (HostCarrierClass carrier : hostCarrierClasses()) {
                out.append("  [").append(luaString(carrier.classId().text())).append("] = {");
                for (String name : carrier.fields().keySet()) out.append(luaString(name)).append(",");
                out.append("},\n");
            }
            out.append("  [\"Error\"] = {\"name\", \"message\"}\n}\n");
            out.append("for identity, fields in pairs(__factories.__jsonClassOrder) do "
                + "__dealCarrierKeys.classOrders[identity] = fields end\n");
        }

        private void emitHostCarrierMetadata() {
            List<HostCarrierClass> classes = hostCarrierClasses();
            StringBuilder classFields = new StringBuilder("{");
            StringBuilder classKinds = new StringBuilder("{");
            for (int i = 0; i < classes.size(); i++) {
                HostCarrierClass carrierClass = classes.get(i);
                if (i > 0) {
                    classFields.append(", ");
                    classKinds.append(", ");
                }
                String identity = luaString(carrierClass.classId().text());
                classFields.append("[").append(identity).append("] = {");
                boolean firstField = true;
                for (Map.Entry<String, String> field
                        : carrierClass.fields().entrySet()) {
                    if (!firstField) {
                        classFields.append(", ");
                    }
                    firstField = false;
                    classFields.append("[").append(luaString(field.getKey()))
                        .append("] = ").append(luaString(field.getValue()));
                }
                classFields.append("}");
                classKinds.append("[").append(identity).append("] = ")
                    .append(luaString(carrierClass.kind()));
            }
            classFields.append("}");
            classKinds.append("}");
            out.append("__factories.__hostClassFields = ")
                .append(classFields).append("\n");
            out.append("__factories.__hostClassKinds = ")
                .append(classKinds).append("\n");
            out.append("__rt.__hostClassPlans = __rt.__hostClassPlans or {}\n");
            for (HostCarrierClass carrier : classes) {
                out.append("__rt.__hostClassPlans[").append(luaString(carrier.classId().text())).append("] = {\n");
                for (Map.Entry<String, String> field : carrier.fields().entrySet()) {
                    out.append("{name=").append(luaString(field.getKey())).append(", descriptor=")
                        .append(luaString(field.getValue())).append(", optional=")
                        .append(carrier.required().contains(field.getKey()) ? "false" : "true").append("},\n");
                }
                out.append("}\n");
            }
            out.append("__factories.__hostFnShapes = ")
                .append(hostFnShapesLiteral()).append("\n");
        }

        /**
         * One class of the emitted host-carrier metadata: its canonical
         * identity, its declaration kind, and its declaration-ordered
         * field-to-canonical-descriptor entries.
         */
        private record HostCarrierClass(
            ClassId classId, String kind, Map<String, String> fields, java.util.Set<String> required) {
        }


        private List<HostCarrierClass> hostCarrierClasses() {
            List<HostCarrierClass> classes = new ArrayList<>();
            java.util.Set<ClassId> emitted = new java.util.LinkedHashSet<>();
            if (hostSurface != null) {
                List<ClassId> declaredIds = declaredClassIds();
                int declaredIndex = 0;
                for (ModuleId declarationModule : hostSurface.moduleIds()) {
                    HostDeclarationSurface.DeclarationFacts facts =
                        hostSurface.require(declarationModule);
                    if (facts.classes().isEmpty()) {
                        continue;
                    }
                    for (HostDeclarationSurface.DeclaredClass declaredClass
                            : facts.classes().values()) {
                        ClassId classId = declaredClassId(declaredIds,
                            declaredIndex++, declarationModule,
                            declaredClass.name());
                        if (ClassId.ERROR.equals(classId)
                                || !emitted.add(classId)) {
                            continue;
                        }
                        Map<String, String> fields = new LinkedHashMap<>();
                        java.util.Set<String> required = new java.util.LinkedHashSet<>();
                            for (HostDeclarationSurface.DeclaredField field
                                    : declaredClass.fields()) {
                                fields.put(field.declaration().name(),
                                    hostDescriptorText(field.type()));
                                if (!field.declaration().optional()) required.add(field.declaration().name());
                            }

                        classes.add(new HostCarrierClass(classId,
                            classKindOf(classId, "host"),
                            fields, required));
                    }
                }
                if (declaredIndex != declaredIds.size()) {
                    throw new IllegalStateException(
                        "the compile's class-registration seeds carry "
                            + (declaredIds.size() - declaredIndex)
                            + " declared class identity(ies) the declaration"
                            + " surface does not declare: the metadata's class"
                            + " set is read from exactly the surface's"
                            + " declared classes (a producer defect)");
                }
            }
            for (Map.Entry<ClassId, ClassLayout> layout
                    : classLayouts.entrySet()) {
                ClassId classId = layout.getKey();
                if (ClassId.ERROR.equals(classId) || !emitted.add(classId)) {
                    continue;
                }
                Map<String, String> fields = new LinkedHashMap<>();
                java.util.Set<String> required = new java.util.LinkedHashSet<>();
                for (ClassLayout.FieldLayout field
                        : layout.getValue().fields()) {
                    fields.put(field.name(),
                        field.descriptor().canonicalSpecText());
                    if (field.required()) required.add(field.name());
                }
                classes.add(new HostCarrierClass(classId,
                    classKindOf(classId, "deal"), fields, required));
            }
            return classes;
        }


        private String classKindOf(ClassId classId, String declaredKind) {
            if (hostClassModules.containsKey(classId)) {
                return "host";
            }

            return declaredKind;
        }

        /**
         * The compile's declared class identities in registration order —
         * the class-registration seeds' keys, the builtin {@code Error}
         * entry excluded. The seeds are produced from exactly the
         * declaration surface this session emits, one registration per
         * declared class of every declaration module in the surface's
         * module and declaration order, so the surface walk consumes them
         * positionally.
         */
        private List<ClassId> declaredClassIds() {
            List<ClassId> ids = new ArrayList<>();
            if (classSeeds == null) {
                return ids;
            }
            for (ClassId classId : classSeeds.classIds()) {
                if (!ClassId.ERROR.equals(classId)) {
                    ids.add(classId);
                }
            }
            return ids;
        }

        /**
         * The class-registration seed identity of one declared class of the
         * surface walk: the seed at the walk's position must name exactly
         * the declared class (the seeds and the surface are produced from
         * one declaration-fact source in one order); a mismatch is a
         * fail-closed producer defect, never an invented identity.
         */
        private static ClassId declaredClassId(List<ClassId> declaredIds,
                int index, ModuleId declarationModule, String className) {
            if (index >= declaredIds.size()
                    || !declaredIds.get(index).name().equals(className)) {
                throw new IllegalStateException(
                    "the declaration module '" + declarationModule.path()
                        + "' declares the class '" + className + "' but the"
                        + " compile's class-registration seeds carry no"
                        + " matching identity at its declaration position:"
                        + " the host-carrier metadata's class identities are"
                        + " the registration seeds (a producer defect)");
            }
            return declaredIds.get(index);
        }

        /**
         * The function-shape map literal of the emitted artifacts: every
         * canonical function signature a carrier of the chunk can hold to
         * its declared return descriptor and its one-based declared
         * parameter-entry cells.
         *
         * <p>The signature set is exactly the requirement's sources: every
         * declared host function and function-typed declared class field
         * (the declaration surface), every class-layout function field
         * (the project's own class layouts and the declaration classes'
         * seed layouts), every function-typed value an emitted op produces
         * or consumes (every function-carrier creation signature — a
         * closure, an adapter, an intrinsic, a host read, a cross-module
         * export read — an imported function value included), and every
         * intrinsic carrier's declared signature.</p>
         */
        private String hostFnShapesLiteral() {
            Map<String, RuntimeDescriptor.Func> shapes =
                new LinkedHashMap<>();
            if (hostSurface != null) {
                for (ModuleId declarationModule : hostSurface.moduleIds()) {
                    HostDeclarationSurface.DeclarationFacts facts =
                        hostSurface.require(declarationModule);
                    for (Type export : facts.exports().values()) {
                        collectFunctionShapes(shapes,
                            declarationDescriptor(export));
                    }
                    for (HostDeclarationSurface.DeclaredClass declaredClass
                            : facts.classes().values()) {
                        for (HostDeclarationSurface.DeclaredField field
                                : declaredClass.fields()) {
                            collectFunctionShapes(shapes,
                                declarationDescriptor(field.type()));
                        }
                    }
                }
            }
            for (ClassLayout layout : classLayouts.values()) {
                collectFunctionShapes(shapes, layout);
            }
            // Every catalog row of every imported STDLIB module: the
            // whole-surface population creates one __stdlibEntry carrier
            // per row, so each carrier's canonical signature needs a shape
            // entry even when no read of it is typed (a read adds it again
            // idempotently through the op result type).
            for (Map.Entry<ModuleId, ModuleImportKind> imported
                    : importKinds.entrySet()) {
                if (imported.getValue() != ModuleImportKind.STDLIB) {
                    continue;
                }
                for (StdlibFunctionCatalog.Entry row
                        : stdlibRowsOf(imported.getKey().path())) {
                    collectFunctionShapes(shapes, row.declaredDescriptor());
                }
            }
            if (classSeeds != null) {
                for (ClassId classId : classSeeds.classIds()) {
                    if (ClassId.ERROR.equals(classId)) {
                        continue;
                    }
                    collectFunctionShapes(shapes,
                        classSeeds.registrationFor(classId).layout());
                }
            }
            for (LoweredModuleUnit moduleUnit : units.values()) {
                for (SemanticOp op : moduleUnit.ops()) {
                    if (op.resultType() instanceof RuntimeDescriptor descriptor) {
                        collectFunctionShapes(shapes, descriptor);
                    }
                    for (RuntimeDescriptor operand : op.operandTypes()) {
                        collectFunctionShapes(shapes, operand);
                    }
                }
                for (FunctionExecutionBinding binding
                        : moduleUnit.functionBindings().values()) {

                }
            }
            StringBuilder literal = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, RuntimeDescriptor.Func> shape
                    : shapes.entrySet()) {
                if (!first) {
                    literal.append(", ");
                }
                first = false;
                literal.append("[").append(luaString(shape.getKey()))
                    .append("] = {ret = ")
                    .append(luaString(shape.getValue().returnType()
                        .canonicalSpecText()))
                    .append(", cells = ")
                    .append(hostParamCellsOf(shape.getValue())).append("}");
            }
            return literal.append("}").toString();
        }

        /** The function fields of one class layout collected into the shape map. */
        private static void collectFunctionShapes(
                Map<String, RuntimeDescriptor.Func> shapes,
                ClassLayout layout) {
            for (ClassLayout.FieldLayout field : layout.fields()) {
                collectFunctionShapes(shapes, field.descriptor());
            }
        }

        /**
         * One descriptor's function signatures collected into the shape map,
         * recursively through the nullable, array, and function-composition
         * forms: every function value a value of the descriptor can carry is
         * a carrier whose signature takes an entry.
         */
        private static void collectFunctionShapes(
                Map<String, RuntimeDescriptor.Func> shapes,
                RuntimeDescriptor descriptor) {
            if (descriptor instanceof RuntimeDescriptor.Nullable nullable) {
                collectFunctionShapes(shapes, nullable.inner());
            } else if (descriptor instanceof RuntimeDescriptor.Array array) {
                collectFunctionShapes(shapes, array.element());
            } else if (descriptor instanceof RuntimeDescriptor.Func func) {
                shapes.putIfAbsent(func.canonicalSpecText(), func);
                for (RuntimeDescriptor parameter : func.paramTypes()) {
                    collectFunctionShapes(shapes, parameter);
                }
                collectFunctionShapes(shapes, func.returnType());
            }
        }
        // -- naming ---------------------------------------------------------------

        protected String slot(ValueId id) {
            return "S.v" + id.id();
        }

        protected String cell(BindingId id, long generation) {
            return "S.b" + id.id() + "g" + generation;
        }

        @Override
        protected String captureReference(BindingId binding) {
            return "__captures." + captureCell(binding);
        }

        @Override
        protected String sourceCommentMarker() {
            return "-- ";
        }

        String label(BlockId id) {
            return "L" + id.id();
        }

        String loopExit(OpId loopOp) {
            return "X" + loopOp.id();
        }

        String loopCont(OpId loopOp) {
            return "Y" + loopOp.id();
        }

        /**
         * The emitted function-factory reference (ISSUE-0717, defect
         * snippets 31/71): the factories live as fields of the one
         * chunk-local factory store ({@link #FACTORY_TABLE}) keyed by
         * function id — a module with hundreds of functions keeps one
         * active chunk local instead of one per function (LuaJIT's
         * 200-local chunk limit), and a body that calls many factories
         * captures the table once instead of one upvalue per referenced
         * factory (LuaJIT's 60-upvalue limit).
         */
        String fnFactory(FunctionId id) {
            return FACTORY_TABLE + ".F" + id.id();
        }

        String returnLabel(FunctionId id) {
            return "__ret" + id.id();
        }

        // -- static kinds -----------------------------------------------------------

        static String bcheckExpr(RuntimeDescriptor descriptor, String value) {
            return "__bcheck(" + bcheckArgs(descriptor, value) + ")";
        }

        /**
         * The argument list of one prelude boundary check: the descriptor
         * text, the static kind, the value, and — when the descriptor
         * carries a function position — the descriptor's canonical spec
         * text as the trailing argument. The text of every non-function
         * check is emitted unchanged.
         */
        static String bcheckArgs(RuntimeDescriptor descriptor, String value) {
            String args = luaString(descriptorText(descriptor)) + ", "
                + luaString(staticKind(descriptor)) + ", " + value;
            if (containsFunction(descriptor)) {
                args += ", " + luaString(descriptor.canonicalSpecText());
            }
            return args;
        }

        /** Whether one descriptor carries a function position (recursively). */
        static boolean containsFunction(RuntimeDescriptor descriptor) {
            return switch (descriptor) {
                case RuntimeDescriptor.Func ignored -> true;
                case RuntimeDescriptor.Nullable nullable ->
                    containsFunction(nullable.inner());
                case RuntimeDescriptor.Array array -> containsFunction(array.element());
                default -> false;
            };
        }

        // -- lua literals -----------------------------------------------------------

        static String luaString(String text) {
            StringBuilder sb = new StringBuilder();
            sb.append('"');
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\t' -> sb.append("\\t");
                    case '\r' -> sb.append("\\r");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format("\\%03d", (int) c));
                        } else if (c >= 0x80) {
                            int[] bytes = c < 0x800
                                ? new int[]{0xc0 | (c >> 6), 0x80 | (c & 63)}
                                : new int[]{0xe0 | (c >> 12), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63)};
                            for (int b : bytes) sb.append(String.format("\\%03d", b));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            sb.append('"');
            return sb.toString();
        }

        static String luaNumber(double value) {
            if (Double.isNaN(value)) {
                return "(0/0)";
            }
            if (Double.isInfinite(value)) {
                return value > 0 ? "(1/0)" : "(-1/0)";
            }
            if (value == 0.0 && Double.doubleToRawLongBits(value) < 0) {
                return "-0x0.0p0";
            }
            return Double.toHexString(value);
        }

        // -- emission ----------------------------------------------------------------

        String emit() {
            out.append("-- deal.semantic-ir/2 shared LuaJIT artifact (ISSUE-0410 "
                + "decomposition tail)\n");
            // The one process-wide private carrier key set (ISSUE-0830):
            // carrier identity, array length, table presence/insertion order
            // and the per-slot numeric-variant marks are keyed by table
            // objects, never by strings. A DEAL table may carry any string
            // key — a class field or a JSON member may be named after any of
            // them — and no table value can forge a carrier mark. Every
            // chunk of one process and the deployed runtime
            // (deal/runtime.lua, which adopts the same set) reuse the same
            // objects, so a carrier built by one is classifiable by the
            // other. The set is a chunk-global like the other runtime
            // registries: LuaJIT bounds one function at 200 locals and the
            // prelude's main chunk budget is nearly spent. Where the
            // prelude's comments name a marker (__kind, __c, __id, __d,
            // __a, __n, __nK, __t, __keys, __order, __fn, __f, __sig,
            // __csig, __fid, __it, __sid, __val, __mode, __jn, __jo, __ja,
            // __jkeys, __jnum, __jseen, __ptr), the name is that marker's
            // private key slot: no string field carries carrier identity in
            // a produced value.
            out.append("__dealCarrierKeys = __dealCarrierKeys or {\n");
            out.append("  kind = {}, classname = {}, c = {}, id = {}, p = {}, "
                + "f = {}, d = {},\n");
            out.append("  recordDescriptor = {}, elementDescriptor = {}, a = {}, n = {}, nK = {}, da = {}, t = {}, keys = {}, "
                + "order = {},\n");
            out.append("  fn = {}, csig = {}, sig = {}, fid = {}, it = {}, "
                + "sid = {}, val = {},\n");
            out.append("  mode = {}, jn = {}, jo = {}, ja = {}, jkeys = {}, "
                + "jnum = {}, jseen = {},\n");
            out.append("  ptr = {},\n");
            out.append("}\n");
            out.append("__dealCarrierKeys.classOrder = __dealCarrierKeys.classOrder or {}\n");
            out.append("__dealCarrierKeys.classPlan = __dealCarrierKeys.classPlan or {}\n");
            out.append("__dealCarrierKeys.classOrders = __dealCarrierKeys.classOrders or {}\n");
            // The shared run state (frames, sequence, allocation ids, the
            // async task registry and FIFO queue) is chunk-global: a
            // multi-module drive runs several artifacts in one process,
            // and the execution state is one — exactly the oracle's one
            // execution per run. __module stays chunk-local (every chunk
            // names its own module in its events).
            out.append("__frames = __frames or {}\n");
            // Active call origins balance across protected calls and async
            // drains. Chunk-global like the frame state; operation-owned
            // failures, including JSON, use their recorded operation origin.
            out.append("__fnModules = __fnModules or {}\n");
            out.append("__seq = __seq or 0\n");
            out.append("local __module\n");
            // The nesting-safe module save/restore stack of the
            // cross-module CLASS_FACTORY transfer: one push per transfer,
            // one pop per restore — a transfer nested inside another
            // (an owner default that constructs another module's class)
            // restores its own saved module, never the enclosing one's.
            out.append("local __modStack = {}\n");

            out.append("local __svStack = {}\n");
            out.append("__bodyActive = __bodyActive or {}\n");
            out.append("__allocIds = __allocIds or {}\n");
            out.append("__allocNext = __allocNext or 1\n");
            // The mode flag of the prelude's console realization (M4): the
            // row invoker's single-effect write branches on it, so the
            // direct STDLIB_CALL arm and the cataloged callable share one
            // console realization in both modes. Chunk-local (like __module),
            // so a second chunk of one process never changes this chunk's
            // mode.
            out.append("local __runtimeDiagnostics = os.getenv(\"DEAL_DIAGNOSTICS_JSON\") == \"1\"\n");
            out.append("local __traceMode = ").append(trace ? "true" : "false")
                .append("\n");
            out.append("local ").append(FACTORY_TABLE).append(" = {}\n");
            emitJsonClassOrder();
            out.append(preludeWithArms());
            out.append(PRELUDE_ASYNC);
            out.append(JSON_PRELUDE);
            if (carriesAsyncExportWrapper()) {
                // The published async-export wrapper projects the
                // declaration's completion into the deployed runtime's
                // representation before the runtime half validates and the
                // driver encodes it; the helper is emitted exactly when
                // such a wrapper exists.
                out.append(ASYNC_EXPORT_COMPLETION_PRELUDE);
            }
            if (!trace) {
                // Production: the event helpers are no-ops.
                out.append("__ev = function() end\n");
                out.append("__normalizeEvent = function() end\n");
            }
            // The per-module export-surface registry (K15 item 1: the
            // module's namespace value): one surface per module of the
            // closure, keyed by the module identity (the dotted module
            // path), created idempotently before the module walks and
            // registered in the identity-keyed namespace state
            // (__nsSurface) the shared table consumers read — the registry
            // is chunk-global and every surface keeps its published
            // entries, so a repeated deferred-main drive or a second chunk
            // of the same process never wipes a surface. It is declared in
            // both modes: every E7-lowered unit with exports carries
            // EXPORT_PUBLISH ops (SemanticLowerer's emitE7Terminals) whose
            // publication emission references the registry — a trace-mode
            // session over such a unit must emit valid Lua too
            // (production-only is the entry-surface return terminal, not
            // the declaration).
            out.append("__exportSurfaces = __exportSurfaces or {}\n");
            // The program-scoped cataloged-callable registry (M4): one
            // carrier per catalog row per module per program, so a read
            // before any surface population and the later whole-surface
            // population observe one callable object; chunk-global exactly
            // like the surface registry (a second chunk of the same
            // process resolves the same callables).
            out.append("__stdlibEntries = __stdlibEntries or {}\n");
            // The program-scoped intrinsic carriers (J2): one memoized
            // class-tagged carrier per intrinsic kind per program, so
            // every materialization of one intrinsic (a seed init, a load,
            // an adapter operand, a residual read) observes the identical
            // object and functions compare by reference identity;
            // chunk-global exactly like the surface and stdlib registries
            // (a second chunk of the same process resolves the same
            // carriers).

            // The one factory store (LuaJIT bounds one function at 200
            // locals): the function factories, the detached class-default
            // functions, and the adapter thunk re-executors are fields of
            // this single local table, never one pre-declared chunk local
            // per factory. A body emitted before a later factory's
            // assignment still references the field, which resolves at
            // call time from the one table (a per-factory pre-declaration
            // was only needed to keep such a reference off the globals);
            // the same table keeps every body's capture set at one
            // upvalue instead of one per referenced factory. It is
            // declared before the host prelude because that prelude's
            // chunk-bound host-crossing helpers ride it as fields: a
            // helper assigned to a global name is clobbered when a second
            // chunk of the same process loads (the emitted artifacts
            // support several chunks in one process), while a field of
            // this chunk's own store keeps a retained export on its own
            // chunk's helpers and sentinels — and the store is already a
            // chunk-level local, so the helpers spend no main-chunk local
            // (the LuaJIT 200-local bound).
            // Even host-free chunks delegate canonical checks to the deployed
            // runtime. Share sentinels before any user value is constructed.
            out.append("local __rt = require(\"deal.runtime\")\n");
            out.append("__NULL = __rt.__NULL\n");
            out.append("__UNDEFINED = __rt.__UNDEFINED\n");
            out.append("__rtNull = __rt.__NULL\n");
            out.append("__rtMissing = __rt.__MISSING\n");
            if (bindsHostRuntime()) {
                // The one language-null representation (ISSUE-0814): the
                // chunk's null sentinel becomes the deployed runtime's own
                // __rt.__NULL, the identity every representation-only
                // runtime matcher (the loaded host wrapper's recursive
                // array/nullable rows) and every raw host observes. One
                // shared object means a shared array carrier's null elements
                // cross a host boundary with no projection at all: the
                // carrier keeps its identity, its aliases, and the host's
                // in-place writes, exactly like a null-free array (a copy
                // would detach all three). Host-free checks use the same
                // representation established above.
                // The host-load arm renderer (canonical failure-projection
                // authority P1/P4): the deployed runtime's load_host
                // delegates every mapped HOST_LOAD failure (the failed load,
                // the non-module result, a missing export, a signature or
                // identity mismatch, and a declared class's missing or
                // non-table <C>_defaults/<C>_fields entry) to this
                // artifact-owned render, so the production failure is the
                // closed arm's own instantiation with the arm's declared
                // fields — no expected/actual field the arm does not declare
                // — at the importing statement's origin, never a runtime-side
                // template copy and never the target matcher's internal
                // placeholder.
                out.append("__rt.__hostLoadArm = function(id, values, file, "
                    + "line, column)\n");
                out.append("  return __arm(id, values, tostring(file)..\":\""
                    + "..tostring(line)..\":\"..tostring(column), nil, nil)\n");
                out.append("end\n");
                // The host-wrapper arm renderers (canonical
                // failure-projection authority P1/P4): the deployed
                // runtime's `from_lua_function` wrappers delegate every
                // mapped failure (the declared parameter cell, the sync
                // return cells, and the async-shape cell) to this
                // artifact-owned render at the supplied call origin, so the
                // production failure is the closed arm's own instantiation
                // with the arm's declared fields and projections — never a
                // runtime-side template copy and never a locally composed
                // text. The wrapper hands over the failing subject value,
                // never a projected token: the renderer projects it with
                // the arm's own declared actual projection (the chunk's
                // single carrier-kind projection, or the no-value cell's
                // fixed nothing token), so no consumer holds a second
                // projection implementation.
                //
                // Both entries are closures over the chunk's arm table; no
                // chunk-level local is added (LuaJIT bounds one function at
                // 200 locals and the emitted main body carries the
                // program's own), so every operand resolves inside the
                // closure bodies.
                out.append("__rt.__hostInnerArm = function(id, values)\n");
                out.append("  return __renderTemplate(id, values)\n");
                out.append("end\n");
                out.append("__rt.__hostArm = function(id, values, file, "
                    + "line, column, expected, subject)\n");
                out.append("  local arm = __arms[id]\n");
                out.append("  if arm == nil then\n");
                out.append("    error(\"unknown failure arm '\"..tostring(id)"
                    + "..\"' (producer defect)\", 0)\n");
                out.append("  end\n");
                out.append("  local actual\n");
                out.append("  if arm.a == \"NOTHING_TOKEN\" then\n");
                out.append("    actual = \"nothing\"\n");
                out.append("  elseif arm.a == \"CARRIER_KIND\" or arm.a == "
                    + "\"TYPED_BOUNDARY\" then\n");
                out.append("    -- The async-shape cell's absent handle (the "
                    + "host invocation produced no result at all) is the\n");
                out.append("    -- policy's fixed nothing token; every present "
                    + "failing subject projects the chunk's\n");
                out.append("    -- single carrier-kind projection.\n");
                out.append("    local absent = id == \"ASYNC_SHAPE\" and "
                    + "subject == nil\n");
                out.append("    actual = absent and \"nothing\" or "
                    + "__carrierKind(subject)\n");
                out.append("  else\n");
                out.append("    error(\"failure arm '\"..id..\"' declares the "
                    + "actual projection '\"..tostring(arm.a)..\"', which the "
                    + "host wrapper's render does not project (producer "
                    + "defect)\", 0)\n");
                out.append("  end\n");
                out.append("  local resolved = {}\n");
                out.append("  if values ~= nil then\n");
                out.append("    for k, v in pairs(values) do resolved[k] = v "
                    + "end\n");
                out.append("  end\n");
                out.append("  for entry in string.gmatch(arm.k or \"\", "
                    + "\"[^,]+\") do\n");
                out.append("    local eq = string.find(entry, \"=\", 1, "
                    + "true)\n");
                out.append("    if eq ~= nil then\n");
                out.append("      local source = string.sub(entry, eq + 1)\n");
                out.append("      if source == \"CARRIER_KIND_ACTUAL\" or "
                    + "source == \"TYPED_BOUNDARY_ACTUAL\" then\n");
                out.append("        resolved[string.sub(entry, 1, eq - 1)] = "
                    + "actual\n");
                out.append("      end\n");
                out.append("    end\n");
                out.append("  end\n");
                out.append("  return __arm(id, resolved, "
                    + "tostring(file)..\":\"..tostring(line)..\":\""
                    + "..tostring(column), expected, actual)\n");
                out.append("end\n");
                // Trusted render failures are producer defects, not native host failures.
                out.append("__dealCarrierKeys.defect = __dealCarrierKeys.defect or {}\n");
                out.append("do\n  for _, name in ipairs({\"__hostArm\", \"__hostInnerArm\", \"__hostLoadArm\"}) do\n");
                out.append("    local render = __rt[name]\n    __rt[name] = function(...)\n");
                out.append("      local ok, value = pcall(render, ...)\n");
                out.append("      if not ok then error({[__dealCarrierKeys.defect] = true, message = value}, 0) end\n");
                out.append("      return value\n    end\n  end\nend\n");
                // The host-carrier declaration metadata (ISSUE-0849): the
                // three factory-store fields the host-carrier bridge reads
                // — the canonical class field-descriptor maps, the class
                // kind map, and the function-shape cell map. Emitted once
                // per host-binding chunk, before any crossing helper or
                // crossing site, and as fields of the one factory store so
                // the main chunk's local budget is unchanged.
                emitHostCarrierMetadata();
                out.append(HOST_BOUNDARY_PRELUDE);
                // The host-carrier bridge pair (ISSUE-0850): the two total,
                // memoized, representation-directed projections every host
                // crossing delegates to. They ride the one factory store
                // like the other host-crossing helpers and are emitted after
                // the declaration metadata and the helper set they compose
                // (the projected function adapter, the numeric projection,
                // the array carrier walk), before any crossing site.
                out.append(HOST_CARRIER_BRIDGE_PRELUDE);
            }
            for (LoweredModuleUnit moduleUnit : units.values()) {
                String moduleKey = luaString(moduleUnit.moduleId().path());
                out.append("__exportSurfaces[").append(moduleKey)
                    .append("] = __exportSurfaces[").append(moduleKey)
                    .append("] or {}\n");
                out.append("__nsSurface(__exportSurfaces[").append(moduleKey)
                    .append("])\n");
            }
            emitStdlibSurfacePopulation();
            // The host-driven callback dispatch table (CALLBACK_INVOKE):
            // a chunk-global in both modes — the per-unit dispatch entries
            // and the two host-seam helpers are the scenario host's
            // invocation surface.
            out.append("__callbacks = {}\n");
            out.append("__callbacks.__hostAtom = __hostAtom\n");
            out.append("__callbacks.__errtext = __errtext\n");
            // The async host seam defaults: the scenario host adapter
            // overrides both entries before any drive; an async host
            // operation without the override is a producer defect, never
            // a silent projection.
            out.append("__callbacks.__hostStartAsync = function(label, ...)\n");
            out.append("  error(\"an async host start has no deterministic host seam "
                + "(the scenario host drives it)\", 0)\n");
            out.append("end\n");
            out.append("__callbacks.__hostCompleteAsync = function(label)\n");
            out.append("  error(\"an async host completion has no deterministic host "
                + "seam (the scenario host drives it)\", 0)\n");
            out.append("end\n");
            // The host-driven async-entry dispatch table (async
            // EXTERNAL_ENTRY records): one entry per recorded async
            // export keyed by module#export; shared across chunks in a
            // multi-module drive (never wiped by a later chunk).
            out.append("__asyncEntries = __asyncEntries or {}\n");
            // The per-module MODULE_INIT lifecycle records (E8): chunk-
            // global like the rest of the run state (a multi-module drive
            // runs several artifacts in one process and each module
            // initializes once after its dependencies).
            out.append("__moduleStates = __moduleStates or {}\n");
            out.append("\n__module = ").append(luaString(unit.moduleId().path()))
                .append("\n");
            // One env table carries every slot and cell (LuaJIT's upvalue
            // limit never binds the function bodies).
            out.append("local S = {}\n");
            // Hoisted shared temps (goto can never jump into a local's
            // scope; every check/return temp is a top-level assignment).
            // The module-init walk reads and writes these chunk-level
            // temps; every function factory re-declares the same names as
            // its own locals ({@link #emitBodyFunctionPreamble}), so a
            // body never captures 30+ chunk temps as upvalues (LuaJIT's
            // 60-upvalue limit binds a large body otherwise).
            out.append("local ").append(HOISTED_TEMPS).append("\n");
            for (LoweredModuleUnit moduleUnit : units.values()) {
                for (LoweredFunction function : moduleUnit.functions().values()) {
                    emitFunctionFactory(function);

                    out.append("__fnModules[")
                        .append(luaString(frameLabel(function.functionId())))
                        .append("] = ")
                        .append(luaString(moduleUnit.moduleId().path()))
                        .append("\n");
                }
            }

            out.append("__factories.__boundaryPlans = {}\n");
            for (ClassLayout layout : classLayouts.values()) {
                out.append("__factories.__boundaryPlans[").append(luaString(layout.classId().text())).append("] = {\n");
                for (ClassLayout.FieldLayout field : layout.fields()) {
                    out.append("{name=").append(luaString(field.name())).append(", descriptor=")
                        .append(luaString(descriptorText(field.descriptor()))).append(", canonical=")
                        .append(luaString(field.descriptor().canonicalSpecText())).append(", required=")
                        .append(field.required()).append("},\n");
                }
                out.append("}\n");
            }
            for (HostCarrierClass carrier : hostCarrierClasses()) {
                if (classLayouts.containsKey(carrier.classId())) continue;
                out.append("__factories.__boundaryPlans[").append(luaString(carrier.classId().text())).append("] = {\n");
                for (Map.Entry<String, String> field : carrier.fields().entrySet()) {
                    out.append("{name=").append(luaString(field.getKey())).append(", descriptor=")
                        .append(luaString(descriptorText(RuntimeDescriptor.parseCanonicalText(field.getValue()))))
                        .append(", canonical=").append(luaString(field.getValue())).append(", required=")
                        .append(carrier.required().contains(field.getKey())).append("},\n");
                }
                out.append("}\n");
            }
            out.append("""
                __factories.__canonicalClassPlan = function(plan)
                  if type(plan) ~= "table" then return plan end
                  local canonical = {}
                  for key, field in next, plan do
                    if type(field) ~= "table" then error("JSON class field plan/order mismatch", 0) end
                    local required = rawget(field, "required")
                    if type(required) ~= "boolean" then error("JSON class field plan/order mismatch", 0) end
                    canonical[key] = {name=rawget(field, "name"),
                      descriptor=rawget(field, "canonical"), optional=not required}
                  end
                  return canonical
                end
                """);
            for (ClassLayout layout : jsonPlanLayouts.values()) {
                emitJsonPlan(layout);
            }

            // The module-init blocks (the entry delegation included) in
            // dependency order inside one deferred-main wrapper so uncaught
            // DEAL failures publish the single R|failure terminal. Each
            // module's walk runs inside its MODULE_INIT envelope when the
            // unit carries the lowerer-produced op (E8: the op's START,
            // the payload init block nested under it, the SUCCESS terminal
            // publishing state:INITIALIZED, or the FAILURE terminal
            // recording FAILED(error) with no export publication); a
            // hand-built unit without the op runs the bare init block,
            // exactly the pre-envelope behavior. The walk is exposed as
            // the deferred-main entry (the scenario host drives it
            // explicitly under the defer flag — module initialization
            // before an async-entry invocation, or the entry module's walk
            // in a multi-module drive); the conformance artifact skips the
            // walk under the callback-only drive flag (the semantic
            // oracle's invokeCallback surface never runs the module-init
            // block).
            out.append("__dealMain = function()\n");
            out.append("  local __mainOk, __mainErr = pcall(function()\n");
            for (LoweredModuleUnit moduleUnit : units.values()) {
                out.append("  __module = ")
                    .append(luaString(moduleUnit.moduleId().path())).append("\n");
                SemanticOp moduleInitOp = moduleInitOpOf(moduleUnit);
                if (moduleInitOp == null) {
                    emitModuleLevelGroupCells(moduleUnit);
                    emitBlockOps(moduleUnit.moduleInit().initBlock());
                } else {
                    beginSourceMappedGroup(moduleInitOp, "");
                    emitModuleInit(moduleInitOp);
                }
            }
            out.append("  end)\n");
            out.append("  if __mainOk then return true, nil end\n");
            out.append("  return false, __mainErr\n");
            out.append("end\n");
            out.append("if os.getenv(\"DEAL_DEFER_MAIN\") ~= \"1\" and "
                + "os.getenv(\"DEAL_CALLBACK_ONLY\") ~= \"1\" then\n");
            out.append("local __mainOk, __mainErr = __dealMain()\n");
            if (trace) {
                out.append("if __mainOk then\n");
                out.append("  io.stderr:write(\"R|success|undefined\\n\")\n");
                out.append("else\n");
                out.append("  io.stderr:write(\"R|failure|\"..__errtext(__mainErr)..\"\\n\")\n");
                out.append("end\n");
                out.append("io.stderr:flush()\n");
            } else {
                // Production terminal: a DEAL failure publishes the
                // retained DEAL_ERROR_CODE line on stdout and exits 1; a
                // non-DEAL failure rethrows; success returns the exports.
                out.append("if not __mainOk then\n");
                out.append("  if type(__mainErr) == \"table\" and __mainErr[__dealCarrierKeys.d] then\n");
                out.append("    print(\"DEAL_ERROR_CODE: \"..__mainErr.code)\n");
                out.append("    if __runtimeDiagnostics then\n");
                out.append("      io.stderr:write(\"DEAL_RUNTIME_DIAGNOSTIC: \"..__dealRuntimeDiagnostic(__mainErr)..\"\\n\")\n");
                out.append("      io.stderr:flush()\n");
                out.append("    end\n");
                out.append("  else\n");
                out.append("    error(__mainErr, 0)\n");
                out.append("  end\n");
                out.append("  os.exit(1)\n");
                out.append("end\n");
            }
            out.append("end\n");

            // The host-driven callback dispatch entries (CALLBACK_INVOKE):
            // one per-unit entry per recorded invocation, defined after the
            // module-init walk in both modes (the block walk never runs the
            // unattached records themselves).
            for (LoweredModuleUnit moduleUnit : units.values()) {
                for (SemanticOp op : moduleUnit.ops()) {
                    if (op.kind() == SemanticOpKind.CALLBACK_INVOKE) {
                        beginSourceMappedGroup(op, "");
                        emitCallbackInvoke(op);
                    }
                }
            }

            for (LoweredModuleUnit moduleUnit : units.values()) {
                for (SemanticOp op : moduleUnit.ops()) {
                    if (op.kind() == SemanticOpKind.EXTERNAL_ENTRY
                            && ((KindPayload.ExternalEntryPayload) op.payload()).async()) {
                        beginSourceMappedGroup(op, "");
                        emitAsyncEntry(op, moduleUnit);
                    }
                }
            }
            if (!trace) {
                // The retained-caller ABI: the artifact returns its own
                // module's export surface (the entry module's surface in
                // project mode, the single module's surface otherwise).
                out.append("return __exportSurfaces[")
                    .append(luaString(unit.moduleId().path())).append("]\n");
            }
            return out.toString();
        }

        private boolean bindsHostRuntime() {
            return projectSession && (hasHostImports() || hasHostCellBoundaries());
        }


/**
         * Whether the session's op walk carries at least one host-boundary cell
         * (the family the host prelude's parameter/return checks realize).
         */
        private boolean hasHostCellBoundaries() {
            for (LoweredModuleUnit moduleUnit : units.values()) {
                for (SemanticOp op : moduleUnit.ops()) {
                    if (op.kind() != SemanticOpKind.BOUNDARY
                            || !(op.payload()
                                instanceof KindPayload.BoundaryPayload boundary)) {
                        continue;
                    }
                    BoundaryKind kind = boundary.kind();
                    FailurePolicyId policy = op.failurePolicy();
                    if (kind == BoundaryKind.DEAL_TO_HOST || kind == BoundaryKind.HOST_TO_DEAL
                            || policy == FailurePolicyId.HOST_PARAMETER
                            || policy == FailurePolicyId.HOST_SYNC_RETURN) {
                        return true;
                    }
                }
            }
            return false;
        }


        private boolean hasHostImports() {
            for (LoweredModuleUnit moduleUnit : units.values()) {
                for (SemanticOp op : moduleUnit.ops()) {
                    if (op.kind() == SemanticOpKind.MODULE_IMPORT
                            && ((KindPayload.ModuleImportPayload) op.payload()).kind()
                                == ModuleImportKind.HOST) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * The cataloged callable surfaces of the session's STDLIB imports
         * (M4/K15 item 1): one surface entry per catalog row of every
         * imported STDLIB module, in catalog order, created through the one
         * memoized accessor ({@code __stdlibEntry}) — the whole-surface
         * population and the read resolve the identical callable object per
         * row, and the surface is written only by this session-scoped
         * catalog memoization (never re-derived per read).
         */
        private void emitStdlibSurfacePopulation() {
            for (Map.Entry<ModuleId, ModuleImportKind> imported : importKinds.entrySet()) {
                if (imported.getValue() != ModuleImportKind.STDLIB) {
                    continue;
                }
                String modulePath = imported.getKey().path();
                List<StdlibFunctionCatalog.Entry> rows = stdlibRowsOf(modulePath);
                if (rows.isEmpty()) {
                    String message = "the STDLIB import of module '"
                        + modulePath + "' resolves no closed catalog row (the catalog"
                        + " is the resolution authority — a producer defect)";
                    SemanticOp importOp = importOps.get(imported.getKey());
                    throw importOp == null
                        ? new IllegalStateException(message)
                        : rejectedOp(importOp, message);
                }
                String key = luaString(modulePath);
                out.append("__exportSurfaces[").append(key).append("] = ")
                    .append("__exportSurfaces[").append(key).append("] or {}\n");
                out.append("__nsSurface(__exportSurfaces[").append(key)
                    .append("])\n");
                for (StdlibFunctionCatalog.Entry row : rows) {
                    out.append("__exportSurfaces[").append(key).append("][")
                        .append(luaString(row.exportName())).append("] = ")
                        .append("__stdlibEntry(")
                        .append(stdlibRowArgs(row)).append(")\n");
                    out.append("__orderAdd(__exportSurfaces[").append(key)
                        .append("], ").append(luaString(row.exportName()))
                        .append(")\n");
                }
            }
        }

        /**
         * The closed catalog rows of one imported stdlib module, in catalog
         * order (the pinned declaration order of the one catalog authority);
         * an unimported or unknown module has none.
         */
        private static List<StdlibFunctionCatalog.Entry> stdlibRowsOf(String modulePath) {
            List<StdlibFunctionCatalog.Entry> rows = new ArrayList<>();
            for (StdlibFunctionCatalog.Entry row : StdlibFunctionCatalog.callableEntries()) {
                if (row.modulePath().equals(modulePath)) {
                    rows.add(row);
                }
            }
            return rows;
        }

        /**
         * The one catalog row of one {@code (module path, export name)} pair,
         * or a producer defect: the lowering's STDLIB guard already rejects an
         * out-of-catalog member, so an emitted read always names a row.
         */
        private static StdlibFunctionCatalog.Entry stdlibRowOf(SemanticOp op,
                                                              String modulePath,
                                                              String exportName) {
            return StdlibFunctionCatalog.lookup(modulePath, exportName)
                .orElseThrow(() -> rejectedOp(op, "the STDLIB export read '"
                    + modulePath + "#" + exportName + "' resolves no closed catalog row"
                    + " (the catalog is the STDLIB kind's resolution authority — a"
                    + " producer defect)"));
        }

        /**
         * The interning argument list of one cataloged callable
         * ({@code __stdlibEntry(module, name, rowTag, signature, spec)}): the
         * row's declared descriptor text ({@code __sig}) and its canonical
         * spec text ({@code __csig}) — the row's declared signature, never
         * the reading site's.
         */
        private static String stdlibRowArgs(StdlibFunctionCatalog.Entry row) {
            return luaString(row.modulePath()) + ", " + luaString(row.exportName())
                + ", " + luaString(row.function().name()) + ", "
                + luaString(descriptorText(row.declaredDescriptor())) + ", "
                + luaString(row.declaredDescriptor().canonicalSpecText());
        }



        /**
         * The fixed preamble of every emitted body function: the argument
         * pack and the function's own copy of the hoisted scratch temps.
         * The temps stay function-local so a body's closure captures the
         * chunk's helpers, factories, and env table only — LuaJIT bounds a
         * closure at 60 upvalues, and the chunk-level temps alone would
         * consume a third of that budget on a large body.
         */
        private void emitBodyFunctionPreamble() {
            out.append("    local __args = {...}\n");
            out.append("    local ").append(HOISTED_TEMPS).append("\n");
        }

        /** Emits one function factory: a closure over the passed capture cells. */
        private void emitFunctionFactory(LoweredFunction function) {
            FunctionId functionId = function.functionId();
            List<BindingGeneration> captures = function.captures();
            StringBuilder params = new StringBuilder();
            for (BindingGeneration capture : captures) {
                if (params.length() > 0) {
                    params.append(", ");
                }
                params.append(captureCell(capture.binding()));
            }
            out.append(fnFactory(functionId)).append(" = function(")
                .append(params).append(")\n");
            // Preserve cell identities in one factory-local table: a body
            // captures one Lua upvalue regardless of its IR capture count.
            out.append("  local __captures = {}\n");
            for (BindingGeneration capture : captures) {
                String cell = captureCell(capture.binding());
                out.append("  __captures.").append(cell).append(" = ")
                    .append(cell).append("\n");
            }
            // The body carries its own frame label through the balanced
            // wrapper: every invocation of the carrier — the in-project
            // call paths and the host invoking the published callable —
            // pushes exactly one label for its own activation.
            out.append("  return __frameWrap(")
                .append(luaString(frameLabel(functionId)))
                .append(", function(...)\n");
            // Save at carrier entry, not merely at statically resolved calls.
            // pcall balances restoration for returns, throws and async drains.
            String activation = emitInvocationStateSave(functionId, null);
            out.append("    local __activationOk, __activationResult = pcall(function(...)\n");
            emitBodyFunctionPreamble();
            int argIndex = 1;
            List<OpId> bodyOps = requireFunctionBody(function, tableOfFunction(function));
            currentFunctionId = functionId;
            currentFunction = function;
            int paramCount = function.descriptor().paramTypes().size();
            for (int i = 0; i < paramCount && i < bodyOps.size(); i++) {
                SemanticOp op = opsById.get(bodyOps.get(i));
                if (op.kind() != SemanticOpKind.BINDING_ALLOC) {
                    break;
                }
                KindPayload.BindingAllocPayload payload =
                    (KindPayload.BindingAllocPayload) op.payload();
                BindingCellKind kind = cellKindOf(payload.binding(), payload.generation());
                // The parameter transfer is emitted directly (never through
                // emitOp): it opens its own mapped group so the parameter's
                // IR origin reaches the owning module's sidecar.
                beginSourceMappedGroup(op, "    ");
                out.append("    ").append(cell(payload.binding(), payload.generation())).append(" = ")
                    .append(kind == BindingCellKind.SHARED_CELL
                        ? "{__args[" + argIndex + "]}" : "__args[" + argIndex + "]")
                    .append("\n");
                argIndex++;
            }
            for (int i = paramCount; i < bodyOps.size(); i++) {
                if (ownedChildren.contains(bodyOps.get(i))) {
                    continue;
                }
                emitOp(opsById.get(bodyOps.get(i)));
            }
            // The function's return trampoline: every RETURN of the
            // body jumps here (a raw Lua return inside a structure block
            // would be followed by the structure's closing label, and a
            // trailing label after a raw top-level return is equally
            // invalid — one uniform trampoline keeps every shape valid).
            out.append("::").append(returnLabel(functionId)).append("::\n");
            out.append("  return __rvcT\n");
            out.append("    end, ...)\n");
            emitInvocationStateRestore(functionId, activation);
            out.append("    if not __activationOk then error(__activationResult, 0) end\n");
            out.append("    return __activationResult\n");
            out.append("  end)\n");
            out.append("end\n");
            currentFunctionId = null;
            currentFunction = null;
        }

        /** Emits the ops of one block inline. */
        private void emitBlockOps(BlockId block) {
            StructuredBodyTable ownerTable = blockTableOf.get(block);
            if (ownerTable == null) {
                ownerTable = table;
            }
            for (OpId opId : ownerTable.blockOps().get(block)) {
                if (ownedChildren.contains(opId)) {
                    continue;
                }
                if (skippedOps.contains(opId)) {
                    continue;
                }
                emitOp(opsById.get(opId));
            }
        }

        /** Emits a block's ops under a label section. */
        private void emitLabeledBlock(BlockId block) {
            out.append("::").append(label(block)).append("::\n");
            emitBlockOps(block);
        }

        // -- per-op emission ---------------------------------------------------------

        private void emitOp(SemanticOp op) {
            beginSourceMappedGroup(op, "");
            switch (op.kind()) {
                case CONST -> emitConst(op);
                case UNARY -> emitUnary(op);
                case BINARY -> emitBinary(op);
                case STRING_CONCAT -> emitConcat(op);
                case ARRAY_NEW -> emitArrayNew(op);
                case TABLE_NEW -> emitTableNew(op);
                case ARRAY_LENGTH -> emitArrayLength(op);
                case ARRAY_POP -> emitArrayPop(op);
                case OBJECT_KEYS -> emitObjectKeys(op);
                case ARRAY_SPLICE -> emitArraySplice(op);
                case ARRAY_SLICE -> emitArraySlice(op);
                case ARRAY_CONCAT -> emitArrayConcat(op);
                case ARRAY_SEARCH -> emitArraySearch(op);
                case ARRAY_JOIN -> emitArrayJoin(op);
                case ARRAY_ELEMENT_GET -> emitArrayElementGet(op);
                case ARRAY_HAS -> emitArrayHas(op);
                case MEMBER_READ -> emitMemberRead(op);
                case MEMBER_WRITE -> emitMemberWrite(op);
                case MEMBER_DELETE -> emitMemberDelete(op);
                case INDEX_NORMALIZE -> emitNormalize(op);
                case INDEX_READ -> emitIndexRead(op);
                case INDEX_WRITE -> emitIndexWrite(op);
                case INDEX_DELETE -> emitIndexDelete(op);
                case OPTIONAL_READ -> emitOptionalRead(op);
                case HAS_FIELD -> emitHasField(op);
                case FIELD_READ -> emitFieldRead(op);
                case FIELD_WRITE -> emitFieldWrite(op);
                case FIELD_DELETE -> emitFieldDelete(op);
                case BOUNDARY -> emitFreeBoundary(op);
                case BINDING_ALLOC -> emitBindingAlloc(op);
                case BINDING_INIT -> emitBindingInit(op);
                case BINDING_LOAD -> emitBindingLoad(op);
                case BINDING_STORE -> emitBindingStore(op);
                case CLOSURE_NEW -> emitClosureNew(op);
                case RECURSIVE_GROUP_INIT -> emitRecursiveGroupInit(op);
                case FUNCTION_ADAPT -> emitFunctionAdapt(op);
                case CALLBACK_INVOKE -> emitCallbackInvoke(op);
                case ASYNC_START -> emitAsyncStart(op);
                case AWAIT -> emitAwait(op);
                case ASSIGN -> emitAssign(op);
                case DELETE -> emitDelete(op);
                case CALL -> emitCall(op);

                case STDLIB_CALL -> emitStdlib(op);
                case BRANCH -> emitBranch(op);
                case LOOP -> emitLoop(op);
                case FOR_EACH -> emitForEach(op);
                case TRY_CATCH -> emitTryCatch(op);
                case UNREACHABLE -> out.append("error(__arm(\"TYPED_BOUNDARY_KIND\", {kind=\"never\"}, ")
                    .append(luaString(originOf(op))).append(", \"never\", \"undefined\"), 0)\n");
                case THROW -> emitThrow(op);
                case RETURN -> emitReturn(op);
                case BREAK -> emitBreak(op);
                case CONTINUE -> emitContinue(op);
                case DISCARD -> emitDiscard(op);
                case MODULE_IMPORT -> emitModuleImport(op);
                case EXPORT_READ -> emitExportRead(op);
                case EXPORT_PUBLISH -> emitExportPublish(op);
                case EXTERNAL_ENTRY -> emitExternalEntryRecord(op);
                case ENTRY_INVOKE -> emitEntryInvoke(op);
                case MODULE_INIT -> emitModuleInit(op);
                case JSON_PARSE -> {
                    var payload = (KindPayload.JsonParsePayload) op.payload();
                    emitStart(op);
                    String target = slot((ValueId) op.result());
                    out.append(target).append(" = __jsonDecodeTarget(__stdlib(\"JSON_PARSE\", \"JSON_PARSE\", ")
                        .append(luaString(opKey(op.opId()))).append(", ").append(luaString(op.contract().canonicalDigest()))
                        .append(", ").append(luaString(parentKey(op.origin().parentOpId())))
                        .append(", ").append(luaString(originOf(op))).append(", ").append(slot(payload.jsonString()))
                        .append("), ").append(luaString(jsonDescriptorText(payload.target())))
                        .append(", ").append(luaString(originOf(op))).append(", __plans, __jsonRuntimeDescriptor, ")
                        .append(luaString(opKey(op.opId()))).append(", ").append(luaString(op.contract().canonicalDigest()))
                        .append(", ").append(luaString(parentKey(op.origin().parentOpId()))).append(")\n");
                    emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
                }
                case CLASS_NEW -> emitClassNew(op);

                case CLASS_FACTORY -> throw rejectedOp(op, "a CLASS_FACTORY "
                    + "is a detached owner-module entry executed only under the "
                    + "triggering caller's CLASS_NEW (cross-unit parent) — the "
                    + "block walk never runs it)");
                default -> throw rejectedOp(op, "op kind " + op.kind()
                    + " has no shared-LuaJIT emission in this decomposition-tail "
                    + "domain");
            }
        }

        private String opKey(OpId id) {
            return id.module().path() + "#" + id.id();
        }

        private String parentKey(OpId parent) {
            return parent == null ? "-" : opKey(parent);
        }

        private void emitStart(SemanticOp op) {
            out.append("__ev(").append(luaString(opKey(op.opId()))).append(", \"START\", ")
                .append(luaString(op.kind().name())).append(", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId()))).append(", {");
            for (int i = 0; i < op.operands().size(); i++) {
                if (i > 0) {
                    out.append(", ");
                }
                out.append("__atom(")
                    .append(luaString(staticKind(op.operandTypes().get(i))))
                    .append(", ").append(slot(op.operands().get(i))).append(")");
            }
            out.append("}, nil, nil)\n");
        }

        /** A boundary START event with its input atom. */
        /** START with the closed slot atom for the second operand (slot ops). */
        private void emitSlotOperandStart(SemanticOp op) {
            out.append("__ev(").append(luaString(opKey(op.opId()))).append(", \"START\", ")
                .append(luaString(op.kind().name())).append(", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId()))).append(", {");
            out.append("__atom(").append(luaString(staticKind(op.operandTypes().get(0))))
                .append(", ").append(slot(op.operands().get(0))).append(")");
            out.append(", __slotAtom(").append(slot(op.operands().get(1))).append(")");
            for (int i = 2; i < op.operands().size(); i++) {
                out.append(", __atom(")
                    .append(luaString(staticKind(op.operandTypes().get(i))))
                    .append(", ").append(slot(op.operands().get(i))).append(")");
            }
            out.append("}, nil, nil)\n");
        }

        private void emitBoundaryStart(SemanticOp boundary, String inputExpr,
                                       RuntimeDescriptor inputDescriptor) {
            emitBoundaryStartAtom(boundary, "__atom(" + luaString(staticKind(inputDescriptor))
                + ", " + inputExpr + ")");
        }

        private void emitBoundarySuccess(SemanticOp boundary, String valueExpr,
                                         RuntimeDescriptor descriptor) {
            out.append("__ev(").append(luaString(opKey(boundary.opId())))
                .append(", \"SUCCESS\", \"BOUNDARY\", ")
                .append(luaString(boundary.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(boundary.origin().parentOpId())))
                .append(", {}, __atom(").append(luaString(staticKind(descriptor)))
                .append(", ").append(valueExpr).append("), nil)\n");
        }

        /** SUCCESS with the produced result atom. */
        private void emitResultSuccess(SemanticOp op, String valueExpr,
                                       RuntimeDescriptor resultDescriptor) {
            out.append("__ev(").append(luaString(opKey(op.opId())))
                .append(", \"SUCCESS\", ").append(luaString(op.kind().name()))
                .append(", ").append(luaString(op.contract().canonicalDigest()))
                .append(", ").append(luaString(parentKey(op.origin().parentOpId())))
                .append(", {}, __atom(").append(luaString(staticKind(resultDescriptor)))
                .append(", ").append(valueExpr).append("), nil)\n");
        }

        private void emitPlainSuccess(SemanticOp op) {
            out.append("__ev(").append(luaString(opKey(op.opId())))
                .append(", \"SUCCESS\", ").append(luaString(op.kind().name()))
                .append(", ").append(luaString(op.contract().canonicalDigest()))
                .append(", ").append(luaString(parentKey(op.origin().parentOpId())))
                .append(", {}, nil, nil)\n");
        }

        /** The raw SUCCESS emission of a structure closed by a transfer. */
        private void emitClosedSuccess(SemanticOp op) {
            out.append("__ev(").append(luaString(opKey(op.opId())))
                .append(", \"SUCCESS\", ").append(luaString(op.kind().name()))
                .append(", ").append(luaString(op.contract().canonicalDigest()))
                .append(", ").append(luaString(parentKey(op.origin().parentOpId())))
                .append(", {}, nil, nil)\n");
        }

        /**
         * A result SUCCESS event atomized by the value's own kind (the
         * deferred composite read: the pass-through admits a value whose
         * runtime variant need not match the read's internal result kind,
         * and the oracle's publish atomizes the value, never the kind).
         */
        private void emitResultSuccessAtom(SemanticOp op, String valueExpr) {
            RuntimeDescriptor resultDescriptor = (RuntimeDescriptor) op.resultType();
            out.append("__ev(").append(luaString(opKey(op.opId())))
                .append(", \"SUCCESS\", ").append(luaString(op.kind().name()))
                .append(", ").append(luaString(op.contract().canonicalDigest()))
                .append(", ").append(luaString(parentKey(op.origin().parentOpId())))
                .append(", {}, __rawArgAtom(")
                .append(luaString(staticKind(resultDescriptor))).append(", ")
                .append(valueExpr).append("), nil)\n");
        }

        /**
         * Whether a transfer's target label is defined in the emitted Lua
         * function at the given op's emission level. The walk from the
         * emitting op's block outward reaches the target loop before any
         * TRY_CATCH ancestor exactly when the target's labels are emitted in
         * the same function: the closer targets are at the current level and
         * the farther ones lie outside the nearest
         * {@code pcall(function() … end)} boundary (a different function). A
         * target the walk never reaches is not an enclosing structure — it
         * lives inside a protected body of this level — and is equally
         * invisible. A RETURN's trampoline label lives at the enclosing
         * function's top level, outside every protected body, so it is
         * visible exactly when the level carries no enclosing boundary (the
         * {@code null} target).
         */
        private boolean transferTargetVisible(SemanticOp emittingOp,
                                              SemanticOp targetLoop) {
            if (targetLoop == null) {
                return tryDepth == 0;
            }
            for (SemanticOp ancestor
                    : structureAncestors(opBlock.get(emittingOp.opId()))) {
                if (ancestor.kind() == SemanticOpKind.TRY_CATCH) {
                    return false;
                }
                if (ancestor.opId().equals(targetLoop.opId())) {
                    return true;
                }
            }
            return false;
        }

        /** Emits the transfer closures of the ancestors down to (and including)
         *  the target loop; stops at an enclosing TRY_CATCH when requested
         *  (its dispatch closes it). */
        private void emitTransferClosures(SemanticOp transferOp, SemanticOp targetLoop,
                                          boolean stopAtTry) {
            BlockId block = opBlock.get(transferOp.opId());
            for (SemanticOp ancestor : structureAncestors(block)) {
                if (stopAtTry && ancestor.kind() == SemanticOpKind.TRY_CATCH) {
                    return;
                }
                // The target loop itself is NOT closed here: a BREAK/CONTINUE
                // exits or re-enters it and its normal success line runs at
                // the loop exit (the oracle's loop wrapper emits it once).
                if (targetLoop != null && ancestor.opId().equals(targetLoop.opId())) {
                    return;
                }
                emitClosedSuccess(ancestor);
            }
        }

        private void emitFailureEvent(OpId id, String kindName, SemanticOp op,
                                      String errExpr) {
            out.append("__ev(").append(luaString(opKey(id))).append(", \"FAILURE\", ")
                .append(luaString(kindName)).append(", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId())))
                .append(", {}, nil, ").append(errExpr).append(")\n");
        }

        private String originOf(SemanticOp op) {
            SourceSpan span = op.origin().span();
            if (span == null) {
                return "-";
            }
            return op.origin().sourceId() + ":" + span.startLine() + ":"
                + span.startColumn();
        }

        // -- ops ----------------------------------------------------------------

        private void emitConst(SemanticOp op) {
            KindPayload.ConstPayload payload = (KindPayload.ConstPayload) op.payload();
            String literal = switch (payload.value()) {
                case ScalarValue.Null ignored -> "nil";
                case ScalarValue.Undefined ignored -> "__UNDEFINED";
                case ScalarValue.Boolean bool -> bool.value() ? "true" : "false";

                case ScalarValue.Number number -> luaNumber(number.value());
                case ScalarValue.String string -> luaString(string.value());
            };
            emitStart(op);
            out.append(slot((ValueId) op.result())).append(" = ").append(literal)
                .append("\n");
            emitResultSuccess(op, slot((ValueId) op.result()), op.resultType()
                instanceof RuntimeDescriptor descriptor ? descriptor : null);
        }

        private void emitUnary(SemanticOp op) {
            KindPayload.UnaryPayload payload = (KindPayload.UnaryPayload) op.payload();
            ValueId input = op.operands().get(0);
            emitStart(op);
            if (payload.selector() == deal.semantic.ir.UnarySelector.IS_NULLISH) {
                out.append(slot((ValueId) op.result())).append(" = (").append(slot(input))
                    .append(" == nil or ").append(slot(input)).append(" == __NULL or ")
                    .append(slot(input)).append(" == __UNDEFINED)\n");
            } else if (payload.selector() == deal.semantic.ir.UnarySelector.NON_NULLISH) {
                out.append(slot((ValueId) op.result())).append(" = ").append(slot(input)).append("\n");
            } else if (payload.selector() == deal.semantic.ir.UnarySelector.BOOL_NOT) {
                out.append(slot((ValueId) op.result())).append(" = not ")
                    .append(slot(input)).append("\n");
            } else if (payload.selector() == deal.semantic.ir.UnarySelector.TYPEOF) {
                out.append(slot((ValueId) op.result())).append(" = __factories.__typeOf(")
                    .append(slot(input)).append(")\n");
            } else if (payload.selector() == deal.semantic.ir.UnarySelector.INSTANCEOF) {
                out.append(slot((ValueId) op.result())).append(" = __factories.__isInstance(")
                    .append(slot(input)).append(", ").append(luaString(payload.target().canonicalSpecText())).append(")\n");
            } else {
                out.append(slot((ValueId) op.result())).append(" = __unary(")
                    .append(luaString(payload.selector().name())).append(", ")
                    .append(slot(input)).append(", ")
                    .append(luaString(opKey(op.opId()))).append(", ")
                    .append(luaString(op.contract().canonicalDigest())).append(", ")
                    .append(luaString(parentKey(op.origin().parentOpId()))).append(", ")
                    .append(luaString(originOf(op))).append(")\n");
            }
            emitResultSuccess(op, slot((ValueId) op.result()),
                (RuntimeDescriptor) op.resultType());
        }

        private void emitBinary(SemanticOp op) {
            KindPayload.BinaryPayload payload = (KindPayload.BinaryPayload) op.payload();
            emitStart(op);
            boolean arithmetic = payload.selector().name().startsWith("NUMBER_");
            boolean comparison = payload.selector().name().endsWith("_EQ")
                || payload.selector().name().endsWith("_NE")
                || payload.selector().name().endsWith("_LT")
                || payload.selector().name().endsWith("_LE")
                || payload.selector().name().endsWith("_GT")
                || payload.selector().name().endsWith("_GE");
            if (arithmetic && !comparison) {
                out.append(slot((ValueId) op.result())).append(" = __arith(")
                    .append(luaString(payload.selector().name())).append(", ")
                    .append(slot(op.operands().get(0))).append(", ")
                    .append(slot(op.operands().get(1))).append(", ")
                    .append(luaString(opKey(op.opId()))).append(", ")
                    .append(luaString(op.contract().canonicalDigest())).append(", ")
                    .append(luaString(parentKey(op.origin().parentOpId()))).append(", ")
                    .append(luaString(originOf(op))).append(")\n");
                emitResultSuccess(op, slot((ValueId) op.result()),
                    (RuntimeDescriptor) op.resultType());
                return;
            }
            out.append(slot((ValueId) op.result())).append(" = __cmp(")
                .append(luaString(payload.selector().name())).append(", ")
                .append(luaString(staticKind(op.operandTypes().get(0)))).append(", ")
                .append(slot(op.operands().get(0))).append(", ")
                .append(luaString(staticKind(op.operandTypes().get(1)))).append(", ")
                .append(slot(op.operands().get(1))).append(", ")
                .append(payload.side() == null ? "nil"
                    : luaString(payload.side().name())).append(")\n");
            emitResultSuccess(op, slot((ValueId) op.result()),
                (RuntimeDescriptor) op.resultType());
        }

        private void emitConcat(SemanticOp op) {
            KindPayload.StringConcatPayload payload =
                (KindPayload.StringConcatPayload) op.payload();
            emitStart(op);
            StringBuilder expr = new StringBuilder();
            for (ValueId fragment : payload.fragments()) {
                if (expr.length() > 0) {
                    expr.append("..");
                }
                expr.append("(").append(slot(fragment)).append(" or \"\")");
            }
            out.append(slot((ValueId) op.result())).append(" = ")
                .append(expr.length() == 0 ? "\"\"" : expr).append("\n");
            emitResultSuccess(op, slot((ValueId) op.result()),
                (RuntimeDescriptor) op.resultType());
        }

        private void emitArrayNew(SemanticOp op) {
            KindPayload.ArrayNewPayload payload = (KindPayload.ArrayNewPayload) op.payload();
            emitStart(op);
            String target = slot((ValueId) op.result());
            out.append(target).append(" = {[__dealCarrierKeys.a] = true, [__dealCarrierKeys.n] = ")
                .append(payload.values().size()).append(", [__dealCarrierKeys.elementDescriptor] = ")
                .append(luaString(payload.elementDescriptor().canonicalSpecText())).append("}\n");
            for (int i = 0; i < payload.values().size(); i++) {
                OpId boundaryId = payload.elementBoundaryOpIds().get(i);
                SemanticOp boundary = opsById.get(boundaryId);
                ValueId input = payload.values().get(i);
                emitBoundaryStart(boundary, slot(input), payload.elementDescriptor());
                emitArrayElementAdmission(op, boundary, payload.elementDescriptor(),
                    slot(input), i + 1);
                out.append(target).append("[").append(i + 1)
                    .append("] = __chkB == nil and __NULL or __chkB\n");
                out.append("__numKey(").append(target).append(", ")
                    .append(i + 1).append(", ").append(slot(input)).append(", ")
                    .append(isNumberKind(producerKind(input)) ? "true" : "false")
                    .append(")\n");
                emitBoundarySuccess(boundary, "__chkB", payload.elementDescriptor());
            }
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        /**
         * The recorded {@code ARRAY_LITERAL_ELEMENT} cell of one
         * array-literal child (the child's own
         * {@code ARRAY_ELEMENT_DESCRIPTOR} policy): the element-descriptor
         * check inside the closed element arm — the literal position as
         * the one-based index, the element descriptor's canonical text as
         * expected, and the failing value's reference-kind token as actual
         * — raised at the boundary child's own lowerer-owned origin, with
         * the boundary and owner FAILURE events, exactly like the oracle's
         * {@code executeArrayNew} element cell. A passing check leaves the
         * admitted value in {@code __chkB}.
         */
        private void emitArrayElementAdmission(SemanticOp op, SemanticOp boundary,
                RuntimeDescriptor descriptor, String inputExpr, int oneBasedIndex) {
            out.append("__okB, __chkB = pcall(__bcheck, ")
                .append(bcheckArgs(descriptor, inputExpr)).append(")\n");
            out.append("if not __okB then\n");
            out.append("  local leaf = (__chkB.code == \"E8003\" and __chkB.cause) or __chkB\n");
            out.append("  leaf.o = ").append(luaString(originOf(boundary))).append("\n");
            out.append("  __chkB = __arm(\"ARRAY_ELEMENT_KIND\", {oneBasedIndex = ")
                .append(oneBasedIndex).append("}, ")
                .append(luaString(originOf(boundary))).append(", ")
                .append(luaString(descriptor.canonicalSpecText())).append(", ")
                .append("__elemRefKind(").append(luaString(staticKind(descriptor)))
                .append(", ").append(inputExpr).append("))\n");
            out.append("  __chkB.cause = leaf\n");
            emitFailureEvent(boundary.opId(), "BOUNDARY", boundary,
                "__errtext(__chkB)");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__chkB)");
            out.append("  error(__chkB, 0)\n");
            out.append("end\n");
        }

        private void emitTableNew(SemanticOp op) {
            KindPayload.TableNewPayload payload = (KindPayload.TableNewPayload) op.payload();
            emitStart(op);
            String target = slot((ValueId) op.result());
            out.append(target).append(" = {[__dealCarrierKeys.t] = true, [__dealCarrierKeys.keys] = {}, [__dealCarrierKeys.order] = {}, [__dealCarrierKeys.recordDescriptor] = ")
                .append(luaString(((RuntimeDescriptor.Table) op.resultType()).valueDescriptor().canonicalSpecText()))
                .append("}\n");
            for (KindPayload.TableEntry entry : payload.entries()) {
                out.append(target).append("[").append(luaString(entry.key()))
                    .append("] = ").append(slot(entry.value())).append("\n");
                out.append("__orderAdd(").append(target).append(", ")
                    .append(luaString(entry.key())).append(")\n");
                out.append("__numKey(").append(target).append(", ")
                    .append(luaString(entry.key())).append(", ")
                    .append(slot(entry.value())).append(", ")
                    .append(isNumberKind(producerKind(entry.value())) ? "true" : "false")
                    .append(")\n");
            }
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        private void emitArrayHas(SemanticOp op) {
            KindPayload.ArrayHasPayload p = (KindPayload.ArrayHasPayload) op.payload();
            String target = slot((ValueId) op.result());
            emitStart(op);
            out.append("do local a=").append(slot(p.arrayValue())).append("; local i=__num(")
                .append(slot(p.index())).append("); local n=a[__dealCarrierKeys.n] or 0; while rawget(a,n+1) ~= nil do n=n+1 end; ")
                .append(target).append("=i==i and i~=math.huge and i~=-math.huge and i==math.floor(i) and i>=0 and i<n and rawget(a,i+1)~=nil end\n");
            emitResultSuccess(op, target, RuntimeDescriptor.Boolean.INSTANCE);
        }

        private void emitArrayElementGet(SemanticOp op) {
            KindPayload.ArrayElementGetPayload payload = (KindPayload.ArrayElementGetPayload) op.payload();
            RuntimeDescriptor element = (RuntimeDescriptor) op.resultType();
            String target = slot((ValueId) op.result());
            emitStart(op);
            out.append("do local a=").append(slot(payload.arrayValue())).append("; local i=__num(")
                .append(slot(payload.index())).append("); local n=a[__dealCarrierKeys.n] or 0; while rawget(a,n+1) ~= nil do n=n+1 end\n")
                .append("if i~=i or i==math.huge or i==-math.huge or i~=math.floor(i) or i<0 or i>=n or rawget(a,i+1)==nil then local e=__arm(\"ARRAY_READ_BOUNDS\",{},")
                .append(luaString(originOf(op))).append("); e.arrayIndex=__numHex(i); e.arrayLength=tostring(n); ")
                .append("e.arrayConstraint=(i~=i or i==math.huge or i==-math.huge or i~=math.floor(i)) and 'finite-integer' or ((i<0 or i>=n) and 'read-range' or 'present-element'); error(e,0) end\n")
                .append("local v=rawget(a,i+1); local stored=a[__dealCarrierKeys.elementDescriptor]; if stored and stored ~= ").append(luaString(element.canonicalSpecText())).append(" then __okB,__chkB=pcall(require(\"deal.runtime\").check_canonical_type,stored,v) else __okB,__chkB=pcall(__bcheck,").append(bcheckArgs(element, "v")).append(") end\n")
                .append("if not __okB then local failure=__arm(\"ARRAY_ELEMENT_KIND\",{oneBasedIndex=i+1},")
                .append(luaString(originOf(op))).append(",").append(luaString(element.canonicalSpecText()))
                .append(",__elemRefKind(").append(luaString(staticKind(element)))
                .append(",v)); failure.cause=(__chkB.code == \"E8003\" and __chkB.cause) or __chkB; error(failure,0) end; ")
                .append(target).append("=__chkB end\n");
            emitResultSuccess(op, target, element);
        }

        private void emitArrayJoin(SemanticOp op) {
            KindPayload.ArrayJoinPayload payload = (KindPayload.ArrayJoinPayload) op.payload();
            String target = slot((ValueId) op.result());
            emitStart(op);
            out.append("do local a=").append(slot(payload.arrayValue()))
                .append("; local sep=").append(slot(payload.separator()))
                .append("; local n=a[__dealCarrierKeys.n] or 0; while rawget(a,n+1) ~= nil do n=n+1 end; local parts={}\n")
                .append("for i=1,n do local v=rawget(a,i); if v == nil then parts[i]=\"\" else __okB,__chkB=pcall(__bcheck,")
                .append(bcheckArgs(RuntimeDescriptor.String.INSTANCE, "v")).append(")\n")
                .append("if not __okB then local failure=__arm(\"ARRAY_ELEMENT_KIND\",{oneBasedIndex=i},")
                .append(luaString(originOf(op))).append(",\"string\",__elemRefKind(\"string\",v)); ")
                .append("failure.cause=(__chkB.code == \"E8003\" and __chkB.cause) or __chkB; error(failure,0) end; parts[i]=__chkB end end\n")
                .append(target).append("=table.concat(parts,sep) end\n");
            emitResultSuccess(op, target, RuntimeDescriptor.String.INSTANCE);
        }

        private void emitArraySearch(SemanticOp op) {
            KindPayload.ArraySearchPayload payload = (KindPayload.ArraySearchPayload) op.payload();
            RuntimeDescriptor element = ((RuntimeDescriptor.Array) op.operandTypes().getFirst()).element();
            String target = slot((ValueId) op.result());
            emitStart(op);
            out.append("do local a=").append(slot(payload.arrayValue())).append("; local needle=__num(")
                .append(slot(payload.value())).append("); local n=a[__dealCarrierKeys.n] or 0; while rawget(a,n+1) ~= nil do n=n+1 end\n")
                .append("local s=__num(").append(slot(payload.fromIndex())).append("); if s ~= s then s=0 elseif s < 0 then s=math.ceil(s) else s=math.floor(s) end; if s < 0 then s=math.max(0,n+s) else s=math.min(n,s) end\n")
                .append(target).append(payload.includes() ? "=false\n" : "=-1\n")
                .append("for i=s+1,n do local v=rawget(a,i); ")
                .append(payload.includes() ? "if v == nil then v=__UNDEFINED else " : "if v ~= nil then ")
                .append("local stored=a[__dealCarrierKeys.elementDescriptor]; if stored and stored ~= ").append(luaString(element.canonicalSpecText())).append(" then __okB,__chkB=pcall(require(\"deal.runtime\").check_canonical_type,stored,v) else __okB,__chkB=pcall(__bcheck,").append(bcheckArgs(element, "v")).append(") end\n")
                .append("if not __okB then local failure=__arm(\"ARRAY_ELEMENT_KIND\",{oneBasedIndex=i},")
                .append(luaString(originOf(op))).append(",").append(luaString(element.canonicalSpecText()))
                .append(",__elemRefKind(").append(luaString(staticKind(element)))
                .append(",v)); failure.cause=(__chkB.code == \"E8003\" and __chkB.cause) or __chkB; error(failure,0) end; v=__chkB; ")
                .append(payload.includes() ? "end; " : "")
                .append("v=__num(v); if rawequal(v,needle)")
                .append(payload.includes() ? " or (type(v)==\"number\" and type(needle)==\"number\" and v~=v and needle~=needle)" : "")
                .append(" then ").append(target).append(payload.includes() ? "=true" : "=i-1")
                .append("; break end; ").append(payload.includes() ? "" : "end; ").append("end end\n");
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        private void emitArrayConcat(SemanticOp op) {
            KindPayload.ArrayConcatPayload payload = (KindPayload.ArrayConcatPayload) op.payload();
            RuntimeDescriptor element = ((RuntimeDescriptor.Array) op.operandTypes().getFirst()).element();
            emitStart(op);
            out.append("do local result = {[__dealCarrierKeys.a]=true,[__dealCarrierKeys.n]=0,[__dealCarrierKeys.elementDescriptor]=")
                .append(luaString(element.canonicalSpecText())).append("}; local offset=0\n")
                .append("for _,a in ipairs({").append(slot(payload.arrayValue())).append(",").append(slot(payload.other())).append("}) do\n")
                .append("local n=a[__dealCarrierKeys.n] or 0; while rawget(a,n+1) ~= nil do n=n+1 end\n")
                .append("for i=1,n do local v=rawget(a,i); if v ~= nil then local stored=a[__dealCarrierKeys.elementDescriptor]; if stored and stored ~= ").append(luaString(element.canonicalSpecText())).append(" then __okB,__chkB=pcall(require(\"deal.runtime\").check_canonical_type,stored,v) else __okB,__chkB=pcall(__bcheck,")
                .append(bcheckArgs(element,"v")).append(") end\n")
                .append("if not __okB then local failure=__arm(\"ARRAY_ELEMENT_KIND\",{oneBasedIndex=i},")
                .append(luaString(originOf(op))).append(",").append(luaString(element.canonicalSpecText()))
                .append(",__elemRefKind(").append(luaString(staticKind(element))).append(",v)); failure.cause=(__chkB.code == \"E8003\" and __chkB.cause) or __chkB; error(failure,0) end\n")
                .append("rawset(result,offset+i,__chkB == nil and __NULL or __chkB); local marks=a[__dealCarrierKeys.nK]; __numKey(result,offset+i,v,marks ~= nil and marks[i] == true) end end\n")
                .append("offset=offset+n; result[__dealCarrierKeys.n]=offset end\n")
                .append(slot((ValueId)op.result())).append("=result end\n");
            emitResultSuccess(op,slot((ValueId)op.result()),(RuntimeDescriptor)op.resultType());
        }

        private void emitArraySlice(SemanticOp op) {
            KindPayload.ArraySlicePayload payload = (KindPayload.ArraySlicePayload) op.payload();
            RuntimeDescriptor element = ((RuntimeDescriptor.Array) op.operandTypes().getFirst()).element();
            String target = slot((ValueId) op.result());
            emitStart(op);
            out.append("do local a = ").append(slot(payload.arrayValue()))
                .append("; local n = a[__dealCarrierKeys.n] or 0; while rawget(a, n + 1) ~= nil do n = n + 1 end\n")
                .append("local function bound(v) if v ~= v then return 0 end; if v < 0 then v=math.ceil(v) else v=math.floor(v) end; if v < 0 then return math.max(0,n+v) else return math.min(n,v) end end\n")
                .append("local s=bound(__num(").append(slot(payload.start())).append(")); local e=bound(__num(")
                .append(slot(payload.end())).append(")); local c=math.max(0,e-s)\n")
                .append("local result = {[__dealCarrierKeys.a]=true, [__dealCarrierKeys.n]=c, [__dealCarrierKeys.elementDescriptor]=")
                .append(luaString(element.canonicalSpecText())).append("}\n")
                .append("for i=1,c do local v=rawget(a,s+i); if v ~= nil then local stored=a[__dealCarrierKeys.elementDescriptor]; if stored and stored ~= ").append(luaString(element.canonicalSpecText())).append(" then __okB,__chkB=pcall(require(\"deal.runtime\").check_canonical_type,stored,v) else __okB,__chkB=pcall(__bcheck,")
                .append(bcheckArgs(element, "v")).append(") end\n")
                .append("if not __okB then local failure=__arm(\"ARRAY_ELEMENT_KIND\",{oneBasedIndex=s+i},")
                .append(luaString(originOf(op))).append(",").append(luaString(element.canonicalSpecText()))
                .append(",__elemRefKind(").append(luaString(staticKind(element)))
                .append(",v)); failure.cause=(__chkB.code == \"E8003\" and __chkB.cause) or __chkB; error(failure,0) end\n")
                .append("rawset(result,i,__chkB == nil and __NULL or __chkB); local marks=a[__dealCarrierKeys.nK]; __numKey(result,i,v,marks ~= nil and marks[s+i] == true) end end\n")
                .append(target).append(" = result end\n");
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        private void emitArraySplice(SemanticOp op) {
            KindPayload.ArraySplicePayload payload = (KindPayload.ArraySplicePayload) op.payload();
            RuntimeDescriptor element = ((RuntimeDescriptor.Array) op.operandTypes().getFirst()).element();
            String target = slot((ValueId) op.result());
            emitStart(op);
            out.append("do local a = ").append(slot(payload.arrayValue()))
                .append("; local n = a[__dealCarrierKeys.n] or 0; while rawget(a, n + 1) ~= nil do n = n + 1 end\n")
                .append("local s = __num(").append(slot(payload.start())).append("); if s ~= s then s = 0 elseif s < 0 then s = math.ceil(s) else s = math.floor(s) end\n")
                .append("if s < 0 then s = math.max(0, n + s) else s = math.min(s, n) end\n")
                .append("local c = __num(").append(slot(payload.deleteCount())).append("); if c ~= c or c <= 0 then c = 0 else c = math.min(n - s, math.floor(c)) end\n")
                .append("local removed = {[__dealCarrierKeys.a]=true, [__dealCarrierKeys.n]=c, [__dealCarrierKeys.elementDescriptor]=")
                .append(luaString(element.canonicalSpecText())).append("}\n")
                .append("for i = 1, c do local v = rawget(a, s + i); __okB, __chkB = pcall(__bcheck, ")
                .append(bcheckArgs(element, "v")).append(")\n")
                .append("if not __okB then local failure = __arm(\"ARRAY_ELEMENT_KIND\", {oneBasedIndex=s+i}, ")
                .append(luaString(originOf(op))).append(", ").append(luaString(element.canonicalSpecText()))
                .append(", __elemRefKind(").append(luaString(staticKind(element)))
                .append(", v)); failure.cause = (__chkB.code == \"E8003\" and __chkB.cause) or __chkB; error(failure, 0) end\n")
                .append("rawset(removed, i, __chkB == nil and __NULL or __chkB); local marks = a[__dealCarrierKeys.nK]; __numKey(removed, i, v, marks ~= nil and marks[s+i] == true) end\n")
                .append("if c > 0 then for i = s + 1, n - c do local v = rawget(a, i+c); rawset(a, i, v); local marks = a[__dealCarrierKeys.nK]; __numKey(a, i, v, marks ~= nil and marks[i+c] == true) end\n")
                .append("for i = n - c + 1, n do rawset(a, i, nil); __numKey(a, i, nil, false) end; a[__dealCarrierKeys.n] = n - c end\n")
                .append(target).append(" = removed end\n");
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        private void emitObjectKeys(SemanticOp op) {
            emitStart(op);
            String receiver = slot(((KindPayload.ObjectKeysPayload) op.payload()).receiver());
            String target = slot((ValueId) op.result());
            out.append("do\n  local value = ").append(receiver).append("\n")
                .append("  local names = {}\n")
                .append("  if value[__dealCarrierKeys.c] or value[__dealCarrierKeys.d] or value[__dealCarrierKeys.kind] == 'class' then\n")
                .append("    local identity = value[__dealCarrierKeys.id] or value[__dealCarrierKeys.classname]\n")
                .append("    local order = value[__dealCarrierKeys.classOrder] or __factories.__jsonClassOrder[identity] or __dealCarrierKeys.classOrders[identity]\n")
                .append("    if value[__dealCarrierKeys.d] then order = {'name','message'} end\n")
                .append("    if order == nil then error('OBJECT_KEYS class without field order',0) end\n")
                .append("    for i=1,#order do local key=order[i]\n")
                .append("      local presence=value[__dealCarrierKeys.p]\n")
                .append("      if value[__dealCarrierKeys.d] or (presence and presence[key]) or (not presence and rawget(value,key) ~= nil) then names[#names+1]=key end\n")
                .append("    end\n  else\n")
                .append("    local seen={}\n    local order=value[__dealCarrierKeys.order] or {}\n")
                .append("    for i=1,#order do local key=order[i]; if type(key)=='string' and not seen[key] then names[#names+1]=key; seen[key]=true end end\n")
                .append("    for key,_ in pairs(value) do if type(key)=='string' and not seen[key] then names[#names+1]=key; seen[key]=true end end\n")
                .append("    local function index(key) if key=='0' or string.match(key,'^[1-9][0-9]*$') then local n=tonumber(key); if n and n<4294967295 then return n end end return math.huge end\n")
                .append("    local positions={}; for i=1,#names do positions[names[i]]=i end\n")
                .append("    table.sort(names,function(a,b) local ai,bi=index(a),index(b); if ai==bi then return positions[a]<positions[b] end return ai<bi end)\n")
                .append("  end\n  names[__dealCarrierKeys.a]=true; names[__dealCarrierKeys.n]=#names; names[__dealCarrierKeys.elementDescriptor]='string'\n  ")
                .append(target).append(" = names\nend\n");
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        private void emitArrayPop(SemanticOp op) {
            KindPayload.ArrayPopPayload payload = (KindPayload.ArrayPopPayload) op.payload();
            RuntimeDescriptor element = ((RuntimeDescriptor.Array) op.operandTypes().getFirst()).element();
            String array = slot(payload.arrayValue());
            String target = slot((ValueId) op.result());
            emitStart(op);
            out.append("do local a = ").append(array).append("; local n = a[__dealCarrierKeys.n] or 0\n")
                .append("while rawget(a, n + 1) ~= nil do n = n + 1 end\n")
                .append("if n == 0 then ").append(target).append(" = __UNDEFINED else\n")
                .append("local v = rawget(a, n); __okB, __chkB = pcall(__bcheck, ")
                .append(bcheckArgs(element, "v")).append(")\n")
                .append("if not __okB then local failure = __arm(\"ARRAY_ELEMENT_KIND\", {oneBasedIndex=n}, ")
                .append(luaString(originOf(op))).append(", ").append(luaString(element.canonicalSpecText()))
                .append(", __elemRefKind(").append(luaString(staticKind(element)))
                .append(", v)); failure.cause = (__chkB.code == \"E8003\" and __chkB.cause) or __chkB; error(failure, 0) end\n")
                .append(target).append(" = __chkB; rawset(a, n, nil); __numKey(a, n, nil, false); ")
                .append("a[__dealCarrierKeys.n] = n - 1 end end\n");
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        private void emitArrayLength(SemanticOp op) {
            KindPayload.ArrayLengthPayload payload =
                (KindPayload.ArrayLengthPayload) op.payload();
            emitStart(op);
            String target = slot((ValueId) op.result());
            {
                String array = slot(payload.arrayValue());
                out.append(target).append(" = ").append(array).append("[__dealCarrierKeys.n]\n");
                out.append("while rawget(").append(array).append(", ").append(target)
                    .append(" + 1) ~= nil do ").append(target).append(" = ").append(target).append(" + 1 end\n");
                out.append(array).append("[__dealCarrierKeys.n] = ").append(target).append("\n");
            }
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }


        /**
         * The custom boundary START of a read admission: the input atom
         * renders the actual value kind (the oracle's atomOf — a
         * wrong-kind present value atomizes as its own kind).
         */
        private void emitBoundaryCheckStartAtom(SemanticOp boundary, String target) {
            KindPayload.BoundaryPayload boundaryPayload =
                (KindPayload.BoundaryPayload) boundary.payload();
            emitBoundaryStartAtom(boundary, "__rawArgAtom("
                + luaString(staticKind(boundaryPayload.descriptor())) + ", " + target + ")");
        }

        /**
         * The admission of one read boundary: the pcall check into the
         * shared {@code __okB}/{@code __chkB} pair (a deferred composite
         * descriptor passes through unchecked), the boundary and owner
         * FAILURE events at the boundary origin, and the checked value
         * written back into the target.
         */
        private void emitBoundaryCheckBlock(SemanticOp op, SemanticOp boundary,
                                            String target) {
            KindPayload.BoundaryPayload boundaryPayload =
                (KindPayload.BoundaryPayload) boundary.payload();
            out.append("__okB, __chkB = ")
                .append(defersContextualCheck(boundaryPayload.descriptor())
                    ? "true, " + target
                    : "pcall(__bcheck, "
                        + bcheckArgs(boundaryPayload.descriptor(), target) + ")")
                .append("\n");
            emitBoundaryRejection(op, boundary, "__chkB");
            out.append(target).append(" = __chkB\n");
        }

        /** The boundary SUCCESS and the op SUCCESS terminal of a read admission. */
        private void emitBoundarySuccessTail(SemanticOp op, SemanticOp boundary,
                                             String target) {
            KindPayload.BoundaryPayload boundaryPayload =
                (KindPayload.BoundaryPayload) boundary.payload();
            if (defersContextualCheck(boundaryPayload.descriptor())) {
                emitBoundarySuccessAtom(boundary, "__rawArgAtom("
                    + luaString(staticKind(boundaryPayload.descriptor()))
                    + ", " + target + ")");
                emitResultSuccessAtom(op, target);
            } else {
                emitBoundarySuccess(boundary, target,
                    boundaryPayload.descriptor());
                emitResultSuccess(op, target,
                    (RuntimeDescriptor) op.resultType());
            }
        }

        private void emitMemberRead(SemanticOp op) {
            KindPayload.MemberReadPayload payload = (KindPayload.MemberReadPayload) op.payload();
            emitStart(op);
            String target = slot((ValueId) op.result());
            out.append(target).append(" = __member(").append(slot(payload.table()))
                .append(", ").append(luaString(payload.key())).append(", ").append(luaString(originOf(op))).append(")\n");
            SemanticOp boundary = boundaryChildOf(op);
            // The read-side variant materialization: the raw read's
            // declared descriptor decides whether an int-variant slot
            // value becomes a carrier (a number-typed read position) and
            // a number-variant slot value becomes a carrier (its slot
            // mark) — the closed value model's admitted variant. A
            // missing-capable read carries its contextual inner
            // descriptor on the consuming OPTIONAL_READ (the raw read's
            // own result type is the internal-missing marker), so the
            // envelope's present branch keeps the admitted variant too.
            SemanticOp optionalRead = optionalReadOf((ValueId) op.result());
            RuntimeDescriptor readDescriptor = boundary != null
                ? ((KindPayload.BoundaryPayload) boundary.payload()).descriptor()
                : (optionalRead != null
                    ? ((KindPayload.OptionalReadPayload) optionalRead.payload())
                        .descriptor()
                    : (op.resultType() instanceof RuntimeDescriptor descriptor
                        ? descriptor : null));
            out.append(target).append(" = __readVar(").append(slot(payload.table()))
                .append(", ").append(luaString(payload.key())).append(", ")
                .append(target).append(", ")
                .append(readDescriptor != null
                    && isNumberKind(staticKind(readDescriptor)) ? "true" : "false")
                .append(")\n");
            if (boundary != null) {

                emitBoundaryCheckStartAtom(boundary, target);
                emitBoundaryCheckBlock(op, boundary, target);
                // The deferred composite read's SUCCESS atom renders
                // the value's own kind (the pass-through left a
                // possibly wrong-kind value in place; the oracle's
                // atomOf uses the value's own kind too), and the op's
                // own result SUCCESS renders the same value-aware atom
                // (the read's internal result kind is not the value).
                emitBoundarySuccessTail(op, boundary, target);
                return;
            }
            // The OPTIONAL_READ envelope shape: the raw read publishes the
            // internal missing or the present value (present null included)
            // and its SUCCESS atom renders the actual value kind —
            // missing → "missing", null → "null", else the actual-kind
            // atom, exactly the oracle's publish (a wrong-kind present
            // value atomizes as its own kind, never the declared kind).
            RuntimeDescriptor inner = optionalRead == null
                ? null
                : ((KindPayload.OptionalReadPayload) optionalRead.payload()).descriptor();
            out.append("__ev(").append(luaString(opKey(op.opId())))
                .append(", \"SUCCESS\", ").append(luaString(op.kind().name()))
                .append(", ").append(luaString(op.contract().canonicalDigest()))
                .append(", ").append(luaString(parentKey(op.origin().parentOpId())))
                .append(", {}, __rawAtom(")
                .append(luaString(inner == null ? "ref" : "nullable:" + staticKind(inner)))
                .append(", ").append(target).append("), nil)\n");
        }

        /**
         * OPTIONAL_READ: the internal missing pre-maps to language null
         * before the present branch is validated (the closed table's
         * optional-read rule); the CONTEXTUAL_TABLE_READ boundary child
         * validates the pre-mapped result.
         */
        private void emitOptionalRead(SemanticOp op) {
            KindPayload.OptionalReadPayload payload =
                (KindPayload.OptionalReadPayload) op.payload();
            if (payload.value() == null) {
                emitStart(op);
            } else {
                // Custom START: the raw operand atom renders the actual
                // value kind (a wrong-kind present value atomizes as its
                // own kind, exactly the oracle's publish).
                out.append("__ev(").append(luaString(opKey(op.opId())))
                    .append(", \"START\", ").append(luaString(op.kind().name()))
                    .append(", ").append(luaString(op.contract().canonicalDigest()))
                    .append(", ").append(luaString(parentKey(op.origin().parentOpId())))
                    .append(", {__rawAtom(")
                    .append(luaString("nullable:" + staticKind(payload.descriptor())))
                    .append(", ").append(slot(payload.value()))
                    .append(")}, nil, nil)\n");
            }
            String target = slot((ValueId) op.result());
            if (payload.value() == null) {
                out.append(target).append(" = __UNDEFINED\n");
            } else {
                String source = slot(payload.value());
                out.append("if ").append(source).append(" == __MISSING then\n");
                out.append("  ").append(target).append(" = __UNDEFINED\n");
                out.append("else\n");
                out.append("  ").append(target).append(" = ").append(source).append("\n");
                out.append("end\n");
            }
            SemanticOp boundary = boundaryChildOf(op);
            if (boundary != null) {
                KindPayload.BoundaryPayload boundaryPayload =
                    (KindPayload.BoundaryPayload) boundary.payload();
                // Custom boundary START: the input atom renders the
                // actual value kind (identical for a passing value,
                // actual-kind for a wrong-kind present value).
                out.append("__ev(").append(luaString(opKey(boundary.opId())))
                    .append(", \"START\", \"BOUNDARY\", ")
                    .append(luaString(boundary.contract().canonicalDigest())).append(", ")
                    .append(luaString(parentKey(boundary.origin().parentOpId())))
                    .append(", {__rawAtom(")
                    .append(luaString(staticKind(boundaryPayload.descriptor())))
                    .append(", ").append(target).append(")}, nil, nil)\n");

                emitBoundaryCheckBlock(op, boundary, target);
                // The op's own result SUCCESS renders the value-aware
                // atom too (the oracle's publish atomizes the value).
                emitBoundarySuccessTail(op, boundary, target);
            } else {
                emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
            }
        }

        /** Whether one boundary descriptor is a function type (nullable unwrapped). */
        private boolean isFunctionDescriptor(RuntimeDescriptor descriptor) {
            RuntimeDescriptor inner = descriptor instanceof RuntimeDescriptor.Nullable nullable
                ? nullable.inner() : descriptor;
            return inner instanceof RuntimeDescriptor.Func;
        }

        /** Whether one boundary descriptor is an array type (nullable unwrapped). */
        private boolean isArrayDescriptor(RuntimeDescriptor descriptor) {
            RuntimeDescriptor inner = descriptor instanceof RuntimeDescriptor.Nullable nullable
                ? nullable.inner() : descriptor;
            return inner instanceof RuntimeDescriptor.Array;
        }

        private boolean defersContextualCheck(RuntimeDescriptor descriptor) {
            // Composite reads defer their shape check to the consuming declared cell.
            return isFunctionDescriptor(descriptor) || isArrayDescriptor(descriptor);
        }


        /**
         * HAS_FIELD: the presence boolean over one checked receiver key —
         * the member-read helper's present/absent split (present null
         * included is present; the class-instance half reads the
         * presence map of the E5 instances).
         */
        private void emitHasField(SemanticOp op) {
            KindPayload.HasFieldPayload payload =
                (KindPayload.HasFieldPayload) op.payload();
            emitStart(op);
            String target = slot((ValueId) op.result());
            if (isHostClassReceiver(op)) {

                out.append(target).append(" = (")
                    .append(slot(payload.receiver())).append("[")
                    .append(luaString(payload.key())).append("] ~= nil)\n");
                emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
                return;
            }
            out.append("do local value=").append(slot(payload.receiver()))
                .append("; local key=").append(payload.dynamicKey() == null ? luaString(payload.key()) : slot(payload.dynamicKey()))
                .append("\n  if value[__dealCarrierKeys.d] then ").append(target).append(" = key=='name' or key=='message'\n")
                .append("  elseif value[__dealCarrierKeys.c] then ").append(target).append(" = value[__dealCarrierKeys.p][key] == true\n")
                .append("  else local keys=value[__dealCarrierKeys.keys]; ").append(target)
                .append(" = (keys ~= nil and keys[key] == true) or rawget(value,key) ~= nil end\nend\n");
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        private boolean isHostClassReceiver(SemanticOp op) {
            RuntimeDescriptor descriptor = null;
            if (!op.operandTypes().isEmpty()) {
                descriptor = op.operandTypes().get(0);
            } else if (op.payload() instanceof KindPayload.HasFieldPayload payload) {
                for (SemanticOp producer : opsById.values()) {
                    if (payload.receiver().equals(producer.result())
                            && producer.resultType() instanceof RuntimeDescriptor
                                produced) {
                        descriptor = produced;
                        break;
                    }
                }
            }
            if (descriptor instanceof RuntimeDescriptor.Nullable nullable) {
                descriptor = nullable.inner();
            }
            return descriptor instanceof RuntimeDescriptor.Class classDescriptor
                && isHostClass(classDescriptor.classId());
        }

        // =====================================================================
        // The class field ops (CLASSES step 8, E5): FIELD_READ is
        // presence-aware (missing → the OPTIONAL_FIELD_READ boundary's
        // pre-mapped language null; present null stays distinguishable
        // through the instance's presence map); FIELD_WRITE/FIELD_DELETE
        // are commit ops consuming the ASSIGN/DELETE chain's resolved
        // receiver and stored value — exactly one mutation, never a
        // re-evaluated source expression.
        // =====================================================================

        private void emitFieldRead(SemanticOp op) {
            KindPayload.FieldReadPayload payload =
                (KindPayload.FieldReadPayload) op.payload();
            emitStart(op);
            String target = slot((ValueId) op.result());
            SemanticOp receiverBoundary =
                boundaryChildOfKind(op, BoundaryKind.UNTYPED_CLASS_INPUT);
            emitFieldBoundaryCheck(op, receiverBoundary, slot(payload.classValue()));
            out.append("__instT = __chkB\n");
            if (ClassId.ERROR.equals(payload.classId())) {

                out.append("__rvT = __instT.")
                    .append(errorCarrierField(op, payload.field())).append("\n");
            } else if (isHostClass(payload.classId())) {

                out.append("__rvT = __instT[").append(luaString(payload.field()))
                    .append("]\n");
                out.append("if __rvT == nil or __rvT == __MISSING then __rvT = __UNDEFINED "
                    + "elseif __rvT == __NULL or __rvT == __rt.__NULL then __rvT = nil end\n");
            } else {
                // The presence-aware read: missing → nil before the boundary;
                // present (present null included) → the stored value.
                out.append("__rvT = __UNDEFINED\n");
                out.append("if __instT[__dealCarrierKeys.p][").append(luaString(payload.field()))
                    .append("] then\n");
                out.append("  __rvT = __instT[__dealCarrierKeys.f][").append(luaString(payload.field()))
                    .append("]\n");
                out.append("  if __rvT == __NULL then __rvT = nil end\n");
                out.append("end\n");
            }
            SemanticOp fieldBoundary =
                boundaryChildOfKind(op, BoundaryKind.OPTIONAL_FIELD_READ);
            emitFieldBoundaryCheck(op, fieldBoundary, "__rvT");
            out.append(target).append(" = __chkB\n");
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        private void emitFieldWrite(SemanticOp op) {
            KindPayload.FieldWritePayload payload =
                (KindPayload.FieldWritePayload) op.payload();
            emitStart(op);
            SemanticOp receiverBoundary =
                boundaryChildOfKind(op, BoundaryKind.UNTYPED_CLASS_INPUT);
            emitFieldBoundaryCheck(op, receiverBoundary, slot(payload.classValue()));
            out.append("__instT = __chkB\n");
            SemanticOp fieldBoundary =
                boundaryChildOfKind(op, BoundaryKind.CLASS_FIELD_ASSIGNMENT);
            emitFieldBoundaryCheck(op, fieldBoundary, slot(payload.value()));
            if (ClassId.ERROR.equals(payload.classId())) {
                // The builtin Error field write commits into the carrier's
                // own field (K13 item 6): the field boundary already ran the
                // declared string descriptor, so the committed value is the
                // written string. A committed message write invalidates the
                // carrier's generated-message provenance (LL4): the carrier
                // may still spell generated descriptor fields, but the text
                // the program wrote is authored and the lane frames it
                // verbatim — writing through an alias edits the same table,
                // so the invalidation covers every alias too.
                out.append("__instT.")
                    .append(errorCarrierField(op, payload.field()))
                    .append(" = __chkB\n");
                if ("message".equals(payload.field())) {
                    out.append("__instT.gm = nil\n");
                }
            } else if (isHostClass(payload.classId())) {

                out.append("__instT[").append(luaString(payload.field()))
                    .append("] = (__chkB == nil) and __rt.__NULL or __chkB\n");
            } else {
                out.append("__instT[__dealCarrierKeys.f][").append(luaString(payload.field()))
                    .append("] = (__chkB == nil) and __NULL or __chkB\n");
                out.append("__instT[__dealCarrierKeys.p][").append(luaString(payload.field()))
                    .append("] = true\n");
            }
            emitPlainSuccess(op);
        }

        private void emitFieldDelete(SemanticOp op) {
            KindPayload.FieldDeletePayload payload =
                (KindPayload.FieldDeletePayload) op.payload();
            emitStart(op);
            if (ClassId.ERROR.equals(payload.classId())) {
                // A builtin Error field delete never reaches the IR: every
                // builtin Error field is required-present, and the checker
                // rejects {@code delete e.f} with E4004 — the arm stays a
                // fail-closed producer defect (K13 item 8).
                throw rejectedOp(op, "FIELD_DELETE " + op.opId()
                    + " targets the builtin Error field '" + payload.field()
                    + "': every builtin Error field is required-present and the"
                    + " checker rejects the delete with E4004 — a fail-closed"
                    + " producer defect, never emitted");
            }
            SemanticOp receiverBoundary =
                boundaryChildOfKind(op, BoundaryKind.UNTYPED_CLASS_INPUT);
            emitFieldBoundaryCheck(op, receiverBoundary, slot(payload.classValue()));
            if (isHostClass(payload.classId())) {

                out.append("__chkB[").append(luaString(payload.field()))
                    .append("] = nil\n");
                emitPlainSuccess(op);
                return;
            }
            out.append("__chkB[__dealCarrierKeys.p][").append(luaString(payload.field()))
                .append("] = nil\n");
            out.append("__chkB[__dealCarrierKeys.f][").append(luaString(payload.field()))
                .append("] = nil\n");
            emitPlainSuccess(op);
        }

        /**
         * The builtin Error carrier's field name for one declared field
         * (K13 item 6): {@code code} maps to the carrier's {@code code}
         * slot and {@code message} to its {@code m} slot; any other name is
         * a fail-closed producer defect (the declared field set is exactly
         * those two).
         */
        private static String errorCarrierField(SemanticOp op, String field) {
            return switch (field) {
                case "name" -> "name";
                case "message" -> "m";
                default -> throw rejectedOp(op, op.kind() + " " + op.opId()
                    + " names the builtin Error field '" + field + "': the builtin"
                    + " class declares exactly name and message — a fail-closed"
                    + " producer defect, never emitted");
            };
        }

        /**
         * One field-op boundary child: the START carries the input's
         * actual runtime atom (the raw atom — a null receiver renders
         * "null", never a heap index), the check runs, and the terminal
         * is the boundary SUCCESS with its published value or the two
         * FAILURE events (boundary then owner) with the boundary's own
         * origin.
         */
        private void emitFieldBoundaryCheck(SemanticOp owner, SemanticOp boundary,
                                            String inputExpr) {
            KindPayload.BoundaryPayload payload =
                (KindPayload.BoundaryPayload) boundary.payload();
            emitBoundaryStartAtom(boundary, "__rawAtom("
                + luaString(staticKind(payload.descriptor())) + ", " + inputExpr + ")");
            emitBoundaryAdmission(owner, boundary, inputExpr, "__chkB");
            emitBoundarySuccess(boundary, "__chkB", payload.descriptor());
        }

        private void emitMemberWrite(SemanticOp op) {
            KindPayload.MemberWritePayload payload =
                (KindPayload.MemberWritePayload) op.payload();
            emitStart(op);
            out.append("if ").append(slot(payload.table())).append("[__dealCarrierKeys.recordDescriptor] == 'string' then __factories.__checkRecordValue(")
                .append(slot(payload.value())).append(", ").append(luaString(originOf(op))).append(") end\n");
            out.append(slot(payload.table())).append("[")
                .append(luaString(payload.key())).append("] = ")
                .append(slot(payload.value())).append("\n");
            out.append("__orderAdd(").append(slot(payload.table())).append(", ")
                .append(luaString(payload.key())).append(")\n");
            out.append("__numKey(").append(slot(payload.table())).append(", ")
                .append(luaString(payload.key())).append(", ")
                .append(slot(payload.value())).append(", ")
                .append(isNumberKind(producerKind(payload.value())) ? "true" : "false")
                .append(")\n");
            emitPlainSuccess(op);
        }

        private void emitMemberDelete(SemanticOp op) {
            KindPayload.MemberDeletePayload payload =
                (KindPayload.MemberDeletePayload) op.payload();
            emitStart(op);
            out.append(slot(payload.table())).append("[")
                .append(luaString(payload.key())).append("] = nil\n");
            out.append("__orderRemove(").append(slot(payload.table())).append(", ")
                .append(luaString(payload.key())).append(")\n");
            emitPlainSuccess(op);
        }

        private void emitNormalize(SemanticOp op) {
            KindPayload.IndexNormalizePayload payload =
                (KindPayload.IndexNormalizePayload) op.payload();
            emitStart(op);
            String target = slot((ValueId) op.result());
            switch (payload.mode()) {
                case ARRAY_READ, ARRAY_WRITE -> {
                    boolean write = payload.mode() == deal.semantic.ir.IndexMode.ARRAY_WRITE;
                    // The normalized index/length are numeric views: a
                    // runtime number carrier (the value model's variant
                    // representation) unwraps, a plain number passes
                    // through.
                    out.append(target).append(" = {slot = \"a\", i = __num(")
                        .append(slot(payload.rawKey())).append("), n = __num(")
                        .append(slot(payload.currentLength())).append("), a = ")
                        .append(write).append("}\n");
                }
                case TABLE_READ, TABLE_WRITE ->
                    out.append(target).append(" = {slot = \"t\", k = __num(")
                        .append(slot(payload.rawKey())).append(")}\n");
            }
            out.append("__normalizeEvent(")
                .append(luaString(opKey(op.opId()))).append(", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId()))).append(", ")
                .append(target).append(")\n");
        }

        private void emitIndexRead(SemanticOp op) {
            KindPayload.IndexReadPayload payload = (KindPayload.IndexReadPayload) op.payload();
            SemanticOp boundary = opsById.get(payload.elementBoundaryOpId());
            RuntimeDescriptor descriptor =
                ((KindPayload.BoundaryPayload) boundary.payload()).descriptor();
            boolean nullable = descriptor instanceof RuntimeDescriptor.Nullable;
            RuntimeDescriptor inner = nullable
                ? ((RuntimeDescriptor.Nullable) descriptor).inner() : descriptor;
            emitSlotOperandStart(op);
            if (!op.operandTypes().isEmpty()
                    && op.operandTypes().get(0) instanceof RuntimeDescriptor.Table) {
                // The dynamic-key computed table read (the shared
                // dynamic-key read seam): the normalized slot carries the
                // evaluated string key; __member resolves the same
                // missing-aware entry the static member read does, and the
                // op's CONTEXTUAL_TABLE_READ boundary child runs the
                // identical admission (deferred for composite descriptors)
                // as the literal spelling.
                String tableTarget = slot((ValueId) op.result());
                out.append(tableTarget).append(" = __member(")
                    .append(slot(payload.container())).append(", ")
                    .append(slot(payload.slot())).append(".k, ").append(luaString(originOf(op))).append(")\n");
                out.append(tableTarget).append(" = __readVar(")
                    .append(slot(payload.container())).append(", ")
                    .append(slot(payload.slot())).append(".k, ")
                    .append(tableTarget).append(", ")
                    .append(isNumberKind(staticKind(descriptor)) ? "true" : "false")
                    .append(")\n");
                emitBoundaryCheckStartAtom(boundary, tableTarget);
                emitBoundaryCheckBlock(op, boundary, tableTarget);
                emitBoundarySuccessTail(op, boundary, tableTarget);
                return;
            }
            String target = slot((ValueId) op.result());
            out.append(target).append(" = __arrayRead(")
                .append(luaString(opKey(op.opId()))).append(", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId()))).append(", ")
                .append(luaString(opKey(boundary.opId()))).append(", ")
                .append(luaString(boundary.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(boundary.origin().parentOpId()))).append(", ")
                .append(luaString(descriptorText(descriptor))).append(", ")
                .append(luaString(staticKind(inner))).append(", ")
                .append(slot(payload.container())).append(", ")
                .append(slot(payload.slot())).append(", ")
                .append(nullable ? "true" : "false").append(", ")
                .append(isNumberKind(staticKind(inner)) ? "true" : "false")
                .append(", ")
                .append(luaString(originOf(op))).append(")\n");
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        private void emitIndexWrite(SemanticOp op) {
            KindPayload.IndexWritePayload payload =
                (KindPayload.IndexWritePayload) op.payload();
            emitStart(op);
            String container = slot(payload.container());
            String slotName = slot(payload.slot());
            String value = slot(payload.value());
            String numberWriteFlag = isNumberKind(producerKind(payload.value()))
                ? "true" : "false";
            out.append("if ").append(slotName).append(".slot == \"a\" then\n");
            out.append("  if ").append(slotName).append(".i == ").append(slotName)
                .append(".n then\n");
            out.append("    ").append(container).append("[__dealCarrierKeys.n] = ").append(container)
                .append("[__dealCarrierKeys.n] + 1\n");
            out.append("  end\n");
            out.append("  ").append(container).append("[").append(slotName)
                .append(".i + 1] = ").append(value)
                .append(" == nil and __NULL or ").append(value).append("\n");
            out.append("  __numKey(").append(container).append(", ").append(slotName)
                .append(".i + 1, ").append(value).append(", ").append(numberWriteFlag)
                .append(")\n");
            out.append("else\n");
            out.append("  if ").append(container).append("[__dealCarrierKeys.recordDescriptor] == 'string' then __factories.__checkRecordValue(")
                .append(value).append(", ").append(luaString(originOf(op))).append(") end\n");
            out.append("  ").append(container).append("[").append(slotName)
                .append(".k] = ").append(value).append("\n");
            out.append("  __orderAdd(").append(container).append(", ").append(slotName)
                .append(".k)\n");
            out.append("  __numKey(").append(container).append(", ").append(slotName)
                .append(".k, ").append(value).append(", ").append(numberWriteFlag)
                .append(")\n");
            out.append("end\n");
            emitPlainSuccess(op);
        }

        private void emitIndexDelete(SemanticOp op) {
            KindPayload.IndexDeletePayload payload =
                (KindPayload.IndexDeletePayload) op.payload();
            emitStart(op);
            String container = slot(payload.container());
            String slotName = slot(payload.slot());
            out.append("if ").append(slotName).append(".slot == \"a\" then\n");
            out.append("  if ").append(slotName).append(".i < ").append(container)
                .append("[__dealCarrierKeys.n] then\n");
            out.append("    ").append(container).append("[").append(slotName)
                .append(".i + 1] = nil\n");
            out.append("  end\n");
            out.append("else\n");
            out.append("  ").append(container).append("[").append(slotName)
                .append(".k] = nil\n");
            out.append("  __orderRemove(").append(container).append(", ")
                .append(slotName).append(".k)\n");
            out.append("end\n");
            emitPlainSuccess(op);
        }

        /**
         * A free BOUNDARY op: the prelude check over the payload input,
         * run under the boundary's own origin with the boundary's own
         * single FAILURE terminal — the parented arms' contract (no owner
         * terminal exists for an unparented boundary); the success
         * terminal is unchanged.
         */
        private void emitFreeBoundary(SemanticOp op) {
            KindPayload.BoundaryPayload payload = (KindPayload.BoundaryPayload) op.payload();
            out.append("__ev(").append(luaString(opKey(op.opId())))
                .append(", \"START\", \"BOUNDARY\", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId())))
                .append(", {}, nil, nil)\n");
            out.append("__okB, __chk = pcall(__bcheck, ")
                .append(bcheckArgs(payload.descriptor(), slot(payload.input())))
                .append(")\n");
            out.append("if not __okB then\n");
            if (payload.kind() == BoundaryKind.ASSERTION) {
                out.append("  local __rejected = __chk\n  __chk = __arm(\"TYPED_BOUNDARY_KIND\", {kind = ")
                    .append(luaString(deal.semantic.ir.FailureProjections.kindText(payload.descriptor())))
                    .append("}, ").append(luaString(originOf(op))).append(", ")
                    .append(luaString(deal.semantic.ir.FailureProjections.kindToken(payload.descriptor())))
                    .append(", __typedBoundaryKind(\"\", ").append(slot(payload.input()))
                    .append("))\n");
                out.append("  if type(__rejected) == \"table\" then for _, key in ipairs({\"validationPath\",\"validationPathDepth\",\"validationPathTruncated\",\"validationMissingField\",\"unicodeByteOffset\",\"unicodeConstraint\"}) do __chk[key] = rawget(__rejected, key) end end\n");
            }
            out.append("  __chk.o = ").append(luaString(originOf(op))).append("\n");
            emitFailureEvent(op.opId(), "BOUNDARY", op, "__errtext(__chk)");
            out.append("  error(__chk, 0)\n");
            out.append("end\n");
            if (op.result() instanceof ValueId valueId) {
                out.append(slot(valueId)).append(" = __chk\n");
                emitBoundarySuccess(op, slot(valueId), payload.descriptor());
            } else {
                emitBoundarySuccess(op, "__chk", payload.descriptor());
            }
        }

        private void emitBindingAlloc(SemanticOp op) {
            KindPayload.BindingAllocPayload payload =
                (KindPayload.BindingAllocPayload) op.payload();
            emitStart(op);
            if (isCatchBinding(payload.binding())) {

                emitPlainSuccess(op);
                return;
            }
            switch (cellKindOf(payload.binding(), payload.generation())) {
                case DIRECT -> out.append(cell(payload.binding(), payload.generation())).append(" = nil\n");
                case SHARED_CELL -> out.append(cell(payload.binding(), payload.generation())).append(" = {}\n");
            }
            emitPlainSuccess(op);
        }

        private void emitBindingInit(SemanticOp op) {
            KindPayload.BindingInitPayload payload =
                (KindPayload.BindingInitPayload) op.payload();
            emitStart(op);
            BindingCellKind kind = cellKindOf(payload.binding(), payload.generation());
            String valueExpr;
            {
                valueExpr = hasProducer(payload.value())
                    ? slot(payload.value()) : exportPlaceholderCarrier();
            }
            if (kind == BindingCellKind.SHARED_CELL) {
                // In-place publication: the cell table's identity is held
                // by captures and adapters, so the commit writes the cell
                // slot (never a replacement — the oracle's Cell.value
                // mutation).
                out.append(cellSource(payload.binding(), payload.generation()))
                    .append("[1] = ").append(valueExpr).append("\n");
            } else {
                out.append(cellSource(payload.binding(), payload.generation()))
                    .append(" = ").append(valueExpr).append("\n");
            }
            emitPlainSuccess(op);
        }


/**
         * The memoized intrinsic carrier expression of one identity whose
         * registration — the kind's only authority — resolves an intrinsic
         * kind (the residual export-read kind arm's rule), or {@code null}.
         */


        /** The registered intrinsic kind of one value identity, or null. */


        private static String exportPlaceholderCarrier() {
            throw new IllegalStateException("function value has no producing operation");
        }

        /**
         * The memoized carrier accessor of one intrinsic kind: the kind
         * tag and the intrinsic's declared descriptor text and canonical
         * spec text — the only descriptor source (never a call site's or
         * an adapter target's).
         */


        private void emitBindingLoad(SemanticOp op) {
            KindPayload.BindingLoadPayload payload =
                (KindPayload.BindingLoadPayload) op.payload();
            emitStart(op);
            BindingCellKind kind = cellKindOf(payload.binding(), payload.generation());
            out.append(slot((ValueId) op.result())).append(" = ")
                .append(kind == BindingCellKind.SHARED_CELL
                    ? cellSource(payload.binding(), payload.generation()) + "[1]"
                    : cellSource(payload.binding(), payload.generation()))
                .append("\n");
            emitResultSuccess(op, slot((ValueId) op.result()),
                (RuntimeDescriptor) op.resultType());
        }

        private void emitBindingStore(SemanticOp op) {
            KindPayload.BindingStorePayload payload =
                (KindPayload.BindingStorePayload) op.payload();
            emitStart(op);
            BindingCellKind kind = cellKindOf(payload.binding(), payload.generation());
            if (kind == BindingCellKind.SHARED_CELL) {
                // In-place publication: captures and adapters hold the
                // cell table by identity (the oracle's Cell.value
                // mutation — never a replacement).
                out.append(cellSource(payload.binding(), payload.generation()))
                    .append("[1] = ").append(slot(payload.value())).append("\n");
            } else {
                out.append(cellSource(payload.binding(), payload.generation()))
                    .append(" = ").append(slot(payload.value())).append("\n");
            }
            emitPlainSuccess(op);
        }

        private void emitClosureNew(SemanticOp op) {
            KindPayload.ClosureNewPayload payload =
                (KindPayload.ClosureNewPayload) op.payload();
            emitStart(op);
            String target = slot((ValueId) op.result());
            StringBuilder args = new StringBuilder();
            for (BindingGeneration capture : payload.captures()) {
                if (args.length() > 0) {
                    args.append(", ");
                }
                args.append(captureArg(capture));
            }
            out.append(target).append(" = {[__dealCarrierKeys.fn] = ").append(fnFactory(payload.function()))
                .append("(").append(args).append("), [__dealCarrierKeys.sig] = ")
                .append(luaString(descriptorText(payload.signature())))
                .append(", [__dealCarrierKeys.csig] = ")
                .append(luaString(payload.signature().canonicalSpecText()))
                .append(", [__dealCarrierKeys.fid] = ")
                .append(luaString(frameLabel(payload.function()))).append("}\n");
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        /**
         * FUNCTION_ADAPT (E6, D15 creation): a wrapper function value
         * retaining the evaluated source value at creation; the wrapper's
         * invocation (the {@code __fn} protocol) runs the D15 sequence at
         * every call site with the invoking op's origin.
         */
        private void emitFunctionAdapt(SemanticOp op) {
            KindPayload.FunctionAdaptPayload payload =
                (KindPayload.FunctionAdaptPayload) op.payload();
            // The VALUE operand's carrier expression: for the seeded
            // intrinsic identity no slot holds it before this creation, so
            // the START's operand atom and the wrapper's own field read the
            // one carrier expression (never a nil slot read).
            String valueExpr = payload.source() instanceof AdaptSourceRef.Value value
                ? adaptValueExpr(value) : null;
            emitAdaptStart(op, payload, valueExpr);
            String target = slot((ValueId) op.result());
            out.append(target).append(" = {[__dealCarrierKeys.mode] = ");
            switch (payload.mode()) {
                case VALUE -> out.append("0");
            }
            out.append(", __m = ").append(payload.sourceSignature().paramTypes().size())
                .append(", __csrc = ")
                .append(luaString(payload.sourceSignature().canonicalSpecText()))
                .append(", __tp = ").append(targetParameterCells(
                    payload.targetSignature()))
                .append(", [__dealCarrierKeys.sig] = ")
                .append(luaString(descriptorText(payload.targetSignature())))
                .append(", [__dealCarrierKeys.csig] = ")
                .append(luaString(payload.targetSignature().canonicalSpecText()))
                .append(", [__dealCarrierKeys.fid] = nil");
            switch (payload.source()) {
                case AdaptSourceRef.Value ignored ->
                    out.append(", __value = ").append(valueExpr);
            }
            out.append("}\n");
            out.append(target).append("[__dealCarrierKeys.fn] = __adaptInvoke\n");
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        /**
         * The adapter's target-signature parameter cells: one
         * {@code {descriptor text, static kind, canonical text}} triple per
         * declared target parameter, which the D15 invocation protocol
         * checks before the leading-M projection. The ignored trailing
         * parameters of an arity extension are checked exactly like the
         * forwarded leading ones (docs/spec-v1.6.md Function values, calls, and
         * wrappers), so a host invocation of the published adapter value
         * enforces the whole declared target signature.
         */
        private static String targetParameterCells(RuntimeDescriptor.Func target) {
            StringBuilder cells = new StringBuilder("{");
            for (RuntimeDescriptor parameter : target.paramTypes()) {
                cells.append('{')
                    .append(luaString(descriptorText(parameter))).append(", ")
                    .append(luaString(staticKind(parameter))).append(", ")
                    .append(containsFunction(parameter)
                        ? luaString(parameter.canonicalSpecText()) : "nil")
                    .append("},");
            }
            return cells.append('}').toString();
        }

        private String adaptValueExpr(AdaptSourceRef.Value value) {
            String sourceExpr;
            {
                sourceExpr = hasProducer(value.value())
                    ? slot(value.value()) : exportPlaceholderCarrier();
            }
            return sourceExpr;
        }

        /**
         * The FUNCTION_ADAPT START (E6): the VALUE operand's atom is the
         * operand's own carrier expression ({@code valueExpr}) exactly when
         * the op records that operand (the oracle atomizes its operand list).
         */
        private void emitAdaptStart(SemanticOp op,
                KindPayload.FunctionAdaptPayload payload, String valueExpr) {
            out.append("__ev(").append(luaString(opKey(op.opId()))).append(", \"START\", ")
                .append(luaString(op.kind().name())).append(", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId()))).append(", {");
            if (valueExpr != null && !op.operands().isEmpty()) {
                out.append("__atom(")
                    .append(luaString(staticKind(payload.sourceSignature())))
                    .append(", ").append(valueExpr).append(")");
            }
            out.append("}, nil, nil)\n");
        }

        /**
         * RECURSIVE_GROUP_INIT (E8, atomic publication): phase 1
         * allocates every member's SHARED_CELL (a fresh table per
         * execution); phase 2 allocates every member identity into a
         * temporary — the per-member factory invocation over the member's
         * capture cells (the {@code CLOSURE_NEW} wrapper shape carrying
         * the exact signature); phase 3 publishes the member wrappers to
         * the member cells in declaration order in one ordered sequence.
         * The publication writes into the already-allocated cell tables
         * (never a replacement — a sibling's capture holds the cell
         * table by identity), and no member observes a partially
         * initialized group: no member body runs at group execution and
         * every identity is allocated before the first publication.
         */
        private void emitRecursiveGroupInit(SemanticOp op) {
            KindPayload.RecursiveGroupInitPayload payload =
                (KindPayload.RecursiveGroupInitPayload) op.payload();
            emitStart(op);
            if (!isModuleLevelGroup(op)) {
                // A nested group creates its member cells per execution
                // (the escaped-group instance identity). A module-level
                // group's cells were already created at module-init top
                // ({@link #emitModuleLevelGroupCells}), so an earlier
                // declaration's closure captures the identical cell even
                // though this publication op runs later.
                for (BindingId binding : payload.bindings()) {
                    out.append(cell(binding, 0)).append(" = {}\n");
                }
            }
            for (int i = 0; i < payload.functions().size(); i++) {
                FunctionId functionId = payload.functions().get(i);
                LoweredFunction function = functionOf(functionId);
                if (function == null) {
                    throw rejectedOp(op, "group member " + functionId
                        + " has no LoweredFunction record (producer defect)");
                }
                StringBuilder args = new StringBuilder();
                for (BindingGeneration capture : function.captures()) {
                    if (args.length() > 0) {
                        args.append(", ");
                    }
                    args.append(captureArg(capture));
                }
                out.append(groupTemp(op, i)).append(" = {[__dealCarrierKeys.fn] = ")
                    .append(fnFactory(functionId)).append("(").append(args)
                    .append("), [__dealCarrierKeys.sig] = ")
                    .append(luaString(descriptorText(function.descriptor())))
                    .append(", [__dealCarrierKeys.csig] = ")
                    .append(luaString(function.descriptor().canonicalSpecText()))
                    .append(", [__dealCarrierKeys.fid] = ")
                    .append(luaString(frameLabel(functionId))).append("}\n");
            }
            for (int i = 0; i < payload.bindings().size(); i++) {
                out.append(cell(payload.bindings().get(i), 0)).append("[1] = ")
                    .append(groupTemp(op, i)).append("\n");
            }
            emitPlainSuccess(op);
        }

        /** One member identity temporary of the group op (S-table held). */
        private String groupTemp(SemanticOp op, int member) {
            return "S.__gv" + op.opId().id() + "_" + member;
        }

        /**
         * The module-init-top group cells (B4): every module-level
         * recursive group's member cell is created before any module-init
         * op executes, so an earlier declaration's closure captures the
         * cell by identity even when the publishing group op runs later
         * in the same module init — the declaration-order-independent
         * forward reference of docs/spec-v1.6.md §Name resolution
         * (Declaration order) and C1's body
         * coverage. A nested group's cells are still created per
         * execution by its own op ({@link #emitRecursiveGroupInit}).
         */
        private void emitModuleLevelGroupCells(LoweredModuleUnit moduleUnit) {
            if (moduleUnit == null) {
                return;
            }
            for (SemanticOp op : moduleUnit.ops()) {
                if (!isModuleLevelGroup(op)) {
                    continue;
                }
                KindPayload.RecursiveGroupInitPayload group =
                    (KindPayload.RecursiveGroupInitPayload) op.payload();
                for (BindingId binding : group.bindings()) {
                    out.append(cell(binding, 0)).append(" = {}\n");
                }
            }
        }

        private void emitAssign(SemanticOp op) {
            KindPayload.AssignPayload payload = (KindPayload.AssignPayload) op.payload();
            emitStart(op);
            out.append("__okT, __resT = pcall(function()\n");
            for (OpId childId : payload.childOps()) {
                SemanticOp child = opsById.get(childId);
                emitChainOperandProducers(child);
                if (child.kind() == SemanticOpKind.BOUNDARY) {
                    emitChainBoundary(child, (KindPayload.BoundaryPayload) child.payload(),
                        op);
                } else {
                    emitOp(child);
                }
            }
            out.append("end)\n");
            out.append("if not __okT then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resT)");
            out.append("  error(__resT, 0)\n");
            out.append("end\n");
            RuntimeDescriptor committedKind = producerResultType(op.result());
            emitResultSuccess(op, slot((ValueId) op.result()), committedKind);
        }

        /**
         * The static kind of one written value: its producing op's result
         * type (the same producer lookup {@link #producerResultType} uses,
         * ASSIGN/DELETE republishes skipped) — the exact typing rule the
         * oracle and the shared JVM runtime store for the value. Feeds the
         * container's {@code __numKey} mark so the JSON_STRINGIFY walker
         * spells a number-typed slot through the closed decimal spelling.
         */
        private String producerKind(ValueId value) {
            return staticKind(producerResultType(value));
        }

        /** A number-typed static kind (a nullable number included). */
        private static boolean isNumberKind(String kind) {
            return "number".equals(kind) || "nullable:number".equals(kind);
        }

        private void emitDelete(SemanticOp op) {
            KindPayload.DeletePayload payload = (KindPayload.DeletePayload) op.payload();
            emitStart(op);
            out.append("__okT, __resT = pcall(function()\n");
            for (OpId childId : payload.childOps()) {
                SemanticOp child = opsById.get(childId);
                emitChainOperandProducers(child);
                if (child.kind() == SemanticOpKind.BOUNDARY) {
                    emitChainBoundary(child, (KindPayload.BoundaryPayload) child.payload(),
                        op);
                } else {
                    emitOp(child);
                }
            }
            out.append("end)\n");
            out.append("if not __okT then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resT)");
            out.append("  error(__resT, 0)\n");
            out.append("end\n");
            emitPlainSuccess(op);
        }

        /**
         * A-D2 ("each child's operands complete before that child's
         * START"): the child's transitive operand-producing closure is
         * emitted at the child's position inside the chain — the
         * receiver/key/RHS operand effects interleave with the children
         * exactly as the hoisted-operand parity fixtures pin (an
         * operand's nested side-effecting argument completes before the
         * operand call's own effect, and the RHS operand effects run
         * only after the key child completed). The block walk skips
         * these ops (they are registered in the chain-owned set), so
         * each is emitted exactly once, here.
         */
        private void emitChainOperandProducers(SemanticOp child) {
            for (SemanticOp producer : chainOperands.get(unitOwning(child).moduleId()).operandProducersOf(child)) {
                emitOp(producer);
            }
        }

        /** A chain boundary child (bounds check only from its projection, A-D8). */
        private void emitChainBoundary(SemanticOp boundary,
                                       KindPayload.BoundaryPayload payload,
                                       SemanticOp chain) {
            String input = slot(payload.input());
            switch (payload.kind()) {
                case ARRAY_ELEMENT_ASSIGNMENT, ARRAY_ELEMENT_DELETE -> {
                    // __arrayBounds emits the boundary START/terminal events
                    // (the bounds check runs only from this projection); the
                    // delete boundary's input operand is the normalized slot.
                    if (payload.kind() == BoundaryKind.ARRAY_ELEMENT_DELETE
                            && slotEqualsChainSlot(payload.input(), chain)) {
                        out.append("__arrayBoundsSlot(")
                            .append(luaString(opKey(boundary.opId()))).append(", ")
                            .append(luaString(boundary.contract().canonicalDigest()))
                            .append(", ")
                            .append(luaString(parentKey(boundary.origin().parentOpId())))
                            .append(", ").append(chainSlotExpr(chain)).append(", ")
                            .append(chainLengthExpr(chain)).append(", ")
                            .append(payload.kind() == BoundaryKind.ARRAY_ELEMENT_ASSIGNMENT
                                ? "true" : "false").append(", ")
                            .append(luaString(originOf(boundary))).append(")\n");
                    } else {
                    out.append("__arrayBounds(")
                        .append(luaString(opKey(boundary.opId()))).append(", ")
                        .append(luaString(boundary.contract().canonicalDigest()))
                        .append(", ")
                        .append(luaString(parentKey(boundary.origin().parentOpId())))
                        .append(", ").append(input).append(", ")
                        .append(chainSlotExpr(chain)).append(", ")
                        .append(chainLengthExpr(chain)).append(", ")
                        .append(luaString(descriptorText(payload.descriptor()))).append(", ")
                        .append(luaString(staticKind(payload.descriptor()))).append(", ")
                        .append(containsFunction(payload.descriptor())
                            ? luaString(payload.descriptor().canonicalSpecText())
                            : "nil")
                        .append(", ")
                        .append(payload.kind() == BoundaryKind.ARRAY_ELEMENT_ASSIGNMENT
                            ? "true" : "false").append(", ")
                        .append(luaString(originOf(boundary))).append(")\n");
                    }
                }
                default -> {
                    emitBoundaryStart(boundary, input, payload.descriptor());
                    out.append("__okB, __chk = pcall(__bcheck, ")
                        .append(bcheckArgs(payload.descriptor(), input)).append(")\n");
                    out.append("if not __okB then\n");
                    // The cell's own origin (the free boundary's rewrite):
                    // a chain boundary failure carries the boundary's own
                    // source location, never the enclosing chain's.
                    out.append("  __chk.o = ").append(luaString(originOf(boundary)))
                        .append("\n");
                    emitFailureEvent(boundary.opId(), "BOUNDARY", boundary,
                        "__errtext(__chk)");
                    out.append("  error(__chk, 0)\n");
                    out.append("end\n");
                    if (boundary.result() instanceof ValueId result) {
                        // A value-publishing chain boundary (the
                        // refined-operand cell): the admitted value is the
                        // chain's own receiver/key identity, so the check
                        // publishes its own slot and never rewrites the
                        // read's.
                        out.append(slot(result)).append(" = __chk\n");
                    }
                    emitBoundarySuccess(boundary, "__chk", payload.descriptor());
                }
            }
        }

        /** The chain's normalize-slot local (found among its children). */
        private String chainSlotExpr(SemanticOp chain) {
            for (OpId childId : chainChildOps(chain)) {
                SemanticOp child = opsById.get(childId);
                if (child.kind() == SemanticOpKind.INDEX_NORMALIZE
                        && child.result() instanceof ValueId valueId) {
                    return slot(valueId);
                }
            }
            return "nil";
        }

        private String chainLengthExpr(SemanticOp chain) {
            for (OpId childId : chainChildOps(chain)) {
                SemanticOp child = opsById.get(childId);
                if (child.kind() == SemanticOpKind.ARRAY_LENGTH
                        && child.result() instanceof ValueId valueId) {
                    return slot(valueId);
                }
            }
            return "nil";
        }

        /** The single BOUNDARY child parented to the given op, or null. */
        private SemanticOp boundaryChildOf(SemanticOp op) {
            for (SemanticOp candidate : opsById.values()) {
                if (candidate.kind() == SemanticOpKind.BOUNDARY
                        && op.opId().equals(candidate.origin().parentOpId())) {
                    return candidate;
                }
            }
            return null;
        }

        private void emitCall(SemanticOp op) {
            KindPayload.CallPayload payload = (KindPayload.CallPayload) op.payload();

            FunctionExecutionBinding binding = payload.callee()
                    instanceof KindPayload.CallCallee.Dynamic
                ? null : callBinding(op, payload);
            emitStart(op);

            if (binding instanceof FunctionExecutionBinding.HostFunction host) {
                emitHostCall(op, payload, host.hostModuleId(), host.exportName(),
                    true);
                return;
            }
            if (binding instanceof FunctionExecutionBinding.HostFunctionValue hostValue) {
                emitHostValueCall(op, payload, hostValue);
                return;
            }


            for (OpId boundaryId : payload.parameterBoundaryOpIds()) {
                SemanticOp boundary = opsById.get(boundaryId);
                KindPayload.BoundaryPayload boundaryPayload =
                    (KindPayload.BoundaryPayload) boundary.payload();
                emitBoundaryStart(boundary, slot(boundaryPayload.input()),
                    boundaryPayload.descriptor());
                // The cell runs under the recorded call origin: a failing
                // declared parameter reports the callee's parameter
                // declaration (the pinned corpus span), and the boundary
                // and the CALL each publish their own FAILURE terminal
                // (the oracle's exact sequence).
                emitBoundaryAdmission(op, boundary, slot(boundaryPayload.input()), "__chk");
                emitBoundarySuccess(boundary, "__chk", boundaryPayload.descriptor());
                // The admitted value is the one the callee observes: the
                // boundary cell's result (the int cell's -0 normalization
                // included) replaces the raw operand in its own slot,
                // because the invocation binds its arguments from those
                // slots. The operand's evaluation order and side effects
                // are unchanged; only the checked representation is
                // published to the callee.
                out.append(slot(boundaryPayload.input())).append(" = __chk\n");
            }
            if (payload.callee() instanceof KindPayload.CallCallee.Dynamic dynamic) {

                emitDynamicCall(op, payload, dynamic);
                String dynamicResult = slot((ValueId) op.result());
                out.append(dynamicResult).append(" = __resT\n");
                emitResultSuccess(op, dynamicResult,
                    (RuntimeDescriptor) op.resultType());
                return;
            }
            switch (binding) {
                case FunctionExecutionBinding.LoweredBody body -> {
                    FunctionId callee = body.functionId();
                    String savedState = emitInvocationStateSave(callee, op.opId());
                    out.append("__okT, __resT = pcall(");
                    if (payload.callee()
                            instanceof KindPayload.CallCallee.Indirect indirect) {
                        // The value-carried invocation (a body with
                        // creation-site captures): the closure value the
                        // binding holds runs its own invoker, whose
                        // captured cells are the ones its creation
                        // published — never a call-site re-resolution of
                        // a per-iteration incarnation.
                        out.append("__unfn(").append(slot(indirect.callee()))
                            .append(")");
                    } else {
                        out.append(fnFactory(callee)).append("(");
                        LoweredFunction calleeFunction = functionOf(callee);
                        List<BindingGeneration> captures = calleeFunction == null
                            ? List.of() : calleeFunction.captures();
                        for (int i = 0; i < captures.size(); i++) {
                            if (i > 0) {
                                out.append(", ");
                            }
                            out.append(captureArg(captures.get(i)));
                        }
                        out.append(")");
                    }
                    for (int i = 0; i < payload.parameterBoundaryOpIds().size(); i++) {
                        out.append(", ");
                        SemanticOp boundary =
                            opsById.get(payload.parameterBoundaryOpIds().get(i));
                        out.append(slot(((KindPayload.BoundaryPayload) boundary.payload())
                            .input()));
                    }
                    out.append(")\n");
                    emitInvocationStateRestore(callee, savedState);
                    out.append("if not __okT then\n");
                    emitFailureEvent(op.opId(), op.kind().name(), op,
                        "__errtext(__resT)");
                    out.append("  error(__resT, 0)\n");
                    out.append("end\n");
                }
                case FunctionExecutionBinding.AdapterBinding adapter -> {

                    String adapterSlot =
                        slot((ValueId) opsById.get(adapter.adaptOpId()).result());
                    StringBuilder args = new StringBuilder();
                    for (OpId boundaryId : payload.parameterBoundaryOpIds()) {
                        if (args.length() > 0) {
                            args.append(", ");
                        }
                        SemanticOp boundary = opsById.get(boundaryId);
                        args.append(slot(((KindPayload.BoundaryPayload) boundary.payload())
                            .input()));
                    }
                    out.append("__okT, __resT = pcall(").append(adapterSlot)
                        .append("[__dealCarrierKeys.fn], ").append(adapterSlot).append(", ")
                        .append(luaString(originOf(op)));
                    if (args.length() > 0) {
                        out.append(", ").append(args);
                    }
                    out.append(")\n");
                    out.append("if not __okT then\n");
                    emitFailureEvent(op.opId(), op.kind().name(), op,
                        "__errtext(__resT)");
                    out.append("  error(__resT, 0)\n");
                    out.append("end\n");
                }
                case FunctionExecutionBinding.ExternalFunction external ->
                    emitExternalCall(op, payload, external);
                default -> throw rejectedOp(op, "CALL " + op.opId()
                    + " resolves a binding outside the statically-resolved slice: "
                    + binding);
            }
            out.append(slot((ValueId) op.result())).append(" = __resT\n");
            emitResultSuccess(op, slot((ValueId) op.result()),
                (RuntimeDescriptor) op.resultType());
        }

        private void emitExternalCall(SemanticOp op, KindPayload.CallPayload payload,
                                      FunctionExecutionBinding.ExternalFunction external) {
            if (external.executionOwner()
                    != deal.semantic.ir.ExternalExecutionOwner.SHARED_BODY) {
                throw rejectedOp(op, "CALL " + op.opId()
                    + " resolves the external binding " + external.moduleId() + "."
                    + external.exportName() + " with execution owner "
                    + external.executionOwner() + " (a RETAINED_ABI external has no"
                    + " production emission arm — producer defect)");
            }
            LoweredModuleUnit calleeUnit = units.get(external.moduleId());
            if (calleeUnit == null) {
                throw rejectedOp(op, "CALL " + op.opId()
                    + " resolves the external callee module " + external.moduleId()
                    + " outside the session's closure (producer defect)");
            }
            SemanticOp entry = resolveExternalEntry(op, payload, external, calleeUnit);
            KindPayload.ExternalEntryPayload entryPayload =
                (KindPayload.ExternalEntryPayload) entry.payload();
            LoweredFunction calleeFunction =
                calleeUnit.functions().get(entryPayload.function());
            if (calleeFunction == null) {
                throw rejectedOp(entry, "EXTERNAL_ENTRY " + entry.opId()
                    + " resolves the missing lowered function "
                    + entryPayload.function().id() + " (producer defect)");
            }
            String calleePath = calleeUnit.moduleId().path();
            emitModulePush();
            out.append("__module = ").append(luaString(calleePath)).append("\n");
            if (trace) {
                // The entry record's START parented to the triggering
                // caller CALL (the oracle's emitStartParented): no inputs
                // (the entry runs no parameter boundaries).
                out.append("__ev(").append(luaString(opKey(entry.opId())))
                    .append(", \"START\", \"EXTERNAL_ENTRY\", ")
                    .append(luaString(entry.contract().canonicalDigest()))
                    .append(", ").append(luaString(opKey(op.opId())))
                    .append(", {}, nil, nil)\n");
            }
            String savedState = emitInvocationStateSave(entryPayload.function(),
                op.opId());
            out.append("__okT, __resT = pcall(")
                .append(fnFactory(entryPayload.function())).append("(");
            List<BindingGeneration> captures = calleeFunction.captures();
            for (int i = 0; i < captures.size(); i++) {
                if (i > 0) {
                    out.append(", ");
                }
                out.append(captureArg(captures.get(i)));
            }
            out.append(")");
            for (OpId boundaryId : payload.parameterBoundaryOpIds()) {
                SemanticOp boundary = opsById.get(boundaryId);
                out.append(", ").append(slot(
                    ((KindPayload.BoundaryPayload) boundary.payload()).input()));
            }
            out.append(")\n");
            emitInvocationStateRestore(entryPayload.function(), savedState);
            out.append("if not __okT then\n");
            if (trace) {
                // The entry record's FAILURE under the callee module,
                // parented to the caller CALL (the oracle's
                // emitFailureParented).
                out.append("  __ev(").append(luaString(opKey(entry.opId())))
                    .append(", \"FAILURE\", \"EXTERNAL_ENTRY\", ")
                    .append(luaString(entry.contract().canonicalDigest()))
                    .append(", ").append(luaString(opKey(op.opId())))
                    .append(", {}, nil, __errtext(__resT))\n");
            }
            // Restore the caller's module before the caller's own
            // terminal: the entry events above carry the callee's module,
            // the caller's CALL FAILURE carries the caller's (the oracle's
            // own tagging).
            emitModulePop();
            if (trace) {
                emitFailureEvent(op.opId(), op.kind().name(), op,
                    "__errtext(__resT)");
            }
            out.append("  error(__resT, 0)\n");
            out.append("end\n");
            if (trace) {
                out.append("__ev(").append(luaString(opKey(entry.opId())))
                    .append(", \"SUCCESS\", \"EXTERNAL_ENTRY\", ")
                    .append(luaString(entry.contract().canonicalDigest()))
                    .append(", ").append(luaString(opKey(op.opId())))
                    .append(", {}, __atom(")
                    .append(luaString(staticKind(entryPayload.signature().returnType())))
                    .append(", __resT), nil)\n");
            }
            emitModulePop();
        }

        /**
         * The synchronous invocation's private-state save, or {@code null}
         * when the callee body has no private state. The frame it pushes
         * carries the previous active marker and the saved state; the
         * matching restore is <em>unconditional</em> (like the async body
         * task's): the enclosing invocation may have been started by a
         * route this call site cannot name at compile time (a dynamic
         * dispatch of an escaped carrier, an entry of another unit), so
         * the active marker cannot gate the restore — the copied values
         * are the enclosing invocation's private state whatever started
         * it. The marker itself is still maintained so a re-entrant
         * invocation leaves it in place and only the outermost clears it.
         */
        private String emitInvocationStateSave(FunctionId callee, OpId invocation) {
            return emitInvocationStateSave(callee, invocation, "");
        }

        /**
         * The matching unconditional restore and pop, on every success and
         * failure path: the body's own slots and cell references return to
         * the enclosing invocation's state whichever route started it.
         */
        private void emitInvocationStateRestore(FunctionId callee, String frame) {
            emitInvocationStateRestore(callee, frame, "");
        }

        /**
         * The synchronous or async body-task invocation's private-state save.
         * The frame it pushes is restored <em>unconditionally</em> by {@link
         * #emitInvocationStateRestore(FunctionId, String, String)}, in both
         * arms. An async task's body executes at the enclosing invocation's
         * drain, and that enclosing invocation may have been started by a
         * callee this arm cannot name at compile time (a dynamic-dispatch
         * body task) or by an entry of another unit, so the active marker
         * cannot gate the restore — the copied values are the enclosing
         * invocation's private state whatever started it. The marker itself
         * is still maintained, so a re-entrant invocation leaves it in place
         * and only the outermost clears it.
         */
        private String emitInvocationStateSave(FunctionId callee, OpId invocation,
                                               String pad) {
            List<String> keys = bodyStateKeys(callee);
            if (keys.isEmpty()) {
                return null;
            }
            long functionId = callee.id();
            out.append(pad).append("__svStack[#__svStack + 1] = {__bodyActive[")
                .append(functionId).append("]}\n");
            // The frame's slots are filled in bounded chunks: one
            // multi-assignment carrying every key of a large body would
            // exceed LuaJIT's per-statement variable-name and
            // expression-complexity limits (the bytes corpus' allocation
            // and closure fixtures carry hundreds of slots per body).
            for (int start = 0; start < keys.size(); start += STATE_CHUNK) {
                int end = Math.min(start + STATE_CHUNK, keys.size());
                StringBuilder targets = new StringBuilder();
                StringBuilder values = new StringBuilder();
                for (int i = start; i < end; i++) {
                    if (i > start) {
                        targets.append(", ");
                        values.append(", ");
                    }
                    targets.append("__svStack[#__svStack][").append(i + 2)
                        .append("]");
                    values.append(keys.get(i));
                }
                out.append(pad).append(targets).append(" = ").append(values)
                    .append("\n");
            }
            out.append(pad).append("__bodyActive[").append(functionId)
                .append("] = true\n");
            return "__svStack[#__svStack]";
        }

        /**
         * The matching unconditional restore and pop, on every success and
         * failure path of the synchronous or async body task.
         */
        private void emitInvocationStateRestore(FunctionId callee, String frame,
                                                String pad) {
            if (frame == null) {
                return;
            }
            List<String> keys = bodyStateKeys(callee);
            for (int start = 0; start < keys.size(); start += STATE_CHUNK) {
                int end = Math.min(start + STATE_CHUNK, keys.size());
                StringBuilder targets = new StringBuilder();
                StringBuilder values = new StringBuilder();
                for (int i = start; i < end; i++) {
                    if (i > start) {
                        targets.append(", ");
                        values.append(", ");
                    }
                    targets.append(keys.get(i));
                    values.append(frame).append("[").append(i + 2).append("]");
                }
                out.append(pad).append(targets).append(" = ").append(values)
                    .append("\n");
            }
            out.append(pad).append("__bodyActive[").append(callee.id()).append("] = ")
                .append(frame).append("[1]\n");
            out.append(pad).append("__svStack[#__svStack] = nil\n");
        }

        private void emitHostCall(SemanticOp op, KindPayload.CallPayload payload,
                ModuleId hostModuleId, String exportName, boolean moduleEntry) {
            emitHostInvocation(op, payload,
                "__exportSurfaces[" + luaString(hostModuleId.path()) + "]["
                    + luaString(exportName) + "]",
                StdlibFunctionCatalog.lookup(hostModuleId.path(), exportName).orElse(null));
        }

        /**
         * The {@code HostFunctionValue} indirect call arm: the value
         * materialized at its producing host crossing is invoked through
         * the host-facing wrapper the crossing published — the loaded
         * surface's own calling convention ({@code .f} with the span
         * triplet), so the declared cells of the materialized function
         * type run exactly as the direct host call's do.
         */
        private void emitHostValueCall(SemanticOp op, KindPayload.CallPayload payload,
                FunctionExecutionBinding.HostFunctionValue hostValue) {
            SemanticOp crossing = opsById.get(hostValue.materializingBoundaryOpId());
            if (crossing == null
                    || !(crossing.payload() instanceof KindPayload.BoundaryPayload boundary)) {
                throw rejectedOp(op, "CALL " + op.opId()
                    + " names the materializing host crossing "
                    + hostValue.materializingBoundaryOpId()
                    + ", which is not a boundary op of the emitted closure"
                    + " (a producer defect)");
            }
            emitHostInvocation(op, payload, slot(boundary.input()));
        }

        /**
         * The invocation half of one host arm: the declared parameter
         * cells in one-based order (the loaded wrapper's own parameter
         * rule, so the pinned E8010 {@code parameter {i} type mismatch}
         * texts surface at the call origin), the host-facing projection of
         * each checked parameter (H7), the {@code .f} call with the span
         * triplet, and the declared return cell — every boundary child's
         * trace events (START, SUCCESS, FAILURE with the pinned projection)
         * surround the checks so the differential comparison against the
         * oracle stays event-for-event; production mode suppresses them
         * ({@code __ev} is a no-op).
         */
        private void emitHostInvocation(SemanticOp op, KindPayload.CallPayload payload,
                String target) {
            emitHostInvocation(op, payload, target, null);
        }

        private void emitHostInvocation(SemanticOp op, KindPayload.CallPayload payload,
                String target, StdlibFunctionCatalog.Entry catalogRow) {
            int argCount = emitHostParameterCells(op, payload);
            SemanticOp returnBoundary = payload.returnBoundaryOpId() == null
                ? null : opsById.get(payload.returnBoundaryOpId());
            if (catalogRow == null) {
                emitHostInvocationTail(op, target, argCount, returnBoundary);
            } else {
                emitStdlibCalleeInvocation(op, payload, target, catalogRow, argCount,
                    returnBoundary);
            }
            String result = slot((ValueId) op.result());
            out.append(result).append(" = __resT\n");
            emitResultSuccess(op, result, (RuntimeDescriptor) op.resultType());
        }

        /**
         * The recorded host parameter cells of one host-shaped call (the
         * {@code DEAL_TO_HOST} + {@code HOST_PARAMETER} family): the loaded
         * wrapper's own parameter rule runs per declared position in one-based
         * order, so the pinned E8010 {@code parameter {i} type mismatch} texts
         * surface at the call origin, and each host-facing projection (H7)
         * lands in {@code __hbT[i]}. Returns the position count.
         */
        private void emitHostDiagnosticContext(SemanticOp op, KindPayload.CallPayload payload,
                String error, String crossing, Integer parameter) {
            FunctionExecutionBinding binding = payload.callee() instanceof KindPayload.CallCallee.Dynamic
                ? null : callBinding(op, payload);
            String module = binding instanceof FunctionExecutionBinding.HostFunction host ? host.hostModuleId().path()
                : binding instanceof FunctionExecutionBinding.HostFunctionValue host ? host.hostModuleId().path() : null;
            String export = binding instanceof FunctionExecutionBinding.HostFunction host ? host.exportName() : null;
            out.append(error).append(".hostSignature = ").append(luaString(payload.signature().canonicalSpecText())).append("\n")
                .append(error).append(".hostBoundary = ").append(luaString(crossing)).append("\n")
                .append(error).append(".hostDirection = ").append(luaString(crossing.equals("parameter") || crossing.equals("arity") ? "deal-to-host" : "host-to-deal")).append("\n")
                .append(error).append(".hostStage = ").append(luaString(crossing.equals("completion") ? "completion" : "invocation")).append("\n");
            if (module != null) {
                out.append(error).append(".hostDeclaration = ").append(luaString(module)).append("\n");
                String specifier = null;
                for (SemanticOp candidate : opsById.values()) {
                    if (candidate.payload() instanceof KindPayload.ModuleImportPayload imported
                            && imported.kind() == ModuleImportKind.HOST && imported.resolvedModule().path().equals(module)) {
                        if (specifier != null && !specifier.equals(imported.rawSpecifier())) { specifier = null; break; }
                        specifier = imported.rawSpecifier();
                    }
                }
                if (specifier != null) out.append(error).append(".hostModule = ").append(luaString(specifier)).append("\n");
            }
            if (export != null) out.append(error).append(".hostExport = ").append(luaString(export)).append("\n");
            if (parameter != null) out.append(error).append(".hostParameter = ").append(luaString(parameter.toString())).append("\n");
        }

        private int emitHostParameterCells(SemanticOp op, KindPayload.CallPayload payload) {
            out.append("__hbT = {}\n");
            // One crossing memo per host call: every declared parameter
            // position of this call threads through it (__hostProjectArg),
            // so a value the bridge re-represents once is the same host
            // object at every alias of the call (two aliased arguments
            // reach the host as one object).
            out.append("__factories.__hostMemo = {}\n");
            int index = 1;
            for (OpId boundaryId : payload.parameterBoundaryOpIds()) {
                SemanticOp boundary = opsById.get(boundaryId);
                KindPayload.BoundaryPayload boundaryPayload =
                    (KindPayload.BoundaryPayload) boundary.payload();
                String input = slot(boundaryPayload.input());
                String desc = boundaryPayload.descriptor().canonicalSpecText();
                String origin = luaString(originOf(boundary));
                emitBoundaryStart(boundary, input, boundaryPayload.descriptor());
                if (isFunctionPosition(boundaryPayload.descriptor())) {
                    out.append("__okB, __chkB = pcall(__hostFnParam, ")
                        .append(luaString(desc)).append(", ")
                        .append(luaString(innerFunctionText(boundaryPayload.descriptor())))
                        .append(", ").append(index).append(", ").append(input)
                        .append(", ").append(origin).append(")\n");
                } else {
                    out.append("__okB, __chkB = pcall(__hostParamCell, ")
                        .append(luaString(desc)).append(", ").append(index)
                        .append(", ").append(input).append(", ").append(origin)
                        .append(")\n");
                }
                out.append("if not __okB then\n");
                emitHostDiagnosticContext(op, payload, "__chkB", "parameter", index);
                emitFailureEvent(boundary.opId(), "BOUNDARY", boundary,
                    "__errtext(__chkB)");
                emitFailureEvent(op.opId(), op.kind().name(), op,
                    "__errtext(__chkB)");
                out.append("  error(__chkB, 0)\n");
                out.append("end\n");
                emitBoundarySuccessAtom(boundary, "__hostCellAtom("
                    + luaString(staticKind(boundaryPayload.descriptor()))
                    + ", __chkB)");
                out.append("__hbT[").append(index).append("] = __hostProjectArg(")
                    .append(luaString(desc)).append(", ")
                    .append(sourceTextOf(boundaryPayload.descriptor())).append(", ")
                    .append(index).append(", __chkB, ").append(origin)
                    .append(", ")
                    .append(hostParamCellsOf(boundaryPayload.descriptor()))
                    .append(")\n");
                index++;
            }
            // The crossing is complete once every declared position has its
            // projected host value: the per-call memo is dropped, so the
            // projected source objects are never retained past this call.
            out.append("__factories.__hostMemo = nil\n");
            return index - 1;
        }


/** The emitted helper of one intrinsic kind's invocation ladder. */


        /**
         * The trailing argument list of one intrinsic invocation: the
         * invoking op's kind label, the declared parameter's static kind
         * for a conversion, and the op key, the contract digest, the
         * parent key, and the origin. The invocation's declared
         * signature is the only descriptor source (never a call site's or
         * an adapter target's).
         */


/**
         * The cataloged-callable sub-class of one host-shaped call: the read's
         * own registration resolved the closed catalog row, so the invocation is
         * the row's one invoker with the invoking call's own context — never the
         * loaded surface entry's {@code .f} — and the recorded
         * {@code HOST_TO_DEAL} + {@code HOST_SYNC_RETURN} cell runs at the call
         * origin, exactly the direct {@code STDLIB_CALL} arm's observables and the
         * oracle's cataloged branch of {@code invokeResolvedHostRequest}.
         *
         * <p>The argument domain is the recorded {@code HOST_PARAMETER} cells'
         * host-facing projection: the closed catalog rows declare non-nullable
         * scalar/table parameter positions only, for which that projection is the
         * identity — a nullable, function, or class position is a fail-closed
         * producer defect, never a silently projected argument.</p>
         *
         */
        private void emitStdlibCalleeInvocation(SemanticOp op,
                KindPayload.CallPayload payload, String target,
                StdlibFunctionCatalog.Entry row, int argCount, SemanticOp returnBoundary) {
            for (OpId boundaryId : payload.parameterBoundaryOpIds()) {
                RuntimeDescriptor descriptor = ((KindPayload.BoundaryPayload)
                    opsById.get(boundaryId).payload()).descriptor();
                if (isFunctionPosition(descriptor)
                        || descriptor instanceof RuntimeDescriptor.Class
                        || descriptor instanceof RuntimeDescriptor.Nullable) {
                    throw rejectedOp(op, "the cataloged callable '"
                        + row.declaredDescriptor().canonicalSpecText() + "' arrives at "
                        + op.opId() + " with the parameter position "
                        + descriptor.canonicalSpecText() + ", whose host-facing "
                        + "projection is not the identity — a producer defect");
                }
            }
            out.append("if ").append(target).append(" ~= nil and ").append(target)
                .append("[__dealCarrierKeys.sid] ~= nil then\n");
            out.append("  __resT = ").append(target).append("[__dealCarrierKeys.fn](")
                .append(luaString(op.kind().name())).append(", ")
                .append(luaString(opKey(op.opId()))).append(", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId()))).append(", ")
                .append(luaString(originOf(op)));
            for (int i = 1; i <= argCount; i++) {
                out.append(", __hbT[").append(i).append("]");
            }
            out.append(")\n");
            // The recorded cell's admission: the cataloged callable's result is a
            // plain chunk value, admitted by the same general check the direct
            // STDLIB_CALL arm's STDLIB_RETURN cell runs (its failures keep the
            // descriptor-kind projection), so a null-typed row's Lua nil is the
            // language null exactly as the oracle's NullValue is.
            emitHostReturnCellRun(op, returnBoundary, "__atom");
            out.append("else\n");
            emitHostInvocationTail(op, target, argCount, returnBoundary);
            out.append("end\n");
        }

        private void emitHostInvocationTail(SemanticOp op, String target, int argCount,
                                            SemanticOp returnBoundary) {
            String declaredReturn = returnBoundary == null ? null
                : ((KindPayload.BoundaryPayload) returnBoundary.payload())
                    .descriptor().canonicalSpecText();
            // The converged host-boundary call shape: the trailing literal
            // span triplet is how a boundary error reports the DEAL call
            // site byte-exact.
            out.append("__okT, __resT = pcall(").append(target).append(".f");
            for (int i = 1; i <= argCount; i++) {
                out.append(", __hbT[").append(i).append("]");
            }
            out.append(", ").append(spanTripletArgs(op)).append(")\n");
            out.append("if not __okT then\n");
            out.append("  __resT = __hostError(__resT, ")
                .append(luaString(originOf(op))).append(")\n");
            if (returnBoundary != null) {
                // The loaded wrapper runs the declared return rule itself,
                // so its return-cell failure surfaces inside the pcall:
                // the boundary child's FAILURE event carries the wrapper's
                // error, exactly the JVM arm's wrapper-error path.
                out.append("  if type(__resT) == \"table\" and __resT.code == \"E8010\""
                    + " and type(__resT.m) == \"string\" and string.find(__resT.m,"
                    + " \"return value 1 type mismatch\", 1, true) == 1 then\n");
                emitFailureEvent(returnBoundary.opId(), "BOUNDARY", returnBoundary,
                    "__errtext(__resT)");
                out.append("  end\n");
            }
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resT)");
            out.append("  error(__resT, 0)\n");
            out.append("end\n");
            emitHostReturnCellRun(op, returnBoundary, "__hostCellAtom");
        }

        private void emitHostReturnCellRun(SemanticOp op, SemanticOp returnBoundary,
                                           String atomizer) {
            if (returnBoundary == null) {
                return;
            }
            boolean hostValue = "__hostCellAtom".equals(atomizer);
            KindPayload.BoundaryPayload cellPayload =
                (KindPayload.BoundaryPayload) returnBoundary.payload();
            String declaredReturn = cellPayload.descriptor().canonicalSpecText();
            // One crossing memo per return: the class-shaped projection
            // below and the return cell's container/class projection share
            // it, so a host object the returned value names twice (two
            // fields or two array slots) is one DEAL value and the
            // host-origin object is never mutated.
            if (hostValue) {
                out.append("__factories.__hostMemo = {}\n");
            }
            // The class-value carrier projection: on a class-typed
            // return (nullable included) the wrapper's loaded value is
            // projected into the chunk's DEAL representation *before* the
            // crossing's events, so the boundary's START/SUCCESS atoms and
            // the program observe the one projected heap value — never the
            // wrapper's raw runtime value (the trace-identity rule). The
            // projection is the host-carrier bridge's inbound direction: a
            // HOST-kind class becomes the dual-tagged instance (top-level
            // declared fields, __kind/__classname and the chunk __c/__id
            // tags), the builtin Error maps to the __d carrier, and an
            // already-DEAL value crosses identically. A cataloged stdlib
            // result is a plain chunk value: no projection applies.
            if (hostValue && isClassPosition(cellPayload.descriptor())) {
                out.append("__resT = __factories.__hostCarrierIn(")
                    .append(luaString(declaredReturn)).append(", __resT, ")
                    .append("__factories.__hostMemo)\n");
            }
            // The boundary events' atoms are the DEAL-null-aware host
            // atom for a loaded host surface value (the deployed
            // runtime's null sentinel is the language null, so a null
            // return atomizes as "null" exactly like the oracle's
            // NullValue) and the general value atom for the cataloged
            // stdlib callable's result (whose session emits no host
            // helper).
            emitBoundaryStartAtom(returnBoundary, atomizer + "("
                + luaString(staticKind(cellPayload.descriptor())) + ", __resT)");
            if (hostValue) {
                out.append("__okB, __chkB = pcall(__hostReturnCell, ")
                    .append(luaString(declaredReturn)).append(", __resT, ")
                    .append(luaString(originOf(returnBoundary))).append(", false)\n");
            } else {
                out.append("__okB, __chkB = pcall(__bcheck, ")
                    .append(luaString(declaredReturn)).append(", ")
                    .append(luaString(staticKind(cellPayload.descriptor())))
                    .append(", __resT)\n");
            }
            out.append("if not __okB then\n");
            if (!hostValue) {
                out.append("  __chkB.o = ")
                    .append(luaString(originOf(returnBoundary))).append("\n");
            }
            emitFailureEvent(returnBoundary.opId(), "BOUNDARY", returnBoundary,
                "__errtext(__chkB)");
            emitFailureEvent(op.opId(), op.kind().name(), op,
                "__errtext(__chkB)");
            out.append("  error(__chkB, 0)\n");
            out.append("end\n");
            emitBoundarySuccessAtom(returnBoundary, atomizer + "("
                + luaString(staticKind(cellPayload.descriptor())) + ", __resT)");
            out.append("__resT = __chkB\n");
            if (hostValue) {
                // The return crossing is complete: the per-return memo is
                // dropped (the admitted DEAL value is what the program
                // observes, never the host-side source object).
                out.append("__factories.__hostMemo = nil\n");
            }
        }

        private void emitDynamicCall(SemanticOp op, KindPayload.CallPayload payload,
                                     KindPayload.CallCallee.Dynamic callee) {
            KindPayload.DynamicReturnBoundary cells = payload.dynamicReturnBoundary();
            if (cells == null) {
                throw rejectedOp(op, "the dynamic CALL " + op.opId()
                    + " records no DynamicReturnBoundary cell set (producer defect)");
            }
            SemanticOp hostCell = opsById.get(cells.hostBoundaryOpId());
            if (hostCell == null
                    || !(hostCell.payload() instanceof KindPayload.BoundaryPayload boundary)
                    || boundary.kind() != BoundaryKind.HOST_TO_DEAL) {
                throw rejectedOp(op, "the dynamic CALL " + op.opId()
                    + " records the host return cell " + cells.hostBoundaryOpId()
                    + ", which is not a HOST_TO_DEAL boundary of the emitted closure"
                    + " (producer defect)");
            }
            String origin = luaString(originOf(op));

            SemanticOp recordedDealCell = opsById.get(cells.dealBodyBoundaryOpId());
            boolean callOwnedDealCell = recordedDealCell != null
                && callOwnedCell(recordedDealCell);
            StringBuilder argList = new StringBuilder();
            StringBuilder argTable = new StringBuilder();
            for (OpId boundaryId : payload.parameterBoundaryOpIds()) {
                SemanticOp parameter = opsById.get(boundaryId);
                String input = slot(((KindPayload.BoundaryPayload) parameter.payload())
                    .input());
                argList.append(", ").append(input);
                if (argTable.length() > 0) {
                    argTable.append(", ");
                }
                argTable.append(input);
            }
            out.append("__dynC = ").append(slot(callee.callee())).append("\n");
            out.append("__dynK = __dynClass(__dynC)\n");
            // DEAL_BODY: the carrier's function id resolves its owning
            // module; the module context is restored on every path and the
            // carrier owns its own frame.
            out.append("if __dynK == \"DEAL_BODY\" then\n");
            out.append("  __dynM = __fnModules[__dynC[__dealCarrierKeys.fid]]\n");
            out.append("  if __dynM == nil then\n");
            emitDynamicCarrierFailure(op, origin);
            out.append("  end\n");
            out.append("  __modStack[#__modStack + 1] = __module\n");
            out.append("  __module = __dynM\n");
            out.append("  __okT, __resT = pcall(__unfn(__dynC)").append(argList)
                .append(")\n");
            out.append("  __module = __modStack[#__modStack]\n");
            out.append("  __modStack[#__modStack] = nil\n");
            out.append("  if not __okT then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resT)");
            out.append("    error(__resT, 0)\n");
            out.append("  end\n");
            if (callOwnedDealCell) {
                emitRecordedCellRun(op, recordedDealCell, "__resT", "  ");
            }

            out.append("elseif __dynK == \"ADAPTER\" then\n");
            out.append("  __dynS = __adaptSource(__dynC)\n");
            out.append("  __okB, __chkB = pcall(__fncheck, __dynS, __dynC.__csrc, ")
                .append(origin).append(")\n");
            out.append("  if not __okB then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__chkB)");
            out.append("    error(__chkB, 0)\n");
            out.append("  end\n");
            out.append("  __dynS = __chkB\n");
            out.append("  __dynSK = __dynClass(__dynS)\n");
            out.append("  if __dynSK == \"DEAL_BODY\" then\n");
            out.append("    __dynM = __fnModules[__dynS[__dealCarrierKeys.fid]]\n");
            out.append("    if __dynM == nil then\n");
            out.append("      __dynC = __dynS\n");
            emitDynamicCarrierFailure(op, origin);
            out.append("    end\n");
            out.append("    __modStack[#__modStack + 1] = __module\n");
            out.append("    __module = __dynM\n");
            out.append("    __dynA = {").append(argTable).append("}\n");
            out.append("    __okT, __resT = pcall(__unfn(__dynS), unpack(__dynA, 1, ")
                .append("__dynC.__m))\n");
            out.append("    __module = __modStack[#__modStack]\n");
            out.append("    __modStack[#__modStack] = nil\n");
            out.append("    if not __okT then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resT)");
            out.append("      error(__resT, 0)\n");
            out.append("    end\n");
            if (callOwnedDealCell) {
                emitRecordedCellRun(op, recordedDealCell, "__resT", "    ");
            }

            out.append("  elseif __dynSK == \"ADAPTER\" then\n");
            // An adapter-valued source is an ordinary function value of its
            // declared signature: run its own published D15 invocation with
            // this call's arguments; the nested protocol resolves the
            // adapter chain's statically fixed source and keeps each
            // adapter's leading-M projection.
            out.append("    __okT, __resT = pcall(__adaptInvoke, __dynS, ")
                .append(origin).append(argList).append(")\n");
            out.append("    if not __okT then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resT)");
            out.append("      error(__resT, 0)\n");
            out.append("    end\n");
            if (callOwnedDealCell) {
                emitRecordedCellRun(op, recordedDealCell, "__resT", "    ");
            }

            out.append("  elseif __dynS[__dealCarrierKeys.sid] ~= nil then\n");
            // An adapted cataloged stdlib callable (a statically typed
            // function value such as `json.parse`): the carrier's packed
            // row invoker runs with this call's own context and the
            // adapter's leading-M projection, exactly the dynamic HOST
            // stdlib row, then the call's recorded HOST_TO_DEAL return cell
            // admits the result. A dynamic table-produced value never
            // carries the catalog row tag, so the exact signature check of
            // the parameter cell remains the dynamic source's contract.
            out.append("    __dynA = {").append(argTable).append("}\n");
            out.append("    __okT, __resT = pcall(__dynS[__dealCarrierKeys.fn], ")
                .append(luaString(op.kind().name())).append(", ")
                .append(luaString(opKey(op.opId()))).append(", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId()))).append(", ")
                .append(origin).append(", unpack(__dynA, 1, __dynC.__m))\n");
            out.append("    if not __okT then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resT)");
            out.append("      error(__resT, 0)\n");
            out.append("    end\n");
            emitHostReturnCellRun(op, hostCell, "__atom");
            out.append("  elseif __dynSK == \"HOST\" then\n");
            // An adapted host function value: the loaded surface entry's own
            // .f calling convention with the adapter's leading-M projection,
            // then the recorded HOST_TO_DEAL return cell.
            out.append("    __dynA = {").append(argTable).append("}\n");
            out.append("    __okT, __resT = pcall(__dynS.f, unpack(__dynA, 1, ")
                .append("__dynC.__m), ").append(spanTripletArgs(op)).append(")\n");
            out.append("    if not __okT then\n");
            out.append("      __resT = __hostError(__resT, ").append(origin)
                .append(")\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resT)");
            out.append("      error(__resT, 0)\n");
            out.append("    end\n");
            emitHostReturnCellRun(op, hostCell, "__atom");
            out.append("  else\n");
            out.append("    __dynC = __dynS\n");
            emitDynamicCarrierFailure(op, origin);
            out.append("  end\n");
            // HOST: the loaded surface entry (the carrier itself) and the
            // recorded HOST_TO_DEAL + HOST_SYNC_RETURN cell.
            out.append("elseif __dynK == \"HOST\" then\n");
            emitDynamicHostRow(op, payload, hostCell);
            // The fail-closed residue: no class is resolvable.
            out.append("else\n");
            emitDynamicCarrierFailure(op, origin);
            out.append("end\n");
        }

        private void emitDynamicHostRow(SemanticOp op, KindPayload.CallPayload payload,
                                        SemanticOp returnBoundary) {

            out.append("  if __dynC[__dealCarrierKeys.sid] ~= nil then\n");
            out.append("    __resT = __dynC[__dealCarrierKeys.fn](")
                .append(luaString(op.kind().name())).append(", ")
                .append(luaString(opKey(op.opId()))).append(", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId()))).append(", ")
                .append(luaString(originOf(op)));
            for (OpId boundaryId : payload.parameterBoundaryOpIds()) {
                SemanticOp parameter = opsById.get(boundaryId);
                out.append(", ").append(slot(((KindPayload.BoundaryPayload)
                    parameter.payload()).input()));
            }
            out.append(")\n");
            emitHostReturnCellRun(op, returnBoundary, "__atom");
            out.append("  else\n");
            out.append("  __hbT = {}\n");
            // One crossing memo per dynamic host call: every declared
            // parameter position threads through it, so the host observes
            // one object for two aliased arguments.
            out.append("  __factories.__hostMemo = {}\n");
            int index = 1;
            for (OpId boundaryId : payload.parameterBoundaryOpIds()) {
                SemanticOp parameter = opsById.get(boundaryId);
                KindPayload.BoundaryPayload boundaryPayload =
                    (KindPayload.BoundaryPayload) parameter.payload();
                out.append("  __hbT[").append(index).append("] = __hostProjectArg(")
                    .append(luaString(boundaryPayload.descriptor().canonicalSpecText()))
                    .append(", ")
                    .append(sourceTextOf(boundaryPayload.descriptor())).append(", ")
                    .append(index).append(", ")
                    .append(slot(boundaryPayload.input())).append(", ")
                    .append(luaString(originOf(op))).append(", ")
                    .append(hostParamCellsOf(boundaryPayload.descriptor()))
                    .append(")\n");
                index++;
            }
            // The crossing is complete once every declared position has its
            // projected host value: the per-call memo is dropped.
            out.append("  __factories.__hostMemo = nil\n");
            emitHostInvocationTail(op, "__dynC", index - 1, returnBoundary);
            out.append("  end\n");
        }

        private void emitRecordedCellRun(SemanticOp invocation, SemanticOp cell,
                                         String valueSlot, String indent) {
            KindPayload.BoundaryPayload payload =
                (KindPayload.BoundaryPayload) cell.payload();
            // The START carries the input's atom (the oracle's
            // runBoundaryChild START), the check runs under the cell's own
            // origin, and the SUCCESS terminal publishes the admitted value.
            out.append(indent).append("__ev(").append(luaString(opKey(cell.opId())))
                .append(", \"START\", \"BOUNDARY\", ")
                .append(luaString(cell.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(cell.origin().parentOpId())))
                .append(", {__atom(")
                .append(luaString(staticKind(payload.descriptor()))).append(", ")
                .append(valueSlot).append(")}, nil, nil)\n");
            out.append(indent).append("__okD, __chkD = pcall(__bcheck, ")
                .append(bcheckArgs(payload.descriptor(), valueSlot)).append(")\n");
            out.append(indent).append("if not __okD then\n");
            out.append(indent).append("  __chkD.o = ")
                .append(luaString(originOf(cell))).append("\n");
            emitFailureEvent(cell.opId(), "BOUNDARY", cell, "__errtext(__chkD)");
            emitFailureEvent(invocation.opId(), invocation.kind().name(), invocation,
                "__errtext(__chkD)");
            out.append(indent).append("  error(__chkD, 0)\n");
            out.append(indent).append("end\n");
            out.append(indent).append(valueSlot).append(" = __chkD\n");
            out.append(indent).append("__ev(").append(luaString(opKey(cell.opId())))
                .append(", \"SUCCESS\", \"BOUNDARY\", ")
                .append(luaString(cell.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(cell.origin().parentOpId())))
                .append(", {}, __atom(")
                .append(luaString(staticKind(payload.descriptor()))).append(", ")
                .append(valueSlot).append("), nil)\n");
        }

        /**
         * The dynamic dispatch's fail-closed residue: a carrier whose
         * class is not resolvable at this boundary projects the pinned
         * E8001 {@code expected function} text with the carrier's actual
         * runtime kind at the call origin, emits the op's single FAILURE
         * terminal, and raises — nothing executes silently.
         */
        private void emitDynamicCarrierFailure(SemanticOp op, String origin) {
            out.append("__dynE = __arm(\"TYPED_BOUNDARY_KIND\", {kind = \"function\"}, ")
                .append(origin)
                .append(", \"function\", __typedBoundaryKind(\"function\", __dynC))\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__dynE)");
            out.append("error(__dynE, 0)\n");
        }

        private void emitDynamicAsyncStart(SemanticOp op,
                                           KindPayload.AsyncStartPayload payload,
                                           KindPayload.CallCallee.Dynamic callee,
                                           AsyncTokenId token) {
            String origin = luaString(originOf(op));
            String carrierArgs = "S.__sa" + op.opId().id();

            SemanticOp recordedTaskCell = payload.returnBoundaryOpId() == null
                ? null : opsById.get(payload.returnBoundaryOpId());
            boolean callOwnedTaskCell = recordedTaskCell != null
                && callOwnedCell(recordedTaskCell);
            out.append("__dynC = ").append(slot(callee.callee())).append("\n");
            out.append("__dynK = __dynClass(__dynC)\n");
            // DEAL_BODY: the carrier's function id resolves its owning
            // module; the module context is restored on every path and the
            // carrier owns its own frame.
            out.append("if __dynK == \"DEAL_BODY\" then\n");
            out.append("  __dynM = __fnModules[__dynC[__dealCarrierKeys.fid]]\n");
            out.append("  if __dynM == nil then\n");
            emitDynamicCarrierFailure(op, origin);
            out.append("  end\n");
            out.append("  __asyncStartBodyTask(").append(token.tokenId())
                .append(", \"DEAL_BODY_TASK\", coroutine.create(function()\n");
            out.append("    __modStack[#__modStack + 1] = __module\n");
            out.append("    __module = __dynM\n");
            out.append("    local __okA, __resA = pcall(__unfn(__dynC), unpack(")
                .append(carrierArgs).append(", 1, ").append(carrierArgs)
                .append(".__argn))\n");
            out.append("    __module = __modStack[#__modStack]\n");
            out.append("    __modStack[#__modStack] = nil\n");
            out.append("    if not __okA then error(__resA, 0) end\n");
            if (callOwnedTaskCell) {
                emitRecordedCellRun(op, recordedTaskCell, "__resA", "    ");
            }
            out.append("    return __resA\n");
            out.append("  end), ").append(carrierArgs).append(")\n");

            out.append("elseif __dynK == \"ADAPTER\" then\n");
            out.append("  __dynS = __adaptSource(__dynC)\n");
            out.append("  __okB, __chkB = pcall(__fncheck, __dynS, __dynC.__csrc, ")
                .append(origin).append(")\n");
            out.append("  if not __okB then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__chkB)");
            out.append("    error(__chkB, 0)\n");
            out.append("  end\n");
            out.append("  __dynS = __chkB\n");
            // An adapter-valued source is an ordinary function value of its
            // declared signature: descend the adapter chain's published
            // invocations (each level's own source-signature check and
            // leading-M projection), so the task starts the statically fixed
            // body or host operation at the end of the chain.
            out.append("  __dynN = __dynC.__m\n");
            out.append("  while __dynClass(__dynS) == \"ADAPTER\" do\n");
            out.append("    __dynN = __dynS.__m\n");
            out.append("    __okB, __chkB = pcall(__fncheck, __adaptSource(__dynS), ")
                .append("__dynS.__csrc, ").append(origin).append(")\n");
            out.append("    if not __okB then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__chkB)");
            out.append("      error(__chkB, 0)\n");
            out.append("    end\n");
            out.append("    __dynS = __chkB\n");
            out.append("  end\n");

            out.append("  if __dynClass(__dynS) ~= \"DEAL_BODY\" then\n");
            out.append("    __dynC = __dynS\n");
            emitDynamicCarrierFailure(op, origin);
            out.append("  else\n");
            out.append("  __dynM = __fnModules[__dynS[__dealCarrierKeys.fid]]\n");
            out.append("  if __dynM == nil then\n");
            out.append("    __dynC = __dynS\n");
            emitDynamicCarrierFailure(op, origin);
            out.append("  end\n");
            out.append("  __asyncStartBodyTask(").append(token.tokenId())
                .append(", \"DEAL_BODY_TASK\", coroutine.create(function()\n");
            out.append("    __modStack[#__modStack + 1] = __module\n");
            out.append("    __module = __dynM\n");
            out.append("    local __okA, __resA = pcall(__unfn(__dynS), unpack(")
                .append(carrierArgs).append(", 1, __dynN))\n");
            out.append("    __module = __modStack[#__modStack]\n");
            out.append("    __modStack[#__modStack] = nil\n");
            out.append("    if not __okA then error(__resA, 0) end\n");
            if (callOwnedTaskCell) {
                emitRecordedCellRun(op, recordedTaskCell, "__resA", "    ");
            }
            out.append("    return __resA\n");
            out.append("  end), ").append(carrierArgs).append(")\n");
            out.append("  end\n");
            // HOST: the carrier is a loaded host surface entry, so the
            // declared host export's async start runs through the same host
            // calling convention and the same ASYNC_OPERATION_HANDLE terminal
            // as the static arm — the loaded wrapper's declared-async shape
            // check inside the pcall, the operation handle bound to this
            // token under the declared identity's operation label (the
            // oracle's dynamic HOST resolution: the loaded declared async
            // export, the responder's startAsync under the same label). The
            // declared identity is the carrier's own identity-indexed home in
            // the program's export-surface registry; a carrier with no unique
            // home identifies no loaded surface entry and fails closed.
            out.append("elseif __dynK == \"HOST\" then\n");
            out.append("  __dynHN = __surfaceNameOf(__dynC)\n");
            out.append("  if __dynHN == nil then\n");
            emitDynamicCarrierFailure(op, origin);
            out.append("  end\n");
            out.append("  __dynLbl = __dynHN[1]..\".\"..__dynHN[2]\n");
            if (trace) {
                out.append("  io.stderr:write(\"F|ASYNC_START_OP|-|\"..__esc(__dynLbl)"
                    + "..\"\\n\")\n");
                out.append("  io.stderr:flush()\n");
            }
            // The declared-position projection of every completed
            // argument (the host-carrier crossing table's position 3): one
            // slot rewrite per recorded argument — from this start's
            // recorded cells under RUN, from the outer adapter start's
            // leading recorded cells under ELIDED_BY_ADAPTER — running
            // after the recorded cells' events and before the loaded entry
            // call, never inline in the host call.
            List<String> hostArgs = emitAsyncHostStartArguments(op, payload, "  ");
            out.append("  __okH, __resH = pcall(__dynC.f");
            for (String hostArg : hostArgs) {
                out.append(", ").append(hostArg);
            }
            out.append(", ").append(spanTripletArgs(op)).append(")\n");
            out.append("  if not __okH then\n");
            out.append("    __resH = __hostError(__resH, ").append(origin).append(")\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resH)");
            out.append("    error(__resH, 0)\n");
            out.append("  end\n");
            out.append("  __asyncStartHost(").append(token.tokenId())
                .append(", __dynLbl, __resH)\n");
            // The fail-closed residue: no class is resolvable.
            out.append("else\n");
            emitDynamicCarrierFailure(op, origin);
            out.append("end\n");
        }

        /**
         * The completed argument count of one {@code ASYNC_START} payload: the
         * parameter boundaries under {@code RUN}, the raw operands under
         * {@code ELIDED_BY_ADAPTER} (the carrier table holds exactly them).
         */
        private static int recordedArgCount(KindPayload.AsyncStartPayload payload,
                                            SemanticOp op) {
            return payload.parameterBoundaryMode() == ParameterBoundaryMode.RUN
                ? payload.parameterBoundaryOpIds().size() : op.operands().size();
        }

        /** Whether one declared host position is a function type. */
        private boolean isFunctionPosition(RuntimeDescriptor descriptor) {
            RuntimeDescriptor inner = descriptor instanceof RuntimeDescriptor.Nullable nullable
                ? nullable.inner() : descriptor;
            return inner instanceof RuntimeDescriptor.Func;
        }

        /**
         * Whether one declared position is a class type (nullable
         * included): the positions whose host-to-DEAL projection shapes a
         * class value and therefore runs before the crossing's events (the
         * trace-identity rule).
         */
        private boolean isClassPosition(RuntimeDescriptor descriptor) {
            RuntimeDescriptor inner = descriptor instanceof RuntimeDescriptor.Nullable nullable
                ? nullable.inner() : descriptor;
            return inner instanceof RuntimeDescriptor.Class;
        }

        /** The canonical descriptor text of one declared position's inner type. */
        private String innerFunctionText(RuntimeDescriptor descriptor) {
            RuntimeDescriptor inner = descriptor instanceof RuntimeDescriptor.Nullable nullable
                ? nullable.inner() : descriptor;
            return inner.canonicalSpecText();
        }

        /** The inner-type argument of the projection helper (nil for other positions). */
        private String sourceTextOf(RuntimeDescriptor descriptor) {
            return isFunctionPosition(descriptor)
                ? luaString(innerFunctionText(descriptor)) : "nil";
        }

        /**
         * The recorded parameter-entry cells of one declared function
         * position (nil for other positions): the signature's one-based
         * declared parameter descriptors as {check dialect, static kind,
         * canonical text}. The adapter a host calls runs these cells at
         * every position, so a host-passed value takes the DEAL array
         * projection and the typed-boundary admission the DEAL call site's
         * {@code FUNCTION_PARAMETER} cell runs — never a body-local read of
         * a value outside the declared type.
         */
        private String hostParamCellsOf(RuntimeDescriptor descriptor) {
            RuntimeDescriptor inner = descriptor instanceof RuntimeDescriptor.Nullable nullable
                ? nullable.inner() : descriptor;
            if (!(inner instanceof RuntimeDescriptor.Func func)) {
                return "nil";
            }
            StringBuilder cells = new StringBuilder("{");
            for (int i = 0; i < func.paramTypes().size(); i++) {
                RuntimeDescriptor parameter = func.paramTypes().get(i);
                if (i > 0) {
                    cells.append(", ");
                }
                cells.append("{").append(luaString(descriptorText(parameter)))
                    .append(", ").append(luaString(staticKind(parameter)))
                    .append(", ").append(luaString(parameter.canonicalSpecText()))
                    .append("}");
            }
            return cells.append("}").toString();
        }

        /** The literal span-triplet arguments of one host call site. */
        private String spanTripletArgs(SemanticOp op) {
            SourceSpan span = op.origin().span();
            if (span == null) {
                return "\"-\", 0, 0";
            }
            return luaString(op.origin().sourceId()) + ", " + span.startLine() + ", "
                + span.startColumn();
        }


private void emitStdlib(SemanticOp op) {
            KindPayload.StdlibCallPayload payload =
                (KindPayload.StdlibCallPayload) op.payload();
            // The custom START: the operand atoms render the actual value
            // kind (the oracle's atomOf — a dynamic argument at a declared
            // boundary atomizes as its own kind), never the declared kind.
            out.append("__ev(").append(luaString(opKey(op.opId())))
                .append(", \"START\", \"STDLIB_CALL\", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId()))).append(", {");
            for (int i = 0; i < payload.args().size(); i++) {
                if (i > 0) {
                    out.append(", ");
                }
                out.append("__rawArgAtom(")
                    .append(luaString(staticKind(op.operandTypes().get(i))))
                    .append(", ").append(slot(payload.args().get(i))).append(")");
            }
            out.append("}, nil, nil)\n");
            // The closed STDLIB_PARAMETER boundaries in one-based declared
            // order: a failing boundary publishes the boundary FAILURE and
            // the op FAILURE events with the boundary origin, then rethrows
            // (the exact oracle event sequence — never a silent terminal).
            List<SemanticOp> paramBoundaries = stdlibParamBoundaries(op);
            for (SemanticOp boundary : paramBoundaries) {
                KindPayload.BoundaryPayload boundaryPayload =
                    (KindPayload.BoundaryPayload) boundary.payload();
                // Custom boundary START: the input atom renders the actual
                // value kind (the oracle's atomOf).
                out.append("__ev(").append(luaString(opKey(boundary.opId())))
                    .append(", \"START\", \"BOUNDARY\", ")
                    .append(luaString(boundary.contract().canonicalDigest()))
                    .append(", ")
                    .append(luaString(parentKey(boundary.origin().parentOpId())))
                    .append(", {__rawArgAtom(")
                    .append(luaString(staticKind(boundaryPayload.descriptor())))
                    .append(", ").append(slot(boundaryPayload.input()))
                    .append(")}, nil, nil)\n");
                out.append("__okB, __chkB = pcall(__bcheck, ")
                    .append(bcheckArgs(boundaryPayload.descriptor(),
                        slot(boundaryPayload.input())))
                    .append(")\n");
                out.append("if not __okB then\n");
                out.append("  __chkB.o = ").append(luaString(originOf(boundary)))
                    .append("\n");
                emitFailureEvent(boundary.opId(), "BOUNDARY", boundary,
                    "__errtext(__chkB)");
                emitFailureEvent(op.opId(), op.kind().name(), op,
                    "__errtext(__chkB)");
                out.append("  error(__chkB, 0)\n");
                out.append("end\n");
                emitBoundarySuccess(boundary, "__chkB", boundaryPayload.descriptor());
            }
            SemanticOp returnBoundary = stdlibReturnBoundary(op);
            String target = slot((ValueId) op.result());
            // Every row runs the one row invoker the cataloged callable does
            // (M4): the console rows' single-effect write is one
            // realization, never a second statement-level copy — the
            // result is the row invoker's null and the effect is exactly
            // one write on the row's channel with the direct arm's text
            // projection. The in-target stdlib algorithm runs over the
            // boundary-admitted carriers through the same invoker: an
            // algorithm failure publishes the op FAILURE event and raises
            // the exact closed projection at the call origin (the
            // __stdlib helper converts it through the fail-closed
            // pattern).
            out.append(target).append(" = __stdlibInvoke(")
                .append(luaString(op.kind().name())).append(", ")
                .append(luaString(payload.function().name())).append(", ")
                .append(luaString(opKey(op.opId()))).append(", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId()))).append(", ")
                .append(luaString(originOf(op)));
            for (ValueId arg : payload.args()) {
                out.append(", ").append(slot(arg));
            }
            out.append(")\n");
            if (returnBoundary != null) {
                KindPayload.BoundaryPayload boundaryPayload =
                    (KindPayload.BoundaryPayload) returnBoundary.payload();
                // Custom boundary START: the result atom renders the
                // actual value kind (the oracle's atomOf).
                out.append("__ev(").append(luaString(opKey(returnBoundary.opId())))
                    .append(", \"START\", \"BOUNDARY\", ")
                    .append(luaString(returnBoundary.contract().canonicalDigest()))
                    .append(", ")
                    .append(luaString(parentKey(returnBoundary.origin().parentOpId())))
                    .append(", {__rawArgAtom(")
                    .append(luaString(staticKind(boundaryPayload.descriptor())))
                    .append(", ").append(target)
                    .append(")}, nil, nil)\n");
                out.append("__okB, __chkB = pcall(__bcheck, ")
                    .append(bcheckArgs(boundaryPayload.descriptor(), target))
                    .append(")\n");
                out.append("if not __okB then\n");
                out.append("  __chkB.o = ").append(luaString(originOf(returnBoundary)))
                    .append("\n");
                emitFailureEvent(returnBoundary.opId(), "BOUNDARY", returnBoundary,
                    "__errtext(__chkB)");
                emitFailureEvent(op.opId(), op.kind().name(), op,
                    "__errtext(__chkB)");
                out.append("  error(__chkB, 0)\n");
                out.append("end\n");
                out.append(target).append(" = __chkB\n");
                emitBoundarySuccess(returnBoundary, target, boundaryPayload.descriptor());
            }
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        private void emitClassNew(SemanticOp op) {
            KindPayload.ClassNewPayload payload =
                (KindPayload.ClassNewPayload) op.payload();
            emitStart(op);
            ClassLayout layout = classLayouts.get(payload.classId());
            if (layout == null && payload.constructionProvider() == ConstructionProvider.BUILTIN_ERROR) {

                layout = ClassLayout.BUILTIN_ERROR;
            }
            if (layout == null && payload.constructionProvider() == ConstructionProvider.HOST_DECLARATION) {

                layout = payload.layout();
            }

            if (layout == null) {
                throw rejectedOp(op, "CLASS_NEW " + op.opId() + " classId "
                    + payload.classId() + " has no layout in the resolution context "
                    + "(producer defect)");
            }
            switch (payload.constructionProvider()) {
                case SHARED_FACTORY -> emitClassNewFactoryTransfer(op, payload);
                case LOCAL, HOST_DECLARATION, BUILTIN_ERROR -> {
                    // Structural construction; only provided values are consumed.
                }
                default -> throw rejectedOp(op, "CLASS_NEW " + op.opId()
                    + " carries constructionProvider " + payload.constructionProvider()
                    + " outside the emitted owners (producer defect)");
            }

            emitExtraKeyRejection(op, payload, payload.layout());
            if (payload.constructionProvider() == ConstructionProvider.BUILTIN_ERROR) {
                emitClassNewBuiltinError(op, payload, layout);
                return;
            }
            if (payload.constructionProvider() == ConstructionProvider.HOST_DECLARATION) {
                emitClassNewHost(op, payload, layout);
                return;
            }

            out.append("__instT = {}\n");
            out.append("__instT[__dealCarrierKeys.f] = {}\n");
            out.append("__instT[__dealCarrierKeys.p] = {}\n");
            for (KindPayload.FieldBoundary entry : payload.fieldBoundaries()) {
                SemanticOp boundary = opsById.get(entry.boundaryOpId());
                if (boundary == null) {
                    throw rejectedOp(op, "CLASS_NEW " + op.opId()
                        + " field boundary " + entry.boundaryOpId() + " does not "
                        + "resolve (producer defect)");
                }
                KindPayload.BoundaryPayload boundaryPayload =
                    (KindPayload.BoundaryPayload) boundary.payload();
                String inputExpr = slot(boundaryPayload.input());
                emitBoundaryStart(boundary, inputExpr, boundaryPayload.descriptor());
                emitBoundaryAdmission(op, boundary, inputExpr, "__chkB");
                emitBoundarySuccess(boundary, "__chkB", boundaryPayload.descriptor());
                out.append("__instT[__dealCarrierKeys.f][").append(luaString(entry.field()))
                    .append("] = (__chkB == nil) and __NULL or __chkB\n");
                out.append("__instT[__dealCarrierKeys.p][").append(luaString(entry.field()))
                    .append("] = true\n");
            }

            out.append("__instT[__dealCarrierKeys.c] = true\n");
            out.append("__instT[__dealCarrierKeys.id] = ")
                .append(luaString(payload.classId().text())).append("\n");
            out.append("__instT[__dealCarrierKeys.classPlan] = __factories.__boundaryPlans[")
                .append(luaString(payload.classId().text())).append("]\n");
            out.append(slot((ValueId) op.result())).append(" = __instT\n");
            emitResultSuccess(op, slot((ValueId) op.result()),
                (RuntimeDescriptor) op.resultType());
        }

        private void emitExtraKeyRejection(SemanticOp op,
                KindPayload.ClassNewPayload payload, ClassLayout layout) {
            for (KindPayload.ProvidedField field : payload.providedFields()) {
                if (fieldOf(layout, field.name()) == null) {
                    out.append("__eT = __arm(\"CLASS_EXTRA_FIELD\", {field = ")
                        .append(luaString(field.name()))
                        .append(", classId = ")
                        .append(luaString(payload.classId().text()))
                        .append("}, ").append(luaString(originOf(op)))
                        .append(", nil, nil)\n");
                    emitFailureEvent(op.opId(), op.kind().name(), op,
                        "__errtext(__eT)");
                    out.append("error(__eT, 0)\n");
                }
            }
        }

        /**
         * One CLASS_LITERAL_FIELD boundary child of a class construction:
         * the boundary START, the pcall admission into the named local,
         * the boundary and owner FAILURE events, and the boundary SUCCESS.
         */
        private void emitClassNewFieldCheck(SemanticOp op, SemanticOp boundary,
                                            String checked) {
            KindPayload.BoundaryPayload boundaryPayload =
                (KindPayload.BoundaryPayload) boundary.payload();
            String inputExpr = slot(boundaryPayload.input());
            emitBoundaryStart(boundary, inputExpr, boundaryPayload.descriptor());
            emitBoundaryAdmission(op, boundary, inputExpr, checked);
            emitBoundarySuccess(boundary, checked, boundaryPayload.descriptor());
        }

        /** Check into an existing scratch slot; START, deferral and publication stay with callers. */
        private void emitBoundaryAdmission(SemanticOp op, SemanticOp boundary,
                                           String inputExpr, String checked) {
            KindPayload.BoundaryPayload payload = (KindPayload.BoundaryPayload) boundary.payload();
            out.append("__okB, ").append(checked).append(" = pcall(__bcheck, ")
                .append(bcheckArgs(payload.descriptor(), inputExpr)).append(")\n");
            emitBoundaryRejection(op, boundary, checked);
        }

        private void emitBoundaryRejection(SemanticOp op, SemanticOp boundary, String checked) {
            out.append("if not __okB then\n");
            out.append("  ").append(checked).append(".o = ")
                .append(luaString(originOf(boundary))).append("\n");
            emitFailureEvent(boundary.opId(), "BOUNDARY", boundary,
                "__errtext(" + checked + ")");
            emitFailureEvent(op.opId(), op.kind().name(), op,
                "__errtext(" + checked + ")");
            out.append("  error(").append(checked).append(", 0)\n");
            out.append("end\n");
        }

        private void emitClassNewBuiltinError(SemanticOp op,
                KindPayload.ClassNewPayload payload, ClassLayout layout) {
            if (!ClassId.ERROR.equals(payload.classId())
                    || !layout.equals(ClassLayout.BUILTIN_ERROR)) {
                throw rejectedOp(op, "CLASS_NEW " + op.opId()
                    + " carries constructionProvider BUILTIN_ERROR for " + payload.classId()
                    + " over " + layout.classId() + ": the builtin-defaults owner is"
                    + " admissible only for the compiler-owned builtin Error class"
                    + " (producer defect)");
            }
            java.util.Map<String, String> values = new java.util.LinkedHashMap<>();
            for (KindPayload.FieldBoundary entry : payload.fieldBoundaries()) {
                SemanticOp boundary = requireClassNewFieldBoundary(op, entry);
                String checked = "__ecT" + boundary.opId().id();
                emitClassNewFieldCheck(op, boundary, checked);
                values.put(entry.field(), checked);
            }
            String target = slot((ValueId) op.result());
            String code = values.get("name");
            String message = values.get("message");
            if (code == null || message == null) {
                throw rejectedOp(op, "builtin Error construction omits name or message (producer defect)");
            }
            out.append("__instT = {[__dealCarrierKeys.d] = true, name = ")
                .append(code).append(", m = ").append(message).append("}\n");
            out.append(target).append(" = __instT\n");
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }

        private void emitClassNewHost(SemanticOp op,
                KindPayload.ClassNewPayload payload, ClassLayout layout) {
            if (!isHostClass(payload.classId())) {
                throw rejectedOp(op, "CLASS_NEW " + op.opId()
                    + " carries constructionProvider HOST_DECLARATION for " + payload.classId()
                    + ", which is not a declared host class of the compile's"
                    + " declaration surface (the class defaults entry has exactly"
                    + " one source — a producer defect)");
            }

            // (1) The provided values in literal order, normalized to the
            // deployed runtime's own language-null sentinel.
            out.append("__provT = {}\n");
            for (KindPayload.ProvidedField field : payload.providedFields()) {
                out.append("__pvT = ").append(slot(field.valueOpId())).append("\n");
                out.append("if __pvT == nil or __pvT == __NULL then __pvT = "
                    + "__rt.__NULL end\n");
                out.append("__provT[").append(luaString(field.name()))
                    .append("] = __pvT\n");
            }
            out.append("__instT = {[__dealCarrierKeys.kind] = \"class\", [__dealCarrierKeys.classname] = ")
                .append(luaString(payload.classId().text())).append("}\n");
            out.append("__instT[__dealCarrierKeys.c] = true\n");
            out.append("__instT[__dealCarrierKeys.id] = ")
                .append(luaString(payload.classId().text())).append("\n");
            out.append("__instT[__dealCarrierKeys.classPlan] = __factories.__canonicalClassPlan(__factories.__boundaryPlans[")
                .append(luaString(payload.classId().text())).append("])\n");
            // (5) The CLASS_LITERAL_FIELD boundary children in declaration
            // order; the admitted value replaces the overlaid one (the
            // language null renormalizes to the runtime sentinel, so a
            // present null stays present for the host side and the
            // presence-aware reads).
            for (KindPayload.FieldBoundary entry : payload.fieldBoundaries()) {
                SemanticOp boundary = requireClassNewFieldBoundary(op, entry);
                String checked = "__hccT" + boundary.opId().id();
                emitClassNewFieldCheck(op, boundary, checked);
                out.append("__instT[").append(luaString(entry.field()))
                    .append("] = (").append(checked)
                    .append(" == nil) and __rt.__NULL or ").append(checked)
                    .append("\n");
            }
            String target = slot((ValueId) op.result());
            out.append(target).append(" = __instT\n");
            emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
        }
        /**
         * The nesting-safe module save of a factory transfer: one stack
         * push; the stack order is the transfer nesting order.
         */
        private void emitModulePush() {
            out.append("__modStack[#__modStack + 1] = __module\n");
        }

        /**
         * The matching restore: the transfer's own saved module, never an
         * enclosing transfer's (the nesting-safe pop).
         */
        private void emitModulePop() {
            out.append("__module = __modStack[#__modStack]\n");
            out.append("__modStack[#__modStack] = nil\n");
        }

        private void emitClassNewFactoryTransfer(SemanticOp op,
                KindPayload.ClassNewPayload payload) {
            OpId factoryOpId = factoryOpIdOf(op, payload);
            SemanticOp factoryOp = opsById.get(factoryOpId);
            if (factoryOp == null || factoryOp.kind() != SemanticOpKind.CLASS_FACTORY) {
                throw rejectedOp(factoryOp != null ? factoryOp : op, "CLASS_NEW " + op.opId()
                    + " resolves factory op " + factoryOpId + " outside the pinned "
                    + "kind (producer defect)");
            }
            KindPayload.ClassFactoryPayload factoryPayload =
                (KindPayload.ClassFactoryPayload) factoryOp.payload();
            if (!factoryPayload.classId().equals(payload.classId())) {
                throw rejectedOp(factoryOp, "CLASS_NEW " + op.opId()
                    + " resolves a factory of " + factoryPayload.classId()
                    + " (producer defect)");
            }
            if (!(factoryOp.result() instanceof ValueId factoryResult)) {
                throw rejectedOp(factoryOp, "CLASS_FACTORY " + factoryOp.opId()
                    + " publishes no ValueId result (producer defect)");
            }
            String ownerPath = factoryOpId.module().path();
            // Retain exact provider identity and source attribution without
            // evaluating any field initializer or constructor hook.
            beginSourceMappedGroup(factoryOp, "");
            emitModulePush();
            out.append("__module = ").append(luaString(ownerPath)).append("\n");
            out.append("__ev(").append(luaString(opKey(factoryOp.opId())))
                .append(", \"START\", \"CLASS_FACTORY\", ")
                .append(luaString(factoryOp.contract().canonicalDigest()))
                .append(", ").append(luaString(opKey(op.opId())))
                .append(", {}, nil, nil)\n");
            // Internal provider record carries identity only; field values
            // are supplied and validated by the calling construction.
            out.append("__instT = {}\n");
            out.append("__instT[__dealCarrierKeys.f] = {}\n");
            out.append("__instT[__dealCarrierKeys.p] = {}\n");

            out.append("__instT[__dealCarrierKeys.c] = true\n");
            out.append("__instT[__dealCarrierKeys.id] = ")
                .append(luaString(payload.classId().text())).append("\n");
            out.append("__instT[__dealCarrierKeys.classPlan] = __factories.__boundaryPlans[")
                .append(luaString(payload.classId().text())).append("]\n");
            out.append(slot(factoryResult)).append(" = __instT\n");
            out.append("__ev(").append(luaString(opKey(factoryOp.opId())))
                .append(", \"SUCCESS\", \"CLASS_FACTORY\", ")
                .append(luaString(factoryOp.contract().canonicalDigest()))
                .append(", ").append(luaString(opKey(op.opId())))
                .append(", {}, __atom(\"class\", __instT), nil)\n");
            emitModulePop();
            // Emission returns to the caller's statements (the caller-side
            // instance and the caller's own success terminal).
            beginSourceMappedGroup(op, "");
        }

        /** The declared layout entry of one field name, or null. */
        private ClassLayout.FieldLayout fieldOf(ClassLayout layout, String name) {
            return layout.fieldOf(name);
        }

        private void emitBranch(SemanticOp op) {
            KindPayload.BranchPayload payload = (KindPayload.BranchPayload) op.payload();
            emitStart(op);
            String condition = slot(payload.condition());
            switch (payload.selector()) {
                case CONDITIONAL -> {
                    String selected = label(payload.selectedBlock()), alternate = label(payload.alternateBlock());
                    String after = selected + "A", target = slot((ValueId) op.result());
                    out.append("if ").append(condition).append(" then goto ").append(selected).append(" else goto ").append(alternate).append(" end\n");
                    emitLabeledBlock(payload.selectedBlock());
                    out.append(target).append(" = ").append(slot(payload.selectedValue())).append("\ngoto ").append(after).append("\n");
                    emitLabeledBlock(payload.alternateBlock());
                    out.append(target).append(" = ").append(slot(payload.alternateValue())).append("\n::").append(after).append("::\n");
                    emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
                }
                case IF -> {
                    String selected = label(payload.selectedBlock());
                    String after = label(payload.selectedBlock()) + "A";
                    if (payload.alternateBlock() != null) {
                        String alternate = label(payload.alternateBlock());
                        out.append("if ").append(condition).append(" then goto ")
                            .append(selected).append(" else goto ").append(alternate)
                            .append(" end\n");
                        emitLabeledBlock(payload.selectedBlock());
                        out.append("goto ").append(after).append("\n");
                        emitLabeledBlock(payload.alternateBlock());
                        out.append("::").append(after).append("::\n");
                    } else {
                        out.append("if ").append(condition).append(" then goto ")
                            .append(selected).append(" end\n");
                        out.append("goto ").append(after).append("\n");
                        emitLabeledBlock(payload.selectedBlock());
                        out.append("::").append(after).append("::\n");
                    }
                    emitPlainSuccess(op);
                }
                case LOGICAL_AND, LOGICAL_OR -> {
                    String selected = label(payload.selectedBlock());
                    String after = label(payload.selectedBlock()) + "A";
                    String target = slot((ValueId) op.result());
                    boolean isAnd = payload.selector()
                        == deal.semantic.ir.ControlSelector.LOGICAL_AND;
                    if (isAnd) {
                        // AND: the block runs when the left value is true.
                        out.append("if ").append(condition).append(" then goto ")
                            .append(selected).append(" end\n");
                    } else {
                        // OR: the block runs when the left value is false.
                        out.append("if not ").append(condition).append(" then goto ")
                            .append(selected).append(" end\n");
                    }
                    out.append(target).append(" = ").append(condition).append("\n");
                    out.append("goto ").append(after).append("\n");
                    emitLabeledBlock(payload.selectedBlock());
                    out.append("::").append(after).append("::\n");
                    emitResultSuccess(op, target, (RuntimeDescriptor) op.resultType());
                }
                default -> throw rejectedOp(op, "BRANCH selector "
                    + payload.selector());
            }
        }

        private void emitIterationCopy(KindPayload.LoopPayload loop) {
            for (var binding : loop.perIteration()) if (cellKindOf(binding.binding(), binding.generation()) == BindingCellKind.SHARED_CELL) {
                String cell = cellSource(binding.binding(), binding.generation());
                out.append(cell).append(" = {").append(cell).append("[1]}\n");
            }
        }

        private void emitLoop(SemanticOp op) {
            KindPayload.LoopPayload payload = (KindPayload.LoopPayload) op.payload();
            emitStart(op);
            String exit = loopExit(op.opId());
            String cont = loopCont(op.opId());
            String condition = slot(payload.condition());
            switch (payload.selector()) {
                case FOR -> {
                    String header = "__forcheck" + op.opId().id();
                    emitIterationCopy(payload);
                    out.append("::").append(header).append("::\n");
                    emitLabeledBlock(payload.initBlock());
                    out.append("if not ").append(condition).append(" then goto ").append(exit).append(" end\n");
                    emitLabeledBlock(payload.bodyBlock());
                    out.append("::").append(cont).append("::\n");
                    emitIterationCopy(payload);
                    if (payload.updateBlock() != null) emitLabeledBlock(payload.updateBlock());
                    out.append("goto ").append(header).append("\n::").append(exit).append("::\n");
                }
                case WHILE -> {
                    out.append("::").append(cont).append("::\n");
                    emitLabeledBlock(payload.initBlock());
                    out.append("if not ").append(condition).append(" then goto ")
                        .append(exit).append(" end\n");
                    emitLabeledBlock(payload.bodyBlock());
                    out.append("goto ").append(cont).append("\n");
                    out.append("::").append(exit).append("::\n");
                }

                default -> throw rejectedOp(op, "LOOP selector "
                    + payload.selector());
            }
            emitPlainSuccess(op);
        }

        private void emitForEach(SemanticOp op) {
            KindPayload.ForEachPayload payload = (KindPayload.ForEachPayload) op.payload();
            emitStart(op);
            String exit = loopExit(op.opId());
            switch (payload.mode()) {
                case ARRAY_VALUES -> {
                    // The selected array traversal (the shared compatibility
                    // prerequisite's refinement): the iterable is evaluated
                    // once into a block-local slot, and the loop advances one
                    // slot at a time against the carrier's live element count,
                    // so a contiguous append is visited; the first position
                    // that reads absent (a deleted slot's raw nil or a
                    // position past the live end) stops the iteration — never
                    // an E8001 and never a skipped continuation. Present
                    // elements keep the op's own terminal check, so a wrong
                    // element is still rejected rather than skipped. The
                    // block-local iterable/index locals survive a nested
                    // for-of inside the body (the shared scratch temps would
                    // otherwise be clobbered).
                    String iterable = slot(payload.iterable());
                    String cellName = cell(payload.binding(), payload.generation());
                    String cont = loopCont(op.opId());
                    out.append("do\n");
                    out.append("  local __aitT = ").append(iterable).append("\n");
                    out.append("  local __aiT = 0\n");
                    out.append("  while true do\n");
                    out.append("    while rawget(__aitT, __aitT[__dealCarrierKeys.n] + 1) ~= nil do __aitT[__dealCarrierKeys.n] = __aitT[__dealCarrierKeys.n] + 1 end\n    if __aiT >= __aitT[__dealCarrierKeys.n] then break end\n");
                    // The element read is a typed position: the admitted
                    // int/number variant materializes exactly as at
                    // __arrayRead (the element's own slot mark and the
                    // iterable's declared element descriptor), so the
                    // loop cell carries the value's own variant.
                    out.append("    __elemT = __readVar(__aitT, __aiT + 1, ")
                        .append("__aitT[__aiT + 1], ")
                        .append(isNumberKind(staticKind(elementDescriptorOf(op)))
                            ? "true" : "false")
                        .append(")\n");
                    out.append("    if __elemT == __NULL then __elemT = nil\n");
                    out.append("    elseif __elemT == nil then break end\n");
                    out.append("    __foreachCheck(")
                        .append(luaString(opKey(op.opId()))).append(", ")
                        .append(luaString(op.contract().canonicalDigest())).append(", ")
                        .append(luaString(parentKey(op.origin().parentOpId()))).append(", ")
                        .append(luaString(descriptorText(elementDescriptorOf(op)))).append(", ")
                        .append(containsFunction(elementDescriptorOf(op))
                            ? luaString(elementDescriptorOf(op).canonicalSpecText())
                            : "nil")
                        .append(", __elemT, ").append(luaString(originOf(op))).append(")\n");
                    out.append("    ").append(cellName).append(" = {__elemT}\n");
                    emitLabeledBlock(payload.body());
                    out.append("    ::").append(cont).append("::\n");
                    out.append("    __aiT = __aiT + 1\n");
                    out.append("  end\n");
                    // The loop op's exit label (the FOR_EACH form a
                    // BREAK/CONTINUE targets defines both labels its body's
                    // transfers use): the no-protected-body transfer arm
                    // emits its `goto X<id>` at this op's own emission level,
                    // which is inside this `do … end` block, and the loop
                    // op's SUCCESS event stays after the label so a break
                    // exit emits it exactly once (the oracle's loop wrapper).
                    out.append("  ::").append(exit).append("::\n");
                    out.append("end\n");
                }
                case STRING_SCALARS -> {
                    // ISSUE-0717 (defect snippet 34): one iteration per
                    // Unicode scalar, never per byte — the cell carries
                    // the scalar's whole byte sequence, so a multi-byte
                    // scalar counts once and the concatenation of the
                    // cells rebuilds the iterable (the semantic oracle
                    // iterates code point values). The scalar length comes
                    // from the lead byte through the string.byte global
                    // (no new chunk-upvalue reference beside __u8sub).
                    String iterable = slot(payload.iterable());
                    String cellName = cell(payload.binding(), payload.generation());
                    String cont = loopCont(op.opId());
                    out.append("do\n");
                    out.append("  local __sitT = require(\"deal.runtime\").string_normalize(").append(iterable).append(")\n");
                    out.append("  local __siT = 1\n");
                    out.append("  while __siT <= #__sitT do\n");
                    out.append("    local __sbT = string.byte(__sitT, __siT)\n");
                    out.append("    local __slnT = 1\n");
                    out.append("    if __sbT >= 240 then __slnT = 4\n");
                    out.append("    elseif __sbT >= 224 then __slnT = 3\n");
                    out.append("    elseif __sbT >= 192 then __slnT = 2 end\n");
                    out.append("    if __sbT == 237 and string.byte(__sitT, __siT + 1) >= 160 and string.byte(__sitT, __siT + 1) <= 175 and string.byte(__sitT, __siT + 3) == 237 and string.byte(__sitT, __siT + 4) >= 176 and string.byte(__sitT, __siT + 4) <= 191 then __slnT = 6 end\n");
                    out.append("    ").append(cellName)
                        .append(" = {__u8sub(__sitT, __siT, __siT + __slnT - 1)}\n");
                    emitLabeledBlock(payload.body());
                    out.append("    ::").append(cont).append("::\n");
                    out.append("    __siT = __siT + __slnT\n");
                    out.append("  end\n");
                    out.append("  ::").append(exit).append("::\n");
                    out.append("end\n");
                }
            }
            emitPlainSuccess(op);
        }

        private void emitTryCatch(SemanticOp op) {
            KindPayload.TryCatchPayload payload = (KindPayload.TryCatchPayload) op.payload();
            emitStart(op);
            String cellName = cell(payload.catchBinding(), 0);
            // The catch entry is the catch binding's pinned initializing
            // write. A captured catch binding is a shared cell (B2), so the
            // entry publishes a fresh cell table per catch execution — a
            // closure created in an earlier iteration's catch keeps its own
            // live cell and the next catch never rebinds it — while an
            // uncaptured catch binding stays the direct value cell. The
            // binding's own BINDING_ALLOC never resets a live catch cell.
            boolean sharedCatchCell = cellKindOf(payload.catchBinding(), 0)
                == BindingCellKind.SHARED_CELL;
            // The caught failure's stable transport, captured beside the
            // catch binding: the catch block's own failure links it as its
            // cause when the failure is genuinely new, while a rethrow of
            // any transported error (the __re mark below) keeps its own
            // identity and gains no cause. The captured transport is a
            // snapshot of the failure's fields at catch time, never the
            // live reified Error identity: editing a retained Error alias
            // (saved.code = ...) stays visible through the identity — a
            // rethrow publishes the identity's current code/message — but
            // never rewrites a cause that was already linked. The per-op
            // locals survive a nested try/catch inside the catch block,
            // which would otherwise clobber the shared scratch temps.
            String caughtIdentity = "__ctT" + op.opId().id();
            tryDepth++;
            out.append("__okT, __resT = pcall(function()\n");
            emitBlockOps(payload.tryBlock());
            out.append("end)\n");
            tryDepth--;
            out.append("if not __okT then\n");
            emitTransferDispatch(op, payload.tryBlock(), "  ", "__resT");
            out.append("  if type(__resT) == \"table\" and __resT[__dealCarrierKeys.d] then\n");

            // The DEAL error is an error identity from here on: the __re
            // mark makes a rethrow of this value re-raise it verbatim
            // (code/message, origin, expected/actual, frames, and any cause
            // preserved unchanged), and it tells an enclosing catch that
            // the rethrow is a transported failure — never a new failure
            // that links that catch's own caught failure as its cause.
            out.append("    __resT.__re = true\n");
            // The stable transport snapshot: code/message are the live
            // identity's current fields, while origin, expected/actual,
            // frames and the nested cause are the failure's own at catch
            // time. A cause linked from here never changes retroactively
            // when the Error alias is edited (JVM/Oracle parity); the
            // nested cause is itself a snapshot or absent (cause links are
            // the only writer of the field and always link this snapshot
            // form).
            out.append("    local ").append(caughtIdentity)
                .append(" = {[__dealCarrierKeys.d] = true, name = __resT.name, code = __resT.code, m = __resT.m, ")
                .append("o = __resT.o, e = __resT.e, a = __resT.a, ")
                .append("f = __resT.f, cause = __resT.cause}\n");
            out.append("    ").append(cellName).append(" = ")
                .append(sharedCatchCell ? "{__resT}" : "__resT").append("\n");
            tryDepth++;
            out.append("    __okT, __terrT = pcall(function()\n");
            emitBlockOps(payload.catchBlock());
            out.append("    end)\n");
            tryDepth--;
            out.append("    if not __okT then\n");

            emitTransferDispatch(op, payload.catchBlock(), "      ", "__terrT");
            // A transported rethrow (any previously caught error, not
            // only this handler's caught one) keeps its own identity and
            // gains no cause; a new failure raised in the catch block is
            // the replacement failure and links the caught failure as its
            // cause (frames/code/message/origin unchanged). The link is
            // committed ON THE FAILING CARRIER ITSELF whenever that carrier
            // is an Error-transport table — a user-thrown constructed Error
            // keeps the spec's reference-identical class instance (the
            // enclosing catch binding and every alias observe one object),
            // and a generated failure arm keeps its own carrier provenance
            // marks (its message and expected/actual fields are the
            // compiler-generated descriptor content, never a claimed copy).
            // Only a foreign carrier (a raw non-Error table raised by a
            // host) takes the copied wrapper, whose mark-free shape keeps
            // the authored raise authored.
            out.append("      if type(__terrT) == \"table\" and __terrT.__re"
                + " then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op,
                "__errtext(__terrT)");
            out.append("        error(__terrT, 0)\n");
            out.append("      elseif type(__terrT) == \"table\" and "
                + "__terrT[__dealCarrierKeys.d] then\n");
            out.append("        __terrT.cause = ").append(caughtIdentity)
                .append("\n");
            emitFailureEvent(op.opId(), op.kind().name(), op,
                "__errtext(__terrT)");
            out.append("        error(__terrT, 0)\n");
            out.append("      else\n");
            out.append("        __wrappedT = {[__dealCarrierKeys.d] = true, name = __terrT.name, code = __terrT.code, "
                + "m = __terrT.m, o = __terrT.o, e = __terrT.e, a = __terrT.a, "
                + "f = __terrT.f, g = __terrT.g, gm = __terrT.gm, cause = "
                + caughtIdentity + "}\n");
            emitFailureEvent(op.opId(), op.kind().name(), op,
                "__errtext(__wrappedT)");
            out.append("        error(__wrappedT, 0)\n");
            out.append("      end\n");
            out.append("    end\n");
            out.append("  else\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resT)");
            out.append("    error(__resT, 0)\n");
            out.append("  end\n");
            out.append("end\n");
            emitPlainSuccess(op);
        }

        /**
         * The transfer dispatch after a pcall-wrapped block: the block's
         * BREAK/CONTINUE/RETURN ops (recursively) signalled through the
         * pcall boundary re-apply their static transfers here. The
         * {@code errorVar} names the pcall result the dispatch reads —
         * {@code __resT} for the try block, {@code __terrT} for the catch
         * block (its own pcall).
         *
         * <p>A transfer is applied at the level where its target label is
         * defined in the same emitted Lua function: a target inside the
         * level's own function takes the emitted jump, while a target
         * outside the nearest enclosing protected body crosses that body as
         * the re-raised marker (the next enclosing dispatch owns the jump) —
         * no emitted jump may reference a label outside its emitted
         * function.</p>
         */
        private void emitTransferDispatch(SemanticOp tryOp, BlockId block, String pad,
                                          String errorVar) {
            List<SemanticOp> transfers = new ArrayList<>();
            collectTransfers(block, transfers);
            if (transfers.isEmpty()) {
                return;
            }
            out.append(pad).append("if type(").append(errorVar)
                .append(") == \"table\" and ").append(errorVar).append(".__tr then\n");
            for (SemanticOp transfer : transfers) {
                switch (transfer.kind()) {
                    case BREAK -> {
                        KindPayload.BreakPayload breakPayload =
                            (KindPayload.BreakPayload) transfer.payload();
                        SemanticOp targetLoop = opsById.get(breakPayload.loopId());
                        boolean visible = transferTargetVisible(tryOp, targetLoop);
                        out.append(pad).append("  if ").append(errorVar)
                            .append(".t == \"break\" and ").append(errorVar)
                            .append(".id == ")
                            .append(breakPayload.loopId().id()).append(" then\n");
                        emitPlainSuccess(tryOp);
                        emitTransferClosures(tryOp, targetLoop, !visible);
                        out.append(pad).append("    ").append(visible
                            ? "goto " + loopExit(breakPayload.loopId())
                            : "error(" + errorVar + ", 0)").append("\n");
                        out.append(pad).append("  end\n");
                    }
                    case CONTINUE -> {
                        KindPayload.ContinuePayload continuePayload =
                            (KindPayload.ContinuePayload) transfer.payload();
                        SemanticOp targetLoop = opsById.get(continuePayload.loopId());
                        boolean visible = transferTargetVisible(tryOp, targetLoop);
                        out.append(pad)
                            .append("  if ").append(errorVar)
                            .append(".t == \"continue\" and ").append(errorVar)
                            .append(".id == ")
                            .append(continuePayload.loopId().id()).append(" then\n");
                        emitPlainSuccess(tryOp);
                        emitTransferClosures(tryOp, targetLoop, !visible);
                        out.append(pad).append("    ").append(visible
                            ? "goto " + loopCont(continuePayload.loopId())
                            : "error(" + errorVar + ", 0)").append("\n");
                        out.append(pad).append("  end\n");
                    }
                    case RETURN -> {
                        // The return trampoline label lives at the enclosing
                        // function's top level: it is visible here exactly
                        // when this level is not inside a protected body.
                        boolean visible = transferTargetVisible(tryOp, null);
                        out.append(pad)
                            .append("  if ").append(errorVar)
                            .append(".t == \"return\" then\n");
                        emitPlainSuccess(tryOp);
                        emitTransferClosures(tryOp, null, !visible);
                        out.append(pad).append("    ").append(visible
                            ? "return " + errorVar + ".v"
                            : "error(" + errorVar + ", 0)").append("\n");
                        out.append(pad).append("  end\n");
                    }
                    default -> {
                    }
                }
            }
            out.append(pad).append("  error(").append(errorVar).append(", 0)\n");
            out.append(pad).append("end\n");
        }

        private void emitThrow(SemanticOp op) {
            KindPayload.ThrowPayload payload = (KindPayload.ThrowPayload) op.payload();
            emitStart(op);
            // The supplied Error value's own origin and transport win
            // whenever it is an error identity (a caught error, or an error
            // that already crossed a return/parameter): the identical value
            // is re-raised, so code/message, origin, expected/actual, frames
            // and any cause are preserved unchanged and no cause is
            // invented. A constructed Error carries no origin: the THROW
            // origin, the active frames and the absent expected/actual/cause
            // materialize ON THE IDENTICAL Error value (the spec's
            // reference-identical class instance, so the catch binding and
            // every alias observe one object and a field write stays
            // visible through all of them), never on a replacement carrier
            // and never with an invented value for an absent field.
            String value = slot(payload.errorValue());
            out.append("if type(").append(value).append(") == \"table\" and ")
                .append(value).append(".__re then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op,
                "__errtext(" + value + ")");
            out.append("  error(").append(value).append(", 0)\n");
            out.append("else\n");
            out.append("  ").append(value).append(".code = ").append(value).append(".name\n");
            out.append("  ").append(value).append(".o = ")
                .append(luaString(originOf(op))).append("\n");
            out.append("  ").append(value).append(".e = nil\n");
            out.append("  ").append(value).append(".a = nil\n");
            out.append("  ").append(value).append(".f = __framesText()\n");
            out.append("  ").append(value).append(".cause = nil\n");
            emitFailureEvent(op.opId(), op.kind().name(), op,
                "__errtext(" + value + ")");
            out.append("  error(").append(value).append(", 0)\n");
            out.append("end\n");
        }

        private void emitReturn(SemanticOp op) {
            KindPayload.ReturnPayload payload = (KindPayload.ReturnPayload) op.payload();
            SemanticOp boundary = opsById.get(payload.returnBoundaryOpId());
            KindPayload.BoundaryPayload boundaryPayload =
                (KindPayload.BoundaryPayload) boundary.payload();
            emitStart(op);
            String value = payload.value() == null ? "nil" : slot(payload.value());
            out.append("__rvT = ").append(value).append("\n");
            emitBoundaryStart(boundary, "__rvT", boundaryPayload.descriptor());
            // The body-local return cell's own failure projection: the cell
            // projection carries the cell's origin (the callee's RETURN), the
            // boundary and the RETURN op emit their FAILURE terminals, and the
            // identical error propagates (the semantic oracle's
            // runBoundaryChild + the owning-op FAILURE).
            emitBoundaryAdmission(op, boundary, "__rvT", "__chkB");
            out.append("__rvcT = __chkB\n");
            emitBoundarySuccess(boundary, "__rvcT", boundaryPayload.descriptor());
            emitPlainSuccess(op);
            if (!transferTargetVisible(op, null)) {
                emitTransferClosures(op, null, true);
                out.append("error({__tr = true, t = \"return\", v = __rvcT}, 0)\n");
            } else {
                emitTransferClosures(op, null, false);
                if (currentFunctionId != null) {
                    // Jump to the function's return trampoline — the last
                    // statement of the closure body. A raw Lua return
                    // would be followed by a structure's closing label
                    // (a return inside a branch/loop/for-each block) or by
                    // the trampoline label itself (a top-level return
                    // before the tail) — both invalid Lua.
                    out.append("goto ").append(returnLabel(currentFunctionId))
                        .append("\n");
                } else {
                    // Defensive: a RETURN outside any factory emission
                    // (never produced by the walk) keeps the plain form.
                    out.append("return __rvcT\n");
                }
            }
        }

        private void emitBreak(SemanticOp op) {
            KindPayload.BreakPayload payload = (KindPayload.BreakPayload) op.payload();
            emitStart(op);
            emitPlainSuccess(op);
            SemanticOp targetLoop = opsById.get(payload.loopId());
            if (transferTargetVisible(op, targetLoop)) {
                emitTransferClosures(op, targetLoop, false);
                out.append("goto ").append(loopExit(payload.loopId())).append("\n");
            } else {
                emitTransferClosures(op, targetLoop, true);
                out.append("error({__tr = true, t = \"break\", id = ")
                    .append(payload.loopId().id()).append("}, 0)\n");
            }
        }

        private void emitContinue(SemanticOp op) {
            KindPayload.ContinuePayload payload = (KindPayload.ContinuePayload) op.payload();
            emitStart(op);
            emitPlainSuccess(op);
            SemanticOp targetLoop = opsById.get(payload.loopId());
            if (transferTargetVisible(op, targetLoop)) {
                emitTransferClosures(op, targetLoop, false);
                out.append("goto ").append(loopCont(payload.loopId())).append("\n");
            } else {
                emitTransferClosures(op, targetLoop, true);
                out.append("error({__tr = true, t = \"continue\", id = ")
                    .append(payload.loopId().id()).append("}, 0)\n");
            }
        }

        private void emitDiscard(SemanticOp op) {
            emitStart(op);
            emitPlainSuccess(op);
        }

        /**
         * {@code EXPORT_PUBLISH} — the checked {@code MODULE_EXPORT}
         * boundary (its owned child) then the export-table publication of
         * the callable function value (the wrapper's closure, unwrapped
         * so a retained caller can invoke it directly) plus the
         * compiler-owned {@code __val} field carrying the published value
         * itself (M2: the compiled read's resolution source; the
         * {@code f} projection stays the retained-caller ABI's raw
         * callable).
         */
        private void emitExportPublish(SemanticOp op) {
            KindPayload.ExportPublishPayload payload =
                (KindPayload.ExportPublishPayload) op.payload();
            emitStart(op);
            SemanticOp boundary = boundaryChildOf(op);
            if (boundary != null) {
                KindPayload.BoundaryPayload boundaryPayload =
                    (KindPayload.BoundaryPayload) boundary.payload();
                emitBoundaryStart(boundary, slot(payload.value()),
                    boundaryPayload.descriptor());
                out.append("__chk = ")
                    .append(bcheckExpr(boundaryPayload.descriptor(),
                        slot(payload.value())))
                    .append("\n");
                emitBoundarySuccess(boundary, "__chk", boundaryPayload.descriptor());
            }
            out.append("__exportSurfaces[")
                .append(luaString(emittingModulePath(op)))
                .append("][").append(luaString(payload.name()))
                .append("] = {[__dealCarrierKeys.kind] = \"function\", sig = ")
                .append(luaString(payload.descriptor().canonicalSpecText()))
                .append(", f = ").append(exportCallable(op, payload))
                .append(", [__dealCarrierKeys.val] = ").append(slot(payload.value()))
                .append("}\n");
            // The publication records the entry's key in the surface's own
            // order discipline: the module's declared exports are its
            // surface's entries in declaration order (K15 item 1), so
            // TABLE_KEYS and the JSON walker read the module's table.
            out.append("__orderAdd(__exportSurfaces[")
                .append(luaString(emittingModulePath(op))).append("], ")
                .append(luaString(payload.name())).append(")\n");
            emitPlainSuccess(op);
        }

        /**
         * The published {@code f} projection of one export (the
         * retained-caller ABI). A sync export publishes its unwrapped
         * closure. An exported async declaration publishes a variadic
         * wrapper that captures its call arguments and forwards them
         * with their exact count into the declaration's own async
         * operation (the published callable ABI keeps delivering the
         * declared parameters): the reserved {@code EXTERNAL_ENTRY}
         * activation (the same dispatch key every in-project async link
         * uses) is driven to completion through the deployed runtime's
         * {@code async_start}, so the carried sig {@code async()->R} and
         * the returned value agree with the runtime half's host contract
         * — a raw body call would return the completion value of a
         * synchronous execution and the host half would reject it as a
         * non-operation. The activation's completion is projected into the
         * deployed runtime's own representation ({@link
         * #ASYNC_EXPORT_COMPLETION_PRELUDE}) before the runtime half's
         * canonical matcher and the chunk-published encoder observe it.
         * The declaration's declared scalar-number return is passed along
         * with the completion: the projection hands the encoder the
         * completion's own numeric variant (a numeric carrier's kind, the
         * declared {@code number} type for a plain number), so a scalar
         * number completion spells through the shared walker's canonical
         * decimal like the JVM sibling's boxed double, never through the
         * lossy default. The runtime is required lazily, inside the
         * wrapper, so a chunk that only carries the export surface keeps
         * loading without a deployed runtime.
         */
        private String exportCallable(SemanticOp op,
                KindPayload.ExportPublishPayload payload) {
            SemanticOp entry = asyncExportEntry(payload.module(), payload.name());
            if (!(payload.descriptor() instanceof RuntimeDescriptor.Func func)
                    || !func.isAsync()
                    || entry == null) {
                return "__unfn(" + slot(payload.value()) + ")";
            }
            // The wrapper drives the declaration's activation through the
            // owning chunk's own dispatch field (the one factory store),
            // never through the process-wide __asyncEntries name: a
            // retained export must keep its own chunk's entry when a
            // second chunk of the same process loads, and the chunk's own
            // field is the identical function the chunk also publishes
            // under the shared key for the cross-module link and the
            // scenario drivers.
            return "function(...) local __rtAsync = require(\"deal.runtime\");"
                + " local __en = select(\"#\", ...); local __ea = {...};"
                + " return __rtAsync.async_start(function() return"
                + " __asyncExportCompletion(__rtAsync, "
                + FACTORY_TABLE + ".E" + entry.opId().id()
                + "(nil, true, unpack(__ea, 1, __en)), "
                + (numberScalarReturn(func.returnType()) ? "true" : "false")
                + ") end) end";
        }

        /**
         * Whether the declaration's async return type is the {@code
         * number} scalar (optionally nullable). A plain number completion
         * of such a declaration carries the shared value model's number
         * variant, so the completion encoder spells it through the
         * walker's canonical decimal text — the JVM sibling's {@code
         * Double} text — never through the default {@code tostring}
         * spelling (a lossy {@code %.14g} for a top-level scalar). An
         * {@code int} return keeps the integer spelling, and a container
         * return carries its own per-slot variant marks.
         */
        private static boolean numberScalarReturn(RuntimeDescriptor descriptor) {
            RuntimeDescriptor inner = descriptor
                    instanceof RuntimeDescriptor.Nullable nullable
                ? nullable.inner() : descriptor;
            return inner == RuntimeDescriptor.Number.INSTANCE;
        }

        /**
         * Whether the emitted chunk publishes at least one async-export
         * wrapper: an exported async declaration carrying its recorded
         * async {@code EXTERNAL_ENTRY}. The wrapper's completion
         * projection helper is emitted exactly when one exists.
         */
        private boolean carriesAsyncExportWrapper() {
            for (LoweredModuleUnit moduleUnit : units.values()) {
                for (SemanticOp candidate : moduleUnit.ops()) {
                    if (candidate.kind() != SemanticOpKind.EXPORT_PUBLISH) {
                        continue;
                    }
                    KindPayload.ExportPublishPayload payload =
                        (KindPayload.ExportPublishPayload) candidate.payload();
                    if (payload.descriptor() instanceof RuntimeDescriptor.Func func
                            && func.isAsync()
                            && asyncExportEntry(payload.module(), payload.name())
                                != null) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * The statically known identity of the module that emits an op:
         * the export surface's key. An op with no owning module is a
         * producer defect, never a path guess.
         */
        private String emittingModulePath(SemanticOp op) {
            ModuleId moduleId = opModule.get(op.opId());
            if (moduleId == null) {
                throw rejectedOp(op, "the op " + op.opId()
                    + " has no owning module (the export-surface key is the emitting "
                    + "module's identity — a producer defect, never a path guess)");
            }
            return moduleId.path();
        }

        /**
         * {@code EXTERNAL_ENTRY} — the callee-unit invocation record of a
         * function callable across a shared/shadow edge: the exports table
         * already publishes the callable value under the export name, so
         * the record needs no runtime action.
         */
        private void emitExternalEntryRecord(SemanticOp op) {
            emitStart(op);
            emitPlainSuccess(op);
        }

        /**
         * CALLBACK_INVOKE (E6, D13 host-driven dispatch): one per-unit
         * entry function the scenario host invokes top-level with
         * scripted arguments. The entry emits its own START (the
         * scripted argument inputs, no parentOpId — the scenario step
         * triggers it), runs the {@code HOST_TO_DEAL} parameter
         * boundaries in one-based order, executes the bound
         * {@link FunctionExecutionBinding} (a DEAL body, or the D15
         * adapter protocol with the leading-M projection), and closes
         * with the op's terminal (SUCCESS with the checked value, or
         * FAILURE with the propagated error). The single
         * {@code DEAL_TO_HOST} return boundary runs by the executed
         * body's {@code RETURN} (its payload names this op as the
         * enclosing invocation). The block walk never runs the entry.
         */
        private void emitCallbackInvoke(SemanticOp op) {
            KindPayload.CallbackInvokePayload payload =
                (KindPayload.CallbackInvokePayload) op.payload();
            FunctionExecutionBinding binding = unit.functionBindings().get(
                new FunctionAllocationIdentity(payload.function().id()));
            if (binding == null) {
                throw rejectedOp(op, "CALLBACK_INVOKE " + op.opId()
                    + " resolves no FunctionExecutionBinding (producer defect)");
            }
            String entry = "cb" + op.opId().id();
            out.append("__callbacks[").append(luaString(entry))
                .append("] = function(...)\n");
            out.append("  local __cargs = {...}\n");
            if (trace) {
                StringBuilder inputs = new StringBuilder();
                for (int i = 0; i < payload.parameterBoundaryOpIds().size(); i++) {
                    if (i > 0) {
                        inputs.append(", ");
                    }
                    inputs.append("__hostAtom(__cargs[").append(i + 1).append("])");
                }
                out.append("  __ev(").append(luaString(opKey(op.opId())))
                    .append(", \"START\", ")
                    .append(luaString(op.kind().name())).append(", ")
                    .append(luaString(op.contract().canonicalDigest()))
                    .append(", \"-\", {").append(inputs).append("}, nil, nil)\n");
            }
            for (int i = 0; i < payload.parameterBoundaryOpIds().size(); i++) {
                SemanticOp boundary = opsById.get(payload.parameterBoundaryOpIds().get(i));
                KindPayload.BoundaryPayload boundaryPayload =
                    (KindPayload.BoundaryPayload) boundary.payload();
                if (trace) {
                    out.append("  __ev(").append(luaString(opKey(boundary.opId())))
                        .append(", \"START\", \"BOUNDARY\", ")
                        .append(luaString(boundary.contract().canonicalDigest()))
                        .append(", ")
                        .append(luaString(parentKey(boundary.origin().parentOpId())))
                        .append(", {__hostAtom(__cargs[").append(i + 1)
                        .append("])}, nil, nil)\n");
                }
                out.append("  __okB, __chkB = pcall(__bcheck, ")
                    .append(bcheckArgs(boundaryPayload.descriptor(),
                        "__cargs[" + (i + 1) + "]"))
                    .append(")\n");
                out.append("  if not __okB then\n");
                out.append("    __chkB.o = ")
                    .append(luaString(originOf(boundary))).append("\n");
                out.append("    if __chkB.cause then __chkB.cause.o = __chkB.o end\n");
                if (trace) {
                    emitFailureEvent(boundary.opId(), "BOUNDARY", boundary,
                        "__errtext(__chkB)");
                    emitFailureEvent(op.opId(), op.kind().name(), op,
                        "__errtext(__chkB)");
                }
                out.append("    error(__chkB, 0)\n");
                out.append("  end\n");
                if (trace) {
                    out.append("  __ev(").append(luaString(opKey(boundary.opId())))
                        .append(", \"SUCCESS\", \"BOUNDARY\", ")
                        .append(luaString(boundary.contract().canonicalDigest()))
                        .append(", ")
                        .append(luaString(parentKey(boundary.origin().parentOpId())))
                        .append(", {}, __atom(")
                        .append(luaString(staticKind(boundaryPayload.descriptor())))
                        .append(", __chkB), nil)\n");
                }
                out.append("  __cargs[").append(i + 1).append("] = __chkB\n");
            }
            switch (binding) {
                case FunctionExecutionBinding.LoweredBody body -> {
                    LoweredFunction function = functionOf(body.functionId());
                    List<BindingGeneration> captures = function == null
                        ? List.of() : function.captures();
                    StringBuilder caps = new StringBuilder();
                    for (BindingGeneration capture : captures) {
                        if (caps.length() > 0) {
                            caps.append(", ");
                        }
                        caps.append(captureArg(capture));
                    }
                    out.append("  __okT, __resT = pcall(")
                        .append(fnFactory(body.functionId())).append("(")
                        .append(caps).append(")");
                    for (int i = 0; i < payload.parameterBoundaryOpIds().size(); i++) {
                        out.append(", __cargs[").append(i + 1).append("]");
                    }
                    out.append(")\n");
                    out.append("  if not __okT then\n");
                    if (trace) {
                        emitFailureEvent(op.opId(), op.kind().name(), op,
                            "__errtext(__resT)");
                    }
                    out.append("    error(__resT, 0)\n");
                    out.append("  end\n");
                }
                case FunctionExecutionBinding.AdapterBinding adapter -> {
                    String adapterSlot =
                        slot((ValueId) opsById.get(adapter.adaptOpId()).result());
                    out.append("  __okT, __resT = pcall(").append(adapterSlot)
                        .append("[__dealCarrierKeys.fn], ").append(adapterSlot).append(", ")
                        .append(luaString(originOf(op)));
                    for (int i = 0; i < payload.parameterBoundaryOpIds().size(); i++) {
                        out.append(", __cargs[").append(i + 1).append("]");
                    }
                    out.append(")\n");
                    out.append("  if not __okT then\n");
                    if (trace) {
                        emitFailureEvent(op.opId(), op.kind().name(), op,
                            "__errtext(__resT)");
                    }
                    out.append("    error(__resT, 0)\n");
                    out.append("  end\n");
                }
                case FunctionExecutionBinding.HostFunction host ->
                    emitHostCallbackInvoke(op, payload,
                        "__exportSurfaces[" + luaString(host.hostModuleId().path())
                            + "][" + luaString(host.exportName()) + "]");
                case FunctionExecutionBinding.HostFunctionValue hostValue -> {
                    SemanticOp crossing = opsById.get(
                        hostValue.materializingBoundaryOpId());
                    if (crossing == null
                            || !(crossing.payload()
                                instanceof KindPayload.BoundaryPayload boundary)) {
                        throw rejectedOp(op, "CALLBACK_INVOKE "
                            + op.opId() + " names the materializing host crossing "
                            + hostValue.materializingBoundaryOpId()
                            + ", which is not a boundary op of the emitted closure"
                            + " (a producer defect)");
                    }
                    emitHostCallbackInvoke(op, payload, slot(boundary.input()));
                }
                default -> throw rejectedOp(op, "CALLBACK_INVOKE "
                    + op.opId() + " resolves a binding outside the statically-resolved "
                    + "slice: " + binding);
            }
            if (trace) {
                out.append("  __ev(").append(luaString(opKey(op.opId())))
                    .append(", \"SUCCESS\", ")
                    .append(luaString(op.kind().name())).append(", ")
                    .append(luaString(op.contract().canonicalDigest()))
                    .append(", \"-\", {}, __atom(")
                    .append(luaString(staticKind(payload.descriptor().returnType())))
                    .append(", __resT), nil)\n");
            }
            out.append("  return __resT\n");
            out.append("end\n");
        }

        private void emitHostCallbackInvoke(SemanticOp op,
                KindPayload.CallbackInvokePayload payload, String target) {
            StringBuilder args = new StringBuilder();
            for (int i = 0; i < payload.parameterBoundaryOpIds().size(); i++) {
                if (args.length() > 0) {
                    args.append(", ");
                }
                args.append("__cargs[").append(i + 1).append("]");
            }
            out.append("  __okT, __resT = pcall(").append(target).append(".f");
            if (args.length() > 0) {
                out.append(", ").append(args);
            }
            out.append(", ").append(spanTripletArgs(op)).append(")\n");
            out.append("  if not __okT then\n");
            out.append("    __resT = __hostError(__resT, ")
                .append(luaString(originOf(op))).append(")\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resT)");
            out.append("    error(__resT, 0)\n");
            out.append("  end\n");
            if (payload.returnBoundaryOpId() != null) {
                SemanticOp boundary = opsById.get(payload.returnBoundaryOpId());
                KindPayload.BoundaryPayload boundaryPayload =
                    (KindPayload.BoundaryPayload) boundary.payload();
                emitBoundaryStart(boundary, "__resT", boundaryPayload.descriptor());
                out.append("  __okB, __chkB = pcall(__bcheck, ")
                    .append(bcheckArgs(boundaryPayload.descriptor(), "__resT"))
                    .append(")\n");
                out.append("  if not __okB then\n");
                out.append("    __chkB.o = ")
                    .append(luaString(originOf(boundary))).append("\n");
                emitFailureEvent(boundary.opId(), "BOUNDARY", boundary,
                    "__errtext(__chkB)");
                emitFailureEvent(op.opId(), op.kind().name(), op,
                    "__errtext(__chkB)");
                out.append("    error(__chkB, 0)\n");
                out.append("  end\n");
                out.append("  __resT = __chkB\n");
                emitBoundarySuccess(boundary, "__resT", boundaryPayload.descriptor());
            }
        }

        // -- async (E4, D13) ----------------------------------------------------------

        /** The canonical token atom of an ASYNC_START/EXTERNAL_ENTRY SUCCESS. */
        private String tokenAtom(AsyncTokenId token) {
            return switch (token) {
                case AsyncTokenId.Canonical canonical -> "tok:" + canonical.tokenId()
                    + ":" + canonical.owner().name();
                case AsyncTokenId.Alias alias -> "alias:" + alias.tokenId() + "->"
                    + alias.canonical().tokenId();
            };
        }

        /** SUCCESS with a raw output atom expression (token atoms). */
        private void emitTokenSuccess(SemanticOp op, String atomExpr) {
            out.append("__ev(").append(luaString(opKey(op.opId())))
                .append(", \"SUCCESS\", ").append(luaString(op.kind().name()))
                .append(", ").append(luaString(op.contract().canonicalDigest()))
                .append(", ").append(luaString(parentKey(op.origin().parentOpId())))
                .append(", {}, ").append(atomExpr).append(", nil)\n");
        }

        /** A boundary START event with a raw input atom expression. */
        private void emitBoundaryStartAtom(SemanticOp boundary, String atomExpr) {
            out.append("__ev(").append(luaString(opKey(boundary.opId())))
                .append(", \"START\", \"BOUNDARY\", ")
                .append(luaString(boundary.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(boundary.origin().parentOpId())))
                .append(", {").append(atomExpr).append("}, nil, nil)\n");
        }

        /** A boundary SUCCESS event with a raw output atom expression. */
        private void emitBoundarySuccessAtom(SemanticOp boundary, String atomExpr) {
            out.append("__ev(").append(luaString(opKey(boundary.opId())))
                .append(", \"SUCCESS\", \"BOUNDARY\", ")
                .append(luaString(boundary.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(boundary.origin().parentOpId())))
                .append(", {}, ").append(atomExpr).append(", nil)\n");
        }

        /**
         * ASYNC_START (E4, D13 task creation): the parameter boundaries
         * (the complete xN set under RUN — zero under
         * ELIDED_BY_ADAPTER), then exactly one task record per call. A
         * DEAL body task is a coroutine wrapping the body-task closure
         * (the canonical {@code AsyncTokenId} is the task record); an
         * adapter-over-async task resolves the D15 source, checks the
         * source signature, and executes the nested source op; a host
         * operation starts through the artifact's host-seam dispatch
         * entry (bad handle → the op's own E8010
         * {@code ASYNC_OPERATION_HANDLE}); an external operation starts
         * through the callee artifact's async-entry dispatch entry. The
         * op's terminal publishes the canonical/alias token atom.
         */
        private void emitAsyncStart(SemanticOp op) {
            KindPayload.AsyncStartPayload payload =
                (KindPayload.AsyncStartPayload) op.payload();
            AsyncTokenId token = (AsyncTokenId) op.result();
            emitStart(op);
            // The argument carrier: the boundary-checked values (RUN) or
            // the raw operand values (ELIDED_BY_ADAPTER) — a fresh table
            // per execution, captured by the task record. Each declared
            // parameter cell publishes its own FAILURE (with the owning
            // ASYNC_START's) at the boundary's origin before the error
            // propagates, exactly the oracle's boundary-child pair. Every
            // recorded argument is stored at its own one-based position —
            // never appended through Lua's length operator, which cannot
            // append a nil: an admitted language null is the chunk's raw
            // nil, so an appended nil would leave no slot and every
            // following argument would occupy the wrong position. The
            // recorded count travels on the carrier's own __argn field,
            // because a table holding a nil in a middle position has no
            // reliable length.
            if (payload.parameterBoundaryMode() == ParameterBoundaryMode.RUN) {
                out.append("S.__sa").append(op.opId().id()).append(" = {}\n");
                boolean hostRuntime = bindsHostRuntime();
                int position = 0;
                for (OpId boundaryId : payload.parameterBoundaryOpIds()) {
                    position++;
                    SemanticOp boundary = opsById.get(boundaryId);
                    KindPayload.BoundaryPayload boundaryPayload =
                        (KindPayload.BoundaryPayload) boundary.payload();
                    // A recorded HOST_PARAMETER cell of the host prelude
                    // runs the same declared parameter cell its sync
                    // sibling runs — the loaded wrapper's own matcher
                    // through the pinned E8010 template, including the
                    // language-null admission at a declared null/nullable
                    // position and the closed rejection at an incompatible
                    // descriptor — so the oracle's host parameter arm and
                    // this artifact agree byte-exact. Every other boundary
                    // (and a session without the host prelude) keeps the
                    // general typed-boundary check.
                    boolean hostCell = hostRuntime
                        && boundary.failurePolicy()
                            == FailurePolicyId.HOST_PARAMETER;
                    String input = slot(boundaryPayload.input());
                    String desc = boundaryPayload.descriptor().canonicalSpecText();
                    String origin = luaString(originOf(boundary));
                    emitBoundaryStart(boundary, input,
                        boundaryPayload.descriptor());
                    if (hostCell
                            && isFunctionPosition(boundaryPayload.descriptor())) {
                        out.append("__okB, __chkB = pcall(__hostFnParam, ")
                            .append(luaString(desc)).append(", ")
                            .append(luaString(innerFunctionText(
                                boundaryPayload.descriptor())))
                            .append(", ").append(position).append(", ")
                            .append(input).append(", ").append(origin)
                            .append(")\n");
                    } else if (hostCell) {
                        out.append("__okB, __chkB = pcall(__hostParamCell, ")
                            .append(luaString(desc)).append(", ").append(position)
                            .append(", ").append(input).append(", ").append(origin)
                            .append(")\n");
                    } else {
                        out.append("__okB, __chkB = pcall(__bcheck, ")
                            .append(bcheckArgs(boundaryPayload.descriptor(), input))
                            .append(")\n");
                    }
                    out.append("if not __okB then\n");
                    out.append("  __chkB.o = ").append(origin).append("\n");
                    emitFailureEvent(boundary.opId(), "BOUNDARY", boundary,
                        "__errtext(__chkB)");
                    emitFailureEvent(op.opId(), op.kind().name(), op,
                        "__errtext(__chkB)");
                    out.append("  error(__chkB, 0)\n");
                    out.append("end\n");
                    if (hostCell) {
                        // The declared-kind atom of a host parameter cell:
                        // both language-null sentinels atomize as "null",
                        // exactly like the oracle's host parameter
                        // boundary SUCCESS.
                        emitBoundarySuccessAtom(boundary, "__hostCellAtom("
                            + luaString(staticKind(boundaryPayload.descriptor()))
                            + ", __chkB)");
                    } else {
                        emitBoundarySuccess(boundary, "__chkB",
                            boundaryPayload.descriptor());
                    }
                    out.append("S.__sa").append(op.opId().id())
                        .append("[").append(position).append("] = __chkB\n");
                }
                out.append("S.__sa").append(op.opId().id())
                    .append(".__argn = ").append(position).append("\n");
            } else {
                out.append("S.__sa").append(op.opId().id()).append(" = {");
                for (int i = 0; i < op.operands().size(); i++) {
                    if (i > 0) {
                        out.append(", ");
                    }
                    out.append(slot(op.operands().get(i)));
                }
                out.append("}\n");
                out.append("S.__sa").append(op.opId().id()).append(".__argn = ")
                    .append(op.operands().size()).append("\n");
            }
            if (payload.callee() instanceof KindPayload.CallCallee.Dynamic dynamic) {

                emitDynamicAsyncStart(op, payload, dynamic, token);
                emitTokenSuccess(op, luaString(tokenAtom(token)));
                return;
            }
            FunctionExecutionBinding binding = switch (payload.callee()) {
                case KindPayload.CallCallee.Static staticCallee -> staticCallee.binding();
                case KindPayload.CallCallee.Indirect indirect -> {
                    FunctionExecutionBinding resolved = executionBindingOfIdentity(indirect.callee());
                    if (resolved == null) {
                        throw rejectedOp(op, "ASYNC_START " + op.opId()
                            + " resolves the indirect callee identity " + indirect.callee()
                            + " to no registered FunctionExecutionBinding (producer defect)");
                    }
                    yield resolved;
                }
                default -> throw rejectedOp(op, "ASYNC_START " + op.opId()
                    + " resolves a callee outside the statically-resolved slice: "
                    + payload.callee());
            };
            switch (binding) {
                case FunctionExecutionBinding.LoweredBody body -> {
                    LoweredFunction function = functionOf(body.functionId());
                    List<BindingGeneration> captures = function == null
                        ? List.of() : function.captures();
                    StringBuilder caps = new StringBuilder();
                    for (BindingGeneration capture : captures) {
                        if (caps.length() > 0) {
                            caps.append(", ");
                        }
                        caps.append(captureArg(capture));
                    }
                    out.append("__asyncStartBodyTask(").append(token.tokenId())
                        .append(", \"DEAL_BODY_TASK\", coroutine.create(function()\n");
                    // The task's body execution is the async counterpart of
                    // the synchronous invocation: a recursive await of the
                    // same body runs the nested task inline (the FIFO drain)
                    // while the enclosing invocation is still live, so the
                    // callee body's private slots are saved before the body
                    // runs and restored on the success and failure paths.
                    String savedState = emitInvocationStateSave(body.functionId(),
                        op.opId(), "  ");
                    out.append("  local __okA, __resA = pcall(");
                    if (payload.callee()
                            instanceof KindPayload.CallCallee.Indirect indirect) {
                        // The value-carried async invocation (a nested group
                        // member with creation-site captures): the closure
                        // value the binding holds runs its own invoker, whose
                        // captured cells are the ones its creation published —
                        // never a call-site re-resolution of a per-creation
                        // incarnation.
                        out.append("__unfn(").append(slot(indirect.callee())).append(")");
                    } else {
                        out.append(fnFactory(body.functionId())).append("(")
                            .append(caps).append(")");
                    }
                    out.append(", unpack(S.__sa").append(op.opId().id())
                        .append(", 1, S.__sa").append(op.opId().id())
                        .append(".__argn))\n");
                    emitInvocationStateRestore(body.functionId(), savedState, "  ");
                    out.append("  if not __okA then error(__resA, 0) end\n");
                    out.append("  return __resA\n");
                    out.append("end), S.__sa").append(op.opId().id()).append(")\n");
                }
                case FunctionExecutionBinding.AdapterBinding adapter -> {
                    // The outer adapter-over-async task (zero return
                    // boundaries of its own): the D15 source resolution
                    // and source-signature check, then the nested source
                    // op's full emission (its task queues under the FIFO
                    // drain — the outer task completes after it).
                    SemanticOp nested = nestedAsyncStartOf(op);
                    out.append("__asyncStartTask(").append(token.tokenId())
                        .append(", \"DEAL_BODY_TASK\", coroutine.create(function()\n");
                    out.append("  local __srcA = __adaptSource(")
                        .append(slot((ValueId) opsById.get(adapter.adaptOpId()).result()))
                        .append(")\n");
                    out.append("  __fncheck(__srcA, ")
                        .append(luaString(adapter.sourceSignature().canonicalSpecText()))
                        .append(", ").append(luaString(originOf(op))).append(")\n");
                    if (nested.payload() instanceof KindPayload.AsyncStartPayload nestedStart
                            && nestedStart.callee()
                                instanceof KindPayload.CallCallee.Indirect indirect) {
                        // The value-carried nested source start (a declared
                        // body source): the loaded D15 source carrier is
                        // published under the source's own closure identity,
                        // so the nested body task runs the source closure's
                        // invoker with its creation-site captured cells —
                        // never a call-site factory reconstruction from the
                        // adapter caller's frame.
                        out.append("  ").append(slot(indirect.callee()))
                            .append(" = __srcA\n");
                    } else if (nested.payload() instanceof KindPayload
                            .AsyncStartPayload nestedStart
                            && nestedStart.callee()
                                instanceof KindPayload.CallCallee.Dynamic dynamic) {
                        // The runtime-resolved nested source start (a
                        // call-result or otherwise materialized source): the
                        // loaded D15 source carrier is published under the
                        // source identity the adapter protocol resolved, so
                        // the nested start's runtime class dispatch runs the
                        // resolved source's own terminal.
                        out.append("  ").append(slot(dynamic.callee()))
                            .append(" = __srcA\n");
                    }
                    emitAsyncStart(nested);
                    out.append("  return nil\n");
                    out.append("end), S.__sa").append(op.opId().id()).append(")\n");
                }
                case FunctionExecutionBinding.HostFunction host -> {
                    if (hostSurface == null) {

                        emitAsyncHostSeamStart(op, token, host.hostModuleId().path(),
                            host.exportName());
                    } else {
                        emitAsyncHostStart(op, token,
                            hostSurfaceEntry(host.hostModuleId().path(),
                                host.exportName()));
                    }
                }
                case FunctionExecutionBinding.HostFunctionValue hostValue -> {
                    if (hostSurface == null) {
                        emitAsyncHostSeamStart(op, token,
                            hostValue.hostModuleId().path(),
                            "@value#" + hostValue.materializingBoundaryOpId().id());
                    } else {
                        emitAsyncHostStart(op, token,
                            hostValueTarget(op, hostValue));
                    }
                }
                case FunctionExecutionBinding.ExternalFunction external ->
                    emitAsyncExternalStart(op, token, payload.externalAsyncLink());

                case FunctionExecutionBinding.DynamicFunctionValue dynamic ->
                    throw rejectedOp(op, "ASYNC_START " + op.opId()
                        + " resolves the dynamic function value produced by "
                        + dynamic.materializingOpId() + " outside the dynamic arm (a "
                        + "DynamicFunctionValue names no execution class and is never a "
                        + "statically resolved callee — producer defect)");
            }
            emitTokenSuccess(op, luaString(tokenAtom(token)));
        }

        /**
         * One recorded declared argument position of a host-resolved
         * {@code ASYNC_START}: its declared descriptor and the emitted
         * origin literal of the parameter cell that admitted it.
         */
        private record AsyncHostStartCell(RuntimeDescriptor descriptor,
                                          String origin) {
        }

        /**
         * The declared-position projection of every completed argument of
         * one host-resolved {@code ASYNC_START} (the host-carrier crossing
         * table's position 3): one slot rewrite per recorded argument at its
         * own one-based carrier position, emitted after the recorded cells'
         * events and before the loaded entry call — the declared-position
         * operand shape {@code emitHostParameterCells} uses. The descriptors
         * are the recorded {@code HOST_PARAMETER} cells under {@code RUN}
         * (their admission is idempotent, so the projection re-admits
         * without changing a value an outer cell already admitted) and the
         * outer adapter start's leading recorded cells under
         * {@code ELIDED_BY_ADAPTER} (the nested source start records none;
         * the adapter creation rule makes the leading target parameter
         * types byte-equal to them). One crossing memo per start threads
         * every position, so two aliased arguments reach the host as one
         * object; the memo is dropped once every position is projected, so
         * the crossing's projected source objects are never retained past
         * the start.
         */
        private List<String> emitAsyncHostStartArguments(SemanticOp op,
                KindPayload.AsyncStartPayload payload, String indent) {
            String carrier = "S.__sa" + op.opId().id();
            int count = recordedArgCount(payload, op);
            List<AsyncHostStartCell> cells = asyncHostStartCells(op, payload, count);
            out.append(indent).append("__factories.__hostMemo = {}\n");
            for (int i = 0; i < count; i++) {
                AsyncHostStartCell cell = cells.get(i);
                String slot = carrier + "[" + (i + 1) + "]";
                out.append(indent).append(slot).append(" = __hostProjectArg(")
                    .append(luaString(cell.descriptor().canonicalSpecText()))
                    .append(", ").append(sourceTextOf(cell.descriptor()))
                    .append(", ").append(i + 1).append(", ").append(slot)
                    .append(", ").append(cell.origin()).append(", ")
                    .append(hostParamCellsOf(cell.descriptor())).append(")\n");
            }
            out.append(indent).append("__factories.__hostMemo = nil\n");
            List<String> args = new ArrayList<>();
            for (int i = 1; i <= count; i++) {
                args.add(carrier + "[" + i + "]");
            }
            return args;
        }

        /**
         * The declared descriptor and origin of every projected argument of
         * one host-resolved {@code ASYNC_START}. Under {@code RUN} they are
         * the recorded parameter cells in one-based order. Under
         * {@code ELIDED_BY_ADAPTER} they are the outer adapter start's
         * recorded cells' first {@code operands.size()} entries in recorded
         * order: {@code R-ELIDED-PLACEMENT} guarantees the parent is the
         * adapter-over-async {@code ASYNC_START} and the adapter creation
         * rule guarantees the leading {@code M} target parameter types are
         * exactly the source signature's {@code M} parameters, so their
         * canonical descriptor texts are byte-equal. A host-resolved nested
         * start with no adapter parent, or with more operands than the
         * parent records, is a fail-closed producer diagnostic — never an
         * unvalidated crossing.
         */
        private List<AsyncHostStartCell> asyncHostStartCells(SemanticOp op,
                KindPayload.AsyncStartPayload payload, int count) {
            if (payload.parameterBoundaryMode() == ParameterBoundaryMode.RUN) {
                List<AsyncHostStartCell> cells = new ArrayList<>();
                for (OpId boundaryId : payload.parameterBoundaryOpIds()) {
                    cells.add(asyncHostStartCell(op, boundaryId));
                }
                if (cells.size() != count) {
                    throw rejectedOp(op, "ASYNC_START " + op.opId() + " records "
                        + cells.size() + " parameter cell(s) for " + count
                        + " completed argument(s) (a producer defect)");
                }
                return cells;
            }
            OpId parentId = op.origin().parentOpId();
            SemanticOp parent = parentId == null ? null : opsById.get(parentId);
            if (parent == null
                    || parent.kind() != SemanticOpKind.ASYNC_START
                    || !(parent.payload()
                        instanceof KindPayload.AsyncStartPayload adapter)
                    || adapter.parameterBoundaryMode()
                        != ParameterBoundaryMode.RUN) {
                throw rejectedOp(op, "the nested host async start " + op.opId()
                    + " under ELIDED_BY_ADAPTER has no outer adapter"
                    + " ASYNC_START parent with recorded parameter cells"
                    + " (a producer defect)");
            }
            if (count > adapter.parameterBoundaryOpIds().size()) {
                throw rejectedOp(op, "the nested host async start " + op.opId()
                    + " forwards " + count + " leading argument(s) but its outer"
                    + " adapter start " + parent.opId() + " records only "
                    + adapter.parameterBoundaryOpIds().size()
                    + " parameter cell(s) (a producer defect)");
            }
            List<AsyncHostStartCell> cells = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                cells.add(asyncHostStartCell(op,
                    adapter.parameterBoundaryOpIds().get(i)));
            }
            return cells;
        }

        /** One recorded parameter cell of a host-resolved async start. */
        private AsyncHostStartCell asyncHostStartCell(SemanticOp op, OpId boundaryId) {
            SemanticOp boundary = opsById.get(boundaryId);
            if (boundary == null
                    || !(boundary.payload()
                        instanceof KindPayload.BoundaryPayload cell)) {
                throw rejectedOp(op, "ASYNC_START " + op.opId()
                    + " names the parameter cell " + boundaryId
                    + ", which is not a boundary op of the emitted closure"
                    + " (a producer defect)");
            }
            return new AsyncHostStartCell(cell.descriptor(),
                luaString(originOf(boundary)));
        }

        private void emitAsyncHostSeamStart(SemanticOp op, AsyncTokenId token,
                                            String module, String export) {
            KindPayload.AsyncStartPayload payload =
                (KindPayload.AsyncStartPayload) op.payload();
            String label = payload.hostOperationLabel();
            if (trace) {
                out.append("io.stderr:write(\"F|ASYNC_START_OP|-|\"..__esc(")
                    .append(luaString(label)).append(")..\"\\n\")\n");
                out.append("io.stderr:flush()\n");
            }
            out.append("local __handleH = __callbacks.__hostStartAsync(")
                .append(luaString(label)).append(", ")
                .append(luaString(module)).append(", ")
                .append(luaString(export)).append(", unpack(S.__sa")
                .append(op.opId().id()).append(", 1, S.__sa")
                .append(op.opId().id()).append(".__argn))\n");
            out.append("if __handleH == nil then\n");
            out.append("  local __eH = __arm(\"ASYNC_SHAPE\", {actual = ")
                .append(luaString("nothing")).append("}, ")
                .append(luaString(originOf(op)))
                .append(", \"async operation\", \"nothing\")\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__eH)");
            out.append("  error(__eH, 0)\n");
            out.append("end\n");
            out.append("__asyncStartHost(").append(token.tokenId()).append(", ")
                .append(luaString(label)).append(")\n");
        }

        private void emitAsyncHostStart(SemanticOp op, AsyncTokenId token,
                                        String target) {
            KindPayload.AsyncStartPayload payload =
                (KindPayload.AsyncStartPayload) op.payload();
            String label = payload.hostOperationLabel();
            if (trace) {
                out.append("io.stderr:write(\"F|ASYNC_START_OP|-|\"..__esc(")
                    .append(luaString(label)).append(")..\"\\n\")\n");
                out.append("io.stderr:flush()\n");
            }
            // The declared-position projection of every completed argument
            // (the host-carrier crossing table's position 3): one slot
            // rewrite per recorded argument, before the loaded entry call
            // and outside it, so a declared-position admission failure
            // surfaces as the recorded cell's failure at the start origin
            // and is never re-wrapped by the host error path.
            List<String> args = emitAsyncHostStartArguments(op, payload, "");
            // The converged host-boundary call shape, identical to the
            // sync arm: the trailing literal span triplet is how the
            // loaded wrapper's declared-async shape check reports the DEAL
            // call site byte-exact (the pinned E8010 at the call origin),
            // and every recorded argument reaches the loaded entry as the
            // declared-value projection its declared cell admitted.
            out.append("__okT, __resT = pcall((").append(target).append(").f");
            for (String arg : args) {
                out.append(", ").append(arg);
            }
            out.append(", ").append(spanTripletArgs(op)).append(")\n");
            out.append("if not __okT then\n");
            out.append("  __resT = __hostError(__resT, ")
                .append(luaString(originOf(op))).append(")\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resT)");
            out.append("  error(__resT, 0)\n");
            out.append("end\n");
            out.append("__asyncStartHost(").append(token.tokenId()).append(", ")
                .append(luaString(label)).append(", __resT)\n");
        }

        /**
         * The loaded surface entry of one declared host export: the
         * module identity is the surface key (H1), so no alias is needed
         * and the direct {@code ASYNC_START(HOST)}, the value-position
         * {@code ASYNC_START} on the read's registration, and a
         * {@code HostFunctionValue} crossing all resolve one entry.
         */
        private String hostSurfaceEntry(String modulePath, String exportName) {
            return "__exportSurfaces[" + luaString(modulePath) + "]["
                + luaString(exportName) + "]";
        }

        /**
         * The materialized host-facing function value of one
         * {@code HostFunctionValue} crossing ({@code .f} is the loaded
         * wrapper's calling convention, exactly as the sync arm's).
         */
        private String hostValueTarget(SemanticOp op,
                FunctionExecutionBinding.HostFunctionValue hostValue) {
            SemanticOp crossing = opsById.get(hostValue.materializingBoundaryOpId());
            if (crossing == null
                    || !(crossing.payload() instanceof KindPayload.BoundaryPayload boundary)) {
                throw rejectedOp(op, "ASYNC_START names the materializing"
                    + " host crossing " + hostValue.materializingBoundaryOpId()
                    + ", which is not a boundary op of the emitted closure"
                    + " (a producer defect)");
            }
            return slot(boundary.input());
        }

        private void emitAsyncExternalStart(SemanticOp op, AsyncTokenId token,
                                            ExternalAsyncLink link) {
            if (link == null) {
                throw rejectedOp(op, "ASYNC_START(EXTERNAL) without "
                    + "its ExternalAsyncLink (producer defect)");
            }
            if (projectSession) {
                resolveExternalAsyncEntry(op, link);
            }
            // The entry returns this activation's own task instance and the
            // awaiting token binds it, so a re-entrant activation resolves
            // its own completion (never the nested activation's).
            out.append("__entryBind(").append(token.tokenId()).append(", ")
                .append("__asyncEntries[")
                .append(luaString(link.calleeModuleId().path() + "#"
                    + link.exportName())).append("](")
                .append(luaString(opKey(op.opId()))).append(", false, unpack(S.__sa")
                .append(op.opId().id()).append(", 1, S.__sa")
                .append(op.opId().id()).append(".__argn)))\n");
        }

        private void emitAwait(SemanticOp op) {
            KindPayload.AwaitPayload payload = (KindPayload.AwaitPayload) op.payload();
            long canonicalId = payload.token().canonical().tokenId();
            boolean externalLink = payload.token() instanceof AsyncTokenId.Alias alias
                && alias.linkKind() == AsyncLinkKind.EXTERNAL_LINK;
            SemanticOp boundary = opsById.get(payload.completionBoundaryOpId());
            KindPayload.BoundaryPayload boundaryPayload =
                (KindPayload.BoundaryPayload) boundary.payload();
            emitStart(op);
            out.append("__asyncDrain()\n");
            // The awaited activation takes its own task record back from
            // the LIFO slot after the drain: every nested activation (a
            // local body start, an external entry, or a dynamic start)
            // pushed and took its own instance inside the drain, so the
            // slot's top is this activation's completion. The take
            // releases the instance record from the task table (one AWAIT
            // is its single consumer), so a sequential await loop retains
            // no completed activation (the emitted expression needs no
            // local — a goto must never jump into a local's scope).
            out.append("__tA = ")
                .append(externalLink
                    ? "__entryTake(" + payload.token().tokenId() + ")"
                    : "__entryTakeOr(" + canonicalId + ")")
                .append("\n");
            out.append("if __tA == nil then\n");
            out.append("  error(\"AWAIT consumes an unbound token ")
                .append(payload.token()).append(" (producer defect)\", 0)\n");
            out.append("end\n");
            out.append("if __tA.status == 2 then\n");
            out.append("  if __tA.handle ~= nil then\n");

            out.append("    __okH, __errH = pcall(__rt.async_step, "
                + "__tA.handle)\n");
            out.append("    if not __okH then\n");
            out.append("      if type(__errH) == \"table\" and (__errH[__dealCarrierKeys.d] "
                + "or (__errH.code ~= nil and __errH.message ~= nil)) then\n");
            out.append("        __tA.err = __hostError(__errH, ")
                .append(luaString(originOf(op))).append(")\n");
            if (trace) {
                out.append("        io.stderr:write(\"F|ASYNC_COMPLETE_THROW|-|\""
                    + "..__esc(__tA.label..\"!\"..__tA.err.code)..\"\\n\")\n");
                out.append("        io.stderr:flush()\n");
            }
            out.append("      else\n");
            out.append("        __tA.err = __hostError(__errH, ").append(luaString(originOf(op))).append(")\n");
            out.append("      end\n");
            out.append("    else\n");
            out.append("      __tA.value = __tA.handle.__result\n");
            // The completion cell consumes the language null (the runtime's
            // own __rt.__NULL sentinel — the very object this chunk's own
            // __NULL aliases whenever it binds the deployed runtime) as the
            // neutral nil the completion effect, the completion boundary
            // and the admitted slot all observe: the production handle path
            // is the one route that supplies the runtime's sentinel raw, so
            // it normalizes before the ASYNC_COMPLETE_RETURN effect
            // atomization and before the __bcheck null/nullable admissions
            // (a null or nullable cell admits nil, exactly like the oracle's
            // NullValue and the JVM's null carrier; the await origin stays
            // the lowering's own).
            out.append("      if __tA.value == __rt.__NULL then __tA.value = nil end\n");
            if (trace) {
                out.append("      io.stderr:write(\"F|ASYNC_COMPLETE_RETURN|-|\""
                    + "..__esc(__tA.label..\"=\"..__hostAtom(__tA.value))..\"\\n\")\n");
                out.append("      io.stderr:flush()\n");
            }
            out.append("    end\n");
            out.append("  else\n");
            out.append("    __oA = "
                + "__callbacks.__hostCompleteAsync(__tA.label)\n");
            out.append("    if __oA.ok then\n");
            if (trace) {
                out.append("      io.stderr:write(\"F|ASYNC_COMPLETE_RETURN|-|\""
                    + "..__esc(__tA.label..\"=\"..__hostAtom(__oA.v))..\"\\n\")\n");
                out.append("      io.stderr:flush()\n");
            }
            out.append("      __tA.value = __oA.v\n");
            out.append("    else\n");
            if (trace) {
                out.append("      io.stderr:write(\"F|ASYNC_COMPLETE_THROW|-|\""
                    + "..__esc(__tA.label..\"!\"..__oA.code)..\"\\n\")\n");
                out.append("      io.stderr:flush()\n");
            }
            out.append("      __tA.err = {[__dealCarrierKeys.d] = true, name = __oA.name, code = __oA.code, m = __oA.m, o = ")
                .append(luaString(originOf(op)))
                .append(", e = nil, a = nil, f = __framesText(), cause = nil}\n");
            out.append("    end\n");
            out.append("  end\n");
            out.append("  __tA.status = 1\n");
            out.append("end\n");
            out.append("if __tA.err ~= nil then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__tA.err)");
            out.append("  error(__tA.err, 0)\n");
            out.append("end\n");
            // The single ASYNC_COMPLETION boundary at the await site: the
            // crossing follows the effective ownership of the task the
            // await resolved at run time — a host operation's raw value
            // keeps its own numeric variant (the value model's variant
            // carrier, exactly like the oracle's Int/Num carrier and the
            // shared JVM runtime's preserved boxed Long/Double), while a
            // DEAL body value keeps the declared descriptor's
            // representation. The static token owner alone cannot select
            // the crossing: a dynamic async start over a value-carried host
            // entry registers the resolved host operation under the start
            // token while its canonical token owner stays the DEAL body
            // task. A boundary failure is re-originated at the boundary's
            // own origin (the await expression) and publishes the
            // boundary's FAILURE beside the await op's — the oracle's
            // boundary-child pair.
            //
            // A host completion is re-represented by the host-carrier bridge
            // pair (ISSUE-0853; the design's position 4): after the raw
            // completion's numeric variant is materialized (__hostNumVar)
            // and before the single ASYNC_COMPLETION cell, the completion
            // value crosses through __factories.__hostCarrierIn with the
            // completion's declared descriptor and one memo per await, so a
            // declared host class completion is the dual-tagged DEAL
            // instance (nested class fields, array fields, aliases and
            // absent/present-null states preserved, the host object never
            // mutated), a class-element array completion is the DEAL array
            // carrier with its exact elements/length/alias identity, a
            // table completion keeps its original identity, normalizing
            // class members in place and keeping function members as
            // the runtime wrapper, a function completion keeps the wrapper,
            // and a numeric variant keeps its carrier. The bridge composes
            // no failure: the completion cell keeps its exact
            // code/text/expected/actual/origin after the projection, and the
            // crossing's START atom still atomizes the raw __tA.value, so
            // the differential trace is unchanged. The projection is emitted
            // only for a session that carries the host prelude, where the
            // bridge exists.
            out.append("__cA = __tA.value\n");
            out.append("if __tA.owner == \"HOST_OPERATION\" then\n");
            out.append("  __cA = __hostNumVar(__cA)\n");
            if (bindsHostRuntime()) {
                out.append("  __cA = __factories.__hostCarrierIn(")
                    .append(luaString(boundaryPayload.descriptor().canonicalSpecText()))
                    .append(", __cA, {})\n");
            }
            emitBoundaryStartAtom(boundary, "__hostAtom(__tA.value)");
            out.append("else\n");
            emitBoundaryStart(boundary, "__tA.value", boundaryPayload.descriptor());
            out.append("end\n");
            out.append("__okB, __chkB = pcall(__bcheck, ")
                .append(luaString(descriptorText(boundaryPayload.descriptor())))
                .append(", ")
                .append(luaString(staticKind(boundaryPayload.descriptor())))
                .append(", __cA, ")
                .append(containsFunction(boundaryPayload.descriptor())
                    ? luaString(boundaryPayload.descriptor().canonicalSpecText())
                    : "nil")
                .append(", true)\n");
            out.append("if not __okB then\n");
            out.append("  __chkB.o = ").append(luaString(originOf(boundary))).append("\n");
            for (SemanticOp candidate : opsById.values()) {
                if (!(candidate.result() instanceof AsyncTokenId token) || token.tokenId() != canonicalId
                        || !(candidate.payload() instanceof KindPayload.AsyncStartPayload start)) continue;
                FunctionExecutionBinding binding = start.callee() instanceof KindPayload.CallCallee.Static fixed ? fixed.binding()
                    : start.callee() instanceof KindPayload.CallCallee.Indirect indirect ? executionBindingOfIdentity(indirect.callee()) : null;
                String module = binding instanceof FunctionExecutionBinding.HostFunction host ? host.hostModuleId().path()
                    : binding instanceof FunctionExecutionBinding.HostFunctionValue host ? host.hostModuleId().path() : null;
                String export = binding instanceof FunctionExecutionBinding.HostFunction host ? host.exportName() : null;
                String signature = binding instanceof FunctionExecutionBinding.HostFunction host ? host.descriptor().canonicalSpecText()
                    : binding instanceof FunctionExecutionBinding.HostFunctionValue host ? host.descriptor().canonicalSpecText() : null;
                if (signature != null) {
                    out.append("  if __tA.owner == \"HOST_OPERATION\" then\n")
                        .append("    __chkB.hostSignature = ").append(luaString(signature)).append("\n")
                        .append("    __chkB.hostDeclaration = ").append(luaString(module)).append("\n")
                        .append("    __chkB.hostBoundary = \"completion\"\n    __chkB.hostDirection = \"host-to-deal\"\n    __chkB.hostStage = \"completion\"\n");
                    if (export != null) out.append("    __chkB.hostExport = ").append(luaString(export)).append("\n");
                    String specifier = null;
                    for (SemanticOp importedOp : opsById.values()) {
                        if (importedOp.payload() instanceof KindPayload.ModuleImportPayload imported
                                && imported.kind() == ModuleImportKind.HOST && imported.resolvedModule().path().equals(module)) {
                            if (specifier != null && !specifier.equals(imported.rawSpecifier())) { specifier = null; break; }
                            specifier = imported.rawSpecifier();
                        }
                    }
                    if (specifier != null) out.append("    __chkB.hostModule = ").append(luaString(specifier)).append("\n");
                    out.append("  end\n");
                }
            }
            emitFailureEvent(boundary.opId(), "BOUNDARY", boundary,
                "__errtext(__chkB)");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__chkB)");
            out.append("  error(__chkB, 0)\n");
            out.append("end\n");
            emitBoundarySuccess(boundary, "__chkB", boundaryPayload.descriptor());
            out.append(slot((ValueId) op.result())).append(" = __chkB\n");
            emitResultSuccess(op, slot((ValueId) op.result()),
                (RuntimeDescriptor) op.resultType());
        }

        private void emitAsyncEntry(SemanticOp op, LoweredModuleUnit owner) {
            KindPayload.ExternalEntryPayload payload =
                (KindPayload.ExternalEntryPayload) op.payload();
            LoweredFunction function = owner.functions().get(payload.function());
            List<BindingGeneration> captures = function == null
                ? List.of() : function.captures();
            StringBuilder caps = new StringBuilder();
            for (BindingGeneration capture : captures) {
                if (caps.length() > 0) {
                    caps.append(", ");
                }
                caps.append(captureArg(capture));
            }
            String ownerPath = owner.moduleId().path();
            // The entry is published under the shared __asyncEntries key
            // (the source-mapped definition the cross-module link and the
            // scenario drivers resolve) and aliased into the chunk's one
            // factory store as E<id>: a retained export's published wrapper
            // drives the chunk-local alias, so a second chunk of the same
            // process cannot redirect it. The alias is assigned at chunk
            // load, before every reference at call time.
            String entryKey = luaString(ownerPath + "#" + payload.exportName());
            String entryField = FACTORY_TABLE + ".E" + op.opId().id();
            out.append("__asyncEntries[").append(entryKey)
                .append("] = function(__parentKey, __drive, ...)\n");

            emitModulePush();
            out.append("  __module = ").append(luaString(ownerPath)).append("\n");
            out.append("  local __eargs = {...}\n");
            out.append("  __eargs.__argn = select(\"#\", ...)\n");
            if (trace) {
                out.append("  __ev(").append(luaString(opKey(op.opId())))
                    .append(", \"START\", ").append(luaString(op.kind().name()))
                    .append(", ").append(luaString(op.contract().canonicalDigest()))
                    .append(", __parentKey, {}, nil, nil)\n");
            }
            // Every activation runs its own task instance: the
            // declaration's static entry token is never a replaceable task
            // slot, so a re-entrant activation keeps the starter's task.
            out.append("  local __tk = __entryTaskInstance()\n");
            out.append("  __asyncStartTask(__tk")
                .append(", \"DEAL_BODY_TASK\", coroutine.create(function()\n");
            // The body task runs at the caller's AWAIT drain (or at the
            // entry's own drive below), so it establishes the callee
            // module itself and restores it on every path.
            emitModulePush();
            out.append("    __module = ").append(luaString(ownerPath)).append("\n");
            String savedState = emitInvocationStateSave(payload.function(), op.opId());
            out.append("    local __okA, __resA = pcall(")
                .append(fnFactory(payload.function())).append("(").append(caps)
                .append("), unpack(__eargs, 1, __eargs.__argn))\n");
            emitInvocationStateRestore(payload.function(), savedState);
            emitModulePop();
            out.append("    if not __okA then error(__resA, 0) end\n");
            out.append("    return __resA\n");
            out.append("  end), __eargs)\n");
            if (trace) {
                out.append("  __ev(").append(luaString(opKey(op.opId())))
                    .append(", \"SUCCESS\", ").append(luaString(op.kind().name()))
                    .append(", ").append(luaString(op.contract().canonicalDigest()))
                    .append(", __parentKey, {}, \"tok:").append(op.opId().id())
                    .append(":DEAL_BODY_TASK\", nil)\n");
            }
            out.append("  if __drive then\n");
            out.append("    __asyncDrain()\n");
            out.append("    local __tE = __tasks[__tk]\n");
            // The drive is this activation record's single consumer: the
            // record is released on the success and failure paths (the
            // local keeps it reachable for the value/error read), so a
            // repeated drive never accumulates completed entry records.
            out.append("    __tasks[__tk] = nil\n");
            // The caller context is restored before the entry returns or
            // raises: the drive's own failure is the caller's to observe.
            emitModulePop();
            out.append("    if __tE.err ~= nil then error(__tE.err, 0) end\n");
            out.append("    return __tE.value\n");
            out.append("  end\n");
            emitModulePop();
            // The link caller receives this activation's own task instance.
            out.append("  return __tk\n");
            out.append("end\n");
            out.append(entryField).append(" = __asyncEntries[")
                .append(entryKey).append("]\n");
        }

        /**
         * ENTRY_INVOKE — delegates exactly one CALL(DIRECT) to main
         * (its owned child) and exits after the terminal. A delegated
         * failure publishes the ENTRY_INVOKE FAILURE terminal (the oracle's
         * own projection) before the error propagates to the module-init
         * wrapper's terminal.
         */
        private void emitEntryInvoke(SemanticOp op) {
            emitStart(op);
            out.append("__okE, __resE = pcall(function()\n");
            for (SemanticOp candidate : opsById.values()) {
                if (candidate.kind() == SemanticOpKind.CALL
                        && op.opId().equals(candidate.origin().parentOpId())) {
                    emitCall(candidate);
                }
            }
            out.append("end)\n");
            out.append("if not __okE then\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__resE)");
            out.append("  error(__resE, 0)\n");
            out.append("end\n");
            emitPlainSuccess(op);
        }

        /**
         * The declaration facts of one import's resolved module: an absent
         * entry is a producer defect (the surface covers every declaration
         * module of the compilation), so the identifying MODULE_IMPORT
         * operation's own copied origin supplies the diagnostic range
         * while the lookup's unchanged message and cause chain are
         * preserved (D4).
         */
        private HostDeclarationSurface.DeclarationFacts requireDeclarationFacts(
                SemanticOp op, ModuleId moduleId) {
            try {
                return hostSurface.require(moduleId);
            } catch (IllegalStateException missing) {
                throw rejectedOp(op, missing.getMessage(), missing);
            }
        }

        private void emitModuleImport(SemanticOp op) {
            KindPayload.ModuleImportPayload payload =
                (KindPayload.ModuleImportPayload) op.payload();
            emitStart(op);
            if (payload.kind() == ModuleImportKind.HOST && hostSurface != null) {

                HostDeclarationSurface.DeclarationFacts facts =
                    requireDeclarationFacts(op, payload.resolvedModule());

                    emitHostLoad(op, payload, facts);

            }
            emitAliasCellCompletion(payload);
            emitPlainSuccess(op);
        }


        /**
         * The {@code MODULE_IMPORT} completion write (K15 item 2): every
         * alias cell named by the payload receives the module's namespace
         * value — the module-identity-keyed {@code __exportSurfaces}
         * entry, the one surface object the module's publication or its
         * single load created, never a per-alias re-derivation — in the
         * cell's own publication discipline ({@code SHARED_CELL} writes
         * the captured cell table in place). The write runs after the
         * kind-specific load, so a HOST alias holds the loaded table.
         */
        private void emitAliasCellCompletion(KindPayload.ModuleImportPayload payload) {
            if (payload.aliasCells().isEmpty()) {
                return;
            }
            String surface = "__exportSurfaces["
                + luaString(payload.resolvedModule().path()) + "]";
            for (BindingId aliasCell : payload.aliasCells()) {
                BindingCellKind kind = cellKindOf(aliasCell, 0);
                if (kind == BindingCellKind.SHARED_CELL) {
                    out.append(cell(aliasCell, 0)).append("[1] = ")
                        .append(surface).append("\n");
                } else {
                    out.append(cell(aliasCell, 0)).append(" = ")
                        .append(surface).append("\n");
                }
            }
        }

        /**
         * The inline host load of one {@code MODULE_IMPORT(HOST)} op: the
         * declared map is read from the compile's host declaration
         * surface by the resolved module identity (the one descriptor
         * and declaration-order source — never a second producer), and
         * the origin is the import statement's span so the pinned E8011
         * failures carry the import origin.
         */
        private void emitHostLoad(SemanticOp op,
                                  KindPayload.ModuleImportPayload payload,
                                  HostDeclarationSurface.DeclarationFacts facts) {
            // A second alias of one host module emits the same guarded load
            // at its own import position: the first call is the only load of
            // this module per program, and every later import op re-writes
            // the already published surface entry through the same guard.
            ModuleId moduleId = payload.resolvedModule();
            String key = luaString(moduleId.path());
            out.append("__exportSurfaces[").append(key).append("] = ")
                .append("__exportSurfaces[").append(key).append("] or ")
                .append("__rt.load_host(").append(luaString(payload.rawSpecifier()))
                .append(", ").append(hostDeclaredMap(facts)).append(", ")
                .append(loadOriginArgs(op)).append(", ").append(key).append(")\n");
            out.append("__nsSurface(__exportSurfaces[").append(key).append("])\n");
            // The loaded table is the import's namespace value, and its
            // declared function exports are its entries in declaration
            // order — the loader's own `pairs(declared)` build order is
            // not a declaration order — so the surface's order discipline
            // records exactly the entries the JVM host ABI surface writes
            // and the direct read path resolves.
            emitSurfaceOrder(key, declaredFunctionExports(facts));
            // The load's registry entry exists from this position on, so
            // a later binding of a provider alias naming this declaration
            // module captures the published loaded table.
            emittedDeclarationLoads.add(moduleId);
        }

        /** The declared function export names of one host declaration, in order. */
        private static List<String> declaredFunctionExports(
                HostDeclarationSurface.DeclarationFacts facts) {
            List<String> names = new ArrayList<>();
            for (Map.Entry<String, Type> export : facts.exports().entrySet()) {
                if (export.getValue() instanceof Type.Func) {
                    names.add(export.getKey());
                }
            }
            return names;
        }

        /**
         * Records one surface's declared entry names in the namespace state
         * ({@code __nsOrder}): the emitted order list is the surface's
         * declared exports in declaration order, so TABLE_KEYS and the JSON
         * walker read the module's declared table. The write is idempotent,
         * so a second alias of one module re-records nothing, and a
         * surface the artifact never published (a torn or poisoned drive)
         * stays absent for the read path's own missing-entry row.
         */
        private void emitSurfaceOrder(String key, List<String> names) {
            if (names.isEmpty()) {
                return;
            }
            StringBuilder order = new StringBuilder("{");
            for (int i = 0; i < names.size(); i++) {
                if (i > 0) {
                    order.append(", ");
                }
                order.append(luaString(names.get(i)));
            }
            order.append("}");
            out.append("__nsOrder(__exportSurfaces[").append(key).append("], ")
                .append(order).append(")\n");
        }
        /**
         * The declared-map literal of one host declaration module: the
         * declared exports in declaration order, each with its canonical
         * runtime-descriptor text ({@code RuntimeDescriptor.Func} for a
         * function export, the canonical class descriptor for a class
         * export) — the single descriptor text the loader validates.
         */
        private String hostDeclaredMap(
                HostDeclarationSurface.DeclarationFacts facts) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, Type> export : facts.exports().entrySet()) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append("[").append(luaString(export.getKey()))
                    .append("] = ")
                    .append(luaString(hostDescriptorText(export.getValue())));
            }
            return sb.append("}").toString();
        }

        /**
         * The canonical descriptor text of one declared export type
         * (the compiled descriptor service — the only type-to-text
         * producer).
         */
        private String hostDescriptorText(Type type) {
            return declarationDescriptor(type).canonicalSpecText();
        }

        /**
         * The compiled descriptor of one declared export or declared class
         * field type (the compiled descriptor service — the only
         * type-to-descriptor producer).
         */
        private RuntimeDescriptor declarationDescriptor(Type type) {
            try {
                return DescriptorService.describe(type);
            } catch (DescriptorService.Defect defect) {
                throw new IllegalStateException("a declared host export carries"
                    + " a type with no runtime representation: "
                    + defect.getMessage() + " (the declaration surface never"
                    + " carries one — a producer defect)", defect);
            }
        }

        /**
         * The literal origin triplet of a load's call site: the import
         * statement's own file, line, and column, so every E8011 the
         * loader raises names the import origin.
         */
        private String loadOriginArgs(SemanticOp op) {
            SourceSpan span = op.origin().span();
            if (span == null) {
                throw new IllegalStateException("the host import " + op.opId()
                    + " carries no source span: the pinned E8011 origin needs"
                    + " the import statement's own origin (a producer defect)");
            }
            return luaString(op.origin().sourceId()) + ", "
                + span.startLine() + ", " + span.startColumn();
        }

        private void emitModuleInit(SemanticOp op) {
            KindPayload.ModuleInitPayload payload =
                (KindPayload.ModuleInitPayload) op.payload();
            requireParentlessModuleInit(op);
            String stateKey = "__moduleStates[" + luaString(payload.module().path()) + "]";
            out.append("if ").append(stateKey).append(" == nil then\n");
            out.append(stateKey).append(" = \"INITIALIZING\"\n");
            emitStart(op);
            out.append("local __initOk, __initErr = pcall(function()\n");
            emitModuleLevelGroupCells(units.get(payload.module()));
            emitBlockOps(payload.initBlock());
            out.append("end)\n");
            out.append("if not __initOk then\n");
            out.append(stateKey).append(" = \"FAILED\"\n");
            emitFailureEvent(op.opId(), op.kind().name(), op, "__errtext(__initErr)");
            out.append("error(__initErr, 0)\n");
            out.append("end\n");
            out.append(stateKey).append(" = \"INITIALIZED\"\n");
            out.append("__ev(").append(luaString(opKey(op.opId())))
                .append(", \"SUCCESS\", \"MODULE_INIT\", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId())))
                .append(", {}, \"state:INITIALIZED\", nil)\n");
            out.append("elseif ").append(stateKey).append(" == \"INITIALIZED\" then\n");
            emitStart(op);
            out.append("__ev(").append(luaString(opKey(op.opId())))
                .append(", \"SUCCESS\", \"MODULE_INIT\", ")
                .append(luaString(op.contract().canonicalDigest())).append(", ")
                .append(luaString(parentKey(op.origin().parentOpId())))
                .append(", {}, \"state:INITIALIZED\", nil)\n");
            out.append("else\n");
            out.append("error(\"a second MODULE_INIT of module ")
                .append(payload.module().path())
                .append(" after a re-entrant or failed init (producer defect)\", 0)\n");
            out.append("end\n");
        }

        private void emitJsonPlan(ClassLayout layout) {
            out.append("__plans[").append(luaString(layout.classId().text()))
                .append("] = {classId = ").append(luaString(layout.classId().text()))
                .append(", fields = {\n");
            for (ClassLayout.FieldLayout field : layout.fields()) {
                out.append("  {name = ").append(luaString(field.name()))
                    .append(", desc = ").append(luaString(jsonDescriptorText(field.descriptor())))
                    .append(", optional = ").append(field.required() ? "false" : "true")
                    .append(", k = ").append(luaString(staticKind(field.descriptor())));
                out.append("},\n");
            }
            out.append("}}\n");
        }

        /**
         * The JSON plan descriptor text: the boundary descriptor text with
         * the JSON walk's {@code nullable:INNER} spelling (the walk's
         * closed kind grammar).
         */
        private static String jsonDescriptorText(RuntimeDescriptor descriptor) {
            if (descriptor instanceof RuntimeDescriptor.Nullable nullable) {
                return (nullable.admitsNull() ? (nullable.admitsUndefined() ? "nullish:" : "nullable:") : "undefinedable:")
                    + jsonDescriptorText(nullable.inner());
            }
            if (descriptor instanceof RuntimeDescriptor.Array array) {
                return "array(" + jsonDescriptorText(array.element()) + ")";
            }
            // The JSON plan's object-kind dialect is distinct from the
            // canonical runtime descriptor atom record.
            if (descriptor instanceof RuntimeDescriptor.Table table)
                return table == RuntimeDescriptor.Table.STRING ? "record[string]" : "table";
            return descriptorText(descriptor);
        }

        /**
         * The MODULE_INIT structural-parent contract: the module-level
         * envelope op is parentless (its trace parent is the absent
         * structural parent). A recorded parent is a producer defect —
         * the orchestrator's fail-closed gate converts the throw into
         * E6005, never a silent re-parenting.
         */
        private static void requireParentlessModuleInit(SemanticOp op) {
            if (op.origin().parentOpId() != null) {
                throw rejectedOp(op, "MODULE_INIT " + op.opId()
                    + " records the structural parent " + op.origin().parentOpId()
                    + " (the module-level envelope op is parentless — a wrong parent is a "
                    + "producer defect, never a silent re-parenting)");
            }
        }

        /** The unit's lowerer-produced MODULE_INIT op, or null (hand-built units). */
        private SemanticOp moduleInitOpOf(LoweredModuleUnit moduleUnit) {
            for (SemanticOp op : moduleUnit.ops()) {
                if (op.kind() == SemanticOpKind.MODULE_INIT) {
                    return op;
                }
            }
            return null;
        }


        /**
         * {@code EXPORT_READ} — the per-kind read resolution (M2/M4/M5/M6):
         * a COMPILED read resolves the owning module's published value
         * through the chunk-global program-scoped export-surface registry
         * (the entry's {@code __val} field); a HOST read resolves the
         * same registry's entry itself — for a HOST module the surface is
         * the loaded module table {@code __rt.load_host} returns, so the
         * entry is the host ABI's value and the read never re-wraps it; an
         * absent surface or entry projects the {@code __MISSING} sentinel
         * in both cases; a STDLIB read publishes the in-target cataloged
         * callable of the closed catalog row (the one memoized accessor's
         * entry — the identical object the whole-surface population writes,
         * carrying the row's declared signature and canonical spec text,
         * never the reading site's). The emitted read expression is
         * identical in trace and production mode. In a project session a
         * COMPILED read whose owner module is not among the closure's units
         * is a producer defect and fails the emission closed; a per-unit
         * session never fails closed for a foreign owner (the owner's own
         * chunk publishes the surface of the same program).
         */
        private void emitExportRead(SemanticOp op) {
            KindPayload.ExportReadPayload payload =
                (KindPayload.ExportReadPayload) op.payload();

            ModuleImportKind kind = importKinds.get(payload.module());
            if (kind == ModuleImportKind.COMPILED && projectSession
                    && !units.containsKey(payload.module())) {
                throw rejectedOp(op, "the compiled EXPORT_READ of export '"
                    + payload.name() + "' of module '" + payload.module().path()
                    + "' resolves an owner module outside the project session's"
                    + " closure (the one lowering resolves every COMPILED import to a"
                    + " closure module — a producer defect)");
            }
            if (kind == ModuleImportKind.COMPILED
                    && units.containsKey(payload.module())) {
                requirePublishedExport(op.opId(), payload.module(), payload.name());
            }
            emitStart(op);
            if (kind == ModuleImportKind.COMPILED) {
                out.append(slot((ValueId) op.result())).append(" = __exportValue(")
                    .append(luaString(payload.module().path())).append(", ")
                    .append(luaString(payload.name())).append(")\n");
            } else if (kind == ModuleImportKind.HOST) {
                out.append(slot((ValueId) op.result())).append(" = __exportHostValue(")
                    .append(luaString(payload.module().path())).append(", ")
                    .append(luaString(payload.name())).append(")\n");
            } else if (kind == ModuleImportKind.STDLIB) {
                // The read publishes the catalog row's callable entry itself
                // (M4): the memoized accessor the whole-surface population
                // uses, so the read and the surface hold the identical
                // object and the read never builds a per-read value.
                out.append(slot((ValueId) op.result())).append(" = __stdlibEntry(")
                    .append(stdlibRowArgs(stdlibRowOf(op, payload.module().path(),
                        payload.name()))).append(")\n");
            } else {

                throw rejectedOp(op, "EXPORT_READ has no resolved import");
            }
            emitResultSuccess(op, slot((ValueId) op.result()),
                (RuntimeDescriptor) op.resultType());
        }
    }

    // =========================================================================
    // The Lua runtime prelude (byte-identical protocol output)
    // =========================================================================

    /**
     * Artifact-local structural plans and JSON text support. Contextual
     * reconstruction delegates scanning to the deployed deal/json.lua
     * resource and retains its operation-owned failure rendering.
     */
    private static final String JSON_PRELUDE = """
-- Artifact-local structural plans; JSON grammar belongs to deal/json.lua.
local __plans = {}
local __QT = string.char(34)
-- Translate structural plan descriptors for contextual target decoding.
local function __jsonRuntimeDescriptor(desc)
  for _, entry in ipairs({{"nullable:", "?"}, {"undefinedable:", "!"},
      {"nullish:", "?!"}}) do
    if string.sub(desc, 1, #entry[1]) == entry[1] then
      local inner = __jsonRuntimeDescriptor(string.sub(desc, #entry[1] + 1))
      if entry[2] == "?" and inner == "undefined"
          or entry[2] == "!" and inner == "null" then return "null|undefined" end
      return entry[2] .. inner
    end
  end
  if string.sub(desc, 1, 6) == "array(" then
    return "[" .. __jsonRuntimeDescriptor(string.sub(desc, 7, -2)) .. "]"
  end
  return desc == "table" and "record" or desc
end
""";

    private static final String HOST_BOUNDARY_PRELUDE = """
-- The deployed runtime's signed-32 gate is active from load and uses the
-- pinned template ("int out of safe range") for the host cells' int rows,
-- exactly like the emitted boundary checks' own gate.
-- The actual-kind token of one host-crossing value (the pinned E8010
-- projections' {actual}): the runtime carrier's own kind, never the Lua
-- table spelling of a DEAL function or number carrier.
local function __hostKindOf(v)
  return __carrierKind(v)
end
-- The carried class identity of one class value in either
-- representation: the chunk's __c/__id carrier or the loaded runtime's
-- __kind/__classname carrier, or the builtin Error atom for the DEAL
-- error carrier (the __d-tagged Error value); nil for every other value.
-- The class-value carrier projection keys on this, so a class-typed
-- crossing never consults the runtime matcher's class row (which requires
-- the runtime representation the DEAL program never holds).
local function __hostClassIdOf(v)
  if type(v) ~= "table" then return nil end
  if v[__dealCarrierKeys.kind] == "class" then return v[__dealCarrierKeys.classname] end
  if v[__dealCarrierKeys.c] then return v[__dealCarrierKeys.id] end
  if v[__dealCarrierKeys.d] then return "Error" end
  return nil
end
-- One host parameter/return cell failure: the host arm's composite with the
-- inner reason, the declared cell descriptor, and the carrier-kind
-- projection.
local function __hostEvidence(projected, rejected)
  if type(rejected)=="table" then
    for _,key in ipairs({"validationPath","validationPathDepth","validationPathTruncated","validationMissingField",
        "unicodeByteOffset","unicodeConstraint"}) do projected[key]=rawget(rejected,key) end
  end
  return projected
end
local function __hostCellFailure(index, inner, desc, v, origin, isReturn)
  if isReturn then
    return error(__arm("HOST_SYNC_RETURN_CELL", {inner = inner}, origin, desc,
      __carrierKind(v)), 0)
  end
  return error(__arm("HOST_PARAMETER_CELL", {index = index, inner = inner},
    origin, desc, __carrierKind(v)), 0)
end
-- The declared cell of one class-typed host-crossing position: a value
-- carrying the declared identity passes unchanged in either
-- representation; every other value fails through the pinned E8010
-- projection with the declared identity as expected and the carried
-- identity (or the canonical kind token) as actual — never the runtime
-- matcher's E8001.
local function __hostClassCell(desc, index, v, origin, isReturn)
  local carried = __hostClassIdOf(v)
  if carried == nil then
    -- The descriptor-kind inner reason of the class cell: the typed-boundary
    -- kind arm's own text with the class kind.
    local inner = __renderTemplate("TYPED_BOUNDARY_KIND", {kind = "class instance"})
    return __hostCellFailure(index, inner, desc, v, origin, isReturn)
  end
  if carried ~= desc then
    local inner = __renderTemplate("CLASS_IDENTITY", {expected = desc, actual = carried})
    return __hostCellFailure(index, inner, desc, v, origin, isReturn)
  end
  local checked, failure = pcall(__rt.check_type, desc, v)
  if not checked then
    local selection = type(failure) == "table" and failure.arm
    local inner = selection and __renderTemplate(selection.id, selection.values) or "invalid class fields"
    return __hostCellFailure(index, inner, desc, v, origin, isReturn)
  end
  return v
end
-- The carrier-complete numeric projection of one host-crossing value
-- (ISSUE-0836): the value model's int/number variant carriers — the
-- JSON decode graph's numeric leaves and the read-side variant
-- materialization — cross to the raw host as the number each one stands
-- for, at a declared numeric position and inside the array elements,
-- object members and class fields a declared reference position carries.
-- The raw host therefore observes the declared DEAL value, exactly like
-- the shared JVM runtime's boxed-carrier unwrap and the JS
-- $hostProjectValue's numeric leaves, and no internal carrier table ever
-- reaches it. A decoded object's members take the same projection as an
-- array's elements: JSON parsing stores its numeric leaves as the
-- variant carriers at every depth (an object member included), so the
-- raw host that reads one observes the number it stands for instead of
-- the carrier table (the raw Lua arithmetic error the unprojected
-- carrier produced).
--
-- An array or object carrier projects its own slots in place: the
-- array/object identity and alias contract (ISSUE-0814) keeps one table
-- for the DEAL value and every host-visible alias, so a host's in-place
-- write stays observable on the DEAL side, and a repeated parameter is
-- the same table. Each projected number-variant slot records its own
-- variant in the carrier's per-slot marks (the marks __numKey writes and
-- __readVar materializes from), so an echoed decoded table re-encodes
-- the exact int/number spelling it had; an int-variant slot clears a
-- stale mark. The walk is identity-memoized, so a finite
-- self-referential table terminates, and every other value — a null
-- sentinel, an absent slot, a class instance, a plain table, a scalar —
-- crosses unchanged. It rides the chunk's factory store like the other
-- host-crossing helpers, so a retained export keeps its own chunk's
-- projection without spending a main-chunk local.
__factories.__hostNumProject = function(v, seen)
  if type(v) ~= "table" then return v end
  if v[__dealCarrierKeys.jn] then return v.d end
  local isArray = v[__dealCarrierKeys.a] ~= nil
  if not isArray and v[__dealCarrierKeys.t] == nil then return v end
  if seen == nil then seen = {} end
  if seen[v] then return v end
  seen[v] = true
  local marks = v[__dealCarrierKeys.nK]
  if type(marks) ~= "table" then marks = nil end
  local function slot(k)
    local element = v[k]
    if type(element) ~= "table" then return end
    if element[__dealCarrierKeys.jn] then
      v[k] = element.d
      if element.k == "number" then
        if marks == nil then
          marks = {}
          v[__dealCarrierKeys.nK] = marks
        end
        marks[k] = true
      elseif marks ~= nil then
        marks[k] = nil
      end
    elseif element[__dealCarrierKeys.a] ~= nil
        or element[__dealCarrierKeys.t] ~= nil then
      __factories.__hostNumProject(element, seen)
    end
  end
  if isArray then
    local n = v[__dealCarrierKeys.n]
    if type(n) ~= "number" then n = #v end
    for i = 1, n do slot(i) end
    return v
  end
  -- The object carrier's user string keys, in the recorded insertion
  -- order when the carrier records one.
  local order = v[__dealCarrierKeys.order]
  if type(order) == "table" then
    for i = 1, #order do
      local k = order[i]
      if type(k) == "string" then slot(k) end
    end
  else
    for k in pairs(v) do
      if type(k) == "string" then slot(k) end
    end
  end
  return v
end
-- The chunk-to-wrapper class-value carrier projection (F4): one fresh
-- runtime-representation value built from the source representation's own
-- complete field map — the identity text is the crossing position's
-- declared descriptor, a nested pointer field is projected by the same
-- rule, and a pointer token's own __ptr is carried. The builtin Error
-- carrier (__d) projects to the loaded matcher's own Error instance shape
-- — the canonical Error identity tag plus the declared code/message
-- fields — so the declared Error position's cell admits it, and a nested
-- Error field of a projected class value takes the same projection. The
-- source value is never mutated; a value already carrying the runtime
-- representation passes through. No null mapping exists inside this
-- bridge: C_STRUCT and C_POINTER positions are non-nullable by the
-- declaration policy. A declared field whose value is a numeric-variant
-- carrier or an array carrier takes the same numeric projection the
-- declared positions take (__hostNumProject): the host observes the
-- declared number and the declared array's numbers, never an internal
-- carrier table (ISSUE-0836). The chunk-representation copy is a fresh
-- table, so a DEAL class instance keeps its own carrier values; a value
-- already carrying the loaded matcher's class representation — a declared
-- host class instance — crosses as the same object (its identity and every
-- alias stay the DEAL instance's), and its declared string-keyed fields
-- take the numeric projection in place: a field filled from decoded
-- content is the declared number the host reads, never the decode carrier
-- table. Both branches are identity-memoized, so a finite self-referential
-- class value terminates.
local function __hostClassProject(desc, v, seen)
  if type(v) ~= "table" then return v end
  if v[__dealCarrierKeys.d] then
    return {[__dealCarrierKeys.kind] = "class", [__dealCarrierKeys.classname] = "Error",
            name = v.name, code = v.code, message = v.m}
  end
  if v[__dealCarrierKeys.kind] == "class" then
    if seen == nil then seen = {} end
    if seen[v] then return v end
    seen[v] = true
    for k, val in pairs(v) do
      -- A DEAL field name is a string: every table-object key of the
      -- instance is one of the private carrier marks (the class/kinds
      -- tags, the chunk carrier marks, the pointer token), never a field.
      if type(k) == "string" then
        if type(val) == "table" and val[__dealCarrierKeys.kind] == "class" then
          __hostClassProject(val[__dealCarrierKeys.classname], val, seen)
        else
          v[k] = __factories.__hostNumProject(val, seen)
        end
      end
    end
    return v
  end
  if not v[__dealCarrierKeys.c] then return v end
  if seen == nil then seen = {} end
  local out = {[__dealCarrierKeys.kind] = "class", [__dealCarrierKeys.classname] = desc}
  seen[v] = out
  if v[__dealCarrierKeys.ptr] ~= nil then out[__dealCarrierKeys.ptr] = v[__dealCarrierKeys.ptr] end
  if type(v[__dealCarrierKeys.f]) == "table" then
    for k, val in pairs(v[__dealCarrierKeys.f]) do
      if type(val) == "table" and val[__dealCarrierKeys.c] then
        out[k] = __hostClassProject(val[__dealCarrierKeys.id], val, seen)
      elseif type(val) == "table" and val[__dealCarrierKeys.d] then
        out[k] = __hostClassProject("Error", val, seen)
      else
        out[k] = __factories.__hostNumProject(val, seen)
      end
    end
  end
  return out
end
-- The wrapper-to-chunk class-value carrier projection (F4): the declared
-- identity text tags one fresh chunk-representation value whose declared
-- field set is the runtime instance's own non-tag keys (its phase-1
-- admission and phase-2 fill make them exactly the declared fields) and
-- whose pointer token carries its pointer. The host-to-DEAL conversion
-- itself is the host-carrier bridge's inbound direction (__hostCarrierIn),
-- which subsumes the landed class/array projection: a HOST-kind identity
-- becomes the dual-tagged instance (top-level declared fields, the runtime
-- class/identity marks, and the chunk __c/__id tags the emitted field ops
-- and the chunk matcher read), a DEAL identity keeps the chunk
-- __f/__p carrier this helper's callers hold, the builtin Error instance
-- maps to the chunk __d carrier — the shape every emitted Error read and
-- boundary check observes — arrays become the __a carrier, and the
-- recursion is memoized per crossing so a host object named twice is one
-- DEAL value. The source value is never mutated; a value already carrying
-- the chunk representation passes through. The landed identity guard keeps
-- its E8010 code and identity-arm text (the loaded wrapper's own return
-- cell normally rejects an identity mismatch first, so the guard is a
-- fail-closed residue, never a second failure authority).
local function __hostDealProject(desc, v, origin)
  if type(v) ~= "table" then return v end
  if v[__dealCarrierKeys.c] then return v end
  if v[__dealCarrierKeys.kind] ~= "class" then return v end
  if v[__dealCarrierKeys.classname] ~= desc then
    -- The bridge guard keeps its landed E8010 code while its text is the
    -- identity arm's own template (no composed spelling).
    return error(__failExpr("E8010",
      __renderTemplate("CLASS_IDENTITY", {expected = desc,
        actual = tostring(v[__dealCarrierKeys.classname])}), origin, desc, v[__dealCarrierKeys.classname], true), 0)
  end
  return __factories.__hostCarrierIn(desc, v, {})
end
-- The declared parameter cell of a function-typed host position: the
-- loaded matcher's own rule over the DEAL function carrier (byte-exact
-- carried canonical descriptor) or a host-facing wrapper; the pinned
-- E8010 text is the loaded wrapper's own parameter projection. A
-- language null (the chunk's raw nil or its __NULL sentinel) is the
-- language-null carrier, so its actual projects table like the oracle's
-- NullValue and the JVM's present null — never the absent marker's nil.
-- The absent marker (the chunk's own or the deployed runtime's) is not a
-- language null: it takes the named missing-to-null mapping at a
-- nullable position and the closed parameter cell at every other
-- declared position.
local function __hostFnParam(desc, inner, index, v, origin)
  local function kindReason()
    return __renderTemplate("TYPED_BOUNDARY_KIND", {kind = "function"})
  end
  if v == __MISSING or (__rtMissing ~= nil and v == __rtMissing) then
    if string.sub(desc, 1, 1) == "?" then return __rt.__NULL end
    return error(__arm("HOST_PARAMETER_CELL", {index = index, inner = kindReason()},
      origin, desc, __typedBoundaryKind("missing", v)), 0)
  end
  if v == nil or v == __NULL then
    if string.sub(desc, 1, 1) == "?" then return __rt.__NULL end
    return error(__arm("HOST_PARAMETER_CELL", {index = index, inner = kindReason()},
      origin, desc, __carrierKind(__rt.__NULL)), 0)
  end
  local carried = nil
  if type(v) == "table" then
    if v[__dealCarrierKeys.csig] ~= nil then carried = v[__dealCarrierKeys.csig]
    elseif v[__dealCarrierKeys.kind] == "function" then carried = v.sig end
  end
  if carried == nil then
    return error(__arm("HOST_PARAMETER_CELL", {index = index, inner = kindReason()},
      origin, desc, __carrierKind(v)), 0)
  end
  if carried ~= inner then
    return error(__arm("HOST_PARAMETER_CELL", {index = index,
      inner = __renderTemplate("FUNCTION_SIGNATURE_MISMATCH",
        {expected = inner, actual = carried})}, origin, desc, __carrierKind(v)), 0)
  end
  return v
end
-- The closed kind text of one declared host descriptor (the {kind}
-- parameter of the typed-boundary kind arm and the inner reason of the
-- host parameter cell): the declared class/array/function descriptors
-- project their own kind words, every other descriptor its own text.
-- The host-crossing helpers ride the chunk's one factory store rather
-- than global names: a global assignment is clobbered when a second
-- chunk of the same process loads (the emitted artifacts support several
-- chunks in one process), while a field of this chunk's own store keeps a
-- retained export on its own chunk's helpers and sentinels — and the
-- store is already a chunk-level local, so the helper set spends no
-- main-chunk local (the LuaJIT 200-local bound).
__factories.__hostDeclKind = function(desc)
  while string.sub(desc, 1, 1) == "?" or string.sub(desc, 1, 1) == "!" do
    desc = string.sub(desc, 2)
  end
  if desc == "null|undefined" then return "null" end
  if desc == "record" or desc == "record[string]" then return "table" end
  if desc == "Error" then return "class instance" end
  if string.sub(desc, 1, 1) == "@" then return "class instance" end
  if string.sub(desc, 1, 1) == "[" then return "array" end
  if string.sub(desc, 1, 1) == "(" or string.sub(desc, 1, 9) == "async(" then
    return "function"
  end
  return desc
end
-- The admission of one declared host position before the loaded matcher:
-- the chunk's language-null representation — the raw nil the null literal
-- emits and the chunk's own __NULL sentinel — crosses as the deployed
-- runtime's explicit null sentinel only when the declared position admits
-- null (the null descriptor itself and every nullable position). The
-- absent marker (the chunk's __MISSING and the deployed runtime's own
-- __rt.__MISSING) is not a language null: at a nullable position it takes
-- the named missing-to-null mapping, and at every other declared position
-- it renders the closed HOST_PARAMETER_CELL failure — the declared kind's
-- reason, the declared descriptor as expected, and the absent marker's
-- nil kind as actual — never the table the representation-only matcher
-- rows would wrongly admit (the deployed table row accepts every Lua
-- table and the array row every element-less one, so the absent marker
-- must be distinguished here, before the matcher runs). A language null
-- at a non-nullable position likewise renders the closed failure with the
-- language-null carrier's table kind as actual. The helper rides the
-- chunk's one factory store like the other host-crossing helpers, so a
-- retained export keeps its own chunk's admission (a global assignment
-- would be clobbered by the next chunk) without spending a main-chunk
-- local.
__factories.__hostParamAdmit = function(desc, index, v, origin)
  -- The value model's numeric variant carrier (the read-side carrier and
  -- the host completion crossing's carrier) projects to the number it
  -- stands for: the loaded matcher admits a plain number at an int, a
  -- number, or a nullable-numeric position and the raw host observes the
  -- number its declared host-facing carrier names, exactly like the
  -- shared JVM runtime hands the host method the declared boxed
  -- carrier's value. A carrier at any other declared position loses its
  -- internal table shape too, so the closed inner reason is the
  -- position's own text, never the carrier table's Lua type.
  if type(v) == "table" and v[__dealCarrierKeys.jn] then v = v.d end
  local prefix = string.sub(desc, 1, 1)
  local admitsNull = desc == "null" or desc == "null|undefined" or desc == "unknown" or prefix == "?"
  local admitsUndefined = desc == "undefined" or desc == "null|undefined" or desc == "unknown"
    or prefix == "!" or string.sub(desc, 1, 2) == "?!"
  if v == __MISSING or (__rtMissing ~= nil and v == __rtMissing) then
    v = __rt.__UNDEFINED
  end
  if v == __UNDEFINED or v == __rt.__UNDEFINED then
    if admitsUndefined then return __rt.__UNDEFINED end
    local inner = __renderTemplate("TYPED_BOUNDARY_KIND",
      {kind = __factories.__hostDeclKind(desc)})
    return error(__arm("HOST_PARAMETER_CELL", {index = index, inner = inner},
      origin, desc, "undefined"), 0)
  end
  if v ~= nil and v ~= __NULL then
    -- The shared carrier of a declared array position crosses unchanged,
    -- null elements included: the chunk's null sentinel is the deployed
    -- runtime's own __rt.__NULL (the runtime-binding preamble aliases
    -- them), so the loaded matcher admits a null element at a nullable
    -- element position and the raw host observes the sentinel, while the
    -- DEAL side keeps the same carrier object — its identity, its aliases,
    -- and every host in-place write (ISSUE-0814). No projection runs, so a
    -- repeated or nested reference stays one host array.
    return v
  end
  if admitsNull then return __rt.__NULL end
  local inner = __renderTemplate("TYPED_BOUNDARY_KIND",
    {kind = __factories.__hostDeclKind(desc)})
  return error(__arm("HOST_PARAMETER_CELL", {index = index, inner = inner},
    origin, desc, __carrierKind(__rt.__NULL)), 0)
end
-- The declared parameter cell of one host call: the loaded runtime's own
-- matcher (the wrapper's cell), projected through the pinned E8010
-- parameter template at the call origin. The crossing admits a
-- language-null representation only at a declared null or nullable
-- position (normalized to the deployed runtime's explicit null sentinel,
-- the one the chunk's own sentinel aliases in a runtime-binding chunk) and
-- renders the closed
-- parameter cell's own failure at an incompatible descriptor before the
-- loaded matcher can project its carrier. A genuine absence (the
-- __MISSING marker, the chunk's own or the deployed runtime's) is never
-- a language null: it takes the named missing-to-null mapping at a
-- nullable position and the closed parameter cell at every other
-- declared position, before the representation-only matcher can admit
-- the marker's table shape.
local function __hostParamCell(desc, index, v, origin)
  v = __factories.__hostParamAdmit(desc, index, v, origin)
  if desc == "Error" or string.sub(desc, 1, 1) == "@" then
    return __hostClassCell(desc, index, v, origin, false)
  end
  local ok, checked = pcall(__rt.check_type, desc, v)
  if ok then
    if checked == __rt.__NULL then return __NULL end
    return checked
  end
  -- The closed inner reason of the loaded matcher's failure: the arm the
  -- matcher selected (the raised table's own selection), rendered by the
  -- chunk's serialized arm table. A failure without a selection is a
  -- producer defect, never copied text.
  local selection = type(checked) == "table" and checked.arm or nil
  if type(selection) ~= "table" then
    error("the loaded boundary matcher raised a failure with no closed arm "
      .. "selection (the chunk renders the selected arm's own template; a "
      .. "producer defect)", 0)
  end
  local inner = __renderTemplate(selection.id, selection.values)
  return error(__hostEvidence(__arm("HOST_PARAMETER_CELL", {index = index, inner = inner},
    origin, desc, __carrierKind(v)), checked), 0)
end
-- The declared-kind event atom of one host-crossing value (the
-- declared-cell boundaries of the host arms): the deployed runtime's
-- null sentinel and the chunk's own sentinel are the language null, so
-- a null position atomizes as "null" exactly like the oracle's
-- NullValue. The value-derived atom (the completion-value effect) is
-- the prelude's own 1-argument __hostAtom — this helper is
-- deliberately named apart so the two never shadow each other in a
-- chunk that carries both.
local function __hostCellAtom(kind, v)
  if v == nil or v == __NULL or v == __rt.__NULL then return "null" end
  return __atom(kind, v)
end
local function __hostReturnCell(desc, v, origin, nothing)
  if desc == "never" then return error(__arm("TYPED_BOUNDARY_KIND", {kind="never"}, origin,
    "never", __typedActual("ref", v)), 0) end
  if nothing and v == nil then
    return error(__arm("HOST_SYNC_RETURN_NOTHING", {expected = desc}, origin, desc,
      "nothing"), 0)
  end
  if desc == "Error" or string.sub(desc, 1, 1) == "@" then
    return __hostClassCell(desc, 0, v, origin, true)
  end
  local ok, checked = pcall(__rt.check_type, desc, v)
  if not ok then
    -- The closed inner reason of the loaded matcher's failure: the arm the
    -- matcher selected, rendered by the chunk's serialized arm table. A
    -- failure without a selection is a producer defect, never copied text.
    local selection = type(checked) == "table" and checked.arm or nil
    if type(selection) ~= "table" then
      error("the loaded boundary matcher raised a failure with no closed arm "
        .. "selection (the chunk renders the selected arm's own template; a "
        .. "producer defect)", 0)
    end
    local inner = __renderTemplate(selection.id, selection.values)
    return error(__hostEvidence(__arm("HOST_SYNC_RETURN_CELL", {inner = inner}, origin, desc,
      __carrierKind(v)), checked), 0)
  end
  if checked == __rt.__NULL then return nil end
  -- The host-to-DEAL projection of the admitted return value: the
  -- host-carrier bridge's inbound direction subsumes the landed class and
  -- array projections — a declared HOST-kind class becomes the dual-tagged
  -- instance (top-level declared fields, the runtime class/identity marks,
  -- and the chunk __c/__id tags), a declared T[] becomes the __a carrier
  -- with its exact length and per-slot numeric marks, nested class fields
  -- and arrays project recursively, a runtime function wrapper and an
  -- already-DEAL value cross identically, the builtin Error instance maps
  -- to the chunk __d carrier. Admitted tables normalize in place and retain
  -- original identity; private carrier metadata does not copy user data.
  -- The crossing memo preserves sharing and terminates cyclic host graphs.
  local memo = __factories.__hostMemo
  if memo == nil then
    memo = {}
    __factories.__hostMemo = memo
  end
  return __factories.__hostCarrierIn(desc, checked, memo)
end
-- The DEAL function value call the host performs through the declared
-- function bridge: the carrier's own body runs (its own return cell
-- applies), an adapter carrier runs the D15 protocol.
local function __dealFnValue(w, ...)
  if w[__dealCarrierKeys.mode] ~= nil then return __adaptInvoke(w, "-", ...) end
  return w[__dealCarrierKeys.fn](...)
end
-- The host-facing projection of one declared function position (H7): the
-- declared host wrapper class's LuaJIT twin — a plain Lua function the
-- host calls; a host-facing wrapper passes through unadapted and anything
-- else is left to the parameter cell.
--
-- The adapter is the one conversion site of a DEAL function value
-- (ISSUE-0854): a chunk function carrier becomes the documented LuaJIT
-- function value {[__kind] = "function", sig = <canonical signature>,
-- f = <plain Lua closure>}, a runtime wrapper passes through unchanged in
-- both directions, and a raw Lua function passes unchanged so the
-- declared cell keeps the landed closed kind arm. The declared function
-- position of __hostProjectArg and the bridge's outbound function branch
-- both delegate here: there is no second adapter.
--
-- Inbound, the adapter runs the DEAL function's declared parameter-entry
-- cells at every recorded position: the host-supplied value takes the
-- host-carrier bridge's inbound projection at the cell's canonical
-- descriptor (__hostCarrierIn: a host class instance becomes the
-- dual-tagged DEAL instance with its declared top-level fields — nested
-- class and array values included — a declared array the DEAL array
-- carrier, class members of a table their DEAL representation, aliases
-- one DEAL value through the invocation's one memo), and the position's
-- own typed-boundary cell then admits the projected value or raises the
-- closed failure a DEAL call site's FUNCTION_PARAMETER cell raises, so a
-- host-passed value never reaches the body outside its declared type.
-- Every declared position runs its cell, with the projected value the
-- host supplied or nil for an omitted position, so an omitted
-- non-nullable argument fails closed at the entry and an omitted
-- nullable argument follows the named null mapping — exactly like the
-- CALLBACK_INVOKE entry and the JS lane's callback prologue. `cells` is
-- the recorded one-based parameter set of the declared signature ({check
-- dialect, static kind, canonical text}); a position without a recorded
-- set keeps the direct invocation. A cell failure keeps the host call
-- site's origin (the crossing that handed the callback to the host), so
-- the closed failure is attributed to the declared boundary rather than
-- an unknown origin.
--
-- Outbound, the body's result takes the same bridge's outbound projection
-- at the declared return descriptor of this adapter's own
-- __hostFnShapes entry, so the host observes the declared value mapping
-- (a declared class instance with its top-level declared fields, a
-- declared array carrier, a DEAL function value's documented wrapper, the
-- deployed null sentinel for a language null) and never a lane-private
-- carrier. The shape lookup and its missing-entry producer diagnostic are
-- the bridge's; the cells and the return descriptor read here are the
-- emitted declaration metadata, and one memo covers the whole invocation.
__factories.__hostFunctionOrigins = setmetatable({}, {__mode = "k"})
__factories.__hostFunctionBridges = setmetatable({}, {__mode = "k"})
__factories.__hostFunctionSources = setmetatable({}, {__mode = "k"})
local function __hostFnArg(desc, inner, cells, origin, v)
  if type(v) ~= "table" then return v end
  if origin ~= nil then __factories.__hostFunctionOrigins[v] = origin end
  if v[__dealCarrierKeys.kind] == "function" then return v end
  if v[__dealCarrierKeys.fn] == nil then return v end
  local bridges = __factories.__hostFunctionBridges[v]
  if bridges == nil then bridges = {}; __factories.__hostFunctionBridges[v] = bridges end
  if bridges[inner] ~= nil then return bridges[inner] end
  local carrier = v
  local shape = __factories.__hostFnShapes[inner]
  local ret = nil
  if shape ~= nil then ret = shape.ret end
  local bridge = {[__dealCarrierKeys.kind] = "function", sig = inner,
          f = function(...)
            local n = select("#", ...)
            local memo = {}
            if cells == nil then
              return __factories.__hostCarrierOut(ret,
                __dealFnValue(carrier, ...), memo)
            end
            local args = {...}
            for i = 1, #cells do
              local cell = cells[i]
              local value = nil
              if i <= n then
                value = __factories.__hostCarrierIn(cell[3], args[i], memo)
              end
              local ok, checked = pcall(__bcheck, cell[1], cell[2], value,
                cell[3])
              if not ok then
                if type(checked) == "table" then checked.o = __factories.__hostFunctionOrigins[carrier] or origin end
                error(checked, 0)
              end
              args[i] = checked
            end
            return __factories.__hostCarrierOut(ret,
              __dealFnValue(carrier, unpack(args, 1, n)), memo)
          end}
  bridges[inner] = bridge
  carrier.f = bridge.f
  __factories.__hostFunctionSources[bridge] = carrier
  return bridge
end
-- The declared host-facing projection of one checked parameter: after the
-- unchanged declared admission (__hostParamAdmit), a declared function
-- position keeps the one projected function adapter (__hostFnArg) with its
-- recorded parameter-entry cells, and every other declared position
-- delegates to the host-carrier bridge's DEAL-to-host direction
-- (__hostCarrierOut) — the declared descriptor's class identity and field
-- map, array element descriptor, and untyped container walk decide the
-- value's declared host representation. The bridge is total and memoized:
-- the per-crossing memo (__factories.__hostMemo, created once per host
-- call by the emitting site) makes two aliased arguments reach the host as
-- one object, and the bridge never composes a failure — the declared cell
-- below stays the only admission/failure authority. The crossing admits a
-- language-null representation only at a declared null or nullable
-- position (normalized to the deployed runtime's explicit null sentinel,
-- so the loaded matcher admits it and the raw host observes the sentinel,
-- never a plain nil) and renders the closed parameter cell's own failure
-- at an incompatible descriptor; the __MISSING absence marker is not a
-- language null: it takes the named missing-to-null mapping at a nullable
-- position and the closed parameter cell at every other declared
-- position, never the marker's table shape.
local function __hostProjectArg(desc, inner, index, v, origin, cells)
  v = __factories.__hostParamAdmit(desc, index, v, origin)
  if v == __rt.__NULL then return v end
  if inner ~= nil and (string.sub(inner, 1, 1) == "("
      or string.sub(inner, 1, 9) == "async(") then
    return __hostFnArg(desc, inner, cells, origin, v)
  end
  -- The per-crossing memo: the emitting site creates one per host call and
  -- threads every declared parameter position through it, so a value the
  -- bridge re-represents once is the same host object at every alias. A
  -- session that reaches this helper without a prepared memo still gets
  -- one (the crossing stays memoized, never per argument value).
  local memo = __factories.__hostMemo
  if memo == nil then
    memo = {}
    __factories.__hostMemo = memo
  end
  return __factories.__hostCarrierOut(desc, v, memo)
end
--- The canonical DEAL error table of one host-boundary failure: the
-- loaded runtime raises the DEALRuntimeError shape ({code, message,
-- file, line, column, expected, actual}); the emitted chunk speaks the
-- __d-tagged carrier every consumer projects, so the host arm converts
-- it once at the boundary and rethrows the identical code, message,
-- expected, actual, and origin.
local function __hostError(e, origin)
  if type(e) == "table" and e[__dealCarrierKeys.defect] then error(e, 0) end
  if type(e) ~= "table" then return __failExpr("E8010", tostring(e), origin) end
  if e[__dealCarrierKeys.d] then return e end
  if e.code == nil or e.message == nil then return __failExpr("E8010", tostring(e), origin) end
  local o = origin
  if e.file ~= nil then
    o = tostring(e.file)..":"..tostring(e.line)..":"..tostring(e.column)
  end
  return __failExpr(e.code, e.message, o, e.expected, e.actual)
end
__factories.__hostError = __hostError
""";

    /**
     * The host-carrier bridge pair (ISSUE-0850): the one pair of total,
     * memoized, representation-directed projections every host crossing
     * delegates to. {@code __hostCarrierOut} is the DEAL-to-host direction,
     * {@code __hostCarrierIn} the host-to-DEAL direction; both are fields of
     * the chunk's one factory store (so no main-chunk local is added), both
     * take the declared canonical descriptor text at a declared position and
     * {@code nil} at an untyped position, and both compose no DEAL failure:
     * the declared cells keep their landed code/text/expected/actual/origin
     * and the bridge is total, idempotent, and memoized per crossing (the
     * memo entry is registered before the children, so finite cycles
     * terminate and every alias maps to one target object). The function
     * value branch delegates to the one projected function adapter
     * ({@code __hostFnArg}) using the emitted {@code __hostFnShapes} entry;
     * a chunk carrier whose canonical signature has no entry is a plain
     * producer diagnostic naming the signature, never a DEAL failure and
     * never a body invocation without its declared parameter entry. The
     * array/table numerics stay the landed in-place projection
     * ({@code __hostNumProject}) and a class value's own fields take that
     * same walk, nested class values included, so a decoded numeric slot
     * reaches the host as the declared number while the instance keeps its
     * identity; class values use the emitted
     * {@code __hostClassFields}/{@code __hostClassKinds} metadata; the
     * DEAL-side value is never mutated beyond that in-place numeric
     * projection and a host-origin object is copied, never mutated. The
     * pair is emitted only in the host-binding prelude
     * (after the metadata and the helpers it composes) and never reaches a
     * host-free chunk.
     */
    private static final String HOST_CARRIER_BRIDGE_PRELUDE = """
-- The host-carrier bridge pair (ISSUE-0850): one pair of total,
-- memoized, representation-directed projections behind every host-carrier
-- re-representation. __hostCarrierOut is the DEAL-to-host direction and
-- __hostCarrierIn the host-to-DEAL direction; both are fields of the
-- chunk's one factory store (no main-chunk local), both take the declared
-- canonical descriptor text at a declared position and nil at an untyped
-- position, and both delegate the function-value adapter and the container
-- numerics to the landed helpers. Neither composes a DEAL failure: the
-- declared cells stay the only failure authority (a missing function-shape
-- entry is a plain producer diagnostic, never a language failure).
-- Error.message and the diagnostic m spelling are one live slot.
__factories.__errorMessageMeta = {
  __index = function(v, key) if key == "message" then return rawget(v, "m") end end,
  __newindex = function(v, key, value)
    if key == "message" then rawset(v, "m", value) else rawset(v, key, value) end
  end
}
__factories.__errorCarrier = function(v)
  if getmetatable(v) ~= __factories.__errorMessageMeta then
    if rawget(v, "message") ~= nil then rawset(v, "m", rawget(v, "message")) end
    rawset(v, "message", nil)
    setmetatable(v, __factories.__errorMessageMeta)
  end
  return v
end
-- Convert only public string data in place. Private descriptor, numeric,
-- presence and order storage keeps its identity; graph nodes are never copied.
__factories.__hostTextGraph = function(v, outbound, seen)
  local function convert(text)
    if type(text) ~= "string" or not __jsonValidUtf8(text) then return text end
    if outbound then return __rt.string_transport(text) end
    return __rt.string_normalize(text)
  end
  if type(v) == "string" then return convert(v) end
  if seen == nil then seen = {} end
  local pending = {v}
  while #pending > 0 do
    local node = pending[#pending]; pending[#pending] = nil
    local admitted = type(node) == "table" and node ~= __NULL and node ~= __rt.__NULL
      and node ~= __UNDEFINED and node ~= __MISSING and not seen[node]
    if admitted then
      admitted = (getmetatable(node) == nil or rawget(node, __dealCarrierKeys.c) ~= nil
        or rawget(node, __dealCarrierKeys.d) ~= nil or rawget(node, __dealCarrierKeys.kind) ~= nil)
        and not rawget(node, __dealCarrierKeys.jn) and not rawget(node, __dealCarrierKeys.fn)
        and rawget(node, __dealCarrierKeys.kind) ~= "function"
        and rawget(node, __dealCarrierKeys.kind) ~= "async"
    end
    if admitted then
      seen[node] = true
      if rawget(node, __dealCarrierKeys.d) then
        node.name = convert(node.name); node.code = convert(node.code); node.m = convert(node.m)
      else
        local fields = rawget(node, __dealCarrierKeys.f)
        if type(fields) == "table" and fields ~= node then pending[#pending + 1] = fields end
        local entries = {}
        for key, value in pairs(node) do
          if type(key) == "string" or type(key) == "number" then
            entries[#entries + 1] = {key, value}
          end
        end
        local presence, marks, order = rawget(node, __dealCarrierKeys.keys),
          rawget(node, __dealCarrierKeys.nK), rawget(node, __dealCarrierKeys.order)
        for i = 1, #entries do
          local key, value = entries[i][1], entries[i][2]
          local target = type(key) == "string" and convert(key) or key
          if target ~= key then
            node[key] = nil
            if type(presence) == "table" then presence[target] = presence[key]; presence[key] = nil end
            if type(marks) == "table" then marks[target] = marks[key]; marks[key] = nil end
          end
          node[target] = type(value) == "string" and convert(value) or value
          if type(value) == "table" then pending[#pending + 1] = value end
        end
        if type(order) == "table" then
          for i = 1, #order do
            local key = order[i]
            local target = convert(key)
            if target ~= key and type(presence) == "table" and presence[key] then
              presence[target] = presence[key]; presence[key] = nil
            end
            order[i] = target
          end
        end
      end
    end
  end
  return v
end
__factories.__hostCarrierOut = function(desc, v, memo)
  if memo == nil then memo = {__outDirection = true} end
  if memo.__textOut == nil then memo.__textOut = {} end
  v = __factories.__hostTextGraph(v, true, memo.__textOut)
  if memo ~= nil and not memo.__outDirection then
    if memo.__outMemo == nil then memo.__outMemo = {__outDirection = true, __textOut = memo.__textOut} end
    memo = memo.__outMemo
  end
  if type(v) ~= "table" then
    if v == nil then return __rt.__NULL end
    if type(v) == "string" then return __rt.string_transport(v) end
    return v
  end
  if v == __NULL or v == __rt.__NULL then return __rt.__NULL end
  if v == __MISSING or (__rtMissing ~= nil and v == __rtMissing) then return v end
  if memo == nil then memo = {__outDirection = true} end
  local cached = memo[v]
  if cached ~= nil then return cached end
  if v[__dealCarrierKeys.jn] then return v.d end
  if v[__dealCarrierKeys.d] then
    v[__dealCarrierKeys.kind] = "class"; v[__dealCarrierKeys.classname] = "Error"
    return __factories.__errorCarrier(v)
  end
  if v[__dealCarrierKeys.c] then
    if v[__dealCarrierKeys.kind] ~= "class" then
      v[__dealCarrierKeys.classPlan] = __factories.__canonicalClassPlan(
        rawget(v, __dealCarrierKeys.classPlan) or __factories.__boundaryPlans[v[__dealCarrierKeys.id]])
    end
    v[__dealCarrierKeys.kind] = "class"; v[__dealCarrierKeys.classname] = v[__dealCarrierKeys.id]
    memo[v] = v
    local fields = v[__dealCarrierKeys.f]
    if type(fields) ~= "table" then fields = v end
    local declared = __factories.__hostClassFields[v[__dealCarrierKeys.id]] or {}
    for key, member in pairs(fields) do
      if type(key) == "string" then
        v[key] = __factories.__hostCarrierOut(declared[key], member, memo)
      end
    end
    -- One field store: retained host and DEAL aliases observe the same writes.
    v[__dealCarrierKeys.f] = v
    return v
  end
  if v[__dealCarrierKeys.fn] ~= nil then
    local carrier = v
    local sig = v[__dealCarrierKeys.csig] or v[__dealCarrierKeys.sig]
    local shape = __factories.__hostFnShapes[sig]
    if shape == nil then
      error("the DEAL function signature '" .. tostring(sig) .. "' has no declared host parameter shape (a producer coverage defect)", 0)
    end
    local wrapper = __hostFnArg(sig, sig, shape.cells, nil, carrier)
    v[__dealCarrierKeys.kind] = "function"; v.sig = sig; v.f = wrapper.f
    memo[v] = v
    return v
  end
  local function baseOf(d)
    if d == nil then return nil end
    return (string.gsub(d, "^[?!]+", ""))
  end
  local function arrayElementOf(d)
    local base = baseOf(d)
    if base ~= nil and string.sub(base,1,9)=="readonly[" then return string.sub(base,10,-2) end
    if base == nil or string.sub(base, 1, 1) ~= "[" then return nil end
    return string.sub(base, 2, -2)
  end
  -- A declared position whose value needs no representation change in
  -- either direction: the primitive and null descriptors. The container
  -- walk is descriptor-directed, so it never inspects an element/member
  -- the declared descriptor cannot re-represent (a later deep or cyclic
  -- subtree at a scalar position stays untouched and the declared cell
  -- remains the failure authority).
  local function scalarDesc(d)
    local base = baseOf(d)
    return base == "string" or base == "number"
      or base == "boolean" or base == "null"
  end
  if scalarDesc(desc) then return v end
  local function identityOf(d, carried)
    local base = baseOf(d)
    if base ~= nil and (base == "Error" or string.sub(base, 1, 1) == "@") then
      return base
    end
    return carried
  end
  local function fieldsOf(identity)
    if identity == nil then return nil end
    return __factories.__hostClassFields[identity]
  end
  local function fieldDescOf(fields, key)
    if fields == nil then return nil end
    return fields[key]
  end
  local changes
  changes = function(x, seen)
    if type(x) ~= "table" then return false end
    if x == __NULL or x == __rt.__NULL or x == __MISSING
        or (__rtMissing ~= nil and x == __rtMissing) then return false end
    if x[__dealCarrierKeys.jn] then return true end
    if x[__dealCarrierKeys.d] then return true end
    if x[__dealCarrierKeys.kind] == "function" then return false end
    if x[__dealCarrierKeys.fn] ~= nil then return true end
    if seen == nil then seen = {} end
    if seen[x] then return false end
    seen[x] = true
    if x[__dealCarrierKeys.kind] == "class" then
      if not x[__dealCarrierKeys.c] then return false end
      local fields = fieldsOf(x[__dealCarrierKeys.classname])
      for k, val in pairs(x) do
        if type(k) == "string" and changes(val, seen) then return true end
      end
      return false
    end
    if x[__dealCarrierKeys.c] then return true end
    if x[__dealCarrierKeys.a] ~= nil then
      local n = x[__dealCarrierKeys.n]
      if type(n) ~= "number" then n = #x end
      for i = 1, n do
        local element = x[i]
        if type(element) == "table"
            and element[__dealCarrierKeys.jn] then
          -- The landed in-place numeric projection of a declared array
          -- slot re-representation: the carrier keeps its identity and its
          -- per-slot marks.
        elseif changes(element, seen) then
          return true
        end
      end
      return false
    end
    if x[__dealCarrierKeys.t] ~= nil then
      for k, val in pairs(x) do
        if type(k) == "string" then
          if type(val) == "table" and val[__dealCarrierKeys.jn] then
            -- The landed in-place numeric projection of an object member.
          elseif changes(val, seen) then
            return true
          end
        end
      end
      return false
    end
    for k, val in pairs(x) do
      if changes(val, seen) then return true end
    end
    return false
  end
  -- The landed in-place numeric projection of a class value's own fields:
  -- a declared field holding a decoded __jn slot (directly or inside its
  -- array/table carrier) reaches the host as the declared number while the
  -- instance keeps its identity, its tags, and its fields. A nested class
  -- value takes the same walk. The walk keeps its own seen set: the
  -- crossing memo maps a source object to its target representation and
  -- must never record a walk marker.
  local numeric
  numeric = function(instance, seen)
    if type(instance) ~= "table" then return end
    if seen[instance] then return end
    seen[instance] = true
    for k, val in pairs(instance) do
      if type(k) == "string" then
        if type(val) == "table"
            and val[__dealCarrierKeys.kind] == "class" then
          numeric(val, seen)
        else
          local projected = __factories.__hostNumProject(val)
          if projected ~= val then instance[k] = projected end
        end
      end
    end
  end
  if v[__dealCarrierKeys.d] then
    local out = {[__dealCarrierKeys.kind] = "class",
      [__dealCarrierKeys.classname] = "Error", name = v.name, code = v.code, message = v.m}
    memo[v] = out
    return out
  end
  if v[__dealCarrierKeys.kind] == "function" then return v end
  if v[__dealCarrierKeys.kind] == "async" then return v end
  if v[__dealCarrierKeys.fn] ~= nil then
    local sig = v[__dealCarrierKeys.csig] or v[__dealCarrierKeys.sig]
    if sig == nil then
      error("the DEAL function value carries no canonical signature, so the"
        .. " host-carrier bridge cannot resolve its declared parameter entry"
        .. " (a producer coverage defect)", 0)
    end
    local shape = __factories.__hostFnShapes[sig]
    if shape == nil then
      error("the DEAL function value '" .. tostring(sig) .. "' has no"
        .. " __hostFnShapes entry in the host-carrier metadata (a producer"
        .. " coverage defect)", 0)
    end
    local out = __hostFnArg(sig, sig, shape.cells, nil, v)
    memo[v] = out
    return out
  end
  if v[__dealCarrierKeys.kind] == "class" then
    local identity = v[__dealCarrierKeys.classname]
    local fields = fieldsOf(identity)
    if not v[__dealCarrierKeys.c] then
      memo[v] = v
      numeric(v, {})
      return v
    end
    local recreate = false
    for k, val in pairs(v) do
      if type(k) == "string" and changes(val) then
        recreate = true
        break
      end
    end
    if not recreate then
      memo[v] = v
      numeric(v, {})
      return v
    end
    local out = {[__dealCarrierKeys.kind] = "class",
      [__dealCarrierKeys.classname] = identity,
      [__dealCarrierKeys.c] = true,
      [__dealCarrierKeys.id] = v[__dealCarrierKeys.id]}
    if v[__dealCarrierKeys.ptr] ~= nil then
      out[__dealCarrierKeys.ptr] = v[__dealCarrierKeys.ptr]
    end
    memo[v] = out
    for k, val in pairs(v) do
      if type(k) == "string" and val ~= nil then
        out[k] = __factories.__hostCarrierOut(
          fieldDescOf(fields, k), val, memo)
      end
    end
    return out
  end
  if v[__dealCarrierKeys.c] then
    local identity = identityOf(desc, v[__dealCarrierKeys.id])
    local kind = nil
    if identity ~= nil then kind = __factories.__hostClassKinds[identity] end
    local fields = fieldsOf(identity)
    if kind ~= nil and fields == nil then
      error("the class identity '" .. tostring(identity) .. "' has no"
        .. " __hostClassFields entry in the host-carrier metadata (a producer"
        .. " coverage defect)", 0)
    end
    local out = {[__dealCarrierKeys.kind] = "class",
      [__dealCarrierKeys.classname] = identity}
    if kind == nil then
      out[__dealCarrierKeys.c] = true
      out[__dealCarrierKeys.id] = identity
    end
    if v[__dealCarrierKeys.ptr] ~= nil then
      out[__dealCarrierKeys.ptr] = v[__dealCarrierKeys.ptr]
    end
    memo[v] = out
    local values = v[__dealCarrierKeys.f]
    if type(values) == "table" then
      for k, val in pairs(values) do
        if type(k) == "string" and val ~= nil then
          out[k] = __factories.__hostCarrierOut(
            fieldDescOf(fields, k), val, memo)
        end
      end
    end
    return out
  end
  if v[__dealCarrierKeys.a] ~= nil then
    local n = v[__dealCarrierKeys.n]
    if type(n) ~= "number" then n = #v end
    local elementDesc = arrayElementOf(desc)
    local recreate = false
    if not scalarDesc(elementDesc) then
      for i = 1, n do
        local element = v[i]
        if not (type(element) == "table"
            and element[__dealCarrierKeys.jn]) and changes(element) then
          recreate = true
          break
        end
      end
    end
    if not recreate then
      __factories.__hostNumProject(v)
      memo[v] = v
      return v
    end
    local out = v
    local sourceMarks = v[__dealCarrierKeys.nK]
    local marks = nil
    if type(sourceMarks) == "table" then
      marks = {}
      for k, flag in pairs(sourceMarks) do marks[k] = flag end
      out[__dealCarrierKeys.nK] = marks
    end
    memo[v] = out
    for i = 1, n do
      local element = v[i]
      if element ~= nil then
        if type(element) == "table" and element[__dealCarrierKeys.jn] then
          out[i] = element.d
          if element.k == "number" then
            if marks == nil then
              marks = {}
              out[__dealCarrierKeys.nK] = marks
            end
            marks[i] = true
          elseif marks ~= nil then
            marks[i] = nil
          end
        else
          out[i] = __factories.__hostCarrierOut(elementDesc, element, memo)
        end
      end
    end
    return out
  end
  if v[__dealCarrierKeys.t] ~= nil then
    local recreate = false
    for k, val in pairs(v) do
      if type(k) == "string"
          and not (type(val) == "table" and val[__dealCarrierKeys.jn])
          and changes(val) then
        recreate = true
        break
      end
    end
    if not recreate then
      __factories.__hostNumProject(v)
      memo[v] = v
      return v
    end
    local out = v
    local sourceMarks = v[__dealCarrierKeys.nK]
    local marks = nil
    if type(sourceMarks) == "table" then
      marks = {}
      for k, flag in pairs(sourceMarks) do marks[k] = flag end
      out[__dealCarrierKeys.nK] = marks
    end
    memo[v] = out
    local function put(key, val)
      -- The recorded presence is the authority, never the stored value: a
      -- present-null member is an ordered key whose copy slot stays nil,
      -- so the key is registered before the nil test.
      if val == nil then return end
      out[key] = __factories.__hostCarrierOut(nil, val, memo)
      if type(val) == "table" and val[__dealCarrierKeys.jn]
          and val.k == "number" then
        if marks == nil then
          marks = {}
          out[__dealCarrierKeys.nK] = marks
        end
        marks[key] = true
      end
    end
    local order = v[__dealCarrierKeys.order]
    if type(order) == "table" then
      for i = 1, #order do
        local key = order[i]
        if type(key) == "string" then put(key, v[key]) end
      end
    else
      for k, val in pairs(v) do
        if type(k) == "string" then put(k, val) end
      end
    end
    return out
  end
  local recreate = false
  for k, val in pairs(v) do
    if changes(val) then
      recreate = true
      break
    end
  end
  if not recreate then
    -- The landed in-place numeric projection of the carrier members: a
    -- plain host table keeps its identity, and its carrier members keep
    -- theirs while their numeric slots reach the host as declared numbers.
    for k, val in pairs(v) do
      if type(val) == "table" then __factories.__hostNumProject(val) end
    end
    memo[v] = v
    return v
  end
  local out = v
  memo[v] = out
  for k, val in pairs(v) do
    if type(k) == "string" then
      out[k] = __factories.__hostCarrierOut(nil, val, memo)
    elseif k ~= __dealCarrierKeys.keys and k ~= __dealCarrierKeys.order
        and k ~= __dealCarrierKeys.nK then
      out[k] = val
    end
  end
  -- A marker-created table's presence/order and per-slot numeric marks are
  -- its own mutable state (__orderAdd, __orderRemove, and __numKey write
  -- them): the copy carries fresh tables holding the same entries — the
  -- present-null keys included, since the presence map is the authority —
  -- so a later DEAL-side write to the copy never reaches the source.
  local sourceKeys = v[__dealCarrierKeys.keys]
  if type(sourceKeys) == "table" then
    local keys = {}
    for k, flag in pairs(sourceKeys) do keys[k] = flag end
    out[__dealCarrierKeys.keys] = keys
  end
  local sourceOrder = v[__dealCarrierKeys.order]
  if type(sourceOrder) == "table" then
    local order = {}
    for i = 1, #sourceOrder do order[i] = sourceOrder[i] end
    out[__dealCarrierKeys.order] = order
  end
  local sourceMarks = v[__dealCarrierKeys.nK]
  if type(sourceMarks) == "table" then
    local marks = {}
    for k, flag in pairs(sourceMarks) do marks[k] = flag end
    out[__dealCarrierKeys.nK] = marks
  end
  return out
end

__factories.__hostCarrierIn = function(desc, v, memo)
  if memo == nil then memo = {} end
  if memo.__textIn == nil then memo.__textIn = {} end
  v = __factories.__hostTextGraph(v, false, memo.__textIn)
  local source = __factories.__hostFunctionSources[v]
  if source ~= nil then return source end
  if type(v) == "table" and getmetatable(v) ~= nil
      and rawget(v, __dealCarrierKeys.c) == nil and rawget(v, __dealCarrierKeys.d) == nil
      and rawget(v, __dealCarrierKeys.kind) == nil then return v end
  if v == nil then return __NULL end
  if v == __rt.__NULL or v == __NULL then return __NULL end
  if type(v) == "string" then return require("deal.runtime").string_normalize(v) end
  if type(v) ~= "table" then return v end
  if v == __MISSING or (__rtMissing ~= nil and v == __rtMissing) then return v end
  if memo == nil then memo = {} end
  local cached = memo[v]
  if cached ~= nil then return cached end
  local base = desc
  if base ~= nil and string.sub(base, 1, 1) == "?" then
    base = string.sub(base, 2)
  end
  local function fieldDescOf(identity, key)
    if identity == nil then return nil end
    local fields = __factories.__hostClassFields[identity]
    if fields == nil then return nil end
    return fields[key]
  end
  -- The same descriptor-directed rule as the outbound direction: a
  -- declared primitive position needs no representation change, so
  -- an invalid table at it is left for the declared cell and a later deep
  -- or cyclic subtree of a declared array's scalar element is never
  -- inspected.
  local function scalarDesc(d)
    if d == nil then return false end
    local base = d
    if string.sub(base, 1, 1) == "?" then base = string.sub(base, 2) end
    return base == "string" or base == "number"
      or base == "boolean" or base == "null"
  end
  if scalarDesc(desc) then return v end
  if v[__dealCarrierKeys.c] then return v end
  if v[__dealCarrierKeys.d] then return __factories.__errorCarrier(v) end
  if v[__dealCarrierKeys.kind] == "async" then return v end
  if v[__dealCarrierKeys.kind] == "function" then return v end
  if v[__dealCarrierKeys.fn] ~= nil then return v end
  if v[__dealCarrierKeys.kind] == "class" then
    local identity = v[__dealCarrierKeys.classname]
    if identity == nil then return v end
    if identity == "Error" then
      local out = v
      out[__dealCarrierKeys.d] = true
      __factories.__errorCarrier(out)
      memo[v] = out
      return out
    end
    local kind = __factories.__hostClassKinds[identity]
    local fields = __factories.__hostClassFields[identity]
    if kind ~= nil and fields == nil then
      error("the class identity '" .. tostring(identity) .. "' has no"
        .. " __hostClassFields entry in the host-carrier metadata (a producer"
        .. " coverage defect)", 0)
    end
    local values = {}
    for k, val in pairs(v) do
      if k ~= __dealCarrierKeys.kind
          and k ~= __dealCarrierKeys.classname
          and k ~= __dealCarrierKeys.ptr
          and k ~= __dealCarrierKeys.c
          and k ~= __dealCarrierKeys.id then
        values[#values + 1] = {k, val}
      end
    end
    if kind == "deal" then
      local out = v
      out[__dealCarrierKeys.c] = true
      out[__dealCarrierKeys.id] = identity
      out[__dealCarrierKeys.f] = out
      out[__dealCarrierKeys.p] = {}
      if v[__dealCarrierKeys.ptr] ~= nil then
        out[__dealCarrierKeys.ptr] = v[__dealCarrierKeys.ptr]
      end
      memo[v] = out
      for i = 1, #values do
        local k = values[i][1]
        local val = values[i][2]
        local childDesc = nil
        if type(k) == "string" then childDesc = fieldDescOf(identity, k) end
        out[__dealCarrierKeys.f][k] =
          __factories.__hostCarrierIn(childDesc, val, memo)
        out[__dealCarrierKeys.p][k] = true
      end
      return out
    end
    local out = v
    out[__dealCarrierKeys.c] = true; out[__dealCarrierKeys.id] = identity
    if v[__dealCarrierKeys.ptr] ~= nil then
      out[__dealCarrierKeys.ptr] = v[__dealCarrierKeys.ptr]
    end
    memo[v] = out
    for i = 1, #values do
      local k = values[i][1]
      local val = values[i][2]
      local childDesc = nil
      if type(k) == "string" then childDesc = fieldDescOf(identity, k) end
      out[k] = __factories.__hostCarrierIn(childDesc, val, memo)
    end
    return out
  end
  local elementDesc = nil
  if base ~= nil and string.sub(base, 1, 1) == "[" then
    elementDesc = string.sub(base, 2, -2)
  end
  -- A value-directed walk of an inbound container: a member/element that
  -- is not already the DEAL representation (a host class instance or the
  -- runtime Error instance, directly or inside a nested container) needs
  -- the crossing. A private carrier that is already DEAL (the __c class
  -- carrier, the __d Error carrier, the __fn function carrier, a numeric
  -- variant, an async value) does not.
  local changes
  changes = function(x, seen)
    if type(x) ~= "table" then return false end
    if x == __NULL or x == __rt.__NULL or x == __MISSING
        or (__rtMissing ~= nil and x == __rtMissing) then return false end
    if x[__dealCarrierKeys.c] or x[__dealCarrierKeys.d] then return false end
    if x[__dealCarrierKeys.jn] then return false end
    if x[__dealCarrierKeys.kind] == "function"
        or x[__dealCarrierKeys.kind] == "async"
        or x[__dealCarrierKeys.fn] ~= nil then return false end
    if x[__dealCarrierKeys.kind] ~= nil then return true end
    if seen == nil then seen = {} end
    if seen[x] then return false end
    seen[x] = true
    if x[__dealCarrierKeys.a] ~= nil then
      local n = x[__dealCarrierKeys.n]
      if type(n) ~= "number" then n = #x end
      for i = 1, n do
        local element = x[i]
        if not (type(element) == "table"
            and element[__dealCarrierKeys.jn])
            and changes(element, seen) then return true end
      end
      return false
    end
    for k, val in pairs(x) do
      if type(k) == "string"
          and not (type(val) == "table" and val[__dealCarrierKeys.jn])
          and changes(val, seen) then return true end
    end
    return false
  end
  -- An inbound array carrier (the host echoed a DEAL value the outbound
  -- direction re-represented, so its elements are host-facing): a carrier
  -- keeps its identity while host-facing elements normalize in place,
  -- retaining carrier marks, numeric marks, sharing and cycles.
  if v[__dealCarrierKeys.a] ~= nil then
    local n = v[__dealCarrierKeys.n]
    if type(n) ~= "number" then n = #v end
    while rawget(v, n + 1) ~= nil do n = n + 1 end
    v[__dealCarrierKeys.n] = n
    local recreate = false
    if not scalarDesc(elementDesc) then
      for i = 1, n do
        local element = v[i]
        if not (type(element) == "table"
            and element[__dealCarrierKeys.jn])
            and changes(element) then
          recreate = true
          break
        end
      end
    end
    if not recreate then
      memo[v] = v
      return v
    end
    local out = v
    memo[v] = out
    local sourceMarks = v[__dealCarrierKeys.nK]
    if type(sourceMarks) == "table" then
      local marks = {}
      for k, flag in pairs(sourceMarks) do marks[k] = flag end
      out[__dealCarrierKeys.nK] = marks
    end
    out[__dealCarrierKeys.n] = n
    for i = 1, n do
      local element = v[i]
      if element ~= nil then
        if type(element) == "table" and element[__dealCarrierKeys.jn] then
          out[i] = element
        else
          out[i] = __factories.__hostCarrierIn(elementDesc, element, memo)
        end
      end
    end
    return out
  end
  if elementDesc ~= nil then
    local length = 0
    local present = 0
    for k in pairs(v) do
      if type(k) ~= "number" or k < 1 or k % 1 ~= 0 then return v end
      if k > length then length = k end
      present = present + 1
    end
    if present ~= length then return v end
    local out = v
    out[__dealCarrierKeys.a] = true
    out[__dealCarrierKeys.n] = 0
    out[__dealCarrierKeys.nK] = {}
    out[__dealCarrierKeys.elementDescriptor] = elementDesc
    memo[v] = out
    for i = 1, length do
      local element = v[i]
      if element ~= nil then
        out[i] = __factories.__hostCarrierIn(elementDesc, element, memo)
      end
    end
    out[__dealCarrierKeys.n] = length
    return out
  end
  local recreate = false
  for k, val in pairs(v) do
    if changes(val) then
      recreate = true
      break
    end
  end
  if not recreate then
    memo[v] = v
    return v
  end
  local out = v
  memo[v] = out
  for k, val in pairs(v) do
    if type(k) == "string" then
      out[k] = __factories.__hostCarrierIn(nil, val, memo)
    elseif k ~= __dealCarrierKeys.keys and k ~= __dealCarrierKeys.order
        and k ~= __dealCarrierKeys.nK then
      out[k] = val
    end
  end
  -- Retain the original presence/order and numeric maps on the same
  -- live table; no detached carrier or copy-back snapshot is introduced.
  local sourceKeys = v[__dealCarrierKeys.keys]
  if type(sourceKeys) == "table" then
    local keys = {}
    for k, flag in pairs(sourceKeys) do keys[k] = flag end
    out[__dealCarrierKeys.keys] = keys
  end
  local sourceOrder = v[__dealCarrierKeys.order]
  if type(sourceOrder) == "table" then
    local order = {}
    for i = 1, #sourceOrder do order[i] = sourceOrder[i] end
    out[__dealCarrierKeys.order] = order
  end
  local sourceMarks = v[__dealCarrierKeys.nK]
  if type(sourceMarks) == "table" then
    local marks = {}
    for k, flag in pairs(sourceMarks) do marks[k] = flag end
    out[__dealCarrierKeys.nK] = marks
  end
  return out
end
""";


    /**
     * The serialized closed failure-arm table (canonical failure-projection
     * authority P1/P4): the registry's arms, verbatim — id, code, template,
     * expected-token source, actual projection, render scope, and origin.
     * The table is the only failure-text source of the emitted chunk and is
     * compared against {@link FailureContractRegistry#canonicalArmSerialization()}
     * (no emitter-side fork).
     */
    private static String armTableLiteral() {
        StringBuilder out = new StringBuilder();
        out.append("local __arms = {\n");
        for (FailureArm arm : FailureContractRegistry.arms().values()) {
            out.append("  [").append(Session.luaString(arm.id().name())).append("] = {c=")
                .append(Session.luaString(FailureContractRegistry.codeOf(arm))).append(", t=")
                .append(Session.luaString(arm.template())).append(", e=")
                .append(Session.luaString(arm.expectedSource().name())).append(", a=")
                .append(Session.luaString(arm.actualProjection().name())).append(", s=")
                .append(Session.luaString(arm.scope().name())).append(", o=")
                .append(Session.luaString(arm.origin().name())).append(", k=")
                .append(Session.luaString(
                    FailureContractRegistry.parameterSourcesText(arm)));
            if (arm.pinnedExpectedText() != null) {
                // The arm's own pinned expected text (its expected field's
                // single source): the prelude renders it, never a literal
                // held at a failure site.
                out.append(", p=")
                    .append(Session.luaString(arm.pinnedExpectedText()));
            }
            out.append("},\n");
        }
        out.append("}\n");
        return out.toString();
    }

    /** The prelude with the serialized closed arm table spliced in. */
    private static String preludeWithArms() {
        String head = PRELUDE.replace("__ARM_TABLE__", armTableLiteral());
        return head + PRELUDE_ARM_RENDERER + armRendererTail();
    }

    /**
     * The arm-renderer tail operand of {@link #preludeWithArms()}: a
     * method (not a direct concatenation of the two constants) because
     * javac would otherwise fold the two halves into one over-limit
     * class-file string constant.
     */
    private static String armRendererTail() {
        return PRELUDE_ARM_RENDERER_TAIL;
    }

    private static final String PRELUDE = """
-- ==== shared runtime prelude ====
local __MISSING = setmetatable({}, {__tostring = function() return "missing" end})
local __NULL = setmetatable({}, {__tostring = function() return "null" end})
__dealCarrierKeys.undefinedSentinel = __dealCarrierKeys.undefinedSentinel or setmetatable({}, {__tostring = function() return "undefined" end})
local __UNDEFINED = __dealCarrierKeys.undefinedSentinel
-- The deployed runtime's own language-null sentinel (deal/runtime.lua's
-- __rt.__NULL). The chunk's runtime binding assigns it when the chunk
-- binds the deployed runtime (a host session) and aliases the
-- chunk's own __NULL to the same object, so one language-null
-- representation crosses a host boundary (ISSUE-0814); a host-free chunk
-- leaves it nil and keeps its own sentinel. The typed-boundary projection
-- classifies it as the language null exactly like the chunk's own
-- sentinel, so a runtime-produced carrier (a host-crossed table entry, a
-- runtime class field) reaching a failing walk position renders "null",
-- never the table spelling.
local __rtNull = nil
-- The deployed runtime's own absent-marker sentinel (deal/runtime.lua's
-- __rt.__MISSING — a value distinct from this chunk's __MISSING). The
-- chunk's runtime binding assigns it when the chunk binds the deployed
-- runtime; a host-free chunk leaves it nil. The typed-boundary projection
-- classifies it as the absent marker exactly like the chunk's own
-- sentinel, so a runtime-produced carrier (a host-crossed table entry, a
-- runtime class field) reaching a failing walk position renders "nil",
-- never the table spelling.
local __rtMissing = nil
-- The member-read helper (ISSUE-0239 E10): a present key yields the
-- stored value (a present null is the plain nil stored by the write
-- paths); an absent key yields the internal MISSING sentinel — exactly
-- JvmRuntime.Table.read's present/absent split, so the contextual
-- table-read boundary decides null-vs-error identically on both
-- targets. The __keys marker sub-table is the same one the TABLE_NEW /
-- MEMBER_WRITE / MEMBER_DELETE / INDEX_WRITE / INDEX_DELETE paths
-- maintain, so read and write presence stay consistent. A class
-- instance (E5: __c marker, __id tag, __p presence map, __f field
-- values with the __NULL sentinel for a present null) reads through
-- its presence map — present null yields nil and stays distinguishable
-- from an absent key via the presence map (has()/FIELD_READ).
-- A module export surface (the K15 namespace value an import alias cell
-- holds: a compiled module's publication table, a stdlib module's
-- cataloged-callable table, or the runtime-loaded host module table)
-- is the module's table in the shared table discipline without carrying a
-- compiler mark of its own: its entries stay exactly the module's
-- declared exports (the retained-caller ABI table and every publication
-- enumeration keep the reads child's payload), and the shared table
-- consumers read it through this identity-keyed namespace state. Its
-- presence is the entry's own non-nil slot (an entry is never a stored
-- nil), and the published value of an entry is __nsEntry's projection: a
-- compiled module's entry is the cross-chunk ABI wrapper ({__kind, sig,
-- f, __val}) whose __val is the identical value the direct __exportValue
-- read resolves, while a cataloged callable and a loaded host entry
-- carry no __val and are the entry itself. The state records the entry
-- order (the module's declared exports in declaration order plus every
-- later member/index write), the recorded keys, and the number-variant
-- marks of the entries written after creation. The registry is
-- chunk-global like the export-surface registry, so a surface a previous
-- chunk of the same process created keeps its state.
__nsSurfaces = __nsSurfaces or {}
local function __nsSurface(t)
  -- A torn or poisoned artifact whose load line never published the
  -- surface keeps it absent: the read path's own missing-entry row is the
  -- fail-closed projection, exactly as it is for an unpublished surface.
  if t == nil then return t end
  if __nsSurfaces[t] == nil then
    __nsSurfaces[t] = {keys = {}, order = {}, numbers = {}}
  end
  return t
end
local function __nsEntry(t, v)
  if __nsSurfaces[t] ~= nil and type(v) == "table" and v[__dealCarrierKeys.val] ~= nil then
    return v[__dealCarrierKeys.val]
  end
  return v
end
-- Records one surface's declared entry names in its namespace state (the
-- declared exports in declaration order): the emitted order list is the
-- emit-time fact, never the loader's own key order. The write is
-- idempotent (a name already recorded is not appended again), so a second
-- alias of one module re-records nothing, and an absent surface (a torn
-- or poisoned artifact whose load line never published it) stays absent —
-- the read path's own missing-entry row is the fail-closed projection.
local function __nsOrder(t, names)
  if t == nil then return t end
  __nsSurface(t)
  local ns = __nsSurfaces[t]
  for i = 1, #names do
    if not ns.keys[names[i]] then
      ns.order[#ns.order + 1] = names[i]
    end
    ns.keys[names[i]] = true
  end
  return t
end
local function __member(t, k, origin)
  if t[__dealCarrierKeys.c] then
    if t[__dealCarrierKeys.p][k] then
      local v = t[__dealCarrierKeys.f][k]
      if v == __NULL then return nil end
      return v
    end
    return __MISSING
  end
  local __ns = __nsSurfaces[t]
  if __ns ~= nil then
    -- The module namespace surface resolves in both of its branches: a
    -- member write to the surface (which records its key in the
    -- namespace state like any other table records __keys/__order) never
    -- hides the published entries, and the entry is projected through
    -- __nsEntry.
    local v = t[k]
    if v == nil then return __MISSING end
    return __nsEntry(t, v)
  end
  local __keys = t[__dealCarrierKeys.keys]
  if __keys ~= nil then
    -- Hosts retain the same table and can add a raw member without the
    -- compiler's insertion helper. Such a live value is still present.
    local value = t[k]
    if value ~= nil or __keys[k] then
      if t[__dealCarrierKeys.recordDescriptor] == "string" then
        __factories.__checkRecordValue(value, origin)
      end
      return value
    end
    return __MISSING
  end
  local v = t[k]
  if v == nil then return __MISSING end
  if t[__dealCarrierKeys.recordDescriptor] == "string" then
    __factories.__checkRecordValue(v, origin)
  end
  return v
end
local function __esc(s)
  if s == nil then return "" end
  local out = {}
  local i = 1
  while i <= #s do
    local c = string.sub(s, i, i)
    local b,b2,b3,b4 = string.byte(s,i,i+3)
    if b == 237 and b2 and b2 >= 160 and b2 <= 191
        and b3 and b3 >= 128 and b3 <= 191 then
      out[#out + 1] = string.format("\\\\u%04x", (b-224)*4096+(b2-128)*64+b3-128)
      i = i+3
    elseif b >= 240 and b <= 244 and b2 and b3 and b4
        and b2 >= 128 and b2 <= 191 and b3 >= 128 and b3 <= 191
        and b4 >= 128 and b4 <= 191 then
      local cp = (b-240)*262144+(b2-128)*4096+(b3-128)*64+b4-128-65536
      if cp >= 0 and cp <= 1048575 then
        out[#out+1] = string.format("\\\\u%04x\\\\u%04x",
          55296+math.floor(cp/1024),56320+cp%1024)
        i = i+4
      else out[#out+1] = c; i = i+1 end
    else
    if c == "\\\\" then out[#out + 1] = "\\\\\\\\"
    elseif c == "\\n" then out[#out + 1] = "\\\\n"
    elseif c == "\\t" then out[#out + 1] = "\\\\t"
    elseif c == "\\r" then out[#out + 1] = "\\\\r"
    elseif c == ";" then out[#out + 1] = "\\\\u003b"
    elseif c == "|" then out[#out + 1] = "\\\\u007c"
    elseif b < 32 or b == 127 then
      out[#out + 1] = string.format("\\\\u%04x", b)
    else out[#out + 1] = c end
    i = i+1
    end
  end
  return table.concat(out)
end
local function __framesText()
  if #__frames == 0 then return "-" end
  return table.concat(__frames, ",")
end
-- The balanced frame wrapper of one generated DEAL body: the body
-- carrier owns its own activation's frame, so every invocation — the
-- in-project call paths and the host invoking a published callable —
-- pushes exactly one label per active activation, repeated identical
-- labels included. The push and its matching pop stay balanced on the
-- success and the failure path. A chunk-global like the rest of the run
-- state, never a new chunk-level local (the main chunk's local budget
-- admits no more prelude helpers; the growing-factory guard loads the
-- real chunk with an appended 12-local probe body).
__frameWrap = function(__label, __fn)
  return function(...)
    table.insert(__frames, 1, __label)
    local __ok, __r = pcall(__fn, ...)
    table.remove(__frames, 1)
    if not __ok then
      error(__r, 0)
    end
    return __r
  end
end
local function __allocId(v)
  local id = __allocIds[v]
  if id == nil then
    id = __allocNext
    __allocNext = __allocNext + 1
    __allocIds[v] = id
  end
  return id
end
-- The compiled export read (M2): the nil-safe accessor of the
-- chunk-global program-scoped export-surface registry. A published
-- entry exposes the compiler-owned __val field (the published value
-- itself — the entry's f projection stays the retained-caller ABI's raw
-- callable); an absent surface, an absent entry, or an entry without a
-- published value projects the __MISSING sentinel, which atomizes as
-- "missing" — exactly the oracle's Value.MissingValue and the JVM
-- runtime's MISSING. The read allocates, wraps, and copies nothing.
local function __exportValue(module, name)
  local surface = __exportSurfaces[module]
  if surface == nil then return __MISSING end
  local entry = surface[name]
  if entry == nil then return __MISSING end
  local value = entry[__dealCarrierKeys.val]
  if value == nil then return __MISSING end
  return value
end
-- The host export read (M5): the module surface's entry itself. A
-- HOST module's surface is the loaded module table the MODULE_IMPORT
-- load publishes (__rt.load_host returns the wrapped export table), so
-- the entry is the host ABI's value — the read re-wraps nothing, copies
-- nothing, and runs no host code. An absent surface or entry (the load
-- has not run in this execution) projects the __MISSING sentinel, which
-- atomizes as "missing" — exactly the oracle's Value.MissingValue and the
-- JVM runtime's MISSING.
local function __exportHostValue(module, name)
  local surface = __exportSurfaces[module]
  if surface == nil then return __MISSING end
  local entry = surface[name]
  if entry == nil then return __MISSING end
  return entry
end
-- The numeric value view of one operand: a JSON_PARSE carrier (the
-- int/number-typed value the parsed graph carries) unwraps to its
-- number, a plain value passes through unchanged — the Lua value
-- model's realization of the shared JVM runtime's numberOf/longOf
-- tolerance, so every numeric consumer accepts either representation.
local function __num(v)
  if type(v) == "table" and v[__dealCarrierKeys.jn] then return v.d end
  return v
end
-- Preserve private per-slot numeric metadata across writes and bridges.
-- JSON spelling itself depends only on the binary64 value, never this mark.
local function __numKey(t, k, v, isNumber)
  if type(v) == "table" and v[__dealCarrierKeys.jn] then isNumber = (v.k == "number") end
  local ns = __nsSurfaces[t]
  if ns ~= nil then
    -- A module namespace surface keeps its number-variant marks in the
    -- namespace state: the surface's own entries stay the module's
    -- exports, exactly as the oracle's and the JVM's surfaces do.
    if isNumber then
      ns.numbers[k] = true
    else
      ns.numbers[k] = nil
    end
    return
  end
  if isNumber then
    local marks = t[__dealCarrierKeys.nK]
    if type(marks) ~= "table" then marks = {}; t[__dealCarrierKeys.nK] = marks end
    marks[k] = true
  else
    local marks = t[__dealCarrierKeys.nK]
    if type(marks) == "table" then marks[k] = nil end
  end
end
-- The read-side variant materialization: a plain number read from a
-- container slot whose recorded variant (__numKey) is number, or read
-- at a number-typed position while the slot's variant is int, becomes
-- a __jn carrier carrying its own variant; a plain number whose variant
-- matches the reading position stays plain. This keeps the closed
-- value model's int/number distinction through every typed boundary
-- (the oracle keeps the admitted variant and the shared JVM runtime
-- keeps the boxed Long/Double), so the JSON_STRINGIFY walker, the trace
-- atoms, and the failure actuals always see the value's own variant.
local function __readVar(t, k, v, wantsNumber)
  -- Retained host aliases may write scalar UTF-8 after the crossing.
  -- Do not decode malformed data before its owning boundary checks it.
  if type(v) == "string" then
    -- Four-byte scalar spellings become the canonical pair of unit spellings.
    -- Other bytes are untouched so owning boundary validation still rejects
    -- malformed carriers rather than decoding or repairing them here.
    return (string.gsub(v, "[\\240-\\244][\\128-\\191][\\128-\\191][\\128-\\191]", function(s)
      local a,b,c,d = string.byte(s,1,4)
      local cp = (a-240)*262144+(b-128)*4096+(c-128)*64+d-128
      if cp < 65536 or cp > 1114111 then return s end
      cp = cp-65536
      local hi,lo = 55296+math.floor(cp/1024),56320+cp%1024
      return string.char(224+math.floor(hi/4096),128+math.floor(hi/64)%64,128+hi%64,
        224+math.floor(lo/4096),128+math.floor(lo/64)%64,128+lo%64)
    end))
  end
  if type(v) ~= "number" then return v end
  local ns = __nsSurfaces[t]
  local marks = ns ~= nil and ns.numbers or t[__dealCarrierKeys.nK]
  if type(marks) == "table" and marks[k] == true then
    return {[__dealCarrierKeys.jn] = true, k = "number", d = v}
  end
  if wantsNumber then return {[__dealCarrierKeys.jn] = true, k = "number", d = v} end
  return v
end
-- The canonical hex-float spelling (Double.toHexString parity; the
-- single renderer of number atoms): NaN, both infinities and negative zero carry their Java
-- spellings (never LuaJIT's "inf"/"-inf"), a subnormal its
-- fixed-exponent denormal spelling, every other finite nonzero value
-- its shortest round-trippable hex form. Declared before __atom so the
-- number branch captures it as an upvalue.
local function __numHex(v)
  if v ~= v then return "NaN" end
  if v == math.huge then return "Infinity" end
  if v == -math.huge then return "-Infinity" end
  local neg = v < 0 or (v == 0 and 1 / v < 0)
  if v == 0 then return neg and "-0x0.0p0" or "0x0.0p0" end
  local m = neg and -v or v
  local sign = neg and "-" or ""
  -- A subnormal (|v| < 2^-1022) keeps Java's fixed-exponent denormal
  -- spelling: the fraction as 13 hex digits with its trailing zeros
  -- stripped and the pinned -1022 exponent ("0x0.0000000000001p-1022"),
  -- never LuaJIT's normalized "0x1p-1074". The two exact scalings
  -- recover the subnormal's integer significand (m * 2^1074, exact —
  -- every intermediate is a normal power-of-two scaling).
  if m < 2 ^ -1022 then
    local k = m * 2 ^ 537 * 2 ^ 537
    local hex = string.format("%013x", k)
    hex = string.gsub(hex, "0+$", "")
    if hex == "" then hex = "0" end
    return sign.."0x0."..hex.."p-1022"
  end
  local h = string.format("%a", m)
  h = string.gsub(h, "p(%+)(%d)", "p%2")
  if not string.find(h, ".", 1, true) then
    h = string.gsub(h, "^(0x[0-9a-f]+)p", "%1.0p")
  end
  return sign..h
end
local function __atom(kind, v)
  if type(v) == "table" and v[__dealCarrierKeys.d] then
    return "err:"..tostring(v.code or v.name)..":"..__esc(v.m or "")
  end
  if v == __UNDEFINED then return "undefined" end
  if type(v) == "number" then return "num:"..__numHex(v) end
  if v == __MISSING then return "missing" end
  if kind == "missing" then return "missing" end
  -- The value's own scalar kind wins over a mismatched declared kind
  -- (the oracle's atomOf): a deferred contextual read lets a wrong-kind
  -- value reach the consuming op's START, and the trace atoms must agree
  -- on the value's actual kind. Numeric carriers keep the declared-kind
  -- rule below (the int/number variant is carried by the value itself).
  if v == nil then return "null" end
  if type(v) == "string" then return "str:"..__esc(v) end
  if type(v) == "boolean" then return "bool:"..tostring(v) end
  if type(v) == "table" and v[__dealCarrierKeys.jn] then
    return __atom("number", v.d)
  end
  if kind == "null" then return "null" end
  if kind == "missing" then return "missing" end
  if kind == "bool" then return "bool:"..tostring(v) end
  if kind == "number" then
    if v ~= v then return "num:nan" end
    return "num:"..__numHex(v)
  end
  if kind == "string" then
    if v == nil then return "str:" end
    return "str:"..__esc(v)
  end
  if kind == "err" then
    return "err:"..tostring(v.code or v.name)..":"..__esc(v.m or "")
  end
  if kind == "ref" or kind == "table" or kind == "array" or kind == "function"
      or kind == "class" then
    return "ref:"..__allocId(v)
  end
  if string.sub(kind, 1, 9) == "nullable:" then
    if v == nil then return "null" end
    return __atom(string.sub(kind, 10), v)
  end
  return "missing"
end
local function __errtext(e)
  if type(e) == "table" and e[__dealCarrierKeys.d] then
    local parts = {e.code, __esc(e.m or ""), e.o or "-", e.e or "-", e.a or "-",
                   e.f or "-", e.cause and __errtext(e.cause) or "-"}
    return table.concat(parts, ";")
  end
  return "E9999;"..__esc(tostring(e))..";-;-;-;-;-"
end
-- The open-operation stack of the error unwind (the trace protocol's
-- exactly-one-terminal-per-START rule): every START records its event
-- fields, every terminal closes the newest record of its own op, and a
-- FAILURE additionally closes the still-open structure ops with no
-- failure arm of their own (BRANCH, LOOP, FOR_EACH) directly under the
-- failing op's record, innermost first, so an error escaping them
-- publishes each one's FAILURE terminal with the propagating error — the
-- oracle's enclosing-op unwind. A protected op (one whose own arm
-- publishes its terminal) stops the closure; its arm publishes its own.
-- The stack is a chunk-global like the rest of the run state, so the
-- prelude spends no main-chunk local on it (the LuaJIT 200-local bound).
__openOps = __openOps or {}
local function __ev(op, phase, kind, digest, parent, inputs, output, errtext)
  local parts = {__seq, __module, op, phase, kind, digest, parent}
  if inputs then
    for _, inp in ipairs(inputs) do parts[#parts + 1] = inp end
  end
  local line = "T|"..table.concat(parts, "|")
  if output then line = line.."|=>"..output end
  if errtext then line = line.."|!"..errtext end
  io.stderr:write(line.."\\n")
  io.stderr:flush()
  __seq = __seq + 1
  if phase == "START" then
    __openOps[#__openOps + 1] = {op = op, kind = kind, digest = digest,
                                 parent = parent, module = __module}
    return
  end
  for i = #__openOps, 1, -1 do
    if __openOps[i].op == op then
      table.remove(__openOps, i)
      break
    end
  end
  if phase == "FAILURE" then
    while #__openOps > 0 do
      local record = __openOps[#__openOps]
      if record.kind ~= "BRANCH" and record.kind ~= "LOOP"
          and record.kind ~= "FOR_EACH" then break end
      table.remove(__openOps)
      local closed = {__seq, record.module, record.op, "FAILURE", record.kind,
                      record.digest, record.parent}
      local closedLine = "T|"..table.concat(closed, "|")
      if errtext then closedLine = closedLine.."|!"..errtext end
      io.stderr:write(closedLine.."\\n")
      io.stderr:flush()
      __seq = __seq + 1
    end
  end
end
-- The raw read atom of the OPTIONAL_READ envelope: the value's actual
-- runtime kind — missing → "missing", null → "null", else the actual
-- kind's atom (a wrong-kind present value atomizes as its own kind,
-- exactly the oracle's publish). Numbers render through the declared
-- inner kind (Lua numbers carry no int/number distinction).
local function __rawAtom(kind, v)
  if v == __UNDEFINED then return "undefined" end
  if v == __MISSING then return "missing" end
  if v == nil then return "null" end
  if type(v) == "table" and v[__dealCarrierKeys.jn] then
    return __atom("number", v.d)
  end
  if type(v) == "boolean" then return "bool:"..tostring(v) end
  if type(v) == "number" then
    local inner = kind
    if string.sub(kind, 1, 9) == "nullable:" then inner = string.sub(kind, 10) end
    return __atom("number", v)
  end
  if type(v) == "string" then return "str:"..__esc(v) end
  if type(v) == "table" then
    if v[__dealCarrierKeys.d] then return "err:"..tostring(v.code or v.name)..":"..__esc(v.m or "") end
    return "ref:"..__allocId(v)
  end
  if type(v) == "function" then return "ref:"..__allocId(v) end
  return __atom(kind, v)
end
local function __failExpr(code, msg, o, e, a, g)
  return {[__dealCarrierKeys.d] = true, name = code, code = code, m = msg, o = o, e = e, a = a, g = g,
          gm = g, f = __framesText(), cause = nil}
end
-- The carrier provenance marks of one failure table (the lane's honest
-- field projection): `g = true` states that the expected/actual fields
-- are compiler-generated descriptor content — the closed arm renderer's
-- declared parameters — and `gm = true` states that the message is still
-- that renderer's template output, so a consumer may rewrite generated
-- module descriptors to the corpus vocabulary. Every other carrier (a
-- converted runtime/host raise, a user-thrown error value) omits the
-- marks, and its authored text is projected verbatim. A committed write
-- to the builtin Error's message field clears `gm` alone: the carrier's
-- generated descriptor fields stay generated, while the text the program
-- wrote is authored and never rewritten.
-- The closed failure-arm table (canonical failure-projection authority P1):
-- the registry's arms serialized verbatim. Every failure site renders
-- through the one arm renderer below; a failure site composes no text of
-- its own.
__ARM_TABLE__
""";

    /**
     * The second half of the shared runtime prelude (the closed-arm
     * renderer onward): a separate constant because a single Java string
     * constant may not exceed the class-file's 65535-byte UTF-8 limit;
     * the halves are appended consecutively, so the emitted chunk is
     * byte-identical to the unsplit text.
     */
    private static final String PRELUDE_ARM_RENDERER = """
-- One arm renderer. The arm's own template is the message source; the
-- named-parameter map supplies exactly the arm's declared parameters; the
-- origin operand is the executing op's SourceOrigin. A missing arm, an
-- INNER_ONLY arm rendered at a failure site, a SIBLING_OWNED binding slot
-- (the projection binding, the origin convention, or a parameter source),
-- an absent origin operand, or an expected/actual field that does not match
-- the arm's declared shape is a producer defect — never a fallback text,
-- never a derived or substituted span, and never a composed suffix.
-- One arm template's text instantiated with its named parameter values.
-- The render must supply exactly the arm's declared parameters (its
-- serialized parameter sources): a missing or extra parameter is a
-- producer defect, never a partially composed message.
local function __declaredParameterNames(arm)
  local names = {}
  local count = 0
  for entry in string.gmatch(arm.k or "", "[^,]+") do
    local eq = string.find(entry, "=", 1, true)
    local name = eq ~= nil and string.sub(entry, 1, eq - 1) or entry
    if name ~= "" then
      names[name] = true
      count = count + 1
    end
  end
  return names, count
end
local function __parametersText(arm)
  local parts = {}
  for entry in string.gmatch(arm.k or "", "[^,]+") do
    local eq = string.find(entry, "=", 1, true)
    if eq ~= nil then
      parts[#parts + 1] = string.sub(entry, 1, eq - 1)
    end
  end
  return table.concat(parts, ",")
end
-- Sibling-owned markers are invalid: no declared arm may carry one
-- in any binding slot, and no render publishes a tuple (or an inner text)
-- of a marked arm. The chunk's arm table is the registry's canonical
-- serialization, and this guard is the closed backstop for any hand-built
-- arm injected into the chunk-level table: a SIBLING_OWNED projection
-- binding, a SIBLING_OWNED origin convention, or a SIBLING_OWNED_ACTUAL
-- parameter source fails closed instead of rendering.
local function __checkMarkedBindingSlots(id, arm)
  if arm.a == "SIBLING_OWNED" then
    error("failure arm '"..id.."' has a SIBLING_OWNED projection binding "
      .."(producer defect)", 0)
  end
  if arm.o == "SIBLING_OWNED" then
    error("failure arm '"..id.."' has a SIBLING_OWNED origin convention "
      .."(producer defect)", 0)
  end
  for entry in string.gmatch(arm.k or "", "[^,]+") do
    local eq = string.find(entry, "=", 1, true)
    if eq ~= nil and string.sub(entry, eq + 1) == "SIBLING_OWNED_ACTUAL" then
      error("failure arm '"..id.."' declares the parameter source "
        .."SIBLING_OWNED_ACTUAL for its parameter '"
        ..string.sub(entry, 1, eq - 1).."' (producer defect)", 0)
    end
  end
end
local __checkInnerReason -- assigned below, once the descriptor and class-atom
-- checks are declared: an HOST_INNER_REASON parameter is validated against
-- the closed inner-reason vocabulary its serialized arm templates declare
-- (P2 item 3) at every template render.
local function __renderTemplate(id, values)
  local arm = __arms[id]
  if arm == nil then
    error("unknown failure arm '"..tostring(id).."' (producer defect)", 0)
  end
  __checkMarkedBindingSlots(id, arm)
  local declared, count = __declaredParameterNames(arm)
  local supplied = 0
  if values ~= nil then
    for k in pairs(values) do
      if not declared[k] then
        error("failure arm '"..id.."' declares the parameters ["..__parametersText(arm)
          .."] but the render supplied the extra parameter '"..tostring(k)
          .."' (producer defect)", 0)
      end
      supplied = supplied + 1
    end
  end
  if supplied ~= count then
    error("failure arm '"..id.."' declares the parameters ["..__parametersText(arm)
      .."] but the render supplied "..supplied.." (producer defect)", 0)
  end
  -- The closed host inner-reason vocabulary (P2 item 3): an HOST_INNER_REASON
  -- parameter is the render of one declared inner-reason arm, never free
  -- text; a consumer-composed or foreign reason is a producer defect.
  for entry in string.gmatch(arm.k or "", "[^,]+") do
    local eq = string.find(entry, "=", 1, true)
    if eq ~= nil and string.sub(entry, eq + 1) == "HOST_INNER_REASON" then
      local name = string.sub(entry, 1, eq - 1)
      local value = nil
      if values ~= nil then value = values[name] end
      if value ~= nil then __checkInnerReason(id, name, value) end
    end
  end
  -- One single pass over the arm's own template: each {name} placeholder
  -- is replaced by the value the render supplied and the inserted value is
  -- never rescanned, so a parameter value that contains braces or the
  -- literal spelling of another placeholder (a table key such as {actual})
  -- is published byte-for-byte. The fail-closed checks below inspect the
  -- template only, never the inserted data.
  local template = arm.t
  local parts = {}
  local cursor = 1
  while true do
    local open = string.find(template, "{", cursor, true)
    if open == nil then
      local tail = string.sub(template, cursor)
      if string.find(tail, "}", 1, true) ~= nil then
        error("failure arm '"..id.."' left an unbound placeholder: "..template
          .." (a stray closing brace outside a placeholder; producer defect)", 0)
      end
      parts[#parts + 1] = tail
      break
    end
    local close = string.find(template, "}", open + 1, true)
    if close == nil then
      error("failure arm '"..id.."' left an unbound placeholder: "..template
        .." (producer defect)", 0)
    end
    local name = string.sub(template, open + 1, close - 1)
    if not declared[name] then
      error("failure arm '"..id.."' left an unbound placeholder: "..template
        .." (producer defect)", 0)
    end
    local segment = string.sub(template, cursor, open - 1)
    if string.find(segment, "}", 1, true) ~= nil then
      error("failure arm '"..id.."' left an unbound placeholder: "..template
        .." (a stray closing brace outside a placeholder; producer defect)", 0)
    end
    local value = nil
    if values ~= nil then value = values[name] end
    if value == nil then
      error("failure arm '"..id.."' has no value for its parameter {"..name
        .."} (producer defect)", 0)
    end
    parts[#parts + 1] = segment
    parts[#parts + 1] = tostring(value)
    cursor = close + 1
  end
  return table.concat(parts)
end
-- The closed field shapes of the arm declaration (P2): a caller-supplied
-- expected/actual token outside its arm's declared shape is a producer
-- defect — the renderer never publishes a fabricated field.
local __kindTokens = {["never"] = true, ["null"] = true, ["undefined"] = true, ["unknown"] = true, ["void"] = true, ["boolean"] = true,
  ["number"] = true, ["string"] = true, ["table"] = true,
  ["array"] = true, ["function"] = true, ["class"] = true}
-- The closed typed-boundary kind *texts* (P2 item 3): the {kind} parameter
-- of a KIND_TOKEN arm is one of these (a class projects "class instance"
-- while its token is "class"), so an invented kind text never derives a
-- DEAL-visible token through the authority.
local __kindTexts = {["never"] = true, ["null"] = true, ["undefined"] = true, ["unknown"] = true, ["void"] = true, ["boolean"] = true,
  ["number"] = true, ["string"] = true, ["table"] = true,
  ["array"] = true, ["function"] = true, ["class instance"] = true}
local __typedTokens = {["nil"] = true, ["undefined"] = true, ["null"] = true, ["boolean"] = true,
  ["number"] = true, ["string"] = true,
  ["invalid-unicode"] = true, ["table"] = true, ["array"] = true,
  ["function"] = true, ["async-operation"] = true,
  ["nothing"] = true, ["NaN"] = true, ["infinity"] = true}
local __completionTokens = {["nil"] = true, ["undefined"] = true, ["null"] = true, ["boolean"] = true,
  ["number"] = true, ["string"] = true, ["invalid-unicode"] = true,
  ["table"] = true, ["array"] = true, ["function"] = true,
  ["async-operation"] = true, ["nothing"] = true, ["NaN"] = true,
  ["infinity"] = true}
local __carrierTokens = {["nil"] = true, ["undefined"] = true, ["table"] = true, ["boolean"] = true,
  ["number"] = true, ["string"] = true, ["function"] = true}
-- The closed descriptor recognizers — the canonical grammar the one
-- decoder consumes and the emitters' internal dialect — built once in a
-- private scope so the chunk's own local-variable budget is untouched.
local __isClassAtom, __isDescriptorText = (function()
local __descriptorPrimitives = {"null", "undefined", "unknown", "void", "never", "boolean", "number", "string",
  "record[string]", "record"}
-- One class-atom segment: '@' plus text up to ')' / ']' / ',' (the canonical
-- decoder's own stop set; the dialect function's ';' separator also
-- terminates a class atom in a dialect parameter list) or the end of the
-- text. The segment must contain a '/' and its final segment must be
-- non-empty, and the reserved $builtin namespace forms no class atom
-- (the builtin Error class is the bare Error atom).
local function __classAtomEnd(s, i, dialect)
  if string.sub(s, i, i) ~= "@" then return nil end
  local j = i + 1
  while j <= #s do
    local c = string.sub(s, j, j)
    if c == ")" or c == "]" or c == "," or (dialect and c == ";") then break end
    j = j + 1
  end
  local segment = string.sub(s, i + 1, j - 1)
  local slash = string.find(segment, "/", 1, true)
  if slash == nil then return nil end
  if string.sub(segment, -1) == "/" then return nil end
  if string.sub(segment, 1, slash - 1) == "$builtin" then return nil end
  return j
end
-- The builtin Error atom: the exact token followed by the text's end or one
-- of the descriptor delimiters.
local function __isErrorAtom(s, i, dialect)
  if string.sub(s, i, i + 4) ~= "Error" then return false end
  local after = string.sub(s, i + 5, i + 5)
  if after == "" or after == ")" or after == "]" or after == "," then return true end
  return dialect and after == ";"
end
-- A canonical class atom (@modulePath/ClassName or the builtin Error atom,
-- complete consumption): the canonical decoder's class scan ends at ')' /
-- ']' / ',' or the text's own end, so a standalone operand containing a
-- terminator leaves trailing content the one decoder rejects.
local function __isClassAtom(s)
  if type(s) ~= "string" then return false end
  if s == "Error" then return true end
  return __classAtomEnd(s, 1, false) == #s + 1
end
-- One canonical primitive: the fixed spelling followed by the end of the
-- text or one of the canonical delimiters ')' / ']' / ','.
local function __canonicalPrimitiveEnd(s, i)
  for _, name in ipairs(__descriptorPrimitives) do
    local n = #name
    if string.sub(s, i, i + n - 1) == name then
      local after = string.sub(s, i + n, i + n)
      if after == "" or after == ")" or after == "]" or after == "," then
        return i + n
      end
    end
  end
  return nil
end
local __canonicalDesc
-- The canonical parameter list: empty, or one descriptor per comma-separated
-- position; returns the index of the closing ')' or nil.
local function __canonicalParams(s, i)
  if string.sub(s, i, i) == ")" then return i end
  while true do
    local ending = __canonicalDesc(s, i)
    if ending == nil then return nil end
    local c = string.sub(s, ending, ending)
    if c == "," then
      i = ending + 1
    elseif c == ")" then
      return ending
    else
      return nil
    end
  end
end
-- One canonical descriptor (the one decoder's grammar:
-- null|undefined|unknown|void|boolean|number|string|record|Error|@modulePath/ClassName|
-- [inner]|?inner|!inner|?!inner|null|undefined|(params)->result|async(params)->result); returns the index
-- just past it, or nil. Every nested position is parsed and the whole text
-- must be consumed, so a foreign or malformed parameter/result text is
-- never admitted.
__canonicalDesc = function(s, i)
  if string.sub(s,i,i+8)=="readonly[" then
    local inner=__canonicalDesc(s,i+9)
    if inner==nil or string.sub(s,inner,inner)~= "]" then return nil end
    return inner+1
  end
  local c = string.sub(s, i, i)
  if c == "" then return nil end
  if __isErrorAtom(s, i, false) then return i + 5 end
  if string.sub(s, i, i + 13) == "null|undefined" then return i + 14 end
  if c == "[" then
    local inner = __canonicalDesc(s, i + 1)
    if inner == nil or string.sub(s, inner, inner) ~= "]" then return nil end
    return inner + 1
  end
  if c == "?" or c == "!" then
    local start = i + 1
    local nullAllowed, undefinedAllowed = c == "?", c == "!"
    if nullAllowed and string.sub(s, start, start) == "!" then
      undefinedAllowed = true; start = start + 1
    end
    local inner = __canonicalDesc(s, start)
    if inner == nil then return nil end
    local innerText = string.sub(s, start, inner - 1)
    local prefix = string.sub(innerText, 1, 1)
    if prefix == "?" or prefix == "!" or innerText == "unknown" or innerText == "void" or innerText == "never"
      or innerText == "null|undefined" or innerText == "null" and nullAllowed
      or innerText == "undefined" and undefinedAllowed then return nil end
    return inner
  end
  if c == "@" then return __classAtomEnd(s, i, false) end
  if string.sub(s, i, i + 5) == "async(" then
    local close = __canonicalParams(s, i + 6)
    if close == nil or string.sub(s, close + 1, close + 2) ~= "->" then
      return nil
    end
    return __canonicalDesc(s, close + 3)
  end
  if c == "(" then
    local close = __canonicalParams(s, i + 1)
    if close == nil or string.sub(s, close + 1, close + 2) ~= "->" then
      return nil
    end
    return __canonicalDesc(s, close + 3)
  end
  return __canonicalPrimitiveEnd(s, i)
end
-- One dialect primitive: the fixed spelling followed by the end of the text
-- or one of the dialect delimiters ')' / ',' / ';'.
local function __dialectPrimitiveEnd(s, i)
  for _, name in ipairs(__descriptorPrimitives) do
    local n = #name
    if string.sub(s, i, i + n - 1) == name then
      local after = string.sub(s, i + n, i + n)
      if after == "" or after == ")" or after == "," or after == ";" then
        return i + n
      end
    end
  end
  return nil
end
local __dialectDesc
-- The dialect function's parameter list: the empty list (function(;result),
-- the zero-parameter spelling the emitters produce) or one descriptor per
-- comma-separated position; returns the index of the ';' separator or nil.
local function __dialectParams(s, i)
  if string.sub(s, i, i) == ";" then return i end
  while true do
    local ending = __dialectDesc(s, i)
    if ending == nil then return nil end
    local c = string.sub(s, ending, ending)
    if c == "," then
      i = ending + 1
    elseif c == ";" then
      return ending
    else
      return nil
    end
  end
end
-- One internal-dialect descriptor (array(inner)|nullable(inner)|
-- function(params;result) over the primitives and the class atoms); returns
-- the index just past it, or nil. Every nested position is parsed, so a
-- malformed parameter or result text is never skipped.
__dialectDesc = function(s, i)
  local c = string.sub(s, i, i)
  if c == "" then return nil end
  if __isErrorAtom(s, i, true) then return i + 5 end
  if c == "@" then return __classAtomEnd(s, i, true) end
  if string.sub(s, i, i + 5) == "array(" then
    local inner = __dialectDesc(s, i + 6)
    if inner == nil or string.sub(s, inner, inner) ~= ")" then return nil end
    return inner + 1
  end
  for _, wrapper in ipairs({"nullable(", "undefinedable(", "nullableundefinedable("}) do
    if string.sub(s, i, i + #wrapper - 1) == wrapper then
      local inner = __dialectDesc(s, i + #wrapper)
      if inner == nil or string.sub(s, inner, inner) ~= ")" then return nil end
      local innerText = string.sub(s, i + #wrapper, inner - 1)
      local nullAllowed = wrapper ~= "undefinedable("
      local undefinedAllowed = wrapper ~= "nullable("
      if innerText == "unknown" or innerText == "void" or innerText == "never"
        or innerText == "null" and nullAllowed or innerText == "undefined" and undefinedAllowed
        or string.sub(innerText, 1, 8) == "nullable"
        or string.sub(innerText, 1, 13) == "undefinedable" then return nil end
      return inner + 1
    end
  end
  if string.sub(s, i, i + 8) == "function(" then
    local parameters = __dialectParams(s, i + 9)
    if parameters == nil then return nil end
    local result = __dialectDesc(s, parameters + 1)
    if result == nil or string.sub(s, result, result) ~= ")" then return nil end
    return result + 1
  end
  return __dialectPrimitiveEnd(s, i)
end
-- A descriptor text: the canonical grammar the one decoder consumes, or the
-- emitters' internal dialect; both spellings nest and the whole text must be
-- consumed, so a foreign or truncated text is never admitted.
local function __isDescriptorText(s)
  if type(s) ~= "string" or s == "" then return false end
  return __canonicalDesc(s, 1) == #s + 1 or __dialectDesc(s, 1) == #s + 1
end
return __isClassAtom, __isDescriptorText
end)()
-- The closed host inner-reason vocabulary (P2 item 3, P4): the texts the
-- declared inner-reason arms produce — the typed-boundary kind text, the
-- two host string-carrier texts,
-- the function signature, the class identity, and the array-element
-- mismatch. Every accepted spelling is read from the serialized __arms
-- entry of the arm that owns it — its template and the literal segments
-- around its placeholders — so the declaration stays the single text
-- authority and this validator holds no copied fragment of it. Only the
-- closed operand sets (the kind texts, the descriptor spellings, the
-- canonical class atoms, and the one-based indexes) stay here. A
-- consumer-composed or foreign text is a producer defect, never a
-- published inner reason; the arm's literal index data is not inspected
-- here.
__checkInnerReason = (function()
  -- The declared template's literal segment before its first placeholder.
  local function templatePrefix(template)
    local open = string.find(template, "{", 1, true)
    return open == nil and template or string.sub(template, 1, open - 1)
  end
  -- The declared template's literal segment between its two placeholders.
  local function templateInfix(template)
    local firstClose = string.find(template, "}", 1, true)
    local secondOpen = firstClose ~= nil
      and string.find(template, "{", firstClose + 1, true) or nil
    if firstClose == nil or secondOpen == nil then
      error("failure arm template carries no two-placeholder shape: '"
        ..template.."' (producer defect)", 0)
    end
    return string.sub(template, firstClose + 1, secondOpen - 1)
  end
  -- The declared template's literal segment after its last placeholder.
  local function templateSuffix(template)
    local lastClose = nil
    local cursor = 1
    while true do
      local close = string.find(template, "}", cursor, true)
      if close == nil then break end
      lastClose = close
      cursor = close + 1
    end
    if lastClose == nil then
      error("failure arm template carries no placeholder: '"..template
        .."' (producer defect)", 0)
    end
    return string.sub(template, lastClose + 1)
  end
  -- The declared kind arm's own template instantiated with one closed
  -- kind text (its declared {kind} parameter).
  local function kindReasonText(template, kindText)
    local parts = {}
    local cursor = 1
    while true do
      local open = string.find(template, "{kind}", cursor, true)
      if open == nil then
        parts[#parts + 1] = string.sub(template, cursor)
        break
      end
      parts[#parts + 1] = string.sub(template, cursor, open - 1)
      parts[#parts + 1] = kindText
      cursor = open + 6
    end
    return table.concat(parts)
  end
  -- The fixed-template host string-carrier arms.
  local fixedTemplateArms = {"HOST_STRING_INVALID_UTF8",
    "HOST_STRING_SURROGATE"}
  local function isClosedInnerReason(s)
    if type(s) ~= "string" then return false end
    local kindTemplate = __arms.TYPED_BOUNDARY_KIND.t
    for kindText in pairs(__kindTexts) do
      if s == kindReasonText(kindTemplate, kindText) then return true end
    end
    for _, id in ipairs(fixedTemplateArms) do
      if s == __arms[id].t then return true end
    end
    -- The declared signature arm's template split by its own literal
    -- segments: both operands are closed descriptor spellings.
    local signature = __arms.FUNCTION_SIGNATURE_MISMATCH.t
    local signaturePrefix = templatePrefix(signature)
    if string.sub(s, 1, #signaturePrefix) == signaturePrefix then
      local signatureInfix = templateInfix(signature)
      local split = string.find(s, signatureInfix, #signaturePrefix + 1, true)
      if split == nil then return false end
      local expected = string.sub(s, #signaturePrefix + 1, split - 1)
      local actual = string.sub(s, split + #signatureInfix)
      return (expected == "" or __isDescriptorText(expected))
        and (actual == "" or __isDescriptorText(actual))
    end
    -- The declared identity arm's template split by its own literal
    -- segments: both operands are canonical class atoms.
    local identity = __arms.CLASS_IDENTITY.t
    local identityPrefix = templatePrefix(identity)
    if string.sub(s, 1, #identityPrefix) == identityPrefix then
      local identityInfix = templateInfix(identity)
      local split = string.find(s, identityInfix, #identityPrefix + 1, true)
      if split == nil then return false end
      return __isClassAtom(string.sub(s, #identityPrefix + 1, split - 1))
        and __isClassAtom(string.sub(s, split + #identityInfix))
    end
    -- The declared array-element arm's template: the operand between its
    -- literal segments is a one-based index.
    local element = __arms.ARRAY_ELEMENT_KIND.t
    local elementPrefix = templatePrefix(element)
    local elementSuffix = templateSuffix(element)
    local ends = #elementSuffix == 0
      or string.sub(s, #s - #elementSuffix + 1) == elementSuffix
    if string.sub(s, 1, #elementPrefix) == elementPrefix and ends
        and #s > #elementPrefix + #elementSuffix then
      local index = string.sub(s, #elementPrefix + 1, #s - #elementSuffix)
      return string.find(index, "^[1-9]%d*$") ~= nil
    end
    return false
  end
  return function(id, name, value)
    if isClosedInnerReason(value) then return end
    error("failure arm '"..id.."' declares its parameter {"..name.."} as a host "
      .."inner-reason render but the render supplied '"..tostring(value).."', which "
      .."is outside the closed inner-reason vocabulary (producer defect)", 0)
  end
end)()
-- The canonical floating-point text of the failing value (the sqrt arm's
-- actual): Java's hex-float spelling or the special values.
local function __isNumberText(s)
  if type(s) ~= "string" then return false end
  if s == "NaN" or s == "Infinity" or s == "-Infinity" then return true end
  if string.find(s, "^%-?0x[%x%.]+p[%+%-]?%d+$") ~= nil then return true end
  return tonumber(s) ~= nil
end
local function __fieldDefect(id, field, declared, value)
  error("failure arm '"..id.."' declares its "..field.." as "..declared
    .."; the render supplied '"..tostring(value).."' (producer defect)", 0)
end
-- The value of the arm's parameter whose declared source is `source`, or nil.
local function __parameterWithSource(arm, values, source)
  if values == nil then return nil end
  for entry in string.gmatch(arm.k or "", "[^,]+") do
    local eq = string.find(entry, "=", 1, true)
    if eq ~= nil and string.sub(entry, eq + 1) == source then
      return values[string.sub(entry, 1, eq - 1)]
    end
  end
  return nil
end
-- The expected field's declared shape.
local function __checkExpectedField(id, arm, values, expected)
  if arm.e == "NONE" then
    if expected ~= nil then
      error("failure arm '"..id.."' does not declare an expected field "
        .."(producer defect)", 0)
    end
    return
  end
  if expected == nil then
    error("failure arm '"..id.."' declares an expected field but the render "
      .."supplied none (producer defect)", 0)
  end
  if arm.e == "PINNED_TEXT" then
    if expected ~= arm.p then
      __fieldDefect(id, "expected", "the pinned text '"..tostring(arm.p).."'", expected)
    end
  elseif arm.e == "KIND_TOKEN" then
    local kindText = __parameterWithSource(arm, values, "KIND_TEXT")
    if kindText ~= nil then
      if not __kindTexts[kindText] then
        __fieldDefect(id, "kind", "a closed typed-boundary kind text", kindText)
      end
      local token = kindText == "class instance" and "class" or kindText
      if expected ~= token then
        __fieldDefect(id, "expected",
          "the kind token of its kind text '"..tostring(kindText).."'", expected)
      end
    elseif not __kindTokens[expected] then
      __fieldDefect(id, "expected", "a closed typed-boundary kind token", expected)
    end
  elseif arm.e == "CLASS_ATOM" then
    if not __isClassAtom(expected) then
      __fieldDefect(id, "expected", "a canonical class atom", expected)
    end
  elseif arm.e == "ASYNC_OPERATION_TOKEN" then
    if expected ~= "async operation" then
      __fieldDefect(id, "expected", "the async-operation token", expected)
    end
  elseif arm.e == "SIGNATURE" then
    if expected ~= "" and not __isDescriptorText(expected) then
      __fieldDefect(id, "expected", "a canonical descriptor text", expected)
    end
  elseif not __isDescriptorText(expected) then
    __fieldDefect(id, "expected", "a canonical descriptor text", expected)
  end
end
-- The actual field's declared projection shape.
local function __checkActualField(id, arm, actual)
  if arm.a == "NONE" then
    if actual ~= nil then
      error("failure arm '"..id.."' does not declare an actual field "
        .."(producer defect)", 0)
    end
    return
  end
  if actual == nil then
    error("failure arm '"..id.."' declares an actual field but the render "
      .."supplied none (producer defect)", 0)
  end
  if arm.a == "TYPED_BOUNDARY" or arm.a == "COMPLETION" then
    -- The closed vocabulary and the carried canonical class atom only: the
    -- superseded composed class:<ClassId> spelling is never a typed-boundary
    -- token, so a caller composing it fails closed.
    local closed = arm.a == "COMPLETION" and __completionTokens or __typedTokens
    if not closed[actual] and not __isClassAtom(actual) then
      __fieldDefect(id, "actual", "a closed typed-boundary token", actual)
    end
  elseif arm.a == "CARRIER_KIND" then
    if not __carrierTokens[actual] then
      __fieldDefect(id, "actual", "a closed carrier-kind token", actual)
    end
  elseif arm.a == "JS_DIAGNOSTIC_KIND" then
    -- The closed JS diagnostic-kind vocabulary (the raw host-shape guard's
    -- actual): the absent marker, the JS null, and the typeof names a
    -- non-object result reaches. No object-shaped token is a member (every
    -- non-null object passes the guard), so the Lua-shaped "table" fails
    -- closed. Spelled out in the branch, not as another chunk-level table:
    -- the largest production chunks exhaust the main function's local limit.
    local closed = actual == "nil" or actual == "null" or actual == "boolean"
      or actual == "number" or actual == "string" or actual == "function"
      or actual == "symbol" or actual == "bigint"
    if not closed then
      __fieldDefect(id, "actual", "a closed JS diagnostic-kind token", actual)
    end
  elseif arm.a == "NOTHING_TOKEN" then
    if actual ~= "nothing" then
      __fieldDefect(id, "actual", "the nothing token", actual)
    end
  elseif arm.a == "CARRIED_CLASS_ATOM" then
    if not __isClassAtom(actual) then
      __fieldDefect(id, "actual", "a canonical class atom", actual)
    end
  elseif arm.a == "CARRIED_SIGNATURE" then
    if actual ~= "" and not __isDescriptorText(actual) then
      __fieldDefect(id, "actual", "a canonical descriptor text", actual)
    end
  elseif arm.a == "CANONICAL_VALUE_TEXT" then
    if not __isNumberText(actual) then
      __fieldDefect(id, "actual", "the canonical floating-point text", actual)
    end
  end
end
-- Declared parameter-source bindings: a parameter whose source carries a tuple field's own
-- value -- the expected-field sources and the actual-field sources --
-- must equal that field's value. A closed-but-contradictory pair (two
-- different tokens, one in the message parameter and one in the field)
-- is a fail-closed producer defect, never a message that disagrees with
-- its own tuple; every other parameter source (the kind text, the host
-- inner reason, the literal index data) stays independent.
local __expectedSourceParameters = {CELL_DESCRIPTOR = true,
  ELEMENT_DESCRIPTOR = true, DECLARED_SIGNATURE = true, CLASS_ATOM = true}
local __actualSourceParameters = {CARRIED_SIGNATURE = true,
  CARRIED_CLASS_ATOM = true, TYPED_BOUNDARY_ACTUAL = true,
  CARRIER_KIND_ACTUAL = true}
local function __checkFieldBinding(id, arm, values, expected, actual)
  for entry in string.gmatch(arm.k or "", "[^,]+") do
    local eq = string.find(entry, "=", 1, true)
    if eq ~= nil then
      local name = string.sub(entry, 1, eq - 1)
      local source = string.sub(entry, eq + 1)
      local field = nil
      local fieldName = nil
      if __expectedSourceParameters[source] then
        field, fieldName = expected, "expected"
      elseif __actualSourceParameters[source] then
        field, fieldName = actual, "actual"
      end
      if fieldName ~= nil then
        local value = nil
        if values ~= nil then value = values[name] end
        if value ~= field then
          error("failure arm '"..id.."' declares its parameter {"..name.."} with "
            .."the "..fieldName.." field's own source ("..source.."), so the "
            .."message parameter and the "..fieldName.." field render the "
            .."identical value; the render supplied '"..tostring(value).."' and '"
            ..tostring(field).."' (a contradictory tuple is a producer "
            .."defect)", 0)
        end
      end
    end
  end
end
local function __arm(id, values, origin, expected, actual)
  local arm = __arms[id]
  if arm == nil then
    error("unknown failure arm '"..tostring(id).."' (producer defect)", 0)
  end
  if arm.s ~= "TOP_LEVEL" then
    error("failure arm '"..id.."' is INNER_ONLY: it renders only into another "
      .."arm's inner reason (producer defect)", 0)
  end
  __checkMarkedBindingSlots(id, arm)
  if origin == nil then
    -- The origin is the render's one operand (the executing op's
    -- SourceOrigin): an absent operand would publish a DEAL-visible
    -- failure tuple without its span, so it is a fail-closed producer
    -- defect and never a derived or substituted origin.
    error("failure arm '"..id.."' is rendered with no origin operand: the "
      .."render must carry the executing op's SourceOrigin (a producer "
      .."defect, never a derived or substituted span)", 0)
  end
  __checkExpectedField(id, arm, values, expected)
  __checkActualField(id, arm, actual)
  __checkFieldBinding(id, arm, values, expected, actual)
  local failure = __failExpr(arm.c, __renderTemplate(id, values), origin, expected, actual, true)
  if id == "JSON_PARSE_ERROR" then
    failure.jsonByteOffset = values.oneBasedByteOffset
    failure.jsonReason = values.reason
  end
  return failure
end
-- An inner-only arm's message text (the host arms' inner reasons).
local function __innerArm(id, values)
  local arm = __arms[id]
  if arm == nil or arm.s ~= "INNER_ONLY" then
    error("failure arm '"..tostring(id).."' is not an inner reason "
      .."(producer defect)", 0)
  end
  return __renderTemplate(id, values)
end
-- Validate UTF-8/WTF-8 transport structure, including legal lone UTF-16
-- units. Only malformed byte sequences project "invalid-unicode". Declared
-- before its projection consumers rather than in the later JSON prelude,
-- whose locals are not lexically visible here.
local function __jsonValidUtf8(s)
  local i = 1
  local n = #s
  while i <= n do
    local b = string.byte(s, i)
    local len
    if b < 0x80 then len = 1
    elseif b >= 0xC2 and b <= 0xDF then len = 2
    elseif b >= 0xE0 and b <= 0xEF then len = 3
    elseif b >= 0xF0 and b <= 0xF4 then len = 4
    else return false, i end
    if i + len - 1 > n then return false, i end
    local cp
    if len == 1 then cp = b
    elseif len == 2 then cp = b - 0xC0
    elseif len == 3 then cp = b - 0xE0
    else cp = b - 0xF0 end
    for k = 1, len - 1 do
      local c = string.byte(s, i + k)
      if c < 0x80 or c > 0xBF then return false, i end
      cp = cp * 0x40 + (c - 0x80)
    end
    if len == 2 and cp < 0x80 then return false, i end
    if len == 3 and cp < 0x800 then return false, i end
    if len == 4 and cp < 0x10000 then return false, i end
    if cp > 0x10FFFF then return false, i end
    i = i + len
  end
  return true
end
""";

    /**
     * The tail of the closed-arm renderer half (the typed-boundary
     * projection and the boundary check onward): a separate constant
     * because a single Java string constant may not exceed the
     * class-file's 65535-byte UTF-8 limit; the parts are appended
     * consecutively, so the emitted chunk is byte-identical to the
     * unsplit text.
     */
    private static final String PRELUDE_ARM_RENDERER_TAIL = """
-- The typed-boundary projection (P2 item 1): the closed token of the
-- failing value — the absent marker is nil, the language-null sentinel
-- null, and a class instance its carried canonical class atom (never a
-- target class name, never the class: IR/trace spelling).
local function __typedBoundaryKind(staticKind, v)
  if v == __UNDEFINED or v == __MISSING then return "undefined" end
  -- The deployed runtime's absent-marker sentinel, by identity (its own
  -- value, never the nil a host-free chunk leaves the binding at).
  if __rtMissing ~= nil and v == __rtMissing then return "undefined" end
  if v == nil or v == __NULL or v == __rtNull then return "null" end
  if type(v) == "table" and v[__dealCarrierKeys.jn] then return v.k end
  local t = type(v)
  if t == "boolean" then return "boolean" end
  if t == "number" then
    return "number"
  end
  if t == "string" then
    -- Malformed byte transport projects invalid-unicode; lone units are
    -- legal strings, not a scalar-validity defect.
    if not __jsonValidUtf8(v) then return "invalid-unicode" end
    return "string"
  end
  if t == "table" then
    -- The landed runtime/host ABI carriers (the runtime's own produced
    -- shapes, W1/W6): the async handle deal/runtime.lua's async_create
    -- builds projects the closed async token, and the runtime class
    -- representation class_ builds projects its carried canonical class
    -- atom — never the table spelling. The chunk's own class carrier
    -- (__c/__id) is classified by the next branch; a class carrier
    -- without its atom fails closed exactly like the oracle's projection.
    if v[__dealCarrierKeys.kind] == "async" then return "async-operation" end
    if v[__dealCarrierKeys.kind] == "class" then
      if v[__dealCarrierKeys.classname] == nil then
        error("a class instance without its carried canonical class atom has "
          .. "no typed-boundary token (producer defect)", 0)
      end
      return v[__dealCarrierKeys.classname]
    end
    if v[__dealCarrierKeys.a] then return "array" end
    if v[__dealCarrierKeys.c] then return v[__dealCarrierKeys.id] end
    -- The DEAL error carrier (the builtin Error class instance, the
    -- __d-tagged shape every failure and raise site publishes) projects
    -- its carried canonical class atom Error — never the class:<ClassId>
    -- IR/trace spelling, the superseded v1.2 @/Error form, or the
    -- superseded @$builtin/Error form (the oracle's and the JVM's class
    -- instances project the same carried canonical atom).
    if v[__dealCarrierKeys.d] then return "Error" end
    if v[__dealCarrierKeys.t] then return "table" end
    -- Every function-shaped carrier projects the closed function token:
    -- the __fn protocol carriers (closures, adapters, intrinsic and
    -- stdlib callables), the __f mark, and the host ABI/export wrapper's
    -- own __kind mark (the mark __bcheck and __stdJsonKind already
    -- recognize). The wrapper is a required carrier classification here,
    -- never the table spelling.
    if v[__dealCarrierKeys.fn] ~= nil or v[__dealCarrierKeys.f] or v[__dealCarrierKeys.kind] == "function" then
      return "function"
    end
    -- A value without a closed carrier mark projects its own kind: the
    -- declared static kind never replaces the value's own classification
    -- (a non-Error value at an Error-class boundary is a table on the
    -- oracle and the JVM alike, and a mark-less table stays the table
    -- carrier at an array-named cell — the expected array kind never
    -- replaces the actual table token).
    return "table"
  end
  if t == "function" then return "function" end
  return staticKind
end
-- The array-element arm's reference-kind projection (the decoded-array
-- mark): an element carrying the JSON decoding provenance mark renders its
-- reference value-model kind (table), every other element keeps the
-- landed refined typed-boundary token (array for a real array carrier).
-- The mark is read here and nowhere else in the emitted prelude.
local function __elemRefKind(staticKind, v)
  if type(v) == "table" and v[__dealCarrierKeys.a] and v[__dealCarrierKeys.da] then return "table" end
  return __typedBoundaryKind(staticKind, v)
end
-- The completion variant (P2 item 4): every numeric carrier is the single
-- number kind.
local function __completionBoundaryKind(staticKind, v)
  if type(v) == "number" or (type(v) == "table" and v[__dealCarrierKeys.jn]) then
    return "number"
  end
  return __typedBoundaryKind(staticKind, v)
end
-- The carrier-kind projection (P2 item 2): the Lua type() shape of the
-- unchanged runtimes — the absent marker is nil, the language-null
-- sentinel is table, every other table-carried value is table, and a raw
-- host-facing function stays function.
__factories.__typeOf = function(v)
  if v == __UNDEFINED or v == __MISSING then return "undefined" end
  if v == nil or v == __NULL or v == __rtNull then return "object" end
  local t = type(v)
  if t == "table" then
    if v[__dealCarrierKeys.jn] then return "number" end
    if v[__dealCarrierKeys.fn] ~= nil or v[__dealCarrierKeys.kind] == "function" then return "function" end
    return "object"
  end
  return t
end
__factories.__isInstance = function(v, descriptor)
  if type(v) ~= "table" then return false end
  if descriptor == "Error" and v[__dealCarrierKeys.d] then return true end
  return (v[__dealCarrierKeys.c] and v[__dealCarrierKeys.id] == descriptor)
    or (v[__dealCarrierKeys.kind] == "class" and v[__dealCarrierKeys.classname] == descriptor) or false
end
local function __carrierKind(v)
  if v == __UNDEFINED then return "undefined" end
  if v == __MISSING then return "nil" end
  if v == nil then return "nil" end
  if v == __NULL then return "table" end
  local t = type(v)
  if t == "table" then
    if rawget(v, __dealCarrierKeys.jn) then return "number" end
    return "table"
  end
  return t
end
-- The builtin stringify unsupported-carrier arm uses the carrier-kind
-- projection plus the DEAL function value ("function").
-- The shared token table's Lua implementation; the failure site holds
-- no token of its own.
local function __stdJsonKind(v)
  if v == __MISSING or v == nil then return "nil" end
  if v == __NULL then return "table" end
  local t = type(v)
  if t == "table" then
    if v[__dealCarrierKeys.jn] then return "number" end
    if v[__dealCarrierKeys.c] or v[__dealCarrierKeys.d] then return "table" end
    if v[__dealCarrierKeys.fn] ~= nil or v[__dealCarrierKeys.f] or v[__dealCarrierKeys.csig] ~= nil or v[__dealCarrierKeys.kind] == "function" then
      return "function"
    end
    return "table"
  end
  return t
end
-- The function row's carried-signature check (E8010): the row's own
-- text is the canonical spec text (the declared descriptor beside the
-- carrier's carried metadata), so the pinned corpus projection
-- "function signature mismatch: expected {D}, got {A}" carries the two
-- canonical signature texts on every consumer; a carrier or boundary
-- that carries no canonical text keeps the internal descriptor text
-- (the DEAL carrier's own spelling) unchanged.
local function __fnRow(desc, csig, v, carriedCsig, carriedSig)
  local wanted = csig or desc
  local carried = carriedCsig or carriedSig or ""
  local matches
  if csig ~= nil and carriedCsig ~= nil then
    matches = (carriedCsig == csig)
  else
    matches = (carriedSig == desc)
  end
  if matches then return v end
  return error(__arm("FUNCTION_SIGNATURE_MISMATCH",
    {expected = wanted, actual = carried}, "-", wanted, carried), 0)
end
-- The closed canonical spelling of one prelude-internal descriptor text
-- (the semantic oracle's canonicalSpecText over the same descriptor): a
-- boundary check emitted without the canonical trailer still projects the
-- canonical element text in its E8003 row — the function positions
-- included, so the internal function(params;return) dialect converts to
-- the canonical (params)->return form recursively.
local function __canonDesc(desc)
  if string.sub(desc, 1, 14) == "readonlyarray(" then
    return "readonly["..__canonDesc(string.sub(desc, 15, -2)).."]"
  end
  if string.sub(desc, 1, 6) == "array(" then
    return "["..__canonDesc(string.sub(desc, 7, -2)).."]"
  end
  for _, entry in ipairs({{"nullable(", "?"}, {"undefinedable(", "!"},
      {"nullableundefinedable(", "?!"}}) do
    if string.sub(desc, 1, #entry[1]) == entry[1] then
      local inner = __canonDesc(string.sub(desc, #entry[1] + 1, -2))
      if entry[2] == "?" and inner == "undefined" or entry[2] == "!" and inner == "null" then
        return "null|undefined"
      end
      return entry[2]..inner
    end
  end
  if string.sub(desc, 1, 9) == "function(" then
    local inner = string.sub(desc, 10, -2)
    local depth = 0
    local semi = nil
    for i = 1, #inner do
      local c = string.sub(inner, i, i)
      if c == "(" then depth = depth + 1
      elseif c == ")" then depth = depth - 1
      elseif c == ";" and depth == 0 then semi = i break end
    end
    if semi == nil then return desc end
    local params = string.sub(inner, 1, semi - 1)
    local out = {}
    local pdepth = 0
    local start = 1
    for i = 1, #params + 1 do
      local c = (i <= #params) and string.sub(params, i, i) or ","
      if c == "(" then pdepth = pdepth + 1
      elseif c == ")" then pdepth = pdepth - 1 end
      if c == "," and pdepth == 0 then
        out[#out + 1] = __canonDesc(string.sub(params, start, i - 1))
        start = i + 1
      end
    end
    return "("..table.concat(out, ",")..")->"
      ..__canonDesc(string.sub(inner, semi + 1))
  end
  return desc
end
function __factories.__validFunction(v)
  if type(v) ~= "table" then return false end
  local payload = rawget(v, __dealCarrierKeys.fn) or rawget(v, "f")
  local signature = rawget(v, "sig") or rawget(v, __dealCarrierKeys.csig) or rawget(v, __dealCarrierKeys.sig)
  return type(payload) == "function" and __isDescriptorText(signature)
    and (string.sub(signature, 1, 1) == "(" or string.sub(signature, 1, 6) == "async("
      or string.sub(signature, 1, 9) == "function(")
end
local __bcheck, __validationChild, __validationEvidence
local function __bcheckLeaf(desc, staticKind, v, csig, completion, path, recordPlan)
  recordPlan = recordPlan or {}
  if v == __MISSING or (__rtMissing ~= nil and v == __rtMissing) then v = __UNDEFINED end
  local actual = completion and __completionBoundaryKind(staticKind, v)
    or __typedBoundaryKind(staticKind, v)
  -- The typed-boundary kind arm (the completion cell's own kind arm): the
  -- arm's template is the message, the closed projections are the fields,
  -- and no site composes a suffix. The completion kind arm renders the
  -- descriptor's closed kind text in its message and the kind token as its
  -- expected field (the unchanged runtime matcher's own form
  -- "expected array"/"array" and "expected class instance"/"class").
  local function failKind(kindText, expected)
    if completion then
      return error(__arm("ASYNC_COMPLETION_KIND", {expected = kindText}, "-",
        expected, actual), 0)
    end
    return error(__arm("TYPED_BOUNDARY_KIND", {kind = kindText}, "-", expected,
      actual), 0)
  end
  -- The class arms: a carried atom projects the identity arm, every other
  -- value the closed kind arm.
  local function failClass(descText, carried)
    if carried ~= nil then
      return error(__arm("CLASS_IDENTITY",
        {expected = descText, actual = carried}, "-", descText, carried), 0)
    end
    return failKind("class instance", "class")
  end
  local function fail(expected)
    return failKind(expected, expected)
  end
  if desc == "never" then return fail("never") end
  if desc == "undefined" or desc == "void" then
    if v == __UNDEFINED then return v end
    return fail("undefined")
  elseif desc == "unknown" then
    if type(v) == "function" or type(v) == "thread" or type(v) == "userdata" or type(v) == "cdata" then return fail("unknown") end
    if type(v) == "string" then return __bcheck("string", "string", v, csig, completion, path) end
    if __typedBoundaryKind(staticKind, v) == "async-operation" then return fail("unknown") end
    if v == nil then return v end
    local pending, seen = {{value=v, path=path}}, {}
    while #pending > 0 do
      local frame = table.remove(pending)
      local member = frame.value
      local ok, failure = pcall(function()
      local t = type(member)
      if frame.string then __bcheck("string","ref",member,nil,completion,frame.path) end
      if member == __NULL or member == __UNDEFINED or member == __MISSING then
      elseif t == "string" then
        local valid, position = __jsonValidUtf8(member)
        if not valid then
          local failure = __arm("TYPED_BOUNDARY_INVALID_UNICODE", nil, "-", "string", "invalid-unicode")
          failure.unicodeByteOffset=tostring(position); failure.unicodeConstraint="well-formed-byte-transport"
          return error(failure, 0)
        end
      elseif t == "number" or t == "boolean" then
      elseif t ~= "table" then return fail("unknown")
      elseif not seen[member] then
        seen[member] = true
        if __typedBoundaryKind("ref",member)=="table" and rawget(member,__dealCarrierKeys.recordDescriptor)==nil
            and recordPlan[member]==nil then recordPlan[member]="unknown" end
        local stored=rawget(member,__dealCarrierKeys.recordDescriptor) or recordPlan[member]
        if getmetatable(member) ~= nil and rawget(member, __dealCarrierKeys.c) == nil
            and rawget(member, __dealCarrierKeys.d) == nil
            and rawget(member, __dealCarrierKeys.kind) == nil then return fail("unknown") end
        if rawget(member, __dealCarrierKeys.kind) == "async" then return fail("unknown") end
        if rawget(member, __dealCarrierKeys.d) then
          __bcheck("Error", "ref", member, nil, completion, frame.path)
        end
        if rawget(member, __dealCarrierKeys.fn) ~= nil or rawget(member, __dealCarrierKeys.kind) == "function" then
          if not __factories.__validFunction(member) then return fail("unknown") end
        end
        if not rawget(member, __dealCarrierKeys.fn)
            and rawget(member, __dealCarrierKeys.kind) ~= "function"
            and not rawget(member, __dealCarrierKeys.jn) then
          if stored=="string" then
            local keys,included={},{}
            for _,key in ipairs(rawget(member,__dealCarrierKeys.order) or {}) do
              if rawget(member,key)~=nil or rawget(member,__dealCarrierKeys.keys) and rawget(member,__dealCarrierKeys.keys)[key] then
                keys[#keys+1]=key;included[key]=true
              end
            end
            for key in next,member do
              if type(key)=="string" then
                if not included[key] then keys[#keys+1]=key end
              else
                local private=false
                for _,carrierKey in pairs(__dealCarrierKeys) do if key==carrierKey then private=true;break end end
                if not private then return fail("table") end
              end
            end
            for i=#keys,1,-1 do
              local key=keys[i];local child=__validationChild(frame.path,key)
              pending[#pending+1]={value=rawget(member,key),path=child,string=true}
              pending[#pending+1]={value=key,path=child,string=true}
            end
          else
          for k, val in next, member do
            if type(k) == "string" then
              if not __jsonValidUtf8(k) then return fail("unknown") end
              pending[#pending + 1] = {value=val, path=__validationChild(frame.path,k),string=stored=="string"}
            elseif type(k) == "number" then
              if not rawget(member, __dealCarrierKeys.a) and not rawget(member, __dealCarrierKeys.ja) then return fail("table") end
              pending[#pending + 1] = {value=val, path=__validationChild(frame.path,tostring(k-1))}
            elseif k == __dealCarrierKeys.f then
              pending[#pending + 1] = {value=val, path=frame.path}
            elseif type(k) ~= "table" then return fail("table")
            else
              local private = false
              for _, carrierKey in pairs(__dealCarrierKeys) do
                if k == carrierKey then private = true; break end
              end
              if not private then return fail("table") end
            end
          end
          end
        end
      end
      end)
      if not ok then
        __validationEvidence(failure, frame.path, false)
        error(failure, 0)
      end
    end
    return v
  elseif desc == "null" then
    -- The language-null admission (P2): the chunk's own nil
    -- representation, its null sentinel, and the deployed runtime's
    -- host-crossed null sentinel (a host completion, a runtime-produced
    -- carrier) are one language null; the absent marker keeps the kind
    -- arm. The admitted value lands in the chunk's own nil
    -- representation, which is what the null literal emits and what
    -- every null comparison reads.
    if v == nil or v == __NULL or v == __rtNull then return nil end
    return fail("null")
  elseif desc == "boolean" then
    if type(v) == "boolean" then return v end
    return fail("boolean")
  elseif desc == "number" then
    if type(v) == "number" then return v end
    if type(v) == "table" and v[__dealCarrierKeys.jn] then return v end
    return fail("number")
  elseif desc == "string" then
    if type(v) == "string" then
      -- Admit legal UTF-8/WTF-8 transport, including lone units. Malformed
      -- bytes select TYPED_BOUNDARY_INVALID_UNICODE; a completion retains
      -- its own pinned kind arm. Classification agrees with the value view,
      -- without imposing scalar validity on UTF-16 language strings.
      local valid, position = __jsonValidUtf8(v)
      if valid then return v end
      local failure = completion and __arm("ASYNC_COMPLETION_KIND", {expected="string"}, "-", "string", "invalid-unicode")
        or __arm("TYPED_BOUNDARY_INVALID_UNICODE", nil, "-", "string", "invalid-unicode")
      failure.unicodeByteOffset=tostring(position); failure.unicodeConstraint="well-formed-byte-transport"
      return error(failure, 0)
    end
    return fail("string")
  elseif desc == "record" or desc == "record[string]" then
    local descriptor = desc == "record[string]" and "string" or "unknown"
    local stored = type(v)=="table" and (rawget(v,__dealCarrierKeys.recordDescriptor) or recordPlan[v])
    if stored ~= nil and stored ~= false and stored ~= descriptor then return fail("table") end
    -- A shared table carrier (__t) and a module export surface (the K15
    -- namespace value an import alias cell holds: a compiled module's
    -- publication table, a stdlib module's cataloged-callable table, or
    -- the runtime-loaded host module table) both admit. The surface
    -- carries no carrier mark of its own (its namespace state is
    -- identity-keyed), so admission follows the actual-kind projection
    -- (the marked carriers of other kinds keep their own arms and never
    -- pass a table boundary; the two internal sentinels never do).
    if type(v) == "table" and v ~= __MISSING and v ~= __NULL
        and __typedBoundaryKind(staticKind, v) == "table" then
      if rawget(v,__dealCarrierKeys.recordDescriptor)==nil then recordPlan[v]=descriptor end
      __bcheckLeaf("unknown", staticKind, v, nil, completion, path, recordPlan)
      return v
    end
    return fail("table")
  elseif desc == "Error" then
    -- The builtin Error class (the err carrier): an Error table
    -- passes unchanged. The canonical builtin atom is exactly Error
    -- (the one class text without the leading '@').
    if type(v) == "table" and v[__dealCarrierKeys.d] then
      __bcheck("string", "ref", v.name, nil, completion, __validationChild(path,"name"))
      __bcheck("string", "ref", v.m, nil, completion, __validationChild(path,"message"))
      return v
    end
    return failClass(desc, (type(v) == "table" and v[__dealCarrierKeys.c]) and v[__dealCarrierKeys.id] or nil)
  elseif string.sub(desc, 1, 1) == "@" then
    -- A nominal class descriptor (E5): the canonical @module/Class
    -- identity text — the instance must carry the identical tag.
    local carried = type(v) == "table" and ((v[__dealCarrierKeys.c] and v[__dealCarrierKeys.id])
      or (v[__dealCarrierKeys.kind] == "class" and v[__dealCarrierKeys.classname])) or nil
    if carried == desc then error("class boundary bypassed explicit descriptor walk", 0) end
    return failClass(desc, carried)
  elseif string.sub(desc, 1, 6) == "array(" then
    if type(v) == "table" and v[__dealCarrierKeys.a] then
      local inner = string.sub(desc, 7, -2)
      local persistent = v[__dealCarrierKeys.elementDescriptor]
      local innerSig = nil
      -- The canonical element text of the E8003 projection: the closed
      -- canonical descriptor spelling (the semantic oracle's
      -- canonicalSpecText), never the prelude's internal array(...)
      -- dialect (a boundary check emitted without the canonical trailer
      -- falls back to the prelude's own conversion).
      local innerExpected = __canonDesc(inner)
      if csig ~= nil and string.sub(csig, 1, 1) == "[" then
        innerSig = string.sub(csig, 2, -2)
        innerExpected = innerSig
      end
      if persistent ~= nil and persistent ~= innerExpected then return fail("array") end
      error("array boundary bypassed explicit descriptor walk", 0)
    end
    return fail("array")
  elseif string.sub(desc, 1, 9) == "function(" then
    if type(v) == "function" then
      -- A raw Lua function is not the LuaJIT function value mapping
      -- ({__kind = "function", sig, f}); it takes the loaded matcher's
      -- closed kind row (E8001 expected function), never an internal
      -- index of the function value.
      return fail("function")
    end
    if type(v) == "table" and v[__dealCarrierKeys.fn] ~= nil then
      if not __factories.__validFunction(v) then return fail("function") end
      return __fnRow(desc, csig, v, v[__dealCarrierKeys.csig], v[__dealCarrierKeys.sig])
    end
    if type(v) == "table" and v[__dealCarrierKeys.kind] == "function" then
      if not __factories.__validFunction(v) then return fail("function") end
      -- The host ABI wrapper — the loaded host surface entry a HOST
      -- EXPORT_READ publishes (ISSUE-0653; host-module-load-and-host-call-
      -- realization H5's read value). The entry's own sig metadata is its
      -- declared canonical signature, so the row compares it byte-exact
      -- against the boundary's declared canonical descriptor (the
      -- emitter-supplied csig; the desc spelling is the DEAL carrier's
      -- internal text).
      local wanted = csig or desc
      if v.sig == wanted then return v end
      return error(__arm("FUNCTION_SIGNATURE_MISMATCH",
        {expected = wanted, actual = tostring(v.sig or "nil")}, "-", wanted,
        v.sig), 0)
    end
    return fail("function")
  end
  return v
end
__validationChild = function(parent, segment)
  return {parent=parent, segment=segment, depth=parent and parent.depth+1 or 1}
end
__validationEvidence = function(errorValue, path, missing)
  if type(errorValue) ~= "table" or rawget(errorValue,"validationPath") ~= nil then return end
  local depth, prefix = path and path.depth or 0, {}
  local frame = path
  while frame do
    if frame.depth <= 32 then prefix[frame.depth] = frame.segment end
    frame = frame.parent
  end
  local pointer, truncated = "", depth > 32
  for i=1,math.min(depth,32) do
    local key = prefix[i]
    local take = math.min(#key,128)
    while take > 0 and take < #key and string.byte(key,take+1) >= 128 and string.byte(key,take+1) < 192 do take=take-1 end
    if take < #key then truncated=true end
    pointer=pointer.."/"..string.gsub(string.gsub(string.sub(key,1,take),"~","~0"),"/","~1")
  end
  errorValue.validationPath=pointer
  errorValue.validationPathDepth=tostring(depth)
  errorValue.validationPathTruncated=tostring(truncated)
  errorValue.validationMissingField=tostring(missing)
end
-- Composite admission uses an operation-local stack, not the Lua call stack.
__bcheck = function(desc, staticKind, v, csig, completion, path)
  local root = {desc=desc, kind=staticKind, value=v, sig=csig, completion=completion, path=path}
  local admitted = v
  local pending, seen, recordPlan = {root}, {}, {}
  while #pending > 0 do
    local task = table.remove(pending)
    local missing = false
    local ok, checked = pcall(function()
      local d, value, sig = task.desc, task.value, task.sig
      if task.field then
        local fields = rawget(task.owner, __dealCarrierKeys.f) or task.owner
        value = rawget(fields, task.field.name)
        if value == nil or value == __MISSING or value == __rtMissing then
          if task.field.required then
            missing = true
            local arm = task.completion and "ASYNC_COMPLETION_KIND" or "TYPED_BOUNDARY_KIND"
            error(__arm(arm, task.completion and {expected="class instance"} or {kind="class instance"}, "-", "class",
              task.completion and __completionBoundaryKind("ref", task.owner) or __typedBoundaryKind("ref", task.owner)), 0)
          end
          return
        end
      end
      if value == __MISSING or (__rtMissing ~= nil and value == __rtMissing) then value = __UNDEFINED end
      while string.sub(d, 1, 9) == "nullable(" or string.sub(d, 1, 14) == "undefinedable("
          or string.sub(d, 1, 22) == "nullableundefinedable(" do
        local n = string.sub(d, 1, 8) == "nullable"
        local u = string.find(d, "undefinedable", 1, true) ~= nil
        if n and (value == nil or value == __NULL or value == __rtNull) or u and value == __UNDEFINED then return end
        if sig == "null|undefined" then sig = n and "undefined" or "null"
        elseif sig ~= nil then
          if n then sig = string.sub(sig, 2) end
          if u then sig = string.sub(sig, 2) end
        end
        d = string.sub(d, string.find(d, "(", 1, true) + 1, -2)
      end
      if string.sub(d, 1, 14) == "readonlyarray(" then
        require("deal.runtime").check_canonical_type(__canonDesc(d), value)
        return
      end
      local isClass, isArray = string.sub(d, 1, 1) == "@", string.sub(d, 1, 6) == "array("
      if not isClass and not isArray then
        local checked = __bcheckLeaf(d, task.kind, value, sig, task.completion, task.path, recordPlan)
        if task == root then admitted = checked end
        return
      end
      local carried = type(value) == "table" and ((value[__dealCarrierKeys.c] and value[__dealCarrierKeys.id])
        or (value[__dealCarrierKeys.kind] == "class" and value[__dealCarrierKeys.classname])) or nil
      if isClass and carried ~= d or isArray and (type(value) ~= "table" or not value[__dealCarrierKeys.a]) then
        return __bcheckLeaf(d, task.kind, value, sig, task.completion)
      end
      local descriptors = seen[value] or {}; seen[value] = descriptors
      if descriptors[d] then return end
      descriptors[d] = true
      if isClass then
        local plan = __factories.__boundaryPlans[d]
        if not plan then error("class carrier has no checked boundary field plan: " .. d, 0) end
        for i = #plan, 1, -1 do
          local field = plan[i]
          pending[#pending+1] = {desc=field.descriptor, kind="ref", sig=field.canonical,
            completion=task.completion, owner=value, field=field, arrays=task.arrays,
            path=__validationChild(task.path,field.name)}
        end
      else
        local inner = string.sub(d, 7, -2)
        local innerSig = sig and string.sub(sig, 1, 1) == "[" and string.sub(sig, 2, -2) or nil
        local expected = innerSig or __canonDesc(inner)
        local persistent = value[__dealCarrierKeys.elementDescriptor]
        if persistent ~= nil and persistent ~= expected then return __bcheckLeaf(d, task.kind, value, sig, task.completion) end
        for i = value[__dealCarrierKeys.n], 1, -1 do
          local member = __readVar(value, i, value[i])
          if member == __NULL then member = nil elseif member == nil then member = __MISSING end
          local kind = member == __MISSING and "missing" or inner
          pending[#pending+1] = {desc=inner, kind=kind, value=member, sig=innerSig, completion=false,
            path=__validationChild(task.path,tostring(i-1)), arrays={index=i, expected=expected, kind=kind, value=member, parent=task.arrays}}
        end
      end
    end)
    if not ok then
      __validationEvidence(checked, task.path, missing)
      local array = task.arrays
      while array do
        local failure = __arm("ARRAY_ELEMENT_KIND", {oneBasedIndex=array.index}, "-", array.expected,
          __elemRefKind(array.kind, array.value))
        failure.cause = (type(checked) == "table" and checked.code == "E8003" and checked.cause) or checked
        if type(checked)=="table" then
          failure.unicodeByteOffset=rawget(checked,"unicodeByteOffset")
          failure.unicodeConstraint=rawget(checked,"unicodeConstraint")
          for _,key in ipairs({"validationPath","validationPathDepth","validationPathTruncated","validationMissingField"}) do
            failure[key]=rawget(checked,key)
          end
        end
        checked, array = failure, array.parent
        __validationEvidence(checked, task.path, missing)
      end
      error(checked, 0)
    end
  end
  for record,descriptor in pairs(recordPlan) do rawset(record,__dealCarrierKeys.recordDescriptor,descriptor) end
  if admitted == __NULL or (__rtNull ~= nil and admitted == __rtNull) then return nil end
  if admitted == __MISSING or (__rtMissing ~= nil and admitted == __rtMissing) then return __UNDEFINED end
  return admitted
end
__factories.__checkRecordValue = function(value, origin)
  local ok,result=pcall(__bcheck,"string","ref",value)
  if not ok then result.o=origin or "-";error(result,0) end
  return result
end
local function __cmp(selector, kindL, l, kindR, r, side)
  local lu = l == __UNDEFINED or l == __MISSING
  local ru = r == __UNDEFINED or r == __MISSING
  if lu or ru or string.find(selector, "UNDEFINED", 1, true) then
    local equal = lu and ru
    if string.sub(selector, -3) == "_EQ" then return equal end
    if string.sub(selector, -3) == "_NE" then return not equal end
    return false
  end
  local lnil = (l == nil or l == __NULL or l == __rtNull)
  local rnil = (r == nil or r == __NULL or r == __rtNull)
  -- The nullable-null rows are total over both operand positions, exactly
  -- like the shared comparison executor: the side names the nullable
  -- operand, selected by an explicit branch, never Lua's and/or idiom,
  -- which would select the other operand when the named one is false
  -- (B-D1: false is a present value, not null).
  if selector == "NULLABLE_NULL_EQ" then
    local named = l
    if side ~= "LEFT" then named = r end
    return (named == nil or named == __NULL or named == __rtNull)
  elseif selector == "NULLABLE_NULL_NE" then
    local named = l
    if side ~= "LEFT" then named = r end
    return not (named == nil or named == __NULL or named == __rtNull)
  end
  if lnil or rnil then
    local both = lnil and rnil
    if string.sub(selector, -3) == "_EQ" then return both end
    if string.sub(selector, -3) == "_NE" then return not both end
    return false
  end
  if string.sub(selector, 1, 6) == "NUMBER"
      or string.sub(selector, 1, 8) == "NULLABLE" then
    l = __num(l); r = __num(r)
  end
  if selector == "NUMBER_EQ" then return l == r end
  if selector == "NUMBER_NE" then return l ~= r end
  if selector == "NUMBER_LT" then return l < r end
  if selector == "NUMBER_LE" then return l <= r end
  if selector == "NUMBER_GT" then return l > r end
  if selector == "NUMBER_GE" then return l >= r end
  if selector == "STRING_EQ" then return l == r end
  if selector == "STRING_NE" then return l ~= r end
  if selector == "STRING_LT" then return require("deal.runtime").string_compare(l, r) < 0 end
  if selector == "STRING_LE" then return require("deal.runtime").string_compare(l, r) <= 0 end
  if selector == "STRING_GT" then return require("deal.runtime").string_compare(l, r) > 0 end
  if selector == "STRING_GE" then return require("deal.runtime").string_compare(l, r) >= 0 end
  if selector == "BOOLEAN_EQ" then return l == r end
  if selector == "BOOLEAN_NE" then return l ~= r end
  if selector == "NULL_EQ" then return true end
  if selector == "NULL_NE" then return false end
  if selector == "NULLABLE_EQ" then return l == r end
  if selector == "NULLABLE_NE" then return l ~= r end
  if selector == "UNKNOWN_EQ" then return __num(l) == __num(r) end
  if selector == "UNKNOWN_NE" then return __num(l) ~= __num(r) end
  if selector == "REFERENCE_EQ" then return l == r end
  if selector == "REFERENCE_NE" then return l ~= r end
  return false
end
local function __unary(selector, v, opKey, digest, parent, origin)
  if selector == "BOOL_NOT" then return not v end
  v = __num(v)
  if selector == "NUMBER_TO_STRING" then return require("deal.runtime").number_text(v) end
  return -v
end
local function __arith(selector, l, r, opKey, digest, parent, origin)
  l = __num(l); r = __num(r)
  if selector == "NUMBER_ADD" then return l + r end
  if selector == "NUMBER_SUB" then return l - r end
  if selector == "NUMBER_MUL" then return l * r end
  if selector == "NUMBER_DIV_IEEE" then return l / r end
  if selector == "NUMBER_REM" then
    if l ~= l or r ~= r or l == math.huge or l == -math.huge or r == 0 then return 0/0 end
    if r == math.huge or r == -math.huge or l == 0 then return l end
    return math.fmod(l, r)
  end
  return 0
end
local function __arrayRead(opKey, digest, parent, bKey, bDigest, bParent, desc, inner,
                           container, slotName, nullable, wantsNumber, origin)
  local index = slotName.i
  local elem = __MISSING
  if index ~= index or index == math.huge or index == -math.huge or index ~= math.floor(index) or index < 0 or index >= slotName.n then
    __ev(bKey, "START", "BOUNDARY", bDigest, bParent, {__atom("missing", __MISSING)},
      nil, nil)
    local e = __arm("ARRAY_READ_BOUNDS", nil, origin, nil, nil)
    e.arrayIndex=__numHex(index); e.arrayLength=tostring(slotName.n)
    e.arrayConstraint=(index~=index or index==math.huge or index==-math.huge or index~=math.floor(index)) and "finite-integer" or "read-range"
    __ev(bKey, "FAILURE", "BOUNDARY", bDigest, bParent, {}, nil, __errtext(e))
    __ev(opKey, "FAILURE", "INDEX_READ", digest, parent, {}, nil, __errtext(e))
    error(e, 0)
  end
  if index < container[__dealCarrierKeys.n] then
    elem = container[index + 1]
    if elem == __NULL then elem = nil
    elseif elem == nil then elem = __MISSING end
  end
  -- The read-side variant materialization (the element's own slot mark
  -- and the read's declared element descriptor).
  elem = __readVar(container, index + 1, elem, wantsNumber)
  local elemKind
  if elem == __MISSING then elemKind = "missing"
  elseif elem == nil then elemKind = "null"
  else elemKind = inner end
  __ev(bKey, "START", "BOUNDARY", bDigest, bParent, {__atom(elemKind, elem)},
    nil, nil)
  __ev(bKey, "SUCCESS", "BOUNDARY", bDigest, bParent, {}, __atom(elemKind, elem),
    nil)
  if elem == __MISSING then return __UNDEFINED end
  return elem
end
local function __arrayBounds(bKey, bDigest, bParent, input, slotName, lengthSlot,
                             desc, staticKind, csig, isAssign, origin)
  local index = slotName.i
  __ev(bKey, "START", "BOUNDARY", bDigest, bParent, {__atom(staticKind, input)},
    nil, nil)
  if index ~= index or index == math.huge or index == -math.huge or index ~= math.floor(index) or index < 0 or index > lengthSlot then
    local e = __arm("ARRAY_WRITE_BOUNDS", nil, origin, nil, nil)
    e.arrayIndex = __numHex(index)
    e.arrayLength = tostring(lengthSlot)
    e.arrayConstraint = (index ~= index or index == math.huge or index == -math.huge or index ~= math.floor(index)) and "finite-integer" or (isAssign and "write-range" or "delete-range")
    __ev(bKey, "FAILURE", "BOUNDARY", bDigest, bParent, {}, nil, __errtext(e))
    error(e, 0)
  end
  if isAssign then
    local ok, checked = pcall(__bcheck, desc, staticKind, input, csig)
    if not ok then
      checked.o = origin
      __ev(bKey, "FAILURE", "BOUNDARY", bDigest, bParent, {}, nil, __errtext(checked))
      error(checked, 0)
    end
  end
  __ev(bKey, "SUCCESS", "BOUNDARY", bDigest, bParent, {}, __atom(staticKind, input),
    nil)
end
local function __slotAtom(s)
  if s.slot == "a" then
    return "slot:"..__numHex(s.i).."/"..tostring(s.i < s.n).."/"..tostring(s.a and (s.i == s.n))
  end
  return "keyslot:"..__esc(s.k)
end
local function __arrayBoundsSlot(bKey, bDigest, bParent, slotName, lengthSlot,
                                    isAssign, origin)
  local index = slotName.i
  __ev(bKey, "START", "BOUNDARY", bDigest, bParent, {__slotAtom(slotName)}, nil, nil)
  if index ~= index or index == math.huge or index == -math.huge or index ~= math.floor(index) or index < 0 or index > lengthSlot then
    local e = __arm("ARRAY_DELETE_BOUNDS", nil, origin, nil, nil)
    e.arrayIndex = __numHex(index)
    e.arrayLength = tostring(lengthSlot)
    e.arrayConstraint = (index ~= index or index == math.huge or index == -math.huge or index ~= math.floor(index)) and "finite-integer" or "delete-range"
    __ev(bKey, "FAILURE", "BOUNDARY", bDigest, bParent, {}, nil, __errtext(e))
    error(e, 0)
  end
  __ev(bKey, "SUCCESS", "BOUNDARY", bDigest, bParent, {}, __slotAtom(slotName), nil)
end
local function __foreachCheck(opKey, digest, parent, desc, csig, elem, origin)
  -- The op's own TYPE_DESCRIPTOR terminal check renders the typed-boundary
  -- kind arm on every element: an absent (deleted) slot projects the
  -- suffix-less kind text with the absent marker's token, like every other
  -- boundary of the check. A function-bearing element descriptor keeps the
  -- canonical signature texts of the function row.
  local ok, checked = pcall(__bcheck, desc, desc, elem, csig)
  if not ok then
    -- The op's own origin is the failure's origin (the op-level boundary
    -- cell), never the prelude's internal placeholder.
    checked.o = origin
    __ev(opKey, "FAILURE", "FOR_EACH", digest, parent, {}, nil, __errtext(checked))
    error(checked, 0)
  end
end
local function __normalizeEvent(opKey, digest, parent, slotName)
  local atom
  if slotName.slot == "a" then
    atom = "slot:"..__numHex(slotName.i).."/"..tostring(slotName.i < slotName.n).."/"
      ..tostring(slotName.a and (slotName.i == slotName.n))
  else
    atom = "keyslot:"..__esc(slotName.k)
  end
  __ev(opKey, "SUCCESS", "INDEX_NORMALIZE", digest, parent, {}, atom, nil)
end
local function __u8sub(s, i, j)
  return string.sub(s, i, j)
end
-- The wrapper unwrapper: a table carrying an __fn field exposes the
-- underlying callable (the closure or the adapter protocol).
local function __unfn(v)
  if type(v) == "table" and v[__dealCarrierKeys.fn] ~= nil then return v[__dealCarrierKeys.fn] end
  return v
end
-- The dynamic dispatch's carrier-class resolution (ISSUE-0658;
-- dynamic-call-shape-production-and-emission Y2/Y3/Y5; ISSUE-0678 for the
-- cataloged callable's tag; ISSUE-0679 for the seeded intrinsic's): the
-- carrier's own tag selects exactly one closed resolution class — never the
-- checked descriptor, the callee spelling, or an argument value. A DEAL
-- closure or compiled export read carries its function id (__fid); an adapter
-- carries its adapter marker (__mode); a loaded host surface entry carries the
-- host ABI wrapper kind (__kind == "function"); the cataloged stdlib callable
-- carries its closed catalog row tag (__sid) and resolves the HOST class,
-- whose catalog row invoker the call site runs; a seeded intrinsic
-- (int/number) carries its closed kind tag (__it) and resolves the HOST
-- class, whose conversion/allocation ladder the call site runs. Every other value identifies no class
-- (nil) and the dynamic call fails closed at its origin.
local function __dynClass(v)
  if type(v) ~= "table" then return nil end
  if v[__dealCarrierKeys.fid] ~= nil then return "DEAL_BODY" end
  if v[__dealCarrierKeys.mode] ~= nil then return "ADAPTER" end
  if v[__dealCarrierKeys.kind] == "function" then return "HOST" end
  if v[__dealCarrierKeys.sid] ~= nil then return "HOST" end
  if v[__dealCarrierKeys.it] ~= nil then return "HOST" end
  return nil
end
-- The declared identity (module path, export name) of one loaded host
-- surface entry: the program's export-surface registry is the
-- identity-indexed home of the entries the host load published (H1), so
-- the carrier itself names the declared host export the dynamic dispatch's
-- host operation start derives its operation label and its
-- ASYNC_OPERATION_HANDLE terminal from. Exactly one home is required: a
-- shared entry (never a loaded surface entry) resolves no declared
-- identity and the dispatch fails closed.
local function __surfaceNameOf(v)
  local found = nil
  for __m, __s in pairs(__exportSurfaces) do
    for __n, __e in pairs(__s) do
      if __e == v then
        if found ~= nil then return nil end
        found = {__m, __n}
      end
    end
  end
  return found
end
-- The actual-kind atom of one host-supplied argument (the callback
-- dispatch surface): null/boolean/int/number/string by the runtime
-- carrier — identical to the semantic oracle's scripted-argument
-- atomization.
local function __hostAtom(v)
  if v == nil then return "null" end
  local t = type(v)
  if t == "boolean" then return "bool:"..tostring(v) end
  if t == "number" then
    return __atom("number", v)
  end
  if t == "string" then return "str:"..__esc(v) end
  return "ref:"..__allocId(v)
end
-- Host numeric completions retain binary64 values in the semantic number
-- carrier, including signed zero and nonfinite values. Descriptor admission
-- occurs before normalization. Chunk-global to preserve Lua's local budget.
__hostNumVar = function(v)
  if type(v) ~= "number" then return v end
  return {[__dealCarrierKeys.jn] = true, k = "number", d = v}
end
-- The adapter's source-signature check (D15): the resolved source's
-- carried canonical spec text must equal the recorded source signature;
-- a mismatch is E8010 FUNCTION_SIGNATURE at the invoking op's origin
-- with the active frames (the check runs before any source-frame push).
local function __fncheck(v, expected, origin)
  local carried = ""
  -- A DEAL carrier carries its canonical spec text in __csig; a loaded
  -- host surface entry (the host ABI wrapper a HOST read publishes,
  -- ISSUE-0653) carries its declared canonical signature in sig.
  if type(v) == "table" then carried = v[__dealCarrierKeys.csig] or v.sig or "" end
  if type(v) == "function" then carried = v[__dealCarrierKeys.csig] or "" end
  if carried == expected then return v end
  return error(__arm("FUNCTION_SIGNATURE_MISMATCH",
    {expected = expected, actual = carried}, origin, expected, carried), 0)
end
-- The function value evaluated at adapter creation.
local function __adaptSource(w)
  return w.__value
end
-- The D15 adapter invocation protocol: the target signature's
-- parameter cells (the ignored trailing parameters of an arity
-- extension included — docs/spec-v1.6.md Function values, calls, and wrappers), the
-- retained source value, the source-signature check, then
-- the source invocation with the leading M arguments only. A DEAL-body
-- source owns its own frame (its carrier wrapper pushes and pops it);
-- the identical completion error propagates unchanged.
local function __adaptInvoke(w, origin, ...)
  local __cargs = {...}
  -- The adapter's own wrapper admits every declared target parameter at
  -- the invoking position, exactly like a function wrapper's parameter
  -- checks: a DEAL call site's parameter cells already admitted the same
  -- values (the repeated check is idempotent), while a host that invokes
  -- the published adapter value directly has no cell of its own — this
  -- wrapper is its only enforcement point, so a wrong-typed ignored
  -- target argument fails closed instead of being dropped.
  local __tp = w.__tp
  if __tp ~= nil then
    for __ti = 1, #__tp do
      local __cell = __tp[__ti]
      local __okP, __chkP = pcall(__bcheck, __cell[1], __cell[2],
        __cargs[__ti], __cell[3])
      if not __okP then
        if type(__chkP) == "table" then __chkP.o = origin or "-" end
        error(__chkP, 0)
      end
      __cargs[__ti] = __chkP
    end
  end
  local src = __adaptSource(w)
  __fncheck(src, w.__csrc, origin)
  -- An adapter-valued source is an ordinary function value of its declared
  -- signature (docs/spec-v1.6.md Function type compatibility): runtime
  -- provenance as an adapter is not part of the type. Resolve the nested
  -- adapter's own source and source-signature check the same way and keep
  -- its own leading-M projection, so the invocation reaches the statically
  -- fixed body, host or intrinsic class at the end of the chain — never an
  -- unbound adapter protocol call and never a second unresolved wrapper.
  local __count = w.__m
  while type(src) == "table" and src[__dealCarrierKeys.mode] ~= nil do
    __count = src.__m
    local __inner = __adaptSource(src)
    __fncheck(__inner, src.__csrc, origin)
    src = __inner
  end
  local __fid = nil
  if type(src) == "table" then __fid = src[__dealCarrierKeys.fid] end
  if type(src) == "function" then __fid = src[__dealCarrierKeys.fid] end
  local __savedModule = __module
  local __switched = false
  if __fid ~= nil then
    -- The resolved source's own module carries the events of its body
    -- (the oracle's owning-unit body run): a cross-module adapted
    -- source reports its own module, never the invoking module's tag.
    local __srcModule = __fnModules[__fid]
    if __srcModule ~= nil then
      __module = __srcModule
      __switched = true
    end
  end
  local __fnv = __unfn(src)
  local __okA, __vA
  if type(src) == "table" and src[__dealCarrierKeys.sid] ~= nil then
    -- A cataloged stdlib callable (a statically typed function value such
    -- as `std/string.length`) carries the packed row invoker: the D15 invocation
    -- runs that row with the adapter's leading-M projection. The direct
    -- form owns no DEAL call op (a host-facing bridge or an exported
    -- callable), so the invocation context is the generic CALL label and
    -- the absent project coordinates.
    __okA, __vA = pcall(__fnv, "CALL", "-", "-", "-", origin or "-",
      unpack(__cargs, 1, __count))
  elseif type(__fnv) == "table" and type(__fnv.f) == "function" then
    -- A loaded host surface entry carries its calling convention under .f
    -- and takes the span triplet after its declared arguments (the
    -- converged host-boundary call shape); the adapter forwards only its
    -- own leading-M projection and reports the invoking call's origin.
    local __hf, __hl, __hc = "-", 0, 0
    if origin ~= nil and origin ~= "-" then
      local __mf, __ml, __mc = string.match(origin, "^(.*):(%d+):(%d+)$")
      if __mf ~= nil then
        __hf, __hl, __hc = __mf, tonumber(__ml), tonumber(__mc)
      end
    end
    local __hostArgs = {}
    for i = 1, __count do __hostArgs[i] = __cargs[i] end
    __hostArgs[__count + 1], __hostArgs[__count + 2], __hostArgs[__count + 3] = __hf, __hl, __hc
    __okA, __vA = pcall(__fnv.f, unpack(__hostArgs, 1, __count + 3))
    if not __okA then __vA = __factories.__hostError(__vA, origin or "-") end
  else
    __okA, __vA = pcall(__fnv, unpack(__cargs, 1, __count))
  end
  if __switched then __module = __savedModule end
  if not __okA then error(__vA, 0) end
  return __vA
end
""";

    /**
     * The async-export completion projection (the chunk-to-deployed-runtime
     * representation bridge of the published wrapper). Emitted exactly
     * when the chunk publishes at least one async-export wrapper.
     */
    private static final String ASYNC_EXPORT_COMPLETION_PRELUDE = """
-- The completion projection of the published async-export wrapper: the
-- deployed runtime's invoke_async_export validates the completion with the
-- runtime's canonical matcher, so the wrapper hands over the ABI
-- representation — the language null as the runtime's own __NULL
-- sentinel, a numeric read carrier as the number it carries (its own
-- variant recorded as the destination slot's number mark, so a parsed
-- JSON leaf spells through the walker's canonical decimal like a typed
-- number write), and the shared containers as the same carriers (the
-- array carrier keeps its __n length, the table carrier its
-- first-insertion order, and both keep their number-slot marks). The
-- copy returns the projected value and, as its second result, whether
-- the value carries the number variant (the caller records the
-- corresponding destination slot mark). The copy is graph-preserving:
-- one projected table per source table, so a shared reference stays
-- shared and a cyclic completion reaches the encoder's cycle guard
-- instead of exhausting the Lua stack. The absent markers (a deleted
-- array slot, a missing field) stay absent — never a fabricated present
-- null — while a genuine language null becomes the runtime's own
-- sentinel, so the encoder's array walk keeps its absent-slot rejection
-- and a table's present nil-valued field renders null. The shared class
-- carrier (__c/__id) and the builtin Error carrier (__d) take the
-- matcher's class shape (__kind/__classname), and the shared function
-- carriers (__fn/__csig) the matcher's function shape (__kind/sig),
-- while keeping their carrier marks, so canonical matching admits valid
-- values and the shared encoder's rejection keeps its authority over
-- the non-encodable surface. Scalars, host ABI wrappers, module
-- namespace surfaces, and every other value pass through unchanged. The
-- projection also records the top-level scalar number's own variant in
-- the __dealAsyncExportVariant chunk global: a numeric carrier's kind,
-- or the declaration's declared number type for a plain number (the
-- wrapper passes __declaredNumber), so the encoder spells a top-level
-- scalar number exactly like the shared walker's marked slots — the JVM
-- sibling's boxed-double text — and leaves an int completion integral.
local function __asyncExportCompletion(__rtAsync, v, __declaredNumber, __seen)
  local __top = __seen == nil
  if __top then __dealAsyncExportVariant = nil end
  if v == nil then
    -- The top-level value position spells the language null as a raw
    -- nil (the emitted ScalarValue.Null), so a top-level nil is the
    -- checked null; inside a container slot a raw nil is the absent
    -- (deleted) slot the encoder's array walk rejects.
    if __top then return __rtAsync.__NULL end
    return nil
  end
  if v == __MISSING or v == __rtAsync.__MISSING then
    if __top then return __rtAsync.__NULL end
    return __MISSING
  end
  if v == __NULL or v == __rtAsync.__NULL then
    return __rtAsync.__NULL
  end
  if type(v) ~= "table" then
    if __top and __declaredNumber and type(v) == "number" then
      __dealAsyncExportVariant = "number"
      return v, true
    end
    return v
  end
  if v[__dealCarrierKeys.jn] then
    if __top then
      __dealAsyncExportVariant = "number"
    end
    return v.d, (v.k == "number")
  end
  local seen = __seen
  if seen == nil then seen = {} end
  local projected = seen[v]
  if projected ~= nil then return projected end
  if v[__dealCarrierKeys.a] then
    local out = {[__dealCarrierKeys.a] = true, [__dealCarrierKeys.n] = v[__dealCarrierKeys.n]}
    seen[v] = out
    local marks = v[__dealCarrierKeys.nK]
    if type(marks) ~= "table" then marks = nil end
    for i = 1, v[__dealCarrierKeys.n] do
      local child, childNumber =
          __asyncExportCompletion(__rtAsync, v[i], nil, seen)
      if child ~= nil then
        out[i] = child
        if childNumber or (marks ~= nil and marks[i] == true) then
          if out[__dealCarrierKeys.nK] == nil then out[__dealCarrierKeys.nK] = {} end
          out[__dealCarrierKeys.nK][i] = true
        end
      end
    end
    return out
  end
  if v[__dealCarrierKeys.t] then
    local out = {[__dealCarrierKeys.t] = true, [__dealCarrierKeys.keys] = {}, [__dealCarrierKeys.order] = {}}
    seen[v] = out
    local marks = v[__dealCarrierKeys.nK]
    if type(marks) ~= "table" then marks = nil end
    local order = v[__dealCarrierKeys.order]
    if type(order) == "table" then
      for i = 1, #order do
        local key = order[i]
        local child, childNumber =
            __asyncExportCompletion(__rtAsync, v[key], nil, seen)
        out[key] = child
        out[__dealCarrierKeys.keys][key] = true
        out[__dealCarrierKeys.order][i] = key
        if childNumber or (marks ~= nil and marks[key] == true) then
          if out[__dealCarrierKeys.nK] == nil then out[__dealCarrierKeys.nK] = {} end
          out[__dealCarrierKeys.nK][key] = true
        end
      end
    end
    return out
  end
  if v[__dealCarrierKeys.c] then
    -- Crossing to the deployed class representation also crosses the plan
    -- dialect. Preserve an already-deployed instance's exact own plan; an
    -- emitted plan carries canonical text beside its internal descriptor.
    local plan = v[__dealCarrierKeys.classPlan]
      or __factories.__boundaryPlans[v[__dealCarrierKeys.id]]
    if v[__dealCarrierKeys.kind] ~= "class" then
      plan = __factories.__canonicalClassPlan(plan)
    end
    local out = {[__dealCarrierKeys.kind] = "class", [__dealCarrierKeys.c] = true, [__dealCarrierKeys.id] = v[__dealCarrierKeys.id],
                 [__dealCarrierKeys.classname] = v[__dealCarrierKeys.id],
                 [__dealCarrierKeys.f] = v[__dealCarrierKeys.f],
                 [__dealCarrierKeys.p] = v[__dealCarrierKeys.p],
                 [__dealCarrierKeys.classOrder] = v[__dealCarrierKeys.classOrder],
                 [__dealCarrierKeys.classPlan] = plan}
    seen[v] = out
    return out
  end
  if v[__dealCarrierKeys.d] then
    local out = {[__dealCarrierKeys.kind] = "class", [__dealCarrierKeys.d] = true,
                 [__dealCarrierKeys.classname] = "Error", name = v.name, code = v.code, m = v.m or v.message}
    seen[v] = out
    return out
  end
  if v[__dealCarrierKeys.fn] ~= nil or v[__dealCarrierKeys.f] or v[__dealCarrierKeys.kind] == "function" then
    if v[__dealCarrierKeys.kind] == "function" and v.sig ~= nil then
      return v
    end
    local sig = v[__dealCarrierKeys.csig] or v.sig
    if sig == nil then return v end
    local out = {[__dealCarrierKeys.kind] = "function", sig = sig, [__dealCarrierKeys.fn] = v[__dealCarrierKeys.fn],
                 [__dealCarrierKeys.csig] = v[__dealCarrierKeys.csig], [__dealCarrierKeys.sig] = v[__dealCarrierKeys.sig]}
    seen[v] = out
    return out
  end
  return v
end
-- The chunk-published completion encoder: the entry artifact's own shared
-- JSON text walk — the JSON_STRINGIFY stdlib row, the one JSON algorithm
-- of the emitted value model (the array carrier's __n length keeps an
-- empty array's JSON array shape at every depth, the table carrier's
-- first-insertion order stands, and the walker's cycle guard and closed
-- JSON_STRINGIFY_UNSUPPORTED rejections carry the representation-
-- failure surface). It is a chunk-global closure over the chunk's own
-- locals (like the async machine's helper set) rather than a new
-- chunk-level local, because the emitted module walk spends nearly the
-- whole 200-local budget; the dedicated kind label keeps the failure
-- event well-formed when a trace chunk ever calls it. The deployed
-- runtime's own null sentinel is bound on first use, so the chunk still
-- loads without a deployed runtime (like the wrapper's own lazy
-- require).
__dealAsyncExportEncode = function(v)
  if v == __UNDEFINED or v == __MISSING or (type(v) == "table" and
      (v[__dealCarrierKeys.fn] ~= nil or v[__dealCarrierKeys.kind] == "function")) then
    error("completion has no JSON representation", 0)
  end
  if __rtNull == nil then __rtNull = require("deal.runtime").__NULL end
  -- A top-level scalar number whose recorded variant is the number
  -- variant goes through the walker as a one-element marked array whose
  -- JSON frame is then stripped: the walker's own canonical decimal
  -- spelling (the marked-slot and JVM boxed-double text, never the
  -- default tostring's lossy %.14g) and its non-finite rejection both
  -- stay in force. An int-variant or unrecorded scalar, and every
  -- container, keep the direct walk over their own variant marks.
  if __dealAsyncExportVariant == "number" and type(v) == "number" then
    return string.sub(__stdlib("JSON_STRINGIFY", "JSON_STRINGIFY",
        "-", "-", "-", "-",
        {[__dealCarrierKeys.a] = true, [__dealCarrierKeys.n] = 1, [1] = v, [__dealCarrierKeys.nK] = {[1] = true}}), 2, -2)
  end
  -- The "-" op-context tokens are the absent-op spelling: the completion
  -- encoder runs outside any emitted op, and the production chunk's __ev
  -- is the no-op event sink (a trace chunk's event line stays
  -- well-formed rather than carrying nil fields).
  return __stdlib("JSON_STRINGIFY", "JSON_STRINGIFY", "-", "-", "-", "-", v)
end
""";

    /**
     * The second half of the runtime prelude (the D13 async machine
     * onward): a separate constant because a single Java string constant
     * may not exceed the class-file's 65535-byte UTF-8 limit; both halves
     * are appended consecutively, so the emitted chunk is byte-identical
     * to the unsplit text.
     */
    private static final String PRELUDE_ASYNC = """
-- ==== the D13 async machine (ASYNC_START/AWAIT) ====
-- The canonical-token task registry and the deterministic FIFO queue —
-- chunk-global (one execution state across a multi-module drive).
__tasks = __tasks or {}
__ready = __ready or {}
-- One DEAL body task record: the coroutine wrapping the body-task
-- closure (the canonical AsyncTokenId is the task record). A static-key
-- registration is the adapter-over-async runner and the leaf intrinsic,
-- whose completion is read by the starting activation itself; a local
-- declared body registers through __asyncStartBodyTask below.
local function __asyncStartTask(tokenId, owner, co, args)
  __tasks[tokenId] = {token = tokenId, owner = owner, co = co, args = args,
                      status = 0, value = nil, err = nil, label = nil}
  table.insert(__ready, tokenId)
  return tokenId
end
-- The per-activation task instances of every local DEAL body activation
-- and of the external async linkage: every body start and every link
-- invocation runs its own task record, so a re-entrant activation (a
-- recursive local await through the same source call site, a recursive
-- export alias, or a direct await of an exported declaration) never
-- replaces the live task of its starter. The starter binds the fresh
-- instance to its awaiting token and the AWAIT takes it back; the
-- binding is a LIFO slot per awaiting token, because the deterministic
-- FIFO drain completes every nested activation before its starter's
-- AWAIT reads the slot. The helpers are chunk-global like
-- __tasks/__ready (LuaJIT admits 200 locals in one function and
-- the emitted module-init walk spends nearly the whole budget), so the
-- fixed helper set never takes a chunk-level local.
__entryTasks = __entryTasks or {}
__entrySeq = __entrySeq or 0
__entryTaskInstance = function()
  __entrySeq = __entrySeq - 1
  return __entrySeq
end
__entryBind = function(tokenId, instanceId)
  local slot = __entryTasks[tokenId]
  if slot == nil then
    slot = {}
    __entryTasks[tokenId] = slot
  end
  slot[#slot + 1] = instanceId
  return instanceId
end
__entryTake = function(tokenId)
  local slot = __entryTasks[tokenId]
  if slot == nil or #slot == 0 then
    error("AWAIT consumes an unbound external token " .. tostring(tokenId)
      .. " (producer defect)", 0)
  end
  local instanceId = slot[#slot]
  slot[#slot] = nil
  -- One AWAIT is the instance record's single consumer: the record is
  -- removed from the task table as it is taken, so a sequential await
  -- loop retains no completed activation.
  local record = __tasks[instanceId]
  __tasks[instanceId] = nil
  return record
end
-- The adapter-over-async resolution: an ADAPTER_INNER token's canonical
-- referent is the nested source token, which is activation-bound for
-- every source that owns a per-activation instance (a local DEAL body or
-- an external entry); a source that owns none (a host operation or an
-- intrinsic) keeps its static task key. A popped instance record is
-- removed from the task table as it is taken (the awaiter is its single
-- consumer), so a long-running sequential await loop retains no
-- completed activation; the static fallback record is left in place.
__entryTakeOr = function(tokenId)
  local slot = __entryTasks[tokenId]
  if slot == nil or #slot == 0 then
    return __tasks[tokenId]
  end
  local instanceId = slot[#slot]
  slot[#slot] = nil
  local record = __tasks[instanceId]
  __tasks[instanceId] = nil
  return record
end
-- One local DEAL body task activation: a fresh instance record is bound
-- to the start token's LIFO slot (the same slot discipline as the
-- external linkage), so a re-entrant activation of the same source call
-- site never replaces a live task and the AWAIT takes its own
-- activation's completion back after the drain (and releases the record).
-- The canonical token identity, the DEAL_BODY_TASK owner, and the
-- recorded return cell stay unchanged.
__asyncStartBodyTask = function(tokenId, owner, co, args)
  local instanceId = __entryTaskInstance()
  __entryBind(tokenId, instanceId)
  __tasks[instanceId] = {token = tokenId, owner = owner, co = co, args = args,
                         status = 0, value = nil, err = nil, label = nil}
  table.insert(__ready, instanceId)
  return instanceId
end
-- One async host operation record: a production operation carries the
-- operation handle the loaded declared async export returned (its
-- completion is driven at the awaiting site through the landed
-- __rt.async_step machinery, never through the body drain); a
-- scenario/seam record carries no handle and completes through the
-- deterministic host seam at the awaiting site.
local function __asyncStartHost(tokenId, label, handle)
  __tasks[tokenId] = {token = tokenId, owner = "HOST_OPERATION", co = nil,
                      args = nil, status = 2, value = nil, err = nil,
                      label = label, handle = handle}
  table.insert(__ready, tokenId)
  return tokenId
end
-- The deterministic FIFO drain (the oracle's drainReadyTasks): every
-- pending body task resumes to completion in submission order (a task
-- body's nested starts re-evaluate the queue length — the while form
-- drains them too). A DEAL failure completes the task record; an
-- infrastructure failure is never reified. Host operations complete
-- only at their own AWAIT through the seam.
local function __asyncDrain()
  local i = 1
  while i <= #__ready do
    local id = __ready[i]
    local t = __tasks[id]
    if t ~= nil and t.status == 0 then
      t.status = 1
      local ok, v = coroutine.resume(t.co,
          unpack(t.args, 1, t.args.__argn or #t.args))
      if not ok then
        if type(v) == "table" and v[__dealCarrierKeys.d] then
          t.err = v
        else
          error(v, 0)
        end
      else
        t.value = v
      end
    end
    i = i + 1
  end
  __ready = {}
end
-- The first-insertion order discipline of the shared table carrier
-- (the SemanticTable order contract): TABLE_NEW / MEMBER_WRITE /
-- INDEX_WRITE append a key on first insertion, MEMBER_DELETE /
-- INDEX_DELETE remove the order slot, and a reinsertion appends it.
-- TABLE_KEYS and JSON_STRINGIFY consume exactly this order.
local function __orderAdd(t, k)
  local ns = __nsSurfaces[t]
  if ns ~= nil then
    if not ns.keys[k] then
      ns.order[#ns.order + 1] = k
    end
    ns.keys[k] = true
    return
  end
  local __keys = t[__dealCarrierKeys.keys]
  if __keys == nil then
    -- The fail-safe marker creation for a table built without the shared
    -- carrier's marks (a plain table the value model produced outside
    -- TABLE_NEW / JSON_PARSE): the first write gives it the key/order
    -- marks, so its insertion order and presence discipline match every
    -- other table value from then on.
    __keys = {}
    t[__dealCarrierKeys.keys] = __keys
    t[__dealCarrierKeys.order] = {}
  end
  if not __keys[k] then
    t[__dealCarrierKeys.order][#t[__dealCarrierKeys.order] + 1] = k
  end
  __keys[k] = true
end
local function __orderRemove(t, k)
  local ns = __nsSurfaces[t]
  if ns ~= nil then
    ns.keys[k] = nil
    for i = 1, #ns.order do
      if ns.order[i] == k then
        table.remove(ns.order, i)
        return
      end
    end
    return
  end
  if t[__dealCarrierKeys.keys] == nil then return end
  t[__dealCarrierKeys.keys][k] = nil
  for i = 1, #t[__dealCarrierKeys.order] do
    if t[__dealCarrierKeys.order][i] == k then
      table.remove(t[__dealCarrierKeys.order], i)
      return
    end
  end
end
-- ==== stdlib realization (the closed 21-operation table) ====
local function __u8next(s, i)
  local b = string.byte(s, i)
  if b == nil then return nil, nil end
  if b < 128 then return b, i + 1 end
  local n = 2
  if b >= 224 then n = 3 end
  if b >= 240 then n = 4 end
  local cp = b % (2 ^ (8 - n))
  for k = 1, n - 1 do
    cp = cp * 64 + (string.byte(s, i + k) % 64)
  end
  return cp, i + n
end
local function __u8len(cp)
  if cp < 128 then return 1 end
  if cp < 2048 then return 2 end
  if cp < 65536 then return 3 end
  return 4
end
local function __cps(s)
  local out = {}
  local pos = 1
  while true do
    local cp, np = __u8next(s, pos)
    if cp == nil then return out end
    out[#out + 1] = cp
    pos = np
  end
end
local function __u8enc(cp)
  if cp < 128 then return string.char(cp) end
  if cp < 2048 then
    return string.char(192 + math.floor(cp / 64), 128 + cp % 64)
  end
  if cp < 65536 then
    return string.char(224 + math.floor(cp / 4096),
      128 + math.floor(cp / 64) % 64, 128 + cp % 64)
  end
  return string.char(240 + math.floor(cp / 262144),
    128 + math.floor(cp / 4096) % 64, 128 + math.floor(cp / 64) % 64,
    128 + cp % 64)
end
-- The raw argument/result atom of the STDLIB_CALL surfaces (the op
-- START and the STDLIB_PARAMETER/STDLIB_RETURN boundary STARTs): the
-- value's actual kind, exactly the oracle's atomOf — a dynamic argument
-- at a declared boundary atomizes as its own kind (an int-typed number
-- renders the int atom, a number-typed value the hex float, a wrong-kind
-- value its own kind) instead of crashing on the declared-kind
-- rendering.
local function __rawArgAtom(kind, v)
  if v == __UNDEFINED then return "undefined" end
  if v == __MISSING then return "missing" end
  if v == nil then return "null" end
  local t = type(v)
  if t == "boolean" then return "bool:"..tostring(v) end
  if t == "number" then
    local inner = kind
    if string.sub(kind, 1, 9) == "nullable:" then inner = string.sub(kind, 10) end
    if inner == "number" then return __atom("number", v) end
    return __atom("number", v)
  end
  if t == "string" then return "str:"..__esc(v) end
  if t == "table" then
    if v[__dealCarrierKeys.jn] then
      return __atom("number", v.d)
    end
    if v[__dealCarrierKeys.d] then return "err:"..tostring(v.code or v.name)..":"..__esc(v.m or "") end
    return "ref:"..__allocId(v)
  end
  if t == "function" then return "ref:"..__allocId(v) end
  return __atom(kind, v)
end
-- Finite JSON leaves share the deployed ECMAScript number formatter.
local function __sfNumText(v)
  return require("deal.runtime").number_text(v)
end
-- RFC-8259 string escaping: quote/backslash escaped, the named short
-- escapes, every other control scalar as the lowercase four-hex-digit
-- escape, every other byte (surrogate pairs included) raw — built
-- through string.char, so the emitted prelude carries no escape
-- ambiguity.
local function __jsonEscape(s)
  return string.char(34) .. require("deal.runtime").string_json_body(s) .. string.char(34)
end
-- Terminal-only metadata projection. Never invoke metatable accessors or walk user values.
function __dealRuntimeDiagnostic(error)
  local seen = {}
  local function render(value, depth)
    seen[value] = true
    local parts = {}
    for _, pair in ipairs({{"code", "code"}, {"message", "m"}, {"origin", "o"},
                            {"expected", "e"}, {"actual", "a"}, {"frames", "f"},
                            {"jsonByteOffset", "jsonByteOffset"}, {"jsonReason", "jsonReason"},
                            {"jsonPath", "jsonPath"}, {"jsonPathDepth", "jsonPathDepth"},
                            {"jsonPathTruncated", "jsonPathTruncated"}, {"jsonMissingField", "jsonMissingField"},
                            {"hostModule", "hostModule"}, {"hostExport", "hostExport"},
                            {"hostDeclaration", "hostDeclaration"}, {"hostSignature", "hostSignature"},
                            {"hostBoundary", "hostBoundary"}, {"hostParameter", "hostParameter"},
                            {"hostDirection", "hostDirection"}, {"hostStage", "hostStage"},
                            {"arrayIndex", "arrayIndex"}, {"arrayLength", "arrayLength"},
                            {"arrayConstraint", "arrayConstraint"}, {"numericOperand", "numericOperand"},
                            {"numericParameter", "numericParameter"}, {"numericConstraint", "numericConstraint"},
                            {"unicodeByteOffset", "unicodeByteOffset"}, {"unicodeConstraint", "unicodeConstraint"},
                            {"validationPath", "validationPath"}, {"validationPathDepth", "validationPathDepth"},
                            {"validationPathTruncated", "validationPathTruncated"}, {"validationMissingField", "validationMissingField"}}) do
      local text = rawget(value, pair[2])
      if type(text) == "string" then
        local take = math.min(#text, 8192)
        if take < #text then
          while take > 0 do
            local byte = string.byte(text, take + 1)
            if byte < 128 or byte >= 192 then break end
            take = take - 1
          end
        end
        parts[#parts + 1] = __jsonEscape(pair[1])..":"..__jsonEscape(string.sub(text, 1, take))
        if take < #text then
          parts[#parts + 1] = __jsonEscape(pair[1].."ByteCount")..":"..#text
          parts[#parts + 1] = __jsonEscape(pair[1].."Truncated")..":true"
        end
      end
    end
    local cause = rawget(value, "cause")
    if type(cause) == "table" then
      if depth >= 7 or seen[cause] then parts[#parts + 1] = '"causeTruncated":true'
      else parts[#parts + 1] = '"cause":'..render(cause, depth + 1) end
    end
    return "{"..table.concat(parts, ",").."}"
  end
  return '{"version":2,"runtime":'..render(error, 0).."}"
end
local function __subseqIndexOf(hay, needle, from)
  if #needle == 0 then
    if from <= #hay then return from end
    return -1
  end
  local limit = #hay - #needle + 1
  for i = math.max(0, from) + 1, limit do
    local ok = true
    for j = 1, #needle do
      if hay[i + j - 1] ~= needle[j] then ok = false; break end
    end
    if ok then return i - 1 end
  end
  return -1
end
-- The in-target realization of the closed stdlib table: the parameter
-- boundaries already ran, so the carriers are boundary-admitted (valid
-- scalar strings, integral numbers, tables). The invoking op's event
-- kind label is the first argument (the direct STDLIB_CALL arm's own
-- kind, or the dynamic dispatch's CALL kind): every algorithm failure
-- publishes the invoking op's FAILURE event under its own kind and
-- raises the exact closed projection at the call origin with the active
-- frames.
local function __stdlib(kind, fn, opKey, digest, parent, origin, ...)
  local __args = {...}
  -- Every numeric parameter carrier unwraps to its number: the parameter
  -- boundaries already admitted the value (a JSON_PARSE carrier passes
  -- the number/int rows through the same __bcheck unwrapping), and the
  -- shared JVM algorithm receives the Long/Double the carrier stands
  -- for — the two representations never diverge inside an algorithm.
  for __i = 1, select("#", ...) do
    local __a = __args[__i]
    if type(__a) == "table" and __a[__dealCarrierKeys.jn] then __args[__i] = __a.d end
  end
  local function __sfail(armId, values, expected, actual)
    local e = __arm(armId, values, origin, expected, actual)
    __ev(opKey, "FAILURE", kind, digest, parent, {}, nil, __errtext(e))
    error(e, 0)
  end
  -- The present string keys of one table value in its own order: the
  -- recorded insertion order of the shared table carrier (and of a table
  -- the chunk wrote outside TABLE_NEW, whose first write creates the
  -- presence/order marks) first, then every remaining string key in Lua
  -- iteration order. A plain Lua table the deployed matcher admitted at
  -- a declared table position — the LuaJIT value mapping's "table = Lua
  -- table", the value a host return or a host-driven callback argument
  -- crosses into DEAL as — carries no recorded order, and a host that
  -- writes a table after the crossing adds keys the order list never
  -- saw. The recorded order is the presence authority, never the stored
  -- value: the chunk's language null is the raw nil, so a present null
  -- field is an ordered key with a nil slot and a deleted field is the
  -- key __orderRemove dropped. The private carrier marks are
  -- table-object keys, so no user string key can be mistaken for one.
  local function __tableKeyList(t)
    local list = {}
    local seen = {}
    local order = t[__dealCarrierKeys.order]
    if type(order) == "table" then
      for i = 1, #order do
        local k = order[i]
        if type(k) == "string" and not seen[k] then
          list[#list + 1] = k
          seen[k] = true
        end
      end
    end
    for k, _ in pairs(t) do
      if type(k) == "string" and not seen[k] then
        list[#list + 1] = k
        seen[k] = true
      end
    end
    return list
  end
  if fn == "STRING_SLICE" then
    local strings = require("std.string")
    local length = strings.length.f(__args[1])
    local function relative(value)
      if value ~= value then return 0 end
      if value <= -1 then
        if value <= -length then return 0 end
        return length + math.ceil(value)
      end
      if value <= 0 then return 0 end
      if value >= length then return length end
      return math.floor(value)
    end
    local first, last = relative(__args[2]), relative(__args[3])
    return strings.substring.f(__args[1], first, math.max(first, last))
  end
  if fn == "NUMBER_TO_FIXED" then
    local places = __args[2]
    if not (places >= 0 and places <= 100 and places == math.floor(places)) then
      local failure = __arm("NUMBER_FIXED_DIGITS", {}, origin, nil, nil)
      failure.numericOperand = __numHex(places)
      failure.numericParameter = "digits"
      failure.numericConstraint = "integer-in-0-100"
      error(failure, 0)
    end
    return require("deal.runtime").number_fixed(__args[1], places)
  end
  if fn == "STRING_TO_NUMBER" then return require("deal.runtime").string_to_number(__args[1]) end
  if fn == "STRING_TO_LOWER_CASE" or fn == "STRING_TO_UPPER_CASE" then
    return require("deal.runtime").string_change_case(__args[1], fn == "STRING_TO_UPPER_CASE")
  end
  if fn == "STRING_INCLUDES_POSITION" or fn == "STRING_STARTS_WITH_POSITION"
      or fn == "STRING_ENDS_WITH_POSITION" or fn == "STRING_INDEX_OF" or fn == "STRING_LAST_INDEX_OF" then
    local rt = require("deal.runtime")
    local text, part = rt.string_units(__args[1]), rt.string_units(__args[2])
    local position = __args[3]
    if position ~= position then position = fn == "STRING_LAST_INDEX_OF" and #text or 0 end
    position = position <= 0 and 0 or (position >= #text and #text or math.floor(position))
    local function matches(at)
      if at < 0 or #part > #text - at then return false end
      for i = 1, #part do if text[at + i] ~= part[i] then return false end end
      return true
    end
    if fn == "STRING_STARTS_WITH_POSITION" then return matches(position) end
    if fn == "STRING_ENDS_WITH_POSITION" then return matches(position - #part) end
    if fn == "STRING_LAST_INDEX_OF" then
      for at = math.min(position, #text - #part), 0, -1 do if matches(at) then return at end end
    else
      for at = position, #text - #part do
        if matches(at) then
          if fn == "STRING_INCLUDES_POSITION" then return true end
          return at
        end
      end
    end
    if fn == "STRING_INCLUDES_POSITION" then return false end
    return -1
  end
  if string.sub(fn, 1, 7) == "STRING_" then
    local names = {STRING_LENGTH="length", STRING_SUBSTRING="substring",
      STRING_CONTAINS="contains", STRING_STARTS_WITH="startsWith", STRING_ENDS_WITH="endsWith",
      STRING_REPLACE="replace", STRING_SPLIT="split", STRING_TRIM="trim"}
    local value = require("std.string")[names[fn]].f(unpack(__args))
    if fn == "STRING_SPLIT" then
      local result = {[__dealCarrierKeys.a]=true, [__dealCarrierKeys.n]=#value,
        [__dealCarrierKeys.elementDescriptor]="string"}
      for i = 1, #value do result[i] = value[i] end
      return result
    end
    return value
  end
  if fn == "TABLE_KEYS" then
    -- The string keys of the table value: a module namespace's declared
    -- export order, or the shared table carrier's recorded insertion
    -- order followed by the string keys the carrier's order never saw.
    -- A plain host table is the table value too (the deployed matcher's
    -- table row admits it, and the Lua value mapping calls it the
    -- table), so its string keys are the keys, in Lua iteration order:
    -- no keyless `#nil` failure and no private carrier mark in the
    -- result.
    local t = __args[1]
    local ns = __nsSurfaces[t]
    local order = ns ~= nil and ns.order or __tableKeyList(t)
    local keys = {[__dealCarrierKeys.a] = true, [__dealCarrierKeys.n] = #order, [__dealCarrierKeys.elementDescriptor] = "string"}
    for i = 1, #order do keys[i] = order[i] end
    return keys
  elseif fn == "JSON_PARSE" then
    -- The deployed scanner owns grammar, decoded-key uniqueness, byte
    -- offsets and numeric conversion. Re-render its closed arm through
    -- this artifact's authority so the invoking op retains origin/frames.
    local ok, value = pcall(require("deal.json").scan, __args[1], nil, nil, nil, __NULL)
    if not ok then
      if type(value) == "table" and type(value.arm) == "table" then
        __sfail(value.arm.id, value.arm.values, value.expected, value.actual)
      end
      error(value, 0)
    end
    if value == __NULL then return nil end
    return value
  elseif fn == "JSON_STRINGIFY" then
    local function omitted(v)
      return v == __UNDEFINED or v == __MISSING or (__rtMissing ~= nil and v == __rtMissing)
        or type(v) == "function"
        or (type(v) == "table" and (v[__dealCarrierKeys.fn] ~= nil or v[__dealCarrierKeys.kind] == "function"))
    end
    if omitted(__args[1]) then return __UNDEFINED end
    local out = {}
    local path = __args[2] or {}
    -- The pinned STDLIB_CALL(JSON_STRINGIFY) rejection: the
    -- JSON_STRINGIFY_UNSUPPORTED arm's own render — its pinned expected
    -- text (the serialized arm table's p field) and the closed builtin
    -- carrier-kind projection of the failing value. The failure site
    -- holds no token or text of its own.
    local function sfFail(v)
      local actual = __stdJsonKind(v)
      __sfail("JSON_STRINGIFY_UNSUPPORTED", {actual = actual},
        __arms.JSON_STRINGIFY_UNSUPPORTED.p, actual)
    end
    -- The walk family's closed cycle arm: a path-local container re-entry
    -- is a JSON_TO_ERROR failure with no parameters and no expected/actual
    -- (the needle's own fact selects the arm, never a token comparison).
    local function sfCycle()
      __sfail("JSON_TO_WALK_CYCLE", nil, nil, nil)
    end
    local sfValue
    local sfEmit
    -- Every numeric leaf has the same spelling, independent of slot marks
    -- or whether its binary64 value is mathematically integral.
    -- The walk is stack-safe: an explicit frame stack replaces the
    -- recursion, so a finite nested value has no Lua call-stack bound.
    local sfArrays
    local function sfBoundary(action)
      local ok, result, canonical = pcall(action)
      if ok then return result, canonical end
      if type(result) ~= "table" or not result.code then error(result, 0) end
      local array = sfArrays
      while array do
        local outer = __arm("ARRAY_ELEMENT_KIND", {oneBasedIndex=array.index}, origin,
          array.expected, __elemRefKind("ref", array.value))
        outer.cause = result.code == "E8003" and result.cause or result
        result, array = outer, array.parent
      end
      local failure = result
      while failure do failure.o = origin; failure = failure.cause end
      __ev(opKey, "FAILURE", kind, digest, parent, {}, nil, __errtext(result))
      error(result, 0)
    end
    local function sfPosition(desc, value, canonical)
      if desc == nil then return nil end
      return sfBoundary(function()
        while string.sub(desc, 1, 9) == "nullable(" or string.sub(desc, 1, 14) == "undefinedable("
            or string.sub(desc, 1, 22) == "nullableundefinedable(" do
          local n = string.sub(desc, 1, 8) == "nullable"
          local u = string.find(desc, "undefinedable", 1, true) ~= nil
          if n and (value == nil or value == __NULL or value == __rtNull)
              or u and (value == __UNDEFINED or value == __MISSING or value == __rtMissing) then return nil end
          desc = string.sub(desc, string.find(desc, "(", 1, true) + 1, -2)
          if canonical then
            local prefix = string.sub(canonical, 1, 2) == "?!" and 2 or 1
            canonical = string.sub(canonical, prefix + 1)
          end
        end
        if string.sub(desc, 1, 1) == "@" or desc == "Error" then
          local carried = type(value) == "table" and (value[__dealCarrierKeys.id] or value[__dealCarrierKeys.classname]
            or value[__dealCarrierKeys.d] and "Error")
          if carried ~= desc then __bcheckLeaf(desc, "ref", value, canonical, false) end
        elseif string.sub(desc, 1, 6) == "array(" then
          local inner = string.sub(desc, 7, -2)
          if type(value) ~= "table" or not value[__dealCarrierKeys.a]
              or value[__dealCarrierKeys.elementDescriptor] ~= nil
                and value[__dealCarrierKeys.elementDescriptor] ~= __canonDesc(inner) then
            __bcheckLeaf(desc, "ref", value, canonical, false)
          end
          return inner, canonical and string.sub(canonical, 2, -2) or nil
        elseif desc == "record" or desc == "record[string]" then
          local stored = type(value)=="table" and rawget(value,__dealCarrierKeys.recordDescriptor) or nil
          if stored ~= nil and stored ~= (desc=="record[string]" and "string" or "unknown") then
            error(__arm("TYPED_BOUNDARY_KIND", {kind="table"}, "-", "table", "table"), 0)
          end
          if __typedBoundaryKind("ref", value) ~= "table" then
            error(__arm("TYPED_BOUNDARY_KIND", {kind="table"}, "-", "table", __typedBoundaryKind("ref", value)), 0)
          end
        elseif desc ~= "unknown" then __bcheckLeaf(desc, "ref", value, canonical, false) end
      end)
    end
    local function sfRuntimeDescriptor(text)
      local ast = require("deal.runtime").parse_canonical_descriptor(text)
      if not ast then error("JSON class field has no canonical descriptor", 0) end
      local pending, parts = {ast}, {}
      while #pending > 0 do
        local node = table.remove(pending)
        if type(node) == "string" then parts[#parts + 1] = node
        elseif node.kind == "primitive" then parts[#parts + 1] = node.name
        elseif node.kind == "class" then parts[#parts + 1] = node.name
        elseif node.kind == "array" then
          parts[#parts + 1] = "array("
          pending[#pending + 1] = ")"; pending[#pending + 1] = node.element
        elseif node.kind == "nullable" then
          parts[#parts + 1] = node.admitsNull and (node.admitsUndefined and "nullableundefinedable(" or "nullable(")
            or "undefinedable("
          pending[#pending + 1] = ")"; pending[#pending + 1] = node.inner
        elseif node.kind == "function" then
          parts[#parts + 1] = "function("
          pending[#pending + 1] = ")"; pending[#pending + 1] = node.ret
          pending[#pending + 1] = ";"
          for i = #node.params, 1, -1 do
            pending[#pending + 1] = node.params[i]
            if i > 1 then pending[#pending + 1] = "," end
          end
        else error("JSON class field has no canonical descriptor", 0) end
      end
      return table.concat(parts)
    end
    sfEmit = function(frames, v, isNumber, descriptor, canonical)
      local elementDescriptor, elementCanonical = sfPosition(descriptor, v, canonical)
      if v == nil or v == __NULL or v == __rtNull or omitted(v) then out[#out + 1] = "null"; return end
      local t = type(v)
      if t == "boolean" then
        out[#out + 1] = (v and "true" or "false")
        return
      end
      if t == "number" then
        if v ~= v or v == math.huge or v == -math.huge then out[#out + 1] = "null"; return end
        if v == 0 then out[#out + 1] = "0"; return end
        out[#out + 1] = __sfNumText(v)
        return
      end
      if t == "string" then
        -- Reject malformed transport before the walk publishes output.
        -- Legal lone units pass and __jsonEscape writes their lossless
        -- \\uXXXX spellings, rather than emitting surrogate bytes as JSON.
        if not __jsonValidUtf8(v) then sfFail(v) end
        out[#out + 1] = __jsonEscape(v); return
      end
      if t == "table" then
        if v[__dealCarrierKeys.jn] then
          if v.d ~= v.d or v.d == math.huge or v.d == -math.huge then out[#out + 1] = "null"; return end
          if v.d == 0 then out[#out + 1] = "0"; return end
          out[#out + 1] = __sfNumText(v.d)
          return
        end
        if v[__dealCarrierKeys.c] or v[__dealCarrierKeys.d] or v[__dealCarrierKeys.kind] == "class" then
          local identity = v[__dealCarrierKeys.id] or v[__dealCarrierKeys.classname]
          if v[__dealCarrierKeys.d] then identity = "Error" end
          local order = v[__dealCarrierKeys.classOrder] or __factories.__jsonClassOrder[identity]
            or __dealCarrierKeys.classOrders[identity]
          if order == nil then sfFail(v); return end
          if path[v] then sfCycle(); return end
          path[v] = true
          out[#out + 1] = "{"
          local carriedPlan = rawget(v, __dealCarrierKeys.classPlan)
          local plan = carriedPlan or __factories.__boundaryPlans[identity]
          if carriedPlan and v[__dealCarrierKeys.kind] == "class" then
            if type(carriedPlan) ~= "table" then error("JSON class field plan/order mismatch", 0) end
            local count = 0
            for key in next, carriedPlan do
              if type(key) ~= "number" or key < 1 or key % 1 ~= 0 or key > #order then
                error("JSON class field plan/order mismatch", 0)
              end
              count = count + 1
            end
            if count ~= #order then error("JSON class field plan/order mismatch", 0) end
            plan = {}
            local names = {}
            for i = 1, #order do
              local field = rawget(carriedPlan, i)
              if type(field) ~= "table" then error("JSON class field plan/order mismatch", 0) end
              local name, descriptor, optional = rawget(field, "name"), rawget(field, "descriptor"), rawget(field, "optional")
              if type(name) ~= "string" or name ~= rawget(order, i) or names[name]
                  or type(descriptor) ~= "string" or type(optional) ~= "boolean" then
                error("JSON class field plan/order mismatch", 0)
              end
              names[name] = true
              plan[i] = {name=name, descriptor=sfRuntimeDescriptor(descriptor),
                canonical=descriptor, required=not optional}
            end
          end
          if identity == "Error" then plan = {{name="name",descriptor="string",required=true},
            {name="message",descriptor="string",required=true}} end
          if not plan or #plan ~= #order then error("JSON class value has no exact field plan", 0) end
          frames[#frames + 1] = {kind = "class", value = v, order = order, plan = plan,
            index = 1, sorted = true, arrays = sfArrays}
          return
        end
        if v[__dealCarrierKeys.a] then
          if path[v] then sfCycle(); return end
          path[v] = true
          out[#out + 1] = "["
          local marks = v[__dealCarrierKeys.nK]
          if type(marks) ~= "table" then marks = nil end
          frames[#frames + 1] = {kind = "array", value = v, index = 1, marks = marks,
            descriptor = elementDescriptor, canonical = elementCanonical, arrays = sfArrays}
          return
        end
        local ns = __nsSurfaces[v]
        if ns ~= nil then
          if path[v] then sfCycle(); return end
          path[v] = true
          out[#out + 1] = "{"
          frames[#frames + 1] = {kind = "namespace", value = v, order = ns.order, index = 1, arrays = sfArrays}
          return
        end
        if v[__dealCarrierKeys.t] ~= nil or v[__dealCarrierKeys.keys] ~= nil
            or v[__dealCarrierKeys.order] ~= nil or v[__dealCarrierKeys.nK] ~= nil then
          if path[v] then sfCycle(); return end
          path[v] = true
          out[#out + 1] = "{"
          -- The object key selection uses the deployed JSON encoder's metadata:
          -- the recorded insertion order first, then the remaining string
          -- keys, then the presence map's present keys the order list does
          -- not name. The presence map is the present-key authority for an
          -- object carrier: the JSON_PARSE graph records a present null
          -- member as a presence/order key with no stored value, so the
          -- member stays a JSON null and a raw nil outside a recorded
          -- present key stays the missing value (the array and
          -- inferred-frame rule).
          local keys = {}
          local seen = {}
          local presence = v[__dealCarrierKeys.keys]
          if type(presence) ~= "table" then presence = nil end
          local order = v[__dealCarrierKeys.order]
          if type(order) == "table" then
            for i = 1, #order do
              local k = order[i]
              if type(k) == "string" and not seen[k]
                  and (v[k] ~= nil or (presence ~= nil and presence[k] == true)) then
                keys[#keys + 1] = k
                seen[k] = true
              end
            end
          end
          for k, _ in pairs(v) do
            if type(k) == "string" and not seen[k] then
              keys[#keys + 1] = k
              seen[k] = true
            end
          end
          if presence ~= nil then
            for k, present in pairs(presence) do
              if type(k) == "string" and present == true and not seen[k] then
                keys[#keys + 1] = k
                seen[k] = true
              end
            end
          end
          local marks = v[__dealCarrierKeys.nK]
          if type(marks) ~= "table" then marks = nil end
          frames[#frames + 1] = {kind = "table", value = v, order = keys,
            presence = presence, index = 1, marks = marks, arrays = sfArrays}
          return
        end
        -- The class instance is a table-carried value on the carrier-kind
        -- projection (the stringify member included), never its canonical
        -- identity: the marker is checked before the function arm (every
        -- class instance carries the field map __f).
        if v[__dealCarrierKeys.c] or v[__dealCarrierKeys.d] then sfFail(v); return end
        if v[__dealCarrierKeys.fn] ~= nil or v[__dealCarrierKeys.f] or v[__dealCarrierKeys.kind] == "function" then
          sfFail(v); return
        end
        -- The runtime-carried class instance and decoded async handle
        -- keep their closed carrier kinds in the deployed JSON encoder too:
        -- never an object over their private
        -- fields.
        if v[__dealCarrierKeys.kind] == "class" or v[__dealCarrierKeys.kind] == "async" then
          sfFail(v); return
        end
        -- A plain Lua table (the LuaJIT table representation the host
        -- side and the deployed JSON runtime produce) takes the
        -- shared object/array rules of docs/spec-v1.6.md §JSON encoding and the
        -- shipped encoder: the pure positive-integer-keyed form is the
        -- array (a missing slot is the closed missing arm at its own
        -- index), the pure string-keyed form the object with the
        -- recorded per-slot number marks, and every other key form is
        -- not JSON-shaped content. A DEAL table has string keys, so a
        -- numeric key outside the array form, a non-scalar key, and the
        -- mixed form only a host table can carry all render the closed
        -- JSON_STRINGIFY_UNSUPPORTED arm — never a coerced member name
        -- and never a duplicate JSON member ([1] beside "1"). This keeps
        -- the two realizations agreeing on a host table the ordinary
        -- DEAL boundaries already admitted.
        local maxIdx = 0
        local objectKey = false
        for k, _ in pairs(v) do
          if k == __dealCarrierKeys.recordDescriptor then
          elseif type(k) == "number" then
            if k < 1 or k ~= math.floor(k) then
              sfFail(v)
              return
            end
            if k > maxIdx then maxIdx = k end
          elseif type(k) == "string" then
            objectKey = true
          else
            sfFail(v)
            return
          end
        end
        if objectKey and maxIdx > 0 then sfFail(v); return end
        if maxIdx > 0 then
          if path[v] then sfCycle(); return end
          path[v] = true
          out[#out + 1] = "["
          local marks = v[__dealCarrierKeys.nK]
          if type(marks) ~= "table" then marks = nil end
          frames[#frames + 1] = {kind = "array", value = v, index = 1,
            maxIdx = maxIdx, marks = marks}
          return
        end
        if path[v] then sfCycle(); return end
        path[v] = true
        out[#out + 1] = "{"
        local keys = {}
        for k, _ in pairs(v) do
          if type(k) == "string" then
            keys[#keys + 1] = k
          end
        end
        local marks = v[__dealCarrierKeys.nK]
        if type(marks) ~= "table" then marks = nil end
        frames[#frames + 1] = {kind = "table", value = v, order = keys,
          index = 1, marks = marks}
        return
      end
      if t == "function" then sfFail(v); return end
      sfFail(v)
    end
    local function ownKeyOrder(keys)
      local ranks = {}
      for i = 1, #keys do ranks[keys[i]] = i end
      local function index(key)
        if key ~= "0" and not string.match(key, "^[1-9][0-9]*$") then return nil end
        local n = tonumber(key)
        if n ~= nil and n < 4294967295 then return n end
        return nil
      end
      table.sort(keys, function(a, b)
        local x, y = index(a), index(b)
        if x ~= nil then return y == nil or x < y end
        if y ~= nil then return false end
        return ranks[a] < ranks[b]
      end)
    end
    sfValue = function(v, isNumber)
      local frames = {}
      sfEmit(frames, v, isNumber)
      while #frames > 0 do
        local frame = frames[#frames]
        sfArrays = frame.arrays
        if frame.order ~= nil and not frame.sorted then
          ownKeyOrder(frame.order)
          frame.sorted = true
        end
        if frame.kind == "array" then
          local limit = frame.maxIdx
          if limit == nil then limit = frame.value[__dealCarrierKeys.n] end
          if frame.index > limit then
            out[#out + 1] = "]"
            path[frame.value] = nil
            frames[#frames] = nil
          else
            local i = frame.index
            frame.index = i + 1
            if i > 1 then out[#out + 1] = "," end
            local elem = frame.value[i]
            -- A raw nil slot is the internal missing (the deleted
            -- element model, exactly the read-side __arrayRead mapping);
            -- a present null is the __NULL marker. The deleted element is
            -- never serialized as JSON null.
            if elem == __NULL then elem = nil
            elseif elem == nil then elem = __UNDEFINED end
            if frame.descriptor then sfArrays = {index=i, expected=frame.canonical or __canonDesc(frame.descriptor),
              value=elem, parent=sfArrays} end
            sfEmit(frames, elem, frame.marks ~= nil and frame.marks[i] == true, frame.descriptor, frame.canonical)
          end
        elseif frame.kind == "class" then
          if frame.index > #frame.order then
            out[#out + 1] = "}"
            path[frame.value] = nil
            frames[#frames] = nil
          else
            local key = frame.order[frame.index]
            local field = frame.plan[frame.index]
            if field.name ~= key then error("JSON class field plan/order mismatch", 0) end
            frame.index = frame.index + 1
            local fields = frame.value[__dealCarrierKeys.f]
            local presence = frame.value[__dealCarrierKeys.p]
            local member
            if frame.value[__dealCarrierKeys.d] then
              if key == "message" then member = frame.value.m or frame.value.message
              else member = frame.value.name end
            elseif type(fields) == "table" then
              if type(presence) ~= "table" or presence[key] then
                member = fields[key]
                if member == nil and type(presence) == "table" and presence[key] then member = __NULL end
              end
            else member = frame.value[key] end
            if member == nil or member == __MISSING or member == __rtMissing then
              if field.required then sfBoundary(function()
                error(__arm("TYPED_BOUNDARY_KIND", {kind="class instance"}, origin, "class",
                  frame.value[__dealCarrierKeys.id] or frame.value[__dealCarrierKeys.classname] or "Error"), 0)
              end) end
            else sfPosition(field.descriptor, member, field.canonical) end
            if member ~= nil and member ~= __MISSING and not omitted(member) then
              if (frame.emitted or 0) > 0 then out[#out + 1] = "," end
              frame.emitted = (frame.emitted or 0) + 1
              out[#out + 1] = __jsonEscape(key)
              out[#out + 1] = ":"
              sfEmit(frames, member, false, field.descriptor, field.canonical)
            end
          end
        elseif frame.kind == "namespace" then
          if frame.index > #frame.order then
            out[#out + 1] = "}"
            path[frame.value] = nil
            frames[#frames] = nil
          else
            local i = frame.index
            frame.index = i + 1
            local k = frame.order[i]
            if not __jsonValidUtf8(k) then sfFail(k) end
            local member = __nsEntry(frame.value, frame.value[k])
            if not omitted(member) then
              if (frame.emitted or 0) > 0 then out[#out + 1] = "," end
              frame.emitted = (frame.emitted or 0) + 1
              out[#out + 1] = __jsonEscape(k)
              out[#out + 1] = ":"
            -- A module namespace surface's entry is projected through
            -- __nsEntry (a compiled module's ABI wrapper unwraps to its
            -- published value), so the walker rejects the module's own
            -- entries exactly like the oracle's and the JVM's value.
              sfEmit(frames, member, false)
            end
          end
        else
          if frame.index > #frame.order then
            out[#out + 1] = "}"
            path[frame.value] = nil
            frames[#frames] = nil
          else
            local i = frame.index
            frame.index = i + 1
            local k = frame.order[i]
            if not __jsonValidUtf8(k) then sfFail(k) end
            local element = frame.value[k]
            if rawget(frame.value,__dealCarrierKeys.recordDescriptor)=="string" then sfPosition("string",element,"string") end
            if not omitted(element) then
              if (frame.emitted or 0) > 0 then out[#out + 1] = "," end
              frame.emitted = (frame.emitted or 0) + 1
              out[#out + 1] = __jsonEscape(k)
              out[#out + 1] = ":"
            if element == nil and frame.presence ~= nil
                and frame.presence[k] == true then
              -- A recorded present null member: the JSON_PARSE graph
              -- keeps it as a presence/order key with no stored value.
              out[#out + 1] = "null"
            else
              sfEmit(frames, element, frame.marks ~= nil and frame.marks[k] == true)
            end
            end
          end
        end
      end
    end
    sfValue(__args[1], false)
    return table.concat(out)
  elseif fn == "MATH_FLOOR" then
    return math.floor(__args[1])
  elseif fn == "MATH_CEIL" then
    return math.ceil(__args[1])
  elseif fn == "MATH_SQRT" then
    return math.sqrt(__args[1])
  elseif fn == "MATH_ABS_NUMBER" then
    local v = __args[1]
    if v == 0 then return 0 end
    return math.abs(v)
  elseif fn == "MATH_POW" then
    local a, b = __args[1], __args[2]
    if b == 0 then return 1 end
    if b ~= b or a ~= a or (math.abs(a) == 1 and math.abs(b) == math.huge) then return 0/0 end
    return math.pow(a, b)
  elseif fn == "MATH_MIN" or fn == "MATH_MAX" then
    local a, b = __args[1], __args[2]
    if a ~= a then return a end
    if b ~= b then return b end
    if a == 0 and b == 0 then
      if fn == "MATH_MIN" then
        if 1/a < 0 or 1/b < 0 then return -0.0 end
        return 0
      end
      if 1/a > 0 or 1/b > 0 then return 0 end
      return -0.0
    end
    if fn == "MATH_MIN" then return math.min(a,b) end
    return math.max(a,b)
  elseif fn == "MATH_ROUND" then
    local v = __args[1]
    local base = math.floor(v)
    if v ~= v or v == base then return v end
    local result = base
    if v - base >= 0.5 then result = base + 1 end
    if result == 0 and v < 0 then return -0.0 end
    return result
  elseif fn == "ARRAY_IS_ARRAY" then
    local v = __args[1]
    return type(v) == "table" and rawget(v, __dealCarrierKeys.a) == true
  elseif fn == "NUMBER_IS_FINITE" then
    local v = __args[1]
    return type(v) == "number" and v == v and v ~= math.huge and v ~= -math.huge
  elseif fn == "NUMBER_IS_NAN" then
    local v = __args[1]
    return type(v) == "number" and v ~= v
  elseif fn == "TIME_NOW_MILLIS" then
    return os.time() * 1000
  end
  error("unknown stdlib call "..tostring(fn).." (producer defect)", 0)
end
-- The mode-gated console effect of the two cataloged console rows (M4):
-- the row invoker's single-effect write, shared by the direct
-- STDLIB_CALL arm and the cataloged callable. STDOUT always carries the
-- real effect bytes (plus, in trace mode, the protocol record on the
-- dedicated trace stream — the two never collide); the STDERR channel
-- shares the trace stream, so trace mode publishes only the protocol
-- record (the effect's exact scalar text plus its channel) and
-- production mode the exact effect bytes.
local function __consoleEffect(channel, text)
  text = require("deal.runtime").string_transport(text, true)
  if channel == "STDOUT" then
    io.write(text.."\\n")
    io.stdout:flush()
    if __traceMode then
      io.stderr:write("F|CONSOLE_WRITE|STDOUT|"..__esc(text).."\\n")
      io.stderr:flush()
    end
  else
    if __traceMode then
      io.stderr:write("F|CONSOLE_WRITE|STDERR|"..__esc(text).."\\n")
    else
      io.stderr:write(text.."\\n")
    end
    io.stderr:flush()
  end
end
-- The text projection of one console invocation: the argument texts in
-- declared order joined by one space (the direct arm's projection
-- verbatim); zero arguments project the empty string.
local function __consoleText(...)
  local n = select("#", ...)
  if n == 0 then return "" end
  local parts = {}
  for i = 1, n do parts[i] = tostring((select(i, ...))) end
  return table.concat(parts, " ")
end
-- The one row invoker of the closed catalog (M4): the single callable
-- realization per catalog row, shared by the direct STDLIB_CALL arm and
-- the cataloged callable (and by the dynamic dispatch's HOST sub-class,
-- which passes the invoking CALL op's own kind label). The two console
-- rows run the single-effect write through __consoleEffect; every
-- algorithmic row delegates to __stdlib (the row identity and the
-- invoking call's context travel through unchanged — one algorithm
-- authority, never two).
__factories.__jsonGeneric = function(value, path)
  return __stdlib("JSON_STRINGIFY", "JSON_STRINGIFY", "-", "-", "-", "-", value, path)
end

local function __jsonDecodeTarget(raw, descriptor, origin, plans, runtimeDescriptor, opKey, digest, parent)
  local stack = {{raw=raw,desc=descriptor,opened=false}}
  local function fail(armId, values, expected, actual, rejectedKey)
    local e = __arm(armId, values, origin, expected, actual)
    local path,depth,truncated="",0,false
    local function segment(key)
      depth=depth+1
      if depth>32 then truncated=true; return end
      local take=math.min(#key,128)
      if take<#key then
        while take>0 and string.byte(key,take+1)>=128 and string.byte(key,take+1)<192 do take=take-1 end
        truncated=true
      end
      key=string.sub(key,1,take)
      key=string.gsub(key,"~","~0")
      key=string.gsub(key,"/","~1")
      path=path.."/"..key
    end
    for i=2,#stack do
      local key=stack[i].key
      segment(type(key)=="number" and tostring(key-1) or key)
    end
    if rejectedKey~=nil then segment(rejectedKey) end
    e.jsonPath=path
    e.jsonPathDepth=tostring(depth)
    e.jsonPathTruncated=tostring(truncated)
    e.jsonMissingField=stack[#stack].missing and "true" or "false"
    __ev(opKey, "FAILURE", "JSON_PARSE", digest, parent, {}, nil, __errtext(e))
    error(e, 0)
  end
  local function planOf(name)
    if name == "Error" then return {classId="Error", fields={
      {name="name",desc="string",optional=false}, {name="message",desc="string",optional=false}}} end
    local plan = plans[name]
    if plan == nil then error("JSON decoding target has no exact class plan: "..name, 0) end
    return plan
  end
  local function mismatch(desc, value, missing)
    local expected = desc
    if string.sub(desc,1,6) == "array(" then expected="array"
    elseif desc == "record[string]" then expected="table"
    elseif string.sub(desc,1,1) == "@" or desc == "Error" then expected="class" end
    local text = expected == "class" and "class instance" or expected
    local actual = missing and "undefined" or __typedBoundaryKind("",value)
    fail("TYPED_BOUNDARY_KIND",{kind=text},expected,actual)
  end
  local completed
  while #stack > 0 do
    local frame = stack[#stack]
    if not frame.opened then
      frame.opened=true
      local desc,value=frame.desc,frame.raw
      local nullAllowed=false
      for _,prefix in ipairs({"nullable:","nullish:","undefinedable:"}) do
        if string.sub(desc,1,#prefix)==prefix then
          nullAllowed=prefix~="undefinedable:"
          desc=string.sub(desc,#prefix+1)
          break
        end
      end
      if frame.missing then mismatch(desc,value,true) end
      if value==__NULL then value=nil end
      if value==nil and (nullAllowed or desc=="null" or desc=="unknown") then frame.value=nil
      elseif string.sub(desc,1,1)=="@" or desc=="Error" then
        if type(value)~="table" or not value[__dealCarrierKeys.t] then mismatch(desc,value) end
        frame.plan=planOf(desc)
        local names={}
        for _,field in ipairs(frame.plan.fields) do names[field.name]=true end
        for _,key in ipairs(value[__dealCarrierKeys.order]) do
          if not names[key] then fail("CLASS_EXTRA_FIELD",{field=key,classId=desc},nil,nil,key) end
        end
        frame.children={}
        for _,field in ipairs(frame.plan.fields) do
          local present=value[__dealCarrierKeys.keys][field.name]==true
          if present or not field.optional then frame.children[#frame.children+1]={
            key=field.name,raw=value[field.name],desc=field.desc,missing=not present} end
        end
        frame.value={[__dealCarrierKeys.c]=true,[__dealCarrierKeys.id]=desc,[__dealCarrierKeys.f]={},[__dealCarrierKeys.p]={},
          [__dealCarrierKeys.classPlan]=__factories.__boundaryPlans[desc]}
      elseif type(value)=="table" and value[__dealCarrierKeys.a] and (desc=="unknown" or string.sub(desc,1,6)=="array(") then
        local element=desc=="unknown" and "unknown" or string.sub(desc,7,-2)
        frame.value={[__dealCarrierKeys.a]=true,[__dealCarrierKeys.n]=value[__dealCarrierKeys.n],
          [__dealCarrierKeys.elementDescriptor]=runtimeDescriptor(element),[__dealCarrierKeys.nK]={}}
        frame.children={}
        for i=1,value[__dealCarrierKeys.n] do frame.children[i]={key=i,raw=value[i],desc=element} end
      elseif type(value)=="table" and value[__dealCarrierKeys.t] and (desc=="unknown" or desc=="table" or desc=="record[string]") then
        local child=desc=="record[string]" and "string" or "unknown"
        frame.value={[__dealCarrierKeys.t]=true,[__dealCarrierKeys.keys]={},[__dealCarrierKeys.order]={},[__dealCarrierKeys.nK]={},[__dealCarrierKeys.recordDescriptor]=child}
        frame.children={}
        for _,key in ipairs(value[__dealCarrierKeys.order]) do frame.children[#frame.children+1]={key=key,raw=value[key],desc=child} end
      elseif desc=="unknown" or ((desc=="string" or desc=="number" or desc=="boolean") and desc==type(value))
          or (desc=="number" and type(value)=="table" and value[__dealCarrierKeys.jn]) then
        frame.value=value
      else mismatch(desc,value) end
      frame.index=1
    end
    if frame.children and frame.index<=#frame.children then
      local child=frame.children[frame.index]
      frame.index=frame.index+1
      stack[#stack+1]=child
    else
      completed=frame.value
      if frame.plan and frame.plan.classId=="Error" then
        completed={[__dealCarrierKeys.d]=true,name=completed[__dealCarrierKeys.f].name,m=completed[__dealCarrierKeys.f].message}
      end
      stack[#stack]=nil
      if #stack>0 then
        local parent=stack[#stack]
        if parent.plan then
          parent.value[__dealCarrierKeys.f][frame.key]=completed==nil and __NULL or completed
          parent.value[__dealCarrierKeys.p][frame.key]=true
        elseif parent.value[__dealCarrierKeys.t] then
          parent.value[frame.key]=completed
          __orderAdd(parent.value,frame.key)
        else parent.value[frame.key]=completed==nil and __NULL or completed end
      end
    end
  end
  return completed
end
local function __stdlibInvoke(kind, fn, opKey, digest, parent, origin, ...)
  if fn == "CONSOLE_LOG" then
    __consoleEffect("STDOUT", __consoleText(...))
    return __UNDEFINED
  elseif fn == "CONSOLE_ERROR" then
    __consoleEffect("STDERR", __consoleText(...))
    return __UNDEFINED
  end
  return __stdlib(kind, fn, opKey, digest, parent, origin, ...)
end
-- The memoized cataloged callable of one catalog row (M4): one carrier
-- per catalog row per module per program — {[__dealCarrierKeys.fn] = the row invoker,
-- __sig = the row's declared descriptor text, [__dealCarrierKeys.csig] = the row's
-- canonical spec text, [__dealCarrierKeys.fid] = nil, [__dealCarrierKeys.sid] = the row tag}, admissible by
-- the landed function row. Creation goes through this one accessor, so
-- a read before any surface population and the later whole-surface
-- population observe one callable object. The registry is chunk-global
-- (one program), exactly like the export-surface registry.
local function __stdlibEntry(module, name, sid, sig, csig)
  local key = module..string.char(1)..name
  local entry = __stdlibEntries[key]
  if entry == nil then
    entry = {[__dealCarrierKeys.fn] = function(kind, opKey, digest, parent, origin, ...)
        return __stdlibInvoke(kind, sid, opKey, digest, parent, origin, ...)
      end,
      [__dealCarrierKeys.sig] = sig, [__dealCarrierKeys.csig] = csig, [__dealCarrierKeys.fid] = nil, [__dealCarrierKeys.sid] = sid}
    __stdlibEntries[key] = entry
  end
  return entry
end
""";
}
