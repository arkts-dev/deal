package deal.amend;

import deal.ast.ArrayType;
import deal.ast.Block;
import deal.ast.ClassDeclaration;
import deal.ast.Either;
import deal.ast.ExportDeclaration;
import deal.ast.ForOfStatement;
import deal.ast.ForStatement;
import deal.ast.FunctionDeclaration;
import deal.ast.IfStatement;
import deal.ast.NamedType;
import deal.ast.NullableType;
import deal.ast.QualifiedType;
import deal.ast.Span;
import deal.ast.StatementNode;
import deal.ast.TryStatement;
import deal.ast.TypeNode;
import deal.ast.WhileStatement;
import deal.checker.CheckResult;
import deal.checker.ModuleResolver;
import deal.checker.NameResolver;
import deal.checker.Symbol;
import deal.checker.SymbolTable;
import deal.checker.TypeChecker;
import deal.diagnostics.CompilerDiagnostic;
import deal.amend.CompilerProtocol.AppInterfaceSnapshot;
import deal.amend.CompilerProtocol.ChangeSetPrecondition;
import deal.amend.CompilerProtocol.DependencyGroup;
import deal.amend.CompilerProtocol.ChangeResult;
import deal.amend.CompilerProtocol.ChangeInspection;
import deal.amend.CompilerProtocol.FieldSnapshot;
import deal.amend.CompilerProtocol.Inspection;
import deal.amend.CompilerProtocol.NodeSnapshot;
import deal.amend.CompilerProtocol.OperationDescriptor;
import deal.amend.CompilerProtocol.RepairScope;
import deal.amend.CompilerProtocol.RepairSlot;
import deal.amend.CompilerProtocol.RepairSlotStatus;
import deal.amend.CompilerProtocol.RepairWorkspaceResult;
import deal.amend.CompilerProtocol.RepairWorkspaceSnapshot;
import deal.amend.CompilerProtocol.SemanticId;
import deal.amend.CompilerProtocol.SemanticSlice;
import deal.amend.CompilerProtocol.RevisionRef;
import deal.diagnostics.DiagnosticRange;
import deal.diagnostics.RangeOrigin;
import deal.amend.CompilerProtocol.StructuredDiagnostic;
import deal.amend.CompilerProtocol.SlotPatch;
import deal.amend.CompilerProtocol.SymbolSnapshot;
import deal.amend.CompilerProtocol.TypeSnapshot;
import deal.lexer.LexResult;
import deal.lexer.Lexer;
import deal.parser.ParseResult;
import deal.parser.Parser;
import deal.types.Type;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Stateless semantic inspection and checked source edits for one DEAL module. */
public final class AmendWorkspace {
    @FunctionalInterface
    public interface CandidateValidator {
        List<StructuredDiagnostic> validate(
                String candidateSource,
                Inspection candidateInspection,
                List<? extends Operation> operations);
    }

    private static final CandidateValidator NO_ADDITIONAL_VALIDATION =
            (candidateSource, candidateInspection, operations) -> List.of();
    public static final String REPLACE_FUNCTION_BODY = "replaceFunctionBody";
    public static final String REPLACE_BLOCK_BODY = "replaceBlockBody";
    public static final String ADD_DECLARATION = "addDeclaration";
    public static final String REMOVE_DECLARATION = "removeDeclaration";
    public static final String REPLACE_DECLARATION = "replaceDeclaration";
    public static final String SET_CAPABILITIES = "setCapabilities";
    private static final List<String> ALLOWED_OPERATIONS = List.of(
            ADD_DECLARATION,
            REMOVE_DECLARATION,
            REPLACE_DECLARATION,
            REPLACE_FUNCTION_BODY,
            REPLACE_BLOCK_BODY,
            SET_CAPABILITIES);
    private static final Pattern CAPABILITY = Pattern.compile(
            "(?m)^\\s*//\\s*generated-capability:\\s*([a-z][a-z0-9.]*)\\s*$");
    private static final Pattern COMPLETE_FUNCTION_DECLARATION = Pattern.compile(
            "(?s)^\\s*(?:export\\s+)?(?:async\\s+)?function\\s+[A-Za-z_$][A-Za-z0-9_$]*\\s*\\(.*\\}\\s*$");

    private AmendWorkspace() {}

    @FunctionalInterface
    public interface SourceAdapter {
        SourceAdapter IDENTITY = source -> source;

        String parserSource(String source);
    }

    public sealed interface Operation permits AddDeclaration, RemoveDeclaration, ReplaceDeclaration, ReplaceFunctionBody, ReplaceBlockBody, SetCapabilities {
        SemanticId targetId();
    }

    public record AddDeclaration(SemanticId targetId, String declaration) implements Operation {}

    public record RemoveDeclaration(SemanticId targetId) implements Operation {}

    public record ReplaceDeclaration(SemanticId targetId, String declaration) implements Operation {}

    public record ReplaceFunctionBody(SemanticId targetId, String body) implements Operation {}

    public record ReplaceBlockBody(SemanticId targetId, String body) implements Operation {}

    /** Replaces the complete canonical host-capability declaration set for this module. */
    public record SetCapabilities(SemanticId targetId, List<String> capabilities) implements Operation {
        public SetCapabilities {
            capabilities = List.copyOf(capabilities);
        }
    }

    public static ChangeInspection inspectChange(
            String source,
            String modulePath,
            String baseDigest,
            List<SemanticId> anchors,
            List<String> requestedOperations) {
        return inspectChange(source, modulePath, baseDigest, anchors, requestedOperations,
                rejectingResolver(), SourceAdapter.IDENTITY);
    }

    public static ChangeInspection inspectChange(
            String source,
            String modulePath,
            String baseDigest,
            List<SemanticId> anchors,
            List<String> requestedOperations,
            ModuleResolver resolver,
            SourceAdapter adapter) {
        Analysis analysis = analyze(source, modulePath, resolver, adapter);
        if (!analysis.inspection().sourceDigest().equals(baseDigest)) {
            StructuredDiagnostic diagnostic = diagnostic(
                    "CP1001", "Stale source digest; inspect the current source before editing",
                    analysis.moduleId(), null, analysis.inspection().sourceDigest(), baseDigest,
                    List.of(), contextRequest(analysis, analysis.moduleId()));
            return new ChangeInspection(revision(analysis), digest(baseDigest + "\u0000stale"),
                    List.of(), List.of(diagnostic));
        }
        LinkedHashSet<SemanticId> selected = new LinkedHashSet<>(anchors);
        if (selected.isEmpty()) selected.add(analysis.moduleId());
        LinkedHashMap<String, OperationDescriptor> operations = new LinkedHashMap<>();
        for (SemanticId anchor : selected) {
            Target target = analysis.targets().get(anchor);
            if (target == null) {
                StructuredDiagnostic diagnostic = diagnostic(
                        "CP1020", "Unknown change anchor", anchor, null,
                        "target issued for " + baseDigest, "missing", List.of(), contextRequest(analysis, analysis.moduleId()));
                return new ChangeInspection(revision(analysis), digest(baseDigest + "\u0000unknown"),
                        List.of(), List.of(diagnostic));
            }
            SemanticSlice slice = target.kind().equals("module")
                    ? queryModule(source, modulePath, resolver, adapter)
                    : target.kind().equals("declaration")
                            ? querySymbol(source, modulePath, anchor, resolver, adapter)
                            : queryNode(source, modulePath, anchor, resolver, adapter);
            slice.allowedOperations().stream()
                    .filter(value -> requestedOperations.isEmpty() || requestedOperations.contains(value.operation()))
                    .forEach(value -> operations.put(value.operation() + "\u0000" + value.targetId().value(), value));
        }
        String inspectionDigest = digest(CompilerProtocolJson.encode(List.of(
                baseDigest, List.copyOf(operations.values()))));
        return new ChangeInspection(revision(analysis), inspectionDigest,
                List.copyOf(operations.values()), List.of());
    }

    public static Inspection inspect(String source, String modulePath) {
        return inspect(source, modulePath, rejectingResolver(), SourceAdapter.IDENTITY);
    }

    public static Inspection inspect(String source, String modulePath, ModuleResolver resolver) {
        return inspect(source, modulePath, resolver, SourceAdapter.IDENTITY);
    }

    public static Inspection inspect(String source, String modulePath, SourceAdapter adapter) {
        return inspect(source, modulePath, rejectingResolver(), adapter);
    }

    public static Inspection inspect(
            String source, String modulePath, ModuleResolver resolver, SourceAdapter adapter) {
        return analyze(source, modulePath, resolver, adapter).inspection();
    }

    private static CompilerProtocol.ContextRequest contextRequest(Analysis analysis, SemanticId targetId) {
        return contextRequest(analysis.source(), analysis.inspection().sourceDigest(), analysis.moduleId(), analysis.targets(), targetId);
    }

    private static CompilerProtocol.ContextRequest contextRequest(String source, String sourceDigest, SemanticId moduleId,
            Map<SemanticId, Target> targets, SemanticId targetId) {
        Target target = targets.get(targetId);
        if (target == null) target = targets.get(moduleId);
        var kind = target.kind().equals("module") ? CompilerProtocol.ContextKind.MODULE
                : target.kind().equals("declaration") ? CompilerProtocol.ContextKind.SYMBOL : CompilerProtocol.ContextKind.NODE;
        return new CompilerProtocol.ContextRequest(new RevisionRef(sourceDigest), kind, target.id(),
                target.kind().equals("module") ? sourceDigest : digest(source.substring(target.start(), target.end())));
    }

    public static CompilerProtocol.ContextResult queryContext(String source, String modulePath,
            CompilerProtocol.ContextRequest request) {
        return queryContext(source, modulePath, request, rejectingResolver(), SourceAdapter.IDENTITY);
    }

    public static CompilerProtocol.ContextResult queryContext(String source, String modulePath,
            CompilerProtocol.ContextRequest request, ModuleResolver resolver, SourceAdapter adapter) {
        Objects.requireNonNull(request, "request");
        Analysis analysis = analyze(source, modulePath, resolver, adapter);
        String code = null;
        String message = null;
        String expected = revision(analysis).sourceDigest();
        String actual = request.revision().sourceDigest();
        if (!revision(analysis).equals(request.revision())) {
            code = "CP1001";
            message = "Stale context revision; inspect the current source before requesting details";
        } else {
            Target target = analysis.targets().get(request.targetId());
            if (target == null) {
                code = "CP1003";
                message = "Unknown context target; inspect the current source before requesting details";
                expected = "compiler-issued target in current revision";
                actual = request.targetId().value();
            } else {
                var current = contextRequest(analysis, target.id());
                if (current.kind() != request.kind()) {
                    code = "CP1005";
                    message = "Context request kind does not match the current semantic target";
                    expected = current.kind().name();
                    actual = request.kind().name();
                } else if (!current.targetFingerprint().equals(request.targetFingerprint())) {
                    code = "CP1011";
                    message = "Stale context target fingerprint; inspect the current target before requesting details";
                    expected = current.targetFingerprint();
                    actual = request.targetFingerprint();
                }
            }
        }
        if (code != null) return new CompilerProtocol.ContextResult(false, revision(analysis), null,
                List.of(diagnostic(code, message, request.targetId(), null,
                        expected, actual, List.of(), contextRequest(analysis, analysis.moduleId()))
                        .withFacts(new deal.diagnostics.DiagnosticFacts("context." + code.toLowerCase(java.util.Locale.ROOT),
                                "context.query", expected, actual, List.of(
                                        "Inspect the current module, then issue a new typed request using its revision, target kind and fingerprint. "
                                                + "Do not reuse stale node identities or treat a read request as edit authorization.")))));
        SemanticSlice slice = switch (request.kind()) {
            case MODULE -> new SemanticSlice(revision(analysis), analysis.moduleId(), "module", "",
                    analysis.inspection().symbols(), List.of(), moduleDescriptors(analysis, analysis.targets().get(analysis.moduleId())));
            case SYMBOL -> {
                var symbol = analysis.symbolsById().get(request.targetId());
                var nodes = analysis.inspection().nodes().stream().filter(n -> n.ownerId().equals(symbol.id())).toList();
                yield new SemanticSlice(revision(analysis), symbol.id(), "symbol", sliceSource(analysis, analysis.targets().get(symbol.id())),
                        List.of(symbol), nodes, descriptorsFor(analysis, symbol.id(), nodes));
            }
            case NODE -> {
                var node = analysis.inspection().nodes().stream().filter(n -> n.id().equals(request.targetId())).findFirst().orElseThrow();
                var target = analysis.targets().get(node.id());
                var owner = analysis.symbolsById().get(node.ownerId());
                yield new SemanticSlice(revision(analysis), node.id(), node.kind(), sliceSource(analysis, target),
                        owner == null ? List.of() : List.of(owner), List.of(node),
                        readOnlyOwner(target) ? List.of() : List.of(descriptor(analysis, target)));
            }
        };
        return new CompilerProtocol.ContextResult(true, revision(analysis), slice, List.of());
    }

