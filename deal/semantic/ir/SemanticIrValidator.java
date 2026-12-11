package deal.semantic.ir;

import deal.diagnostics.CompilerDiagnostic;
import deal.semantic.BindingsProductionValidator;
import deal.semantic.ClassConstructionValidator;
import deal.semantic.ClassRegistrationSeeds;
import deal.semantic.ControlFlowValidator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public final class SemanticIrValidator {

    private SemanticIrValidator() {
        // Static surface; no instances.
    }

    // =========================================================================
    // Pinned rule set (S6 enumeration order)
    // =========================================================================

    /** The R-COVERAGE rule: an uncovered reachable AST kind. */
    public static final String R_COVERAGE = "R-COVERAGE";

    /** The R-ENUM rule: an open or reserved enum value in a closed position. */
    public static final String R_ENUM = "R-ENUM";

    /** The R-CAPABILITY rule: a claimed capability without a required operation
     *  (an empty S4 evidence set is unsatisfiable by construction and is
     *  rejected — an empty-evidence capability is never valid IR). */
    public static final String R_CAPABILITY = "R-CAPABILITY";

    /** The R-POLICY-KIND rule: a failure policy not allowed for its selector/kind. */
    public static final String R_POLICY_KIND = "R-POLICY-KIND";

    public static final String R_BOUNDARY_TRIPLE = "R-BOUNDARY-TRIPLE";

    /** The R-ELIDED-PLACEMENT rule: ELIDED_BY_ADAPTER outside an adapter-over-async task. */
    public static final String R_ELIDED_PLACEMENT = "R-ELIDED-PLACEMENT";

    public static final String R_FUNCTION_BINDING = "R-FUNCTION-BINDING";

    /** The R-EXTERNAL-ENTRY rule: a SHARED_BODY ExternalFunction without a recorded EXTERNAL_ENTRY. */
    public static final String R_EXTERNAL_ENTRY = "R-EXTERNAL-ENTRY";

    /** The R-ALIAS-CYCLE rule: an alias-token cycle. */
    public static final String R_ALIAS_CYCLE = "R-ALIAS-CYCLE";

    /** The R-TOKEN-REUSE rule: a token consumed twice. */
    public static final String R_TOKEN_REUSE = "R-TOKEN-REUSE";

    /** The R-PRIVATE-STEP rule: a consumer-private semantic step. */
    public static final String R_PRIVATE_STEP = "R-PRIVATE-STEP";

    /** The R-RESERVED-NAME rule: a reserved selector or policy name. */
    public static final String R_RESERVED_NAME = "R-RESERVED-NAME";

    /** The R-DIGEST rule: a bad contract digest. */
    public static final String R_DIGEST = "R-DIGEST";

    /** The R-PROFILE rule: a profile/interface mismatch. */
    public static final String R_PROFILE = "R-PROFILE";

    /**
     * The R-IDENTITY-LINK rule: a carried link that disagrees with the
     * record it names. It covers a registry key that differs from the
     * contained record's own identity (a class-layout map key differing
     * from its layout's {@code classId}, a function map key differing
     * from its record's {@code functionId}, or a typed project map key
     * differing from the contained unit's {@code moduleId}), the
     * plan/publication links of the complete facts (the module-init plan
     * versus its produced {@code MODULE_INIT} operation, its init block
     * and its ordered resolved imports; an export-plan entry versus its
     * actual {@code EXPORT_PUBLISH} operation, its declared descriptor
     * and the carried own interface), and the project framing links of
     * the complete closure (the interface-index key versus its entry's
     * module identity, every closure module versus its implementation
     * index entry, a provider's closed classification versus the resolved
     * import's kind, and the supplied dependency order versus the
     * resolved implementation imports). The transport retains both sides
     * unchanged and admission rejects the disagreement; the projection
     * never selects a winner or repairs the record.
     */
    public static final String R_IDENTITY_LINK = "R-IDENTITY-LINK";

    /**
     * The closed rule set in the pinned order: the 14 S6 conditions
     * followed by the transport identity-link coherence check (registry
     * identities, the plan/publication links of the complete facts and
     * the project framing links of the complete closure).
     */
    public static final List<String> RULES = List.of(
        R_COVERAGE, R_ENUM, R_CAPABILITY, R_POLICY_KIND, R_BOUNDARY_TRIPLE,
        R_ELIDED_PLACEMENT, R_FUNCTION_BINDING, R_EXTERNAL_ENTRY, R_ALIAS_CYCLE,
        R_TOKEN_REUSE, R_PRIVATE_STEP, R_RESERVED_NAME, R_DIGEST, R_PROFILE,
        R_IDENTITY_LINK);

    /**
     * The only admitted unit profile name (S1): derived from the
     * single-profile owner {@link SemanticProfile#DEAL_V1_6_BINARY64}, never a
     * duplicated spelling. A carried profile that is not the owner's value
     * rejects; the owner itself is the closed set of supported semantic
     * modes.
     */
    public static final String ADMITTED_PROFILE = SemanticProfile.DEAL_V1_6_BINARY64.name();

    // =========================================================================
    // Comparison facts (validator contract Input)
    // =========================================================================

    /**
     * The lowering-context comparison facts (schema S6 validator contract
     * Input): the interface index digest, the semantic profile, and the
     * invocation's capability-registry hash. R-PROFILE compares the unit's
     * {@code interfaceHash} against {@code interfaceIndexDigest} and the
     * unit's {@code loweringContextHash} against
     * {@code LoweringContextHash.of(semanticProfile, capabilityRegistryHash)}
     * recomputed from these facts.
     *
     */
    public record ComparisonFacts(String interfaceIndexDigest, SemanticProfile semanticProfile,
                                  String capabilityRegistryHash) {

        public ComparisonFacts {
            Objects.requireNonNull(interfaceIndexDigest, "interfaceIndexDigest must not be null");
            Objects.requireNonNull(semanticProfile, "semanticProfile must not be null");
            Objects.requireNonNull(capabilityRegistryHash, "capabilityRegistryHash must not be null");
        }
    }

    // =========================================================================
    // Public surface
    // =========================================================================

    /**
     * Validates one unit on the typed record surface. Returns empty on
     * pass and exactly one E6005 diagnostic naming the first failing rule
     * on failure. No mutation; deterministic single pass.
     *
     * <p>The entrypoint composes the common-admission head
     * ({@link #validateUnitHead(LoweredModuleUnit, ComparisonFacts)}) with
     * the control-flow membership/exits owner and the bindings-production
     * owner, so the typed unit surface applies the same predicate set as the
     * text surface ({@link #validateText(String, ComparisonFacts)}): an
     * equivalent malformed fact yields the same first rule, message and
     * range on both. The production composition runs the head at its pinned
     * position instead — before {@code AddressChainProtocol}, the control
     * owner, bindings and class construction — and never applies one of those
     * owners a second time.</p>
     *
     * <p>Cross-unit obligations (a {@code SHARED_BODY}
     * {@code ExternalFunction} binding or an {@code externalEntryRef}
     * naming another module) and the class-construction owner's
     * interface/provider joins are checked at project level by
     * {@link #validate(ExecutableLoweredProject, ComparisonFacts)}: a
     * standalone unit carries no interface index, seeds or surrounding
     * modules, so its applicable predicates are the local ones and every
     * fact that requires that provider context — a {@code CLASS_NEW} under
     * an imported/declared default owner included — rejects with the first
     * E6005 at the referring subject instead of being approved unverified.
     * The provider context itself is never invented.</p>
     *
     */
    public static Optional<CompilerDiagnostic> validate(LoweredModuleUnit unit, ComparisonFacts facts) {
        Objects.requireNonNull(unit, "unit must not be null");
        Objects.requireNonNull(facts, "facts must not be null");
        return validateRawUnit(RawUnit.fromTyped(unit), facts, Map.of(), null);
    }

    /**
     * The common-admission head of one unit on the typed record surface:
     * the closed rule engine, the dynamic/layout correlations and the
     * module-init/export-plan publication links over the complete raw
     * facts, without the composed control-flow owner. This is the exact
     * element the production composition runs at its pinned position (the
     * common-admission head, then {@code AddressChainProtocol}, then the
     * control owner, then bindings and class construction); the typed and
     * text entrypoints add the control owner to it for surface parity.
     *
     */
    public static Optional<CompilerDiagnostic> validateUnitHead(LoweredModuleUnit unit,
                                                                ComparisonFacts facts) {
        Objects.requireNonNull(unit, "unit must not be null");
        Objects.requireNonNull(facts, "facts must not be null");
        return validateRawUnitHead(RawUnit.fromTyped(unit), facts, Map.of(), null);
    }

    /**
     * Validates a complete executable project on the typed record surface:
     * the project framing admission (module-map key/identity agreement, the
     * carried profile, index coverage and provider classification, required
     * in-project implementation providers and the dependency order of the
     * resolved imports), then every module in dependency (map insertion)
     * order with the common per-module composed sequence — the
     * common-admission head, the control-flow owner, the bindings-production
     * owner and the class-construction owner over the module's complete
     * materialized facts, with the shared-factory provider join accumulated
     * in the same order as the production lowering — plus the project
     * class-fact coherence and the cross-unit checks (R-EXTERNAL-ENTRY
     * resolution across the complete implementation closure). Returns empty
     * on pass and exactly one E6005 naming the first failing rule on
     * failure.
     *
     */
    public static Optional<CompilerDiagnostic> validate(ExecutableLoweredProject project,
                                                        ComparisonFacts facts) {
        Objects.requireNonNull(project, "project must not be null");
        Objects.requireNonNull(facts, "facts must not be null");
        Optional<CompilerDiagnostic> moduleKeys = checkProjectModuleKeys(project, facts);
        if (moduleKeys.isPresent()) {
            return moduleKeys;
        }
        return validateRawProject(List.copyOf(projectClosure(project).values()),
            project.interfaceIndex(), project.classSeeds(), project.entryModule().path(),
            project.semanticProfile().name(), facts);
    }

    /**
     * The typed project's module-map identity agreement: every map key
     * equals the contained module's own {@code moduleId} (the complete
     * closure is keyed by the identity its units carry). A disagreement is
     * retained by the typed record and rejects here, never repaired by a
     * projection; the text surface carries no separate key, so this check
     * belongs to the typed entrypoint.
     */
    private static Optional<CompilerDiagnostic> checkProjectModuleKeys(
            ExecutableLoweredProject project, ComparisonFacts facts) {
        for (Map.Entry<ModuleId, LoweredModuleUnit> entry
                : project.modules().entrySet()) {
            if (!entry.getKey().equals(entry.getValue().moduleId())) {
                RawUnit subject = RawUnit.fromTyped(entry.getValue());
                return fail(subject, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the project module-map key " + entry.getKey()
                        + " differs from the contained unit's moduleId "
                        + entry.getValue().moduleId()
                        + " (the transport retains both identities; admission"
                        + " never selects a winning identity or repairs the record)"));
            }
        }
        return Optional.empty();
    }

    /**
     * The common-admission head of a complete project on the typed record
     * surface: the head of every module in dependency order, plus the
     * project class facts, without the control-flow owner (which the
     * production composition runs per module at its declared position
     * after {@code AddressChainProtocol}).
     *
     */
    public static Optional<CompilerDiagnostic> validateProjectHead(
            ExecutableLoweredProject project, ComparisonFacts facts) {
        return validateProjectHead(project, facts, null, null);
    }

    /**
     * One production lowering's two admission stages over the same immutable
     * units. The unit head's projection is carried into the project stage: the
     * closure pass consumes the exact projection the standalone head admitted,
     * so a module's facts are projected once instead of once per stage.
     */
    public static final class ProjectHeadAdmission {
        private final ComparisonFacts facts;
        private final Set<LoweredModuleUnit> headChecked = Collections.newSetFromMap(new IdentityHashMap<>());
        /** The closure projection of the same units: built once, on the first project stage. */
        private Map<String, RawUnit> closure;

        public ProjectHeadAdmission(ComparisonFacts facts) {
            this.facts = Objects.requireNonNull(facts);
        }

        /**
         * Submit one head check for a unit the caller is about to lower: the
         * projection and the rule pass run on the caller's worker, and the
         * outcome is consumed through {@link #checkUnit} at the caller's own
         * position. Scheduling only — the same check, the same first failure
         * and the same head position.
         */
        public java.util.concurrent.Future<Optional<CompilerDiagnostic>> checkUnitAhead(
                LoweredModuleUnit unit, java.util.concurrent.ExecutorService workers) {
            Objects.requireNonNull(unit, "unit must not be null");
            if (workers == null) {
                return java.util.concurrent.CompletableFuture.completedFuture(checkUnit(unit));
            }
            return workers.submit(() -> {
                RawUnit raw = RawUnit.fromTyped(unit);
                return validateRawUnitHead(raw, facts, Map.of(), null);
            });
        }

        /** Preserve the standalone head's position before the other unit owners. */
        public Optional<CompilerDiagnostic> checkUnit(LoweredModuleUnit unit) {
            RawUnit raw = RawUnit.fromTyped(unit);
            var failure = validateRawUnitHead(raw, facts, Map.of(), null);
            if (failure.isEmpty()) {
                headChecked.add(unit);
                // The first admitted unit composes the closure projection of the
                // whole lowering: every projection it holds stays reachable for
                // the length of that lowering.
                if (closure == null) closure = RawUnit.closureProjections();
            }
            return failure;
        }

        /** The outcome of a head check a caller's worker already ran. */
        public Optional<CompilerDiagnostic> checkUnit(LoweredModuleUnit unit,
                java.util.concurrent.Future<Optional<CompilerDiagnostic>> ahead) {
            if (ahead == null) {
                return checkUnit(unit);
            }
            Optional<CompilerDiagnostic> failure;
            try {
                failure = ahead.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return checkUnit(unit);
            } catch (java.util.concurrent.ExecutionException failed) {
                Throwable cause = failed.getCause();
                if (cause instanceof RuntimeException runtime) throw runtime;
                if (cause instanceof Error error) throw error;
                throw new IllegalStateException(cause);
            }
            if (failure.isEmpty()) {
                headChecked.add(unit);
                if (closure == null) closure = RawUnit.closureProjections();
            }
            return failure;
        }

        /** Finish closure-dependent checks; the proof cannot escape this lowering. */
        public Optional<CompilerDiagnostic> finish(ExecutableLoweredProject project) {
            try {
                return validateProjectHead(project, facts, headChecked, closure);
            } finally {
                headChecked.clear();
                closure = null;
            }
        }
    }

    private static Optional<CompilerDiagnostic> validateProjectHead(ExecutableLoweredProject project,
            ComparisonFacts facts, Set<LoweredModuleUnit> headChecked,
            Map<String, RawUnit> retainedClosure) {
        Objects.requireNonNull(project, "project must not be null");
        Objects.requireNonNull(facts, "facts must not be null");
        Optional<CompilerDiagnostic> moduleKeys = checkProjectModuleKeys(project, facts);
        if (moduleKeys.isPresent()) return moduleKeys;
        Map<String, RawUnit> closure = new LinkedHashMap<>();
        for (LoweredModuleUnit unit : project.modules().values()) {
            RawUnit raw = retainedClosure == null ? null : retainedClosure.get(unit.moduleId().path());
            if (raw == null) raw = RawUnit.fromTyped(unit);
            closure.put(raw.modulePath(), raw);
        }
        List<RawUnit> units = List.copyOf(closure.values());
        Optional<CompilerDiagnostic> structure = checkProjectStructure(units,
            project.interfaceIndex(), project.entryModule().path(),
            project.semanticProfile().name(), facts);
        if (structure.isPresent()) {
            return structure;
        }
        // A unit whose head this lowering already ran is admitted over the
        // closure-dependent rules only: the head is position-pinned to the
        // unit's production, and running it again would traverse every op a
        // second time for facts it has already established.
        for (LoweredModuleUnit unit : project.modules().values()) {
            RawUnit raw = closure.get(unit.moduleId().path());
            boolean headEstablished = headChecked != null && headChecked.contains(unit);
            ExternalModuleInterface ownInterface = project.interfaceIndex().modules().get(unit.moduleId());
            Optional<CompilerDiagnostic> failure = headEstablished
                ? validateClosureHead(raw, facts, closure, ownInterface)
                : validateRawUnitHead(raw, facts, closure, ownInterface);
            if (failure.isPresent()) {
                return failure;
            }
        }
        return checkProjectClassFacts(project.interfaceIndex(), project.classSeeds(),
            units, project.entryModule().path(), facts);
    }

    /** The project's modules as their complete raw facts, in dependency order. */
    private static Map<String, RawUnit> projectClosure(ExecutableLoweredProject project) {
        Map<String, RawUnit> closure = new LinkedHashMap<>();
        for (LoweredModuleUnit unit : project.modules().values()) {
            RawUnit raw = RawUnit.fromTyped(unit);
            closure.put(raw.modulePath(), raw);
        }
        return closure;
    }

    /**
     * Validates canonical {@code deal.semantic-ir/2} text — a serialized
     * unit (the {@link #toUnitText(LoweredModuleUnit)} protocol) or a
     * serialized project ({@code {semanticProfile, entryModule, modules}})
     * — through the single parser with closed enum positions carried as
     * raw strings, running exactly the same closed rules over the same
     * complete facts as the typed surface.
     *
     */
    public static Optional<CompilerDiagnostic> validateText(String canonicalJson, ComparisonFacts facts) {
        Objects.requireNonNull(canonicalJson, "canonicalJson must not be null");
        Objects.requireNonNull(facts, "facts must not be null");
        CanonicalJson.Value value = ContractSnapshotCanonicalizer.parseValidationText(canonicalJson);
        if (!(value instanceof CanonicalJson.Obj obj)) {
            throw new SemanticIrTextDecodeException(
                "the top-level validation text must be an object, got "
                    + ContractSnapshotCanonicalizer.jsonKindName(value));
        }
        if (ContractSnapshotCanonicalizer.hasKey(obj, "modules")) {
            return validateProjectText(obj, facts);
        }
        if (ContractSnapshotCanonicalizer.hasKey(obj, "moduleId")) {
            return validateRawUnit(ContractSnapshotCanonicalizer.parseUnit(obj), facts,
                Map.of(), null);
        }
        throw new SemanticIrTextDecodeException(
            "the top-level validation text must be a unit (\"moduleId\") or a project "
                + "(\"modules\") object");
    }

    /**
     * Serializes a unit to its canonical validation text — the pinned
     * text-surface protocol consumed by {@link #validateText(String, ComparisonFacts)}.
     * The mapping flows through the single canonicalizer.
     *
     */
    public static String toUnitText(LoweredModuleUnit unit) {
        Objects.requireNonNull(unit, "unit must not be null");
        return CanonicalJson.serializeText(
            ContractSnapshotCanonicalizer.toJson(RawUnit.fromTyped(unit)));
    }

    /**
     * Serializes a project to its canonical validation text
     * ({@code {semanticProfile, entryModule, modules}}).
     *
     */
    public static String toProjectText(ExecutableLoweredProject project) {
        Objects.requireNonNull(project, "project must not be null");
        return CanonicalJson.serializeText(ContractSnapshotCanonicalizer.toJson(project));
    }

    private static Optional<CompilerDiagnostic> validateProjectText(CanonicalJson.Obj obj,
                                                                    ComparisonFacts facts) {
        ContractSnapshotCanonicalizer.ParsedProject project =
            ContractSnapshotCanonicalizer.parseProject(obj);
        return validateRawProject(project.modules(), project.interfaceIndex(),
            project.classSeeds(), project.entryModule(), project.semanticProfile(), facts);
    }

    /**
     * The project-framing admission both project surfaces share: the
     * carried profile and entry, the module-identity agreement of the
     * supplied closure with the carried interface index, the closed
     * classification of every provider entry, the presence of every
     * required in-project implementation provider and the dependency
     * order of the resolved imports. Nothing is repaired, inferred or
     * fabricated: a disagreement is the first E6005 and no module
     * silently disappears behind a skipped check.
     *
     * <p>The checks consume only the supplied records. Module keys and
     * contained identities stay separate facts (a map key that disagrees
     * with the contained module's own {@code moduleId} rejects), a
     * provider's classification is the carried index entry's kind — never
     * a class-id namespace, an alias spelling or a basename — and a
     * resolved import of kind IMPLEMENTATION requires the complete
     * closure to carry that module at an earlier dependency position.
     * Repeated references to one provider (repeated imports, repeated
     * constructions) are coherent facts, not duplicate allocations, and
     * never reject.</p>
     */
    private static Optional<CompilerDiagnostic> checkProjectStructure(
            List<RawUnit> units, ProjectInterfaceIndex interfaceIndex,
            String entryModule, String projectProfile, ComparisonFacts facts) {
        if (units.isEmpty()) {
            return Optional.empty();
        }
        RawUnit subject = null;
        for (RawUnit unit : units) {
            if (unit.modulePath().equals(entryModule)) {
                subject = unit;
                break;
            }
        }
        if (subject == null) {
            subject = units.get(0);
        }
        if (!ADMITTED_PROFILE.equals(projectProfile)
                || !projectProfile.equals(facts.semanticProfile().name())) {
            return fail(subject, facts, R_PROFILE, SemanticCapability.FOUNDATION_VALUES,
                origin(R_PROFILE, "project semanticProfile \"" + projectProfile
                    + "\" is not \"" + ADMITTED_PROFILE
                    + "\" (the supplied comparison profile is "
                    + facts.semanticProfile() + ")"));
        }
        for (RawUnit unit : units) {
            if (!projectProfile.equals(unit.semanticProfile())) {
                return fail(unit, facts, R_PROFILE, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_PROFILE, "module \"" + unit.modulePath()
                        + "\" carries semanticProfile \"" + unit.semanticProfile()
                        + "\", not the project's \"" + projectProfile + "\""));
            }
        }
        if (!entryModule.equals(subject.modulePath())) {
            return fail(units.get(0), facts, R_IDENTITY_LINK,
                SemanticCapability.FOUNDATION_VALUES,
                origin(R_IDENTITY_LINK, "the project entryModule \"" + entryModule
                    + "\" is not part of the supplied complete implementation"
                    + " closure"));
        }
        Map<String, Integer> positions = new LinkedHashMap<>();
        for (int i = 0; i < units.size(); i++) {
            RawUnit unit = units.get(i);
            if (positions.putIfAbsent(unit.modulePath(), i) != null) {
                return fail(unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the project carries module \""
                        + unit.modulePath() + "\" more than once: the module"
                        + " identity is the entry identity and one module never"
                        + " overwrites another"));
            }
        }
        for (Map.Entry<ModuleId, ExternalModuleInterface> entry
                : interfaceIndex.modules().entrySet()) {
            if (!entry.getKey().equals(entry.getValue().moduleId())) {
                return fail(subject, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the interface-index key " + entry.getKey()
                        + " differs from the contained entry's moduleId "
                        + entry.getValue().moduleId()
                        + " (the transport retains both identities; admission"
                        + " never selects a winning identity or repairs the record)"));
            }
        }
        for (RawUnit unit : units) {
            ExternalModuleInterface own =
                interfaceIndex.modules().get(new ModuleId(unit.modulePath()));
            if (own == null) {
                return fail(unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "module \"" + unit.modulePath()
                        + "\" has no interface-index entry: the index covers every"
                        + " module of the complete implementation closure, and no"
                        + " module silently disappears"));
            }
            if (own.kind() != ExternalModuleKind.IMPLEMENTATION) {
                return fail(unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "module \"" + unit.modulePath()
                        + "\" carries a unit in the complete implementation closure"
                        + " while its interface-index entry is classified "
                        + own.kind() + ": a closure unit is an implementation"
                        + " provider"));
            }
        }
        for (Map.Entry<ModuleId, ExternalModuleInterface> entry
                : interfaceIndex.modules().entrySet()) {
            if (entry.getValue().kind() == ExternalModuleKind.IMPLEMENTATION
                    && !positions.containsKey(entry.getKey().path())) {
                return fail(subject, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the interface index classifies "
                        + entry.getKey() + " as an implementation provider while"
                        + " the supplied complete closure carries no unit for it"
                        + " (a required in-project implementation provider is never"
                        + " silently absent)"));
            }
        }
        for (RawUnit unit : units) {
            int position = positions.get(unit.modulePath());
            ExternalModuleInterface own =
                interfaceIndex.modules().get(new ModuleId(unit.modulePath()));
            for (ResolvedImport importFact : own.imports()) {
                ExternalModuleInterface target =
                    interfaceIndex.modules().get(importFact.resolvedModuleId());
                if (target == null) {
                    return fail(unit, facts, R_IDENTITY_LINK,
                        SemanticCapability.FOUNDATION_VALUES,
                        origin(R_IDENTITY_LINK, "module \"" + unit.modulePath()
                            + "\" resolves import \"" + importFact.modulePath()
                            + "\" to " + importFact.resolvedModuleId()
                            + ", which has no interface-index entry: the index"
                            + " covers every provider of the closure"));
                }
                if (target.kind() != importFact.kind()) {
                    return fail(unit, facts, R_IDENTITY_LINK,
                        SemanticCapability.FOUNDATION_VALUES,
                        origin(R_IDENTITY_LINK, "module \"" + unit.modulePath()
                            + "\" resolves import \"" + importFact.modulePath()
                            + "\" as " + importFact.kind() + " while the provider's"
                            + " interface-index entry is classified " + target.kind()
                            + " (a provider carries exactly one closed"
                            + " classification)"));
                }
                if (importFact.kind() != ExternalModuleKind.IMPLEMENTATION) {
                    continue;
                }
                Integer targetPosition = positions.get(importFact.resolvedModuleId().path());
                if (targetPosition == null) {
                    return fail(unit, facts, R_IDENTITY_LINK,
                        SemanticCapability.FOUNDATION_VALUES,
                        origin(R_IDENTITY_LINK, "module \"" + unit.modulePath()
                            + "\" requires the in-project implementation provider "
                            + importFact.resolvedModuleId()
                            + ", which the supplied complete closure does not"
                            + " carry (a required implementation provider is never"
                            + " fabricated)"));
                }
                if (targetPosition >= position) {
                    return fail(unit, facts, R_IDENTITY_LINK,
                        SemanticCapability.FOUNDATION_VALUES,
                        origin(R_IDENTITY_LINK, "module \"" + unit.modulePath()
                            + "\" is supplied before its resolved import "
                            + importFact.resolvedModuleId()
                            + ": the complete closure is in dependency order"));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * The project-level coherence of the carried class facts both project
     * surfaces share (the complete-project admission contract): the carried
     * interface index is the index the invocation compared against — its
     * digest must equal the supplied {@link ComparisonFacts#interfaceIndexDigest()}
     * (every unit's {@code interfaceHash} already agrees with the supplied
     * digest through R-PROFILE) — and the carried class registration seeds
     * must agree with both that index and the modules' referring class
     * facts. The checks consume the transported records: nothing is
     * repaired, no class authority is derived from another one, and the
     * failure is one E6005 in the responsible class-validation rule family
     * with the referring operation's retained origin where the violation
     * names one.
     */
    private static Optional<CompilerDiagnostic> checkProjectClassFacts(
            ProjectInterfaceIndex interfaceIndex, ClassRegistrationSeeds classSeeds,
            List<RawUnit> units, String entryModule, ComparisonFacts facts) {
        RawUnit subject = null;
        for (RawUnit unit : units) {
            if (unit.modulePath().equals(entryModule)) {
                subject = unit;
                break;
            }
        }
        if (subject == null && !units.isEmpty()) {
            subject = units.get(0);
        }
        if (subject == null) {
            return Optional.empty();
        }
        String carriedDigest = interfaceIndex.interfaceIndexDigest();
        if (!facts.interfaceIndexDigest().equals(carriedDigest)) {
            return fail(subject, facts, R_PROFILE, SemanticCapability.FOUNDATION_VALUES,
                origin(R_PROFILE, "the carried interface index digest \"" + carriedDigest
                    + "\" differs from the supplied interface index digest \""
                    + facts.interfaceIndexDigest() + "\""));
        }
        Optional<String> incoherent =
            ClassConstructionValidator.checkProjectSeedCoherence(interfaceIndex, classSeeds);
        if (incoherent.isPresent()) {
            return fail(subject, facts, ClassConstructionValidator.CONSTRUCTION_COHERENCE,
                SemanticCapability.CLASSES,
                origin(ClassConstructionValidator.CONSTRUCTION_COHERENCE,
                    "the carried class registration seeds contradict the carried"
                        + " interface index: " + incoherent.get()));
        }
        Optional<ClassConstructionValidator.SeedModuleViolation> joined =
            ClassConstructionValidator.checkProjectSeedModuleCoherence(classSeeds, units);
        if (joined.isPresent()) {
            ClassConstructionValidator.SeedModuleViolation violation = joined.get();
            return fail(violation.referringOp(), violation.referringUnit(), facts,
                ClassConstructionValidator.CONSTRUCTION_COHERENCE,
                SemanticCapability.CLASSES,
                origin(ClassConstructionValidator.CONSTRUCTION_COHERENCE,
                    "the carried class registration seeds contradict the carried"
                        + " module class facts: " + violation.detail()));
        }
        return Optional.empty();
    }

    // =========================================================================
    // Rule engine
    // =========================================================================

    /**
     * The common admission of one complete raw unit: the common-admission
     * head below, the control-flow membership/exits owner and the
     * bindings-production owner over exactly the same raw facts. The typed
     * and text unit entrypoints
     * ({@link #validate(LoweredModuleUnit, ComparisonFacts)},
     * {@link #validateText(String, ComparisonFacts)}) compose this one
     * admission, so an equivalent malformed fact yields the same first
     * failure on both surfaces. The production composition runs the head
     * ({@link #validateUnitHead}/{@link #validateProjectHead}) at its
     * pinned position and then the typed owners after
     * {@code AddressChainProtocol}, never applying one a second time.
     *
     * <p>A standalone unit carries no provider context, so the
     * class-construction owner runs on the complete-project surfaces
     * ({@link #validateRawProject}) where the carried interface index,
     * seeds and surrounding modules supply the exact provider join; the
     * standalone surfaces instead reject every fact that requires that
     * context (a CLASS_NEW under an imported/declared default owner, a
     * SHARED_BODY external function of another module and an
     * externalEntryRef naming another module) through
     * {@link #checkStandaloneProviderContext}. A unit that carries no
     * such link admits on every surface.</p>
     */
    private static Optional<CompilerDiagnostic> validateRawUnit(RawUnit unit,
                                                                ComparisonFacts facts,
                                                                Map<String, RawUnit> closure,
                                                                ExternalModuleInterface ownInterface) {
        Optional<CompilerDiagnostic> failure =
            validateRawUnitHead(unit, facts, closure, ownInterface);
        if (failure.isPresent()) {
            return failure;
        }
        failure = ControlFlowValidator.validate(unit);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkBindings(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkStandaloneJsonTargets(unit, facts);
        if (failure.isPresent()) return failure;
        return checkStandaloneProviderContext(unit, facts);
    }

    private static Optional<CompilerDiagnostic> checkStandaloneJsonTargets(RawUnit unit,
            ComparisonFacts facts) {
        if (unit.ops().stream().noneMatch(op -> "JSON_PARSE".equals(op.kind()))) return Optional.empty();
        LoweredModuleUnit typed;
        try {
            typed = RawUnitMaterializer.materialize(unit);
        } catch (RawUnitMaterializer.Defect defect) {
            return materializationFailure(unit, facts, defect);
        }
        for (SemanticOp op : typed.ops()) {
            if (!(op.payload() instanceof KindPayload.JsonParsePayload parse)) continue;
            try {
                // Standalone admission has only owned layouts. Imported and
                // declaration-only plans require the complete project join.
                deal.semantic.JsonDecodingSemantics.requireSchema(parse.target(), typed.classLayouts());
            } catch (IllegalArgumentException defect) {
                RawOp subject = unit.ops().stream().filter(raw -> raw.opId().equals(op.opId())).findFirst().orElseThrow();
                return fail(subject, unit, facts, ClassConstructionValidator.JSON_LAYOUT_COHERENCE,
                    SemanticCapability.CLASSES,
                    origin(ClassConstructionValidator.JSON_LAYOUT_COHERENCE, "JSON_PARSE " + defect.getMessage()));
            }
        }
        return Optional.empty();
    }

    /**
     * The standalone surfaces' required-link rejection: without the
     * complete project closure a unit carries no provider context, so a
     * fact that needs one rejects with the first E6005 at the referring
     * subject instead of being admitted unverified:
     *
     * <ul>
     *   <li>a {@code SHARED_BODY} {@code ExternalFunction} naming another
     *       module (the callee unit's recorded {@code EXTERNAL_ENTRY} is
     *       the missing fact);</li>
     *   <li>a {@code CALL} {@code externalEntryRef} naming another module
     *       (the resolved {@code EXTERNAL_ENTRY} op is the missing
     *       fact);</li>
     *   <li>a {@code CLASS_NEW} under {@code SHARED_FACTORY} (the owner's
     *       factory facts), {@code HOST_DECLARATION}
     *       (the declaration class registration seeds).</li>
     * </ul>
     *
     * <p>No provider is inferred from a class-id namespace, an alias
     * spelling or a basename, and no fact is fabricated: the complete
     * project surfaces ({@link #validateRawProject}) resolve exactly
     * these links from the supplied closure. The check runs after the
     * composed local owners, so a unit whose local facts are malformed
     * still reports the local failure first.</p>
     */
    private static Optional<CompilerDiagnostic> checkStandaloneProviderContext(
            RawUnit unit, ComparisonFacts facts) {
        // The referring operation first where one exists: a CALL that names
        // another module's recorded EXTERNAL_ENTRY carries its own origin.
        for (RawOp op : unit.ops()) {
            if (enumByName(SemanticOpKind.class, op.kind()) != SemanticOpKind.CALL) {
                continue;
            }
            OpId ref = parseOptionalOpId(op.payload(), "externalEntryRef");
            if (ref != null && !ref.module().path().equals(unit.modulePath())) {
                return fail(op, unit, facts, R_EXTERNAL_ENTRY,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_EXTERNAL_ENTRY, "externalEntryRef " + ref
                        + " names a module outside the unit: standalone admission"
                        + " carries no implementation closure"));
            }
        }
        for (RawBinding binding : unit.bindings()) {
            if (!"externalFunction".equals(binding.shape())
                    || !"SHARED_BODY".equals(binding.executionOwner())
                    || binding.modulePath() == null
                    || unit.modulePath().equals(binding.modulePath())) {
                continue;
            }
            return fail((RawOp) null, unit, facts, R_EXTERNAL_ENTRY,
                SemanticCapability.FOUNDATION_VALUES,
                origin(R_EXTERNAL_ENTRY, "SHARED_BODY ExternalFunction export \""
                    + binding.exportName() + "\" names module \""
                    + binding.modulePath() + "\" outside the unit: standalone admission"
                    + " carries no implementation closure"));
        }
        for (RawOp op : unit.ops()) {
            if (enumByName(SemanticOpKind.class, op.kind())
                    != SemanticOpKind.CLASS_NEW) {
                continue;
            }
            String owner = stringPayloadField(op.payload(), "constructionProvider");
            if (!ConstructionProvider.SHARED_FACTORY.name().equals(owner)
                    && !ConstructionProvider.HOST_DECLARATION.name().equals(owner)
) {
                continue;
            }
            ClassId classId = classIdPayloadField(op.payload(), "classId");
            return fail(op, unit, facts,
                ClassConstructionValidator.CONSTRUCTION_COHERENCE,
                SemanticCapability.CLASSES,
                origin(ClassConstructionValidator.CONSTRUCTION_COHERENCE,
                    "CLASS_NEW " + op.opId() + " of "
                        + (classId == null ? "an imported class" : classId)
                        + " carries constructionProvider " + owner + ": standalone admission"
                        + " carries no provider context (the owner's factory facts and"
                        + " the declaration class registration seeds are supplied by"
                        + " the complete project closure)"));
        }
        return Optional.empty();
    }

    /**
     * The common admission of one complete raw project: every supplied
     * module in dependency order with the per-module composed sequence
     * (common-admission head, control-flow owner, bindings-production
     * owner, class-construction owner), each owner over the materialized
     * complete facts of that module, followed by the project class-fact
     * coherence. This is the same per-module sequence the production
     * composition runs, so the typed project surface and the project text
     * surface observe the same owners, messages and ranges as each other
     * and as the production chain; the provider join is assembled exactly
     * as the production lowering assembles it (each module's own interface
     * entry plus the accumulated shared-factory facts of the preceding
     * modules in dependency order).
     */
    private static Optional<CompilerDiagnostic> validateRawProject(List<RawUnit> units,
                                                                   ProjectInterfaceIndex interfaceIndex,
                                                                   ClassRegistrationSeeds classSeeds,
                                                                   String entryModule,
                                                                   String projectProfile,
                                                                   ComparisonFacts facts) {
        Optional<CompilerDiagnostic> structure = checkProjectStructure(units,
            interfaceIndex, entryModule, projectProfile, facts);
        if (structure.isPresent()) {
            return structure;
        }
        Map<String, RawUnit> closure = new LinkedHashMap<>();
        for (RawUnit unit : units) {
            closure.put(unit.modulePath(), unit);
        }
        Map<ClassId, SharedFactoryFacts> sharedFactories = new LinkedHashMap<>();
        Map<ClassFactoryId, SharedFactoryFacts> providerFactoryFacts =
            new LinkedHashMap<>();
        Map<ClassId, ClassRegistrationSeeds.ClassRegistration> declarationClasses =
            classSeeds.registrations();
        // Every owned class layout contributes a structural schema. Duplicate
        // identities are ambiguous regardless of comments or generated operations.
        // Materialization precedes admission to count later declarations too;
        // each malformed unit still reports its own first pinned defect.
        List<LoweredModuleUnit> materialized =
            new ArrayList<>(units.size());
        List<RawUnitMaterializer.Defect> materializationDefects =
            new ArrayList<>(units.size());
        Map<ClassId, List<ModuleId>> planDeclarations = new LinkedHashMap<>();
        for (RawUnit unit : units) {
            LoweredModuleUnit typed;
            try {
                typed = RawUnitMaterializer.materialize(unit);
                materializationDefects.add(null);
            } catch (RawUnitMaterializer.Defect defect) {
                typed = null;
                materializationDefects.add(defect);
            }
            materialized.add(typed);
            if (typed == null) {
                continue;
            }
            Map<ClassId, ClassLayout> declarations = typed.classLayouts();
            for (ClassId classId : declarations.keySet()) {
                planDeclarations.computeIfAbsent(classId,
                    key -> new ArrayList<>()).add(typed.moduleId());
            }
        }
        Set<ClassId> ambiguousJsonPlanClassIds = new LinkedHashSet<>();
        for (Map.Entry<ClassId, List<ModuleId>> entry : planDeclarations.entrySet()) {
            if (entry.getValue().size() > 1) {
                ambiguousJsonPlanClassIds.add(entry.getKey());
            }
        }
        ClassConstructionValidator.JsonSchemaContext dependencyLayouts =
            ClassConstructionValidator.JsonSchemaContext.forProject(interfaceIndex, classSeeds);
        for (int index = 0; index < units.size(); index++) {
            RawUnit unit = units.get(index);
            ExternalModuleInterface ownInterface =
                interfaceIndex.modules().get(new ModuleId(unit.modulePath()));
            Optional<CompilerDiagnostic> failure =
                validateRawUnitHead(unit, facts, closure, ownInterface);
            if (failure.isPresent()) {
                return failure;
            }
            failure = ControlFlowValidator.validate(unit);
            if (failure.isPresent()) {
                return failure;
            }
            LoweredModuleUnit typed = materialized.get(index);
            if (typed == null) {
                return materializationFailure(unit, facts,
                    materializationDefects.get(index));
            }
            failure = checkBindings(typed);
            if (failure.isPresent()) {
                return failure;
            }
            if (ownInterface != null) {
                failure = ClassConstructionValidator.validate(typed,
                    typed.bodyTable(), typed.classFactories(),
                    ownInterface, sharedFactories,
                    declarationClasses, providerFactoryFacts,
                    ambiguousJsonPlanClassIds, dependencyLayouts);
                if (failure.isPresent()) {
                    return failure;
                }
            }
            dependencyLayouts = dependencyLayouts.withUnit(typed);
            accumulateSharedFactoryFacts(ownInterface, typed, sharedFactories,
                providerFactoryFacts);
        }
        return checkProjectClassFacts(interfaceIndex, classSeeds, units, entryModule, facts);
    }

    /**
     * The bindings-production owner of one complete raw unit: the
     * materialized typed content (the exact inverse of the typed-to-raw
     * conversion), the transported block membership and the transported
     * parameter/import initialization facts. The owner's rules, messages
     * and ranges are unchanged, so a binding mutation cannot disappear in
     * a typed/raw projection.
     */
    private static Optional<CompilerDiagnostic> checkBindings(RawUnit unit,
                                                              ComparisonFacts facts) {
        LoweredModuleUnit typed;
        try {
            typed = RawUnitMaterializer.materialize(unit);
        } catch (RawUnitMaterializer.Defect defect) {
            return materializationFailure(unit, facts, defect);
        }
        return checkBindings(typed);
    }

    private static Optional<CompilerDiagnostic> checkBindings(LoweredModuleUnit unit) {
        return BindingsProductionValidator.validate(unit, unit.bodyTable(),
            unit.classBindingFacts());
    }

    /**
     * The fail-closed rejection of content that passed the transport framing
     * and the closed rule engine but is not a complete recognized shape: an
     * open or absent value in a closed payload position (R-ENUM, the closed
     * position rule). The failure carries the offending position and the
     * same first-failure ordering as the rest of the admission; no
     * executable or partial result is exposed.
     */
    private static Optional<CompilerDiagnostic> materializationFailure(
            RawUnit unit, ComparisonFacts facts, RawUnitMaterializer.Defect defect) {
        return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
            origin(R_ENUM, defect.subject() + ": " + defect.detail()));
    }

    /**
     * The production lowering's in-project shared-factory join over one
     * admitted module: the module's own interface class entries, its own
     * class layouts and its class-factory registry entries whose factory op
     * actually produces a value. Later modules in dependency order resolve
     * their imported constructions through exactly these facts.
     */
    private static void accumulateSharedFactoryFacts(ExternalModuleInterface ownInterface,
                                                     LoweredModuleUnit unit,
                                                     Map<ClassId, SharedFactoryFacts> accumulated,
                                                     Map<ClassFactoryId, SharedFactoryFacts> providerAccumulated) {
        if (ownInterface == null) {
            return;
        }
        for (ClassInterface classEntry : ownInterface.classes()) {
            ClassLayout layout = unit.classLayouts().get(classEntry.classId());
            if (layout == null) {
                continue;
            }
            OpId factoryOpId = unit.classFactories()
                .factoryFor(classEntry.constructionEntry());
            if (factoryOpId == null) {
                continue;
            }
            SemanticOp factoryOp = null;
            for (SemanticOp op : unit.ops()) {
                if (op.opId().equals(factoryOpId)) {
                    factoryOp = op;
                    break;
                }
            }
            if (factoryOp == null || !(factoryOp.result() instanceof ValueId result)) {
                continue;
            }
            SharedFactoryFacts facts = new SharedFactoryFacts(
                classEntry.classId(), classEntry, layout, factoryOpId, result);
            accumulated.put(classEntry.classId(), facts);
            // The exact declared occurrence's facts: the construction entry
            // is unique per declaration, so two declarations of one
            // canonical identity (a harness-synthesized pair) never
            // overwrite each other here.
            providerAccumulated.put(classEntry.constructionEntry(), facts);
        }
    }

    /**
     * The common-admission head of one complete raw unit: the closed rule
     * engine over the transported facts, then the applicable composed
     * predicates that precede the address-chain protocol — the dynamic
     * DEAL-body cell form, the layout-only class-declaration coverage and
     * the module-init/export-plan publication links — over exactly the
     * same facts. Both surfaces (the typed record surface through
     * {@link RawUnit#fromTyped(LoweredModuleUnit)} and the text surface
     * through
     * {@link ContractSnapshotCanonicalizer#parseUnit(CanonicalJson.Obj)})
     * feed this one composition. {@code closure} is the
     * project module map for cross-unit resolution (empty for unit-level
     * validation) and {@code ownInterface} is the carried own-module
     * interface entry when a project supplies it ({@code null} standalone).
     */
    private static Optional<CompilerDiagnostic> validateRawUnitHead(RawUnit unit,
                                                                    ComparisonFacts facts,
                                                                    Map<String, RawUnit> closure,
                                                                    ExternalModuleInterface ownInterface) {
        Optional<CompilerDiagnostic> failure = validateUnit(unit, facts, closure);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkStdlibSignatures(unit, facts);
        if (failure.isPresent()) return failure;
        failure = checkDynamicCellForms(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkClassDeclarationLayout(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        return checkPlans(unit, facts, ownInterface);
    }

    /** Only rules whose inputs differ from the successful unit head, in their original order. */
    private static Optional<CompilerDiagnostic> validateClosureHead(RawUnit unit, ComparisonFacts facts,
            Map<String, RawUnit> closure, ExternalModuleInterface ownInterface) {
        var failure = checkBoundaryTriple(unit, facts, closure);
        if (failure.isPresent()) return failure;
        failure = checkExternalEntry(unit, facts, closure);
        if (failure.isPresent()) return failure;
        return checkPlanInterface(unit, facts, ownInterface);
    }

    /** Closed algorithm signatures and operand wiring, shared by every admission surface. */
    private static Optional<CompilerDiagnostic> checkStdlibSignatures(RawUnit unit, ComparisonFacts facts) {
        for (RawOp op : unit.ops()) {
            if (!"STDLIB_CALL".equals(op.kind())) continue;
            StdlibFunctionId function = enumByName(StdlibFunctionId.class,
                optionalString(op.payload(), "function"));
            if (function == null) continue; // The closed enum rule owns this defect.
            var row = deal.semantic.StdlibFunctionCatalog.entries().stream()
                .filter(entry -> entry.function() == function).findFirst().orElseThrow();
            List<String> parameters = row.parameterDescriptors().stream()
                .map(RuntimeDescriptor::canonicalSpecText).toList();
            if (!function.name().equals(op.selector())
                    || !parameters.equals(op.operandTypes())
                    || !row.returnDescriptor().canonicalSpecText().equals(op.resultType())
                    || !ContractSnapshotCanonicalizer.payloadJson(new KindPayload.StdlibCallPayload(
                        function, op.operands(), SemanticCapability.STDLIB_SEMANTICS)).equals(op.payload())
                    || op.operands().size() != parameters.size()) {
                return fail(op, unit, facts, "STDLIB_SIGNATURE", SemanticCapability.STDLIB_SEMANTICS,
                    origin("STDLIB_SIGNATURE", function.name()
                        + " requires its declared parameter/result descriptors and ordered arguments"));
            }
        }
        return Optional.empty();
    }

    /**
     * Validates one raw unit against the closed rules in the pinned
     * order: the S6 rule enumeration order (outer), then op order within
     * each rule (inner), followed by the transport identity-link
     * coherence check. {@code closure} is the project module map for
     * cross-unit resolution (empty for unit-level validation).
     */
    private static Optional<CompilerDiagnostic> validateUnit(RawUnit unit, ComparisonFacts facts,
                                                             Map<String, RawUnit> closure) {
        Optional<CompilerDiagnostic> failure;
        failure = checkCoverage(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkEnum(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkCapability(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkPolicyKind(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkBoundaryTriple(unit, facts, closure);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkElidedPlacement(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkFunctionBinding(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkExternalEntry(unit, facts, closure);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkAliasCycle(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkTokenReuse(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkPrivateStep(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkReservedName(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkDigest(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        failure = checkProfile(unit, facts);
        if (failure.isPresent()) {
            return failure;
        }
        return checkIdentityLink(unit, facts);
    }

    /**
     * The R-IDENTITY-LINK coherence check, run over exactly the raw facts
     * both surfaces share: every own class-layout registry key equals the
     * contained layout's {@code classId}, and every function registry key
     * equals the contained record's {@code functionId}. A disagreement
     * survives transport and rejects here; it is never normalized,
     * discarded or repaired by the projection.
     */
    private static Optional<CompilerDiagnostic> checkIdentityLink(RawUnit unit,
                                                                  ComparisonFacts facts) {
        for (RawUnit.RawClassLayout entry : unit.classLayouts()) {
            if (!entry.key().equals(entry.layout().classId())) {
                return fail(unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "class-layout registry key " + entry.key()
                        + " differs from the contained layout classId "
                        + entry.layout().classId()
                        + " (the transport retains both identities; admission never "
                        + "selects a winning identity or repairs the record)"));
            }
        }
        for (RawUnit.RawFunction entry : unit.functions()) {
            if (!entry.key().equals(entry.functionId())) {
                return fail(unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "function registry key " + entry.key()
                        + " differs from the contained functionId " + entry.functionId()
                        + " (the transport retains both identities; admission never "
                        + "selects a winning identity or repairs the record)"));
            }
        }
        return Optional.empty();
    }

    private static Optional<CompilerDiagnostic> fail(RawUnit unit, ComparisonFacts facts,
                                                     String rule, SemanticCapability capability,
                                                     String origin) {
        return fail((RawOrigin) null, unit, facts, rule, capability, origin);
    }

    /**
     * The E6005 projection of one rule failure with the explicit failing
     * subject the rule identified (D3): the failure detail, rule, message,
     * and order are unchanged; only the carried range differs. A rule that
     * fails on an operation passes that operation, a conflict discovered
     * while processing a second operation passes the operation whose
     * processing detects the violation, and {@code null} — an aggregate or
     * genuinely originless failure — keeps the canonical empty-file
     * synthetic range. Diagnostic-only origin metadata never changes
     * whether or how the rule fails.
     */
    private static Optional<CompilerDiagnostic> fail(RawOrigin subject, RawUnit unit,
                                                     ComparisonFacts facts,
                                                     String rule, SemanticCapability capability,
                                                     String origin) {
        LoweringFailureDetail detail = new LoweringFailureDetail(unit.modulePath(), capability,
            rule, facts.semanticProfile(), LoweredModuleUnit.FORMAT_VERSION, origin);
        return Optional.of(FailureContractRegistry.e6005(detail,
            subject == null ? null : subject.diagnosticRange()));
    }

    /** The raw-operation tie: the subject's retained origin metadata. */
    private static Optional<CompilerDiagnostic> fail(RawOp subject, RawUnit unit,
                                                     ComparisonFacts facts,
                                                     String rule, SemanticCapability capability,
                                                     String origin) {
        return fail(subject == null ? null : subject.origin(), unit, facts, rule, capability,
            origin);
    }

    /**
     * The typed-surface tie of the same projection: the closed tie checks
     * run over the typed units, whose operations carry the produced
     * {@link SourceOrigin} directly.
     */
    private static Optional<CompilerDiagnostic> fail(SemanticOp subject, RawUnit unit,
                                                     ComparisonFacts facts,
                                                     String rule, SemanticCapability capability,
                                                     String origin) {
        return fail(RawOrigin.of(subject.origin()), unit, facts, rule, capability, origin);
    }

    private static String origin(String rule, String what) {
        return "SemanticIrValidator " + rule + " (" + what + ")";
    }

    // -- R-COVERAGE ------------------------------------------------------------

    /**
     * The layout-only class-declaration coverage correlation of the
     * complete facts (invariant 2): a unit that records the
     * {@code CLASS_DECLARATION} construct in its coverage but produced no
     * op of any mapped kind must still carry the class layout record that
     * evidences the declaration. The rule runs over exactly the raw facts
     * on both surfaces and on the unit and project paths; a transport
     * consumer never sees the typed-only postcheck.
     */
    private static Optional<CompilerDiagnostic> checkClassDeclarationLayout(RawUnit unit,
                                                                            ComparisonFacts facts) {
        boolean recorded = false;
        for (RawCoverage row : unit.coverage()) {
            if (ConstructKind.CLASS_DECLARATION.name().equals(row.construct())) {
                recorded = true;
                break;
            }
        }
        if (!recorded) {
            return Optional.empty();
        }
        Set<SemanticOpKind> mapped =
            new LinkedHashSet<>(ConstructKind.CLASS_DECLARATION.mappedOpKinds());
        for (RawOp op : unit.ops()) {
            SemanticOpKind kind = enumByName(SemanticOpKind.class, op.kind());
            if (kind != null && mapped.contains(kind)) {
                return Optional.empty();
            }
        }
        if (!unit.classLayouts().isEmpty()) {
            return Optional.empty();
        }
        return fail(unit, facts, R_COVERAGE, SemanticCapability.FOUNDATION_VALUES,
            origin(R_COVERAGE, "construct " + ConstructKind.CLASS_DECLARATION.name()
                + " recorded in constructCoverage with no produced op of any mapped kind "
                + "and no class layout record (a layout-only class must still have its "
                + "layout)"));
    }

    /**
     * The dynamic DEAL-body cell form correlation of the complete facts
     * (invariant 2): the recorded cell structure of a Dynamic callee
     * against the callee value's produced registration. The check runs
     * over exactly the raw facts on both surfaces and on the unit and
     * project paths; the form a projection could hide is the same content
     * the text surface carries.
     */
    private static Optional<CompilerDiagnostic> checkDynamicCellForms(RawUnit unit,
                                                                      ComparisonFacts facts) {
        Map<OpId, RawOp> opsById = new LinkedHashMap<>();
        for (RawOp op : unit.ops()) {
            opsById.put(op.opId(), op);
        }
        for (RawOp op : unit.ops()) {
            ValueId calleeValue;
            OpId cellOpId;
            SemanticOpKind kind = enumByName(SemanticOpKind.class, op.kind());
            if (kind == SemanticOpKind.CALL) {
                if (!isDynamicCallee(op)) {
                    continue;
                }
                CanonicalJson.Value boundary = payloadValue(op.payload(),
                    "dynamicReturnBoundary");
                if (!(boundary instanceof CanonicalJson.Obj record)) {
                    continue;
                }
                ValueId value = parseValueIdQuiet(calleeValueOf(op));
                if (value == null) {
                    continue; // R-ENUM owns the malformed callee identity.
                }
                calleeValue = value;
                cellOpId = parseRecordOpId(record, "dealBodyBoundaryOpId");
            } else if (kind == SemanticOpKind.ASYNC_START) {
                if (!isDynamicCallee(op)) {
                    continue;
                }
                CanonicalJson.Value ret = payloadValue(op.payload(),
                    "returnBoundaryOpId");
                if (!(ret instanceof CanonicalJson.Obj)) {
                    continue;
                }
                ValueId value = parseValueIdQuiet(calleeValueOf(op));
                if (value == null) {
                    continue; // R-ENUM owns the malformed callee identity.
                }
                calleeValue = value;
                cellOpId = parseOptionalOpId(op.payload(), "returnBoundaryOpId");
            } else {
                continue;
            }
            Optional<String> failure = dynamicCellFormFailure(unit, opsById, op, calleeValue,
                cellOpId);
            if (failure.isPresent()) {
                return fail(op, unit, facts, R_BOUNDARY_TRIPLE,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_BOUNDARY_TRIPLE, failure.get()));
            }
        }
        return Optional.empty();
    }

    /** The Dynamic callee identity object of a call/async-start payload, or {@code null}. */
    private static CanonicalJson.Obj calleeValueOf(RawOp invocation) {
        CanonicalJson.Value calleeValue = payloadValue(invocation.payload(), "callee");
        if (!(calleeValue instanceof CanonicalJson.Obj callee)) {
            return null;
        }
        CanonicalJson.Value idValue = payloadValue(callee, "callee");
        return idValue instanceof CanonicalJson.Obj idObj ? idObj : null;
    }

    private static ValueId parseValueIdQuiet(CanonicalJson.Obj idObj) {
        if (idObj == null) {
            return null;
        }
        try {
            return parseValueId(idObj);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The form correlation of one dynamic invocation's recorded cell: the
     * recorded structure against the callee value's produced registration.
     */
    private static Optional<String> dynamicCellFormFailure(RawUnit unit,
            Map<OpId, RawOp> opsById, RawOp invocation, ValueId calleeValue,
            OpId cellOpId) {
        RawOp cell = cellOpId == null ? null : opsById.get(cellOpId);
        if (cell == null || cell.parentOpId() == null) {
            return Optional.empty();
        }
        RawOp parent = opsById.get(cell.parentOpId());
        boolean parentIsReturn = parent != null
            && enumByName(SemanticOpKind.class, parent.kind()) == SemanticOpKind.RETURN;
        FunctionId returnedFunction = parentIsReturn
            ? parseFunctionIdQuiet(parent.payload(), "function") : null;
        OpId returnedBoundary = parentIsReturn
            ? parseOptionalOpId(parent.payload(), "returnBoundaryOpId") : null;
        boolean calleeOwned = parentIsReturn
            && returnedBoundary != null
            && returnedBoundary.equals(cellOpId)
            && returnedFunction != null
            && hasFunctionKey(unit, returnedFunction);
        RawBinding registration = bindingForAllocation(unit, calleeValue.id());
        String shape = registration == null ? null : registration.shape();
        boolean runtimeResolvedAdapter = registration != null && "adapter".equals(shape);
        String kindName = invocation.kind();
        if (shape == null || "dynamicFunctionValue".equals(shape)
                || runtimeResolvedAdapter) {
            return calleeOwned
                ? calleeOwnedFailure(kindName, invocation.opId(), cellOpId, returnedFunction,
                    calleeValue)
                : Optional.empty();
        }
        if ("loweredBody".equals(shape)) {
            OpId bodyReturnCell = bodyReturnCellOf(unit, opsById, registration.functionId());
            if (bodyReturnCell == null) {
                // A never-returning body: no RETURN-materialized cell
                // exists to record, so the call-owned record stands.
                return Optional.empty();
            }
            if (!calleeOwned) {
                return Optional.of("the " + kindName + " op "
                    + invocation.opId() + " records a call-owned DEAL-body cell "
                    + cellOpId + " while its callee value " + calleeValue
                    + " carries the same-walk loweredBody registration of function "
                    + registration.functionId().id() + ", whose own RETURN-materialized return"
                    + " cell " + bodyReturnCell + " is the callee-owned form's recorded"
                    + " cell");
            }
            if (!registration.functionId().equals(returnedFunction)) {
                return Optional.of("the " + kindName + " op "
                    + invocation.opId() + " records the return cell of function "
                    + returnedFunction.id() + " while its callee value " + calleeValue
                    + " carries the same-walk loweredBody registration of function "
                    + registration.functionId().id()
                    + " (the recorded cell must be the callee body's own cell)");
            }
            return Optional.empty();
        }
        return Optional.of("the " + kindName + " op " + invocation.opId()
            + " resolves its callee value " + calleeValue + " to the static class "
            + bindingShapeClassName(shape)
            + ": a Dynamic callee admits the producer rule's dynamic registration"
            + " or a same-walk loweredBody registration only (a statically"
            + " classified callee belongs to the Static/Indirect arms of the"
            + " closed call table)");
    }

    /**
     * The call-owned-form failure of a runtime-resolved callee whose recorded
     * cell is the callee-owned structure ({@code null} when the form agrees).
     */
    private static Optional<String> calleeOwnedFailure(String kindName, OpId invocationOpId,
            OpId cellOpId, FunctionId returnedFunction, ValueId calleeValue) {
        return Optional.of("the " + kindName + " op " + invocationOpId
            + " records a callee-owned DEAL-body cell " + cellOpId
            + " (parented to the RETURN of the lowered body " + returnedFunction
            + ") while its callee value " + calleeValue
            + " carries no same-walk loweredBody registration: a runtime-resolved"
            + " callee records the call-owned record cell (parented to an unattached"
            + " RETURN naming the invocation)");
    }

    /**
     * The {@code RETURN}-materialized return cell of one lowered body of the
     * unit, or {@code null} for a body whose walk produced no {@code RETURN}
     * (a never-returning body).
     */
    private static OpId bodyReturnCellOf(RawUnit unit, Map<OpId, RawOp> opsById,
                                         FunctionId function) {
        if (function == null || !hasFunctionKey(unit, function)) {
            return null;
        }
        for (RawOp op : opsById.values()) {
            if (enumByName(SemanticOpKind.class, op.kind()) == SemanticOpKind.RETURN
                    && function.equals(parseFunctionIdQuiet(op.payload(), "function"))
                    && payloadValue(op.payload(), "returnBoundaryOpId")
                        instanceof CanonicalJson.Obj) {
                return parseOptionalOpId(op.payload(), "returnBoundaryOpId");
            }
        }
        return null;
    }

    /** True iff the function is a registry key of the unit (the map identity). */
    private static boolean hasFunctionKey(RawUnit unit, FunctionId function) {
        for (RawUnit.RawFunction entry : unit.functions()) {
            if (entry.key().equals(function)) {
                return true;
            }
        }
        return false;
    }

    /** The binding registered under the allocation identity, or {@code null}. */
    private static RawBinding bindingForAllocation(RawUnit unit, long allocationId) {
        var matches = unit.registrations(allocationId);
        return matches.isEmpty() ? null : matches.getFirst();
    }

    private static FunctionId parseFunctionIdQuiet(CanonicalJson.Obj payload, String key) {
        CanonicalJson.Value value = payloadValue(payload, key);
        if (!(value instanceof CanonicalJson.Obj idObj)) {
            return null;
        }
        try {
            return ContractSnapshotCanonicalizer.parseFunctionId(idObj);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The typed binding variant spelling of one raw binding shape. */
    private static String bindingShapeClassName(String shape) {
        return switch (shape) {
            case "adapter" -> "AdapterBinding";
            case "hostFunction" -> "HostFunction";
            case "hostFunctionValue" -> "HostFunctionValue";
            case "externalFunction" -> "ExternalFunction";

            default -> shape;
        };
    }

    /**
     * The plan/publication links of the complete facts (invariant 5): the
     * module-init plan agrees with every produced {@code MODULE_INIT}
     * operation (its module, its init block and its ordered resolved
     * imports), and every export-plan entry names its actual
     * {@code EXPORT_PUBLISH} operation — same module, same name, same
     * declared descriptor. Duplicate entry names reject (the export name
     * is the entry identity), a foreign publication rejects, and an entry
     * naming a publication the own interface does not declare rejects when
     * a project supplies the interface entry. An empty plan stays a real,
     * explicit empty plan.
     */
    private static Optional<CompilerDiagnostic> checkPlans(RawUnit unit, ComparisonFacts facts,
                                                           ExternalModuleInterface ownInterface) {
        Set<String> exportNames = new LinkedHashSet<>();
        for (RawUnit.RawExportEntry entry : unit.exportPlan()) {
            if (!exportNames.add(entry.name())) {
                return fail(unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the export plan lists the export name \""
                        + entry.name() + "\" more than once (the export name is the entry"
                        + " identity)"));
            }
        }
        Map<OpId, RawOp> opsById = new LinkedHashMap<>();
        for (RawOp op : unit.ops()) {
            opsById.put(op.opId(), op);
        }
        for (RawUnit.RawExportEntry entry : unit.exportPlan()) {
            RawOp publish = opsById.get(entry.publishOpId());
            if (publish == null) {
                return fail(unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the export plan entry \"" + entry.name()
                        + "\" names publishing op " + entry.publishOpId()
                        + ", which is not a produced op of the unit"));
            }
            if (enumByName(SemanticOpKind.class, publish.kind())
                    != SemanticOpKind.EXPORT_PUBLISH) {
                return fail(publish, unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the export plan entry \"" + entry.name()
                        + "\" names op " + entry.publishOpId() + " of kind "
                        + publish.kind() + ", not an EXPORT_PUBLISH publication"));
            }
            String module = modulePathQuiet(publish.payload(), "module");
            if (!unit.modulePath().equals(module)) {
                return fail(publish, unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the export plan entry \"" + entry.name()
                        + "\" names a publication of module \"" + module
                        + "\" (a foreign publication; the unit is \"" + unit.modulePath()
                        + "\")"));
            }
            String name = optionalString(publish.payload(), "name");
            if (!entry.name().equals(name)) {
                return fail(publish, unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the export plan entry \"" + entry.name()
                        + "\" names a publication whose export name is \"" + name + "\""));
            }
            String descriptor = optionalString(publish.payload(), "descriptor");
            if (!entry.descriptor().equals(descriptor)) {
                return fail(publish, unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the export plan entry \"" + entry.name()
                        + "\" declares descriptor \"" + entry.descriptor()
                        + "\" while its publication declares \"" + descriptor + "\""));
            }
        }
        var interfaceFailure = checkPlanInterface(unit, facts, ownInterface);
        if (interfaceFailure.isPresent()) return interfaceFailure;
        for (RawOp op : unit.ops()) {
            if (enumByName(SemanticOpKind.class, op.kind()) != SemanticOpKind.MODULE_INIT) {
                continue;
            }
            String module = modulePathQuiet(op.payload(), "module");
            if (!unit.modulePath().equals(module)) {
                return fail(op, unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the MODULE_INIT op " + op.opId()
                        + " names module \"" + module + "\" while the unit is \""
                        + unit.modulePath() + "\""));
            }
            BlockId initBlock = parseBlockIdQuiet(op.payload(), "initBlock");
            if (!unit.moduleInit().initBlock().equals(initBlock)) {
                return fail(op, unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the module-init plan names init block "
                        + unit.moduleInit().initBlock() + " while the MODULE_INIT op "
                        + op.opId() + " runs block " + initBlock
                        + " (the plan and its initialization operation are one fact)"));
            }
            List<String> planImports = new ArrayList<>();
            for (ModuleId imported : unit.moduleInit().imports()) {
                planImports.add(imported.path());
            }
            List<String> opImports = new ArrayList<>();
            CanonicalJson.Value importsValue = payloadValue(op.payload(), "imports");
            if (importsValue instanceof CanonicalJson.Arr rows) {
                for (CanonicalJson.Value row : rows.items()) {
                    opImports.add(row instanceof CanonicalJson.Obj idObj
                        ? moduleIdPathQuiet(idObj) : null);
                }
            }
            if (!planImports.equals(opImports)) {
                return fail(op, unit, facts, R_IDENTITY_LINK,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the module-init plan's ordered resolved imports "
                        + planImports + " differ from the MODULE_INIT op " + op.opId()
                        + "'s ordered imports " + opImports));
            }
        }
        return Optional.empty();
    }

    private static Optional<CompilerDiagnostic> checkPlanInterface(RawUnit unit, ComparisonFacts facts,
            ExternalModuleInterface ownInterface) {
        if (ownInterface == null || unit.exportPlan().isEmpty()) return Optional.empty();
        Set<String> declared = new LinkedHashSet<>();
        for (ExportInterface export : ownInterface.exports()) declared.add(export.name());
        for (RawUnit.RawExportEntry entry : unit.exportPlan()) {
            if (!declared.contains(entry.name())) {
                return fail(unit, facts, R_IDENTITY_LINK, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_IDENTITY_LINK, "the export plan entry \"" + entry.name()
                        + "\" is not a declared export of the carried module interface"));
            }
        }
        return Optional.empty();
    }

    /** The module path of one payload module-identity position ({@code null} when malformed). */
    private static String modulePathQuiet(CanonicalJson.Obj payload, String key) {
        CanonicalJson.Value value = payloadValue(payload, key);
        return value instanceof CanonicalJson.Obj idObj ? moduleIdPathQuiet(idObj) : null;
    }

    private static String moduleIdPathQuiet(CanonicalJson.Obj idObj) {
        try {
            return ContractSnapshotCanonicalizer.parseModuleId(idObj).path();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static BlockId parseBlockIdQuiet(CanonicalJson.Obj payload, String key) {
        CanonicalJson.Value value = payloadValue(payload, key);
        if (!(value instanceof CanonicalJson.Obj idObj)) {
            return null;
        }
        try {
            return ContractSnapshotCanonicalizer.parseBlockId(idObj);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Optional<CompilerDiagnostic> checkCoverage(RawUnit unit, ComparisonFacts facts) {
        for (RawCoverage row : unit.coverage()) {
            ConstructKind construct = enumByName(ConstructKind.class, row.construct());
            if (construct == null) {
                // R-ENUM owns an out-of-set construct name.
                continue;
            }
            Set<SemanticOpKind> obligation = new LinkedHashSet<>();
            for (String kindName : row.opKinds()) {
                SemanticOpKind kind = enumByName(SemanticOpKind.class, kindName);
                if (kind != null) {
                    obligation.add(kind);
                }
            }
            boolean produced = false;
            for (RawOp op : unit.ops()) {
                SemanticOpKind kind = enumByName(SemanticOpKind.class, op.kind());
                if (kind != null && obligation.contains(kind)) {
                    produced = true;
                    break;
                }
            }
            if (!produced) {

                if (construct == ConstructKind.CLASS_DECLARATION) {
                    continue;
                }
                return fail(unit, facts, R_COVERAGE, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_COVERAGE, "construct " + row.construct()
                        + " recorded in constructCoverage with no produced op of any mapped kind"));
            }
        }
        return Optional.empty();
    }

    // -- R-ENUM ----------------------------------------------------------------

    private static Optional<CompilerDiagnostic> checkEnum(RawUnit unit, ComparisonFacts facts) {
        // Unit-level closed positions.
        for (String capability : unit.requiredCapabilities()) {
            if (enumByName(SemanticCapability.class, capability) == null) {
                return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_ENUM, "open value \"" + capability
                        + "\" in a closed SemanticCapability position"));
            }
        }
        for (RawCoverage row : unit.coverage()) {
            if (enumByName(ConstructKind.class, row.construct()) == null) {
                return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_ENUM, "open value \"" + row.construct()
                        + "\" in a closed ConstructKind position"));
            }
        }
        for (RawBinding binding : unit.bindings()) {
            Optional<CompilerDiagnostic> bindingFailure = checkBindingEnum(unit, facts, binding);
            if (bindingFailure.isPresent()) {
                return bindingFailure;
            }
        }
        // Unit-level class/function/export descriptor and default-owner
        // positions (the complete /2 companions).
        for (RawUnit.RawClassLayout entry : unit.classLayouts()) {
            for (RawUnit.RawFieldLayout field : entry.layout().fields()) {
                if (enumByName(ConstructionProvider.class, field.constructionProvider()) == null) {
                    return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "open value \"" + field.constructionProvider()
                            + "\" in a closed ConstructionProvider position"));
                }
                if (parseDataDescriptorQuiet(field.descriptor()) == null) {
                    return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "open value \"" + field.descriptor()
                            + "\" in a closed descriptor position"));
                }
            }
        }
        for (RawUnit.RawFunction function : unit.functions()) {
            if (parseDataDescriptorQuiet(function.descriptor()) == null) {
                return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_ENUM, "open value \"" + function.descriptor()
                        + "\" in a closed descriptor position"));
            }
        }
        for (RawUnit.RawExportEntry entry : unit.exportPlan()) {
            if (parseDataDescriptorQuiet(entry.descriptor()) == null) {
                return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_ENUM, "open value \"" + entry.descriptor()
                        + "\" in a closed descriptor position"));
            }
        }
        // Index producers once; preserve raw operation order and repeated value ids.
        var producers = new EnumProducerIndex(unit);
        for (RawOp op : unit.ops()) {
            Optional<CompilerDiagnostic> opFailure = checkOpEnum(unit, facts, op, producers);
            if (opFailure.isPresent()) {
                return opFailure;
            }
        }
        return Optional.empty();
    }

    private static Optional<CompilerDiagnostic> checkBindingEnum(RawUnit unit, ComparisonFacts facts,
                                                                 RawBinding binding) {
        Set<String> shapes = Set.of("loweredBody", "adapter", "hostFunction",
            "hostFunctionValue", "externalFunction",
            "dynamicFunctionValue");
        if (!shapes.contains(binding.shape())) {
            return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + binding.shape()
                    + "\" in a closed FunctionExecutionBinding shape position"));
        }
        if (binding.captureMode() != null
                && enumByName(CaptureMode.class, binding.captureMode()) == null) {
            return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + binding.captureMode()
                    + "\" in a closed CaptureMode position"));
        }
        if (binding.sourceRef() instanceof RawSourceRef.Unknown unknown) {
            return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + unknown.type()
                    + "\" in a closed AdaptSourceRef position"));
        }

        if ("dynamicFunctionValue".equals(binding.shape())
                && (binding.materializingBoundaryOpId() == null
                    || binding.descriptor() == null)) {
            return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "the dynamicFunctionValue binding " + binding.allocationId()
                    + " carries no producing op id and descriptor text (the closed shape "
                    + "position is the producing op plus the materialized descriptor)"));
        }
        if (binding.executionOwner() != null
                && enumByName(ExternalExecutionOwner.class, binding.executionOwner()) == null) {
            return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + binding.executionOwner()
                    + "\" in a closed ExternalExecutionOwner position"));
        }
        if (binding.descriptor() != null && parseDataDescriptorQuiet(binding.descriptor()) == null) {
            return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + binding.descriptor()
                    + "\" in a closed descriptor position"));
        }
        if (binding.sourceSignature() != null
                && parseDescriptorQuiet(binding.sourceSignature()) == null) {
            return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + binding.sourceSignature()
                    + "\" in a closed descriptor position"));
        }
        if (binding.targetSignature() != null
                && parseDescriptorQuiet(binding.targetSignature()) == null) {
            return fail(unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + binding.targetSignature()
                    + "\" in a closed descriptor position"));
        }
        return Optional.empty();
    }

    private static final class EnumProducerIndex {
        private record Producer(RawOp op, int position) {}
        private final Map<ValueId, List<Producer>> byValue = new HashMap<>();
        private final Map<OpId, Integer> firstPositions = new HashMap<>();

        EnumProducerIndex(RawUnit unit) {
            for (int i = 0; i < unit.ops().size(); i++) {
                RawOp op = unit.ops().get(i);
                firstPositions.putIfAbsent(op.opId(), i);
                if (op.resultValue() != null)
                    byValue.computeIfAbsent(op.resultValue(), ignored -> new ArrayList<>()).add(new Producer(op, i));
            }
        }

        List<RawOp> before(RawOp consumer, ValueId... values) {
            return candidates(firstPositions.get(consumer.opId()), values);
        }

        List<RawOp> candidates(int limit, ValueId... values) {
            var result = new ArrayList<Producer>();
            var seen = new HashSet<ValueId>();
            for (ValueId value : values) {
                if (value == null || !seen.add(value)) continue;
                for (Producer producer : byValue.getOrDefault(value, List.of())) {
                    if (producer.position() >= limit) break;
                    result.add(producer);
                }
            }
            result.sort(java.util.Comparator.comparingInt(Producer::position));
            return result.stream().map(Producer::op).toList();
        }
    }

    private static Optional<CompilerDiagnostic> checkOpEnum(RawUnit unit, ComparisonFacts facts,
                                                            RawOp op, EnumProducerIndex producers) {
        SemanticOpKind kind = enumByName(SemanticOpKind.class, op.kind());
        // Snapshot selector (a closed selector position).
        if (op.selector() != null) {
            if (kind == SemanticOpKind.UNARY) {
                if (enumByName(UnarySelector.class, op.selector()) == null) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "open value \"" + op.selector()
                            + "\" in a closed UnarySelector position"));
                }
            } else if (kind == SemanticOpKind.BINARY) {
                if (enumByName(BinarySelector.class, op.selector()) == null) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "open value \"" + op.selector()
                            + "\" in a closed BinarySelector position"));
                }
            } else if (kind == SemanticOpKind.STDLIB_CALL) {
                if (enumByName(StdlibFunctionId.class, op.selector()) == null
                        && !StdlibFunctionId.RESERVED_NAMES.contains(op.selector())) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "open value \"" + op.selector()
                            + "\" in a closed StdlibFunctionId position"));
                }
            } else if (kind != null) {
                return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_ENUM, "selector \"" + op.selector()
                        + "\" on a non-selector-carrying kind " + kind.name()));
            }
        }
        // Failure-policy positions (op-level and snapshot-level).
        if (policyOutOfSet(op.failurePolicy())) {
            return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + op.failurePolicy()
                    + "\" in a closed FailurePolicyId position"));
        }
        String snapshotPolicy = optionalString(op.snapshot(), "failurePolicy");
        if (snapshotPolicy != null && policyOutOfSet(snapshotPolicy)) {
            return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + snapshotPolicy
                    + "\" in a closed FailurePolicyId position"));
        }
        // Result type: descriptor text or closed internal sentinel.
        if (op.resultType() != null && parseResultType(op.resultType()) == null
                && enumByName(InternalResultType.class, op.resultType()) == null) {
            return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + op.resultType()
                    + "\" in a closed result-type position"));
        }
        // Operand descriptor texts.
        for (String operandType : op.operandTypes()) {
            if (parseDataDescriptorQuiet(operandType) == null) {
                return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_ENUM, "open value \"" + operandType
                        + "\" in a closed descriptor position"));
            }
        }
        // Result token closed positions (owner, link kinds along the chain).
        if (op.resultToken() != null) {
            Optional<String> tokenFailure = tokenEnumFailure(op.resultToken());
            if (tokenFailure.isPresent()) {
                return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_ENUM, "open value \"" + tokenFailure.get()
                        + "\" in a closed token position"));
            }
        }
        // Payload closed positions and descriptor texts.
        return checkPayloadEnum(unit, facts, op, producers);
    }

    /** An out-of-set non-reserved failure-policy name (reserved names dispatch to R-RESERVED-NAME). */
    private static boolean policyOutOfSet(String raw) {
        return enumByName(FailurePolicyId.class, raw) == null
            && !FailurePolicyId.RESERVED_NAMES.contains(raw);
    }

    /** Validates the closed enum positions along an alias token chain; returns the offending raw value. */
    private static Optional<String> tokenEnumFailure(AsyncTokenId token) {
        if (token instanceof AsyncTokenId.Alias alias) {
            if (enumByName(AsyncLinkKind.class, alias.linkKind().name()) == null) {
                return Optional.of(alias.linkKind().name());
            }
            return tokenEnumFailure(alias.referent());
        }
        if (token instanceof AsyncTokenId.Canonical canonical) {
            if (enumByName(AsyncTokenOwner.class, canonical.owner().name()) == null) {
                return Optional.of(canonical.owner().name());
            }
        }
        return Optional.empty();
    }

    /**
     * Walks the closed enum and descriptor positions of one kind payload
     * (the pinned {@link ContractSnapshotCanonicalizer#payloadJson} keys).
     */
    private static Optional<CompilerDiagnostic> checkPayloadEnum(RawUnit unit,
                                                                 ComparisonFacts facts,
                                                                 RawOp op, EnumProducerIndex producers) {
        CanonicalJson.Obj payload = op.payload();
        Optional<CompilerDiagnostic> failure;
        switch (op.kind()) {
            case "TABLE_NEW" -> {
                RuntimeDescriptor descriptor = parseDescriptorQuiet(op.resultType());
                if (!(descriptor instanceof RuntimeDescriptor.Table table))
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.CONTAINERS_AND_STRINGS,
                        origin(R_ENUM, "TABLE_NEW requires a Record result descriptor"));
                if (table == RuntimeDescriptor.Table.STRING
                        && payloadValue(payload, "entries") instanceof CanonicalJson.Arr entries) {
                    for (var row : entries.items()) {
                        if (!(row instanceof CanonicalJson.Obj entry)) continue;
                        ValueId value = parseValueIdQuiet(payloadValue(entry, "value") instanceof CanonicalJson.Obj id ? id : null);
                        RawOp producer = null;
                        for (RawOp candidate : producers.before(op, value)) {
                            if (value != null && value.equals(candidate.resultValue())) producer = candidate;
                        }
                        if (producer == null || !"string".equals(producer.resultType()))
                            return fail(op, unit, facts, R_ENUM, SemanticCapability.CONTAINERS_AND_STRINGS,
                                origin(R_ENUM, "String Record literal values require preceding string producers"));
                    }
                }
            }
            case "MEMBER_WRITE", "INDEX_WRITE" -> {
                String receiverKey = op.kind().equals("MEMBER_WRITE") ? "table" : "container";
                ValueId receiver = parseValueIdQuiet(payloadValue(payload, receiverKey) instanceof CanonicalJson.Obj id ? id : null);
                ValueId value = parseValueIdQuiet(payloadValue(payload, "value") instanceof CanonicalJson.Obj id ? id : null);
                String receiverType = null, valueType = null;
                for (RawOp producer : producers.before(op, receiver, value)) {
                    if (receiver != null && receiver.equals(producer.resultValue())) receiverType = producer.resultType();
                    if (value != null && value.equals(producer.resultValue())) valueType = producer.resultType();
                }
                if ("record[string]".equals(receiverType) && !"string".equals(valueType))
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.CONTAINERS_AND_STRINGS,
                        origin(R_ENUM, "String Record writes require string values"));
            }
            case "UNARY" -> {
                failure = checkSlotEnum(op, unit, facts, "selector", optionalString(payload, "selector"),
                    UnarySelector.class);
                if (failure.isPresent()) {
                    return failure;
                }
                if (op.operands().size() != 1 || op.operandTypes().size() != 1) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "UNARY requires exactly one typed operand"));
                }
                boolean operandFound = false;
                String producedType = null;
                for (RawOp producer : producers.before(op, op.operands().getFirst())) {
                    if (op.operands().getFirst().equals(producer.resultValue())) {
                        operandFound = true;
                        producedType = producer.resultType();
                    }
                }
                if (!operandFound) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "UNARY references an unproduced operand"));
                }
                String selector = optionalString(payload, "selector");
                String operandType = op.operandTypes().getFirst();
                RuntimeDescriptor operandDescriptor = parseDescriptorQuiet(operandType);
                RuntimeDescriptor nonNullish = operandDescriptor instanceof RuntimeDescriptor.Nullable n ? n.inner() : operandDescriptor;
                String resultType = "NON_NULLISH".equals(selector) && nonNullish != null ? nonNullish.canonicalSpecText()
                    : "NUMBER_NEG".equals(selector) ? "number"
                    : "TYPEOF".equals(selector) || "NUMBER_TO_STRING".equals(selector) ? "string" : "boolean";
                String requiredOperand = "BOOL_NOT".equals(selector) ? "boolean"
                    : "NUMBER_NEG".equals(selector) || "NUMBER_TO_STRING".equals(selector) ? "number" : null;
                if (!Objects.equals(producedType, operandType)
                        || requiredOperand != null && !requiredOperand.equals(operandType)
                        || !resultType.equals(op.resultType()) || op.resultValue() == null) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "UNARY operand/producer and selector result descriptors disagree"));
                }
                if (("IS_NULLISH".equals(selector) || "NON_NULLISH".equals(selector))
                        && operandDescriptor instanceof RuntimeDescriptor.Void) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "Nullish operations require a data operand"));
                }
                if ("NON_NULLISH".equals(selector)) {
                    RawOp owner = null, guard = null;
                    for (RawOp candidate : unit.ops()) {
                        if (candidate.opId().equals(op.parentOpId())) owner = candidate;
                    }
                    if (owner != null) {
                        ValueId condition = parseValueIdQuiet(payloadValue(owner.payload(), "condition") instanceof CanonicalJson.Obj obj ? obj : null);
                        for (RawOp candidate : unit.ops()) {
                            if (candidate.opId().equals(owner.opId())) break;
                            if (condition != null && condition.equals(candidate.resultValue())) guard = candidate;
                        }
                    }
                    List<OpId> guardBlock = guard == null || unit.bodyTable() == null ? List.of() : unit.bodyTable().blockOps()
                        .getOrDefault(unit.bodyTable().opBlocks().get(guard.opId()), List.of());
                    if (owner == null || !"BRANCH".equals(owner.kind())
                            || !"CONDITIONAL".equals(optionalString(owner.payload(), "selector"))
                            || unit.bodyTable() == null || unit.bodyTable().opBlocks().get(op.opId()) == null
                            || !Objects.equals(ContractSnapshotCanonicalizer.semanticIdJson(unit.bodyTable().opBlocks().get(op.opId())), payloadValue(owner.payload(), "alternateBlock"))
                            || guard == null || !"UNARY".equals(guard.kind())
                            || !"IS_NULLISH".equals(optionalString(guard.payload(), "selector"))
                            || guardBlock.indexOf(guard.opId()) < 0
                            || guardBlock.indexOf(owner.opId()) != guardBlock.indexOf(guard.opId()) + 1
                            || unit.bodyTable().blockOps().getOrDefault(
                                unit.bodyTable().opBlocks().get(op.opId()), List.of()).indexOf(op.opId()) != 0
                            || !guard.operands().equals(op.operands()) || !guard.operandTypes().equals(op.operandTypes())
                            || !Objects.equals(unit.bodyTable().opBlocks().get(guard.opId()), unit.bodyTable().opBlocks().get(owner.opId()))
                            || nonNullish instanceof RuntimeDescriptor.Null || nonNullish instanceof RuntimeDescriptor.Undefined) {
                        return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                            origin(R_ENUM, "NON_NULLISH requires its matching preceding IS_NULLISH guard and conditional alternate block"));
                    }
                }
                CanonicalJson.Value rawTarget = payloadValue(payload, "target");
                if (rawTarget != null && !(rawTarget instanceof CanonicalJson.Null)
                        && !(rawTarget instanceof CanonicalJson.Str)) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "UNARY target must be a descriptor string or null"));
                }
                if (!Objects.equals(op.selector(), optionalString(payload, "selector"))) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "UNARY payload and snapshot selectors disagree"));
                }
                String target = optionalString(payload, "target");
                boolean instanceofSelector = "INSTANCEOF".equals(optionalString(payload, "selector"));
                if (instanceofSelector ? !(parseDescriptorQuiet(target) instanceof RuntimeDescriptor.Class)
                        : target != null) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "INSTANCEOF requires a nominal class target; other unary selectors forbid targets"));
                }
            }
            case "HAS_FIELD" -> {
                CanonicalJson.Value rawKey = payloadValue(payload, "key");
                CanonicalJson.Value rawDynamic = payloadValue(payload, "dynamicKey");
                boolean hasKey = rawKey instanceof CanonicalJson.Str;
                boolean hasDynamic = rawDynamic instanceof CanonicalJson.Obj;
                ValueId receiver = parseValueIdQuiet(payloadValue(payload, "receiver")
                    instanceof CanonicalJson.Obj obj ? obj : null);
                ValueId dynamic = parseValueIdQuiet(rawDynamic instanceof CanonicalJson.Obj obj ? obj : null);
                if (hasKey == hasDynamic || receiver == null || hasDynamic && dynamic == null
                        || rawKey != null && !(rawKey instanceof CanonicalJson.Null) && !hasKey
                        || rawDynamic != null && !(rawDynamic instanceof CanonicalJson.Null) && !hasDynamic) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.CONTAINERS_AND_STRINGS,
                        origin(R_ENUM, "HAS_FIELD requires a receiver and exactly one static string or dynamic ValueId key"));
                }
                boolean receiverFound = false;
                boolean keyFound = !hasDynamic;
                for (RawOp producer : producers.before(op, receiver, dynamic)) {
                    receiverFound |= receiver.equals(producer.resultValue());
                    keyFound |= hasDynamic && dynamic.equals(producer.resultValue())
                        && "string".equals(producer.resultType());
                }
                if (!receiverFound || !keyFound) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.CONTAINERS_AND_STRINGS,
                        origin(R_ENUM, "HAS_FIELD references an unproduced receiver or non-string dynamic key"));
                }
            }
            case "BINARY" -> {
                failure = checkSlotEnum(op, unit, facts, "selector", optionalString(payload, "selector"),
                    BinarySelector.class);
                if (failure.isPresent()) {
                    return failure;
                }
                String side = optionalString(payload, "side");
                if (side != null) {
                    failure = checkSlotEnum(op, unit, facts, "side", side, NullableSide.class);
                    if (failure.isPresent()) {
                        return failure;
                    }
                }
                failure = checkSlotDescriptor(op, unit, facts, "innerDescriptor",
                    optionalString(payload, "innerDescriptor"));
                if (failure.isPresent()) {
                    return failure;
                }
            }
            case "ARRAY_ELEMENT_GET", "ARRAY_HAS" -> {
                ValueId receiver = parseValueIdQuiet(payloadValue(payload, "arrayValue") instanceof CanonicalJson.Obj obj ? obj : null);
                ValueId index = parseValueIdQuiet(payloadValue(payload, "index") instanceof CanonicalJson.Obj obj ? obj : null);
                RuntimeDescriptor.Array array = null;
                boolean indexReady = false;
                for (RawOp producer : producers.before(op, receiver, index)) {
                    if (receiver != null && receiver.equals(producer.resultValue())
                            && parseDescriptorQuiet(producer.resultType()) instanceof RuntimeDescriptor.Array found) array = found;
                    if (index != null && index.equals(producer.resultValue()) && "number".equals(producer.resultType())) indexReady = true;
                }
                boolean presence = op.kind().equals("ARRAY_HAS");
                if (array == null || !indexReady || !(presence ? "boolean" : array.element().canonicalSpecText()).equals(op.resultType())
                        || !List.of(receiver, index).equals(op.operands())
                        || !List.of(array.canonicalSpecText(), "number").equals(op.operandTypes()))
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.CONTAINERS_AND_STRINGS,
                        origin(R_ENUM, op.kind() + " requires preceding array/number operands and "
                            + (presence ? "a boolean result descriptor" : "its element result descriptor")));
            }
            case "ARRAY_JOIN" -> {
                ValueId receiver = parseValueIdQuiet(payloadValue(payload, "arrayValue") instanceof CanonicalJson.Obj obj ? obj : null);
                ValueId separator = parseValueIdQuiet(payloadValue(payload, "separator") instanceof CanonicalJson.Obj obj ? obj : null);
                boolean arrayReady = false, separatorReady = false;
                String arrayType = new RuntimeDescriptor.Array(RuntimeDescriptor.String.INSTANCE).canonicalSpecText();
                for (RawOp producer : producers.before(op, receiver, separator)) {
                    arrayReady |= receiver != null && receiver.equals(producer.resultValue()) && arrayType.equals(producer.resultType());
                    separatorReady |= separator != null && separator.equals(producer.resultValue()) && "string".equals(producer.resultType());
                }
                if (!arrayReady || !separatorReady || !"string".equals(op.resultType())
                        || !List.of(receiver, separator).equals(op.operands())
                        || !List.of(arrayType, "string").equals(op.operandTypes()))
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.CONTAINERS_AND_STRINGS,
                        origin(R_ENUM, "ARRAY_JOIN requires preceding string-array/string operands and a string result descriptor"));
            }
            case "ARRAY_SEARCH" -> {
                ValueId receiver = parseValueIdQuiet(payloadValue(payload, "arrayValue") instanceof CanonicalJson.Obj obj ? obj : null);
                ValueId value = parseValueIdQuiet(payloadValue(payload, "value") instanceof CanonicalJson.Obj obj ? obj : null);
                ValueId from = parseValueIdQuiet(payloadValue(payload, "fromIndex") instanceof CanonicalJson.Obj obj ? obj : null);
                CanonicalJson.Value mode = payloadValue(payload, "includes");
                RuntimeDescriptor.Array array = null;
                String valueType = null;
                boolean fromReady = false;
                for (RawOp producer : producers.before(op, receiver, value, from)) {
                    if (receiver != null && receiver.equals(producer.resultValue())
                            && parseDescriptorQuiet(producer.resultType()) instanceof RuntimeDescriptor.Array found) array = found;
                    if (value != null && value.equals(producer.resultValue())) valueType = producer.resultType();
                    if (from != null && from.equals(producer.resultValue()) && "number".equals(producer.resultType())) fromReady = true;
                }
                if (array == null || valueType == null || !array.element().canonicalSpecText().equals(valueType)
                        || !fromReady || !(mode instanceof CanonicalJson.Bool)
                        || !(((CanonicalJson.Bool) mode).value() ? "boolean" : "number").equals(op.resultType())
                        || !List.of(receiver, value, from).equals(op.operands())
                        || !List.of(array.canonicalSpecText(), valueType, "number").equals(op.operandTypes()))
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.CONTAINERS_AND_STRINGS,
                        origin(R_ENUM, "ARRAY_SEARCH requires preceding array/element/number operands, a boolean includes mode and its boolean/number result descriptor"));
            }
            case "ARRAY_CONCAT" -> {
                ValueId receiver = parseValueIdQuiet(payloadValue(payload, "arrayValue") instanceof CanonicalJson.Obj obj ? obj : null);
                ValueId other = parseValueIdQuiet(payloadValue(payload, "other") instanceof CanonicalJson.Obj obj ? obj : null);
                String leftType = null, rightType = null;
                for (RawOp producer : producers.before(op, receiver, other)) {
                    if (receiver != null && receiver.equals(producer.resultValue())) leftType = producer.resultType();
                    if (other != null && other.equals(producer.resultValue())) rightType = producer.resultType();
                }
                if (!(parseDescriptorQuiet(leftType) instanceof RuntimeDescriptor.Array leftArray)
                        || !(parseDescriptorQuiet(rightType) instanceof RuntimeDescriptor.Array rightArray)
                        || !RuntimeDescriptor.assignable(rightArray, new RuntimeDescriptor.Array(leftArray.element(), true))
                        || !new RuntimeDescriptor.Array(leftArray.element()).canonicalSpecText().equals(op.resultType()) || receiver == null || other == null
                        || !List.of(receiver, other).equals(op.operands()) || !List.of(leftType, rightType).equals(op.operandTypes()))
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.CONTAINERS_AND_STRINGS,
                        origin(R_ENUM, "ARRAY_CONCAT requires two preceding identical array descriptors and the same result descriptor"));
            }
            case "ARRAY_SPLICE", "ARRAY_SLICE" -> {
                ValueId receiver = parseValueIdQuiet(payloadValue(payload, "arrayValue") instanceof CanonicalJson.Obj obj ? obj : null);
                ValueId start = parseValueIdQuiet(payloadValue(payload, "start") instanceof CanonicalJson.Obj obj ? obj : null);
                ValueId count = parseValueIdQuiet(payloadValue(payload, "ARRAY_SLICE".equals(op.kind()) ? "end" : "deleteCount") instanceof CanonicalJson.Obj obj ? obj : null);
                RuntimeDescriptor.Array array = null;
                boolean startReady = false, countReady = false;
                for (RawOp producer : producers.before(op, receiver, start, count)) {
                    if (receiver != null && receiver.equals(producer.resultValue())
                            && parseDescriptorQuiet(producer.resultType()) instanceof RuntimeDescriptor.Array found) array = found;
                    if (start != null && start.equals(producer.resultValue()) && "number".equals(producer.resultType())) startReady = true;
                    if (count != null && count.equals(producer.resultValue()) && "number".equals(producer.resultType())) countReady = true;
                }
                if (array == null || "ARRAY_SPLICE".equals(op.kind()) && array.readonly()
                        || !startReady || !countReady || !new RuntimeDescriptor.Array(array.element()).canonicalSpecText().equals(op.resultType())
                        || !List.of(receiver, start, count).equals(op.operands())
                        || !List.of(array.canonicalSpecText(), "number", "number").equals(op.operandTypes()))
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.CONTAINERS_AND_STRINGS,
                        origin(R_ENUM, op.kind() + " requires preceding array/number/number operands and the same array result descriptor"));
            }
            case "OBJECT_KEYS" -> {
                ValueId receiver = parseValueIdQuiet(payloadValue(payload, "receiver") instanceof CanonicalJson.Obj obj ? obj : null);
                String receiverType = null;
                for (RawOp producer : producers.before(op, receiver)) {
                    if (receiver != null && receiver.equals(producer.resultValue())) receiverType = producer.resultType();
                }
                RuntimeDescriptor descriptor = parseDescriptorQuiet(receiverType);
                if (!(descriptor instanceof RuntimeDescriptor.Table || descriptor instanceof RuntimeDescriptor.Class)
                        || op.resultValue() == null || !"[string]".equals(op.resultType())
                        || !List.of(receiver).equals(op.operands()) || !List.of(receiverType).equals(op.operandTypes()))
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.CONTAINERS_AND_STRINGS,
                        origin(R_ENUM, "OBJECT_KEYS requires one preceding Record/class receiver and a string array result"));
            }
            case "ARRAY_POP" -> {
                ValueId receiver = parseValueIdQuiet(payloadValue(payload, "arrayValue")
                    instanceof CanonicalJson.Obj obj ? obj : null);
                RuntimeDescriptor.Array array = null;
                for (RawOp producer : producers.before(op, receiver)) {
                    if (receiver != null && receiver.equals(producer.resultValue())
                            && parseDescriptorQuiet(producer.resultType()) instanceof RuntimeDescriptor.Array found)
                        array = found;
                }
                if (array == null || array.readonly() || !RuntimeDescriptor.optionalRead(array.element()).canonicalSpecText().equals(op.resultType())
                        || !List.of(receiver).equals(op.operands())
                        || !List.of(array.canonicalSpecText()).equals(op.operandTypes())) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.CONTAINERS_AND_STRINGS,
                        origin(R_ENUM, "ARRAY_POP requires one preceding array receiver and its optional element result"));
                }
            }
            case "ARRAY_NEW" -> {
                failure = checkSlotDescriptor(op, unit, facts, "elementDescriptor",
                    optionalString(payload, "elementDescriptor"));
                if (failure.isPresent()) {
                    return failure;
                }
            }
            case "INDEX_NORMALIZE" -> {
                failure = checkSlotEnum(op, unit, facts, "mode", optionalString(payload, "mode"),
                    IndexMode.class);
                if (failure.isPresent()) {
                    return failure;
                }
            }
            case "BOUNDARY" -> {
                failure = checkSlotEnum(op, unit, facts, "kind", optionalString(payload, "kind"),
                    BoundaryKind.class);
                if (failure.isPresent()) {
                    return failure;
                }
                failure = checkSlotDescriptor(op, unit, facts, "descriptor",
                    optionalString(payload, "descriptor"));
                if (failure.isPresent()) {
                    return failure;
                }
                CanonicalJson.Value realization = payloadValue(payload, "realization");
                if (realization instanceof CanonicalJson.Obj realizationObj) {
                    String realizationType = optionalString(realizationObj, "type");
                    if (!"runtimeValidation".equals(realizationType)
                            && !"representationProof".equals(realizationType)) {
                        return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                            origin(R_ENUM, "open value \"" + realizationType
                                + "\" in a closed BoundaryRealization position"));
                    }
                }
            }
            case "BINDING_ALLOC" -> {
                failure = checkSlotEnum(op, unit, facts, "cellKind", optionalString(payload, "cellKind"),
                    BindingCellKind.class);
                if (failure.isPresent()) {
                    return failure;
                }
            }
            case "CLOSURE_NEW" -> {
                failure = checkSlotDescriptor(op, unit, facts, "signature",
                    optionalString(payload, "signature"));
                if (failure.isPresent()) {
                    return failure;
                }
                failure = checkNestedBindingShape(op, unit, facts, payload, "binding");
                if (failure.isPresent()) {
                    return failure;
                }
            }
            case "FUNCTION_ADAPT" -> {
                failure = checkSlotEnum(op, unit, facts, "mode", optionalString(payload, "mode"),
                    CaptureMode.class);
                if (failure.isPresent()) {
                    return failure;
                }
                failure = checkSlotDescriptor(op, unit, facts, "sourceSignature",
                    optionalString(payload, "sourceSignature"));
                if (failure.isPresent()) {
                    return failure;
                }
                failure = checkSlotDescriptor(op, unit, facts, "targetSignature",
                    optionalString(payload, "targetSignature"));
                if (failure.isPresent()) {
                    return failure;
                }
                CanonicalJson.Value source = payloadValue(payload, "source");
                if (source instanceof CanonicalJson.Obj sourceObj) {
                    String sourceType = optionalString(sourceObj, "type");
                    if (!"value".equals(sourceType)) {
                        return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                            origin(R_ENUM, "open value \"" + sourceType
                                + "\" in a closed AdaptSourceRef position"));
                    }
                }
            }
            case "ASSIGN" -> {
                failure = checkSlotEnum(op, unit, facts, "targetKind",
                    optionalString(payload, "targetKind"), AssignTargetKind.class);
                if (failure.isPresent()) {
                    return failure;
                }
            }
            case "DELETE" -> {
                failure = checkSlotEnum(op, unit, facts, "targetKind",
                    optionalString(payload, "targetKind"), DeleteTargetKind.class);
                if (failure.isPresent()) {
                    return failure;
                }
            }
            case "CALL" -> {
                failure = checkSlotEnum(op, unit, facts, "mode", optionalString(payload, "mode"),
                    CallMode.class);
                if (failure.isPresent()) {
                    return failure;
                }
                failure = checkSlotDescriptor(op, unit, facts, "signature",
                    optionalString(payload, "signature"));
                if (failure.isPresent()) {
                    return failure;
                }
                failure = checkCalleeEnum(op, unit, facts, payload);
                if (failure.isPresent()) {
                    return failure;
                }
            }

            case "STDLIB_CALL" -> {
                String function = optionalString(payload, "function");
                if (function != null && enumByName(StdlibFunctionId.class, function) == null
                        && !StdlibFunctionId.RESERVED_NAMES.contains(function)) {
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "open value \"" + function
                            + "\" in a closed StdlibFunctionId position"));
                }
                failure = checkSlotEnum(op, unit, facts, "effectCapability",
                    optionalString(payload, "effectCapability"), SemanticCapability.class);
                if (failure.isPresent()) {
                    return failure;
                }
            }
            case "ASYNC_START" -> {
                failure = checkSlotEnum(op, unit, facts, "source", optionalString(payload, "source"),
                    AsyncStartSource.class);
                if (failure.isPresent()) {
                    return failure;
                }
                failure = checkSlotEnum(op, unit, facts, "parameterBoundaryMode",
                    optionalString(payload, "parameterBoundaryMode"), ParameterBoundaryMode.class);
                if (failure.isPresent()) {
                    return failure;
                }
                failure = checkSlotDescriptor(op, unit, facts, "completionDescriptor",
                    optionalString(payload, "completionDescriptor"));
                if (failure.isPresent()) {
                    return failure;
                }
                failure = checkCalleeEnum(op, unit, facts, payload);
                if (failure.isPresent()) {
                    return failure;
                }
            }
            case "BRANCH", "LOOP" -> {
                failure = checkSlotEnum(op, unit, facts, "selector", optionalString(payload, "selector"),
                    ControlSelector.class);
                if (failure.isPresent()) return failure;
                if (!"CONDITIONAL".equals(optionalString(payload, "selector"))
                        && (payloadValue(payload, "selectedValue") != null || payloadValue(payload, "alternateValue") != null))
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "Only CONDITIONAL carries explicit branch result values"));
                if ("CONDITIONAL".equals(optionalString(payload, "selector"))) {
                    ValueId condition = parseValueIdQuiet(payloadValue(payload, "condition") instanceof CanonicalJson.Obj obj ? obj : null);
                    ValueId selected = parseValueIdQuiet(payloadValue(payload, "selectedValue") instanceof CanonicalJson.Obj obj ? obj : null);
                    ValueId alternate = parseValueIdQuiet(payloadValue(payload, "alternateValue") instanceof CanonicalJson.Obj obj ? obj : null);
                    RawOp cond = null, left = null, right = null;
                    for (RawOp producer : producers.before(op, condition)) {
                        if (unit.bodyTable() != null
                                && java.util.Objects.equals(unit.bodyTable().opBlocks().get(producer.opId()),
                                    unit.bodyTable().opBlocks().get(op.opId()))) cond = producer;
                    }
                    for (RawOp producer : producers.candidates(Integer.MAX_VALUE, selected, alternate)) {
                        if (unit.bodyTable() != null && unit.bodyTable().opBlocks().get(producer.opId()) != null) {
                            var block = ContractSnapshotCanonicalizer.semanticIdJson(unit.bodyTable().opBlocks().get(producer.opId()));
                            if (selected != null && selected.equals(producer.resultValue()) && block.equals(payloadValue(payload, "selectedBlock"))) left = producer;
                            if (alternate != null && alternate.equals(producer.resultValue()) && block.equals(payloadValue(payload, "alternateBlock"))) right = producer;
                        }
                    }
                    boolean blocks = left != null && right != null && unit.bodyTable() != null
                        && unit.bodyTable().opBlocks().get(left.opId()) != null && unit.bodyTable().opBlocks().get(right.opId()) != null
                        && java.util.Objects.equals(ContractSnapshotCanonicalizer.semanticIdJson(unit.bodyTable().opBlocks().get(left.opId())), payloadValue(payload, "selectedBlock"))
                        && java.util.Objects.equals(ContractSnapshotCanonicalizer.semanticIdJson(unit.bodyTable().opBlocks().get(right.opId())), payloadValue(payload, "alternateBlock"));
                    if (!op.kind().equals("BRANCH") || cond == null || !"boolean".equals(cond.resultType())
                            || unit.bodyTable() == null || unit.bodyTable().opBlocks().get(op.opId()) == null
                            || !java.util.Objects.equals(unit.bodyTable().opBlocks().get(cond.opId()), unit.bodyTable().opBlocks().get(op.opId()))
                            || !op.operands().isEmpty() || !op.operandTypes().isEmpty()
                            || java.util.Objects.equals(payloadValue(payload, "selectedBlock"), payloadValue(payload, "alternateBlock"))
                            || !blocks || op.resultValue() == null || !conditionalTypeAdmits(op.resultType(), left.resultType())
                            || !conditionalTypeAdmits(op.resultType(), right.resultType()))
                        return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                            origin(R_ENUM, "CONDITIONAL requires a preceding boolean condition, two owned value-producing branches and a compatible result"));
                }
            }
            case "UNREACHABLE" -> {
                ValueId completion = payloadValue(payload, "completion") instanceof CanonicalJson.Obj value
                    ? parseValueIdQuiet(value) : null;
                boolean found = false;
                for (RawOp producer : producers.before(op, completion)) {
                    if (completion != null && completion.equals(producer.resultValue()) && "never".equals(producer.resultType())
                            && ("CALL".equals(producer.kind()) || "CALLBACK_INVOKE".equals(producer.kind()) || "AWAIT".equals(producer.kind()) || "BOUNDARY".equals(producer.kind()))
                            && unit.bodyTable() != null) {
                        BlockId block = unit.bodyTable().opBlocks().get(op.opId());
                        List<OpId> members = block == null ? List.of() : unit.bodyTable().blockOps().getOrDefault(block, List.of());
                        int index = members.indexOf(op.opId());
                        found = index > 0 && members.subList(0, index).contains(producer.opId())
                            && Objects.equals(block, unit.bodyTable().opBlocks().get(producer.opId()));
                    }
                }
                if (!found || op.resultValue() != null || op.resultType() != null)
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "UNREACHABLE requires a preceding never-result completion and no result"));
            }
            case "JSON_PARSE" -> {
                ValueId text = parseValueIdQuiet(payloadValue(payload, "jsonString") instanceof CanonicalJson.Obj obj ? obj : null);
                RawOp source = null;
                for (RawOp producer : producers.before(op, text)) {
                    if (text != null && text.equals(producer.resultValue()) && unit.bodyTable() != null
                            && unit.bodyTable().opBlocks().get(op.opId()) != null
                            && java.util.Objects.equals(unit.bodyTable().opBlocks().get(producer.opId()),
                                unit.bodyTable().opBlocks().get(op.opId()))) source = producer;
                }
                String target = optionalString(payload, "target");
                if (source == null || !"string".equals(source.resultType()) || target == null
                        || !target.equals(op.resultType()) || op.resultValue() == null || op.resultToken() != null
                        || !op.operands().equals(java.util.List.of(text))
                        || !op.operandTypes().equals(java.util.List.of("string")))
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.STDLIB_SEMANTICS,
                        origin(R_ENUM, "JSON_PARSE requires one preceding string operand and its explicit target as result descriptor"));
            }
            case "FOR_EACH" -> {
                failure = checkSlotEnum(op, unit, facts, "mode", optionalString(payload, "mode"),
                    IterationMode.class);
                if (failure.isPresent()) return failure;
                ValueId iterable = parseValueIdQuiet(payloadValue(payload, "iterable") instanceof CanonicalJson.Obj obj ? obj : null);
                RawOp source = null;
                for (RawOp producer : producers.before(op, iterable)) {
                    if (iterable != null && iterable.equals(producer.resultValue())
                            && unit.bodyTable() != null
                            && unit.bodyTable().opBlocks().get(op.opId()) != null
                            && java.util.Objects.equals(unit.bodyTable().opBlocks().get(producer.opId()),
                                unit.bodyTable().opBlocks().get(op.opId()))) source = producer;
                }
                RuntimeDescriptor descriptor = null;
                if (source != null && source.resultType() != null) {
                    try { descriptor = RuntimeDescriptor.parseCanonicalText(source.resultType()); }
                    catch (IllegalArgumentException ignored) { /* rejected below */ }
                }
                boolean array = "ARRAY_VALUES".equals(optionalString(payload, "mode"));
                boolean body = unit.bodyTable() != null && unit.bodyTable().blockOps().keySet().stream()
                    .anyMatch(block -> ContractSnapshotCanonicalizer.semanticIdJson(block).equals(payloadValue(payload, "body")));
                if (source == null || (array ? !(descriptor instanceof RuntimeDescriptor.Array) : !(descriptor instanceof RuntimeDescriptor.String))
                        || !body || !"TYPE_DESCRIPTOR".equals(op.failurePolicy())
                        || op.resultValue() != null || op.resultToken() != null || op.resultType() != null
                        || !op.operands().isEmpty() || !op.operandTypes().isEmpty())
                    return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ENUM, "FOR_EACH requires a preceding iterable of its selected mode, an owned body and TYPE_DESCRIPTOR policy"));
            }
            case "CLASS_NEW" -> {
                failure = checkSlotEnum(op, unit, facts, "constructionProvider",
                    optionalString(payload, "constructionProvider"), ConstructionProvider.class);
                if (failure.isPresent()) {
                    return failure;
                }
                CanonicalJson.Value fieldBoundaries = payloadValue(payload, "fieldBoundaries");
                if (fieldBoundaries instanceof CanonicalJson.Arr boundaries) {
                    for (CanonicalJson.Value item : boundaries.items()) {
                        if (!(item instanceof CanonicalJson.Obj boundary)) {
                            continue;
                        }
                        failure = checkSlotEnum(op, unit, facts, "fieldBoundaries.kind",
                            optionalString(boundary, "kind"), BoundaryKind.class);
                        if (failure.isPresent()) {
                            return failure;
                        }
                    }
                }
            }
            case "MODULE_IMPORT" -> {
                failure = checkSlotEnum(op, unit, facts, "kind", optionalString(payload, "kind"),
                    ModuleImportKind.class);
                if (failure.isPresent()) {
                    return failure;
                }
            }
            case "EXPORT_READ", "EXPORT_PUBLISH" -> {
                failure = checkSlotDescriptor(op, unit, facts, "descriptor",
                    optionalString(payload, "descriptor"));
                if (failure.isPresent()) {
                    return failure;
                }
            }
            default -> {
                // Unknown op kinds are R-PRIVATE-STEP's position; their
                // payloads carry no walkable closed slots.
            }
        }
        return Optional.empty();
    }

    private static Optional<CompilerDiagnostic> checkCalleeEnum(RawOp op, RawUnit unit,
                                                                ComparisonFacts facts,
                                                                CanonicalJson.Obj payload) {
        CanonicalJson.Value calleeValue = payloadValue(payload, "callee");
        if (!(calleeValue instanceof CanonicalJson.Obj callee)) {
            return Optional.empty();
        }
        String calleeType = optionalString(callee, "type");
        if (!"static".equals(calleeType) && !"indirect".equals(calleeType)
                && !"dynamic".equals(calleeType)) {
            return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + calleeType
                    + "\" in a closed CallCallee position"));
        }
        if ("static".equals(calleeType)) {
            return checkNestedBindingShape(op, unit, facts, callee, "binding");
        }
        return Optional.empty();
    }

    private static Optional<CompilerDiagnostic> checkNestedBindingShape(RawOp op, RawUnit unit,
                                                                        ComparisonFacts facts,
                                                                        CanonicalJson.Obj owner,
                                                                        String key) {
        CanonicalJson.Value bindingValue = owner == null ? null : payloadValue(owner, key);
        if (!(bindingValue instanceof CanonicalJson.Obj binding)) {
            return Optional.empty();
        }
        String shape = optionalString(binding, "type");
        if (!"loweredBody".equals(shape) && !"adapter".equals(shape)
                && !"hostFunction".equals(shape) && !"hostFunctionValue".equals(shape)
                && !"externalFunction".equals(shape)) {
            return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + shape
                    + "\" in a closed FunctionExecutionBinding shape position"));
        }

        return Optional.empty();
    }

    private static boolean conditionalTypeAdmits(String target, String source) {
        RuntimeDescriptor result = parseDescriptorQuiet(target), value = parseDescriptorQuiet(source);
        // Joins change the static view, not the arm's identity or storage.
        // Function adapters are explicit arm operations, never implicit here.
        return result != null && value != null && RuntimeDescriptor.assignable(value, result);
    }

    private static Optional<CompilerDiagnostic> checkSlotEnum(RawOp op, RawUnit unit,
                                                              ComparisonFacts facts,
                                                              String position, String raw,
                                                              Class<? extends Enum<?>> closed) {
        if (raw != null && enumByName(closed, raw) == null) {
            return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + raw + "\" in a closed " + position
                    + " position"));
        }
        return Optional.empty();
    }

    private static Optional<CompilerDiagnostic> checkSlotDescriptor(RawOp op, RawUnit unit,
                                                                    ComparisonFacts facts,
                                                                    String position, String raw) {
        BoundaryKind boundaryKind = enumByName(BoundaryKind.class, optionalString(op.payload(), "kind"));
        boolean resultPosition = position.equals("completionDescriptor")
            || (position.equals("descriptor") && op.kind().equals("BOUNDARY")
                && boundaryKind != null && RuntimeDescriptor.permitsVoid(boundaryKind));
        if (raw != null && (resultPosition ? parseDescriptorQuiet(raw) : parseDataDescriptorQuiet(raw)) == null) {
            return fail(op, unit, facts, R_ENUM, SemanticCapability.FOUNDATION_VALUES,
                origin(R_ENUM, "open value \"" + raw + "\" in a closed " + position
                    + " position"));
        }
        return Optional.empty();
    }

    // -- R-CAPABILITY ----------------------------------------------------------

    private static Optional<CompilerDiagnostic> checkCapability(RawUnit unit, ComparisonFacts facts) {
        Set<SemanticOpKind> produced = new LinkedHashSet<>();
        for (RawOp op : unit.ops()) {
            SemanticOpKind kind = enumByName(SemanticOpKind.class, op.kind());
            if (kind != null) {
                produced.add(kind);
            }
        }
        for (String capabilityName : unit.requiredCapabilities()) {
            SemanticCapability capability = enumByName(SemanticCapability.class, capabilityName);
            if (capability == null) {
                continue; // R-ENUM owns an out-of-set capability name.
            }
            List<CapabilityRequirementCatalog.RequiredOperation> required =
                CapabilityRequirementCatalog.requiredOperations(capability);
            if (required.isEmpty()) {
                // An empty S4 evidence set is unsatisfiable by construction:
                // the unit can never contain a required operation, so the
                // claim is rejected (S4).
                return fail(unit, facts, R_CAPABILITY, capability,
                    origin(R_CAPABILITY, "claimed capability " + capabilityName
                        + " without a required operation (the S4 catalog defines no "
                        + "required operation for " + capabilityName
                        + " — a routing marker only, never valid IR)"));
            }
            for (CapabilityRequirementCatalog.RequiredOperation requiredOp : required) {
                boolean satisfied = false;
                for (SemanticOpKind kind : requiredOp.kinds()) {
                    if (produced.contains(kind)) {
                        satisfied = true;
                        break;
                    }
                }
                if (!satisfied) {
                    return fail(unit, facts, R_CAPABILITY, capability,
                        origin(R_CAPABILITY, "claimed capability " + capabilityName
                            + " without a required operation (" + requiredOp.verbatim() + ")"));
                }
            }
        }
        return Optional.empty();
    }

    // -- R-POLICY-KIND ---------------------------------------------------------

    private static Optional<CompilerDiagnostic> checkPolicyKind(RawUnit unit, ComparisonFacts facts) {
        for (RawOp op : unit.ops()) {
            SemanticOpKind kind = enumByName(SemanticOpKind.class, op.kind());
            if (kind == null) {
                continue; // R-PRIVATE-STEP owns an out-of-set op kind.
            }
            FailurePolicyId policy = enumByName(FailurePolicyId.class, op.failurePolicy());
            if (policy == null) {
                continue; // R-ENUM/R-RESERVED-NAME owns an out-of-set or reserved policy.
            }
            Optional<CompilerDiagnostic> failure = policyForOp(unit, facts, op, kind, policy);
            if (failure.isPresent()) {
                return failure;
            }
        }
        return Optional.empty();
    }

    private static Optional<CompilerDiagnostic> policyForOp(RawUnit unit, ComparisonFacts facts,
                                                            RawOp op, SemanticOpKind kind,
                                                            FailurePolicyId policy) {
        return switch (kind) {
            case UNARY -> {
                UnarySelector selector = enumByName(UnarySelector.class, op.selector());
                if (selector == null) {
                    yield Optional.empty(); // R-ENUM owns the selector.
                }
                yield requirePolicy(unit, facts, op, policy, unaryPolicy(selector),
                    selector.name());
            }
            case BINARY -> {
                BinarySelector selector = enumByName(BinarySelector.class, op.selector());
                if (selector == null) {
                    yield Optional.empty();
                }
                FailurePolicyId expected = binaryPolicy(selector);
                yield requirePolicy(unit, facts, op, policy, expected, selector.name());
            }
            case STDLIB_CALL -> {
                StdlibFunctionId function = enumByName(StdlibFunctionId.class,
                    optionalString(op.payload(), "function"));
                if (function == null) {
                    yield Optional.empty();
                }
                yield requirePolicy(unit, facts, op, policy, stdlibPolicy(function),
                    function.name());
            }

            case THROW ->
                requirePolicy(unit, facts, op, policy, FailurePolicyId.THROW_TRANSFER, "THROW");
            case CLASS_FACTORY ->
                requirePolicy(unit, facts, op, policy, FailurePolicyId.CLASS_CONSTRUCTION,
                    "CLASS_FACTORY");
            case INDEX_NORMALIZE ->
                requirePolicy(unit, facts, op, policy, FailurePolicyId.NO_DEAL_FAILURE,
                    "INDEX_NORMALIZE");
            case JSON_PARSE ->
                requirePolicy(unit, facts, op, policy, FailurePolicyId.JSON_RECONSTRUCTION, "JSON_PARSE");
            case EXTERNAL_ENTRY ->
                requirePolicy(unit, facts, op, policy, FailurePolicyId.NO_DEAL_FAILURE,
                    "EXTERNAL_ENTRY");
            case LOOP -> {
                ControlSelector selector = enumByName(ControlSelector.class,
                    optionalString(op.payload(), "selector"));
                if (selector != null && selector != ControlSelector.WHILE && selector != ControlSelector.FOR) {
                    yield fail(op, unit, facts, R_POLICY_KIND, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_POLICY_KIND, "ControlSelector " + selector.name()
                            + " not allowed for LOOP (WHILE/FOR only)"));
                }
                yield requirePolicy(unit, facts, op, policy, FailurePolicyId.NO_DEAL_FAILURE,
                    "LOOP");
            }
            case BOUNDARY -> {
                // A BOUNDARY op's policy is the boundary-assignment table's
                // domain (R-BOUNDARY-TRIPLE), not this rule's.
                yield Optional.empty();
            }
            default -> {
                if (allowedPolicies(kind).contains(policy)) {
                    yield Optional.empty();
                }
                yield fail(op, unit, facts, R_POLICY_KIND, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_POLICY_KIND, "policy " + policy.name() + " not allowed for kind "
                        + kind.name()));
            }
        };
    }

    private static Optional<CompilerDiagnostic> requirePolicy(RawUnit unit, ComparisonFacts facts,
                                                              RawOp op, FailurePolicyId actual,
                                                              FailurePolicyId expected, String what) {
        if (actual != expected) {
            return fail(op, unit, facts, R_POLICY_KIND, SemanticCapability.FOUNDATION_VALUES,
                origin(R_POLICY_KIND, "policy " + actual.name() + " not allowed for " + what
                    + " (expected " + expected.name() + ")"));
        }
        return Optional.empty();
    }

    /**
     * The closed selector→policy rule for {@code UNARY} (parent
     * "selector→policy is fixed"): {@code NUMBER_NEG} and {@code BOOL_NOT} →
     * {@code NO_DEAL_FAILURE}. This method is the single source of the
     * assignment: the value-semantics primitive's row projection and the
     * lowerer's policy stamping read this table (never a copy), and the
     * gate cross-check asserts the primitive's rows agree with it for
     * every unary selector.
     */
    public static FailurePolicyId unaryPolicy(UnarySelector selector) {
        return FailurePolicyId.NO_DEAL_FAILURE;
    }

    /**
     * The closed selector→policy table for {@code BINARY} (parent
     * "selector→policy is fixed"): binary64 arithmetic and admitted
     * comparisons use {@code NO_DEAL_FAILURE}. This method is the single
     * source of the assignment: the value-semantics primitive's row
     * projection and the lowerer's policy stamping read this table (never
     * a copy), and the gate cross-check asserts the primitive's rows agree
     * with it for every covered selector.
     */
    public static FailurePolicyId binaryPolicy(BinarySelector selector) {
        return switch (selector) {


            case NUMBER_ADD, NUMBER_SUB, NUMBER_MUL, NUMBER_DIV_IEEE, NUMBER_REM, NUMBER_EQ, NUMBER_NE, NUMBER_LT, NUMBER_LE, NUMBER_GT, NUMBER_GE, STRING_EQ, STRING_NE, STRING_LT, STRING_LE, STRING_GT, STRING_GE, BOOLEAN_EQ, BOOLEAN_NE, NULL_EQ, NULL_NE, UNKNOWN_EQ, UNKNOWN_NE, UNDEFINED_EQ, UNDEFINED_NE, NULLABLE_UNDEFINED_EQ, NULLABLE_UNDEFINED_NE, NULLABLE_EQ, NULLABLE_NE, NULLABLE_NULL_EQ, NULLABLE_NULL_NE, REFERENCE_EQ, REFERENCE_NE ->
                FailurePolicyId.NO_DEAL_FAILURE;
        };
    }

    /** The algorithm policy of each closed standard-library operation. */
    public static FailurePolicyId stdlibPolicy(StdlibFunctionId function) {
        return switch (function) {
            case NUMBER_TO_FIXED -> FailurePolicyId.NUMBER_FIXED_DIGITS;
            case CONSOLE_LOG, CONSOLE_ERROR -> FailurePolicyId.INFRASTRUCTURE_ONLY;
            case ARRAY_IS_ARRAY, STRING_TO_NUMBER, STRING_LENGTH, STRING_TO_LOWER_CASE, STRING_TO_UPPER_CASE -> FailurePolicyId.NO_DEAL_FAILURE;
            case STRING_SUBSTRING, STRING_SLICE, STRING_INCLUDES_POSITION, STRING_STARTS_WITH_POSITION,
                 STRING_ENDS_WITH_POSITION, STRING_INDEX_OF, STRING_LAST_INDEX_OF -> FailurePolicyId.NO_DEAL_FAILURE;
            case STRING_CONTAINS, STRING_STARTS_WITH, STRING_ENDS_WITH, STRING_REPLACE, STRING_SPLIT, STRING_TRIM, TABLE_KEYS, MATH_FLOOR, MATH_CEIL, MATH_SQRT, MATH_ABS_NUMBER, TIME_NOW_MILLIS,
                 MATH_POW, MATH_MIN, MATH_MAX, MATH_ROUND, NUMBER_IS_FINITE, NUMBER_IS_NAN ->
                FailurePolicyId.NO_DEAL_FAILURE;
            case JSON_PARSE -> FailurePolicyId.JSON_PARSE_SYNTAX;
            case JSON_STRINGIFY -> FailurePolicyId.JSON_TO_ERROR;

        };
    }

    /** The closed per-kind allowed failure-policy sets (parent operation rows). */
    private static Set<FailurePolicyId> allowedPolicies(SemanticOpKind kind) {
        return switch (kind) {
            case ARRAY_ELEMENT_GET -> Set.of(FailurePolicyId.ARRAY_PRESENT_ELEMENT);
            case ARRAY_HAS -> Set.of(FailurePolicyId.NO_DEAL_FAILURE);
            case ARRAY_POP, ARRAY_SPLICE, ARRAY_SLICE, ARRAY_CONCAT, ARRAY_SEARCH, ARRAY_JOIN -> Set.of(FailurePolicyId.ARRAY_ELEMENT_DESCRIPTOR);
            case ARRAY_LENGTH, OBJECT_KEYS -> Set.of(FailurePolicyId.NO_DEAL_FAILURE);
            case OPTIONAL_READ -> Set.of(FailurePolicyId.NO_DEAL_FAILURE,
                FailurePolicyId.TYPE_DESCRIPTOR);
            case ASYNC_START -> Set.of(FailurePolicyId.NO_DEAL_FAILURE,
                FailurePolicyId.ASYNC_OPERATION_HANDLE);
            case AWAIT -> Set.of(FailurePolicyId.NO_DEAL_FAILURE,
                FailurePolicyId.ASYNC_COMPLETION);
            case FOR_EACH -> Set.of(FailurePolicyId.NO_DEAL_FAILURE,
                FailurePolicyId.TYPE_DESCRIPTOR);
            case CLASS_NEW -> Set.of(FailurePolicyId.NO_DEAL_FAILURE,
                FailurePolicyId.CLASS_CONSTRUCTION);
            case MODULE_IMPORT -> Set.of(FailurePolicyId.NO_DEAL_FAILURE,
                FailurePolicyId.HOST_LOAD);
            default -> Set.of(FailurePolicyId.NO_DEAL_FAILURE);
        };
    }

    // -- R-BOUNDARY-TRIPLE -----------------------------------------------------

    private static Optional<CompilerDiagnostic> checkBoundaryTriple(RawUnit unit,
                                                                    ComparisonFacts facts,
                                                                    Map<String, RawUnit> closure) {
        Map<OpId, RawOp> localOps = new LinkedHashMap<>();
        for (RawOp op : unit.ops()) localOps.putIfAbsent(op.opId(), op);
        BodyReturnIndex returns = new BodyReturnIndex(unit, closure);
        // Direction (a): every BOUNDARY op's (kind, descriptor, policy)
        // triple against the closed boundary-assignment table.
        for (RawOp op : unit.ops()) {
            if (enumByName(SemanticOpKind.class, op.kind()) != SemanticOpKind.BOUNDARY) {
                continue;
            }
            Optional<String> failure = cellOfBoundary(unit, op, closure, localOps, returns);
            if (failure.isPresent()) {
                return fail(op, unit, facts, R_BOUNDARY_TRIPLE, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_BOUNDARY_TRIPLE, failure.get()));
            }
        }
        // Direction (b): every invocation shape's referenced boundary ids
        // and pinned counts (the table's cells).
        for (RawOp op : unit.ops()) {
            SemanticOpKind kind = enumByName(SemanticOpKind.class, op.kind());
            if (kind == null) {
                continue;
            }
            Optional<String> failure = switch (kind) {
                case CALL -> checkCallCells(unit, op, closure);
                case ASYNC_START -> checkAsyncStartCells(unit, op, closure);
                case CALLBACK_INVOKE -> checkCallbackCells(unit, op);
                case AWAIT -> checkAwaitCells(unit, op);
                case EXTERNAL_ENTRY -> checkEntryCells(unit, op);
                case CLASS_NEW -> checkClassNewCells(unit, op);
                case ARRAY_NEW -> checkArrayNewCells(unit, op);
                case INDEX_READ -> checkIndexReadCells(unit, op);
                default -> Optional.empty();
            };
            if (failure.isPresent()) {
                return fail(op, unit, facts, R_BOUNDARY_TRIPLE, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_BOUNDARY_TRIPLE, failure.get()));
            }
        }
        return Optional.empty();
    }

    /** The descriptor-kind rule: TYPE_DESCRIPTOR, FUNCTION_SIGNATURE for function descriptors. */
    private static FailurePolicyId descriptorKindPolicy(RuntimeDescriptor descriptor) {
        return descriptor instanceof RuntimeDescriptor.Func
            ? FailurePolicyId.FUNCTION_SIGNATURE : FailurePolicyId.TYPE_DESCRIPTOR;
    }

    /** True iff the boundary's policy equals the descriptor-kind rule for its descriptor. */
    private static boolean matchesDescriptorKind(RuntimeDescriptor descriptor, FailurePolicyId policy) {
        return policy == descriptorKindPolicy(descriptor);
    }

    /**
     * The closed boundary-assignment table cell for one BOUNDARY op:
     * returns empty on a matching cell and a failure description otherwise.
     */
    private static Optional<String> cellOfBoundary(RawUnit unit, RawOp boundary,
                                                   Map<String, RawUnit> closure,
                                                   Map<OpId, RawOp> localOps, BodyReturnIndex returns) {
        BoundaryKind kind = enumByName(BoundaryKind.class,
            optionalString(boundary.payload(), "kind"));
        if (kind == null) {
            return Optional.empty(); // R-ENUM owns an out-of-set boundary kind.
        }
        RuntimeDescriptor descriptor = parseDescriptorQuiet(
            optionalString(boundary.payload(), "descriptor"));
        if (descriptor == null) {
            return Optional.empty(); // R-ENUM owns a malformed descriptor.
        }
        FailurePolicyId policy = enumByName(FailurePolicyId.class, boundary.failurePolicy());
        if (policy == null) {
            return Optional.empty(); // R-ENUM/R-RESERVED-NAME owns the policy.
        }
        switch (kind) {
            case ARRAY_LITERAL_ELEMENT -> {
                if (policy != FailurePolicyId.ARRAY_ELEMENT_DESCRIPTOR) {
                    return Optional.of("ARRAY_LITERAL_ELEMENT boundary must carry "
                        + "ARRAY_ELEMENT_DESCRIPTOR, got " + policy.name());
                }
                RawOp parent = resolveParent(boundary, unit, closure);
                if (parent == null
                        || enumByName(SemanticOpKind.class, parent.kind()) != SemanticOpKind.ARRAY_NEW) {
                    return Optional.of("ARRAY_LITERAL_ELEMENT boundary outside an ARRAY_NEW");
                }
                return Optional.empty();
            }
            case ARRAY_ELEMENT_READ -> {
                if (policy != FailurePolicyId.ARRAY_READ_INDEX_THEN_DESCRIPTOR) {
                    return Optional.of("ARRAY_ELEMENT_READ boundary must carry "
                        + "ARRAY_READ_INDEX_THEN_DESCRIPTOR, got " + policy.name());
                }
                RawOp parent = resolveParent(boundary, unit, closure);
                if (parent == null
                        || enumByName(SemanticOpKind.class, parent.kind()) != SemanticOpKind.INDEX_READ) {
                    return Optional.of("ARRAY_ELEMENT_READ boundary outside an INDEX_READ");
                }
                return Optional.empty();
            }
            case ARRAY_ELEMENT_ASSIGNMENT -> {
                if (policy != FailurePolicyId.ARRAY_WRITE_BOUNDS_THEN_ELEMENT) {
                    return Optional.of("ARRAY_ELEMENT_ASSIGNMENT boundary must carry "
                        + "ARRAY_WRITE_BOUNDS_THEN_ELEMENT, got " + policy.name());
                }
                RawOp parent = resolveParent(boundary, unit, closure);
                if (parent == null
                        || enumByName(SemanticOpKind.class, parent.kind()) != SemanticOpKind.ASSIGN
                        || !"ARRAY_SLOT".equals(optionalString(parent.payload(), "targetKind"))) {
                    return Optional.of("ARRAY_ELEMENT_ASSIGNMENT boundary outside an ASSIGN"
                        + " ARRAY_SLOT chain");
                }
                return Optional.empty();
            }
            case ARRAY_ELEMENT_DELETE -> {
                if (policy != FailurePolicyId.ARRAY_DELETE_BOUNDS) {
                    return Optional.of("ARRAY_ELEMENT_DELETE boundary must carry "
                        + "ARRAY_DELETE_BOUNDS, got " + policy.name());
                }
                RawOp parent = resolveParent(boundary, unit, closure);
                if (parent == null
                        || enumByName(SemanticOpKind.class, parent.kind()) != SemanticOpKind.DELETE
                        || !"ARRAY_SLOT".equals(optionalString(parent.payload(), "targetKind"))) {
                    return Optional.of("ARRAY_ELEMENT_DELETE boundary outside a DELETE"
                        + " ARRAY_SLOT chain");
                }
                return Optional.empty();
            }
            case ASYNC_COMPLETION -> {
                if (policy != FailurePolicyId.ASYNC_COMPLETION) {
                    return Optional.of("the completion position carries policy "
                        + policy.name() + ", expected ASYNC_COMPLETION");
                }
                RawOp parent = resolveParent(boundary, unit, closure);
                if (parent == null
                        || enumByName(SemanticOpKind.class, parent.kind()) != SemanticOpKind.AWAIT
                        || !boundary.opId().equals(
                            parseOptionalOpId(parent.payload(), "completionBoundaryOpId"))) {
                    return Optional.of("an ASYNC_COMPLETION boundary outside the single AWAIT "
                        + "completion position");
                }
                return Optional.empty();
            }
            case CLASS_LITERAL_FIELD -> {
                if (!matchesDescriptorKind(descriptor, policy)) {
                    return Optional.of(kind.name() + " boundary policy " + policy.name()
                        + " violates the descriptor-kind rule");
                }
                RawOp parent = resolveParent(boundary, unit, closure);
                if (parent == null
                        || enumByName(SemanticOpKind.class, parent.kind()) != SemanticOpKind.CLASS_NEW
                        || !classNewHasBoundary(parent, boundary.opId(), kind)) {
                    return Optional.of(kind.name() + " boundary outside a CLASS_NEW field list");
                }
                return Optional.empty();
            }
            case CONDITIONAL_BRANCH -> {
                RawOp parent = boundary.parentOpId() == null ? null : localOps.get(boundary.parentOpId());
                ValueId input = parseBoundaryInput(boundary);
                var block = unit.bodyTable() == null ? null : unit.bodyTable().opBlocks().get(boundary.opId());
                var blockJson = block == null ? null : ContractSnapshotCanonicalizer.semanticIdJson(block);
                var inputJson = input == null ? null : ContractSnapshotCanonicalizer.semanticIdJson(input);
                boolean selected = parent != null && input != null && block != null
                    && "BRANCH".equals(parent.kind())
                    && "CONDITIONAL".equals(optionalString(parent.payload(), "selector"))
                    && descriptor.canonicalSpecText().equals(parent.resultType())
                    && ((inputJson.equals(payloadValue(parent.payload(), "selectedValue"))
                            && blockJson.equals(payloadValue(parent.payload(), "selectedBlock")))
                        || (inputJson.equals(payloadValue(parent.payload(), "alternateValue"))
                            && blockJson.equals(payloadValue(parent.payload(), "alternateBlock"))));
                return selected && descriptor instanceof RuntimeDescriptor.Func && matchesDescriptorKind(descriptor, policy) ? Optional.empty()
                    : Optional.of("CONDITIONAL_BRANCH requires its selected value's conditional owner and descriptor policy");
            }
            case ASSERTION, VARIABLE_DECLARATION, VARIABLE_ASSIGNMENT, CLASS_FIELD_ASSIGNMENT,
                 UNTYPED_CLASS_INPUT, OPTIONAL_FIELD_READ, CONTEXTUAL_TABLE_READ,
                 IMPORTED_MEMBER_READ, MODULE_EXPORT -> {
                return matchesDescriptorKind(descriptor, policy)
                    ? Optional.empty()
                    : Optional.of(kind.name() + " boundary policy " + policy.name()
                        + " violates the descriptor-kind rule");
            }
            case NARROWED_READ -> {
                // The operand/condition/value-consumer/throw-transfer
                // position's refinement cell (an index receiver/key, a table
                // member receiver, a .length receiver, a for-of iterable, a
                // has receiver or a throw operand included): the
                // descriptor-kind policy of its own
                // descriptor, and the input is a binding read or a direct
                // field/index read from a binding, never an arbitrary value.
                if (!matchesDescriptorKind(descriptor, policy)) {
                    return Optional.of(kind.name() + " boundary policy " + policy.name()
                        + " violates the descriptor-kind rule");
                }
                ValueId input = parseBoundaryInput(boundary);
                boolean readProduced = false;
                if (input != null) {
                    for (RawOp candidate : unit.ops()) {
                        if (!input.equals(candidate.resultValue())) continue;
                        SemanticOpKind producer = enumByName(SemanticOpKind.class, candidate.kind());
                        if (producer == SemanticOpKind.BINDING_LOAD) {
                            readProduced = true;
                        } else if (producer == SemanticOpKind.FIELD_READ
                                || producer == SemanticOpKind.MEMBER_READ || producer == SemanticOpKind.INDEX_READ) {
                            String receiverKey = producer == SemanticOpKind.FIELD_READ ? "classValue"
                                : producer == SemanticOpKind.MEMBER_READ ? "table" : "container";
                            ValueId receiver = parseValueIdQuiet(payloadValue(candidate.payload(), receiverKey)
                                instanceof CanonicalJson.Obj obj ? obj : null);
                            readProduced = bindingReadCarrier(receiver, unit);
                        } else if (producer == SemanticOpKind.OPTIONAL_READ) {
                            ValueId raw = parseValueIdQuiet(payloadValue(candidate.payload(), "value")
                                instanceof CanonicalJson.Obj obj ? obj : null);
                            readProduced = unit.ops().stream().anyMatch(op -> raw != null
                                && raw.equals(op.resultValue()) && "MEMBER_READ".equals(op.kind())
                                && bindingReadCarrier(parseValueIdQuiet(payloadValue(op.payload(), "table")
                                    instanceof CanonicalJson.Obj obj ? obj : null), unit));
                        }
                        if (readProduced) break;
                    }
                }
                if (!readProduced) {
                    return Optional.of(kind.name() + " boundary input is not a"
                        + " binding read or direct field/index read");
                }
                return Optional.empty();
            }
            case FUNCTION_PARAMETER, FUNCTION_RETURN, STDLIB_PARAMETER, STDLIB_RETURN,
                 EXTERNAL_PARAMETER, EXTERNAL_RETURN, HOST_TO_DEAL, DEAL_TO_HOST -> {
                RawOp invocation = resolveEnclosingInvocation(boundary, unit, closure, localOps);
                if (invocation == null) {
                    return Optional.of(kind.name() + " boundary outside any invocation shape");
                }
                return invocationCell(unit, invocation, boundary, closure, localOps, returns);
            }
        }
        return Optional.empty();
    }

    private static boolean bindingReadCarrier(ValueId value, RawUnit unit) {
        if (value == null) return false;
        for (RawOp op : unit.ops()) {
            if (!value.equals(op.resultValue())) continue;
            if ("BINDING_LOAD".equals(op.kind())) return true;
            if ("BOUNDARY".equals(op.kind()) && "NARROWED_READ".equals(optionalString(op.payload(), "kind"))) {
                ValueId input = parseBoundaryInput(op);
                return unit.ops().stream().anyMatch(load -> input != null && input.equals(load.resultValue())
                    && "BINDING_LOAD".equals(load.kind()));
            }
        }
        return false;
    }

    /** Resolves a boundary's enclosing invocation: its parent, or the RETURN's enclosing invocation. */
    private static RawOp resolveEnclosingInvocation(RawOp boundary, RawUnit unit,
                                                    Map<String, RawUnit> closure,
                                                    Map<OpId, RawOp> localOps) {
        RawOp parent = resolveLocalParent(boundary, unit, closure, localOps);
        if (parent == null) {
            return null;
        }
        if (enumByName(SemanticOpKind.class, parent.kind()) == SemanticOpKind.RETURN) {
            OpId enclosing = parseOptionalOpId(parent.payload(), "enclosingInvocationOpId");
            if (enclosing == null) {
                return null;
            }
            return enclosing.module().path().equals(unit.modulePath())
                ? localOps.get(enclosing) : resolveOp(enclosing, unit, closure);
        }
        return parent;
    }

    private static Optional<String> invocationCell(RawUnit unit, RawOp invocation, RawOp boundary,
                                                   Map<String, RawUnit> closure,
                                                   Map<OpId, RawOp> localOps, BodyReturnIndex returns) {
        SemanticOpKind invocationKind =
            enumByName(SemanticOpKind.class, invocation.kind());
        if (invocationKind == null) {
            return Optional.empty(); // R-PRIVATE-STEP owns the parent's kind.
        }
        return switch (invocationKind) {
            case CALL -> callCell(unit, invocation, boundary, closure);
            case ASYNC_START -> asyncCell(unit, invocation, boundary, closure);
            case CALLBACK_INVOKE -> callbackCell(unit, invocation, boundary);
            case STDLIB_CALL -> stdlibCell(boundary);
            case EXTERNAL_ENTRY -> entryCell(unit, invocation, boundary);
            case CLASS_NEW -> classNewCell(unit, invocation, boundary);
            case CLOSURE_NEW, RECURSIVE_GROUP_INIT ->
                bodyLocalReturnCell(unit, invocation, boundary, closure, localOps, returns);
            case CLASS_FACTORY ->
                Optional.of("a boundary parented to " + invocationKind.name()
                    + " is outside the closed table (zero boundary children)");
            default -> Optional.of("a boundary parented to " + invocationKind.name()
                + " is outside the closed table");
        };
    }

    private static Optional<String> bodyLocalReturnCell(RawUnit unit, RawOp creation,
                                                        RawOp boundary,
                                                        Map<String, RawUnit> closure,
                                                        Map<OpId, RawOp> localOps, BodyReturnIndex returns) {
        RawOp parent = resolveLocalParent(boundary, unit, closure, localOps);
        if (parent == null
                || enumByName(SemanticOpKind.class, parent.kind()) != SemanticOpKind.RETURN) {
            return Optional.of("the body-local return boundary must be parented to the "
                + "body's RETURN");
        }
        OpId returnBoundary = parseOptionalOpId(parent.payload(), "returnBoundaryOpId");
        if (returnBoundary == null || !boundary.opId().equals(returnBoundary)) {
            return Optional.of("the body-local boundary must be the RETURN's "
                + "returnBoundaryOpId");
        }
        FunctionId function = parseFunctionId(parent.payload(), "function");
        if (function == null) {
            return Optional.empty(); // R-ENUM owns a malformed function position.
        }
        SemanticOpKind creationKind = enumByName(SemanticOpKind.class, creation.kind());
        if (creationKind == SemanticOpKind.CLOSURE_NEW) {
            FunctionId allocated = parseFunctionId(creation.payload(), "function");
            if (allocated == null) {
                return Optional.empty();
            }
            if (!allocated.equals(function)) {
                return Optional.of("the body-local identity must be the CLOSURE_NEW of the "
                    + "returning function (the creation op allocates another body)");
            }
        } else if (!groupFunctionIds(creation).contains(function)) {
            return Optional.of("the body-local identity must be the RECURSIVE_GROUP_INIT "
                + "publishing the returning function (the group names another member "
                + "set)");
        }
        for (RawOp candidate : returns.materializers()) {
            if (staticallyMaterializes(candidate, boundary.opId())) {
                return Optional.of("a body-local identity on a body with an assigned "
                    + "invocation shape (the statically materialized invocation op "
                    + "must carry the reserved identity)");
            }
        }
        for (RawOp candidate : returns.returns()) {
            if (enumByName(SemanticOpKind.class, candidate.kind()) != SemanticOpKind.RETURN) {
                continue;
            }
            FunctionId returned = parseFunctionId(candidate.payload(), "function");
            if (returned == null || !returned.equals(function)) {
                continue;
            }
            OpId candidateBoundary = parseOptionalOpId(candidate.payload(),
                "returnBoundaryOpId");
            if (!boundary.opId().equals(candidateBoundary)) {
                return Optional.of("the body's single return boundary (two return "
                    + "boundaries for one body)");
            }
        }
        FailurePolicyId policy = enumByName(FailurePolicyId.class, boundary.failurePolicy());
        RuntimeDescriptor descriptor = parseDescriptorQuiet(
            optionalString(boundary.payload(), "descriptor"));
        if (policy == null || descriptor == null) {
            return Optional.empty(); // R-ENUM/R-POLICY-KIND own those positions.
        }
        if (!isKind(boundary, BoundaryKind.FUNCTION_RETURN)) {
            return Optional.of("the body-local return boundary must be FUNCTION_RETURN");
        }
        if (!matchesDescriptorKind(descriptor, policy)) {
            return Optional.of("the body-local FUNCTION_RETURN boundary must check the "
                + "allocated function's declared return descriptor under the "
                + "descriptor-kind rule");
        }
        RuntimeDescriptor.Func signature = parseFuncQuiet(optionalString(creation.payload(),
            "signature"));
        if (signature != null && !signature.returnType().equals(descriptor)) {
            return Optional.of("the body-local FUNCTION_RETURN boundary must check the "
                + "allocated function's declared return descriptor");
        }
        return Optional.empty();
    }

    /** Narrow repeated body-return searches without decoding any payload ahead of its rule. */
    private static final class BodyReturnIndex {
        private final RawUnit unit;
        private final Map<String, RawUnit> closure;
        private List<RawOp> invocations;
        private List<RawOp> localReturns;

        BodyReturnIndex(RawUnit unit, Map<String, RawUnit> closure) {
            this.unit = unit;
            this.closure = closure;
        }

        List<RawOp> materializers() {
            if (invocations == null) {
                invocations = new ArrayList<>();
                for (RawUnit owner : unitsOf(unit, closure)) {
                    for (RawOp op : owner.ops()) {
                        if ("CALL".equals(op.kind()) || "ASYNC_START".equals(op.kind())
                                || "CALLBACK_INVOKE".equals(op.kind())
                                || "EXTERNAL_ENTRY".equals(op.kind())) invocations.add(op);
                    }
                }
            }
            return invocations;
        }

        List<RawOp> returns() {
            if (localReturns == null) {
                localReturns = new ArrayList<>();
                for (RawOp op : unit.ops()) {
                    if ("RETURN".equals(op.kind())) localReturns.add(op);
                }
            }
            return localReturns;
        }
    }

    /**
     * Whether one op is a statically materialized invocation of a body
     * whose return boundary is the given boundary op id — the witness of
     * an assigned invocation shape (a {@code CALL}/{@code ASYNC_START} of
     * a non-dynamic callee, a {@code CALLBACK_INVOKE}, or an
     * {@code EXTERNAL_ENTRY}). A dynamic callee's recorded return cells
     * are not a statically materialized invocation.
     */
    private static boolean staticallyMaterializes(RawOp op, OpId boundaryOpId) {
        SemanticOpKind kind = enumByName(SemanticOpKind.class, op.kind());
        if (kind == null) {
            return false;
        }
        return switch (kind) {
            case CALL, ASYNC_START -> !isDynamicCallee(op)
                && boundaryOpId.equals(parseOptionalOpId(op.payload(),
                    "returnBoundaryOpId"));
            case CALLBACK_INVOKE, EXTERNAL_ENTRY -> boundaryOpId.equals(
                parseOptionalOpId(op.payload(), "returnBoundaryOpId"));
            default -> false;
        };
    }

    /** The unit and its closure units (one iterable set of op owners). */
    private static List<RawUnit> unitsOf(RawUnit unit, Map<String, RawUnit> closure) {
        List<RawUnit> units = new ArrayList<>();
        units.add(unit);
        if (closure != null) {
            for (Map.Entry<String, RawUnit> entry : closure.entrySet()) {
                if (entry.getValue() != null
                        && !entry.getKey().equals(unit.modulePath())) {
                    units.add(entry.getValue());
                }
            }
        }
        return units;
    }

    /** Parses a payload's function-id position ({@code null} when absent/malformed). */
    private static FunctionId parseFunctionId(CanonicalJson.Obj payload, String key) {
        CanonicalJson.Value value = payloadValue(payload, key);
        if (!(value instanceof CanonicalJson.Obj idObj)) {
            return null;
        }
        return parseFunctionIdObject(idObj);
    }

    /** Parses one function semantic-id object ({@code null} when malformed). */
    private static FunctionId parseFunctionIdObject(CanonicalJson.Obj idObj) {
        CanonicalJson.Value id = payloadValue(idObj, "id");
        if (!(id instanceof CanonicalJson.Int number)) {
            return null;
        }
        return new FunctionId(number.value());
    }

    /** The member function ids of a {@code RECURSIVE_GROUP_INIT} payload. */
    private static List<FunctionId> groupFunctionIds(RawOp group) {
        CanonicalJson.Value value = payloadValue(group.payload(), "functions");
        if (!(value instanceof CanonicalJson.Arr functions)) {
            return List.of();
        }
        List<FunctionId> ids = new ArrayList<>();
        for (CanonicalJson.Value item : functions.items()) {
            if (item instanceof CanonicalJson.Obj obj) {
                FunctionId id = parseFunctionIdObject(obj);
                if (id != null) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    private static Optional<String> callCell(RawUnit unit, RawOp call, RawOp boundary,
                                             Map<String, RawUnit> closure) {
        CallMode mode = enumByName(CallMode.class, optionalString(call.payload(), "mode"));
        if (mode == null) {
            return Optional.empty(); // R-ENUM owns the mode.
        }
        RuntimeDescriptor.Func signature = parseFuncQuiet(optionalString(call.payload(), "signature"));
        if (signature == null) {
            return Optional.empty(); // R-ENUM owns the signature.
        }
        List<OpId> params = parseOpIdList(call.payload(), "parameterBoundaryOpIds");
        OpId ret = parseOptionalOpId(call.payload(), "returnBoundaryOpId");
        int index = params.indexOf(boundary.opId());
        boolean isReturn = boundary.opId().equals(ret);
        FailurePolicyId policy = enumByName(FailurePolicyId.class, boundary.failurePolicy());
        RuntimeDescriptor descriptor = parseDescriptorQuiet(
            optionalString(boundary.payload(), "descriptor"));
        if (isDynamicCallee(call)) {
            // The dynamic set replaces the single return id: a boundary is
            // "part of" the invocation when it is a parameter boundary or
            // one of the three recorded return cells.
            return dynamicCallCell(call, boundary, mode, signature, index, isReturn, policy,
                descriptor);
        }
        if (recordsDynamicReturnBoundary(call)) {
            return Optional.of("only a DYNAMIC callee records the dynamic return-boundary set");
        }
        if (!isReturn && index < 0) {
            return Optional.of("boundary not part of the invocation's parameter/return lists");
        }
        return switch (mode) {
            case DIRECT -> directCallCell(call, boundary, signature, index, isReturn, policy,
                descriptor);
            case HOST -> hostCallCell(call, boundary, signature, index, isReturn, policy,
                descriptor);
            case INDIRECT -> {
                BindingInfo binding = resolveCalleeBinding(unit, call, closure);
                if (binding == null) {
                    yield Optional.empty(); // unresolvable callee: indeterminate.
                }
                yield switch (binding.shape()) {
                    case "loweredBody" -> directCallCell(call, boundary, signature, index,
                        isReturn, policy, descriptor);
                    case "adapter" -> adapterCallCell(call, boundary, signature, index,
                        isReturn, policy, descriptor);
                    case "hostFunction", "hostFunctionValue" -> hostCallCell(call, boundary,
                        signature, index, isReturn, policy, descriptor);


                    case "externalFunction" -> externalCallCell(call, boundary, signature, index,
                        isReturn, policy, descriptor, binding.executionOwner());
                    default -> Optional.empty();
                };
            }
            case EXTERNAL -> {
                BindingInfo binding = resolveCalleeBinding(unit, call, closure);
                if (binding == null || !"externalFunction".equals(binding.shape())) {
                    yield Optional.empty();
                }
                yield externalCallCell(call, boundary, signature, index, isReturn, policy,
                    descriptor, binding.executionOwner());
            }
        };
    }

    private static Optional<String> dynamicCallCell(RawOp call, RawOp boundary, CallMode mode,
                                                    RuntimeDescriptor.Func signature, int index,
                                                    boolean isReturn, FailurePolicyId policy,
                                                    RuntimeDescriptor descriptor) {
        if (mode != CallMode.INDIRECT) {
            return Optional.of("a DYNAMIC callee is admissible only under CallMode INDIRECT");
        }
        KindPayload.DynamicReturnBoundary recorded = parseDynamicReturnBoundary(call);
        if (recorded == null) {
            return Optional.empty(); // checkCallCells owns the record-presence defect.
        }
        isReturn = isReturn
            || boundary.opId().equals(recorded.dealBodyBoundaryOpId())
            || boundary.opId().equals(recorded.hostBoundaryOpId())
            || boundary.opId().equals(recorded.externalBoundaryOpId());
        if (!isReturn) {
            if (index >= 0) {
                return Optional.empty(); // parameters: runtime-selected boundary family.
            }
            return Optional.of("boundary not part of the invocation's parameter/return lists");
        }
        if (boundary.opId().equals(recorded.dealBodyBoundaryOpId())) {
            if (!isKind(boundary, BoundaryKind.FUNCTION_RETURN)) {
                return Optional.of("the DYNAMIC CALL's DEAL-body return boundary must be "
                    + "FUNCTION_RETURN");
            }
            if (!signature.returnType().equals(descriptor)
                    || !matchesDescriptorKind(descriptor, policy)) {
                return Optional.of("the DYNAMIC CALL's DEAL-body FUNCTION_RETURN boundary must "
                    + "check the declared return descriptor under the descriptor-kind rule");
            }
            return Optional.empty();
        }
        if (boundary.opId().equals(recorded.hostBoundaryOpId())) {
            if (!isKind(boundary, BoundaryKind.HOST_TO_DEAL)
                    || policy != FailurePolicyId.HOST_SYNC_RETURN
                    || !signature.returnType().equals(descriptor)) {
                return Optional.of("the DYNAMIC CALL's host return boundary must be "
                    + "HOST_TO_DEAL + HOST_SYNC_RETURN on the declared return descriptor");
            }
            return Optional.empty();
        }
        if (boundary.opId().equals(recorded.externalBoundaryOpId())) {
            if (!isKind(boundary, BoundaryKind.EXTERNAL_RETURN)
                    || !signature.returnType().equals(descriptor)
                    || !matchesDescriptorKind(descriptor, policy)) {
                return Optional.of("the DYNAMIC CALL's retained-ABI return boundary must be "
                    + "EXTERNAL_RETURN under the descriptor-kind rule on the declared return "
                    + "descriptor");
            }
            return Optional.empty();
        }
        return Optional.of("boundary not part of the invocation's parameter/return lists");
    }

    private static Optional<String> directCallCell(RawOp call, RawOp boundary,
                                                   RuntimeDescriptor.Func signature, int index,
                                                   boolean isReturn, FailurePolicyId policy,
                                                   RuntimeDescriptor descriptor) {
        if (isReturn) {
            if (!isKind(boundary, BoundaryKind.FUNCTION_RETURN)) {
                return Optional.of("the return boundary of a body call must be FUNCTION_RETURN");
            }
            if (!signature.returnType().equals(descriptor)
                    || !matchesDescriptorKind(descriptor, policy)) {
                return Optional.of("the FUNCTION_RETURN boundary of a body call must check the "
                    + "declared return descriptor under the descriptor-kind rule");
            }
            return Optional.empty();
        }
        if (index >= signature.paramTypes().size()) {
            return Optional.of("parameter boundary index " + index + " outside the signature");
        }
        if (!isKind(boundary, BoundaryKind.FUNCTION_PARAMETER)) {
            return Optional.of("parameter boundaries of a body call must be FUNCTION_PARAMETER");
        }
        if (!signature.paramTypes().get(index).equals(descriptor)
                || !matchesDescriptorKind(descriptor, policy)) {
            return Optional.of("the FUNCTION_PARAMETER boundary " + index + " must check the "
                + "declared parameter descriptor under the descriptor-kind rule");
        }
        return Optional.empty();
    }

    private static Optional<String> hostCallCell(RawOp call, RawOp boundary,
                                                 RuntimeDescriptor.Func signature, int index,
                                                 boolean isReturn, FailurePolicyId policy,
                                                 RuntimeDescriptor descriptor) {
        if (isReturn) {
            if (!isKind(boundary, BoundaryKind.HOST_TO_DEAL)
                    || policy != FailurePolicyId.HOST_SYNC_RETURN
                    || !signature.returnType().equals(descriptor)) {
                return Optional.of("the sync return of a host call must be HOST_TO_DEAL + "
                    + "HOST_SYNC_RETURN on the declared return descriptor");
            }
            return Optional.empty();
        }
        if (index >= signature.paramTypes().size()
                || !isKind(boundary, BoundaryKind.DEAL_TO_HOST)
                || policy != FailurePolicyId.HOST_PARAMETER
                || !signature.paramTypes().get(index).equals(descriptor)) {
            return Optional.of("host-call parameters must be DEAL_TO_HOST + HOST_PARAMETER on "
                + "the declared parameter descriptor");
        }
        return Optional.empty();
    }

    private static Optional<String> adapterCallCell(RawOp call, RawOp boundary,
                                                    RuntimeDescriptor.Func signature, int index,
                                                    boolean isReturn, FailurePolicyId policy,
                                                    RuntimeDescriptor descriptor) {
        if (isReturn) {
            // The source kind is not recorded on the adapter binding; every
            // per-source return cell of the closed table is admissible.
            if (isKind(boundary, BoundaryKind.FUNCTION_RETURN)) {
                return signature.returnType().equals(descriptor)
                        && matchesDescriptorKind(descriptor, policy)
                    ? Optional.empty()
                    : Optional.of("the adapter FUNCTION_RETURN boundary must check the "
                        + "declared return descriptor under the descriptor-kind rule");
            }
            if (isKind(boundary, BoundaryKind.HOST_TO_DEAL)) {
                return policy == FailurePolicyId.HOST_SYNC_RETURN
                        && signature.returnType().equals(descriptor)
                    ? Optional.empty()
                    : Optional.of("the adapter host-source return must be HOST_TO_DEAL + "
                        + "HOST_SYNC_RETURN on the declared return descriptor");
            }
            if (isKind(boundary, BoundaryKind.EXTERNAL_RETURN)) {
                return signature.returnType().equals(descriptor)
                        && matchesDescriptorKind(descriptor, policy)
                    ? Optional.empty()
                    : Optional.of("the adapter external-source return must be EXTERNAL_RETURN "
                        + "under the descriptor-kind rule on the declared return descriptor");
            }
            return Optional.of("the adapter return boundary kind is outside the closed table");
        }
        if (index >= signature.paramTypes().size()) {
            return Optional.of("parameter boundary index " + index + " outside the target signature");
        }
        if (!isKind(boundary, BoundaryKind.FUNCTION_PARAMETER)) {
            return Optional.of("adapter parameter boundaries must be FUNCTION_PARAMETER");
        }
        if (!signature.paramTypes().get(index).equals(descriptor)
                || !matchesDescriptorKind(descriptor, policy)) {
            return Optional.of("the adapter's xN target-signature FUNCTION_PARAMETER boundary "
                + index + " must check the declared parameter descriptor under the "
                + "descriptor-kind rule");
        }
        return Optional.empty();
    }

    private static Optional<String> externalCallCell(RawOp call, RawOp boundary,
                                                     RuntimeDescriptor.Func signature, int index,
                                                     boolean isReturn, FailurePolicyId policy,
                                                     RuntimeDescriptor descriptor,
                                                     String executionOwner) {
        if (isReturn) {
            if ("SHARED_BODY".equals(executionOwner)) {
                return Optional.of("a SHARED_BODY external call has no caller-side return "
                    + "boundary (the callee RETURN runs the single EXTERNAL_RETURN)");
            }
            if (!isKind(boundary, BoundaryKind.EXTERNAL_RETURN)
                    || !signature.returnType().equals(descriptor)
                    || !matchesDescriptorKind(descriptor, policy)) {
                return Optional.of("the RETAINED_ABI return boundary must be EXTERNAL_RETURN "
                    + "under the descriptor-kind rule on the declared return descriptor");
            }
            return Optional.empty();
        }
        if (index >= signature.paramTypes().size()) {
            return Optional.of("parameter boundary index " + index + " outside the signature");
        }
        if (!isKind(boundary, BoundaryKind.EXTERNAL_PARAMETER)) {
            return Optional.of("external-call parameters must be EXTERNAL_PARAMETER");
        }
        if (!signature.paramTypes().get(index).equals(descriptor)
                || !matchesDescriptorKind(descriptor, policy)) {
            return Optional.of("the EXTERNAL_PARAMETER boundary " + index + " must check the "
                + "declared parameter descriptor under the descriptor-kind rule");
        }
        return Optional.empty();
    }

    private static Optional<String> asyncCell(RawUnit unit, RawOp start, RawOp boundary,
                                              Map<String, RawUnit> closure) {
        AsyncStartSource source =
            enumByName(AsyncStartSource.class, optionalString(start.payload(), "source"));
        if (source == null) {
            return Optional.empty();
        }
        ParameterBoundaryMode mode = enumByName(ParameterBoundaryMode.class,
            optionalString(start.payload(), "parameterBoundaryMode"));
        if (mode == null) {
            return Optional.empty();
        }
        RuntimeDescriptor completion = parseDescriptorQuiet(
            optionalString(start.payload(), "completionDescriptor"));
        if (completion == null) {
            return Optional.empty();
        }
        List<OpId> params = parseOpIdList(start.payload(), "parameterBoundaryOpIds");
        OpId ret = parseOptionalOpId(start.payload(), "returnBoundaryOpId");
        int index = params.indexOf(boundary.opId());
        boolean isReturn = boundary.opId().equals(ret);
        FailurePolicyId policy = enumByName(FailurePolicyId.class, boundary.failurePolicy());
        RuntimeDescriptor descriptor = parseDescriptorQuiet(
            optionalString(boundary.payload(), "descriptor"));
        BindingInfo binding = resolveCalleeBinding(unit, start, closure);
        if (binding == null) {
            if (isDynamicCallee(start)) {
                return dynamicAsyncCell(start, boundary, source, completion, index, isReturn,
                    ret != null, policy, descriptor);
            }
            return Optional.empty();
        }
        if (!isReturn && index < 0) {
            return Optional.of("boundary not part of the ASYNC_START parameter/return lists");
        }
        return switch (binding.shape()) {
            case "loweredBody" -> {
                if (isReturn) {
                    yield isKind(boundary, BoundaryKind.FUNCTION_RETURN)
                            && completion.equals(descriptor)
                            && matchesDescriptorKind(descriptor, policy)
                        ? Optional.empty()
                        : Optional.of("the DEAL_BODY task return must be FUNCTION_RETURN under "
                            + "the descriptor-kind rule on the declared return descriptor");
                }
                yield isKind(boundary, BoundaryKind.FUNCTION_PARAMETER)
                        && matchesDescriptorKind(descriptor, policy)
                    ? Optional.empty()
                    : Optional.of("the DEAL_BODY parameter boundary must be FUNCTION_PARAMETER "
                        + "under the descriptor-kind rule");
            }
            case "adapter" -> {
                if (isReturn) {
                    yield Optional.of("the outer adapter-over-async task runs zero return "
                        + "boundaries (delegation)");
                }
                RuntimeDescriptor.Func target = parseFuncQuiet(binding.targetSignature());
                if (target == null) {
                    yield Optional.empty();
                }
                yield index < target.paramTypes().size()
                        && isKind(boundary, BoundaryKind.FUNCTION_PARAMETER)
                        && target.paramTypes().get(index).equals(descriptor)
                        && matchesDescriptorKind(descriptor, policy)
                    ? Optional.empty()
                    : Optional.of("the adapter-over-async xN target-signature "
                        + "FUNCTION_PARAMETER boundary " + index + " must check the declared "
                        + "parameter descriptor under the descriptor-kind rule");
            }
            case "hostFunction", "hostFunctionValue" -> {
                if (isReturn) {
                    yield Optional.of("ASYNC_START(HOST) runs zero return boundaries");
                }
                yield isKind(boundary, BoundaryKind.DEAL_TO_HOST)
                        && policy == FailurePolicyId.HOST_PARAMETER
                    ? Optional.empty()
                    : Optional.of("ASYNC_START(HOST) parameters must be DEAL_TO_HOST + "
                        + "HOST_PARAMETER");
            }
            case "externalFunction" -> {
                if (isReturn) {
                    yield Optional.of("ASYNC_START(EXTERNAL) runs zero caller-side return "
                        + "boundaries (the callee task runs the single FUNCTION_RETURN)");
                }
                yield isKind(boundary, BoundaryKind.EXTERNAL_PARAMETER)
                        && matchesDescriptorKind(descriptor, policy)
                    ? Optional.empty()
                    : Optional.of("ASYNC_START(EXTERNAL) parameters must be EXTERNAL_PARAMETER "
                        + "under the descriptor-kind rule");
            }
            default -> Optional.empty();
        };
    }

    private static Optional<String> dynamicAsyncCell(RawOp start, RawOp boundary,
                                                     AsyncStartSource source,
                                                     RuntimeDescriptor completion, int index,
                                                     boolean isReturn, boolean returnRecorded,
                                                     FailurePolicyId policy,
                                                     RuntimeDescriptor descriptor) {
        if (!returnRecorded) {
            return Optional.empty(); // checkAsyncStartCells owns the record-presence defect.
        }
        if (source != AsyncStartSource.DEAL_BODY) {
            return Optional.of("a DYNAMIC ASYNC_START records source DEAL_BODY (the only "
                + "resolution whose caller-recorded return boundary executes); the runtime "
                + "derives the effective source from the resolved binding");
        }
        if (!isReturn) {
            if (index >= 0) {
                return Optional.empty(); // parameters: runtime-selected boundary family.
            }
            return Optional.of("boundary not part of the ASYNC_START parameter/return lists");
        }
        return isKind(boundary, BoundaryKind.FUNCTION_RETURN)
                && completion.equals(descriptor)
                && matchesDescriptorKind(descriptor, policy)
            ? Optional.empty()
            : Optional.of("the DYNAMIC ASYNC_START's recorded task return boundary must be "
                + "FUNCTION_RETURN under the descriptor-kind rule on the completion "
                + "descriptor");
    }

    private static Optional<String> callbackCell(RawUnit unit, RawOp callback, RawOp boundary) {
        RuntimeDescriptor.Func descriptor = parseFuncQuiet(
            optionalString(callback.payload(), "descriptor"));
        if (descriptor == null) {
            return Optional.empty();
        }
        List<OpId> params = parseOpIdList(callback.payload(), "parameterBoundaryOpIds");
        OpId ret = parseOptionalOpId(callback.payload(), "returnBoundaryOpId");
        int index = params.indexOf(boundary.opId());
        boolean isReturn = boundary.opId().equals(ret);
        if (!isReturn && index < 0) {
            return Optional.of("boundary not part of the CALLBACK_INVOKE parameter/return lists");
        }
        FailurePolicyId policy = enumByName(FailurePolicyId.class, boundary.failurePolicy());
        RuntimeDescriptor boundaryDescriptor = parseDescriptorQuiet(
            optionalString(boundary.payload(), "descriptor"));
        if (isReturn) {
            return isKind(boundary, BoundaryKind.DEAL_TO_HOST)
                    && descriptor.returnType().equals(boundaryDescriptor)
                    && matchesDescriptorKind(boundaryDescriptor, policy)
                ? Optional.empty()
                : Optional.of("the callback return must be DEAL_TO_HOST under the "
                    + "descriptor-kind rule on the declared return descriptor");
        }
        return index < descriptor.paramTypes().size()
                && isKind(boundary, BoundaryKind.HOST_TO_DEAL)
                && descriptor.paramTypes().get(index).equals(boundaryDescriptor)
                && matchesDescriptorKind(boundaryDescriptor, policy)
            ? Optional.empty()
            : Optional.of("callback parameters must be HOST_TO_DEAL under the descriptor-kind "
                + "rule on the declared parameter descriptor");
    }

    private static Optional<String> stdlibCell(RawOp boundary) {
        FailurePolicyId policy = enumByName(FailurePolicyId.class, boundary.failurePolicy());
        RuntimeDescriptor descriptor = parseDescriptorQuiet(
            optionalString(boundary.payload(), "descriptor"));
        if (!isKind(boundary, BoundaryKind.STDLIB_PARAMETER)
                && !isKind(boundary, BoundaryKind.STDLIB_RETURN)) {
            return Optional.of("a boundary parented to STDLIB_CALL must be STDLIB_PARAMETER "
                + "or STDLIB_RETURN");
        }
        return matchesDescriptorKind(descriptor, policy)
            ? Optional.empty()
            : Optional.of("STDLIB_PARAMETER/STDLIB_RETURN boundaries use the descriptor-kind rule");
    }

    private static Optional<String> entryCell(RawUnit unit, RawOp entry, RawOp boundary) {
        RuntimeDescriptor.Func signature = parseFuncQuiet(optionalString(entry.payload(), "signature"));
        if (signature == null) {
            return Optional.empty();
        }
        OpId ret = parseOptionalOpId(entry.payload(), "returnBoundaryOpId");
        if (!boundary.opId().equals(ret)) {
            return Optional.of("boundary not the EXTERNAL_ENTRY's return boundary");
        }
        boolean async = isTrue(entry.payload(), "async");
        FailurePolicyId policy = enumByName(FailurePolicyId.class, boundary.failurePolicy());
        RuntimeDescriptor descriptor = parseDescriptorQuiet(
            optionalString(boundary.payload(), "descriptor"));
        if (async) {
            return isKind(boundary, BoundaryKind.FUNCTION_RETURN)
                    && signature.returnType().equals(descriptor)
                    && matchesDescriptorKind(descriptor, policy)
                ? Optional.empty()
                : Optional.of("the async EXTERNAL_ENTRY return must be FUNCTION_RETURN under "
                    + "the descriptor-kind rule on the declared return descriptor");
        }
        return isKind(boundary, BoundaryKind.EXTERNAL_RETURN)
                && signature.returnType().equals(descriptor)
                && matchesDescriptorKind(descriptor, policy)
            ? Optional.empty()
            : Optional.of("the sync EXTERNAL_ENTRY return must be EXTERNAL_RETURN under the "
                + "descriptor-kind rule on the declared return descriptor");
    }

    private static Optional<String> classNewCell(RawUnit unit, RawOp classNew, RawOp boundary) {
        FailurePolicyId policy = enumByName(FailurePolicyId.class, boundary.failurePolicy());
        RuntimeDescriptor descriptor = parseDescriptorQuiet(
            optionalString(boundary.payload(), "descriptor"));
        Optional<BoundaryKind> fieldKind = classNewBoundaryKind(classNew, boundary.opId());
        if (fieldKind.isEmpty()) {
            return Optional.of("boundary not a CLASS_NEW field boundary");
        }
        return matchesDescriptorKind(descriptor, policy)
            ? Optional.empty()
            : Optional.of("CLASS_LITERAL_FIELD boundaries use the "
                + "descriptor-kind rule");
    }

    private static Optional<BoundaryKind> classNewBoundaryKind(RawOp classNew, OpId boundaryOpId) {
        CanonicalJson.Value value = payloadValue(classNew.payload(), "fieldBoundaries");
        if (!(value instanceof CanonicalJson.Arr boundaries)) {
            return Optional.empty();
        }
        for (CanonicalJson.Value item : boundaries.items()) {
            if (!(item instanceof CanonicalJson.Obj boundary)) {
                continue;
            }
            OpId id = parseOptionalOpId(boundary, "boundaryOpId");
            if (boundaryOpId.equals(id)) {
                BoundaryKind kind = enumByName(BoundaryKind.class,
                    optionalString(boundary, "kind"));
                if (kind == BoundaryKind.CLASS_LITERAL_FIELD) {
                    return Optional.of(kind);
                }
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private static boolean classNewHasBoundary(RawOp classNew, OpId boundaryOpId,
                                               BoundaryKind kind) {
        return classNewBoundaryKind(classNew, boundaryOpId).map(k -> k == kind).orElse(false);
    }

    // Direction (b): invocation-shape referenced-boundary and count checks.

    private static Optional<String> checkCallCells(RawUnit unit, RawOp call,
                                                   Map<String, RawUnit> closure) {
        CallMode mode = enumByName(CallMode.class, optionalString(call.payload(), "mode"));
        if (mode == null) {
            return Optional.empty();
        }
        RuntimeDescriptor.Func signature = parseFuncQuiet(optionalString(call.payload(), "signature"));
        if (signature == null) {
            return Optional.empty();
        }
        List<OpId> params = parseOpIdList(call.payload(), "parameterBoundaryOpIds");
        if (params.size() != signature.paramTypes().size()) {
            return Optional.of("CALL parameter boundaries (" + params.size()
                + ") must match the signature parameters (" + signature.paramTypes().size() + ")");
        }
        for (OpId param : params) {
            RawOp resolved = resolveOp(param, unit, closure);
            if (resolved == null) {
                return Optional.of("parameter boundary " + param + " does not resolve");
            }
            if (enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.BOUNDARY) {
                return Optional.of("parameter boundary " + param + " is not a BOUNDARY op");
            }
        }
        OpId ret = parseOptionalOpId(call.payload(), "returnBoundaryOpId");
        KindPayload.DynamicReturnBoundary dynamic = parseDynamicReturnBoundary(call);
        boolean dynamicCallee = isDynamicCallee(call);
        if (dynamicCallee) {
            if (dynamic == null) {
                return Optional.of("a DYNAMIC callee must record its dynamic return-boundary "
                    + "set (dealBodyBoundaryOpId, hostBoundaryOpId, externalBoundaryOpId)");
            }
            if (mode != CallMode.INDIRECT) {
                return Optional.of("a DYNAMIC callee is admissible only under CallMode "
                    + "INDIRECT");
            }
            if (ret != null) {
                return Optional.of("a DYNAMIC CALL records no single returnBoundaryOpId (the "
                    + "dynamic return-boundary set replaces it)");
            }
            Optional<String> calleeClass = dynamicCalleeClassClause(unit, call,
                "DYNAMIC CALL");
            if (calleeClass.isPresent()) {
                return calleeClass;
            }
            return checkDynamicReturnCells(unit, call, dynamic, signature, closure);
        }
        if (recordsDynamicReturnBoundary(call)) {
            return Optional.of("only a DYNAMIC callee records the dynamic return-boundary set");
        }
        BindingInfo binding = resolveCalleeBinding(unit, call, closure);
        boolean sharedBodyExternal = binding != null
            && "externalFunction".equals(binding.shape())
            && "SHARED_BODY".equals(binding.executionOwner());
        if (sharedBodyExternal) {
            if (ret != null) {
                return Optional.of("a SHARED_BODY external CALL must carry no caller-side "
                    + "return boundary");
            }
            return Optional.empty();
        }
        if (mode == CallMode.EXTERNAL && binding == null) {
            return Optional.empty();
        }
        if (ret == null) {
            if (binding != null && "adapter".equals(binding.shape())) {
                OpId entryRef = parseOptionalOpId(call.payload(), "externalEntryRef");
                RawBinding source = adapterExternalSource(unit, call);
                if (entryRef != null && source != null
                        && "SHARED_BODY".equals(source.executionOwner())
                        && entryRef.module().path().equals(source.modulePath())) {
                    RawOp entry = resolveOp(entryRef, unit, closure);
                    RuntimeDescriptor.Func entrySignature = entry == null ? null
                        : parseFuncQuiet(optionalString(entry.payload(), "signature"));
                    if (entry != null && enumByName(SemanticOpKind.class, entry.kind())
                            == SemanticOpKind.EXTERNAL_ENTRY && entrySignature != null
                            && source.exportName().equals(optionalString(entry.payload(), "exportName"))
                            && signature.returnType().equals(entrySignature.returnType())) {
                        return Optional.empty();
                    }
                    if (closure.isEmpty() && !entryRef.module().path().equals(unit.modulePath())) {
                        return Optional.empty(); // Foreign reference is checked at project admission.
                    }
                }
            }
            return Optional.of("the CALL must carry its single return boundary");
        }
        RawOp resolved = resolveOp(ret, unit, closure);
        if (resolved == null
                || enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.BOUNDARY) {
            return Optional.of("return boundary " + ret + " does not resolve to a BOUNDARY op");
        }
        return Optional.empty();
    }

    private static Optional<String> checkDynamicReturnCells(RawUnit unit, RawOp call,
                                                            KindPayload.DynamicReturnBoundary dynamic,
                                                            RuntimeDescriptor.Func signature,
                                                            Map<String, RawUnit> closure) {
        OpId dealEntry = dynamic.dealBodyBoundaryOpId();
        OpId hostEntry = dynamic.hostBoundaryOpId();
        OpId externalEntry = dynamic.externalBoundaryOpId();
        if (dealEntry.equals(hostEntry) || dealEntry.equals(externalEntry)
                || hostEntry.equals(externalEntry)) {
            return Optional.of("the DYNAMIC CALL's three dynamic return-boundary entries must "
                + "be mutually distinct");
        }
        Optional<String> deal = dynamicDealReturnCell(unit, call, dealEntry, signature, closure);
        if (deal.isPresent()) {
            return deal;
        }
        Optional<String> host = dynamicHostReturnCell(unit, call, hostEntry, signature, closure);
        if (host.isPresent()) {
            return host;
        }
        return dynamicExternalReturnCell(unit, call, externalEntry, signature, closure);
    }

    /** A resolved recorded dynamic return entry: the BOUNDARY op, or the resolution failure. */
    private record ResolvedDynamicEntry(RawOp boundary, String failure) {

        static ResolvedDynamicEntry of(RawUnit unit, OpId entry,
                                       Map<String, RawUnit> closure) {
            RawOp resolved = resolveOp(entry, unit, closure);
            if (resolved == null) {
                if (closure.isEmpty()
                        && !entry.module().path().equals(unit.modulePath())) {
                    return new ResolvedDynamicEntry(null, null); // unit-level: indeterminate.
                }
                return new ResolvedDynamicEntry(null,
                    "dynamic return boundary " + entry + " does not resolve");
            }
            if (enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.BOUNDARY) {
                return new ResolvedDynamicEntry(null,
                    "dynamic return boundary " + entry + " is not a BOUNDARY op");
            }
            return new ResolvedDynamicEntry(resolved, null);
        }
    }

    /** The DEAL-body cell of a DYNAMIC CALL (direction (b)). */
    private static Optional<String> dynamicDealReturnCell(RawUnit unit, RawOp call, OpId entry,
                                                          RuntimeDescriptor.Func signature,
                                                          Map<String, RawUnit> closure) {
        ResolvedDynamicEntry resolved = ResolvedDynamicEntry.of(unit, entry, closure);
        if (resolved.failure() != null) {
            return Optional.of(resolved.failure());
        }
        if (resolved.boundary() == null) {
            return Optional.empty(); // unit-level: foreign-module entries are indeterminate.
        }
        RawOp boundary = resolved.boundary();
        FailurePolicyId policy = enumByName(FailurePolicyId.class, boundary.failurePolicy());
        RuntimeDescriptor descriptor = parseDescriptorQuiet(
            optionalString(boundary.payload(), "descriptor"));
        if (!isKind(boundary, BoundaryKind.FUNCTION_RETURN)) {
            return Optional.of("the DYNAMIC CALL's DEAL-body return boundary must be "
                + "FUNCTION_RETURN");
        }
        if (!signature.returnType().equals(descriptor)
                || !matchesDescriptorKind(descriptor, policy)) {
            return Optional.of("the DYNAMIC CALL's DEAL-body FUNCTION_RETURN boundary must "
                + "check the declared return descriptor under the descriptor-kind rule");
        }
        RawOp parent = resolveParent(boundary, unit, closure);
        if (parent == null
                || enumByName(SemanticOpKind.class, parent.kind()) != SemanticOpKind.RETURN
                || !call.opId().equals(parseOptionalOpId(parent.payload(),
                    "enclosingInvocationOpId"))) {
            return Optional.of("the DYNAMIC CALL's DEAL-body return boundary must be parented "
                + "to a RETURN naming the CALL");
        }
        return Optional.empty();
    }

    /** The host cell of a DYNAMIC CALL (direction (b)). */
    private static Optional<String> dynamicHostReturnCell(RawUnit unit, RawOp call, OpId entry,
                                                          RuntimeDescriptor.Func signature,
                                                          Map<String, RawUnit> closure) {
        ResolvedDynamicEntry resolved = ResolvedDynamicEntry.of(unit, entry, closure);
        if (resolved.failure() != null) {
            return Optional.of(resolved.failure());
        }
        if (resolved.boundary() == null) {
            return Optional.empty();
        }
        RawOp boundary = resolved.boundary();
        FailurePolicyId policy = enumByName(FailurePolicyId.class, boundary.failurePolicy());
        RuntimeDescriptor descriptor = parseDescriptorQuiet(
            optionalString(boundary.payload(), "descriptor"));
        if (!isKind(boundary, BoundaryKind.HOST_TO_DEAL)
                || policy != FailurePolicyId.HOST_SYNC_RETURN
                || !signature.returnType().equals(descriptor)) {
            return Optional.of("the DYNAMIC CALL's host return boundary must be HOST_TO_DEAL "
                + "+ HOST_SYNC_RETURN on the declared return descriptor");
        }
        return Optional.empty();
    }

    /** The retained-ABI external cell of a DYNAMIC CALL (direction (b)). */
    private static Optional<String> dynamicExternalReturnCell(RawUnit unit, RawOp call,
                                                              OpId entry,
                                                              RuntimeDescriptor.Func signature,
                                                              Map<String, RawUnit> closure) {
        ResolvedDynamicEntry resolved = ResolvedDynamicEntry.of(unit, entry, closure);
        if (resolved.failure() != null) {
            return Optional.of(resolved.failure());
        }
        if (resolved.boundary() == null) {
            return Optional.empty();
        }
        RawOp boundary = resolved.boundary();
        FailurePolicyId policy = enumByName(FailurePolicyId.class, boundary.failurePolicy());
        RuntimeDescriptor descriptor = parseDescriptorQuiet(
            optionalString(boundary.payload(), "descriptor"));
        if (!isKind(boundary, BoundaryKind.EXTERNAL_RETURN)
                || !signature.returnType().equals(descriptor)
                || !matchesDescriptorKind(descriptor, policy)) {
            return Optional.of("the DYNAMIC CALL's retained-ABI return boundary must be "
                + "EXTERNAL_RETURN under the descriptor-kind rule on the declared return "
                + "descriptor");
        }
        return Optional.empty();
    }

    private static Optional<String> checkAsyncStartCells(RawUnit unit, RawOp start,
                                                         Map<String, RawUnit> closure) {
        ParameterBoundaryMode mode = enumByName(ParameterBoundaryMode.class,
            optionalString(start.payload(), "parameterBoundaryMode"));
        if (mode == null) {
            return Optional.empty();
        }
        List<OpId> params = parseOpIdList(start.payload(), "parameterBoundaryOpIds");
        BindingInfo binding = resolveCalleeBinding(unit, start, closure);
        if (mode == ParameterBoundaryMode.ELIDED_BY_ADAPTER) {
            if (!params.isEmpty()) {
                return Optional.of("the nested source ASYNC_START of an adapter-over-async task "
                    + "runs zero parameter boundaries (ELIDED_BY_ADAPTER)");
            }
        } else if (binding != null && !"loweredBody".equals(binding.shape())) {
            int expected = expectedParamCount(binding);
            if (expected >= 0 && params.size() != expected) {
                return Optional.of("ASYNC_START parameter boundaries (" + params.size()
                    + ") must match the resolved signature parameters (" + expected + ")");
            }
        }
        for (OpId param : params) {
            RawOp resolved = resolveOp(param, unit, closure);
            if (resolved == null) {
                return Optional.of("parameter boundary " + param + " does not resolve");
            }
            if (enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.BOUNDARY) {
                return Optional.of("parameter boundary " + param + " is not a BOUNDARY op");
            }
        }
        OpId ret = parseOptionalOpId(start.payload(), "returnBoundaryOpId");
        if (binding == null) {
            if (isDynamicCallee(start)) {
                if (ret == null) {
                    return Optional.of("a DYNAMIC ASYNC_START must record its DEAL_BODY task "
                        + "return boundary (the DEAL_BODY resolution executes exactly one "
                        + "FUNCTION_RETURN; host/external/adapter resolutions execute zero "
                        + "caller-side return boundaries)");
                }
                RawOp resolved = resolveOp(ret, unit, closure);
                if (resolved == null) {
                    if (closure.isEmpty()
                            && !ret.module().path().equals(unit.modulePath())) {
                        return Optional.empty(); // unit-level: foreign entries indeterminate.
                    }
                    return Optional.of("return boundary " + ret + " does not resolve");
                }
                if (enumByName(SemanticOpKind.class, resolved.kind())
                        != SemanticOpKind.BOUNDARY) {
                    return Optional.of("return boundary " + ret
                        + " does not resolve to a BOUNDARY op");
                }
                RuntimeDescriptor completion = parseDescriptorQuiet(
                    optionalString(start.payload(), "completionDescriptor"));
                if (completion == null) {
                    return Optional.empty(); // R-ENUM owns a malformed completion descriptor.
                }
                FailurePolicyId policy = enumByName(FailurePolicyId.class,
                    resolved.failurePolicy());
                RuntimeDescriptor descriptor = parseDescriptorQuiet(
                    optionalString(resolved.payload(), "descriptor"));
                if (!isKind(resolved, BoundaryKind.FUNCTION_RETURN)
                        || !completion.equals(descriptor)
                        || !matchesDescriptorKind(descriptor, policy)) {
                    return Optional.of("the DYNAMIC ASYNC_START's recorded task return "
                        + "boundary must be FUNCTION_RETURN under the descriptor-kind rule "
                        + "on the completion descriptor");
                }
                RawOp parent = resolveParent(resolved, unit, closure);
                if (parent == null
                        || enumByName(SemanticOpKind.class, parent.kind())
                            != SemanticOpKind.RETURN
                        || !start.opId().equals(parseOptionalOpId(parent.payload(),
                            "enclosingInvocationOpId"))) {
                    return Optional.of("the DYNAMIC ASYNC_START's recorded task return "
                        + "boundary must be parented to a RETURN naming the ASYNC_START");
                }
                Optional<String> calleeClass = dynamicCalleeClassClause(unit, start,
                    "DYNAMIC ASYNC_START");
                if (calleeClass.isPresent()) {
                    return calleeClass;
                }
            }
            return Optional.empty();
        }
        boolean expectsReturn = "loweredBody".equals(binding.shape());
        if (expectsReturn) {
            if (ret == null) {
                return Optional.of("ASYNC_START(DEAL_BODY) must carry its body-task return "
                    + "boundary");
            }
            RawOp resolved = resolveOp(ret, unit, closure);
            if (resolved == null
                    || enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.BOUNDARY) {
                return Optional.of("return boundary " + ret + " does not resolve to a BOUNDARY op");
            }
        } else if (ret != null) {
            return Optional.of("this ASYNC_START resolution runs zero return boundaries");
        }
        return Optional.empty();
    }

    private static int expectedParamCount(BindingInfo binding) {
        switch (binding.shape()) {
            case "adapter" -> {
                RuntimeDescriptor.Func target = parseFuncQuiet(binding.targetSignature());
                return target == null ? -1 : target.paramTypes().size();
            }
            case "hostFunction", "hostFunctionValue", "externalFunction" -> {
                RuntimeDescriptor.Func descriptor = parseFuncQuiet(binding.descriptor());
                return descriptor == null ? -1 : descriptor.paramTypes().size();
            }
            default -> {
                return -1;
            }
        }
    }

    private static Optional<String> checkCallbackCells(RawUnit unit, RawOp callback) {
        RuntimeDescriptor.Func descriptor = parseFuncQuiet(
            optionalString(callback.payload(), "descriptor"));
        if (descriptor == null) {
            return Optional.empty();
        }
        List<OpId> params = parseOpIdList(callback.payload(), "parameterBoundaryOpIds");
        if (params.size() != descriptor.paramTypes().size()) {
            return Optional.of("CALLBACK_INVOKE parameter boundaries (" + params.size()
                + ") must match the descriptor parameters (" + descriptor.paramTypes().size()
                + ")");
        }
        for (OpId param : params) {
            RawOp resolved = resolveOp(param, unit, Map.of());
            if (resolved == null
                    || enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.BOUNDARY) {
                return Optional.of("parameter boundary " + param + " does not resolve to a "
                    + "BOUNDARY op");
            }
        }
        OpId ret = parseOptionalOpId(callback.payload(), "returnBoundaryOpId");
        if (ret == null) {
            return Optional.of("CALLBACK_INVOKE must carry its single return boundary");
        }
        RawOp resolved = resolveOp(ret, unit, Map.of());
        if (resolved == null
                || enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.BOUNDARY) {
            return Optional.of("return boundary " + ret + " does not resolve to a BOUNDARY op");
        }
        return Optional.empty();
    }

    private static Optional<String> checkAwaitCells(RawUnit unit, RawOp await) {
        OpId completion = parseOptionalOpId(await.payload(), "completionBoundaryOpId");
        if (completion == null) {
            return Optional.of("AWAIT must carry its single completion boundary");
        }
        RawOp resolved = resolveOp(completion, unit, Map.of());
        if (resolved == null
                || enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.BOUNDARY) {
            return Optional.of("completion boundary " + completion + " does not resolve to a "
                + "BOUNDARY op");
        }
        return Optional.empty();
    }

    private static Optional<String> checkEntryCells(RawUnit unit, RawOp entry) {
        OpId ret = parseOptionalOpId(entry.payload(), "returnBoundaryOpId");
        if (ret == null) {
            return Optional.of("EXTERNAL_ENTRY must carry its single return boundary");
        }
        RawOp resolved = resolveOp(ret, unit, Map.of());
        if (resolved == null
                || enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.BOUNDARY) {
            return Optional.of("return boundary " + ret + " does not resolve to a BOUNDARY op");
        }
        return Optional.empty();
    }

    private static Optional<String> checkClassNewCells(RawUnit unit, RawOp classNew) {
        CanonicalJson.Value value = payloadValue(classNew.payload(), "fieldBoundaries");
        if (!(value instanceof CanonicalJson.Arr boundaries)) {
            return Optional.empty();
        }
        for (CanonicalJson.Value item : boundaries.items()) {
            if (!(item instanceof CanonicalJson.Obj boundary)) {
                continue;
            }
            OpId id = parseOptionalOpId(boundary, "boundaryOpId");
            if (id == null) {
                return Optional.of("a CLASS_NEW field boundary entry without a boundary op id");
            }
            RawOp resolved = resolveOp(id, unit, Map.of());
            if (resolved == null
                    || enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.BOUNDARY) {
                return Optional.of("field boundary " + id + " does not resolve to a BOUNDARY op");
            }
            BoundaryKind kind = enumByName(BoundaryKind.class, optionalString(boundary, "kind"));
            if (kind != BoundaryKind.CLASS_LITERAL_FIELD) {
                return Optional.of("a CLASS_NEW field boundary entry must carry "
                    + "CLASS_LITERAL_FIELD, got "
                    + optionalString(boundary, "kind"));
            }
        }
        return Optional.empty();
    }

    private static Optional<String> checkArrayNewCells(RawUnit unit, RawOp arrayNew) {
        CanonicalJson.Value valuesValue = payloadValue(arrayNew.payload(), "values");
        CanonicalJson.Value boundariesValue = payloadValue(arrayNew.payload(), "elementBoundaryOpIds");
        if (!(valuesValue instanceof CanonicalJson.Arr values)
                || !(boundariesValue instanceof CanonicalJson.Arr boundaries)) {
            return Optional.empty();
        }
        if (values.items().size() != boundaries.items().size()) {
            return Optional.of("ARRAY_NEW element boundaries must match the element count");
        }
        for (CanonicalJson.Value item : boundaries.items()) {
            if (!(item instanceof CanonicalJson.Obj boundaryObj)) {
                return Optional.of("ARRAY_NEW element boundary entry is not an op id object");
            }
            OpId id = parseOpId(boundaryObj);
            RawOp resolved = resolveOp(id, unit, Map.of());
            if (resolved == null
                    || enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.BOUNDARY) {
                return Optional.of("element boundary " + id + " does not resolve to a BOUNDARY op");
            }
        }
        return Optional.empty();
    }

    private static Optional<String> checkIndexReadCells(RawUnit unit, RawOp indexRead) {
        OpId boundary = parseOptionalOpId(indexRead.payload(), "elementBoundaryOpId");
        if (boundary == null) {
            return Optional.of("INDEX_READ must carry its element boundary");
        }
        RawOp resolved = resolveOp(boundary, unit, Map.of());
        if (resolved == null
                || enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.BOUNDARY) {
            return Optional.of("element boundary " + boundary + " does not resolve to a BOUNDARY op");
        }
        return Optional.empty();
    }

    // Shared resolution helpers for the boundary rule.

    /** True iff the invocation's callee reference is the closed {@code dynamic} shape. */
    private static boolean isDynamicCallee(RawOp invocation) {
        CanonicalJson.Value calleeValue = payloadValue(invocation.payload(), "callee");
        if (!(calleeValue instanceof CanonicalJson.Obj callee)) {
            return false;
        }
        return "dynamic".equals(optionalString(callee, "type"));
    }

    private static Optional<String> dynamicCalleeClassClause(RawUnit unit, RawOp invocation,
                                                             String site) {
        BindingInfo callee = dynamicCalleeRegistration(unit, invocation);
        if (callee == null || "loweredBody".equals(callee.shape())
                || "dynamicFunctionValue".equals(callee.shape())
                || runtimeResolvedAdapter(callee)) {
            return Optional.empty();
        }
        return Optional.of("the " + site + " op " + invocation.opId()
            + " resolves its callee value to the static class '" + callee.shape()
            + "': a Dynamic callee admits the producer rule's dynamic registration, a"
            + " same-walk loweredBody registration, or an adapter value"
            + " (a statically classified callee belongs to the"
            + " Static/Indirect arms of the closed call table)");
    }

    /** An adapter value can carry a dynamically resolved source class. */
    private static boolean runtimeResolvedAdapter(BindingInfo callee) {
        return "adapter".equals(callee.shape());
    }

    /**
     * The registration shape of one dynamic invocation's callee value in
     * its own unit, or {@code null} when the value carries no registration
     * (the producer rule's admitted absent case) or the callee record is
     * malformed (R-ENUM owns that).
     */
    private static BindingInfo dynamicCalleeRegistration(RawUnit unit, RawOp invocation) {
        CanonicalJson.Value calleeValue = payloadValue(invocation.payload(), "callee");
        if (!(calleeValue instanceof CanonicalJson.Obj callee)) {
            return null;
        }
        CanonicalJson.Value idValue = payloadValue(callee, "callee");
        if (!(idValue instanceof CanonicalJson.Obj idObj)) {
            return null;
        }
        ValueId calleeId;
        try {
            calleeId = parseValueId(idObj);
        } catch (RuntimeException e) {
            return null;
        }
        RawBinding binding = bindingForAllocation(unit, calleeId.id());
        return binding == null ? null : BindingInfo.fromBinding(binding);
    }

    /**
     * Parses the recorded dynamic return-boundary set of a CALL
     * ({@code null} when absent or malformed — the per-cell and
     * record-presence defects then fall to the rule arms that own them).
     */
    private static KindPayload.DynamicReturnBoundary parseDynamicReturnBoundary(RawOp call) {
        CanonicalJson.Value value = payloadValue(call.payload(), "dynamicReturnBoundary");
        if (!(value instanceof CanonicalJson.Obj record)) {
            return null;
        }
        OpId deal = parseRecordOpId(record, "dealBodyBoundaryOpId");
        OpId host = parseRecordOpId(record, "hostBoundaryOpId");
        OpId external = parseRecordOpId(record, "externalBoundaryOpId");
        if (deal == null || host == null || external == null) {
            return null;
        }
        return new KindPayload.DynamicReturnBoundary(deal, host, external);
    }

    /**
     * True iff the CALL payload carries a non-null
     * {@code dynamicReturnBoundary} value — presence, not parse success:
     * the pinned exclusivity 'only a DYNAMIC callee records the dynamic
     * return-boundary set' fires for a non-Dynamic callee even when the
     * recorded object is malformed (the canonical rendering carries an
     * absent record as JSON {@code null}).
     */
    private static boolean recordsDynamicReturnBoundary(RawOp call) {
        CanonicalJson.Value value = payloadValue(call.payload(), "dynamicReturnBoundary");
        return value != null && !(value instanceof CanonicalJson.Null);
    }

    /** Parses one op-id entry of a payload record object ({@code null} when absent/malformed). */
    private static OpId parseRecordOpId(CanonicalJson.Obj record, String key) {
        CanonicalJson.Value value = payloadValue(record, key);
        if (!(value instanceof CanonicalJson.Obj idObj)) {
            return null;
        }
        try {
            return parseOpId(idObj);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Parses a BOUNDARY payload's input identity ({@code null} when absent/malformed). */
    private static ValueId parseBoundaryInput(RawOp boundary) {
        CanonicalJson.Value value = payloadValue(boundary.payload(), "input");
        if (!(value instanceof CanonicalJson.Obj inputObj)) {
            return null;
        }
        try {
            return parseValueId(inputObj);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The callee binding resolved like CALL(INDIRECT)/ASYNC_START: static inline or via functionBindings. */
    private static BindingInfo resolveCalleeBinding(RawUnit unit, RawOp invocation,
                                                    Map<String, RawUnit> closure) {
        CanonicalJson.Value calleeValue = payloadValue(invocation.payload(), "callee");
        if (!(calleeValue instanceof CanonicalJson.Obj callee)) {
            return null;
        }
        String type = optionalString(callee, "type");
        if ("static".equals(type)) {
            CanonicalJson.Value bindingValue = payloadValue(callee, "binding");
            if (bindingValue instanceof CanonicalJson.Obj binding) {
                return BindingInfo.fromJson(binding);
            }
            return null;
        }
        if ("indirect".equals(type)) {
            CanonicalJson.Value calleeIdValue = payloadValue(callee, "callee");
            if (!(calleeIdValue instanceof CanonicalJson.Obj calleeObj)) {
                return null;
            }
            ValueId calleeId = parseValueId(calleeObj);
            RawBinding binding = bindingForAllocation(unit, calleeId.id());
            return binding == null ? null : BindingInfo.fromBinding(binding);
        }
        return null;
    }

    /** Follows only recorded retained values to a shared-body external source. */
    private static RawBinding adapterExternalSource(RawUnit unit, RawOp call) {
        CanonicalJson.Value rawCallee = payloadValue(call.payload(), "callee");
        if (!(rawCallee instanceof CanonicalJson.Obj callee)) return null;
        RawSourceRef source;
        if ("static".equals(optionalString(callee, "type"))) {
            CanonicalJson.Value rawBinding = payloadValue(callee, "binding");
            if (!(rawBinding instanceof CanonicalJson.Obj binding)) return null;
            CanonicalJson.Value rawSource = payloadValue(binding, "sourceRef");
            if (!(rawSource instanceof CanonicalJson.Obj value)
                    || !"value".equals(optionalString(value, "type"))) return null;
            CanonicalJson.Value rawId = payloadValue(value, "value");
            if (!(rawId instanceof CanonicalJson.Obj id)) return null;
            source = new RawSourceRef.Value(parseValueId(id));
        } else {
            CanonicalJson.Value rawId = payloadValue(callee, "callee");
            if (!(rawId instanceof CanonicalJson.Obj id)) return null;
            RawBinding binding = bindingForAllocation(unit, parseValueId(id).id());
            if (binding == null || !"adapter".equals(binding.shape())) return null;
            source = binding.sourceRef();
        }
        Set<Long> visited = new LinkedHashSet<>();
        while (source instanceof RawSourceRef.Value value && visited.add(value.value().id())) {
            RawBinding binding = bindingForAllocation(unit, value.value().id());
            if (binding == null) return null;
            if ("externalFunction".equals(binding.shape())) return binding;
            if (!"adapter".equals(binding.shape())) return null;
            source = binding.sourceRef();
        }
        return null;
    }

    /** The resolved binding shape plus the closed owner/mode positions. */
    private record BindingInfo(String shape, String executionOwner, String targetSignature,
                               String descriptor, String exportName, String captureMode) {

        static BindingInfo fromJson(CanonicalJson.Obj binding) {
            return new BindingInfo(optionalString(binding, "type"),
                optionalString(binding, "executionOwner"),
                optionalString(binding, "targetSignature"),
                optionalString(binding, "descriptor"),
                optionalString(binding, "exportName"),
                optionalString(binding, "captureMode"));
        }

        static BindingInfo fromBinding(RawBinding binding) {
            return new BindingInfo(binding.shape(), binding.executionOwner(),
                binding.targetSignature(), binding.descriptor(), binding.exportName(),
                binding.captureMode());
        }
    }

    private static RawOp resolveLocalParent(RawOp op, RawUnit unit,
                                            Map<String, RawUnit> closure,
                                            Map<OpId, RawOp> localOps) {
        OpId parent = op.parentOpId();
        return parent == null ? null : parent.module().path().equals(unit.modulePath())
            ? localOps.get(parent) : resolveOp(parent, unit, closure);
    }

    private static RawOp resolveParent(RawOp op, RawUnit unit, Map<String, RawUnit> closure) {
        return op.parentOpId() == null ? null : resolveOp(op.parentOpId(), unit, closure);
    }

    private static RawOp resolveOp(OpId opId, RawUnit unit, Map<String, RawUnit> closure) {
        RawUnit owner = opId.module().path().equals(unit.modulePath())
            ? unit : closure.get(opId.module().path());
        if (owner == null) {
            return null;
        }
        return owner.operation(opId);
    }

    private static boolean isKind(RawOp op, BoundaryKind kind) {
        return enumByName(BoundaryKind.class, optionalString(op.payload(), "kind")) == kind;
    }

    // -- R-ELIDED-PLACEMENT -----------------------------------------------------

    private static Optional<CompilerDiagnostic> checkElidedPlacement(RawUnit unit,
                                                                     ComparisonFacts facts) {
        for (RawOp op : unit.ops()) {
            if (enumByName(SemanticOpKind.class, op.kind()) != SemanticOpKind.ASYNC_START) {
                continue;
            }
            ParameterBoundaryMode mode = enumByName(ParameterBoundaryMode.class,
                optionalString(op.payload(), "parameterBoundaryMode"));
            if (mode == null || mode != ParameterBoundaryMode.ELIDED_BY_ADAPTER) {
                continue;
            }
            RawOp parent = resolveParent(op, unit, Map.of());
            if (parent == null) {
                return fail(op, unit, facts, R_ELIDED_PLACEMENT, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_ELIDED_PLACEMENT, "ELIDED_BY_ADAPTER with no parent op"));
            }
            if (enumByName(SemanticOpKind.class, parent.kind()) != SemanticOpKind.ASYNC_START) {
                return fail(op, unit, facts, R_ELIDED_PLACEMENT, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_ELIDED_PLACEMENT, "ELIDED_BY_ADAPTER parented to "
                        + parent.kind() + ", not the outer ASYNC_START of an adapter-over-async task"));
            }
            BindingInfo binding = resolveCalleeBinding(unit, parent, Map.of());
            if (binding == null || !"adapter".equals(binding.shape())) {
                return fail(op, unit, facts, R_ELIDED_PLACEMENT, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_ELIDED_PLACEMENT, "ELIDED_BY_ADAPTER outside the nested source "
                        + "ASYNC_START of an adapter-over-async task (the outer op's callee "
                        + "does not resolve to an AdapterBinding)"));
            }
        }
        return Optional.empty();
    }

    // -- R-FUNCTION-BINDING -----------------------------------------------------

    private static Optional<CompilerDiagnostic> checkFunctionBinding(RawUnit unit,
                                                                     ComparisonFacts facts) {
        for (RawOp op : unit.ops()) {
            if (op.resultValue() == null || op.resultType() == null) {
                continue;
            }
            RuntimeDescriptor resultType = parseDescriptorQuiet(op.resultType());
            if (!(resultType instanceof RuntimeDescriptor.Func)) {
                continue;
            }
            long id = op.resultValue().id();
            if (unit.registrations(id).size() != 1) {
                return fail(op, unit, facts, R_FUNCTION_BINDING,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_FUNCTION_BINDING, "function-typed result ValueId " + id
                        + " without exactly one FunctionExecutionBinding"));
            }
        }

        for (RawBinding binding : unit.bindings()) {
            if (!"hostFunctionValue".equals(binding.shape())) {
                continue;
            }
            if (binding.materializingBoundaryOpId() == null) {
                return fail((RawOp) null, unit, facts, R_FUNCTION_BINDING,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_FUNCTION_BINDING, "the HostFunctionValue registration key "
                        + binding.allocationId() + " carries no materializingBoundaryOpId "
                        + "(the correlation id naming its producing host crossing)"));
            }
            RawOp crossing = unit.operation(binding.materializingBoundaryOpId());
            if (crossing == null
                    || enumByName(SemanticOpKind.class, crossing.kind()) != SemanticOpKind.BOUNDARY
                    || enumByName(BoundaryKind.class, optionalString(crossing.payload(), "kind"))
                        != BoundaryKind.HOST_TO_DEAL) {
                return fail(crossing, unit, facts, R_FUNCTION_BINDING,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_FUNCTION_BINDING, "the HostFunctionValue registration key "
                        + binding.allocationId() + " names materializingBoundaryOpId "
                        + binding.materializingBoundaryOpId() + ", which does not resolve to "
                        + "a HOST_TO_DEAL boundary op of the unit"));
            }
            RuntimeDescriptor descriptor = parseDescriptorQuiet(
                optionalString(crossing.payload(), "descriptor"));
            if (!(descriptor instanceof RuntimeDescriptor.Func)
                    || !descriptor.canonicalSpecText().equals(binding.descriptor())) {
                return fail(crossing, unit, facts, R_FUNCTION_BINDING,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_FUNCTION_BINDING, "the HostFunctionValue registration key "
                        + binding.allocationId() + " descriptor does not equal its "
                        + "materializing crossing's function descriptor"));
            }
            ValueId input = parseBoundaryInput(crossing);
            if (input == null || input.id() != binding.allocationId()) {
                return fail(crossing, unit, facts, R_FUNCTION_BINDING,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_FUNCTION_BINDING, "the HostFunctionValue registration key "
                        + binding.allocationId() + " materializing crossing does not carry "
                        + "the registered allocation identity as its input"));
            }
        }
        // Direction (ii): every function-typed HOST_TO_DEAL crossing (a
        // CALLBACK_INVOKE parameter or a host call's sync return)
        // registers exactly one HostFunctionValue binding keyed by the
        // crossing's input allocation identity, with
        // materializingBoundaryOpId naming the producing crossing op and
        // the registration descriptor equal to the crossing's checked
        // descriptor. The runtime resolves later calls through the same
        // identity on exactly that registration — a missing correlation
        // is invalid IR. A dynamic call's recorded host cell is a selector
        // of the dynamic return-boundary set, never a producing crossing:
        // the call-result arm keys the call's own function-typed result
        // with its single dynamic registration (M2 item 2), so the recorded
        // cell is outside the producing-crossing clause.
        java.util.Set<OpId> recordedDynamicHostCells = new java.util.HashSet<>();
        for (RawOp candidate : unit.ops()) {
            if (enumByName(SemanticOpKind.class, candidate.kind()) != SemanticOpKind.CALL) {
                continue;
            }
            KindPayload.DynamicReturnBoundary recorded =
                parseDynamicReturnBoundary(candidate);
            if (recorded != null) {
                recordedDynamicHostCells.add(recorded.hostBoundaryOpId());
            }
        }
        for (RawOp op : unit.ops()) {
            if (enumByName(SemanticOpKind.class, op.kind()) != SemanticOpKind.BOUNDARY) {
                continue;
            }
            if (enumByName(BoundaryKind.class, optionalString(op.payload(), "kind"))
                    != BoundaryKind.HOST_TO_DEAL) {
                continue;
            }
            RuntimeDescriptor descriptor = parseDescriptorQuiet(
                optionalString(op.payload(), "descriptor"));
            if (!(descriptor instanceof RuntimeDescriptor.Func)) {
                continue;
            }
            if (recordedDynamicHostCells.contains(op.opId())) {
                continue;
            }
            ValueId input = parseBoundaryInput(op);
            if (input == null) {
                return fail(op, unit, facts, R_FUNCTION_BINDING,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_FUNCTION_BINDING, "the function-typed HOST_TO_DEAL crossing op "
                        + op.opId() + " carries no input allocation identity"));
            }
            long matches = 0;
            for (RawBinding binding : unit.registrations(input.id())) {
                if ("hostFunctionValue".equals(binding.shape())
                        && op.opId().equals(binding.materializingBoundaryOpId())
                        && descriptor.canonicalSpecText().equals(binding.descriptor())) {
                    matches++;
                }
            }
            if (matches != 1) {
                return fail(op, unit, facts, R_FUNCTION_BINDING,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_FUNCTION_BINDING, "the function-typed HOST_TO_DEAL crossing op "
                        + op.opId() + " materializing input identity " + input
                        + " has no matching HostFunctionValue registration (exactly one "
                        + "registration keyed by the crossing input with "
                        + "materializingBoundaryOpId == the crossing op and the crossing's "
                        + "descriptor)"));
            }
        }
        // Direction (iii): the dynamic-function-value materialization
        // correlation. A DynamicFunctionValue registration names no
        // statically known class, so its producing op is the single
        // correlation channel: the named op must exist in the unit, its
        // result identity must be the registration key, and its result
        // descriptor must equal the registered descriptor. A missing
        // correlation is invalid IR.
        for (RawBinding binding : unit.bindings()) {
            if (!"dynamicFunctionValue".equals(binding.shape())) {
                continue;
            }
            if (binding.materializingBoundaryOpId() == null) {
                return fail((RawOp) null, unit, facts, R_FUNCTION_BINDING,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_FUNCTION_BINDING, "the DynamicFunctionValue registration key "
                        + binding.allocationId() + " carries no materializingBoundaryOpId "
                        + "(the correlation id naming its producing op)"));
            }
            RawOp producing = unit.operation(binding.materializingBoundaryOpId());
            if (producing == null) {
                return fail((RawOp) null, unit, facts, R_FUNCTION_BINDING,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_FUNCTION_BINDING, "the DynamicFunctionValue registration key "
                        + binding.allocationId() + " names materializingBoundaryOpId "
                        + binding.materializingBoundaryOpId() + ", which does not resolve "
                        + "to an op of the unit"));
            }
            if (producing.resultValue() == null
                    || producing.resultValue().id() != binding.allocationId()) {
                return fail(producing, unit, facts, R_FUNCTION_BINDING,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_FUNCTION_BINDING, "the DynamicFunctionValue registration key "
                        + binding.allocationId() + " materializing op "
                        + binding.materializingBoundaryOpId() + " does not carry the "
                        + "registered allocation identity as its result"));
            }
            RuntimeDescriptor descriptor = parseDescriptorQuiet(producing.resultType());
            if (!(descriptor instanceof RuntimeDescriptor.Func)
                    || !descriptor.canonicalSpecText().equals(binding.descriptor())) {
                return fail(producing, unit, facts, R_FUNCTION_BINDING,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_FUNCTION_BINDING, "the DynamicFunctionValue registration key "
                        + binding.allocationId() + " descriptor does not equal its "
                        + "producing op's result descriptor"));
            }
        }
        // Direction (iv): the DynamicFunctionValue callee-position
        // exclusivity. A registration whose execution class is resolved
        // from the materialized carrier at execution names no statically
        // known class, so it is a Dynamic-arm callee only: a CALL or
        // ASYNC_START whose callee resolves to it through a static or
        // indirect callee position is a producer defect (the lowering
        // produces the Dynamic callee for exactly these values, and the
        // runtime dispatch would otherwise have to invent a class for a
        // callee the lowering never classified). The static callee
        // spelling is rejected earlier by the closed nested shape
        // enumeration (R-ENUM); this clause closes the indirect
        // identity-resolution route and keeps the dynamic return-cell arm
        // the registration's only cell family.
        for (RawOp op : unit.ops()) {
            SemanticOpKind kind = enumByName(SemanticOpKind.class, op.kind());
            if (kind != SemanticOpKind.CALL && kind != SemanticOpKind.ASYNC_START) {
                continue;
            }
            if (isDynamicCallee(op)) {
                continue;
            }
            BindingInfo callee = resolveCalleeBinding(unit, op, Map.of());
            if (callee != null && "dynamicFunctionValue".equals(callee.shape())) {
                return fail(op, unit, facts, R_FUNCTION_BINDING,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_FUNCTION_BINDING, "the " + kind + " op " + op.opId()
                        + " resolves its callee to a DynamicFunctionValue registration "
                        + "(a dynamic registration is admissible exactly as a Dynamic "
                        + "call/await callee; a callee whose static execution class is "
                        + "not known takes CallCallee.Dynamic)"));
            }
        }
        return Optional.empty();
    }

    // -- R-EXTERNAL-ENTRY -------------------------------------------------------

    private static Optional<CompilerDiagnostic> checkExternalEntry(RawUnit unit,
                                                                   ComparisonFacts facts,
                                                                   Map<String, RawUnit> closure) {
        for (RawBinding binding : unit.bindings()) {
            if (!"externalFunction".equals(binding.shape())
                    || !"SHARED_BODY".equals(binding.executionOwner())) {
                continue;
            }
            Optional<CompilerDiagnostic> failure = externalEntryFor(unit, facts, closure,
                binding.modulePath(), binding.exportName());
            if (failure.isPresent()) {
                return failure;
            }
        }
        for (RawOp op : unit.ops()) {
            if (enumByName(SemanticOpKind.class, op.kind()) != SemanticOpKind.CALL) {
                continue;
            }
            OpId ref = parseOptionalOpId(op.payload(), "externalEntryRef");
            if (ref == null) {
                continue;
            }
            BindingInfo binding = resolveCalleeBinding(unit, op, closure);
            String exportName = binding == null ? null : binding.exportName();
            if (binding != null && "adapter".equals(binding.shape())) {
                RawBinding source = adapterExternalSource(unit, op);
                if (source != null) exportName = source.exportName();
            }
            if (exportName == null) {
                continue;
            }
            RawUnit target = ref.module().path().equals(unit.modulePath())
                ? unit : closure.get(ref.module().path());
            if (target == null) {
                if (closure.isEmpty()) {
                    continue; // unit-level: foreign-module references are indeterminate.
                }
                return fail(op, unit, facts, R_EXTERNAL_ENTRY,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_EXTERNAL_ENTRY, "externalEntryRef " + ref + " names a module "
                        + "outside the implementation closure"));
            }
            RawOp resolved = target.operation(ref);
            if (resolved == null
                    || enumByName(SemanticOpKind.class, resolved.kind()) != SemanticOpKind.EXTERNAL_ENTRY
                    || !exportName.equals(optionalString(resolved.payload(), "exportName"))) {
                return fail(op, unit, facts, R_EXTERNAL_ENTRY,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_EXTERNAL_ENTRY, "externalEntryRef " + ref + " does not resolve to "
                        + "a recorded EXTERNAL_ENTRY for export \"" + exportName + "\""));
            }
        }
        return Optional.empty();
    }

    private static Optional<CompilerDiagnostic> externalEntryFor(RawUnit unit, ComparisonFacts facts,
                                                                 Map<String, RawUnit> closure,
                                                                 String modulePath, String exportName) {
        RawUnit target = modulePath.equals(unit.modulePath())
            ? unit : closure.get(modulePath);
        if (target == null) {
            if (closure.isEmpty()) {
                return Optional.empty(); // unit-level: foreign-module bindings are indeterminate.
            }
            return fail((RawOp) null, unit, facts, R_EXTERNAL_ENTRY,
                SemanticCapability.FOUNDATION_VALUES,
                origin(R_EXTERNAL_ENTRY, "SHARED_BODY ExternalFunction export \"" + exportName
                    + "\" names module \"" + modulePath + "\" outside the implementation closure"));
        }
        for (RawOp op : target.ops()) {
            if (enumByName(SemanticOpKind.class, op.kind()) == SemanticOpKind.EXTERNAL_ENTRY
                    && exportName.equals(optionalString(op.payload(), "exportName"))) {
                return Optional.empty();
            }
        }
        return fail((RawOp) null, unit, facts, R_EXTERNAL_ENTRY,
            SemanticCapability.FOUNDATION_VALUES,
            origin(R_EXTERNAL_ENTRY, "SHARED_BODY ExternalFunction export \"" + exportName
                + "\" in module \"" + modulePath
                + "\" without a recorded EXTERNAL_ENTRY in the callee unit"));
    }

    // -- R-ALIAS-CYCLE ----------------------------------------------------------

    private static Optional<CompilerDiagnostic> checkAliasCycle(RawUnit unit, ComparisonFacts facts) {
        // Collect every token the unit references (op results, AWAIT payload
        // tokens, ASYNC_START external links) and their referent closures.
        Map<Long, Long> edges = new LinkedHashMap<>(); // alias tokenId -> referent tokenId
        List<AsyncTokenId> collected = new ArrayList<>();
        for (RawOp op : unit.ops()) {
            collectTokens(op, collected);
        }
        Set<Long> nodes = new LinkedHashSet<>();
        for (AsyncTokenId token : collected) {
            collectTokenNodes(token, nodes, edges);
        }
        // DFS cycle detection over token identities in deterministic order.
        Map<Long, Integer> color = new LinkedHashMap<>(); // 0=white, 1=gray, 2=black
        List<Long> order = new ArrayList<>(nodes);
        for (Long node : order) {
            if (color.getOrDefault(node, 0) == 0) {
                Optional<Long> cycle = dfsCycle(node, edges, color);
                if (cycle.isPresent()) {
                    return fail(unit, facts, R_ALIAS_CYCLE, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_ALIAS_CYCLE, "alias token cycle over token identity "
                            + cycle.get()));
                }
            }
        }
        return Optional.empty();
    }

    private static void collectTokens(RawOp op, List<AsyncTokenId> collected) {
        if (op.resultToken() != null) {
            collected.add(op.resultToken());
        }
        if (enumByName(SemanticOpKind.class, op.kind()) == SemanticOpKind.AWAIT) {
            CanonicalJson.Value tokenValue = payloadValue(op.payload(), "token");
            if (tokenValue instanceof CanonicalJson.Obj tokenObj) {
                collected.add(parseToken(tokenObj));
            }
        }
        if (enumByName(SemanticOpKind.class, op.kind()) == SemanticOpKind.ASYNC_START) {
            CanonicalJson.Value linkValue = payloadValue(op.payload(), "externalAsyncLink");
            if (linkValue instanceof CanonicalJson.Obj link) {
                CanonicalJson.Value calleeToken = payloadValue(link, "calleeTokenId");
                if (calleeToken instanceof CanonicalJson.Obj tokenObj) {
                    collected.add(parseToken(tokenObj));
                }
            }
        }
    }

    private static void collectTokenNodes(AsyncTokenId token, Set<Long> nodes,
                                          Map<Long, Long> edges) {
        nodes.add(token.tokenId());
        if (token instanceof AsyncTokenId.Alias alias) {
            nodes.add(alias.referent().tokenId());
            edges.putIfAbsent(alias.tokenId(), alias.referent().tokenId());
            collectTokenNodes(alias.referent(), nodes, edges);
        }
    }

    private static Optional<Long> dfsCycle(Long node, Map<Long, Long> edges,
                                           Map<Long, Integer> color) {
        color.put(node, 1);
        Long next = edges.get(node);
        if (next != null) {
            int nextColor = color.getOrDefault(next, 0);
            if (nextColor == 1) {
                return Optional.of(next);
            }
            if (nextColor == 0) {
                Optional<Long> cycle = dfsCycle(next, edges, color);
                if (cycle.isPresent()) {
                    return cycle;
                }
            }
        }
        color.put(node, 2);
        return Optional.empty();
    }

    // -- R-TOKEN-REUSE ----------------------------------------------------------

    private static Optional<CompilerDiagnostic> checkTokenReuse(RawUnit unit, ComparisonFacts facts) {
        List<AsyncTokenId> consumed = new ArrayList<>();
        for (RawOp op : unit.ops()) {
            if (enumByName(SemanticOpKind.class, op.kind()) != SemanticOpKind.AWAIT) {
                continue;
            }
            CanonicalJson.Value tokenValue = payloadValue(op.payload(), "token");
            if (!(tokenValue instanceof CanonicalJson.Obj tokenObj)) {
                continue;
            }
            AsyncTokenId token = parseToken(tokenObj);
            for (AsyncTokenId prior : consumed) {
                if (prior.equals(token)) {
                    return fail(op, unit, facts, R_TOKEN_REUSE, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_TOKEN_REUSE, "token " + token.tokenId()
                            + " consumed twice (one AWAIT per token)"));
                }
            }
            consumed.add(token);
        }
        return Optional.empty();
    }

    // -- R-PRIVATE-STEP ---------------------------------------------------------

    private static Optional<CompilerDiagnostic> checkPrivateStep(RawUnit unit, ComparisonFacts facts) {
        for (RawCoverage row : unit.coverage()) {
            for (String kindName : row.opKinds()) {
                if (enumByName(SemanticOpKind.class, kindName) == null) {
                    return fail(unit, facts, R_PRIVATE_STEP, SemanticCapability.FOUNDATION_VALUES,
                        origin(R_PRIVATE_STEP, "consumer-private op kind \"" + kindName
                            + "\" in a constructCoverage row"));
                }
            }
        }
        for (RawOp op : unit.ops()) {
            if (enumByName(SemanticOpKind.class, op.kind()) == null) {
                return fail(op, unit, facts, R_PRIVATE_STEP,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_PRIVATE_STEP, "consumer-private op kind \"" + op.kind() + "\""));
            }
            String snapshotKind = optionalString(op.snapshot(), "opKind");
            if (snapshotKind != null && enumByName(SemanticOpKind.class, snapshotKind) == null) {
                return fail(op, unit, facts, R_PRIVATE_STEP,
                    SemanticCapability.FOUNDATION_VALUES,
                    origin(R_PRIVATE_STEP, "consumer-private op kind \"" + snapshotKind
                        + "\" in the contract snapshot"));
            }
        }
        return Optional.empty();
    }

    // -- R-RESERVED-NAME --------------------------------------------------------

    private static Optional<CompilerDiagnostic> checkReservedName(RawUnit unit,
                                                                  ComparisonFacts facts) {
        for (RawOp op : unit.ops()) {
            if (op.selector() != null && StdlibFunctionId.RESERVED_NAMES.contains(op.selector())) {
                return fail(op, unit, facts, R_RESERVED_NAME, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_RESERVED_NAME, "reserved selector name \"" + op.selector() + "\""));
            }
            String function = enumByName(SemanticOpKind.class, op.kind()) == SemanticOpKind.STDLIB_CALL
                ? optionalString(op.payload(), "function") : null;
            if (function != null && StdlibFunctionId.RESERVED_NAMES.contains(function)) {
                return fail(op, unit, facts, R_RESERVED_NAME, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_RESERVED_NAME, "reserved selector name \"" + function + "\""));
            }
            if (op.failurePolicy() != null
                    && FailurePolicyId.RESERVED_NAMES.contains(op.failurePolicy())) {
                return fail(op, unit, facts, R_RESERVED_NAME, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_RESERVED_NAME, "reserved policy name \"" + op.failurePolicy()
                        + "\" in a FailurePolicyId position"));
            }
            String snapshotPolicy = optionalString(op.snapshot(), "failurePolicy");
            if (snapshotPolicy != null && FailurePolicyId.RESERVED_NAMES.contains(snapshotPolicy)) {
                return fail(op, unit, facts, R_RESERVED_NAME, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_RESERVED_NAME, "reserved policy name \"" + snapshotPolicy
                        + "\" in a FailurePolicyId position"));
            }
        }
        return Optional.empty();
    }

    // -- R-DIGEST ---------------------------------------------------------------

    private static Optional<CompilerDiagnostic> checkDigest(RawUnit unit, ComparisonFacts facts) {
        for (RawOp op : unit.ops()) {
            String recomputed = ContractSnapshotCanonicalizer.recomputeSnapshotDigest(op.snapshot());
            if (!recomputed.equals(op.canonicalDigest())) {
                return fail(op, unit, facts, R_DIGEST, SemanticCapability.FOUNDATION_VALUES,
                    origin(R_DIGEST, "recomputed digest " + recomputed
                        + " differs from canonicalDigest " + op.canonicalDigest()));
            }
        }
        return Optional.empty();
    }

    // -- R-PROFILE --------------------------------------------------------------

    private static Optional<CompilerDiagnostic> checkProfile(RawUnit unit, ComparisonFacts facts) {
        if (!ADMITTED_PROFILE.equals(unit.semanticProfile())) {
            return fail(unit, facts, R_PROFILE, SemanticCapability.FOUNDATION_VALUES,
                origin(R_PROFILE, "semanticProfile \"" + unit.semanticProfile()
                    + "\" is not \"" + ADMITTED_PROFILE + "\""));
        }
        if (!unit.semanticProfile().equals(facts.semanticProfile().name())) {
            return fail(unit, facts, R_PROFILE, SemanticCapability.FOUNDATION_VALUES,
                origin(R_PROFILE, "the carried semanticProfile \""
                    + unit.semanticProfile() + "\" disagrees with the supplied"
                    + " comparison profile \"" + facts.semanticProfile() + "\""));
        }
        if (!facts.interfaceIndexDigest().equals(unit.interfaceHash())) {
            return fail(unit, facts, R_PROFILE, SemanticCapability.FOUNDATION_VALUES,
                origin(R_PROFILE, "interfaceHash \"" + unit.interfaceHash()
                    + "\" differs from the interface index digest"));
        }
        // The recomputation consumes the carried active profile: the carried
        // name was just admitted as the owner's value, and it agrees with the
        // supplied comparison facts. The supplied capability-registry hash is
        // the other derivation input; no hard-coded profile is projected in.
        SemanticProfile carriedProfile = SemanticProfile.valueOf(unit.semanticProfile());
        String expectedHash = LoweringContextHash.of(carriedProfile,
            facts.capabilityRegistryHash());
        if (!expectedHash.equals(unit.loweringContextHash())) {
            return fail(unit, facts, R_PROFILE, SemanticCapability.FOUNDATION_VALUES,
                origin(R_PROFILE, "loweringContextHash \"" + unit.loweringContextHash()
                    + "\" differs from SHA-256(canonical JSON {semanticProfile, "
                    + "capabilityRegistryHash}) recomputed from the comparison facts"));
        }
        return Optional.empty();
    }

    // =========================================================================
    // Small shared helpers
    // =========================================================================

    @SuppressWarnings("unchecked")
    private static String optionalString(CanonicalJson.Obj obj, String key) {
        return ContractSnapshotCanonicalizer.optionalString(obj, key);
    }

    /** One string payload member of a carried payload object, or null. */
    private static String stringPayloadField(CanonicalJson.Obj payload, String key) {
        return payloadValue(payload, key) instanceof CanonicalJson.Str str
            ? str.value() : null;
    }

    /** One class-identity payload member, or null when absent or malformed. */
    private static ClassId classIdPayloadField(CanonicalJson.Obj payload, String key) {
        if (!(payloadValue(payload, key) instanceof CanonicalJson.Obj classId)) {
            return null;
        }
        try {
            return ContractSnapshotCanonicalizer.parseClassId(classId);
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private static CanonicalJson.Value payloadValue(CanonicalJson.Obj obj, String key) {
        return ContractSnapshotCanonicalizer.payloadValue(obj, key);
    }

    private static boolean isTrue(CanonicalJson.Obj obj, String key) {
        return ContractSnapshotCanonicalizer.isTrue(obj, key);
    }

    private static OpId parseOpId(CanonicalJson.Obj obj) {
        return ContractSnapshotCanonicalizer.parseOpId(obj);
    }

    private static ValueId parseValueId(CanonicalJson.Obj obj) {
        return ContractSnapshotCanonicalizer.parseValueId(obj);
    }

    private static AsyncTokenId parseToken(CanonicalJson.Obj obj) {
        return ContractSnapshotCanonicalizer.parseToken(obj);
    }

    private static List<OpId> parseOpIdList(CanonicalJson.Obj obj, String key) {
        return ContractSnapshotCanonicalizer.parseOpIdList(obj, key);
    }

    private static OpId parseOptionalOpId(CanonicalJson.Obj obj, String key) {
        return ContractSnapshotCanonicalizer.parseOptionalOpId(obj, key);
    }

    @SuppressWarnings("unchecked")
    private static <E extends Enum<E>> E enumByName(Class<?> type, String name) {
        if (name == null) {
            return null;
        }
        try {
            return (E) Enum.valueOf((Class<E>) type, name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static RuntimeDescriptor parseDataDescriptorQuiet(String text) {
        if (text == null) return null;
        try { return RuntimeDescriptor.parseCanonicalText(text); }
        catch (SemanticIrTextDecodeException e) { return null; }
    }

    private static RuntimeDescriptor parseDescriptorQuiet(String text) {
        if (text == null) {
            return null;
        }
        try {
            return RuntimeDescriptor.parseResultText(text);
        } catch (SemanticIrTextDecodeException e) {
            return null;
        }
    }

    private static RuntimeDescriptor.Func parseFuncQuiet(String text) {
        RuntimeDescriptor descriptor = parseDescriptorQuiet(text);
        return descriptor instanceof RuntimeDescriptor.Func func ? func : null;
    }

    /** Result type text → descriptor (internal sentinels and malformed texts yield null). */
    private static RuntimeDescriptor parseResultType(String raw) {
        if (raw == null || "INTERNAL_MISSING".equals(raw) || "INTERNAL_ASYNC".equals(raw)) {
            return null;
        }
        return parseDescriptorQuiet(raw);
    }

}
