package deal.module;

import deal.ast.AssertionExpr;
import deal.ast.InstanceofExpr;

import deal.ast.*;
import deal.diagnostics.CompilerDiagnostic;
import deal.diagnostics.DiagnosticCode;

import java.util.*;

/**
 * Post-parse module shape validation (DEAL v1.2 module/top-level semantics).
 *
 * <p>The v1.2 grammar restricts a module to
 * {@code ImportDeclaration* TopLevelDeclaration*} — imports first, then
 * only function/class/export declarations.  Imports and exports are not
 * statements, so they may not appear inside blocks or function bodies,
 * including function bodies nested inside expressions (function
 * expressions in variable initializers, call arguments, literals,
 * class-field defaults, loop heads, and so on).  This pass runs on the
 * parsed AST (after parsing, before name resolution) and enforces those
 * rules with frontend diagnostics:</p>
 *
 * <ul>
 *   <li>{@code E1048} — import after a non-import top-level declaration</li>
 *   <li>{@code E1049} — statement that is not a top-level declaration</li>
 *   <li>{@code E1050} — import/export in a nested (non-top-level) context</li>
 *   <li>{@code E1051} — bodyless (external) function declaration in an
 *       implementation file, at any nesting depth (function bodies,
 *       blocks, function-expression bodies reachable from any expression
 *       position, class-field defaults)</li>
 * </ul>
 *
 * <p>Declaration files ({@code .d.deal}) allow leading imports, exports,
 * class declarations, and external function declarations; their
 * statement-level restrictions keep the existing {@code E7001}
 * diagnostics in {@link ExportExtractor}.</p>
 */
public final class ModuleShapeValidator {

    private ModuleShapeValidator() { /* utility class */ }

    /**
     * Validates the top-level and nested shape of a parsed module.
     *
     */
    public static List<CompilerDiagnostic> validate(ProgramNode program, String file,
                                            boolean isDeclarationFile) {
        return inspect(program, isDeclarationFile).diagnostics();
    }

    record Validation(List<CompilerDiagnostic> diagnostics, Set<Object> invalid) {}

    private static final class Checks {
        final List<CompilerDiagnostic> diagnostics = new ArrayList<>();
        final Set<Object> invalid = Collections.newSetFromMap(new IdentityHashMap<>());
        void add(Object owner, CompilerDiagnostic diagnostic) {
            invalid.add(owner);
            diagnostics.add(diagnostic);
        }
    }

    static Validation inspect(ProgramNode program, boolean isDeclarationFile) {
        var diagnostics = new Checks();

        boolean seenNonImportTopLevel = false;
        for (StatementNode stmt : program.statements()) {
            if (stmt instanceof ImportDeclaration imp) {
                if (seenNonImportTopLevel) {
                    diagnostics.add(imp, CompilerDiagnostic.error(DiagnosticCode.E1048,
                        "Import declaration must precede all other top-level declarations",
                        imp.span()));
                }
            } else if (isTopLevelDeclaration(stmt)) {
                seenNonImportTopLevel = true;
                if (!isDeclarationFile) {
                    if (stmt instanceof ExportDeclaration exp) {
                        checkExportedBody(exp, diagnostics);
                    } else if (stmt instanceof FunctionDeclaration fd) {
                        checkBody(fd, diagnostics);
                    }
                }
            } else if (!isDeclarationFile) {
                // Everything else (let, if, while, return, expression
                // statements, ...) is not a module top-level declaration.
                diagnostics.add(stmt, CompilerDiagnostic.error(DiagnosticCode.E1049,
                    "Only imports, functions, classes, and exports are allowed at module top level",
                    stmt.span()));
            }
            // Recurse into the bodies of top-level declarations only;
            // the top-level statement itself is never a nested context.
            checkTopLevelBody(stmt, diagnostics, isDeclarationFile);
        }
        return new Validation(List.copyOf(diagnostics.diagnostics), Collections.unmodifiableSet(diagnostics.invalid));
    }

    private static boolean isTopLevelDeclaration(StatementNode stmt) {
        return stmt instanceof FunctionDeclaration
            || stmt instanceof ClassDeclaration
            || stmt instanceof ExportDeclaration;
    }