    public static SemanticSlice querySymbol(String source, String modulePath, SemanticId symbolId) {
        return querySymbol(source, modulePath, symbolId, rejectingResolver(), SourceAdapter.IDENTITY);
    }

    public static SemanticSlice queryModule(String source, String modulePath) {
        return queryModule(source, modulePath, rejectingResolver(), SourceAdapter.IDENTITY);
    }

    public static SemanticSlice queryModule(
            String source,
            String modulePath,
            ModuleResolver resolver,
            SourceAdapter adapter) {
        Analysis analysis = analyze(source, modulePath, resolver, adapter);
        Target target = analysis.targets().get(analysis.moduleId());
        return new SemanticSlice(
                revision(analysis),
                analysis.moduleId(),
                "module",
                "",
                analysis.inspection().symbols(),
                List.of(),
                moduleDescriptors(analysis, target));
    }

    public static SemanticSlice querySymbol(
            String source,
            String modulePath,
            SemanticId symbolId,
            ModuleResolver resolver,
            SourceAdapter adapter) {
        Analysis analysis = analyze(source, modulePath, resolver, adapter);
        SymbolSnapshot symbol = analysis.symbolsById().get(symbolId);
        Target target = analysis.targets().get(symbolId);
        if (symbol == null || target == null || !target.kind().equals("declaration")) {
            throw new IllegalArgumentException("Unknown DEAL symbol " + symbolId.value());
        }
        List<NodeSnapshot> ownedNodes = analysis.inspection().nodes().stream()
                .filter(value -> value.ownerId().equals(symbolId))
                .toList();
        return new SemanticSlice(
                revision(analysis),
                symbolId,
                "symbol",
                sliceSource(analysis, target),
                List.of(symbol),
                ownedNodes,
                descriptorsFor(analysis, symbolId, ownedNodes));
    }

    public static SemanticSlice queryNode(String source, String modulePath, SemanticId nodeId) {
        return queryNode(source, modulePath, nodeId, rejectingResolver(), SourceAdapter.IDENTITY);
    }

    public static SemanticSlice queryNode(
            String source,
            String modulePath,
            SemanticId nodeId,
            ModuleResolver resolver,
            SourceAdapter adapter) {
        Analysis analysis = analyze(source, modulePath, resolver, adapter);
        Target target = analysis.targets().get(nodeId);
        NodeSnapshot node = analysis.inspection().nodes().stream()
                .filter(value -> value.id().equals(nodeId))
                .findFirst()
                .orElse(null);
        if (target == null || node == null) {
            throw new IllegalArgumentException("Unknown DEAL node " + nodeId.value());
        }
        SymbolSnapshot owner = analysis.symbolsById().get(node.ownerId());
        return new SemanticSlice(
                revision(analysis),
                nodeId,
                node.kind(),
                sliceSource(analysis, target),
                owner == null ? List.of() : List.of(owner),
                List.of(node),
                readOnlyOwner(target) ? List.of() : List.of(descriptor(analysis, target)));
    }

    /** Canonical text a slice owns; the queried target's span, never whitespace outside it. */
    private static String sliceSource(Analysis analysis, Target target) {
        return analysis.source().substring(target.start(), target.end());
    }

    private static List<SemanticId> unique(
            List<SemanticId> first, List<SemanticId> second, List<SemanticId> third) {
        Set<SemanticId> merged = new LinkedHashSet<>(first);
        merged.addAll(second);
        merged.addAll(third);
        return List.copyOf(merged);
    }

    public static ChangeResult applyChecked(
            String source,
            String modulePath,
            ChangeSetPrecondition precondition,
            List<? extends Operation> operations) {
        return applyChecked(
                source, modulePath, precondition, operations, rejectingResolver(), SourceAdapter.IDENTITY);
    }

    public static ChangeResult applyChecked(
            String source,
            String modulePath,
            ChangeSetPrecondition precondition,
            List<? extends Operation> operations,
            ModuleResolver resolver,
            SourceAdapter adapter) {
        Objects.requireNonNull(precondition, "precondition");
        Analysis base = analyze(source, modulePath, resolver, adapter);
        ChangeResult rejection = checkPreconditions(base, precondition, operations);
        if (rejection != null) return rejection;
        return apply(source, modulePath, base, operations, resolver, adapter);
    }

    /** Rejects a change whose base revision or target fingerprints are stale. Null when all preconditions hold. */
    private static ChangeResult checkPreconditions(
            Analysis base, ChangeSetPrecondition precondition, List<? extends Operation> operations) {
        if (!base.inspection().sourceDigest().equals(precondition.baseDigest())) {
            return rejected(base, diagnostic(
                    "CP1001", "Stale source digest; inspect the current source before editing",
                    base.moduleId(), null, base.inspection().sourceDigest(), precondition.baseDigest(),
                    List.of(), contextRequest(base, base.moduleId())));
        }
        for (Operation operation : operations) {
            String expected = precondition.expectedTargetFingerprints().get(operation.targetId().value());
            if (expected == null) {
                return rejected(base, diagnostic(
                        "CP1010", "Missing target fingerprint precondition",
                        operation.targetId(), null, targetFingerprint(base, operation.targetId()), "missing",
                        List.of(), contextRequest(base, operation.targetId())));
            }
            String actual = targetFingerprint(base, operation.targetId());
            if (!expected.equals(actual)) {
                return rejected(base, diagnostic(
                        "CP1011", "Stale target fingerprint; query the target again before editing",
                        operation.targetId(), null, actual, expected, List.of(), contextRequest(base, operation.targetId())));
            }
        }
        return null;
    }

    /** Applies a change and rejects it when the appended validator reports diagnostics; reuses the caller's base analysis. */
    private static ChangeResult applyCheckedAndValidate(
            Analysis base,
            String source,
            String modulePath,
            ChangeSetPrecondition precondition,
            List<? extends Operation> operations,
            ModuleResolver resolver,
            SourceAdapter adapter,
            CandidateValidator validator) {
        ChangeResult rejection = checkPreconditions(base, precondition, operations);
        if (rejection != null) return rejection;
        ChangeResult changed = apply(source, modulePath, base, operations, resolver, adapter);
        if (!changed.accepted()) return changed;
        List<StructuredDiagnostic> diagnostics = validator.validate(changed.source(), changed.inspection(), operations).stream()
                .map(value -> value.withOccurrence(value.occurrence() == null ? null : value.occurrence()
                    .withSnapshotKind(deal.diagnostics.DiagnosticOccurrence.SnapshotKind.REJECTED_CANDIDATE))).toList();
        if (diagnostics.isEmpty()) return changed;
        return new ChangeResult(
                false,
                source,
                base.inspection().sourceDigest(),
                base.inspection(),
                diagnostics);
    }

    public static RepairWorkspaceResult stageChange(
            String source,
            String modulePath,
            ChangeSetPrecondition precondition,
            ChangeInspection changeInspection,
            List<? extends Operation> operations) {
        return stageChange(source, modulePath, precondition, changeInspection, operations,
                rejectingResolver(), SourceAdapter.IDENTITY, NO_ADDITIONAL_VALIDATION);
    }

    public static RepairWorkspaceResult stageChange(
            String source,
            String modulePath,
            ChangeSetPrecondition precondition,
            ChangeInspection changeInspection,
            List<? extends Operation> operations,
            CandidateValidator validator) {
        return stageChange(source, modulePath, precondition, changeInspection, operations,
                rejectingResolver(), SourceAdapter.IDENTITY, validator);
    }

    public static RepairWorkspaceResult stageChange(
            String source,
            String modulePath,
            ChangeSetPrecondition precondition,
            ChangeInspection changeInspection,
            List<? extends Operation> operations,
            ModuleResolver resolver,
            SourceAdapter adapter) {
        return stageChange(source, modulePath, precondition, changeInspection, operations,
                resolver, adapter, NO_ADDITIONAL_VALIDATION);
    }

    public static RepairWorkspaceResult stageChange(
            String source,
            String modulePath,
            ChangeSetPrecondition precondition,
            ChangeInspection changeInspection,
            List<? extends Operation> operations,
            ModuleResolver resolver,
            SourceAdapter adapter,
            CandidateValidator validator) {
        Objects.requireNonNull(changeInspection, "changeInspection");
        Objects.requireNonNull(validator, "validator");
        ChangeResult change = applyCheckedAndValidate(
                analyze(source, modulePath, resolver, adapter),
                source, modulePath, precondition, operations, resolver, adapter, validator);
        if (change.accepted()) {
            RepairWorkspaceSnapshot workspace = workspace(
                    source, modulePath, precondition, changeInspection, operations, change, 0,
                    List.of(), resolver, adapter, validator);
            return new RepairWorkspaceResult(
                    true, change.source(), change.sourceDigest(), workspace, change, List.of());
        }
        RepairWorkspaceSnapshot workspace = workspace(
                source, modulePath, precondition, changeInspection, operations, change, 0,
                List.of(), resolver, adapter, validator);
        return new RepairWorkspaceResult(
                false, source, digest(source), workspace, change, change.diagnostics());
    }

    public static RepairWorkspaceResult patchRepairWorkspace(
            String source,
            String modulePath,
            RepairWorkspaceSnapshot workspace,
            List<SlotPatch> patches) {
        return patchRepairWorkspace(source, modulePath, workspace, patches,
                rejectingResolver(), SourceAdapter.IDENTITY, NO_ADDITIONAL_VALIDATION);
    }

    public static RepairWorkspaceResult patchRepairWorkspace(
            String source,
            String modulePath,
            RepairWorkspaceSnapshot workspace,
            List<SlotPatch> patches,
            ModuleResolver resolver,
            SourceAdapter adapter) {
        return patchRepairWorkspace(source, modulePath, workspace, patches,
                resolver, adapter, NO_ADDITIONAL_VALIDATION);
    }

    public static RepairWorkspaceResult patchRepairWorkspace(
            String source,
            String modulePath,
            RepairWorkspaceSnapshot workspace,
            List<SlotPatch> patches,
            ModuleResolver resolver,
            SourceAdapter adapter,
            CandidateValidator validator) {
        return applyRepairTransaction(source, modulePath, workspace, null, patches, List.of(), resolver, adapter, validator);
    }

    public static RepairWorkspaceResult applyRepairTransaction(
            String source, String modulePath, RepairWorkspaceSnapshot workspace,
            RepairWorkspaceProtocol.Grant grant, List<SlotPatch> patches,
            List<RepairWorkspaceProtocol.Dependency> dependencies) {
        return applyRepairTransaction(source, modulePath, workspace, grant, patches, dependencies,
                rejectingResolver(), SourceAdapter.IDENTITY, NO_ADDITIONAL_VALIDATION);
    }

    public static RepairWorkspaceResult applyRepairTransaction(
            String source, String modulePath, RepairWorkspaceSnapshot workspace,
            RepairWorkspaceProtocol.Grant grant, List<SlotPatch> patches,
            List<RepairWorkspaceProtocol.Dependency> dependencies,
            ModuleResolver resolver, SourceAdapter adapter, CandidateValidator validator) {
        return applyRepairTransaction(source, modulePath, workspace, grant, patches, dependencies,
                resolver, adapter, validator, RepairDiagnosticRegistry.core());
    }

