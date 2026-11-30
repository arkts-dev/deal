package deal.test;

import deal.codegen.Backend;
import deal.diagnostics.CompilerDiagnostic;
import deal.module.CompilationOrchestrator;
import deal.semantic.*;
import deal.semantic.ir.*;
import java.nio.file.*;
import java.util.*;

/** Coherent boundary mutations pin the first rule on typed, raw and text transports. */
public final class SemanticTransportMutationTest {
    private static int checks;
    private static void equal(Object expected, Object actual) {
        checks++;
        if (!Objects.equals(expected, actual)) throw new AssertionError("expected " + expected + ", got " + actual);
    }
    private static SemanticOp boundary(SemanticOp op, RuntimeDescriptor descriptor) {
        var old = (KindPayload.BoundaryPayload) op.payload();
        var payload = new KindPayload.BoundaryPayload(old.kind(), descriptor, old.input(), old.realization());
        var draft = new OperationContractSnapshot(OperationContractSnapshot.VERSION, op.kind(), op.resultType(),
            op.operandTypes(), null, payload, op.failurePolicy(), op.contract().referencedSemanticIds(), "");
        var contract = new OperationContractSnapshot(draft.version(), draft.opKind(), draft.resultType(),
            draft.operandTypes(), draft.selector(), draft.payload(), draft.failurePolicy(), draft.referencedSemanticIds(),
            ContractSnapshotCanonicalizer.digest(draft));
        return new SemanticOp(op.opId(), op.kind(), op.origin(), op.result(), op.resultType(), op.operands(),
            op.operandTypes(), payload, op.failurePolicy(), contract);
    }
    private static LoweredModuleUnit replace(LoweredModuleUnit unit, SemanticOp changed) {
        var ops = unit.ops().stream().map(op -> op.opId().equals(changed.opId()) ? changed : op).toList();
        return new LoweredModuleUnit(unit.formatVersion(), unit.semanticProfile(), unit.moduleId(), unit.interfaceHash(),
            unit.loweringContextHash(), unit.requiredCapabilities(), unit.constructCoverage(), unit.classLayouts(),
            unit.functions(), unit.moduleInit(), unit.exportPlan(), unit.functionBindings(), ops, unit.bodyTable(),
            unit.classFactories(), unit.classBindingFacts());
    }
    private static void failure(Optional<CompilerDiagnostic> result, SemanticOp subject, String detail) {
        equal(true, result.isPresent());
        var diagnostic = result.orElseThrow();
        equal("E6005", diagnostic.code());
        equal(true, diagnostic.message().contains("validatorRule R-BOUNDARY-TRIPLE,"));
        equal(true, diagnostic.message().endsWith("(" + detail + ")"));
        equal(subject.origin().span().range(), diagnostic.range());
    }
    private static void mutations(LoweredModuleUnit unit, SemanticIrValidator.ComparisonFacts facts) {
        int cases = 0;
        for (var invocation : unit.ops()) {
            List<OpId> parameters;
            String parameterRule;
            if (invocation.payload() instanceof KindPayload.CallPayload payload
                    && payload.mode() == CallMode.DIRECT) {
                parameters = payload.parameterBoundaryOpIds();
                parameterRule = "the FUNCTION_PARAMETER boundary %d must check the declared parameter descriptor under the descriptor-kind rule";
            } else if (invocation.payload() instanceof KindPayload.ExternalEntryPayload payload) {
                // EXTERNAL_ENTRY has only its return cell; callback parameters are driven below.
                continue;
            } else if (invocation.payload() instanceof KindPayload.CallbackInvokePayload payload) {
                parameters = payload.parameterBoundaryOpIds();
                parameterRule = "callback parameters must be HOST_TO_DEAL under the descriptor-kind rule on the declared parameter descriptor";
            } else continue;
            for (int i = 0; i < parameters.size(); i++) {
                OpId id = parameters.get(i);
                var original = unit.ops().stream().filter(op -> op.opId().equals(id)).findFirst().orElseThrow();
                var old = (KindPayload.BoundaryPayload) original.payload();
                if (!(old.descriptor() instanceof RuntimeDescriptor.Number)) continue;
                var changed = boundary(original, RuntimeDescriptor.String.INSTANCE);
                equal(ContractSnapshotCanonicalizer.digest(changed.contract()), changed.contract().canonicalDigest());
                equal(false, changed.contract().canonicalDigest().equals(original.contract().canonicalDigest()));
                var broken = replace(unit, changed);
                String detail = parameterRule.formatted(i);
                var typed = SemanticIrValidator.validate(broken, facts);
                failure(typed, original, detail);
                String text = SemanticIrValidator.toUnitText(broken);
                failure(SemanticIrValidator.validateText(text, facts), original, detail);
                var raw = ContractSnapshotCanonicalizer.parseUnit((CanonicalJson.Obj) CanonicalJson.parse(text));
                var materialized = RawUnitMaterializer.materialize(raw);
                failure(SemanticIrValidator.validate(materialized, facts), original, detail);
                equal(typed, SemanticIrValidator.validateText(text, facts));
                equal(SemanticIrValidator.toUnitText(unit), SemanticIrValidator.toUnitText(replace(broken, original)));
                cases++;
            }
        }
        equal(true, cases >= 2);
    }
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("semantic-transport-mutation-").toAbsolutePath();
        try {
            Path entry = root.resolve("main.deal");
            Files.writeString(entry, """
                function add(x: number, y: number): number { return x + y; }
                export function callback(x: number, y: number): number { return add(x, y); }
                export function main(): void {}
                """);
            var invocation = CompilerProfileProvider.resolve(ReleaseConfiguration.CURRENT_RELEASE_STATE,
                ReleaseConfiguration.releaseCapabilityRegistry());
            var compiler = new CompilationOrchestrator(entry, root.resolve("out"), false, false, false, false,
                Backend.JS, null, List.of(root), Path.of("std").toAbsolutePath(), null, invocation);
            equal(true, compiler.compile());
            var built = compiler.checkedProject();
            var lowering = SemanticLowerer.lowerProject(invocation, built.input(), built.index(),
                compiler.requirementManifests().manifests(), compiler.hostDeclarationSurface(), Map.of(),
                deal.checker.BuiltinErrorDeclaration.synthesized(built.input().modules().getFirst().ast().span()),
                Set.of("callback"));
            equal(List.of(), lowering.diagnostics());
            var project = lowering.project();
            var facts = new SemanticIrValidator.ComparisonFacts(project.interfaceIndex().interfaceIndexDigest(),
                project.semanticProfile(), invocation.capabilityRegistryHash());
            equal(Optional.empty(), SemanticIrValidator.validate(project, facts));
            var unit = project.modules().get(project.entryModule());
            mutations(unit, facts);
            var callback = unit.ops().stream().filter(op -> op.kind() == SemanticOpKind.CALLBACK_INVOKE).findFirst().orElseThrow();
            var payload = (KindPayload.CallbackInvokePayload) callback.payload();
            var verdict = SemanticDifferentialHarness.runCallback(unit, unit.bodyTable(), payload.function(),
                List.of(new SemanticDifferentialHarness.CallbackArg.Int(2), new SemanticDifferentialHarness.CallbackArg.Int(3)),
                SemanticDifferentialHarness.Expectation.success("unmodified transport callback", List.of(), "num:0x1.4p2"),
                root.resolve("execution"));
            if (!verdict.pass()) throw new AssertionError(verdict.report());
            equal(3, verdict.runs().size());
        } finally { CompositionProductionTest.remove(root); }
        System.out.println("SemanticTransportMutationTest: " + checks + " checks passed");
    }
}