    private static void checkExportedBody(ExportDeclaration exp,
                                          Checks diagnostics) {
        StatementNode decl = exp.declaration();
        if (decl instanceof FunctionDeclaration fd) {
            checkBody(fd, diagnostics);
        }
    }

    /**
     * Bodyless (external) function declarations are only valid in
     * {@code .d.deal} declaration files (E1051), at any nesting depth.
     */
    private static void checkBody(FunctionDeclaration fd,
                                  Checks diagnostics) {
        if (fd.isExternal()) {
            diagnostics.add(fd, CompilerDiagnostic.error(DiagnosticCode.E1051,
                "Function declaration '" + fd.name()
                    + "' must have a body in implementation files",
                fd.span()));
        }
    }

    /**
     * Recurses into the nested statement contexts of a top-level
     * declaration: function bodies, including nested function expressions.
     * Structural class and import declarations have no executable contexts.
     */
    private static void checkTopLevelBody(StatementNode stmt,
                                          Checks diagnostics,
                                          boolean isDeclarationFile) {
        switch (stmt) {
            case FunctionDeclaration fd ->
                checkNested(fd.body(), diagnostics, isDeclarationFile);
            case ExportDeclaration exp ->
                checkTopLevelBody(exp.declaration(), diagnostics,
                    isDeclarationFile);
            default -> { /* no nested statement scope */ }
        }
    }

    /**
     * Walks a nested statement context (function body, block,
     * control-flow body, loop head expression, expression statement) and
     * rejects import/export there: imports and exports are module-level
     * declarations, not statements (E1050).  Every expression reachable
     * from a statement is visited so that function expressions nested in
     * arbitrary expression positions have their bodies checked too.
     * Bodyless (external) function declarations nested anywhere inside an
     * implementation file are rejected with E1051.
     */
    private static void checkNested(StatementNode stmt,
                                    Checks diagnostics,
                                    boolean isDeclarationFile) {
        switch (stmt) {
            case ImportDeclaration imp ->
                diagnostics.add(imp, CompilerDiagnostic.error(DiagnosticCode.E1050,
                    "Import declarations are only allowed at module top level",
                    imp.span()));
            case ExportDeclaration exp ->
                diagnostics.add(exp, CompilerDiagnostic.error(DiagnosticCode.E1050,
                    "Export declarations are only allowed at module top level",
                    exp.span()));
            case Block b -> {
                for (StatementNode s : b.statements()) {
                    checkNested(s, diagnostics, isDeclarationFile);
                }
            }
            case FunctionDeclaration fd -> {
                if (!isDeclarationFile) {
                    checkBody(fd, diagnostics);
                }
                checkNested(fd.body(), diagnostics, isDeclarationFile);
            }
            case ClassDeclaration cd -> {
                diagnostics.add(cd, CompilerDiagnostic.error(DiagnosticCode.E1057,
                    "Local class declaration '" + cd.name()
                        + "' is not allowed; classes are module-level",
                    cd.span()));
            }
            case VariableDeclaration vd ->
                checkExpression(vd.initializer(), diagnostics,
                    isDeclarationFile);
            case ReturnStatement rs -> rs.expr().ifPresent(
                e -> checkExpression(e, diagnostics, isDeclarationFile));
            case ThrowStatement ts ->
                checkExpression(ts.expr(), diagnostics, isDeclarationFile);
            case ExpressionStatement es ->
                checkExpression(es.expr(), diagnostics, isDeclarationFile);
            case DeleteStatement ds ->
                checkExpression(ds.target(), diagnostics, isDeclarationFile);
            case IfStatement is -> {
                checkExpression(is.condition(), diagnostics, isDeclarationFile);
                checkNested(is.thenBlock(), diagnostics, isDeclarationFile);
                is.elseBranch().ifPresent(eb -> {
                    switch (eb) {
                        case Either.Left<IfStatement, Block> left ->
                            checkNested(left.value(), diagnostics,
                                isDeclarationFile);
                        case Either.Right<IfStatement, Block> right ->
                            checkNested(right.value(), diagnostics,
                                isDeclarationFile);
                    }
                });
            }
            case ForStatement loop -> {
                if (loop.initializer() != null) checkNested(loop.initializer(), diagnostics, isDeclarationFile);
                checkExpression(loop.condition(), diagnostics, isDeclarationFile);
                checkExpression(loop.update(), diagnostics, isDeclarationFile);
                checkNested(loop.body(), diagnostics, isDeclarationFile);
            }
            case WhileStatement ws -> {
                checkExpression(ws.condition(), diagnostics, isDeclarationFile);
                checkNested(ws.body(), diagnostics, isDeclarationFile);
            }

            case ForOfStatement fos -> {
                checkExpression(fos.iterable(), diagnostics, isDeclarationFile);
                checkNested(fos.body(), diagnostics, isDeclarationFile);
            }
            case TryStatement ts -> {
                checkNested(ts.tryBlock(), diagnostics, isDeclarationFile);
                checkNested(ts.catchBlock(), diagnostics, isDeclarationFile);
            }
            case BreakStatement bs -> { /* leaf */ }
            case ContinueStatement cs -> { /* leaf */ }
        }
    }