    public static RepairWorkspaceResult applyRepairTransaction(
            String source, String modulePath, RepairWorkspaceSnapshot workspace,
            RepairWorkspaceProtocol.Grant grant, List<SlotPatch> patches,
            List<RepairWorkspaceProtocol.Dependency> dependencies,
            ModuleResolver resolver, SourceAdapter adapter, CandidateValidator validator, RepairDiagnosticRegistry registry) {
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(validator, "validator");
        if (!digest(source).equals(workspace.baseRevision().sourceDigest())) {
            return rejectedWorkspace(source, modulePath, resolver, adapter, workspace, "CP1021", "Repair workspace base source is stale");
        }
        if (!workspaceDigest(workspace).equals(workspace.workspaceDigest())) {
            return rejectedWorkspace(source, modulePath, resolver, adapter, workspace, "CP1022", "Repair workspace digest is invalid");
        }
        List<AddDeclaration> additions;
        try {
            if (grant == null && !dependencies.isEmpty()) throw new RepairWorkspaceProtocol.Rejection(
                    "Dependency additions require a repair grant", "repair.missing-grant", "compiler-issued repair grant", "absent");
            additions = grant == null ? List.of()
                    : RepairWorkspaceProtocol.validateDependencies(workspace, grant, dependencies, modulePath, registry);
        } catch (IllegalArgumentException failure) {
            return rejectedWorkspace(source, modulePath, resolver, adapter, workspace, "CP1030", failure.getMessage(),
                    failure instanceof RepairWorkspaceProtocol.Rejection rejected ? rejected : null);
        }
        Map<String, SlotPatch> bySlot = new LinkedHashMap<>();
        for (SlotPatch patch : patches) {
            if (bySlot.put(patch.slotId(), patch) != null) {
                return rejectedWorkspace(source, modulePath, resolver, adapter, workspace, "CP1023", "Repair slot was patched more than once",
                        new RepairWorkspaceProtocol.Rejection("Repair slot was patched more than once",
                                "repair.duplicate-slot-patch", "one patch per slot", patch.slotId()));
            }
        }
        List<Operation> operations = new ArrayList<>();
        for (RepairSlot slot : workspace.slots()) {
            SlotPatch patch = bySlot.remove(slot.slotId());
            if (patch != null && (grant == null ? slot.status() != RepairSlotStatus.REJECTED : !grant.slots().contains(slot.slotId()))) {
                return rejectedWorkspace(source, modulePath, resolver, adapter, workspace, "CP1024", grant == null
                        ? "Only rejected repair slots are writable"
                        : "Repair slot is outside the compiler-issued grant: " + slot.slotId(),
                        new RepairWorkspaceProtocol.Rejection("Repair slot is not writable", "repair.ungranted-slot",
                                CompilerProtocolJson.encode(grant == null ? workspace.slots().stream()
                                        .filter(value -> value.status() == RepairSlotStatus.REJECTED).map(RepairSlot::slotId).toList()
                                        : grant.slots()), slot.slotId()));
            }
            if (patch != null && patch.drop()) {
                if (!slot.operation().equals(ADD_DECLARATION)) {
                    return rejectedWorkspace(source, modulePath, resolver, adapter, workspace, "CP1027",
                            "Only a rejected addDeclaration slot may be dropped",
                            new RepairWorkspaceProtocol.Rejection("Invalid drop operation", "repair.drop-operation", ADD_DECLARATION, slot.operation()));
                }
                if (!patch.payload().isEmpty()) {
                    return rejectedWorkspace(source, modulePath, resolver, adapter, workspace, "CP1028",
                            "A dropped repair slot must not contain a replacement payload",
                            new RepairWorkspaceProtocol.Rejection("Unexpected drop payload", "repair.drop-payload",
                                    CompilerProtocolJson.encode(Map.of()), CompilerProtocolJson.encode(patch.payload())));
                }
                continue;
            }
            Map<String, String> payload = new LinkedHashMap<>(slot.payload());
            if (patch != null) {
                if (!payload.keySet().equals(patch.payload().keySet())) {
                    return rejectedWorkspace(source, modulePath, resolver, adapter, workspace, "CP1025", "Repair patch fields do not match the slot contract",
                            new RepairWorkspaceProtocol.Rejection("Invalid patch fields", "repair.payload-fields",
                                    CompilerProtocolJson.encode(payload.keySet().stream().sorted().toList()),
                                    CompilerProtocolJson.encode(patch.payload().keySet().stream().sorted().toList())));
                }
                payload.putAll(patch.payload());
            }
            operations.add(operation(slot.operation(), slot.targetId(), payload));
        }
        if (!bySlot.isEmpty()) {
            return rejectedWorkspace(source, modulePath, resolver, adapter, workspace, "CP1026", "Unknown repair slot " + bySlot.keySet().iterator().next(),
                    new RepairWorkspaceProtocol.Rejection("Unknown slot", "repair.unknown-slot",
                            CompilerProtocolJson.encode(workspace.slots().stream().map(RepairSlot::slotId).toList()),
                            bySlot.keySet().iterator().next()));
        }
        operations.addAll(additions);
        ChangeInspection inspection = inspectChange(
                source, modulePath, workspace.baseRevision().sourceDigest(),
                operations.stream().map(Operation::targetId).distinct().toList(),
                operations.stream().map(AmendWorkspace::operationName).distinct().toList(), resolver, adapter);
        var fingerprints = new LinkedHashMap<>(workspace.precondition().expectedTargetFingerprints());
        if (!additions.isEmpty()) inspection.allowedOperations().stream().filter(op -> op.operation().equals(ADD_DECLARATION))
                .forEach(op -> fingerprints.put(op.targetId().value(), op.targetFingerprint()));
        var precondition = new ChangeSetPrecondition(workspace.baseRevision().sourceDigest(), fingerprints);
        ChangeResult change = applyCheckedAndValidate(
                analyze(source, modulePath, resolver, adapter),
                source, modulePath, precondition, operations, resolver, adapter, validator);
        if (change.accepted() && change.sourceDigest().equals(digest(source))) {
            RepairSlot owner = workspace.slots().stream()
                    .filter(slot -> patches.stream().anyMatch(patch -> patch.slotId().equals(slot.slotId())))
                    .findFirst().orElse(workspace.slots().get(0));
            Analysis current = analyze(source, modulePath, resolver, adapter);
            StructuredDiagnostic diagnostic = new StructuredDiagnostic(
                    "CP1029", "error",
                    "Repair patch is valid but makes no canonical source progress",
                    null, owner.targetId(), "a source-changing repair payload", "unchanged canonical source",
                    List.of(), List.of(new RepairScope(owner.operation(), owner.targetId())),
                    contextRequest(current, current.targets().containsKey(owner.targetId()) ? owner.targetId() : current.moduleId()))
                    .withFacts(new deal.diagnostics.DiagnosticFacts("repair.no-source-progress", "repair.transaction",
                            "a source-changing repair payload", "unchanged canonical source", List.of(
                                    "Inspect the current target and rejected slot, then choose an intended repair that changes the assembled source. "
                                            + "Whitespace-only or equivalent canonical payloads do not make progress; no arbitrary edit is inferred, "
                                            + "and reinspection does not expand the granted slot scope.")));
            change = new ChangeResult(
                    false, source, digest(source), change.inspection(), List.of(diagnostic));
        }
        RepairWorkspaceSnapshot next = workspace(
                source, modulePath, precondition, inspection, operations, change,
                workspace.repairRound() + 1, workspace.slots(), resolver, adapter, validator);
        return new RepairWorkspaceResult(
                change.accepted(), change.accepted() ? change.source() : source,
                change.accepted() ? change.sourceDigest() : digest(source),
                next, change, change.diagnostics());
    }

    public static ChangeResult apply(
            String source,
            String modulePath,
            String baseDigest,
            List<? extends Operation> operations) {
        return apply(source, modulePath, baseDigest, operations, rejectingResolver());
    }

    private static RepairWorkspaceSnapshot workspace(
            String source,
            String modulePath,
            ChangeSetPrecondition precondition,
            ChangeInspection inspection,
            List<? extends Operation> operations,
            ChangeResult change,
            int round,
            List<RepairSlot> previousSlots,
            ModuleResolver resolver,
            SourceAdapter adapter,
            CandidateValidator validator) {
        Analysis dependencyBase = analyze(source, modulePath, resolver, adapter);
        List<SemanticId> produced = operations.stream()
                .map(operation -> operation instanceof AddDeclaration value
                        ? declarationSemanticId(value.declaration(), modulePath)
                        : Optional.ofNullable(dependencyBase.targets().get(operation.targetId())).map(Target::ownerId).orElse(null))
                .toList();
        List<Set<Integer>> dependencies = operationDependencies(operations, produced, dependencyBase, modulePath, adapter);
        SccResult dependencyGroups = stronglyConnectedComponents(dependencies);
        int[] groupIndexes = dependencyGroups.groupByNode();
        List<StructuredDiagnostic> diagnostics = change.diagnostics();
        List<ChangeResult> isolated = new ArrayList<>();
        for (int index = 0; index < operations.size(); index++) {
            Set<Integer> closure = dependencyClosure(index, dependencies);
            List<Operation> candidate = new ArrayList<>();
            for (int operationIndex = 0; operationIndex < operations.size(); operationIndex++) {
                if (closure.contains(operationIndex)) candidate.add(operations.get(operationIndex));
            }
            isolated.add(applyChecked(
                    source, modulePath, precondition, candidate, resolver, adapter));
        }
        List<StructuredDiagnostic> operationContractDiagnostics = diagnostics.stream()
                .filter(AmendWorkspace::isOperationContractDiagnostic).toList();
        Set<Integer> directlyRejected = rejectedSlots(operations, operationContractDiagnostics);
        Set<Integer> explicitRejected = diagnostics.stream().map(StructuredDiagnostic::operationIndex)
                .filter(Objects::nonNull).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        if (!explicitRejected.isEmpty()) {
            directlyRejected = explicitRejected;
        } else if (operationContractDiagnostics.isEmpty()) {
            directlyRejected = directlyOwnedSlots(operations, diagnostics, modulePath);
            if (directlyRejected.isEmpty()) {
                for (int index = 0; index < isolated.size(); index++) {
                    if (!isolated.get(index).accepted()) directlyRejected.add(index);
                }
            }
            if (directlyRejected.isEmpty()) directlyRejected.addAll(rejectedSlots(operations, diagnostics));
        }
        List<RepairSlot> slots = new ArrayList<>();
        for (int index = 0; index < operations.size(); index++) {
            int slotIndex = index;
            Operation operation = operations.get(index);
            String slotId = "R" + (index + 1);
            String groupId = "G" + (groupIndexes[index] + 1);
            Map<String, String> payload = payload(operation);
            List<StructuredDiagnostic> candidateDiagnostics = diagnostics.stream()
                    .filter(value -> value.operationIndex() != null
                            ? value.operationIndex() == slotIndex : diagnosticMatches(operation, value)).toList();
            List<StructuredDiagnostic> owned = !candidateDiagnostics.isEmpty()
                    ? candidateDiagnostics
                    : isolated.get(index).accepted() ? List.of() : isolated.get(index).diagnostics();
            boolean rejected = directlyRejected.contains(index);
            boolean blocked = !rejected && directlyRejected.stream().anyMatch(other ->
                    groupIndexes[other] == groupIndexes[slotIndex]
                            || groupDependsOn(groupIndexes[slotIndex], groupIndexes[other],
                                    dependencyGroups.groupDependencies()));
            RepairSlotStatus status = change.accepted()
                    ? RepairSlotStatus.COMMIT_READY
                    : rejected ? RepairSlotStatus.REJECTED
                    : blocked ? RepairSlotStatus.BLOCKED
                    : previouslyStaged(previousSlots, slotId, payload)
                            ? RepairSlotStatus.SEALED : RepairSlotStatus.STAGED;
            String targetFingerprint = precondition.expectedTargetFingerprints()
                    .getOrDefault(operation.targetId().value(), "");
            slots.add(new RepairSlot(
                    slotId, operationName(operation), operation.targetId(), targetFingerprint,
                    payload, digest(CompilerProtocolJson.encode(payload)), status, groupId, owned));
        }
        List<DependencyGroup> groups = new ArrayList<>();
        int groupCount = java.util.Arrays.stream(groupIndexes).max().orElse(-1) + 1;
        for (int group = 0; group < groupCount; group++) {
            int selectedGroup = group;
            List<RepairSlot> members = slots.stream()
                    .filter(value -> value.dependencyGroupId().equals("G" + (selectedGroup + 1))).toList();
            String status = members.stream().anyMatch(value -> value.status() == RepairSlotStatus.REJECTED)
                    ? "REPAIR_REQUIRED"
                    : members.stream().anyMatch(value -> value.status() == RepairSlotStatus.BLOCKED)
                            ? "BLOCKED"
                    : members.stream().allMatch(value -> value.status() == RepairSlotStatus.COMMIT_READY)
                            ? "COMMIT_READY"
                    : members.stream().anyMatch(value -> value.status() == RepairSlotStatus.STAGED)
                            ? "STAGED" : "SEALED";
            groups.add(new DependencyGroup(
                    "G" + (group + 1),
                    dependencyGroups.groupDependencies().get(group).stream()
                            .sorted().map(value -> "G" + (value + 1)).toList(),
                    status));
        }
        String workspaceId = digest(precondition.baseDigest() + "\u0000" + inspection.inspectionDigest()
                + "\u0000" + CompilerProtocolJson.encode(operations.stream().map(AmendWorkspace::payload).toList()));
        RepairWorkspaceSnapshot draft = new RepairWorkspaceSnapshot(
                workspaceId, "", new RevisionRef(digest(source)),
                inspection.inspectionDigest(), precondition, slots, groups, round);
        return new RepairWorkspaceSnapshot(
                workspaceId, workspaceDigest(draft), draft.baseRevision(), draft.inspectionDigest(),
                draft.precondition(), draft.slots(), draft.groups(), draft.repairRound());
    }

