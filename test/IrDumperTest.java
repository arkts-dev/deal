package deal.test;

import deal.ast.*;
import deal.checker.*;
import deal.ir.IrDumper;
import deal.lexer.*;
import deal.parser.*;
import deal.types.Type;
import deal.types.Types;

import java.util.*;

public class IrDumperTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("=== Running IrDumper Tests ===\n");

        testEmptyModule();
        testModuleWithImports();
        testFunctionDeclaration();
        testVariableDeclaration();
        testReturnStatement();
        testIfStatement();
        testWhileStatement();
        testForStatement();
        testTryCatch();
        testThrow();
        testClassDeclaration();
        testExpressionKinds();
        testBoundaryAnnotations();
        testSpecTypeDescriptors();
        testRestParamSpecTypeDescriptor();
        testDeclFileMode();
        testDeterministicOrdering();
        testNullSpanThrows();
        testNullSpanInNodeThrows();
        testMissingTypeMapEntryThrows();
        testCallExpr();
        testTableReadBoundary();
        testNominalAndPresenceObservers();
        testStdlibBoundary();
        testExternalBoundary();
        testAwaitExpressionIr();
        testCompositeAndSyntaxOnlyObservers();

        System.out.println("\nPassed: " + passed + ", Failed: " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private record CompileResult(ProgramNode program, CheckResult checkResult, SymbolTable symbolTable) {}

    private static CompileResult compile(String source) {
        return compile(source, "test.deal");
    }

    private static CompileResult compile(String source, String filename) {
        LexResult lex = new Lexer(source, filename).tokenize();
        if (lex.diagnostics().stream().anyMatch(d -> "error".equals(d.severity()))) {
            throw new RuntimeException("Lex error: " + lex.diagnostics());
        }
        Parser parser = new Parser(lex.tokens(), filename);
        ParseResult parseResult = parser.parse();
        if (parseResult.hasErrors()) {
            throw new RuntimeException("Parse error: " + parseResult.diagnostics());
        }
        ProgramNode program = parseResult.program();

        ModuleResolverStub resolver = new ModuleResolverStub();
        NameResolver nr = new NameResolver("test", resolver);
        SymbolTable symTable = nr.resolve(program);
        CheckResult result = TypeChecker.check("test", symTable, nr, program);

        return new CompileResult(program, result, symTable);
    }

    private static void assertContains(String ir, String expected, String label) {
        if (ir.contains(expected)) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL [" + label + "]: IR should contain '" + expected + "'");
            System.out.println("  Actual IR:\n" + ir);
        }
    }

    private static void assertNotContains(String ir, String unexpected, String label) {
        if (!ir.contains(unexpected)) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL [" + label + "]: IR should NOT contain '" + unexpected + "'");
            System.out.println("  Actual IR:\n" + ir);
        }
    }

    // =========================================================================
    // Tests
    // =========================================================================

    static void testEmptyModule() {
        System.out.print("  testEmptyModule... ");
        CompileResult cr = compile("");
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);
        assertContains(ir, "module @test.deal:1:1-1:1", "module header");
        assertNotContains(ir, "function", "no functions");
        assertNotContains(ir, "let", "no lets");
        System.out.println("OK");
    }

    static void testModuleWithImports() {
        System.out.print("  testModuleWithImports... ");
        Span span = new Span("test.deal", 1, 1, 1, 1);
        ImportDeclaration imp = new ImportDeclaration(
            new Span("test.deal", 1, 1, 1, 30), "M", "./other");
        VariableDeclaration var = new VariableDeclaration(
            new Span("test.deal", 2, 1, 2, 14), "x",
            java.util.Optional.of(new NamedType(new Span("test.deal", 2, 8, 2, 10), "number")),
            new LiteralExpr(new Span("test.deal", 2, 14, 2, 14),
                new LiteralValue.NumberLiteral(42)));

        ProgramNode prog = new ProgramNode(span, java.util.List.of(imp, var));

        Map<ExpressionNode, Type> typeMap = new HashMap<>();
        typeMap.put(var.initializer(), Type.Number.INSTANCE);
        SymbolTable st = new SymbolTable();
        st.define("x", new Symbol.VariableSymbol("x", Type.Number.INSTANCE, false));
        CheckResult result = new CheckResult(typeMap, st, List.of());

        String ir = IrDumper.dump(prog, result, "test", INDEX);
        assertContains(ir, "import * as M from \"./other\"", "import line");
        assertContains(ir, "[boundary: import]", "import boundary");
        assertContains(ir, "let x: number", "let with type");
        assertContains(ir, "literal 42.0 : number", "literal with type");
        System.out.println("OK");
    }

    static void testFunctionDeclaration() {
        System.out.print("  testFunctionDeclaration... ");
        String source = "function add(a: number, b: number): number { return a + b; }";
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "function add: number", "function header");
        assertContains(ir, "param a: number", "param a");
        assertContains(ir, "param b: number", "param b");
        assertContains(ir, "[boundary: param-entry]", "param-entry boundary");
        assertContains(ir, "body", "function body");
        assertContains(ir, "return", "return statement");
        assertContains(ir, "[boundary: return]", "return boundary");
        assertContains(ir, "binary + : number", "binary expression");
        assertContains(ir, "ident a : number", "ident a");
        assertContains(ir, "ident b : number", "ident b");
        System.out.println("OK");
    }

    static void testVariableDeclaration() {
        System.out.print("  testVariableDeclaration... ");
        String source = "let x: number = 42;\nlet y = 3.14;";
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "let x: number", "typed let");
        assertContains(ir, "[boundary: var-annotation]", "var-annotation boundary");
        assertContains(ir, "literal 42.0 : number", "number literal");
        assertContains(ir, "let y: number", "inferred let");
        assertContains(ir, "literal 3.14 : number", "number literal");
        System.out.println("OK");
    }

    static void testReturnStatement() {
        System.out.print("  testReturnStatement... ");
        String source = "function f(): void { return; }";
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "return", "return statement");
        assertNotContains(ir, "[boundary: return]", "no value boundary for bare void return");
        assertContains(ir, "@test.deal:", "spans present");
        System.out.println("OK");
    }

    static void testIfStatement() {
        System.out.print("  testIfStatement... ");
        String source = "function f(): void { if (true) { let x: number = 1; } }";
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "if @test.deal:", "if statement");
        assertContains(ir, "literal true : boolean", "condition");
        assertContains(ir, "block", "then block");
        System.out.println("OK");
    }

    static void testWhileStatement() {
        System.out.print("  testWhileStatement... ");
        String source = "function f(): void { while (true) { break; } }";
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "while", "while statement");
        assertContains(ir, "break", "break statement");
        System.out.println("OK");
    }

    static void testForStatement() {
        System.out.print("  testForStatement... ");
        String source = "function f(): void { { let v14Loop0: number = 0; while (v14Loop0 < 10) { let i: number = v14Loop0; { { v14Loop0 = i; v14Loop0 = v14Loop0 + 1; continue; } } v14Loop0 = i; v14Loop0 = v14Loop0 + 1; } } }";
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "while", "migrated loop statement");
        assertContains(ir, "continue", "continue statement");
        System.out.println("OK");
    }

    static void testTryCatch() {
        System.out.print("  testTryCatch... ");
        String source = "function f(): void { try { let x: number = 1; } catch (e) { let y: number = 2; } }";
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "try", "try statement");
        assertContains(ir, "catch e", "catch clause");
        System.out.println("OK");
    }

    static void testThrow() {
        System.out.print("  testThrow... ");
        Span span = new Span("test.deal", 1, 1, 1, 30);
        IdentifierExpr errorIdent = new IdentifierExpr(
            new Span("test.deal", 2, 9, 2, 13), "Error");
        LiteralExpr oopsLit = new LiteralExpr(
            new Span("test.deal", 2, 15, 2, 22),
            new LiteralValue.StringLiteral("oops"));
        CallExpr errorCall = new CallExpr(
            new Span("test.deal", 2, 9, 2, 23), errorIdent, List.of(oopsLit));
        ThrowStatement throwStmt = new ThrowStatement(
            new Span("test.deal", 2, 3, 2, 23), errorCall);
        FunctionDeclaration fd = new FunctionDeclaration(
            new Span("test.deal", 1, 1, 3, 2), "f",
            List.of(),
            new NamedType(new Span("test.deal", 1, 19, 1, 22), "null"),
            new Block(new Span("test.deal", 1, 24, 3, 2), List.of(throwStmt)),
            false, false);
        ProgramNode prog = new ProgramNode(span, List.of(fd));

        Map<ExpressionNode, Type> typeMap = new HashMap<>();
        Type errorType = IdentityTestFixtures.classType("Error", "test");
        typeMap.put(errorCall, errorType);
        typeMap.put(errorIdent, errorType);
        typeMap.put(oopsLit, Type.String.INSTANCE);
        SymbolTable st = new SymbolTable();
        st.define("Error", new Symbol.ClassSymbol("Error", List.of(), "test",
            IdentityTestFixtures.identityOf("test", "Error")));
        st.define("f", new Symbol.FunctionSymbol("f",
            Types.func(List.of(), Type.Null.INSTANCE)));
        CheckResult result = new CheckResult(typeMap, st, List.of());

        // The v1.2 identity carriage: the dump passes the compilation's
        // identity index (class text via index.descriptorTextFor).
        String ir = IrDumper.dump(prog, result, "test",
            deal.module.ModuleIdentityResolver.buildIndex(Map.of(
                "", deal.identity.CanonicalModuleIdentity.BuiltinModule.INSTANCE)));
        assertContains(ir, "throw", "throw statement");
        assertContains(ir, "call : @test/Error", "throw expr has Error type");
        System.out.println("OK");
    }

    static void testClassDeclaration() {
        System.out.print("  testClassDeclaration... ");
        String source = "class Point { x: number; y?: number; }";
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "class Point", "class header");
        assertContains(ir, "field x: number", "field x");
        assertContains(ir, "field y?: number", "optional field y");
        assertNotContains(ir, "class-default", "structural declaration has no initializer boundary");
        System.out.println("OK");
    }

    static void testExpressionKinds() {
        System.out.print("  testExpressionKinds... ");
        String source = """
            function f(): void {
                let a: number = 1;
                let b: number = -a;
                let c: boolean = !true;
                let d: number = a + b;
                let e: boolean = a === b;
                let f: boolean = a < b && b > 0;
                let g: number[] = [1, 2, 3];
                let h: Record<string, unknown> = { key: "val" };
                let i: number = g[0];
                a = 5;
            }
            """;
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "unary -", "unary neg");
        assertContains(ir, "unary !", "unary not");
        assertContains(ir, "binary +", "binary add");
        assertContains(ir, "binary ===", "binary eq");
        assertContains(ir, "binary &&", "binary and");
        assertContains(ir, "array : [number]", "array literal");
        assertContains(ir, "object : record", "object literal");
        assertContains(ir, "index []", "index expr");
        assertContains(ir, "assign =", "assignment");
        System.out.println("OK");
    }

    static void testBoundaryAnnotations() {
        System.out.print("  testBoundaryAnnotations... ");
        String source = """
            function process(a: number): number {
                let x: number = a;
                x = 5;
                return x;
            }
            """;
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "[boundary: param-entry]", "param-entry boundary");
        assertContains(ir, "[boundary: var-annotation]", "var-annotation boundary");
        assertContains(ir, "[boundary: assignment]", "assignment boundary");
        assertContains(ir, "[boundary: return]", "return boundary");
        System.out.println("OK");
    }

    static void testSpecTypeDescriptors() {
        System.out.print("  testSpecTypeDescriptors... ");
        String source = """
            class User { name: string; }
            function f(a: number[], b: number|null): null {
                let u: User = { name: "test" };
                return null;
            }
            """;
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "[number]", "array descriptor uses brackets");
        assertNotContains(ir, "number[]", "no legacy array format");
        assertContains(ir, "@test/User", "class descriptor uses @");
        System.out.println("OK");
    }

    static void testDeclFileMode() {
        System.out.print("  testDeclFileMode... ");
        Span span = new Span("test.d.deal", 1, 1, 1, 1);
        Parameter p1 = new Parameter(new Span("test.d.deal", 1, 1, 1, 1),
            "x", new NamedType(new Span("test.d.deal", 1, 1, 1, 1), "string"));
        FunctionDeclaration fd = new FunctionDeclaration(
            new Span("test.d.deal", 1, 1, 1, 30),
            "log", List.of(p1),
            new NamedType(new Span("test.d.deal", 1, 1, 1, 1), "null"),
            null, false, true);
        ExportDeclaration exp = new ExportDeclaration(
            new Span("test.d.deal", 1, 1, 1, 30), fd);
        ProgramNode prog = new ProgramNode(span, List.of(exp));

        String ir = IrDumper.dump(prog, (SymbolTable) null, "std/console", INDEX);
        assertContains(ir, "module", "decl file has module header");
        assertContains(ir, "export", "decl file has export");
        assertContains(ir, "function log: null", "decl file function");
        assertContains(ir, "param x: string", "decl file param");
        assertNotContains(ir, "body", "no body in decl file");
        System.out.println("OK");
    }

    static void testDeterministicOrdering() {
        System.out.print("  testDeterministicOrdering... ");
        String source = """
            function b(): null { return; }
            function a(): null { return; }
            function c(): null { return; }
            """;
        CompileResult cr = compile(source);
        String ir1 = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);
        String ir2 = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        if (ir1.equals(ir2)) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL [deterministic output]: values differ");
        }
        System.out.println("OK");
    }

    static void testNullSpanThrows() {
        System.out.print("  testNullSpanThrows... ");
        ProgramNode prog = new ProgramNode(new Span("test.deal", 1, 1, 1, 1), List.of());
        try {
            IrDumper.dump(prog, (CheckResult) null, "test", INDEX);
            failed++;
            System.out.println("FAIL: should have thrown for null CheckResult");
        } catch (IllegalArgumentException e) {
            passed++;
        }
        System.out.println("OK");
    }

    /**
     * Tests that passing an AST node with a null span results in
     * IllegalStateException with a message identifying the node class.
     */
    static void testNullSpanInNodeThrows() {
        System.out.print("  testNullSpanInNodeThrows... ");

        LiteralExpr lit = new LiteralExpr(
            new Span("test.deal", 1, 1, 1, 1),
            new LiteralValue.NumberLiteral(42));
        VariableDeclaration var = new VariableDeclaration(
            null,  // null span — should trigger IllegalStateException
            "x",
            Optional.empty(),
            lit);

        ProgramNode prog = new ProgramNode(
            new Span("test.deal", 1, 1, 1, 1),
            List.of(var));

        Map<ExpressionNode, Type> typeMap = new HashMap<>();
        typeMap.put(lit, Type.Number.INSTANCE);
        SymbolTable st = new SymbolTable();
        st.define("x", new Symbol.VariableSymbol("x", Type.Number.INSTANCE, false));
        CheckResult result = new CheckResult(typeMap, st, List.of());

        try {
            IrDumper.dump(prog, result, "test", INDEX);
            failed++;
            System.out.println("FAIL: should have thrown IllegalStateException for null span");
        } catch (IllegalStateException e) {
            String msg = e.getMessage();
            if (msg.contains("null span") || msg.contains("VariableDeclaration")) {
                passed++;
                System.out.println("OK (caught: " + msg + ")");
            } else {
                failed++;
                System.out.println("FAIL: message should identify null span or node class, got: " + msg);
            }
        }
    }

    /**
     * Tests that a missing typeMap entry in full-module mode throws
     * IllegalStateException with the node class name and span.
     */
    static void testMissingTypeMapEntryThrows() {
        System.out.print("  testMissingTypeMapEntryThrows... ");

        IdentifierExpr idExpr = new IdentifierExpr(
            new Span("test.deal", 1, 10, 1, 11), "x");
        VariableDeclaration var = new VariableDeclaration(
            new Span("test.deal", 1, 1, 1, 11), "y",
            Optional.empty(), idExpr);

        ProgramNode prog = new ProgramNode(
            new Span("test.deal", 1, 1, 1, 11),
            List.of(var));

        // typeMap is empty — idExpr is missing
        Map<ExpressionNode, Type> typeMap = new HashMap<>();
        SymbolTable st = new SymbolTable();
        st.define("y", new Symbol.VariableSymbol("y", Type.Number.INSTANCE, false));
        CheckResult result = new CheckResult(typeMap, st, List.of());

        try {
            IrDumper.dump(prog, result, "test", INDEX);
            failed++;
            System.out.println("FAIL: should have thrown IllegalStateException for missing typeMap entry");
        } catch (IllegalStateException e) {
            String msg = e.getMessage();
            if (msg.contains("Missing typeMap entry") || msg.contains("IdentifierExpr")) {
                passed++;
                System.out.println("OK (caught: " + msg + ")");
            } else {
                failed++;
                System.out.println("FAIL: message should identify missing typeMap entry, got: " + msg);
            }
        }
    }

    static void testCallExpr() {
        System.out.print("  testCallExpr... ");
        String source = """
            class Calc { }
            function compute(x: number, y: number): number { return x; }
            function main(): null {
                let r: number = compute(1, 2);
                return null;
            }
            """;
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "call : number", "call expr");
        assertContains(ir, "ident compute : (number,number)->number", "callee ident");
        System.out.println("OK");
    }

    // =========================================================================
    // New boundary tests (reviewer feedback fixes)
    // =========================================================================

    static void testTableReadBoundary() {
        System.out.print("  testTableReadBoundary... ");
        // Record reads remain unknown until an explicit checked assertion.
        String source = """
            function readTable(t: Record<string, unknown>): string {
                return t.name as string;
            }
            """;
        CompileResult cr = compile(source);
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);

        assertContains(ir, "member .name : unknown", "record member read remains unknown");
        assertContains(ir, "assert as string", "explicit assertion owns the concrete boundary");
        System.out.println("OK");
    }

    static void testNominalAndPresenceObservers() {
        CompileResult cr = compile("""
            class Item { value?: number; }
            function observe(value: unknown, record: Record<string, unknown>, key: string): boolean {
                if (value instanceof Item) { return Object.hasOwn(value, "value"); }
                return Object.hasOwn(record, key);
            }
            """);
        if (cr.checkResult.hasErrors()) {
            throw new AssertionError(cr.checkResult.diagnostics());
        }
        String ir = IrDumper.dump(cr.program, cr.checkResult, "test", INDEX);
        assertContains(ir, "instanceof @test/Item : boolean", "exact checked nominal target");
        assertContains(ir, "Object.hasOwn .value : boolean", "literal declared-field presence");
        assertContains(ir, "Object.hasOwn [] : boolean", "dynamic Record key presence");
        assertContains(ir, "ident key : string", "dynamic presence key is observed");
        CheckResult missing = new CheckResult(cr.checkResult.typeMap(), cr.symbolTable, List.of());
        try {
            IrDumper.dump(cr.program, missing, "test", INDEX);
            failed++;
            System.out.println("FAIL: missing nominal fact did not reject");
        } catch (IllegalStateException expected) {
            assertContains(expected.getMessage(), "Missing instanceof class fact", "no spelling fallback");
        }
    }

    static void testStdlibBoundary() {
        System.out.print("  testStdlibBoundary... ");
        // Simulate a call to a stdlib function via an import alias
        Span span = new Span("test.deal", 1, 1, 1, 30);
        ImportDeclaration imp = new ImportDeclaration(
            new Span("test.deal", 1, 1, 1, 30), "S", "std/string");

        IdentifierExpr calleeId = new IdentifierExpr(
            new Span("test.deal", 2, 11, 2, 12), "S");
        MemberAccessExpr callee = new MemberAccessExpr(
            new Span("test.deal", 2, 11, 2, 19), calleeId, "length");
        LiteralExpr arg = new LiteralExpr(
            new Span("test.deal", 2, 20, 2, 27),
            new LiteralValue.StringLiteral("hello"));
        CallExpr call = new CallExpr(
            new Span("test.deal", 2, 11, 2, 28), callee, List.of(arg));
        VariableDeclaration var = new VariableDeclaration(
            new Span("test.deal", 2, 1, 2, 28), "x",
            java.util.Optional.of(new NamedType(new Span("test.deal", 2, 5, 2, 10), "number")),
            call);

        ProgramNode prog = new ProgramNode(span, List.of(imp, var));

        Map<ExpressionNode, Type> typeMap = new HashMap<>();
        typeMap.put(calleeId, Type.Table.INSTANCE);
        typeMap.put(callee, Type.Number.INSTANCE);
        typeMap.put(arg, Type.String.INSTANCE);
        typeMap.put(call, Type.Number.INSTANCE);
        typeMap.put(var.initializer(), Type.Number.INSTANCE);

        SymbolTable st = new SymbolTable();
        st.define("S", new Symbol.ModuleSymbol("S", Map.of("length",
            Types.func(List.of(Type.String.INSTANCE), Type.Number.INSTANCE)), imp.span()));
        st.define("x", new Symbol.VariableSymbol("x", Type.Number.INSTANCE, false));
        CheckResult result = new CheckResult(typeMap, st, List.of());

        String ir = IrDumper.dump(prog, result, "test", INDEX);
        assertContains(ir, "[boundary: stdlib-boundary]", "stdlib-boundary on call");
        System.out.println("OK");
    }

    static void testExternalBoundary() {
        System.out.print("  testExternalBoundary... ");
        // Simulate a call to an external (host) function via a bare import
        Span span = new Span("test.deal", 1, 1, 1, 30);
        ImportDeclaration imp = new ImportDeclaration(
            new Span("test.deal", 1, 1, 1, 30), "Ext", "external-lib");

        IdentifierExpr calleeId = new IdentifierExpr(
            new Span("test.deal", 2, 11, 2, 14), "Ext");
        MemberAccessExpr callee = new MemberAccessExpr(
            new Span("test.deal", 2, 11, 2, 18), calleeId, "foo");
        CallExpr call = new CallExpr(
            new Span("test.deal", 2, 11, 2, 20), callee, List.of());
        VariableDeclaration var = new VariableDeclaration(
            new Span("test.deal", 2, 1, 2, 20), "y",
            java.util.Optional.of(new NamedType(new Span("test.deal", 2, 5, 2, 10), "number")),
            call);

        ProgramNode prog = new ProgramNode(span, List.of(imp, var));

        Map<ExpressionNode, Type> typeMap = new HashMap<>();
        typeMap.put(calleeId, Type.Table.INSTANCE);
        typeMap.put(callee, Type.Number.INSTANCE);
        typeMap.put(call, Type.Number.INSTANCE);
        typeMap.put(var.initializer(), Type.Number.INSTANCE);

        SymbolTable st = new SymbolTable();
        st.define("Ext", new Symbol.ModuleSymbol("Ext", Map.of("foo",
            Types.func(List.of(), Type.Number.INSTANCE)), imp.span()));
        st.define("y", new Symbol.VariableSymbol("y", Type.Number.INSTANCE, false));
        CheckResult result = new CheckResult(typeMap, st, List.of());

        String ir = IrDumper.dump(prog, result, "test", INDEX);
        assertContains(ir, "[boundary: external-boundary]", "external-boundary on call");
        assertContains(ir, "[boundary: host-in]", "host-in on import");
        System.out.println("OK");
    }

    // =========================================================================
    // AwaitExpression IR dump test
    // =========================================================================

    /**
     * Tests that the IrDumper properly handles AwaitExpression nodes
     * instead of silently emitting null (the default Visitor return).
     */
    static void testAwaitExpressionIr() {
        System.out.print("  testAwaitExpressionIr... ");

        // Build a synthetic async function with an await expression:
        // async function g(): int { return 42; }
        // async function f(): int { return await g(); }
        Span span = new Span("test.deal", 1, 1, 5, 1);

        // async function g(): int { return 42; }
        LiteralExpr lit42 = new LiteralExpr(
            new Span("test.deal", 2, 18, 2, 20),
            new LiteralValue.NumberLiteral(42));
        ReturnStatement gReturn = new ReturnStatement(
            new Span("test.deal", 2, 9, 2, 21),
            Optional.of(lit42));
        FunctionDeclaration gDecl = new FunctionDeclaration(
            new Span("test.deal", 2, 1, 3, 2), "g",
            List.of(),
            new NamedType(new Span("test.deal", 2, 17, 2, 17), "number"),
            new Block(new Span("test.deal", 2, 22, 3, 2), List.of(gReturn)),
            true, false);  // isAsync = true

        // await g() — the await expression wrapping the call
        IdentifierExpr gId = new IdentifierExpr(
            new Span("test.deal", 4, 17, 4, 20), "g");
        CallExpr gCall = new CallExpr(
            new Span("test.deal", 4, 17, 4, 21), gId, List.of());
        AwaitExpression awaitExpr = new AwaitExpression(
            new Span("test.deal", 4, 11, 4, 21), gCall);
        ReturnStatement fReturn = new ReturnStatement(
            new Span("test.deal", 4, 5, 4, 21),
            Optional.of(awaitExpr));
        FunctionDeclaration fDecl = new FunctionDeclaration(
            new Span("test.deal", 4, 1, 5, 1), "f",
            List.of(),
            new NamedType(new Span("test.deal", 4, 16, 4, 16), "number"),
            new Block(new Span("test.deal", 4, 22, 5, 1), List.of(fReturn)),
            true, false);  // isAsync = true

        ProgramNode prog = new ProgramNode(span, List.of(gDecl, fDecl));

        // Build type map
        Map<ExpressionNode, Type> typeMap = new HashMap<>();
        typeMap.put(lit42, Type.Number.INSTANCE);

        // g has type async()->int
        Type.Func gType = Types.func(List.of(), Type.Number.INSTANCE, true);
        typeMap.put(gId, gType);
        // gCall result type is int (return type of g)
        typeMap.put(gCall, Type.Number.INSTANCE);
        // awaitExpr result type is int (return type of async function)
        typeMap.put(awaitExpr, Type.Number.INSTANCE);
        // fReturn
        typeMap.put(fReturn.expr().get(), Type.Number.INSTANCE);

        // gReturn
        typeMap.put(gReturn.expr().get(), Type.Number.INSTANCE);

        SymbolTable st = new SymbolTable();
        st.define("g", new Symbol.FunctionSymbol("g", gType));
        st.define("f", new Symbol.FunctionSymbol("f",
            Types.func(List.of(), Type.Number.INSTANCE, true)));
        CheckResult result = new CheckResult(typeMap, st, List.of());

        String ir = IrDumper.dump(prog, result, "test", INDEX);

        assertContains(ir, "async function g: number", "async function g header");
        assertContains(ir, "async function f: number", "async function f header");
        assertContains(ir, "await : number", "await expression with type");
        assertContains(ir, "call : number", "call inside await");
        assertContains(ir, "ident g : async()->number", "async function type on ident");

        System.out.println("OK");
    }

    /**
     * Tests that DEAL v1.2 function descriptors carry no rest arm: a fixed
     * array parameter renders as {@code [int]} inside the parameter list
     * and no {@code ...} arm is emitted.
     */
    static void testRestParamSpecTypeDescriptor() {
        System.out.print("  testFixedArrayParamSpecTypeDescriptor... ");
        // Build a function with a fixed array parameter: function g(a: int, b: int[]): null
        Span span = new Span("test.deal", 1, 1, 1, 30);
        Span gSpan = new Span("test.deal", 1, 1, 1, 30);
        FunctionDeclaration fd = new FunctionDeclaration(
            gSpan, "g",
            List.of(
                new Parameter(new Span("test.deal", 1, 15, 1, 20),
                    "a", new NamedType(new Span("test.deal", 1, 18, 1, 20), "number")),
                new Parameter(new Span("test.deal", 1, 22, 1, 31),
                    "b", new ArrayType(new Span("test.deal", 1, 26, 1, 31),
                        new NamedType(new Span("test.deal", 1, 26, 1, 28), "number")))),
            new NamedType(new Span("test.deal", 1, 35, 1, 38), "null"),
            new Block(new Span("test.deal", 1, 39, 1, 41), List.of()), false, false);

        // Create an identifier reference to g
        IdentifierExpr gId = new IdentifierExpr(
            new Span("test.deal", 2, 1, 2, 2), "g");
        VariableDeclaration var = new VariableDeclaration(
            new Span("test.deal", 2, 1, 2, 2), "h",
            Optional.empty(), gId);

        ProgramNode prog = new ProgramNode(span, List.of(fd, var));

        // Fixed params only: (int, [int]) -> null
        Type.Func funcType = Types.func(
            List.of(Type.Number.INSTANCE, new Type.Array(Type.Number.INSTANCE)),
            Type.Null.INSTANCE);

        Map<ExpressionNode, Type> typeMap = new HashMap<>();
        typeMap.put(gId, funcType);
        typeMap.put(var.initializer(), funcType);

        SymbolTable st = new SymbolTable();
        st.define("g", new Symbol.FunctionSymbol("g", funcType));
        st.define("h", new Symbol.VariableSymbol("h", funcType, false));
        CheckResult result = new CheckResult(typeMap, st, List.of());

        String ir = IrDumper.dump(prog, result, "test", INDEX);

        // The function identifier type is (int,[int])->null — no rest arm.
        assertContains(ir, "(number,[number])->null", "fixed params use (number,[number])->null");
        assertNotContains(ir, "...", "no rest arm in v1.2 descriptors");

        System.out.println("OK");
    }
    static void testCompositeAndSyntaxOnlyObservers() throws Exception {
        var cr=compile("""
            class Box { n?: number; }
            function inspect(box: Box | null, flag: boolean): number {
              let f: (x: number) => number = (x: number): number => x + 1;
              let ns=[1]; for(let i=0;i<ns.length;i++){ ns[i]=f(i); }
              let n=box?.n; if(flag){return n ?? 0;}else if(!flag){return flag ? 1 : 2;}else{return 3;}
            }
            function clear(box: Box): void { delete box.n; }
            """);
        if(cr.checkResult.hasErrors())throw new AssertionError(cr.checkResult.diagnostics());
        String checked=IrDumper.dump(cr.program,cr.checkResult,"test",INDEX);
        for(String expected:List.of("func-expr : (number)->number", "for @test.deal", "optional-chain", "optional-guard", "delete @test.deal", "array-write"))
            assertContains(checked,expected,"composite checked observer");
        String unchecked=IrDumper.dump(cr.program,cr.symbolTable,"test",INDEX);
        for(String expected:List.of("func-expr : [no-expr-in-decl]", "literal 1.0 : number", "for @test.deal"))assertContains(unchecked,expected,"syntax-only observer");
        var span=new Span("test.deal",1,1,1,2,0,1);
        var constructor=IrDumper.class.getDeclaredConstructor(Map.class,SymbolTable.class,String.class,boolean.class,deal.identity.CanonicalClassIdentityIndex.class);
        constructor.setAccessible(true);
        var dumper=constructor.newInstance(Map.of(),new SymbolTable(),"test",true,INDEX);
        assertContains(dumper.visit(new ArrayType(span,new NamedType(span,"number"))),"named-type number","array type visitor");
        assertContains(dumper.visit(new NullableType(span,new NamedType(span,"number"))),"nullable-type","nullable type visitor");
        var functionType=new FunctionType(span,List.of(new FunctionTypeParam(span,"x",new ArrayType(span,new NamedType(span,"number")))),new NamedType(span,"void"),false);
        assertContains(dumper.visit(functionType),"function-type","function type visitor");
        assertContains(dumper.visit(new FunctionType(span,List.of(),new QualifiedType(span,"lib","Box"),true)),"qualified-type lib.Box","qualified type visitor");
    }
    // Stub module resolver
    // =========================================================================

    /** The standalone identity index for the dump pins: projection is
     * identity-driven, so one empty-classification index serves every
     * harness identity (v1.2 identity carriage). */
    private static final deal.identity.CanonicalClassIdentityIndex INDEX =
        deal.module.ModuleIdentityResolver.buildIndex(java.util.Map.of(
            "", deal.identity.CanonicalModuleIdentity.BuiltinModule.INSTANCE));

    static class ModuleResolverStub implements ModuleResolver {
        @Override
        public Map<String, Type> resolveModule(String modulePath, String importingModule,
                                                Set<String> modulesInProgress)
                throws ModuleNotFoundException {
            return Map.of();
        }

        @Override
        public Symbol.ClassSymbol resolveClassSymbol(String className, String modulePath,
                                                      String importingModule)
                throws ModuleNotFoundException {
            return null;
        }
    }
}
