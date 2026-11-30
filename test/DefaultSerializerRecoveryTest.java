package deal.test;

import deal.ast.*;
import deal.diagnostics.CompilerDiagnostic;
import deal.diagnostics.DiagnosticRange;
import deal.module.*;
import deal.semantic.ir.CanonicalJson;
import deal.types.Type;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;

/** Recovery grammar failures retain the first defect and never publish partial nodes. */
public final class DefaultSerializerRecoveryTest {
    private static int checks;
    private static final Span SPAN = new Span("probe.deal", 1, 1, 1, 2, 0, 1);
    private static final DiagnosticRange RANGE = SPAN.range();
    private static void equal(Object expected, Object actual) {
        checks++;
        if (!Objects.equals(expected, actual)) throw new AssertionError("expected " + expected + ", got " + actual);
    }
    private static DefaultIrNode node(DefaultIrNode.NodeKind kind, List<DefaultIrNode> children,
                                      StatementNode statement, ExpressionNode expression, Type type,
                                      DefaultIrNode.Target target) {
        return new DefaultIrNode(kind, null, type, List.of(), children,
            new LiteralValue.NumberLiteral(1), target, "local", statement, expression, RANGE);
    }
    private static Object serializer(Map<String, DefaultSerializerModuleInput> inputs,
                                     Map<String, List<PlannedDefaultClass>> plans) throws Exception {
        var constructor = Class.forName("deal.module.DefaultSemanticSerializer$Serializer").getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        return constructor.newInstance(inputs, plans, List.of(), Map.of());
    }
    private static Object call(Object receiver, String name, Object... args) throws Exception {
        Method method = Arrays.stream(receiver.getClass().getDeclaredMethods())
            .filter(m -> m.getName().equals(name) && m.getParameterCount() == args.length).findFirst().orElseThrow();
        method.setAccessible(true);
        try { return method.invoke(receiver, args); }
        catch (InvocationTargetException failure) { throw new AssertionError(name, failure.getCause()); }
    }
    @SuppressWarnings("unchecked")
    private static List<CompilerDiagnostic> diagnostics(Object serializer) throws Exception {
        var field = serializer.getClass().getDeclaredField("diagnostics");
        field.setAccessible(true);
        return (List<CompilerDiagnostic>) field.get(serializer);
    }
    private static void rejected(Object serializer, Object value, String reason) throws Exception {
        equal(null, value);
        var diagnostics = diagnostics(serializer);
        equal(1, diagnostics.size());
        var diagnostic = diagnostics.getFirst();
        equal("E6005", diagnostic.code());
        equal("canonical serialization failed: " + reason, diagnostic.message());
        equal(RANGE, diagnostic.range());
        // A subsequent valid node must neither publish nor overwrite the first failure.
        equal(null, call(serializer, "serializeNode", literal(), input, Set.of(), Set.of(), false,
            new deal.checker.SymbolTable()));
        equal(diagnostics, diagnostics(serializer));
        equal(1, diagnostics(serializer).size());
    }
    private static DefaultSerializerModuleInput input;
    private static DefaultIrNode literal() {
        return node(DefaultIrNode.NodeKind.LITERAL, List.of(), null,
            new LiteralExpr(SPAN, new LiteralValue.NumberLiteral(1)), Type.Number.INSTANCE, null);
    }
    private static void expressionGrammar(Map<String, DefaultSerializerModuleInput> inputs,
                                           Map<String, List<PlannedDefaultClass>> plans) throws Exception {
        var statement = new Block(SPAN, List.of());
        var expressionKinds = EnumSet.of(DefaultIrNode.NodeKind.LITERAL,
            DefaultIrNode.NodeKind.ARRAY_LITERAL, DefaultIrNode.NodeKind.ASSIGNMENT,
            DefaultIrNode.NodeKind.AWAIT, DefaultIrNode.NodeKind.BINARY, DefaultIrNode.NodeKind.CONDITIONAL,
            DefaultIrNode.NodeKind.CALL, DefaultIrNode.NodeKind.HAS, DefaultIrNode.NodeKind.IDENTIFIER,
            DefaultIrNode.NodeKind.INDEX, DefaultIrNode.NodeKind.MEMBER_ACCESS,
            DefaultIrNode.NodeKind.OBJECT_LITERAL, DefaultIrNode.NodeKind.OPTIONAL_CHAIN,
            DefaultIrNode.NodeKind.OPTIONAL_GUARD, DefaultIrNode.NodeKind.TEMPLATE_LITERAL,
            DefaultIrNode.NodeKind.UNARY, DefaultIrNode.NodeKind.FUNCTION_EXPRESSION);
        for (var kind : DefaultIrNode.NodeKind.values()) {
            var s = serializer(inputs, plans);
            var ir = node(kind, List.of(literal()), statement, literal().expression(), Type.Number.INSTANCE, null);
            var value = call(s, "serializeNode", ir, input, Set.of(), Set.of(), true, new deal.checker.SymbolTable());
            if (!expressionKinds.contains(kind)) {
                rejected(s, value, "unsupported IR node kind " + kind + " in the canonical expression grammar");
            } else if (kind == DefaultIrNode.NodeKind.FUNCTION_EXPRESSION) {
                rejected(s, value, "FUNCTION_EXPRESSION IR node carries no function expression AST (broken IR)");
            } else {
                var canonical = (CanonicalNode) value;
                equal(kind.name(), canonical.kind());
                equal("number", canonical.resultDescriptor());
                equal(RANGE, canonical.sourceRange());
                equal(List.of(), canonical.contextualDescriptors());
                equal(null, canonical.target());
                equal(kind == DefaultIrNode.NodeKind.LITERAL ? CanonicalJson.number(1) : null, canonical.literalValue());
                equal(kind == DefaultIrNode.NodeKind.LITERAL ? 0 : 1, canonical.children().size());
                equal(List.of(), diagnostics(s));
            }
        }
        for (var targetKind : DefaultIrNode.TargetKind.values()) {
            var s = serializer(inputs, plans);
            var ir = node(DefaultIrNode.NodeKind.IDENTIFIER, List.of(), null, null, null,
                new DefaultIrNode.Target(targetKind, "binding", null));
            var value = call(s, "serializeTarget", ir, input, Set.of(), Set.of());
            if (targetKind == DefaultIrNode.TargetKind.SAME_MODULE_RESOURCE
                    || targetKind == DefaultIrNode.TargetKind.IMPORTED_RESOURCE) {
                rejected(s, value, (targetKind == DefaultIrNode.TargetKind.SAME_MODULE_RESOURCE ? "same-module" : "imported")
                    + " resource target carries no resource identity");
            } else {
                equal(new CanonicalNode.Target(targetKind.name(), "binding", null, null), value);
                equal(List.of(), diagnostics(s));
            }
        }
    }
    private static void statementGrammar(Map<String, DefaultSerializerModuleInput> inputs,
                                          Map<String, List<PlannedDefaultClass>> plans) throws Exception {
        var block = new Block(SPAN, List.of());
        for (var kind : DefaultIrNode.NodeKind.values()) {
            var s = serializer(inputs, plans);
            var ir = node(kind, List.of(), null, null, null, null);
            rejected(s, call(s, "serializeStatement", ir, input, Set.of(), Set.of(), new deal.checker.SymbolTable()),
                "statement IR node " + kind + " carries no statement AST (broken IR)");
        }
        var arities = Map.of(DefaultIrNode.NodeKind.EXPRESSION_STATEMENT, 1,
            DefaultIrNode.NodeKind.THROW, 1, DefaultIrNode.NodeKind.IF, 2,
            DefaultIrNode.NodeKind.WHILE, 2, DefaultIrNode.NodeKind.FOR_OF, 2,
            DefaultIrNode.NodeKind.TRY, 2, DefaultIrNode.NodeKind.DELETE, 1);
        for (var entry : arities.entrySet()) {
            for (int count : new int[]{0, 4}) {
                var s = serializer(inputs, plans);
                var ir = node(entry.getKey(), Collections.nCopies(count, literal()), block, null, null, null);
                rejected(s, call(s, "serializeStatement", ir, input, Set.of(), Set.of(), new deal.checker.SymbolTable()),
                    entry.getKey() + " IR node carries " + count + " children");
            }
        }
        var astFailures = Map.of(
            DefaultIrNode.NodeKind.VARIABLE_DECLARATION, "VARIABLE_DECLARATION IR node carries no variable declaration AST (broken IR)",
            DefaultIrNode.NodeKind.FUNCTION_DECLARATION, "FUNCTION_DECLARATION IR node carries no function declaration AST (broken IR)",
            DefaultIrNode.NodeKind.CLASS_DECLARATION, "CLASS_DECLARATION IR node carries no class declaration AST (broken IR)",
            DefaultIrNode.NodeKind.FOR, "FOR IR node has no for statement");
        for (var entry : astFailures.entrySet()) {
            var s = serializer(inputs, plans);
            rejected(s, call(s, "serializeStatement", node(entry.getKey(), List.of(), block, null, null, null),
                input, Set.of(), Set.of(), new deal.checker.SymbolTable()), entry.getValue());
        }
        // Every statement role receives a malformed child after a valid sibling.
        var bad = node(DefaultIrNode.NodeKind.LITERAL, List.of(), null, null, Type.Number.INSTANCE, null);
        bad = new DefaultIrNode(bad.kind(), null, bad.resultType(), List.of(), List.of(), null, null, null, null, null, RANGE);
        var validBlock = node(DefaultIrNode.NodeKind.BLOCK, List.of(), block, null, null, null);
        record Case(DefaultIrNode.NodeKind kind, StatementNode ast, List<DefaultIrNode> children) {}
        var cases = List.of(
            new Case(DefaultIrNode.NodeKind.BLOCK, block, List.of(node(DefaultIrNode.NodeKind.RETURN, List.of(bad), new ReturnStatement(SPAN, Optional.of(literal().expression())), null, null, null))),
            new Case(DefaultIrNode.NodeKind.EXPRESSION_STATEMENT, block, List.of(bad)),
            new Case(DefaultIrNode.NodeKind.RETURN, block, List.of(bad)),
            new Case(DefaultIrNode.NodeKind.THROW, block, List.of(bad)),
            new Case(DefaultIrNode.NodeKind.IF, block, List.of(bad, validBlock)),
            new Case(DefaultIrNode.NodeKind.WHILE, block, List.of(bad, validBlock)),
            new Case(DefaultIrNode.NodeKind.FOR_OF, new ForOfStatement(SPAN, "item", null, literal().expression(), block, false), List.of(bad, validBlock)),
            new Case(DefaultIrNode.NodeKind.DELETE, block, List.of(bad)));
        for (var test : cases) {
            var s = serializer(inputs, plans);
            rejected(s, call(s, "serializeStatement", node(test.kind(), test.children(), test.ast(), null, null, null),
                input, Set.of(), Set.of(), new deal.checker.SymbolTable()), "LITERAL IR node carries no literal value");
        }
        for (var kind : List.of(DefaultIrNode.NodeKind.BREAK, DefaultIrNode.NodeKind.CONTINUE,
                DefaultIrNode.NodeKind.BLOCK, DefaultIrNode.NodeKind.RETURN)) {
            var s = serializer(inputs, plans);
            var value = (CanonicalStatement) call(s, "serializeStatement", node(kind, List.of(), block, null, null, null),
                input, Set.of(), Set.of(), new deal.checker.SymbolTable());
            equal(kind.name(), value.kind()); equal(List.of(), value.children());
            equal(null, value.condition()); equal(null, value.value());
            equal(null, value.sourceRange()); equal(List.of(), diagnostics(s));
        }
    }
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("default-serializer-recovery-").toAbsolutePath();
        try {
            Path entry = root.resolve("probe.deal");
            Files.writeString(entry, "export class Box { n: number; } export function main(): void {}");
            var invocation = deal.semantic.CompilerProfileProvider.resolve(deal.semantic.ReleaseConfiguration.CURRENT_RELEASE_STATE,
                deal.semantic.ReleaseConfiguration.releaseCapabilityRegistry());
            var compiler = new CompilationOrchestrator(entry, root.resolve("out"), false, false, false, false,
                deal.codegen.Backend.JS, null, List.of(root), Path.of("std").toAbsolutePath(), null, invocation);
            equal(true, compiler.compile());
            var inputs = compiler.defaultSerializerModuleInputs();
            input = inputs.values().iterator().next();
            expressionGrammar(inputs, compiler.plannedDefaultClasses());
            statementGrammar(inputs, compiler.plannedDefaultClasses());
        } finally { CompositionProductionTest.remove(root); }
        System.out.println("DefaultSerializerRecoveryTest: " + checks + " checks passed");
    }
}
