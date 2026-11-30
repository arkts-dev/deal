package deal.test;

import deal.ast.*;
import deal.checker.*;
import deal.lexer.Lexer;
import deal.parser.Parser;
import deal.semantic.*;
import deal.semantic.ir.*;
import java.nio.file.Path;
import java.util.*;

/** Independently checked source exercises each retained lowering boundary. */
public final class LoweringEntryPointTest {
    private static final ModuleId MODULE = new ModuleId("main");
    private static final String REGISTRY = CapabilityRegistry.releaseRegistry().capabilityRegistryHash();
    private static final String INTERFACE = new ProjectInterfaceIndex(ProjectInterfaceIndex.FORMAT_VERSION,
        Map.of(MODULE, new ExternalModuleInterface(MODULE, ExternalModuleKind.IMPLEMENTATION,
            List.of(), List.of(), List.of(), InitializationMode.ONCE_AFTER_DEPENDENCIES))).interfaceIndexDigest();
    private static final SemanticProfile PROFILE = SemanticProfile.DEAL_V1_6_BINARY64;
    private static int checks;
    private static void require(boolean condition, Object message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
    private static CheckedModuleInput checked(String text) {
        var lex = new Lexer(text, "test.deal").tokenize();
        var parsed = new Parser(lex.tokens(), "test.deal").parse();
        require(lex.diagnostics().isEmpty() && parsed.diagnostics().isEmpty(), parsed.diagnostics());
        var names = new NameResolver("test.deal", null);
        var symbols = names.resolve(parsed.program());
        var result = TypeChecker.check("test.deal", symbols, names, parsed.program());
        require(names.diagnostics().isEmpty() && !result.hasErrors(), result.diagnostics());
        return new CheckedModuleInput(MODULE, "test.deal", Path.of("test.deal"), parsed.program(), result,
            List.of(), List.of(), CheckedModuleKind.IMPLEMENTATION);
    }
    private static SemanticLowerer.LoweringResult lower(int stage, CheckedModuleInput input) {
        var ids = SemanticIdAllocator.over(List.of(MODULE));
        return switch (stage) {
            case 0 -> SemanticLowerer.lowerModule(input, PROFILE, Map.of(), INTERFACE, REGISTRY, ids);
            case 1 -> SemanticLowerer.lowerModuleBindingCore(input, PROFILE, Map.of(), INTERFACE, REGISTRY, ids).lowering();
            case 2 -> SemanticLowerer.lowerModuleClosureCore(input, PROFILE, Map.of(), INTERFACE, REGISTRY, ids).lowering();
            case 3 -> SemanticLowerer.lowerModuleGroupCore(input, PROFILE, Map.of(), INTERFACE, REGISTRY, ids).lowering();
            case 4 -> SemanticLowerer.lowerModuleImmutabilityCore(input, PROFILE, Map.of(), INTERFACE, REGISTRY, ids).lowering();
            case 5 -> SemanticLowerer.lowerModuleCreationRuleCore(input, PROFILE, Map.of(), INTERFACE, REGISTRY, ids).lowering();
            case 6 -> SemanticLowerer.lowerModuleShapeMapCore(input, PROFILE, Map.of(), INTERFACE, REGISTRY, ids).lowering();
            case 7 -> SemanticLowerer.lowerModuleValidationCore(input, PROFILE, Map.of(), INTERFACE, REGISTRY, ids).lowering();
            case 8 -> SemanticLowerer.lowerModuleFullProgram(input, PROFILE, Map.of(), INTERFACE, REGISTRY, ids);
            case 9 -> SemanticLowerer.lowerModuleFullProgramE7(input, PROFILE, Map.of(), INTERFACE, REGISTRY, ids, Map.of(), Set.of()).lowering();
            case 10 -> SemanticLowerer.lowerModuleClassCore(input, PROFILE, Map.of(), INTERFACE, REGISTRY,
                new ExternalModuleInterface(MODULE, ExternalModuleKind.IMPLEMENTATION, List.of(), List.of(), List.of(), InitializationMode.ONCE_AFTER_DEPENDENCIES), ids).lowering();
            default -> throw new AssertionError(stage);
        };
    }
    private static void failure(SemanticLowerer.LoweringResult result, String rule,
                                String detail, deal.diagnostics.DiagnosticRange range) {
        require(result.unit() == null && result.table() == null, "no partial publication");
        require(result.diagnostics().size() == 1, result.diagnostics());
        var diagnostic = result.diagnostics().getFirst();
        require(diagnostic.code().equals("E6005"), diagnostic);
        require(diagnostic.message().contains("validatorRule " + rule + ","), diagnostic);
        require(diagnostic.message().contains(detail), diagnostic);
        require(diagnostic.range().equals(range), diagnostic.range() + " != " + range);
    }
    private static CheckedModuleInput slice(CheckedModuleInput input) {
        var function = (FunctionDeclaration) input.ast().statements().getFirst();
        return new CheckedModuleInput(MODULE, input.sourceId(), input.sourcePath(),
            new ProgramNode(input.ast().span(), function.body().statements()), input.checks(),
            List.of(), List.of(), input.kind());
    }
    private static CheckedModuleInput retype(CheckedModuleInput input, ExpressionNode target,
                                            deal.types.Type type) {
        var old = input.checks();
        var types = new IdentityHashMap<ExpressionNode, deal.types.Type>(old.typeMap());
        if (type == null) types.remove(target); else types.put(target, type);
        var facts = new CheckResult(types, old.symbolTable(), old.scopeMap(), List.of(),
            old.classScopes(), old.constructedClassDecls(), old.exactClassDeclarations(),
            old.narrowedReads(), old.instanceofTargets(), old.assignmentReads(),
            old.declaredReadTypes(), old.resolvedBindings());
        return new CheckedModuleInput(MODULE, input.sourceId(), input.sourcePath(), input.ast(),
            facts, input.imports(), input.exports(), input.kind());
    }
    private static void descriptorFailures() {
        for (boolean array : new boolean[]{true, false}) {
            var input = slice(checked("function probe(): void { let result = "
                + (array ? "[1]" : "1 < 2") + "; }"));
            var declaration = (VariableDeclaration) input.ast().statements().getFirst();
            var expression = declaration.initializer();
            ExpressionNode target = array ? expression : ((BinaryExpr)expression).left();
            var broken = retype(input, target, array
                ? new deal.types.Type.Array(deal.types.Type.Error.INSTANCE)
                : deal.types.Type.Boolean.INSTANCE);
            for (int stage = 1; stage <= 10; stage++) {
                var positive = lower(stage, input);
                require(!positive.hasErrors(), positive.diagnostics());
                require(SemanticIrValidator.validate(positive.unit(),
                    new SemanticIrValidator.ComparisonFacts(INTERFACE, PROFILE, REGISTRY)).isEmpty(),
                    "independent valid descriptor control");
                var result = lower(stage, broken);
                // Comparison and descriptor producers own the original expression span.
                failure(result, array ? "DESCRIPTOR_UNREPRESENTABLE" : "COMPARISON_SELECTOR",
                    array ? "Type.Error reached a descriptor-production position" : "comparison", expression.span().range());
            }
        }
    }
    private record Subject(String source, String unsupported, Class<? extends StatementNode> offender) {}
    private static void stageContracts() {
        var subjects = List.of(
            new Subject("function empty(): void {}", null, null),
            new Subject("function value(x: number): number { return x + 1; }", "return statement", ReturnStatement.class),
            new Subject("function flow(x: number): number { if (x > 0) { return x; } else { return -x; } }", "if statement", IfStatement.class),
            new Subject("function loops(): number { let x = 0; while (x < 3) { x++; break; } return x; }", "while statement", WhileStatement.class),
            new Subject("function each(): number { for (let x of [1, 2]) {} return 0; }", "array for-of", ForOfStatement.class));
        for (var subject : subjects) {
            var input = checked(subject.source());
            var function = (FunctionDeclaration)input.ast().statements().getFirst();
            for (int stage = 0; stage <= 10; stage++) {
                var result = lower(stage, input);
                if (stage == 0) {
                    failure(result, "CONSTRUCT_UNLOWERED", "function declaration", function.span().range());
                } else if (subject.unsupported() != null && stage != 8 && stage != 9) {
                    var offender = function.body().statements().stream()
                        .filter(subject.offender()::isInstance).findFirst().orElseThrow();
                    failure(result, "CONSTRUCT_UNLOWERED", subject.unsupported(), offender.span().range());
                } else {
                    require(!result.hasErrors() && result.unit() != null, result.diagnostics());
                    require(result.unit().bodyTable() == result.table(), "one body table authority");
                    var admission = SemanticIrValidator.validate(result.unit(),
                        new SemanticIrValidator.ComparisonFacts(INTERFACE, PROFILE, REGISTRY));
                    if (stage == 1) {
                        require(admission.isPresent() && admission.get().message().contains(
                            "validatorRule CONTROL_BLOCK_TREE,"), "legacy binding slice has no executable body registration: " + admission);
                        continue;
                    }
                    require(admission.isEmpty(), "stage " + stage + ": " + admission);
                    var run = SemanticOracle.execute(result.unit(), result.table());
                    require(run.terminal() instanceof SemanticRuntimeModel.Terminal.Success,
                        run.terminal());
                    require(run.effects().isEmpty(), "declaration does not execute its body");
                }
            }
        }
    }
    private static void admissionFailureIsAtomic() {
        var input = slice(checked("function probe(): void {}"));
        for (int stage = 0; stage <= 10; stage++) {
            var result = lower(stage, input);
            require(!result.hasErrors(), result.diagnostics());
            var run = SemanticOracle.execute(result.unit(), result.table());
            require(run.terminal() instanceof SemanticRuntimeModel.Terminal.Success, run.terminal());
            // Coverage is a producer-supplied correlation fact, not a free-form annotation.
            // The recorded class construct must have its layout even on a layout-only path.
            var coverage = Map.of(ConstructKind.CLASS_DECLARATION, ConstructKind.CLASS_DECLARATION.mappedOpKinds());
            var ids = SemanticIdAllocator.over(List.of(MODULE));
            SemanticLowerer.LoweringResult rejected = switch (stage) {
                case 0 -> SemanticLowerer.lowerModule(input, PROFILE, coverage, INTERFACE, REGISTRY, ids);
                case 1 -> SemanticLowerer.lowerModuleBindingCore(input, PROFILE, coverage, INTERFACE, REGISTRY, ids).lowering();
                case 2 -> SemanticLowerer.lowerModuleClosureCore(input, PROFILE, coverage, INTERFACE, REGISTRY, ids).lowering();
                case 3 -> SemanticLowerer.lowerModuleGroupCore(input, PROFILE, coverage, INTERFACE, REGISTRY, ids).lowering();
                case 4 -> SemanticLowerer.lowerModuleImmutabilityCore(input, PROFILE, coverage, INTERFACE, REGISTRY, ids).lowering();
                case 5 -> SemanticLowerer.lowerModuleCreationRuleCore(input, PROFILE, coverage, INTERFACE, REGISTRY, ids).lowering();
                case 6 -> SemanticLowerer.lowerModuleShapeMapCore(input, PROFILE, coverage, INTERFACE, REGISTRY, ids).lowering();
                case 7 -> SemanticLowerer.lowerModuleValidationCore(input, PROFILE, coverage, INTERFACE, REGISTRY, ids).lowering();
                case 8 -> SemanticLowerer.lowerModuleFullProgram(input, PROFILE, coverage, INTERFACE, REGISTRY, ids);
                case 9 -> SemanticLowerer.lowerModuleFullProgramE7(input, PROFILE, coverage, INTERFACE, REGISTRY, ids, Map.of(), Set.of()).lowering();
                case 10 -> SemanticLowerer.lowerModuleClassCore(input, PROFILE, coverage, INTERFACE, REGISTRY,
                    new ExternalModuleInterface(MODULE, ExternalModuleKind.IMPLEMENTATION, List.of(), List.of(), List.of(), InitializationMode.ONCE_AFTER_DEPENDENCIES), ids).lowering();
                default -> throw new AssertionError(stage);
            };
            failure(rejected, "R-COVERAGE", "construct CLASS_DECLARATION recorded in constructCoverage with no produced op of any mapped kind and no class layout record",
                deal.diagnostics.DiagnosticRange.synthetic(""));
        }
    }
    public static void main(String[] args) {
        stageContracts();
        descriptorFailures();
        admissionFailureIsAtomic();
        System.out.println("LoweringEntryPointTest: " + checks + " checks passed");
    }
}
