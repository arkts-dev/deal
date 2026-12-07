package deal.test;

import deal.amend.*;
import deal.amend.CompilerProtocol.*;
import java.util.*;

public final class RepairWorkspaceTest {
    private static final String MODULE = "app.deal";
    private static final String BASE = "export function main(): number { return 0; }\n";
    public static void main(String[] args) {
        dependencyGraphMechanics();
        var baseline = AmendWorkspace.inspect(BASE, MODULE);
        compactRepairResponse(baseline);
        missingTypeHasExactGrant(baseline);
        missingFunctionHasArity(baseline);
        unsupportedPreconditionDoesNotOfferPatch(baseline);
        dependenciesUseSyntaxAndScopes(baseline);
        dependentProviderCanBeReopened(baseline);
        rejectedTransactionsOfferCurrentReinspection(baseline);
        dependencyRejectionsRetainProducerFacts(baseline);
        slotRejectionsRetainObservedContracts(baseline);
        System.out.println("RepairWorkspaceTest: all tests passed");
    }
    private static void dependencyGraphMechanics() {
        var empty = RepairDependencyGraph.stronglyConnectedComponents(List.of());
        check(empty.groupByNode().length == 0 && empty.groupDependencies().isEmpty(), "empty dependency graph");
        // Exhaust every directed graph through three vertices, including self edges.
        for (int size = 1; size <= 3; size++) {
            for (int mask = 0; mask < (1 << (size * size)); mask++) {
                List<Set<Integer>> edges = new ArrayList<>();
                boolean[][] reachable = new boolean[size][size];
                for (int from = 0; from < size; from++) {
                    Set<Integer> targets = new LinkedHashSet<>();
                    for (int to = 0; to < size; to++) {
                        if ((mask & (1 << (from * size + to))) != 0) targets.add(to);
                        reachable[from][to] = from == to || targets.contains(to);
                    }
                    edges.add(targets);
                }
                for (int via = 0; via < size; via++) for (int from = 0; from < size; from++) for (int to = 0; to < size; to++)
                    reachable[from][to] |= reachable[from][via] && reachable[via][to];
                var result = RepairDependencyGraph.stronglyConnectedComponents(edges);
                var repeated = RepairDependencyGraph.stronglyConnectedComponents(edges);
                check(Arrays.equals(result.groupByNode(), repeated.groupByNode()) && result.groupDependencies().equals(repeated.groupDependencies()), "deterministic graph ordering");
                for (int from = 0; from < size; from++) for (int to = 0; to < size; to++) {
                    int left = result.groupByNode()[from], right = result.groupByNode()[to];
                    check((left == right) == (reachable[from][to] && reachable[to][from]), "SCC equals mutual reachability");
                    check(RepairDependencyGraph.groupDependsOn(left, right, result.groupDependencies()) == reachable[from][to], "condensation retains reachability");
                }
            }
        }
        check(!RepairDependencyGraph.groupDependsOn(0, 3, List.of(Set.of(1, 2), Set.of(2), Set.of(1), Set.of())), "cyclic reachability terminates without unrelated target");
    }

    private static void compactRepairResponse(Inspection baseline) {
        var inspection = AmendWorkspace.inspectChange(BASE, MODULE, AmendWorkspace.digest(BASE), List.of(baseline.moduleId()),
                List.of(AmendWorkspace.ADD_DECLARATION));
        var precondition = new ChangeSetPrecondition(AmendWorkspace.digest(BASE),
                Map.of(baseline.moduleId().value(), inspection.allowedOperations().getFirst().targetFingerprint()));
        var staged = AmendWorkspace.stageChange(BASE, MODULE, precondition, inspection,
                List.of(new AmendWorkspace.AddDeclaration(baseline.moduleId(), "function count():number{return \"x\";}")));
        var stale = AmendWorkspace.patchRepairWorkspace(BASE + " ", MODULE, staged.workspace(), List.of());
        for (var result : List.of(staged, stale)) {
            String json = CompilerProtocolJson.encode(result);
            var root = (deal.semantic.ir.CanonicalJson.Obj) CompilerProtocolJson.decode(json);
            var diagnostics = (deal.semantic.ir.CanonicalJson.Arr) CompilerProtocolJson.field(root, "diagnostics");
            var workspace = (deal.semantic.ir.CanonicalJson.Obj) CompilerProtocolJson.field(root, "workspace");
            var slots = (deal.semantic.ir.CanonicalJson.Arr) CompilerProtocolJson.field(workspace, "slots");
            var indexes = (deal.semantic.ir.CanonicalJson.Arr) CompilerProtocolJson.field(
                    (deal.semantic.ir.CanonicalJson.Obj) slots.items().getFirst(), "diagnostics");
            int index = ((deal.semantic.ir.CanonicalJson.Int) indexes.items().getFirst()).value();
            var diagnostic = (deal.semantic.ir.CanonicalJson.Obj) diagnostics.items().get(index);
            check(CompilerProtocolJson.stringField(diagnostic, "code").equals("E5003"), "slot indexes resolve even after stale-base rejection");
            check(CompilerProtocolJson.stringField(root, "source").equals(result.source()), "repair source remains committed text");
            check(json.contains("\"snapshot\":\"candidate\"") && !json.contains("\"change\":") && !json.contains("\"facts\":"),
                    "candidate geometry retained with no duplicated change/slot diagnostics");
            check(CompilerProtocolJson.intField(root, "version") == 3 && !json.contains("\"accepted\":"), "sole current repair envelope");
            check(indexes.items().size() == 1 && diagnostics.items().size() == (result == staged ? 1 : 2), "one occurrence per retained event");
        }
    }

