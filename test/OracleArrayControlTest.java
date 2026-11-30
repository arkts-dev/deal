package deal.test;

import deal.codegen.Backend;
import deal.module.CompilationOrchestrator;
import deal.semantic.*;
import deal.semantic.ir.*;
import deal.test.conformance.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Replay self-checking array/control fixtures through the independent evaluator. */
public final class OracleArrayControlTest {
    private static int checks;
    private static void equal(Object expected, Object actual) {
        checks++;
        if (!Objects.equals(expected, actual)) throw new AssertionError("expected " + expected + ", got " + actual);
    }
    private static void execute(CorpusDiscovery.Fixture fixture, Map<String, CorpusDiscovery.Fixture> index,
                                Path corpus, Path work) throws Exception {
        for (var module : CorpusDiscovery.compilationSet(fixture, index, corpus)) {
            Path file = work.resolve(module.corpusPath());
            Files.createDirectories(file.getParent());
            Files.writeString(file, module.source());
        }
        Path entry = work.resolve(fixture.corpusPath());
        var invocation = CompilerProfileProvider.resolve(ReleaseConfiguration.CURRENT_RELEASE_STATE,
            ReleaseConfiguration.releaseCapabilityRegistry());
        var compiler = new CompilationOrchestrator(entry, work.resolve("out"), false, false, false, false,
            Backend.JS, null, List.of(work), Path.of("std").toAbsolutePath(), null, invocation);
        equal(true, compiler.compile());
        var project = compiler.producedProject();
        equal(Optional.empty(), SemanticIrValidator.validate(project,
            new SemanticIrValidator.ComparisonFacts(project.interfaceIndex().interfaceIndexDigest(),
                project.semanticProfile(), invocation.capabilityRegistryHash())));
        var tables = new LinkedHashMap<ModuleId, StructuredBodyTable>();
        var factories = new LinkedHashMap<ModuleId, ClassFactoryRegistry>();
        project.modules().forEach((id, unit) -> { tables.put(id, unit.bodyTable()); factories.put(id, unit.classFactories()); });
        var run = SemanticOracle.executeProjectInits(project, tables, factories, new SemanticOracle.HostResponder() {});
        var sidecar = SidecarExpectations.StructuredExpectationSidecar.parse(Files.readString(fixture.sidecarPath(corpus)));
        var expected = (SidecarExpectations.RuntimeExpectation.Executed) sidecar.expectationFor("js");
        equal("runtime-ok", expected.mode());
        equal(true, run.terminal() instanceof SemanticRuntimeModel.Terminal.Success);
        StringBuilder stdout = new StringBuilder(), stderr = new StringBuilder();
        for (var effect : run.effects()) {
            equal(SemanticRuntimeModel.EffectEvent.Kind.CONSOLE_WRITE, effect.kind());
            (effect.channel() == SharedStdlibSemantics.Channel.STDOUT ? stdout : stderr).append(effect.text()).append('\n');
        }
        equal(new String(expected.stdout(), StandardCharsets.UTF_8), stdout.toString());
        equal(new String(expected.stderr(), StandardCharsets.UTF_8), stderr.toString());
        System.out.println("PASS Oracle " + fixture.corpusPath());
    }
    public static void main(String[] args) throws Exception {
        Path corpus = Path.of("test/conformance");
        var discovery = CorpusDiscovery.discover(corpus);
        equal(List.of(), discovery.failures());
        var index = discovery.corpusByPath();
        // Each fixture contains its own independently specified values/identity/effect assertions.
        // The ordinary conformance gate also executes these same programs on production backends.
        List<String> names = List.of(
            "arrays/array-alias-mutation", "arrays/array-mutation-through-call", "arrays/concat",
            "arrays/find", "arrays/from-live", "arrays/function-array-values", "arrays/index-read",
            "arrays/index-write", "arrays/is-array", "arrays/join", "arrays/map", "arrays/nested-array-mutation",
            "arrays/nullable-function-array-values", "arrays/predicates", "arrays/push", "arrays/readonly",
            "arrays/reference-array-array-closure", "arrays/reference-array-array-container-ops",
            "arrays/reference-array-async-closure", "arrays/reference-array-class-default",
            "arrays/reference-array-class-field-descriptor", "arrays/reference-array-descriptor-boundary",
            "arrays/reference-array-dynamic-boundary-ok", "arrays/reference-array-dynamic-nullable-function-ok",
            "arrays/reference-array-fn-adapters", "arrays/reference-array-function-array-closure",
            "arrays/reference-array-identity-equality", "arrays/reference-array-nested-arrays",
            "arrays/search", "arrays/slice", "arrays/to-sorted",
            "control-flow/conditional-expression", "control-flow/nullish-coalescing",
            "control-flow/break-continue", "control-flow/break-in-try", "control-flow/continue-in-try",
            "control-flow/for-c-style", "control-flow/for-let-body-counter-store", "control-flow/for-let-function-counter",
            "control-flow/for-of-array", "control-flow/for-of-break-continue", "control-flow/for-of-closure",
            "control-flow/for-of-count", "control-flow/for-of-let-binding-mutation", "control-flow/for-of-nested-compositions",
            "control-flow/for-of-string", "control-flow/for-of-string-unicode", "control-flow/for-of-unicode-scalar",
            "control-flow/if-else", "control-flow/loops-inside-try", "control-flow/nested-break-in-try",
            "control-flow/nested-continue-in-try", "control-flow/nested-for-while-forof",
            "control-flow/nested-try-break-continue", "control-flow/return-inside-try", "control-flow/return-in-try",
            "control-flow/rtc-004-for-assignment-init", "control-flow/rtc-008-for-of-array-order", "control-flow/while");
        Path root = Files.createTempDirectory("oracle-array-control-");
        try {
            for (String name : names) {
                var fixture = Objects.requireNonNull(index.get("backend-runtime/" + name + ".deal"), name);
                execute(fixture, index, corpus, Files.createDirectories(root.resolve(name)));
            }
        } finally { CompositionProductionTest.remove(root); }
        System.out.println("OracleArrayControlTest: " + checks + " checks passed");
    }
}
