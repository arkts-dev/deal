package deal.test;

import deal.codegen.Backend;
import deal.module.CompilationOrchestrator;
import deal.semantic.*;
import deal.semantic.ir.*;
import java.nio.file.*;
import java.util.*;

/** Ordered address-chain children retain their own diagnostic origins. */
public final class AddressChainContractTest {
    private static int checks;
    private static void equal(Object expected, Object actual) {
        checks++;
        if (!Objects.equals(expected, actual)) throw new AssertionError("expected " + expected + ", got " + actual);
    }
    private static SemanticOp change(SemanticOp op, KindPayload payload, SourceOrigin origin) {
        var draft = new OperationContractSnapshot(OperationContractSnapshot.VERSION, op.kind(), op.resultType(),
            op.operandTypes(), op.contract().selector(), payload, op.failurePolicy(), op.contract().referencedSemanticIds(), "");
        var contract = new OperationContractSnapshot(draft.version(), draft.opKind(), draft.resultType(),
            draft.operandTypes(), draft.selector(), draft.payload(), draft.failurePolicy(), draft.referencedSemanticIds(),
            ContractSnapshotCanonicalizer.digest(draft));
        return new SemanticOp(op.opId(), op.kind(), origin, op.result(), op.resultType(), op.operands(),
            op.operandTypes(), payload, op.failurePolicy(), contract);
    }
    private static LoweredModuleUnit replace(LoweredModuleUnit unit, SemanticOp changed) {
        return new LoweredModuleUnit(unit.formatVersion(), unit.semanticProfile(), unit.moduleId(), unit.interfaceHash(),
            unit.loweringContextHash(), unit.requiredCapabilities(), unit.constructCoverage(), unit.classLayouts(),
            unit.functions(), unit.moduleInit(), unit.exportPlan(), unit.functionBindings(),
            unit.ops().stream().map(op -> op.opId().equals(changed.opId()) ? changed : op).toList(),
            unit.bodyTable(), unit.classFactories(), unit.classBindingFacts());
    }
    private static List<OpId> children(SemanticOp chain) {
        return chain.payload() instanceof KindPayload.AssignPayload p ? p.childOps()
            : ((KindPayload.DeletePayload)chain.payload()).childOps();
    }
    private static SemanticOp children(SemanticOp chain, List<OpId> ids) {
        KindPayload payload = chain.payload() instanceof KindPayload.AssignPayload p
            ? new KindPayload.AssignPayload(p.targetKind(), ids)
            : new KindPayload.DeletePayload(((KindPayload.DeletePayload)chain.payload()).targetKind(), ids);
        return change(chain, payload, chain.origin());
    }
    private static void failure(LoweredModuleUnit unit, SemanticOp subject, String detail) {
        var result = AddressChainProtocol.validate(unit);
        equal(true, result.isPresent());
        var diagnostic = result.orElseThrow();
        equal("E6005", diagnostic.code());
        equal(true, diagnostic.message().contains("validatorRule ADDRESS_CHAIN_SHAPE,"));
        if (!diagnostic.message().endsWith(detail + ")")) throw new AssertionError(diagnostic.message() + " expected suffix " + detail);
        checks++;
        equal(subject.origin().span().range(), diagnostic.range());
    }
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("address-chain-contract-").toAbsolutePath();
        try {
            Path entry = root.resolve("main.deal");
            Files.writeString(entry, """
                class Box { n: number; }
                export function main(): void {
                  let x = 0; x = 1;
                  let table: Record<string, unknown> = {a: 1}; table.a = 2; table["b"] = 3;
                  let array = [1, 2]; array[0] = 3;
                  let box: Box = {n: 1}; box.n = 2;
                  delete table.a; delete table["b"];
                  console.log(`${x}:${Object.keys(table).length}:${array[0]}:${box.n}`);
                }
                """);
            var invocation = CompilerProfileProvider.resolve(ReleaseConfiguration.CURRENT_RELEASE_STATE,
                ReleaseConfiguration.releaseCapabilityRegistry());
            var compiler = new CompilationOrchestrator(entry, root.resolve("out"), false, false, false, false,
                Backend.JS, null, List.of(root), Path.of("std").toAbsolutePath(), null, invocation);
            equal(true, compiler.compile());
            var project = compiler.producedProject();
            var unit = project.modules().get(project.entryModule());
            equal(Optional.empty(), AddressChainProtocol.validate(unit));
            var tables = Map.of(unit.moduleId(), unit.bodyTable());
            var run = SemanticOracle.executeProjectInits(project, tables, Map.of(unit.moduleId(), unit.classFactories()),
                new SemanticOracle.HostResponder() {});
            equal(true, run.terminal() instanceof SemanticRuntimeModel.Terminal.Success);
            equal(List.of(new SemanticRuntimeModel.EffectEvent(SemanticRuntimeModel.EffectEvent.Kind.CONSOLE_WRITE,
                SharedStdlibSemantics.Channel.STDOUT, "1:0:3:2")), run.effects());
            int chains = 0;
            for (var chain : unit.ops()) {
                if (chain.kind() != SemanticOpKind.ASSIGN && chain.kind() != SemanticOpKind.DELETE) continue;
                chains++;
                var ids = children(chain);
                // The chain is valid first. Removing exactly one origin edge must identify that child,
                // not the enclosing assignment and not a later descriptor/payload obligation.
                for (int i = 0; i < ids.size(); i++) {
                    OpId id = ids.get(i);
                    var child = unit.ops().stream().filter(op -> op.opId().equals(id)).findFirst().orElseThrow();
                    var origin = child.origin();
                    var broken = change(child, child.payload(), new SourceOrigin(origin.sourceId(), origin.span(),
                        origin.kind(), origin.anchorId(), null));
                    failure(replace(unit, broken), child, "the child at position " + i + " (" + id
                        + ") must record the chain op as its parentOpId, got null");
                    var missing = new ArrayList<>(ids);
                    var absent = new OpId(unit.moduleId(), 999999L);
                    missing.set(i, absent);
                    failure(replace(unit, children(chain, missing)), chain, "the child at position " + i + " ("
                        + absent + ") does not resolve to an op of this unit");
                }
                equal(Optional.empty(), AddressChainProtocol.validate(unit));
            }
            equal(7, chains);
        } finally { CompositionProductionTest.remove(root); }
        System.out.println("AddressChainContractTest: " + checks + " checks passed");
    }
}