    private static RepairWorkspaceSnapshot stage(String source, List<AmendWorkspace.Operation> operations) {
        var inspection = AmendWorkspace.inspectChange(source, MODULE, AmendWorkspace.digest(source),
                operations.stream().map(AmendWorkspace.Operation::targetId).distinct().toList(),
                List.of(AmendWorkspace.ADD_DECLARATION, AmendWorkspace.REPLACE_FUNCTION_BODY));
        var fingerprints = new LinkedHashMap<String, String>();
        inspection.allowedOperations().forEach(op -> fingerprints.put(op.targetId().value(), op.targetFingerprint()));
        var result = AmendWorkspace.stageChange(source, MODULE,
                new ChangeSetPrecondition(AmendWorkspace.digest(source), fingerprints), inspection, operations);
        check(!result.accepted(), "fixture must require repair");
        return result.workspace();
    }
    private static void missingTypeHasExactGrant(Inspection baseline) {
        var module = baseline.moduleId();
        var workspace = stage(BASE, List.of(
                new AmendWorkspace.AddDeclaration(module, "export class Holder { value: Leaf; }"),
                new AmendWorkspace.AddDeclaration(module, "export class Unrelated { value: number; }")));
        String snapshot = CompilerProtocolJson.encode(workspace);
        var offer = RepairWorkspaceProtocol.inspectRepair(workspace);
        check(offer.disposition() == RepairWorkspaceProtocol.Disposition.EXPANSION_REQUIRED, "missing type needs expansion: " + CompilerProtocolJson.encode(offer));
        var offerJson = (deal.semantic.ir.CanonicalJson.Obj) CompilerProtocolJson.decode(CompilerProtocolJson.encode(offer));
        check(CompilerProtocolJson.intField(offerJson, "version") == 3, "offer uses the sole diagnostic protocol version");
        check(CompilerProtocolJson.field(offerJson, "files") instanceof deal.semantic.ir.CanonicalJson.Arr,
                "offer has one shared snapshot table");
        var offeredDiagnostics = (deal.semantic.ir.CanonicalJson.Arr) CompilerProtocolJson.field(offerJson, "diagnostics");
        var offeredDiagnostic = (deal.semantic.ir.CanonicalJson.Obj) offeredDiagnostics.items().getFirst();
        check(CompilerProtocolJson.stringField(offeredDiagnostic, "code").equals("E3004")
                        && offeredDiagnostic.entries().stream().noneMatch(e -> e.key().equals("diagnostics")),
                "offer contains diagnostic entries rather than nested response envelopes");
        check(offer.obligations().getFirst().missing().name().equals("Leaf"), "AST-owned type name survives diagnostics");
        var grant = RepairWorkspaceProtocol.expandRepairScope(workspace, workspace.workspaceDigest(), List.of("add:D1"));
        var grantJson = (deal.semantic.ir.CanonicalJson.Obj) CompilerProtocolJson.decode(CompilerProtocolJson.encode(grant));
        check(CompilerProtocolJson.intField(grantJson, "version") == 3, "grant uses numeric v3 with no legacy tag");
        check(snapshot.equals(CompilerProtocolJson.encode(workspace)), "expansion cannot change candidate");
        check(grant.equals(RepairWorkspaceProtocol.expandRepairScope(workspace, workspace.workspaceDigest(), List.of("add:D1"))),
                "grant is deterministic");
        var forged = new RepairWorkspaceProtocol.Grant(grant.workspaceDigest(), List.of("R1", "R2"),
                grant.obligations(), grant.expansions(), grant.digest());
        check(!apply(workspace, forged, List.of(), "export class Leaf { value: number; }").accepted(),
                "tampered grant cannot widen write access");
        boolean stale = false;
        try { RepairWorkspaceProtocol.expandRepairScope(workspace, "stale", List.of("add:D1")); }
        catch (IllegalArgumentException expected) { stale = true; }
        check(stale, "stale expansion rejected");
        var wrong = apply(workspace, grant, List.of(), "export class Other { value: number; }");
        check(!wrong.accepted() && wrong.source().equals(BASE) && wrong.workspace().equals(workspace), "unrelated addition rolls back");
        var illegal = apply(workspace, grant, List.of(new SlotPatch("R2", Map.of("declaration",
                "export class Unrelated { changed: number; }"))), "export class Leaf { value: number; }");
        check(!illegal.accepted() && illegal.source().equals(BASE), "independent slot is not writable");
        var repaired = apply(workspace, grant, List.of(), "export class Leaf { value: number; }");
        check(repaired.accepted(), "exact missing declaration repairs candidate: " + repaired.diagnostics());
        check(repaired.workspace().slots().get(1).payloadFingerprint().equals(workspace.slots().get(1).payloadFingerprint()),
                "unrelated slot fingerprint preserved");
        boolean old = false;
        try { RepairWorkspaceProtocol.validateGrant(repaired.workspace(), grant); }
        catch (IllegalArgumentException expected) { old = true; }
        check(old, "grant expires on workspace revision");
    }
    private static void unsupportedPreconditionDoesNotOfferPatch(Inspection baseline) {
        var symbol = baseline.symbols().stream()
                .filter(s -> s.name().equals("main")).findFirst().orElseThrow();
        var workspace = stage(BASE, List.of(new AmendWorkspace.ReplaceFunctionBody(symbol.id(), "return 1;")));
        var offer = RepairWorkspaceProtocol.inspectRepair(workspace);
        check(offer.disposition() == RepairWorkspaceProtocol.Disposition.UNSUPPORTED,
                "invalid handle must not masquerade as a locally repairable body");
        check(offer.slots().isEmpty() && !offer.reason().isBlank(), "unsupported carries reason, not writable slots");
    }
    private static void dependenciesUseSyntaxAndScopes(Inspection baseline) {
        var module = baseline.moduleId();
        var workspace = stage(BASE, List.of(
                new AmendWorkspace.AddDeclaration(module, "export function helper(): number { return missing; }"),
                new AmendWorkspace.AddDeclaration(module, "export function label(): string { return \"helper\"; /* helper */ }"),
                new AmendWorkspace.AddDeclaration(module, "export function local(helper: number): number { return helper; }"),
                new AmendWorkspace.AddDeclaration(module, "export function consumer(): number { return helper(); }")));
        String provider = workspace.slots().getFirst().dependencyGroupId();
        for (int index : List.of(1, 2)) {
            var slot = workspace.slots().get(index);
            var group = workspace.groups().stream().filter(g -> g.groupId().equals(slot.dependencyGroupId())).findFirst().orElseThrow();
            check(!group.dependsOn().contains(provider), "literals, comments and shadowed parameters must not create dependencies");
        }
        var consumer = workspace.slots().get(3);
        check(workspace.groups().stream().filter(g -> g.groupId().equals(consumer.dependencyGroupId()))
                .anyMatch(g -> g.dependsOn().contains(provider)), "real callee creates dependency");
    }
    private static void dependentProviderCanBeReopened(Inspection baseline) {
        var module = baseline.moduleId();
        var workspace = stage(BASE, List.of(
                new AmendWorkspace.AddDeclaration(module, "export function helper(): number { return 1; }"),
                new AmendWorkspace.AddDeclaration(module, "export function label(): string { return helper(); }"),
                new AmendWorkspace.AddDeclaration(module, "export class Independent { value: number; }")));
        var initial = RepairWorkspaceProtocol.expandRepairScope(workspace, workspace.workspaceDigest(), List.of());
        var retry = AmendWorkspace.applyRepairTransaction(BASE, MODULE, workspace, initial,
                List.of(new SlotPatch("R2", Map.of("declaration", "export function label(): string { return helper() + 2; }"))), List.of());
        check(!retry.accepted(), "invalid group remains staged");
        workspace = retry.workspace();
        check(workspace.slots().getFirst().status() == RepairSlotStatus.SEALED, "valid dependency survives failed repair as sealed");
        var grant = RepairWorkspaceProtocol.expandRepairScope(workspace, workspace.workspaceDigest(), List.of("related"));
        check(grant.slots().contains("R1") && !grant.slots().contains("R3"), "reopening must include provider, exclude independent declaration");
        var fixed = AmendWorkspace.applyRepairTransaction(BASE, MODULE, workspace, grant, List.of(
                new SlotPatch("R1", Map.of("declaration", "export function helper(): string { return \"Ready\"; }")),
                new SlotPatch("R2", Map.of("declaration", "export function label(): string { return helper(); }"))), List.of());
        check(fixed.accepted(), "dependent signature and use repair together: " + fixed.diagnostics());
        check(fixed.workspace().slots().get(2).payloadFingerprint().equals(workspace.slots().get(2).payloadFingerprint()),
                "unrelated fingerprint survives scope expansion");
    }
    private static void missingFunctionHasArity(Inspection baseline) {
        var main = baseline.nodes().stream()
                .filter(s -> s.kind().equals("function-body")).findFirst().orElseThrow();
        var workspace = stage(BASE, List.of(new AmendWorkspace.ReplaceFunctionBody(main.id(), "return helper(2);")));
        var offer = RepairWorkspaceProtocol.inspectRepair(workspace);
        check(!offer.obligations().isEmpty(), "missing function evidence: " + CompilerProtocolJson.encode(workspace));
        check(offer.obligations().getFirst().missing().constraints().equals(List.of("arity=1")), "callee arity is structural evidence");
        var grant = RepairWorkspaceProtocol.expandRepairScope(workspace, workspace.workspaceDigest(), List.of("add:D1"));
        check(!apply(workspace, grant, List.of(), "export function helper(): number { return 1; }").accepted(), "wrong arity rejected");
        var result = apply(workspace, grant, List.of(), "export function helper(value: number): number { return value; }");
        check(result.accepted(), "new function repairs existing body: " + result.diagnostics());
    }
    private static void dependencyRejectionsRetainProducerFacts(Inspection baseline) {
        var body = baseline.nodes().stream().filter(n -> n.kind().equals("function-body")).findFirst().orElseThrow();
        var workspace = stage(BASE, List.of(new AmendWorkspace.ReplaceFunctionBody(body.id(), "return helper(2);")));
        var grant = RepairWorkspaceProtocol.expandRepairScope(workspace, workspace.workspaceDigest(), List.of("add:D1"));
        String declaration = "export function helper(value:number):number{return value;}";
        var dependency = new RepairWorkspaceProtocol.Dependency("D1", declaration);
        var forged = new RepairWorkspaceProtocol.Grant(grant.workspaceDigest(), List.of("invented"),
                grant.obligations(), grant.expansions(), grant.digest());
        var stale = new RepairWorkspaceProtocol.Grant("stale", grant.slots(),
                grant.obligations(), grant.expansions(), grant.digest());
        record Case(String reason, String expected, String actual, RepairWorkspaceResult result) {}
        var cases = List.of(
            new Case("repair.missing-grant", "compiler-issued repair grant", "absent",
                    AmendWorkspace.applyRepairTransaction(BASE, MODULE, workspace, null, List.of(), List.of(dependency))),
            new Case("repair.altered-grant", CompilerProtocolJson.encode(grant), CompilerProtocolJson.encode(forged),
                    AmendWorkspace.applyRepairTransaction(BASE, MODULE, workspace, forged, List.of(), List.of(dependency))),
            new Case("repair.stale-grant-workspace", workspace.workspaceDigest(), "stale",
                    AmendWorkspace.applyRepairTransaction(BASE, MODULE, workspace, stale, List.of(), List.of(dependency))),
            new Case("repair.ungranted-obligation", CompilerProtocolJson.encode(grant.obligations()), "invented",
                    AmendWorkspace.applyRepairTransaction(BASE, MODULE, workspace, grant, List.of(),
                            List.of(new RepairWorkspaceProtocol.Dependency("invented", declaration)))),
            new Case("repair.duplicate-obligation", "one addition per granted obligation", "D1",
                    AmendWorkspace.applyRepairTransaction(BASE, MODULE, workspace, grant, List.of(), List.of(dependency, dependency))),
            new Case("repair.dependency-identity", "deal:app.deal:function:helper", "deal:app.deal:function:other",
                    apply(workspace, grant, List.of(), "export function other(value:number):number{return value;}")),
            new Case("repair.dependency-arity", "1", "0",
                    apply(workspace, grant, List.of(), "export function helper():number{return 1;}")),
            new Case("repair.dependency-implementation", "function implementation", "external declaration",
                    apply(workspace, grant, List.of(), "export function helper(value:number):number;"))
        );
        for (var sample : cases) {
            var result = sample.result();
            var diagnostic = result.diagnostics().getFirst();
            check(!result.accepted() && result.source().equals(BASE) && result.workspace().equals(workspace),
                    sample.reason() + " leaves committed source and staged slots unchanged");
            check(diagnostic.code().equals("CP1030") && diagnostic.facts().reason().equals(sample.reason())
                            && diagnostic.expected().equals(sample.expected()) && diagnostic.actual().equals(sample.actual()),
                    sample.reason() + " retains typed producer reason/expected/actual without parsing shared message prose");
            check(diagnostic.repairScopes().isEmpty() && diagnostic.contextRequest() != null
                            && AmendWorkspace.queryContext(BASE, MODULE, diagnostic.contextRequest()).accepted(),
                    sample.reason() + " offers only current reinspection, not writable scope");
            check(CompilerProtocolJson.encode(diagnostic).contains(sample.reason()), "reason survives sole protocol transport");
        }
        var repaired = AmendWorkspace.applyRepairTransaction(BASE, MODULE, workspace, grant, List.of(), List.of(dependency));
        check(repaired.accepted() && AmendWorkspace.inspect(repaired.source(), MODULE).diagnostics().isEmpty(),
                "explicit intended declaration with current grant rechecks after rejected dependency requests");
    }