    private static Set<Integer> rejectedSlots(
            List<? extends Operation> operations, List<StructuredDiagnostic> diagnostics) {
        Set<Integer> result = new LinkedHashSet<>();
        for (int index = 0; index < operations.size(); index++) {
            Operation operation = operations.get(index);
            if (diagnostics.stream().anyMatch(value -> diagnosticMatches(operation, value))) result.add(index);
        }
        if (result.isEmpty() && !diagnostics.isEmpty()) result.add(0);
        return result;
    }

    private static Set<Integer> directlyOwnedSlots(
            List<? extends Operation> operations,
            List<StructuredDiagnostic> diagnostics,
            String modulePath) {
        Set<Integer> result = new LinkedHashSet<>();
        for (StructuredDiagnostic diagnostic : diagnostics) {
            for (int index = 0; index < operations.size(); index++) {
                Operation operation = operations.get(index);
                SemanticId produced = operation instanceof AddDeclaration value
                        ? declarationSemanticId(value.declaration(), modulePath) : null;
                boolean ownsDiagnostic = operation instanceof AddDeclaration
                        ? produced != null && !produced.equals(operation.targetId())
                                && produced.equals(diagnostic.ownerId())
                        : operation.targetId().equals(diagnostic.ownerId());
                if (ownsDiagnostic) result.add(index);
            }
        }
        if (!result.isEmpty()) return result;
        for (StructuredDiagnostic diagnostic : diagnostics) {
            for (int index = 0; index < operations.size(); index++) {
                Operation operation = operations.get(index);
                SemanticId produced = operation instanceof AddDeclaration value
                        ? declarationSemanticId(value.declaration(), modulePath) : null;
                boolean ownsRepairScope = diagnostic.repairScopes().stream().anyMatch(scope ->
                        (operation instanceof AddDeclaration
                                ? produced != null && !produced.equals(operation.targetId())
                                        && scope.ownerId().equals(produced)
                                : scope.ownerId().equals(operation.targetId()))
                                && scope.operation().equals(operationName(operation)));
                if (ownsRepairScope) result.add(index);
            }
        }
        return result;
    }

    private static boolean isOperationContractDiagnostic(StructuredDiagnostic diagnostic) {
        return switch (diagnostic.code()) {
            case "CP1004", "CP1005", "CP1007", "CP1012", "CP1013" -> true;
            default -> false;
        };
    }

    private static boolean previouslyStaged(
            List<RepairSlot> previousSlots,
            String slotId,
            Map<String, String> payload) {
        String fingerprint = digest(CompilerProtocolJson.encode(payload));
        return previousSlots.stream().anyMatch(previous ->
                previous.slotId().equals(slotId)
                        && previous.payloadFingerprint().equals(fingerprint)
                        && (previous.status() == RepairSlotStatus.STAGED
                                || previous.status() == RepairSlotStatus.SEALED));
    }

    private static boolean diagnosticMatches(Operation operation, StructuredDiagnostic diagnostic) {
        if (operation.targetId().equals(diagnostic.ownerId())) return true;
        if (diagnostic.relatedIds().contains(operation.targetId())) return true;
        if (operation instanceof AddDeclaration value) {
            SemanticId produced = declarationSemanticId(value.declaration(), "/generated/app.deal");
            if (produced != null && (produced.equals(diagnostic.ownerId())
                    || diagnostic.relatedIds().contains(produced))) return true;
            if (produced != null && diagnostic.repairScopes().stream()
                    .anyMatch(scope -> scope.ownerId().equals(produced)
                            && scope.operation().equals(ADD_DECLARATION))) return true;
        }
        return diagnostic.repairScopes().stream().anyMatch(scope ->
                scope.ownerId().equals(operation.targetId())
                        && scope.operation().equals(operationName(operation)));
    }

    /** Returns the compiler-owned identity produced by one complete declaration, if valid. */
    public static SemanticId declarationSemanticId(String declaration, String modulePath) {
        String identity = singleDeclarationIdentity(declaration, modulePath);
        return identity.equals("invalid-or-multiple-declarations")
                        || identity.equals("unsupported-declaration")
                ? null : new SemanticId(identity);
    }

    private static List<Set<Integer>> operationDependencies(
            List<? extends Operation> operations,
            List<SemanticId> produced, Analysis base, String modulePath, SourceAdapter adapter) {
        List<Set<Integer>> result = new ArrayList<>();
        for (int index = 0; index < operations.size(); index++) result.add(new LinkedHashSet<>());
        for (int consumer = 0; consumer < operations.size(); consumer++) {
            Operation operation = operations.get(consumer);
            Set<DeclarationReferences.Reference> references = operationReferences(operation, base, modulePath, adapter);
            for (int provider = 0; provider < produced.size(); provider++) {
                SemanticId id = produced.get(provider);
                if (consumer == provider || id == null) continue;
                String name = id.value().substring(id.value().lastIndexOf(':') + 1);
                String kind = id.value().contains(":class:") ? "class" : "function";
                if (references.contains(new DeclarationReferences.Reference(kind, name))) result.get(consumer).add(provider);
            }
            for (int other = 0; other < operations.size(); other++) {
                if (consumer == other || operation instanceof AddDeclaration
                        || operations.get(other) instanceof AddDeclaration) continue;
                if (operation.targetId().equals(operations.get(other).targetId())) {
                    result.get(consumer).add(other);
                }
            }
        }
        return result;
    }

    private static Set<DeclarationReferences.Reference> operationReferences(
            Operation operation, Analysis base, String modulePath, SourceAdapter adapter) {
        String candidate;
        SemanticId owner;
        if (operation instanceof AddDeclaration add) {
            candidate = add.declaration();
            owner = declarationSemanticId(candidate, modulePath);
        } else if (operation instanceof ReplaceDeclaration replace) {
            candidate = replace.declaration();
            owner = operation.targetId();
        } else if (operation instanceof ReplaceFunctionBody || operation instanceof ReplaceBlockBody) {
            Target target = base.targets().get(operation.targetId());
            if (target == null) return Set.of();
            String body = payload(operation).get("body");
            candidate = applyReplacements(base.source(), List.of(new Replacement(
                    target.contentStart(), target.contentEnd(), body, true)));
            owner = target.ownerId();
        } else return Set.of();
        if (owner == null) return Set.of();
        var parsed = new Parser(new Lexer(adapter.parserSource(candidate), modulePath).tokenize().tokens(), modulePath).parse();
        var references = new LinkedHashSet<DeclarationReferences.Reference>();
        for (StatementNode statement : parsed.program().statements()) {
            var declaration = statement instanceof ExportDeclaration exported ? exported.declaration() : statement;
            SemanticId id = declaration instanceof ClassDeclaration c ? symbolId(modulePath, "class", c.name())
                    : declaration instanceof FunctionDeclaration f ? symbolId(modulePath, "function", f.name()) : null;
            if (owner.equals(id)) references.addAll(DeclarationReferences.collect(declaration, Set.of()));
        }
        return references;
    }

    private static Set<Integer> dependencyClosure(int operation, List<Set<Integer>> dependencies) {
        Set<Integer> result = new LinkedHashSet<>();
        java.util.ArrayDeque<Integer> pending = new java.util.ArrayDeque<>();
        pending.add(operation);
        while (!pending.isEmpty()) {
            int current = pending.removeFirst();
            if (!result.add(current)) continue;
            pending.addAll(dependencies.get(current));
        }
        return result;
    }

    private static SccResult stronglyConnectedComponents(List<Set<Integer>> dependencies) {
        int size = dependencies.size();
        int[] index = new int[size];
        int[] low = new int[size];
        int[] groupByNode = new int[size];
        boolean[] onStack = new boolean[size];
        java.util.Arrays.fill(index, -1);
        java.util.Arrays.fill(groupByNode, -1);
        java.util.ArrayDeque<Integer> stack = new java.util.ArrayDeque<>();
        int[] nextIndex = {0};
        int[] nextGroup = {0};
        for (int node = 0; node < size; node++) {
            if (index[node] < 0) strongConnect(
                    node, dependencies, index, low, groupByNode, onStack, stack, nextIndex, nextGroup);
        }
        List<Set<Integer>> groupDependencies = new ArrayList<>();
        for (int group = 0; group < nextGroup[0]; group++) groupDependencies.add(new LinkedHashSet<>());
        for (int node = 0; node < size; node++) {
            for (int dependency : dependencies.get(node)) {
                int from = groupByNode[node];
                int to = groupByNode[dependency];
                if (from != to) groupDependencies.get(from).add(to);
            }
        }
        return new SccResult(groupByNode, groupDependencies);
    }

    private static void strongConnect(
            int node,
            List<Set<Integer>> dependencies,
            int[] index,
            int[] low,
            int[] groupByNode,
            boolean[] onStack,
            java.util.ArrayDeque<Integer> stack,
            int[] nextIndex,
            int[] nextGroup) {
        index[node] = nextIndex[0];
        low[node] = nextIndex[0]++;
        stack.push(node);
        onStack[node] = true;
        for (int dependency : dependencies.get(node)) {
            if (index[dependency] < 0) {
                strongConnect(dependency, dependencies, index, low, groupByNode,
                        onStack, stack, nextIndex, nextGroup);
                low[node] = Math.min(low[node], low[dependency]);
            } else if (onStack[dependency]) {
                low[node] = Math.min(low[node], index[dependency]);
            }
        }
        if (low[node] != index[node]) return;
        while (true) {
            int member = stack.pop();
            onStack[member] = false;
            groupByNode[member] = nextGroup[0];
            if (member == node) break;
        }
        nextGroup[0]++;
    }

    private static boolean groupDependsOn(
            int group,
            int target,
            List<Set<Integer>> dependencies) {
        if (group == target) return true;
        Set<Integer> visited = new LinkedHashSet<>();
        java.util.ArrayDeque<Integer> pending = new java.util.ArrayDeque<>(dependencies.get(group));
        while (!pending.isEmpty()) {
            int current = pending.removeFirst();
            if (!visited.add(current)) continue;
            if (current == target) return true;
            pending.addAll(dependencies.get(current));
        }
        return false;
    }

    private record SccResult(int[] groupByNode, List<Set<Integer>> groupDependencies) {}

    private static Map<String, String> payload(Operation operation) {
        return switch (operation) {
            case AddDeclaration value -> Map.of("declaration", value.declaration());
            case ReplaceDeclaration value -> Map.of("declaration", value.declaration());
            case ReplaceFunctionBody value -> Map.of("body", value.body());
            case ReplaceBlockBody value -> Map.of("body", value.body());
            case SetCapabilities value -> Map.of(
                    "capabilities", String.join("\n", value.capabilities()));
            case RemoveDeclaration ignored -> Map.of();
        };
    }

    private static Operation operation(String name, SemanticId target, Map<String, String> payload) {
        return switch (name) {
            case ADD_DECLARATION -> new AddDeclaration(target, payload.get("declaration"));
            case REMOVE_DECLARATION -> new RemoveDeclaration(target);
            case REPLACE_DECLARATION -> new ReplaceDeclaration(target, payload.get("declaration"));
            case REPLACE_FUNCTION_BODY -> new ReplaceFunctionBody(target, payload.get("body"));
            case REPLACE_BLOCK_BODY -> new ReplaceBlockBody(target, payload.get("body"));
            case SET_CAPABILITIES -> new SetCapabilities(
                    target,
                    payload.getOrDefault("capabilities", "").lines()
                            .filter(value -> !value.isBlank()).toList());
            default -> throw new IllegalArgumentException("Unknown DEAL repair operation " + name);
        };
    }

    private static String workspaceDigest(RepairWorkspaceSnapshot workspace) {
        return digest(CompilerProtocolJson.encode(List.of(
                workspace.workspaceId(), workspace.baseRevision(), workspace.inspectionDigest(),
                workspace.precondition(), workspace.slots(), workspace.groups(), workspace.repairRound())));
    }

    static boolean validRepairWorkspace(RepairWorkspaceSnapshot workspace) {
        return workspaceDigest(workspace).equals(workspace.workspaceDigest());
    }