    /** Walks the two for-init alternatives ({@code let} vs assignment). */


    /**
     * Walks an expression and every sub-expression.  When a function
     * expression is found, its body is checked as a nested statement
     * context so imports/exports there are rejected with E1050 and
     * bodyless declarations there are rejected with E1051 in
     * implementation files.
     */
    private static void checkExpression(ExpressionNode expr,
                                        Checks diagnostics,
                                        boolean isDeclarationFile) {
        if (expr == null) return;
        switch (expr) {
            case LiteralExpr le -> { /* leaf */ }
            case IdentifierExpr ie -> { /* leaf */ }
            case AssertionExpr assertion -> checkExpression(assertion.value(), diagnostics, isDeclarationFile);
            case InstanceofExpr test -> checkExpression(test.value(), diagnostics, isDeclarationFile);
            case FunctionExpr fe ->
                checkNested(fe.body(), diagnostics, isDeclarationFile);
            case CallExpr ce -> {
                checkExpression(ce.callee(), diagnostics, isDeclarationFile);
                for (ExpressionNode arg : ce.args()) {
                    checkExpression(arg, diagnostics, isDeclarationFile);
                }
            }
            case MemberAccessExpr mae ->
                checkExpression(mae.object(), diagnostics, isDeclarationFile);
            case IndexExpr ie -> {
                checkExpression(ie.array(), diagnostics, isDeclarationFile);
                checkExpression(ie.index(), diagnostics, isDeclarationFile);
            }
            case ArrayLiteralExpr ale -> {
                for (ExpressionNode element : ale.elements()) {
                    checkExpression(element, diagnostics, isDeclarationFile);
                }
            }
            case ObjectLiteralExpr ole -> {
                for (Property property : ole.properties()) {
                    if (property.key() != null) checkExpression(property.key(), diagnostics, isDeclarationFile);
                    checkExpression(property.value(), diagnostics,
                        isDeclarationFile);
                }
            }
            case HasExpr he -> {
                checkExpression(he.object(), diagnostics, isDeclarationFile);
                if (he.key() != null) checkExpression(he.key(), diagnostics, isDeclarationFile);
            }
            case AssignmentExpr ae -> {
                checkExpression(ae.target(), diagnostics, isDeclarationFile);
                checkExpression(ae.value(), diagnostics, isDeclarationFile);
            }
            case OptionalGuardExpr guard -> checkExpression(guard.value(), diagnostics, isDeclarationFile);
            case OptionalChainExpr chain -> checkExpression(chain.expression(), diagnostics, isDeclarationFile);
            case ConditionalExpr c -> { checkExpression(c.condition(), diagnostics, isDeclarationFile); checkExpression(c.consequent(), diagnostics, isDeclarationFile); checkExpression(c.alternate(), diagnostics, isDeclarationFile); }
            case BinaryExpr be -> {
                checkExpression(be.left(), diagnostics, isDeclarationFile);
                checkExpression(be.right(), diagnostics, isDeclarationFile);
            }
            case UnaryExpr ue ->
                checkExpression(ue.expr(), diagnostics, isDeclarationFile);
            case TemplateLiteralExpr tle -> {
                for (ExpressionNode part : tle.parts()) {
                    checkExpression(part, diagnostics, isDeclarationFile);
                }
            }
            case AwaitExpression aw ->
                checkExpression(aw.callee(), diagnostics, isDeclarationFile);
        }
    }
}