    private static void slotRejectionsRetainObservedContracts(Inspection baseline) {
        var module = baseline.moduleId();
        var workspace = stage(BASE, List.of(
                new AmendWorkspace.AddDeclaration(module, "export class Broken{value:Missing;}"),
                new AmendWorkspace.AddDeclaration(module, "export class Intact{value:number;}")));
        var patch = new SlotPatch("R1", Map.of("declaration", "export class Broken{value:number;}"));
        var body = baseline.nodes().stream().filter(n -> n.kind().equals("function-body")).findFirst().orElseThrow();
        var bodyWorkspace = stage(BASE, List.of(new AmendWorkspace.ReplaceFunctionBody(body.id(), "return missing;")));
        record Case(RepairWorkspaceSnapshot workspace, String code, String reason, String expected, String actual, List<SlotPatch> patches) {}
        for (var sample : List.of(
                new Case(workspace, "CP1023", "repair.duplicate-slot-patch", "one patch per slot", "R1", List.of(patch, patch)),
                new Case(workspace, "CP1024", "repair.ungranted-slot", "[\"R1\"]", "R2",
                        List.of(new SlotPatch("R2", Map.of("declaration", "export class Intact{other:string;}")))),
                new Case(workspace, "CP1025", "repair.payload-fields", "[\"declaration\"]", "[\"body\"]",
                        List.of(new SlotPatch("R1", Map.of("body", "return 1;")))),
                new Case(workspace, "CP1026", "repair.unknown-slot", "[\"R1\",\"R2\"]", "invented",
                        List.of(new SlotPatch("invented", Map.of("body", "return 1;")))),
                new Case(bodyWorkspace, "CP1027", "repair.drop-operation", AmendWorkspace.ADD_DECLARATION, AmendWorkspace.REPLACE_FUNCTION_BODY,
                        List.of(SlotPatch.drop("R1"))),
                new Case(workspace, "CP1028", "repair.drop-payload", "{}", "{\"declaration\":\"chosen\"}",
                        List.of(new SlotPatch("R1", Map.of("declaration", "chosen"), true))))) {
            var rejected = AmendWorkspace.patchRepairWorkspace(BASE, MODULE, sample.workspace(), sample.patches());
            var diagnostic = rejected.diagnostics().getFirst();
            check(!rejected.accepted() && rejected.source().equals(BASE) && rejected.workspace().equals(sample.workspace()),
                    sample.reason() + " preserves source and every staged slot");
            check(diagnostic.code().equals(sample.code()) && diagnostic.facts().reason().equals(sample.reason())
                            && diagnostic.expected().equals(sample.expected()) && diagnostic.actual().equals(sample.actual()),
                    sample.reason() + " retains the observed slot contract rather than empty expected/actual: " + CompilerProtocolJson.encode(diagnostic));
            check(diagnostic.repairScopes().isEmpty() && AmendWorkspace.queryContext(BASE, MODULE, diagnostic.contextRequest()).accepted(),
                    "rejected slot contract offers only current reinspection");
        }
        var fixed = AmendWorkspace.patchRepairWorkspace(BASE, MODULE, workspace, List.of(patch));
        check(fixed.accepted() && AmendWorkspace.inspect(fixed.source(), MODULE).diagnostics().isEmpty()
                        && fixed.workspace().slots().get(1).payloadFingerprint().equals(workspace.slots().get(1).payloadFingerprint()),
                "explicit intended field-contract repair rechecks and preserves independent slot");
    }