    static void validateDependencyDeclaration(String source, String modulePath,
            deal.diagnostics.CompilerDiagnostic.MissingSymbol obligation) {
        String kind = obligation.kind().equals("TYPE") ? "class" : "function";
        String expectedIdentity = symbolId(modulePath, kind, obligation.name()).value();
        String actualIdentity = singleDeclarationIdentity(source, modulePath);
        if (!actualIdentity.equals(expectedIdentity))
            throw new RepairWorkspaceProtocol.Rejection("Dependency must declare exactly the granted " + kind + " " + obligation.name(),
                    "repair.dependency-identity", expectedIdentity, actualIdentity);
        if (!obligation.namespace().equals(modulePath)) throw new RepairWorkspaceProtocol.Rejection(
                "Dependency namespace does not match module", "repair.dependency-namespace", obligation.namespace(), modulePath);
        if (kind.equals("function")) {
            var parsed = new Parser(new Lexer(source, modulePath).tokenize().tokens(), modulePath).parse();
            var statement = parsed.program().statements().getFirst();
            var function = (FunctionDeclaration) (statement instanceof ExportDeclaration exported ? exported.declaration() : statement);
            if (function.isExternal()) throw new RepairWorkspaceProtocol.Rejection(
                    "A missing function requires an implementation, not an external capability",
                    "repair.dependency-implementation", "function implementation", "external declaration");
            for (String constraint : obligation.constraints())
                if (constraint.startsWith("arity=") && function.params().size() != Integer.parseInt(constraint.substring(6)))
                    throw new RepairWorkspaceProtocol.Rejection("Dependency function arity does not satisfy its call site",
                            "repair.dependency-arity", constraint.substring(6), Integer.toString(function.params().size()));
        }
    }

    private static RepairWorkspaceResult rejectedWorkspace(
            String source, String modulePath, ModuleResolver resolver, SourceAdapter adapter,
            RepairWorkspaceSnapshot workspace, String code, String message) {
        return rejectedWorkspace(source, modulePath, resolver, adapter, workspace, code, message, null);
    }

    private static RepairWorkspaceResult rejectedWorkspace(
            String source, String modulePath, ModuleResolver resolver, SourceAdapter adapter,
            RepairWorkspaceSnapshot workspace, String code, String message, RepairWorkspaceProtocol.Rejection rejection) {
        Analysis current = analyze(source, modulePath, resolver, adapter);
        String reason = switch (code) {
            case "CP1021" -> "repair.stale-base";
            case "CP1022" -> "repair.invalid-workspace-digest";
            case "CP1023" -> "repair.duplicate-slot-patch";
            case "CP1024" -> "repair.ungranted-slot";
            case "CP1025" -> "repair.payload-fields";
            case "CP1026" -> "repair.unknown-slot";
            case "CP1027" -> "repair.drop-operation";
            case "CP1028" -> "repair.drop-payload";
            case "CP1030" -> "repair.grant-or-dependency";
            default -> throw new IllegalArgumentException("Unknown repair rejection code " + code);
        };
        String expected = code.equals("CP1021") ? current.inspection().sourceDigest()
            : code.equals("CP1022") ? workspaceDigest(workspace) : "";
        String actual = code.equals("CP1021") ? workspace.baseRevision().sourceDigest()
            : code.equals("CP1022") ? workspace.workspaceDigest() : "";
        if (rejection != null) {
            reason = rejection.reason;
            expected = rejection.expected;
            actual = rejection.actual;
        }
        StructuredDiagnostic diagnostic = diagnostic(code, message, current.moduleId(), null,
                expected, actual, List.of(), contextRequest(current, current.moduleId()))
                .withFacts(new deal.diagnostics.DiagnosticFacts(reason, "repair.transaction", expected, actual, List.of(
                    "Inspect the current module revision, then inspect the change and stage a fresh repair workspace. "
                    + "Use only current compiler-issued slots, grants and dependency obligations; reinspection does not authorize an edit.")));
        return new RepairWorkspaceResult(false, source, digest(source), workspace, null, List.of(diagnostic));
    }

    public static ChangeResult apply(
            String source,
            String modulePath,
            String baseDigest,
            List<? extends Operation> operations,
            ModuleResolver resolver) {
        return apply(source, modulePath, baseDigest, operations, resolver, SourceAdapter.IDENTITY);
    }

    public static ChangeResult apply(
            String source,
            String modulePath,
            String baseDigest,
            List<? extends Operation> operations,
            SourceAdapter adapter) {
        return apply(source, modulePath, baseDigest, operations, rejectingResolver(), adapter);
    }

    public static ChangeResult apply(
            String source,
            String modulePath,
            String baseDigest,
            List<? extends Operation> operations,
            ModuleResolver resolver,
            SourceAdapter adapter) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(modulePath, "modulePath");
        Objects.requireNonNull(baseDigest, "baseDigest");
        Analysis base = analyze(source, modulePath, resolver, adapter);
        if (!base.inspection().sourceDigest().equals(baseDigest)) {
            return rejected(base, diagnostic(
                    "CP1001",
                    "Stale source digest; inspect the current source before editing",
                    base.moduleId(),
                    null,
                    base.inspection().sourceDigest(),
                    baseDigest,
                    List.of(),
                    contextRequest(base, base.moduleId())));
        }
        return apply(source, modulePath, base, operations, resolver, adapter);
    }

    /** Applies operations against an already-analyzed base revision, so callers that validated it do not re-analyze. */
    private static ChangeResult apply(
            String source,
            String modulePath,
            Analysis base,
            List<? extends Operation> operations,
            ModuleResolver resolver,
            SourceAdapter adapter) {
        String baseDigest = base.inspection().sourceDigest();
        List<? extends Operation> requestedOperations = List.copyOf(operations);
        if (requestedOperations.isEmpty()) throw new IllegalArgumentException("A change requires at least one operation");

        if (hasErrors(base.inspection().diagnostics())) {
            return rejected(base, diagnostic(
                    "CP1002",
                    "Base source is not compiler-clean",
                    base.moduleId(),
                    null,
                    "valid base source",
                    "compiler diagnostics",
                    List.of(),
                    contextRequest(base, base.moduleId())));
        }

        List<Replacement> replacements = new ArrayList<>();
        Set<SemanticId> changedSymbols = new LinkedHashSet<>();
        Set<SemanticId> changedNodes = new LinkedHashSet<>();
        for (int operationIndex = 0; operationIndex < requestedOperations.size(); operationIndex++) {
            Operation operation = requestedOperations.get(operationIndex);
            Target target = base.targets().get(operation.targetId());
            if (target == null) {
                return rejected(base, diagnostic(
                        "CP1003",
                        "Unknown or stale semantic target " + operation.targetId().value(),
                        operation.targetId(),
                        null,
                        "target issued for " + baseDigest,
                        "missing target",
                        List.of(),
                        contextRequest(base, base.moduleId())));
            }
            switch (operation) {
                case AddDeclaration value -> {
                    if (!target.kind().equals("module")) {
                        return wrongKind(base, operation, target, "module");
                    }
                    if (value.declaration() == null || value.declaration().isBlank()) {
                        return nullSource(base, operation, target, "DEAL declaration");
                    }
                    var syntaxErrors = declarationSyntaxDiagnostics(value.declaration(), modulePath, operation, operationIndex);
                    if (!syntaxErrors.isEmpty()) return new ChangeResult(false, source, baseDigest,
                            base.inspection(), syntaxErrors);
                    String addedIdentity = singleDeclarationIdentity(value.declaration(), modulePath);
                    if (addedIdentity.equals("invalid-or-multiple-declarations")
                            || addedIdentity.equals("unsupported-declaration")) {
                        return rejected(base, diagnostic(
                                "CP1013",
                                "addDeclaration accepts exactly one complete top-level class or function",
                                target.id(), target.range(), "one class or function declaration",
                                addedIdentity,
                                List.of(new RepairScope(ADD_DECLARATION, target.id())),
                                contextRequest(base, target.id())).withOperationIndex(operationIndex));
                    }
                    String separator = source.isEmpty() || source.endsWith("\n") ? "" : "\n";
                    replacements.add(new Replacement(
                            target.end(), target.end(), separator + value.declaration().strip() + "\n", false));
                }
                case RemoveDeclaration ignored -> {
                    if (!target.kind().equals("declaration")) {
                        return wrongKind(base, operation, target, "declaration");
                    }
                    replacements.add(new Replacement(target.start(), target.end(), "", false));
                    changedSymbols.add(target.ownerId());
                }
                case ReplaceDeclaration value -> {
                    if (!target.kind().equals("declaration")) {
                        return wrongKind(base, operation, target, "declaration");
                    }
                    if (value.declaration() == null || value.declaration().isBlank()) {
                        return nullSource(base, operation, target, "DEAL declaration");
                    }
                    var syntaxErrors = declarationSyntaxDiagnostics(value.declaration(), modulePath, operation, operationIndex);
                    if (!syntaxErrors.isEmpty()) return new ChangeResult(false, source, baseDigest,
                            base.inspection(), syntaxErrors);
                    String replacementIdentity = singleDeclarationIdentity(
                            value.declaration(), modulePath);
                    if (!target.id().value().equals(replacementIdentity)) {
                        return rejected(base, diagnostic(
                                "CP1012",
                                "Declaration replacement must contain exactly one declaration with the same identity",
                                target.id(), target.range(), target.id().value(), replacementIdentity,
                                List.of(new RepairScope(REPLACE_DECLARATION, target.id())),
                                contextRequest(base, target.id())).withOperationIndex(operationIndex));
                    }
                    replacements.add(new Replacement(
                            target.start(), target.end(), value.declaration().strip(), false));
                    changedSymbols.add(target.ownerId());
                }
                case ReplaceFunctionBody value -> {
                    if (!target.kind().equals("function-body")) {
                        return wrongKind(base, operation, target, "function-body");
                    }
                    if (value.body() == null) return nullSource(base, operation, target, "DEAL statements");
                    if (looksLikeCompleteFunctionDeclaration(value.body())) {
                        return rejected(base, bodyStatementsOnly(operation, target));
                    }
                    replacements.add(new Replacement(
                            target.contentStart(), target.contentEnd(), value.body().trim(), true));
                    changedSymbols.add(target.ownerId());
                    changedNodes.add(target.id());
                }
                case ReplaceBlockBody value -> {
                    if (!target.kind().equals("block")) {
                        return wrongKind(base, operation, target, "block");
                    }
                    if (value.body() == null) return nullSource(base, operation, target, "DEAL statements");
                    if (looksLikeCompleteFunctionDeclaration(value.body())) {
                        return rejected(base, bodyStatementsOnly(operation, target));
                    }
                    replacements.add(new Replacement(
                            target.contentStart(), target.contentEnd(), value.body().trim(), true));
                    changedSymbols.add(target.ownerId());
                    changedNodes.add(target.id());
                }
                case SetCapabilities value -> {
                    if (!target.kind().equals("module")) {
                        return wrongKind(base, operation, target, "module");
                    }
                    List<String> capabilities;
                    try {
                        capabilities = canonicalCapabilities(value.capabilities());
                    } catch (IllegalArgumentException invalid) {
                        return rejected(base, diagnostic(
                                "CP1030",
                                invalid.getMessage(),
                                target.id(), target.range(),
                                "unique lowercase dotted capability identifiers",
                                String.valueOf(value.capabilities()),
                                List.of(new RepairScope(SET_CAPABILITIES, target.id())),
                                contextRequest(base, target.id())));
                    }
                    Matcher matcher = CAPABILITY.matcher(source);
                    while (matcher.find()) {
                        replacements.add(new Replacement(matcher.start(), matcher.end(), "", false));
                    }
                    String header = capabilities.stream()
                            .map(capability -> "// generated-capability: " + capability + "\n")
                            .collect(java.util.stream.Collectors.joining());
                    if (!header.isEmpty()) replacements.add(new Replacement(0, 0, header, false));
                    changedSymbols.add(target.id());
                }
            }
        }
        replacements.sort(Comparator.comparingInt(Replacement::start)
                .thenComparingInt(Replacement::end));
        for (int index = 1; index < replacements.size(); index++) {
            if (replacements.get(index - 1).end() > replacements.get(index).start()) {
                return rejected(base, diagnostic(
                        "CP1006",
                        "One transaction cannot replace overlapping semantic nodes",
                        base.moduleId(),
                        null,
                        "non-overlapping operations",
                        "overlapping ranges",
                        List.of(),
                        contextRequest(base, base.moduleId())));
            }
        }

        String candidate = applyReplacements(source, replacements);
        Analysis checked = analyze(candidate, modulePath, resolver, adapter);
        if (hasErrors(checked.inspection().diagnostics())) {
            List<StructuredDiagnostic> scoped = checked.inspection().diagnostics().stream()
                    .map(value -> scopeDiagnostic(value, requestedOperations, base, checked))
                    .toList();
            return new ChangeResult(
                    false,
                    source,
                    base.inspection().sourceDigest(),
                    base.inspection(),
                    scoped);
        }

        Set<SemanticId> beforeSymbols = new LinkedHashSet<>(base.symbolsById().keySet());
        return new ChangeResult(
                true,
                candidate,
                checked.inspection().sourceDigest(),
                checked.inspection(),
                List.of());
    }

    public static String digest(String source) {
        try {
            // Hash exact source units, not a charset encoder's replacement for
            // isolated surrogates. Revisions/fingerprints must distinguish every
            // Java source snapshot accepted by the frontend, including comments.
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            for (int index = 0; index < source.length(); index++) {
                char unit = source.charAt(index);
                hash.update((byte) (unit >>> 8));
                hash.update((byte) unit);
            }
            byte[] bytes = hash.digest();
            StringBuilder result = new StringBuilder(bytes.length * 2);
            for (byte value : bytes) result.append(String.format("%02x", value));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Analysis analyze(
            String source, String modulePath, ModuleResolver resolver, SourceAdapter adapter) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(modulePath, "modulePath");
        Objects.requireNonNull(adapter, "adapter");
        String parserSource = Objects.requireNonNull(adapter.parserSource(source), "adapter parser source");
        requireSameGeometry(source, parserSource);
        String sourceDigest = digest(source);
        SemanticId moduleId = new SemanticId("deal:module:" + modulePath);
        LexResult lexed = new Lexer(parserSource, modulePath).tokenize();
        ParseResult parsed = new Parser(lexed.tokens(), modulePath).parse();
        List<CompilerDiagnostic> rawDiagnostics = new ArrayList<>(lexed.diagnostics());
        rawDiagnostics.addAll(parsed.diagnostics());
        NameResolver names = new NameResolver(modulePath, resolver);
        SymbolTable symbols = names.resolve(parsed.program());
        // Recovery ASTs can omit later declarations. Their unresolved names must not
        // authorize adding dependencies until the syntax has been repaired.
        if (rawDiagnostics.stream().noneMatch(value -> value.severity().equals("error"))) {
            for (CompilerDiagnostic diagnostic : names.diagnostics()) {
                if (!rawDiagnostics.contains(diagnostic)) rawDiagnostics.add(diagnostic);
            }
        }
        if (rawDiagnostics.stream().noneMatch(value -> value.severity().equals("error"))) {
            CheckResult checked = TypeChecker.check(modulePath, symbols, names, parsed.program());
            // Field types can be resolved lazily by the checker; retain their owning diagnostics.
            names.diagnostics().stream().filter(value -> !rawDiagnostics.contains(value)).forEach(rawDiagnostics::add);
            for (CompilerDiagnostic diagnostic : checked.diagnostics()) {
                if (!rawDiagnostics.contains(diagnostic)) rawDiagnostics.add(diagnostic);
            }
        }

        SourceIndex index = new SourceIndex(source);
        Map<String, FunctionInfo> functionsByName = new LinkedHashMap<>();
        Map<String, ClassInfo> classesByName = new LinkedHashMap<>();
        for (StatementNode statement : parsed.program().statements()) {
            boolean exported = statement instanceof ExportDeclaration;
            StatementNode declaration = exported ? ((ExportDeclaration) statement).declaration() : statement;
            Span declarationSpan = declarationSpan(statement, declaration);
            if (declaration instanceof FunctionDeclaration function) {
                SemanticId id = symbolId(modulePath, "function", function.name());
                functionsByName.put(function.name(), new FunctionInfo(id, function, declarationSpan, exported));
            } else if (declaration instanceof ClassDeclaration value) {
                SemanticId id = symbolId(modulePath, "class", value.name());
                classesByName.put(value.name(), new ClassInfo(id, value, declarationSpan, exported));
            }
        }

        Map<SemanticId, Target> targets = new LinkedHashMap<>();
        targets.put(moduleId, new Target(
                moduleId, moduleId, "module", null, 0, source.length(), source.length(), source.length()));
        for (ClassInfo info : classesByName.values()) {
            int start = index.offset(info.declarationSpan().startLine(), info.declarationSpan().startColumn());
            int end = index.offsetAfter(info.declarationSpan().endLine(), info.declarationSpan().endColumn());
            targets.put(info.id(), new Target(
                    info.id(), info.id(), "declaration", range(info.declarationSpan()), start, end, start, end));
        }
        for (FunctionInfo info : functionsByName.values()) {
            int start = index.offset(info.declarationSpan().startLine(), info.declarationSpan().startColumn());
            int end = index.offsetAfter(info.declarationSpan().endLine(), info.declarationSpan().endColumn());
            targets.put(info.id(), new Target(
                    info.id(), info.id(), "declaration", range(info.declarationSpan()), start, end, start, end));
        }
        List<NodeSnapshot> nodes = new ArrayList<>();
        Map<SemanticId, Set<SemanticId>> callees = new LinkedHashMap<>();
        for (FunctionInfo info : functionsByName.values()) {
            Set<String> calledNames = calledFunctionNames(info, info.function().body());
            Set<SemanticId> calledIds = new LinkedHashSet<>();
            calledNames.forEach(name -> Optional.ofNullable(functionsByName.get(name))
                    .map(FunctionInfo::id).ifPresent(calledIds::add));
            callees.put(info.id(), calledIds);
            collectBlocks(info, info.function().body(), "body", sourceDigest, index, targets, nodes, true);
            collectSemanticOwners(info.id(), info.function().body(), sourceDigest, index, targets, nodes);
        }
        for (StatementNode statement : parsed.program().statements()) {
            StatementNode declaration = statement instanceof ExportDeclaration export ? export.declaration() : statement;
            if (!(declaration instanceof FunctionDeclaration) && !(declaration instanceof ClassDeclaration))
                collectSemanticOwners(moduleId, declaration, sourceDigest, index, targets, nodes);
        }
        Map<SemanticId, Set<SemanticId>> callers = new LinkedHashMap<>();
        callees.forEach((caller, values) -> values.forEach(callee ->
                callers.computeIfAbsent(callee, ignored -> new LinkedHashSet<>()).add(caller)));

        List<SymbolSnapshot> symbolSnapshots = new ArrayList<>();
        for (ClassInfo info : classesByName.values()) {
            String text = index.slice(info.declarationSpan());
            symbolSnapshots.add(new SymbolSnapshot(
                    info.id(), "class", info.value().name(), range(info.declarationSpan()),
                    firstLine(text), digest(text),
                    List.of(), List.of()));
        }
        for (FunctionInfo info : functionsByName.values()) {
            String text = index.slice(info.declarationSpan());
            symbolSnapshots.add(new SymbolSnapshot(
                    info.id(), "function", info.function().name(), range(info.declarationSpan()),
                    firstLine(text), digest(text),
                    List.copyOf(callers.getOrDefault(info.id(), Set.of())),
                    List.copyOf(callees.getOrDefault(info.id(), Set.of()))));
        }
        symbolSnapshots.sort(Comparator.comparing(value -> value.id().value()));
        Map<SemanticId, SymbolSnapshot> symbolsById = new LinkedHashMap<>();
        symbolSnapshots.forEach(value -> symbolsById.put(value.id(), value));

        AppInterfaceSnapshot appInterface = appInterface(
                source,
                modulePath,
                functionsByName,
                classesByName,
                index);
        var sourceRevisions = new LinkedHashMap<String, String>();
        resolver.diagnosticSources().forEach((file, text) -> sourceRevisions.put(file,
                deal.diagnostics.DiagnosticOccurrence.sourceRevision(file, text)));
        List<StructuredDiagnostic> diagnostics = deal.diagnostics.DiagnosticOrder.exactDistinct(rawDiagnostics).stream()
                .map(value -> {
                    var withSource = value.withExcerpt(deal.diagnostics.DiagnosticExcerpt.fromSource(modulePath, source, value.range()));
                    var occurrence = deal.diagnostics.DiagnosticOccurrence.fromSource(modulePath, source, withSource);
                    return withSource.withOccurrence(occurrence == null ? null : occurrence.withSourceRevisions(sourceRevisions));
                })
                .map(value -> diagnostic(value, moduleId, functionsByName.values(), classesByName.values(), targets.values())
                        .withMissingSymbols(value.missingSymbols())
                        .withExcerpt(value.excerpt()).withOccurrence(value.occurrence()))
                .map(value -> value.withContextRequest(contextRequest(source, sourceDigest, moduleId, targets, value.ownerId())))
                .toList();
        Inspection inspection = new Inspection(
                sourceDigest,
                moduleId,
                symbolSnapshots,
                nodes,
                appInterface,
                ALLOWED_OPERATIONS,
                diagnostics);
        return new Analysis(source, inspection, moduleId, targets, symbolsById);
    }

    private static void requireSameGeometry(String source, String parserSource) {
        if (source.length() != parserSource.length())
            throw new IllegalArgumentException("Source adapter must preserve UTF-16 source length");
        for (int index = 0; index < source.length(); index++) {
            char original = source.charAt(index), adapted = parserSource.charAt(index);
            if (original != adapted && (isSourceLineBreak(original) || isSourceLineBreak(adapted)))
                throw new IllegalArgumentException("Source adapter must preserve line terminators at UTF-16 offset " + index);
        }
    }

    private static boolean isSourceLineBreak(char unit) {
        return unit == '\r' || unit == '\n' || unit == '\u2028' || unit == '\u2029';
    }

    private static void collectBlocks(
            FunctionInfo owner,
            Block block,
            String path,
            String sourceDigest,
            SourceIndex index,
            Map<SemanticId, Target> targets,
            List<NodeSnapshot> nodes,
            boolean functionBody) {
        SemanticId id = nodeId(sourceDigest, owner.id(), path);
        int start = index.offset(block.span().startLine(), block.span().startColumn()) + 1;
        int end = index.offsetAfter(block.span().endLine(), block.span().endColumn()) - 1;
        String kind = functionBody ? "function-body" : "block";
        Target target = new Target(id, owner.id(), kind, range(block.span()), start - 1, end + 1, start, end);
        targets.put(id, target);
        nodes.add(new NodeSnapshot(id, owner.id(), kind, range(block.span()), digest(index.slice(block.span()))));
        int child = 0;
        for (StatementNode statement : block.statements()) {
            collectNestedBlocks(owner, statement, path + "/" + child++, sourceDigest, index, targets, nodes);
        }
    }

    private static void collectNestedBlocks(
            FunctionInfo owner,
            StatementNode statement,
            String path,
            String sourceDigest,
            SourceIndex index,
            Map<SemanticId, Target> targets,
            List<NodeSnapshot> nodes) {
        switch (statement) {
            case Block value -> collectBlocks(owner, value, path, sourceDigest, index, targets, nodes, false);
            case IfStatement value -> {
                collectBlocks(owner, value.thenBlock(), path + "/then", sourceDigest, index, targets, nodes, false);
                value.elseBranch().ifPresent(branch -> {
                    if (branch instanceof Either.Left<IfStatement, Block> left) {
                        collectNestedBlocks(owner, left.value(), path + "/else-if", sourceDigest, index, targets, nodes);
                    } else if (branch instanceof Either.Right<IfStatement, Block> right) {
                        collectBlocks(owner, right.value(), path + "/else", sourceDigest, index, targets, nodes, false);
                    }
                });
            }
            case WhileStatement value -> collectBlocks(owner, value.body(), path + "/while", sourceDigest, index, targets, nodes, false);
            case ForStatement value -> collectBlocks(owner, value.body(), path + "/for", sourceDigest, index, targets, nodes, false);

            case ForOfStatement value -> collectBlocks(owner, value.body(), path + "/for-of", sourceDigest, index, targets, nodes, false);
            case TryStatement value -> {
                collectBlocks(owner, value.tryBlock(), path + "/try", sourceDigest, index, targets, nodes, false);
                collectBlocks(owner, value.catchBlock(), path + "/catch", sourceDigest, index, targets, nodes, false);
            }
            default -> { }
        }
    }

    private static void collectSemanticOwners(SemanticId owner, StatementNode statement, String sourceDigest, SourceIndex index,
            Map<SemanticId, Target> targets, List<NodeSnapshot> nodes) {
        // One walk per root; read-only owners create no nested edit authority.
        for (var semantic : DeclarationReferences.semanticOwners(statement)) {
            Span span = semantic.span();
            if (!span.hasScalarOffsets()) continue;
            String semanticPath = "semantic/" + semantic.kind() + "/" + span.startScalarOffset() + "/" + span.endScalarOffset();
            SemanticId id = nodeId(sourceDigest, owner, semanticPath);
            if (targets.containsKey(id)) continue;
            int start = index.offset(span.startLine(), span.startColumn());
            int end = index.offsetAfter(span.endLine(), span.endColumn());
            targets.put(id, new Target(id, owner, semantic.kind(), span.range(), start, end, start, end));
            nodes.add(new NodeSnapshot(id, owner, semantic.kind(), span.range(), digest(index.slice(span))));
        }
    }

    /**
     * Names a function body depends on, taken from the binding-aware reference walker so shadowed
     * locals and parameters never register as callees.
     */
    private static Set<String> calledFunctionNames(FunctionInfo info, Block body) {
        Set<String> bindings = new HashSet<>();
        info.function().params().forEach(parameter -> bindings.add(parameter.name()));
        Set<String> names = new LinkedHashSet<>();
        DeclarationReferences.collect(body, bindings).stream()
                .filter(reference -> reference.kind().equals("function"))
                .forEach(reference -> names.add(reference.name()));
        return names;
    }

    private static AppInterfaceSnapshot appInterface(
            String source,
            String modulePath,
            Map<String, FunctionInfo> functions,
            Map<String, ClassInfo> classes,
            SourceIndex index) {
        FunctionInfo initial = functions.get("initialState");
        if (initial == null || initial.function().isExternal()) return null;
        String root = typeName(initial.function().returnType());
        ClassInfo rootClass = classes.get(root);
        if (rootClass == null) return null;
        Set<String> actionNames = new LinkedHashSet<>();
        for (FunctionInfo info : functions.values()) {
            FunctionDeclaration function = info.function();
            if (function.params().size() != 2) continue;
            if (!typeName(function.params().get(0).type()).equals(root)) continue;
            if (!typeName(function.returnType()).equals(root)) continue;
            actionNames.add(typeName(function.params().get(1).type()));
        }
        List<TypeSnapshot> types = classes.values().stream()
                .filter(info -> !actionNames.contains(info.value().name()))
                .map(info -> typeSnapshot(modulePath, info, index))
                .toList();
        List<TypeSnapshot> actions = actionNames.stream()
                .map(classes::get)
                .filter(Objects::nonNull)
                .map(info -> typeSnapshot(modulePath, info, index))
                .toList();
        List<String> capabilities = new ArrayList<>();
        Matcher matcher = CAPABILITY.matcher(source);
        while (matcher.find()) capabilities.add(matcher.group(1));
        String schema = classes.get(root).value().fields().stream()
                .map(field -> field.name() + ":" + typeName(field.type()) + ":" + field.optional())
                .reduce("", (left, right) -> left + "|" + right);
        String interfaceFingerprint = digest(root + "|" + types + "|" + actions + "|" + capabilities);
        return new AppInterfaceSnapshot(
                "app-interface-v1",
                interfaceFingerprint,
                root,
                types,
                actions,
                capabilities);
    }

    private static TypeSnapshot typeSnapshot(String modulePath, ClassInfo info, SourceIndex index) {
        List<FieldSnapshot> fields = info.value().fields().stream()
                .map(field -> new FieldSnapshot(
                        field.name(),
                        typeName(field.type()),
                        field.optional(),
                        field.type() instanceof ArrayType))
                .toList();
        return new TypeSnapshot(info.id(), info.value().name(), fields);
    }

    private static String typeName(TypeNode type) {
        return switch (type) {
            case NamedType value -> value.name();
            case QualifiedType value -> value.moduleName() + "." + value.typeName();
            case ArrayType value -> typeName(value.elementType()) + "[]";
            case NullableType value -> typeName(value.innerType()) + "?";
            default -> type.toString();
        };
    }

    private static StructuredDiagnostic diagnostic(
            CompilerDiagnostic value,
            SemanticId moduleId,
            Iterable<FunctionInfo> functions,
            Iterable<ClassInfo> classes,
            Iterable<Target> targets) {
        FunctionInfo owner = null;
        for (FunctionInfo function : functions) {
            if (encloses(function.declarationSpan().range(), value.range())
                    && (owner == null || function.declarationSpan().range().scalarLength() < owner.declarationSpan().range().scalarLength())) {
                owner = function;
            }
        }
        SemanticId ownerId = owner == null ? moduleId : owner.id();
        List<RepairScope> scopes = owner == null
                ? List.of()
                : List.of(new RepairScope(
                        encloses(owner.function().body().span().range(), value.range())
                                ? REPLACE_FUNCTION_BODY : REPLACE_DECLARATION, owner.id()));
        if (owner == null) {
            for (ClassInfo valueClass : classes) {
                if (encloses(valueClass.declarationSpan().range(), value.range())) {
                    ownerId = valueClass.id();
                    scopes = List.of(new RepairScope(REPLACE_DECLARATION, ownerId));
                    break;
                }
            }
        }
        // Semantic ownership is a declaration; body operations require their exact node identity.
        if (owner != null && encloses(owner.function().body().span().range(), value.range())) {
            Target body = null;
            for (Target target : targets) {
                if (target.ownerId().equals(ownerId) && target.kind().equals("function-body")) {
                    body = target;
                    break;
                }
            }
            scopes = body == null ? List.of() : List.of(new RepairScope(REPLACE_FUNCTION_BODY, body.id()));
            Target smallest = null;
            for (Target target : targets) {
                if (!target.ownerId().equals(ownerId) || !target.kind().equals("block")) continue;
                DiagnosticRange block = target.range();
                DiagnosticRange failure = value.range();
                if (block.origin() != RangeOrigin.SOURCE || failure.origin() != RangeOrigin.SOURCE
                        || !block.file().equals(failure.file())
                        || failure.startScalarOffset() < block.startScalarOffset()
                        || failure.endScalarOffset() > block.endScalarOffset()) continue;
                if (smallest == null || block.scalarLength() < smallest.range().scalarLength()) smallest = target;
            }
            if (smallest != null) scopes = List.of(new RepairScope(REPLACE_BLOCK_BODY, smallest.id()));
        }
        var compilerRange = value.range();
        Target semanticOwner = null;
        for (Target target : targets) {
            if (!target.ownerId().equals(ownerId) || !readOnlyOwner(target) || !encloses(target.range(), value.range())) continue;
            if (semanticOwner == null || target.range().scalarLength() < semanticOwner.range().scalarLength()) semanticOwner = target;
        }
        if (semanticOwner != null) ownerId = semanticOwner.id();
        return new StructuredDiagnostic(
                value.code(),
                value.severity(),
                value.message(),
                compilerRange,
                ownerId,
                value.facts().expected(),
                value.facts().actual(),
                relatedDeclarations(value, targets),
                scopes,
                null,
                value.notes()).withFacts(value.facts());
    }

    private static boolean readOnlyOwner(Target target) {
        return target.kind().equals("nested-function") || target.kind().equals("nested-class")
                || target.kind().equals("function-expression");
    }

    /** Correlate producer-owned secondary ranges with existing local declaration targets only. */
    private static List<SemanticId> relatedDeclarations(CompilerDiagnostic diagnostic, Iterable<Target> targets) {
        Set<SemanticId> related = new LinkedHashSet<>();
        for (var note : diagnostic.notes()) {
            if (note.range() == null) continue;
            Target selected = null;
            boolean ambiguous = false;
            for (Target target : targets) {
                if ((!target.kind().equals("declaration") && !readOnlyOwner(target)) || !encloses(target.range(), note.range())) continue;
                if (selected == null || target.range().scalarLength() < selected.range().scalarLength()) {
                    selected = target;
                    ambiguous = false;
                } else if (target.range().scalarLength() == selected.range().scalarLength()
                        && !target.id().equals(selected.id())) ambiguous = true;
            }
            if (selected != null && !ambiguous) related.add(selected.id());
        }
        return List.copyOf(related);
    }

    private static boolean encloses(DiagnosticRange outer, DiagnosticRange inner) {
        return outer != null && inner != null && outer.origin() == RangeOrigin.SOURCE
                && inner.origin() == RangeOrigin.SOURCE && outer.file().equals(inner.file())
                && outer.startScalarOffset() <= inner.startScalarOffset()
                && inner.endScalarOffset() <= outer.endScalarOffset();
    }

    private static StructuredDiagnostic diagnostic(
            String code,
            String message,
            SemanticId owner,
            DiagnosticRange range,
            String expected,
            String actual,
            List<RepairScope> scopes,
            CompilerProtocol.ContextRequest contextRequest) {
        return new StructuredDiagnostic(
                code, "error", message, range, owner, expected, actual,
                List.of(), scopes, contextRequest).withFacts(protocolFacts(code, expected, actual));
    }

    /** Classify the rejected protocol contract, never the text of its message. */
    private static deal.diagnostics.DiagnosticFacts protocolFacts(String code, String expected, String actual) {
        String reason = switch (code) {
            case "CP1001" -> "amend.stale-base";
            case "CP1002" -> "amend.invalid-base";
            case "CP1003" -> "amend.unknown-target";
            case "CP1004" -> "amend.missing-source";
            case "CP1005" -> "amend.target-kind";
            case "CP1006" -> "amend.overlapping-operations";
            case "CP1007" -> "amend.body-payload";
            case "CP1010" -> "amend.missing-fingerprint";
            case "CP1011" -> "amend.stale-fingerprint";
            case "CP1012" -> "amend.declaration-identity";
            case "CP1013" -> "amend.declaration-count";
            case "CP1020" -> "amend.unknown-anchor";
            case "CP1030" -> "amend.capability-set";
            default -> code;
        };
        String guidance = switch (code) {
            case "CP1001", "CP1003", "CP1010", "CP1011", "CP1020" ->
                "Inspect the current module and query the intended target again. Submit the current source digest and "
                    + "the compiler-issued target identity and fingerprint; a context read does not authorize an edit.";
            case "CP1002" ->
                "Correct the base source diagnostics and inspect that revision before submitting a change; rejected operations were not applied.";
            case "CP1004" ->
                "Provide an explicitly chosen source payload matching the advertised operation; no implementation is inferred from the diagnostic.";
            case "CP1005" ->
                "Query the intended target and select an operation advertised for its kind; do not substitute a declaration identity for a body identity.";
            case "CP1006" ->
                "Choose one replacement for each overlapping region, or split the edits into separately inspected and checked revisions.";
            case "CP1007" ->
                "Supply only the intended statements inside the existing body, without a function declaration or outer braces; "
                    + "use a separately advertised declaration replacement when changing a signature.";
            case "CP1012" ->
                "Supply exactly one complete declaration preserving the queried identity. A rename or additional declaration requires separately advertised operations.";
            case "CP1013" ->
                "Submit exactly one complete class or function declaration per addDeclaration operation, then recheck the assembled candidate.";
            case "CP1030" ->
                "Choose a unique set of lowercase dotted capability identifiers and recheck the transaction; no capability is inferred or granted by this diagnostic.";
            default -> "";
        };
        return new deal.diagnostics.DiagnosticFacts(reason, "amend.change", expected, actual,
                guidance.isEmpty() ? List.of() : List.of(guidance));
    }

    private static StructuredDiagnostic scopeDiagnostic(
            StructuredDiagnostic diagnostic,
            List<? extends Operation> operations,
            Analysis base,
            Analysis candidate) {
        SemanticId repairOwner = diagnostic.ownerId();
        Target semanticTarget = candidate.targets().get(repairOwner);
        if (semanticTarget != null && readOnlyOwner(semanticTarget)) repairOwner = semanticTarget.ownerId();
        SemanticId selectedOwner = repairOwner;
        List<Operation> ownedOperations = operations.stream()
                .filter(operation -> operationOwner(operation, base).equals(selectedOwner))
                .map(Operation.class::cast)
                .toList();
        List<RepairScope> scopes = ownedOperations.stream()
                .map(operation -> new RepairScope(operationName(operation), operation.targetId()))
                .toList();
        return new StructuredDiagnostic(
                diagnostic.code(), diagnostic.severity(), diagnostic.message(), diagnostic.range(),
                diagnostic.ownerId(), diagnostic.facts(),
                diagnostic.relatedIds(), scopes,
                diagnostic.contextRequest(), diagnostic.notes(), diagnostic.operationIndex(), diagnostic.missingSymbols(), diagnostic.excerpt(),
                diagnostic.occurrence() == null ? null : diagnostic.occurrence()
                    .withSnapshotKind(deal.diagnostics.DiagnosticOccurrence.SnapshotKind.REJECTED_CANDIDATE));
    }

    private static SemanticId operationOwner(Operation operation, Analysis base) {
        if (operation instanceof AddDeclaration value) {
            String modulePrefix = "deal:module:";
            String modulePath = base.moduleId().value().startsWith(modulePrefix)
                    ? base.moduleId().value().substring(modulePrefix.length())
                    : base.moduleId().value();
            SemanticId produced = declarationSemanticId(value.declaration(), modulePath);
            return produced == null ? base.moduleId() : produced;
        }
        Target target = base.targets().get(operation.targetId());
        return target == null ? operation.targetId() : target.ownerId();
    }

    private static ChangeResult rejected(Analysis base, StructuredDiagnostic diagnostic) {
        return new ChangeResult(
                false,
                base.source(),
                base.inspection().sourceDigest(),
                base.inspection(),
                List.of(diagnostic.contextRequest() == null
                        ? diagnostic.withContextRequest(contextRequest(base, diagnostic.ownerId())) : diagnostic));
    }

    private static ChangeResult wrongKind(
            Analysis base, Operation operation, Target target, String expectedKind) {
        return rejected(base, diagnostic(
                "CP1005",
                "Operation does not match semantic target kind " + target.kind(),
                operation.targetId(),
                target.range(),
                expectedKind,
                target.kind(),
                List.of(),
                contextRequest(base, target.id())));
    }

    private static ChangeResult nullSource(
            Analysis base, Operation operation, Target target, String expected) {
        return rejected(base, diagnostic(
                "CP1004",
                "Operation source cannot be null or blank",
                operation.targetId(),
                target.range(),
                expected,
                "null or blank",
                List.of(new RepairScope(operationName(operation), operation.targetId())),
                contextRequest(base, target.id())));
    }

    private static boolean looksLikeCompleteFunctionDeclaration(String source) {
        return COMPLETE_FUNCTION_DECLARATION.matcher(source).matches();
    }

    private static StructuredDiagnostic bodyStatementsOnly(Operation operation, Target target) {
        return diagnostic(
                "CP1007",
                "Body replacement accepts only statements inside the existing body; omit the function declaration and outer braces",
                operation.targetId(),
                target.range(),
                "statement list, for example: return state;",
                "complete function declaration",
                List.of(new RepairScope(operationName(operation), operation.targetId())),
                null);
    }

    private static String applyReplacements(String source, List<Replacement> replacements) {
        StringBuilder result = new StringBuilder(source);
        for (int index = replacements.size() - 1; index >= 0; index--) {
            Replacement replacement = replacements.get(index);
            String value = replacement.blockBody()
                    ? formatBody(replacement.source(), source, replacement.start())
                    : replacement.source();
            result.replace(replacement.start(), replacement.end(), value);
        }
        return result.toString();
    }

    private static String formatBody(String body, String source, int offset) {
        if (body.isBlank()) return "";
        int lineStart = source.lastIndexOf('\n', Math.max(0, offset - 1)) + 1;
        String indentation = source.substring(lineStart, offset).replaceAll("[^ \\t]", "");
        String child = indentation + "  ";
        String normalized = body.lines().map(String::stripTrailing).reduce((a, b) -> a + "\n" + b).orElse("");
        return "\n" + normalized.lines().map(line -> child + line.stripLeading()).reduce((a, b) -> a + "\n" + b).orElse("") + "\n" + indentation;
    }

    private static String signature(SourceIndex index, FunctionDeclaration function) {
        int start = index.offset(function.span().startLine(), function.span().startColumn());
        int body = index.offset(function.body().span().startLine(), function.body().span().startColumn());
        return index.source().substring(start, body).trim();
    }

    private static String firstLine(String text) {
        int newline = text.indexOf('\n');
        return (newline < 0 ? text : text.substring(0, newline)).trim();
    }

    private static String fingerprint(AppInterfaceSnapshot value) {
        return value == null ? "" : value.fingerprint();
    }

    private static boolean contains(Span span, int line, int column) {
        boolean afterStart = line > span.startLine()
                || line == span.startLine() && column >= span.startColumn();
        boolean beforeEnd = line < span.endLine()
                || line == span.endLine() && column <= span.endColumn();
        return afterStart && beforeEnd;
    }

    private static boolean hasErrors(List<StructuredDiagnostic> diagnostics) {
        return diagnostics.stream().anyMatch(value -> value.severity().equals("error"));
    }

    private static DiagnosticRange range(Span value) {
        return value.range();
    }

    private static Span declarationSpan(StatementNode statement, StatementNode declaration) {
        Span outer = statement.span();
        // Function declaration spans may include a following lookahead token.
        // The parsed body (or external semicolon) owns the exact declaration end.
        Span inner = declaration instanceof FunctionDeclaration function ? function.body().span() : declaration.span();
        return new Span(
                outer.file(), outer.startLine(), outer.startColumn(),
                inner.endLine(), inner.endColumn(),
                outer.startScalarOffset(), inner.endScalarOffset());
    }

    private static String singleDeclarationIdentity(String source, String modulePath) {
        String identitySource = source.replaceAll(
                "(?m)^\\s*//\\s*@[^\\r\\n]*(?:\\R|$)", "");
        LexResult lexed = new Lexer(identitySource, modulePath).tokenize();
        ParseResult parsed = new Parser(lexed.tokens(), modulePath).parse();
        if (lexed.diagnostics().stream().anyMatch(value -> value.severity().equals("error"))
                || parsed.diagnostics().stream().anyMatch(value -> value.severity().equals("error"))
                || parsed.program().statements().size() != 1) {
            return "invalid-or-multiple-declarations";
        }
        StatementNode statement = parsed.program().statements().get(0);
        StatementNode declaration = statement instanceof ExportDeclaration exported
                ? exported.declaration() : statement;
        if (declaration instanceof ClassDeclaration value) {
            return symbolId(modulePath, "class", value.name()).value();
        }
        if (declaration instanceof FunctionDeclaration value) {
            return symbolId(modulePath, "function", value.name()).value();
        }
        return "unsupported-declaration";
    }

    private static List<StructuredDiagnostic> declarationSyntaxDiagnostics(
            String source, String modulePath, Operation operation, int operationIndex) {
        // Keep line coordinates while hiding framework annotations from the core parser.
        String parserSource = java.util.regex.Pattern.compile("(?m)^[ \\t]*//[ \\t]*@[^\\r\\n]*")
                .matcher(source).replaceAll(match -> " ".repeat(match.group().length()));
        LexResult lexed = new Lexer(parserSource, modulePath).tokenize();
        ParseResult parsed = new Parser(lexed.tokens(), modulePath).parse();
        List<CompilerDiagnostic> errors = new ArrayList<>(lexed.diagnostics());
        errors.addAll(parsed.diagnostics());
        return errors.stream().filter(value -> value.severity().equals("error")).map(value -> {
            var r = value.range();
            var withSource = value.withExcerpt(deal.diagnostics.DiagnosticExcerpt.fromSource(modulePath, source, r));
            return new StructuredDiagnostic(value.code(), value.severity(), value.message(),
                    r,
                    operation.targetId(), "", "", List.of(),
                    List.of(new RepairScope(operationName(operation), operation.targetId())),
                    null, value.notes(), operationIndex).withFacts(value.facts())
                    .withExcerpt(withSource.excerpt())
                    .withOccurrence(deal.diagnostics.DiagnosticOccurrence.fromSource(modulePath, source, withSource)
                        .withSnapshotKind(deal.diagnostics.DiagnosticOccurrence.SnapshotKind.REJECTED_PAYLOAD));
        }).toList();
    }

    private static SemanticId symbolId(String modulePath, String kind, String name) {
        return new SemanticId("deal:" + modulePath + ":" + kind + ":" + name);
    }

    private static SemanticId nodeId(String sourceDigest, SemanticId owner, String path) {
        return new SemanticId("deal-node:" + digest(sourceDigest + "\u0000" + owner.value() + "\u0000" + path).substring(0, 24));
    }

    private static String operationName(Operation operation) {
        return switch (operation) {
            case AddDeclaration ignored -> ADD_DECLARATION;
            case RemoveDeclaration ignored -> REMOVE_DECLARATION;
            case ReplaceDeclaration ignored -> REPLACE_DECLARATION;
            case ReplaceFunctionBody ignored -> REPLACE_FUNCTION_BODY;
            case ReplaceBlockBody ignored -> REPLACE_BLOCK_BODY;
            case SetCapabilities ignored -> SET_CAPABILITIES;
        };
    }

    private static RevisionRef revision(Analysis analysis) {
        return new RevisionRef(analysis.inspection().sourceDigest());
    }

    @SafeVarargs
    private static List<SemanticId> unique(List<SemanticId>... values) {
        Set<SemanticId> result = new LinkedHashSet<>();
        for (List<SemanticId> value : values) result.addAll(value);
        return List.copyOf(result);
    }

    private static List<OperationDescriptor> descriptorsFor(
            Analysis analysis, SemanticId symbolId, List<NodeSnapshot> nodes) {
        List<OperationDescriptor> result = new ArrayList<>();
        Target declaration = analysis.targets().get(symbolId);
        if (declaration != null) {
            result.add(descriptor(analysis, declaration));
            result.add(new OperationDescriptor(
                    REPLACE_DECLARATION, declaration.id(), targetFingerprint(analysis, declaration.id())));
        }
        for (NodeSnapshot node : nodes) {
            Target target = analysis.targets().get(node.id());
            if (target != null && !readOnlyOwner(target)) result.add(descriptor(analysis, target));
        }
        return List.copyOf(result);
    }

    private static OperationDescriptor descriptor(Analysis analysis, Target target) {
        if (target == null) throw new IllegalArgumentException("Missing semantic target");
        return switch (target.kind()) {
            case "module" -> new OperationDescriptor(
                    ADD_DECLARATION, target.id(), targetFingerprint(analysis, target.id()));
            case "declaration" -> new OperationDescriptor(
                    REMOVE_DECLARATION, target.id(), targetFingerprint(analysis, target.id()));
            case "function-body" -> new OperationDescriptor(
                    REPLACE_FUNCTION_BODY, target.id(), targetFingerprint(analysis, target.id()));
            case "block" -> new OperationDescriptor(
                    REPLACE_BLOCK_BODY, target.id(), targetFingerprint(analysis, target.id()));
            default -> throw new IllegalArgumentException("Unsupported semantic target kind " + target.kind());
        };
    }

    private static List<OperationDescriptor> moduleDescriptors(Analysis analysis, Target target) {
        return List.of(
                descriptor(analysis, target),
                new OperationDescriptor(
                        SET_CAPABILITIES, target.id(), targetFingerprint(analysis, target.id())));
    }

    private static List<String> canonicalCapabilities(List<String> capabilities) {
        Objects.requireNonNull(capabilities, "capabilities");
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String capability : capabilities) {
            if (capability == null || !capability.matches("[a-z][a-z0-9]*(?:\\.[a-z0-9]+)*")) {
                throw new IllegalArgumentException("Invalid host capability identifier: " + capability);
            }
            unique.add(capability);
        }
        return unique.stream().sorted().toList();
    }

    private static String targetFingerprint(Analysis analysis, SemanticId targetId) {
        if (targetId.equals(analysis.moduleId())) return analysis.inspection().sourceDigest();
        SymbolSnapshot symbol = analysis.symbolsById().get(targetId);
        if (symbol != null) return symbol.fingerprint();
        return analysis.inspection().nodes().stream()
                .filter(value -> value.id().equals(targetId))
                .map(NodeSnapshot::fingerprint)
                .findFirst()
                .orElse("");
    }

    private static SymbolSnapshot emptySymbol(SemanticId id) {
        return new SymbolSnapshot(id, "unknown", "", null, "", "", List.of(), List.of());
    }

    private static ModuleResolver rejectingResolver() {
        return new ModuleResolver() {
            @Override
            public Map<String, Type> resolveModule(String modulePath, String importingModule, Set<String> inProgress)
                    throws ModuleNotFoundException {
                throw new ModuleNotFoundException("Module not available in standalone workspace: " + modulePath);
            }

            @Override
            public Symbol.ClassSymbol resolveClassSymbol(String className, String modulePath, String importingModule)
                    throws ModuleNotFoundException {
                throw new ModuleNotFoundException("Module not available in standalone workspace: " + modulePath);
            }
        };
    }

    private record FunctionInfo(
            SemanticId id,
            FunctionDeclaration function,
            Span declarationSpan,
            boolean exported) {}

    private record ClassInfo(
            SemanticId id,
            ClassDeclaration value,
            Span declarationSpan,
            boolean exported) {}

    private record Target(
            SemanticId id,
            SemanticId ownerId,
            String kind,
            DiagnosticRange range,
            int start,
            int end,
            int contentStart,
            int contentEnd) {}

    private record Replacement(int start, int end, String source, boolean blockBody) {}

    private record Analysis(
            String source,
            Inspection inspection,
            SemanticId moduleId,
            Map<SemanticId, Target> targets,
            Map<SemanticId, SymbolSnapshot> symbolsById) {}

    private static final class SourceIndex {
        private final String source;
        private final int[] lineOffsets;

        private SourceIndex(String source) {
            this.source = source;
            List<Integer> offsets = new ArrayList<>();
            offsets.add(0);
            for (int index = 0; index < source.length(); index++) {
                char unit = source.charAt(index);
                if (unit == '\r') {
                    if (index + 1 < source.length() && source.charAt(index + 1) == '\n') index++;
                    offsets.add(index + 1);
                } else if (unit == '\n') offsets.add(index + 1);
            }
            lineOffsets = offsets.stream().mapToInt(Integer::intValue).toArray();
        }

        private String source() { return source; }

        private int offset(int line, int column) {
            return lineOffsets[Math.max(0, line - 1)] + Math.max(0, column - 1);
        }

        private int offsetAfter(int line, int column) {
            return Math.min(source.length(), offset(line, column) + 1);
        }

        private String slice(Span span) {
            return source.substring(offset(span.startLine(), span.startColumn()), offsetAfter(span.endLine(), span.endColumn()));
        }
    }
}