    private static void rejectedTransactionsOfferCurrentReinspection(Inspection baseline) {
        String modulePath = "actual-module.deal";
        var inspected = AmendWorkspace.inspect(BASE, modulePath);
        var body = inspected.nodes().stream().filter(n -> n.kind().equals("function-body")).findFirst().orElseThrow();
        var change = AmendWorkspace.inspectChange(BASE, modulePath, inspected.sourceDigest(),
            List.of(body.id()), List.of(AmendWorkspace.REPLACE_FUNCTION_BODY));
        var fingerprints = new LinkedHashMap<String, String>();
        change.allowedOperations().forEach(op -> fingerprints.put(op.targetId().value(), op.targetFingerprint()));
        var staged = AmendWorkspace.stageChange(BASE, modulePath,
            new ChangeSetPrecondition(inspected.sourceDigest(), fingerprints), change,
            List.of(new AmendWorkspace.ReplaceFunctionBody(body.id(), "return missing;")));
        var workspace = staged.workspace();
        String changed = BASE.replace("return 0", "return 1");
        var stale = AmendWorkspace.applyRepairTransaction(changed, modulePath, workspace, null, List.of(), List.of());
        var unknown = AmendWorkspace.applyRepairTransaction(BASE, modulePath, workspace, null,
            List.of(new SlotPatch("invented", Map.of("body", "return 2;"))), List.of());
        for (var result : List.of(stale, unknown)) {
            String current = result == stale ? changed : BASE;
            check(!result.accepted() && result.source().equals(current) && result.workspace().equals(workspace),
                "rejected request preserves current committed source and staged workspace");
            var diagnostic = result.diagnostics().getFirst();
            var request = diagnostic.contextRequest();
            check(diagnostic.ownerId().equals(inspected.moduleId()) && diagnostic.repairScopes().isEmpty(),
                "protocol rejection owns actual module, never arbitrary first slot or invented app.deal");
            check(request != null && request.kind() == ContextKind.MODULE
                    && request.revision().sourceDigest().equals(AmendWorkspace.digest(current))
                    && AmendWorkspace.queryContext(current, modulePath, request).accepted(),
                "typed reinspection request is issued against current source rather than stale workspace");
            check(diagnostic.facts().reason().equals(result == stale ? "repair.stale-base" : "repair.unknown-slot")
                    && diagnostic.facts().guidance().getFirst().contains("does not authorize an edit"),
                "producer rejection supplies reason and required reinspection without repair authorization");
        }
        check(stale.diagnostics().getFirst().expected().equals(AmendWorkspace.digest(changed))
                && stale.diagnostics().getFirst().actual().equals(workspace.baseRevision().sourceDigest()),
            "stale base records actual current and submitted revisions");
    }

    private static RepairWorkspaceResult apply(RepairWorkspaceSnapshot workspace, RepairWorkspaceProtocol.Grant grant,
            List<SlotPatch> patches, String declaration) {
        return AmendWorkspace.applyRepairTransaction(BASE, MODULE, workspace, grant, patches,
                List.of(new RepairWorkspaceProtocol.Dependency("D1", declaration)));
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
