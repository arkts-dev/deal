package deal.semantic;

import deal.ast.AssertionExpr;
import deal.ast.InstanceofExpr;

import deal.ast.ArrayLiteralExpr;
import deal.ast.AssignmentExpr;
import deal.ast.AwaitExpression;
import deal.ast.BinaryExpr;
import deal.ast.ConditionalExpr;
import deal.ast.BinaryOp;
import deal.ast.Block;
import deal.ast.BreakStatement;
import deal.ast.CallExpr;
import deal.ast.ClassDeclaration;
import deal.ast.ClassField;
import deal.ast.ContinueStatement;
import deal.ast.DeleteStatement;
import deal.ast.Either;
import deal.ast.ExportDeclaration;
import deal.ast.ExpressionNode;
import deal.ast.ExpressionStatement;
import deal.ast.ForOfStatement;
import deal.ast.ForStatement;
import deal.ast.FunctionDeclaration;
import deal.ast.FunctionExpr;
import deal.ast.HasExpr;
import deal.ast.IdentifierExpr;
import deal.ast.IfStatement;
import deal.ast.ImportDeclaration;
import deal.ast.IndexExpr;
import deal.ast.LiteralExpr;
import deal.ast.LiteralValue;
import deal.ast.MemberAccessExpr;
import deal.ast.ObjectLiteralExpr;
import deal.ast.Property;
import deal.ast.ReturnStatement;
import deal.ast.StatementNode;
import deal.ast.TemplateLiteralExpr;
import deal.ast.ThrowStatement;
import deal.ast.TryStatement;
import deal.ast.UnaryExpr;
import deal.ast.UnaryOp;
import deal.ast.VariableDeclaration;
import deal.ast.WhileStatement;
import deal.checker.CheckResult;
import deal.checker.Symbol;
import deal.checker.SymbolTable;
import deal.semantic.ir.ConstructKind;
import deal.semantic.ir.ExternalModuleInterface;
import deal.semantic.ir.ExternalModuleKind;
import deal.semantic.ir.FailureContractRegistry;
import deal.semantic.ir.LoweredModuleUnit;
import deal.semantic.ir.LoweringFailureDetail;
import deal.semantic.ir.ModuleId;
import deal.semantic.ir.ProjectInterfaceIndex;
import deal.semantic.ir.ResolvedImport;
import deal.semantic.ir.SemanticCapability;
import deal.semantic.ir.SemanticOpKind;
import deal.semantic.ir.StdlibFunctionId;
import deal.types.Type;
import deal.types.Types;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public final class LoweringSupport {

    /**
     * The manifest fact-defect identifier carried as the E6005
     * {@code validatorRule} (foundation F3): a support fact-defect
     * identifier, not a {@code SemanticIrValidator} rule — the closed
     * 14-condition validator rule set is unchanged.
     */
    public static final String MANIFEST_INTERNAL_ERROR_SENTINEL =
        "MANIFEST_INTERNAL_ERROR_SENTINEL";

    private LoweringSupport() {
        // Static computation surface only; no instances.
    }

    /**
     * Computes exactly one {@link SemanticRequirementManifest} per
     * implementation module in {@code CheckedProjectInput} dependency
     * order (foundation F3): one deterministic read-only pass per module
     * over its checked facts, with the index-consistency facts checked
     * first (a resolution outside the dependency-ordered index fails
     * closed with E6005, never a silent under-claim).
     *
     */
    public static RequirementManifestResult computeManifests(CompilerInvocation invocation,
                                                             CheckedProjectInput input,
                                                             ProjectInterfaceIndex index) {
        Objects.requireNonNull(invocation, "invocation must not be null");
        Objects.requireNonNull(input, "input must not be null");
        Objects.requireNonNull(index, "index must not be null");
        try {
            validateIndexFacts(input, index);

            Set<ModuleId> implementationDependencies = new LinkedHashSet<>();
            for (ExternalModuleInterface entry : index.modules().values()) {
                if (entry.kind() != ExternalModuleKind.IMPLEMENTATION) {
                    continue;
                }
                for (ResolvedImport resolvedImport : entry.imports()) {
                    if (resolvedImport.kind() == ExternalModuleKind.IMPLEMENTATION) {
                        implementationDependencies.add(resolvedImport.resolvedModuleId());
                    }
                }
            }

            List<SemanticRequirementManifest> manifests = new ArrayList<>();
            for (CheckedModuleInput module : input.modules()) {
                if (module.kind() != CheckedModuleKind.IMPLEMENTATION) {
                    throw new FactDefect(module.moduleId(),
                        "input entry has kind " + module.kind()
                            + "; the parent-pinned DECLARATION input kind has no producer "
                            + "and every input entry is IMPLEMENTATION (inconsistent input)");
                }
                CheckResult checks = module.checks();
                if (checks == null) {
                    throw new FactDefect(module.moduleId(),
                        "implementation module has no CheckResult (missing checked facts; "
                            + "every input entry is IMPLEMENTATION and typeCheckAll fills its "
                            + "CheckResult)");
                }
                manifests.add(manifestFor(module, implementationDependencies));
            }
            return new RequirementManifestResult(manifests, List.of());
        } catch (FactDefect defect) {
            return failedResult(invocation, defect.module(), defect.getMessage());
        }
    }

    /**
     * Validates the index/input consistency facts the computation needs:
     * every index entry's resolved imports must be index entries, and
     * every implementation input module must appear in the index. Both
     * are producer-defect guards, never silent under-claims (E6005).
     */
    private static void validateIndexFacts(CheckedProjectInput input,
                                           ProjectInterfaceIndex index) throws FactDefect {
        for (ExternalModuleInterface entry : index.modules().values()) {
            for (ResolvedImport resolvedImport : entry.imports()) {
                if (!index.modules().containsKey(resolvedImport.resolvedModuleId())) {
                    throw new FactDefect(entry.moduleId(),
                        "import '" + resolvedImport.modulePath() + "' of module '"
                            + entry.moduleId() + "' resolves to '"
                            + resolvedImport.resolvedModuleId()
                            + "' which is missing from the dependency-ordered index "
                            + "(inconsistent resolution facts)");
                }
            }
        }
        for (CheckedModuleInput module : input.modules()) {
            if (!index.modules().containsKey(module.moduleId())) {
                throw new FactDefect(module.moduleId(),
                    "implementation module is missing from the interface index (the "
                        + "index contradicts the checked project)");
            }
        }
    }

    /**
     * Computes one module's manifest from its own checked facts: the
     * closed capability claims (FOUNDATION_VALUES always;
     * STDLIB_SEMANTICS, MODULES, CLASSES, CALLS, and
     * CONTAINERS_AND_STRINGS by construct kind) plus the reachable
     * construct rows. One deterministic step per module, never a fixpoint
     * iteration.
     */
    private static SemanticRequirementManifest manifestFor(
            CheckedModuleInput module, Set<ModuleId> implementationDependencies)
            throws FactDefect {
        ModuleScan scan = scanModule(module);
        EnumSet<SemanticCapability> capabilities =
            EnumSet.of(SemanticCapability.FOUNDATION_VALUES);
        if (scan.stdlibCall) {
            capabilities.add(SemanticCapability.STDLIB_SEMANTICS);
        }

        if (scan.importsModule
                || implementationDependencies.contains(module.moduleId())) {
            capabilities.add(SemanticCapability.MODULES);
        }

        if (scan.classConstruct) {
            capabilities.add(SemanticCapability.CLASSES);
        }
        if (scan.exportedCalledFromSource
                || scan.awaitsAsync
                || scan.declaresAsyncFunction
                || scan.functionContainer
                || scan.dynamicCall
                || scan.nestedFunctionDeclaration
                || scan.adapterCreation
                || scan.uncalledDeclaredFunction
                || scan.storedFunctionExpression) {
            capabilities.add(SemanticCapability.CALLS);
        }
        return new SemanticRequirementManifest(module.moduleId(), capabilities,
            scan.coverage);
    }

    // =========================================================================
    // Module scan: the closed construct→op detector
    // =========================================================================

    /**
     * The per-module scan state: the reachable-construct coverage rows
     * (enum-keyed, recorded over the closed construct→op detector table of
     * S4) and the claim triggers.
     */
    private static final class ModuleScan {


/** The plan-time {@code STDLIB_SEMANTICS} trigger: a call whose
         *  callee the closed checked-fact recognition predicate maps to a
         *  catalog entry (D1) — the only common stdlib form (D3); a
         *  stdlib-export value read never sets it. */
        boolean stdlibCall;

        boolean importsModule;

        boolean exportedCalledFromSource;

        /** The module's exported names (the export-fact arm's gate). */
        final Set<String> exportNames = new LinkedHashSet<>();

        boolean classConstruct;

        boolean awaitsAsync;

        boolean declaresAsyncFunction;

        boolean functionContainer;

        boolean dynamicCall;

        boolean nestedFunctionDeclaration;

        boolean adapterCreation;

        boolean storedFunctionExpression;

        boolean uncalledDeclaredFunction;

        /** The current function-body nesting depth (mutable walk state:
         *  incremented around every function body walk — a declaration
         *  seen at depth {@code > 0} is a nested local function). */
        int functionBodyDepth;

        /** Every declared function symbol in source order (identity-keyed
         *  call accounting; the never-called arm runs after the walk). */
        final List<Symbol.FunctionSymbol> declaredFunctions = new ArrayList<>();

        /** Every declared function symbol actually called from source,
         *  collected during the statement walk (identity-keyed:
         *  same-name declarations in different scopes are distinct
         *  symbols). The never-called arm runs after the walk, so the
         *  accounting is declaration-order-independent — a call site
         *  walked before the callee's declaration still counts. */
        final Set<Symbol.FunctionSymbol> calledFunctionSymbols =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

        final Map<ConstructKind, List<SemanticOpKind>> coverage =
            new EnumMap<>(ConstructKind.class);

        void cover(ConstructKind kind) {
            coverage.putIfAbsent(kind, kind.mappedOpKinds());
        }
    }

    private static ModuleScan scanModule(CheckedModuleInput module) throws FactDefect {
        ModuleScan scan = new ModuleScan();
        for (deal.semantic.ir.ExportInterface export : module.exports()) {
            scan.exportNames.add(export.name());
        }
        // The checker's module root table is the site scope at module
        // level; nested scopes are entered per walked statement below
        // (mirroring TypeChecker.walkStatement).
        walkStatements(module.ast().statements(), module, scan,
            module.checks().symbolTable());
        // The never-called arm (post-walk): a non-exported declared
        // function with zero source call sites cannot lower under the
        // statically-resolved call machine (its single return boundary
        // must name an existing invocation) — the module claims CALLS.
        // The called-symbol
        // set is collected over the whole statement walk before this
        // check runs, so the result is declaration-order-independent:
        // a main-first module calling a later-declared helper counts the
        // call exactly like a callee-first layout.
        for (Symbol.FunctionSymbol declared : scan.declaredFunctions) {
            if (!scan.exportNames.contains(declared.name())
                    && !scan.calledFunctionSymbols.contains(declared)) {
                scan.uncalledDeclaredFunction = true;
            }
        }
        return scan;
    }

    private static void walkStatements(List<StatementNode> statements,
                                       CheckedModuleInput module, ModuleScan scan,
                                       SymbolTable checkerScope)
            throws FactDefect {
        for (StatementNode statement : statements) {
            walkStatement(statement, module, scan, checkerScope);
        }
    }

    /**
     * Walks one statement under the checker's site scope — exactly the
     * scope the checker resolved the statement's identifiers in, never
     * the module root table alone. Mirrors
     * {@code TypeChecker.walkStatement}: when pass-1 recorded a
     * per-scope symbol table for the statement
     * ({@code CheckResult.scopeMap()}), that table is the scope for the
     * statement's whole subtree ({@link SymbolTable#resolve} walks the
     * chain to the module root, so a nested binding shadows a
     * module-level import alias exactly like the checker resolves it).
     * The scope is threaded as a parameter, so sibling statements
     * automatically keep the enclosing scope.
     */
    private static void walkStatement(StatementNode statement, CheckedModuleInput module,
                                      ModuleScan scan, SymbolTable checkerScope)
            throws FactDefect {
        SymbolTable stmtScope = module.checks().scopeMap().get(statement);
        if (stmtScope != null) {
            checkerScope = stmtScope;
        }
        switch (statement) {
            case ImportDeclaration ignored -> {
                scan.cover(ConstructKind.IMPORT_EXPORT_ENTRY);
                scan.importsModule = true;
            }
            case ExportDeclaration exportDeclaration -> {
                scan.cover(ConstructKind.IMPORT_EXPORT_ENTRY);
                walkStatement(exportDeclaration.declaration(), module, scan, checkerScope);
            }
            case ClassDeclaration classDeclaration -> {
                scan.cover(ConstructKind.CLASS_DECLARATION);
                scan.classConstruct = true;
            }
            case FunctionDeclaration functionDeclaration -> {
                scan.cover(ConstructKind.FUNCTION_DECLARATION_EXPRESSION);
                if (functionDeclaration.isAsync()) {
                    scan.declaresAsyncFunction = true;
                }

                if (scan.functionBodyDepth > 0) {
                    scan.nestedFunctionDeclaration = true;
                }
                // The never-called arm's fact: record the declaration's
                // function symbol for the post-walk call-count check.
                Symbol declared = checkerScope.resolve(functionDeclaration.name());
                if (declared instanceof Symbol.FunctionSymbol functionSymbol) {
                    scan.declaredFunctions.add(functionSymbol);
                }
                if (functionDeclaration.body() != null) {
                    scan.functionBodyDepth++;
                    try {
                        walkStatement(functionDeclaration.body(), module, scan,
                            checkerScope);
                    } finally {
                        scan.functionBodyDepth--;
                    }
                }
            }
            case VariableDeclaration variableDeclaration -> {
                scan.cover(ConstructKind.VARIABLE_DECLARATION);
                walkExpression(variableDeclaration.initializer(), module, scan,
                    checkerScope);

                noteAdapterCreation(module, scan, checkerScope,
                    variableDeclaration.name(), variableDeclaration.initializer());
            }
            case ReturnStatement returnStatement -> {
                scan.cover(ConstructKind.RETURN_EXPRESSION_STATEMENT);
                if (returnStatement.expr().isPresent()) {
                    walkExpression(returnStatement.expr().get(), module, scan,
                        checkerScope);
                }
            }
            case IfStatement ifStatement -> {
                scan.cover(ConstructKind.IF_WHILE_FOR_FOR_OF);
                walkExpression(ifStatement.condition(), module, scan, checkerScope);
                walkStatement(ifStatement.thenBlock(), module, scan, checkerScope);
                if (ifStatement.elseBranch().isPresent()) {
                    walkEither(ifStatement.elseBranch().get(), module, scan, checkerScope);
                }
            }
            case ForStatement loop -> {
                scan.cover(ConstructKind.IF_WHILE_FOR_FOR_OF);
                if (loop.initializer() != null) walkStatement(loop.initializer(), module, scan, checkerScope);
                walkExpression(loop.condition(), module, scan, checkerScope);
                walkExpression(loop.update(), module, scan, checkerScope);
                walkStatement(loop.body(), module, scan, checkerScope);
            }
            case WhileStatement whileStatement -> {
                scan.cover(ConstructKind.IF_WHILE_FOR_FOR_OF);
                walkExpression(whileStatement.condition(), module, scan, checkerScope);
                walkStatement(whileStatement.body(), module, scan, checkerScope);
            }

            case ForOfStatement forOfStatement -> {
                scan.cover(ConstructKind.IF_WHILE_FOR_FOR_OF);
                Type iterableType = checkedType(module, forOfStatement.iterable());
                if (containsFunction(iterableType)) {
                    scan.functionContainer = true;
                }
                walkExpression(forOfStatement.iterable(), module, scan, checkerScope);
                walkStatement(forOfStatement.body(), module, scan, checkerScope);
            }
            case BreakStatement ignored -> scan.cover(ConstructKind.BREAK_CONTINUE);
            case ContinueStatement ignored -> scan.cover(ConstructKind.BREAK_CONTINUE);
            case ExpressionStatement expressionStatement -> {
                scan.cover(ConstructKind.RETURN_EXPRESSION_STATEMENT);
                walkExpression(expressionStatement.expr(), module, scan, checkerScope);
            }
            case DeleteStatement deleteStatement -> {
                scan.cover(ConstructKind.DELETE);
                // The target's own member/index access is the write
                // position of the delete chain (D14) — the commit ops are
                // MEMBER_DELETE/INDEX_DELETE, named by the DELETE row,
                // never by the read rows; its receiver/key walk normally.
                walkWriteTarget(deleteStatement.target(), module, scan, checkerScope);
            }
            case TryStatement tryStatement -> {
                scan.cover(ConstructKind.TRY_CATCH_THROW);
                walkStatement(tryStatement.tryBlock(), module, scan, checkerScope);
                walkStatement(tryStatement.catchBlock(), module, scan, checkerScope);
            }
            case ThrowStatement throwStatement -> {
                scan.cover(ConstructKind.TRY_CATCH_THROW);
                walkExpression(throwStatement.expr(), module, scan, checkerScope);
            }
            case Block block ->
                walkStatements(block.statements(), module, scan, checkerScope);
        }
    }

    private static void walkEither(Either<IfStatement, Block> branch,
                                   CheckedModuleInput module, ModuleScan scan,
                                   SymbolTable checkerScope)
            throws FactDefect {
        switch (branch) {
            case Either.Left<IfStatement, Block> left ->
                walkStatement(left.value(), module, scan, checkerScope);
            case Either.Right<IfStatement, Block> right ->
                walkStatement(right.value(), module, scan, checkerScope);
        }
    }


    private static void walkExpression(ExpressionNode expression, CheckedModuleInput module,
                                       ModuleScan scan, SymbolTable checkerScope)
            throws FactDefect {

        if (expression == null) return;
        switch (expression) {
            case LiteralExpr literalExpr -> {
                scan.cover(ConstructKind.SCALAR_LITERAL);
            }
            case IdentifierExpr identifier -> scan.cover(identifier.name().equals("undefined")
                ? ConstructKind.SCALAR_LITERAL : ConstructKind.IDENTIFIER);
            case AssertionExpr assertion -> {
                scan.cover(ConstructKind.CHECKED_ASSERTION);
                walkExpression(assertion.value(), module, scan, checkerScope);
            }
            case InstanceofExpr test -> {
                scan.cover(ConstructKind.UNARY_ARITHMETIC_COMPARISON);
                walkExpression(test.value(), module, scan, checkerScope);
            }
            case deal.ast.OptionalGuardExpr guard -> {
                scan.cover(ConstructKind.UNARY_ARITHMETIC_COMPARISON);
                walkExpression(guard.value(),module,scan,checkerScope);
            }
            case deal.ast.OptionalChainExpr chain -> walkExpression(chain.expression(),module,scan,checkerScope);
            case ConditionalExpr conditional -> {
                scan.cover(ConstructKind.UNARY_ARITHMETIC_COMPARISON);
                walkExpression(conditional.condition(), module, scan, checkerScope);
                walkExpression(conditional.consequent(), module, scan, checkerScope);
                walkExpression(conditional.alternate(), module, scan, checkerScope);
            }
            case BinaryExpr binaryExpr -> {
                Type type = checkedType(module, binaryExpr);
                // `string +` lowers to STRING_CONCAT (S4); every other
                // binary operator — arithmetic and comparison alike — is
                // the UNARY/BINARY row (logical operators use
                // selector-bearing BRANCH, named by the same row).
                if (binaryExpr.op() == BinaryOp.ADD && type == Type.String.INSTANCE) {
                    scan.cover(ConstructKind.STRING_CONCAT_TEMPLATE);
                } else if (binaryExpr.op() != BinaryOp.COALESCE
                        || !nullishOnly(checkedType(module, binaryExpr.left()))) {
                    scan.cover(ConstructKind.UNARY_ARITHMETIC_COMPARISON);
                }
                // A statically nullish-only coalesce is sequential evaluation,
                // not a selector: both operands retain their own obligations.
                walkExpression(binaryExpr.left(), module, scan, checkerScope);
                walkExpression(binaryExpr.right(), module, scan, checkerScope);
            }
            case UnaryExpr unaryExpr -> {
                scan.cover(ConstructKind.UNARY_ARITHMETIC_COMPARISON);
                walkExpression(unaryExpr.expr(), module, scan, checkerScope);
            }
            case CallExpr callExpr -> {
                // A cataloged stdlib call is the closed CALL row's
                // STDLIB_CALL form — never CROSS_MODULE_CALL: the row's
                // mapped op kinds are {CALL, CALLBACK_INVOKE,
                // INTRINSIC_CALL, STDLIB_CALL, ASYNC_START, AWAIT}, the
                // exact production of the lowerer's stdlib branch. The
                // classification runs the closed checked-fact
                // recognition predicate (D1 — ModuleSymbol on a
                // STDLIB-classified import plus the catalog), never a
                // module/name pair — against the checker's site scope:
                // the innermost per-scope symbol table of the walk (the
                // module root only at module level), exactly the scope
                // the checker resolved the callee identifier in. A
                // nested-scope binding shadowing a stdlib import alias
                // therefore never claims (D1's shadowed-binding
                // negative: the checker resolved the call to the local
                // binding, not the import).
                Optional<StdlibFunctionCatalog.Entry> stdlibEntry =
                    StdlibCallRecognition.recognize(callExpr.callee(), checkerScope,
                        module.imports());
                boolean stdlibCall = stdlibEntry.isPresent();
                if (stdlibCall) {
                    // The plan-time STDLIB_SEMANTICS arm (D9): a cataloged
                    // stdlib call claims STDLIB_SEMANTICS before lowering,
                    // so route rule 4's promotion gate covers the module.
                    // Since K7 the arm covers the std.time/nowMillis call
                    // (the catalog row is closed; the claim's evidence is
                    // the produced STDLIB_CALL op), and the recognized
                    // time construct records its own coverage row besides
                    // the call row.
                    scan.stdlibCall = true;
                    if (stdlibEntry.get().function()
                            == StdlibFunctionId.TIME_NOW_MILLIS) {
                        scan.cover(ConstructKind.STDLIB_TIME_NOW_MILLIS);
                    }
                }

                ExpressionNode callee = callExpr.callee();
                Symbol calleeSymbol = null;
                boolean importMemberCallee = false;
                if (callee instanceof IdentifierExpr identifier) {
                    calleeSymbol = checkerScope.resolve(identifier.name());
                    if (calleeSymbol instanceof Symbol.FunctionSymbol functionSymbol) {
                        // The never-called arm's fact: record the called
                        // symbol (the post-walk check runs after the whole
                        // statement walk, so declaration order never
                        // affects the count).
                        scan.calledFunctionSymbols.add(functionSymbol);
                        if (scan.exportNames.contains(identifier.name())) {
                            scan.exportedCalledFromSource = true;
                        }
                    } else if (calleeSymbol instanceof Symbol.VariableSymbol) {
                        scan.dynamicCall = true;
                    } else {}
                } else if (callee instanceof MemberAccessExpr member
                        && member.object() instanceof IdentifierExpr objectIdentifier
                        && checkerScope.resolve(objectIdentifier.name())
                            instanceof Symbol.ModuleSymbol) {
                    importMemberCallee = true;
                } else {
                    scan.dynamicCall = true;
                }
                boolean crossModule = !stdlibCall && importMemberCallee;
                scan.cover(crossModule
                    ? ConstructKind.CROSS_MODULE_CALL
                    : ConstructKind.CALL);
                if (callee instanceof FunctionExpr functionExpr) {
                    // A directly-invoked closure: its body's RETURN names
                    // this call, so the stored-expression arm exempts it
                    // (the dynamic-callee arm above claims the call).
                    walkFunctionExpr(functionExpr, module, scan, checkerScope, true);
                } else if (!(calleeSymbol instanceof Symbol.IntrinsicSymbol
                        && callee instanceof IdentifierExpr identifier
                        && (identifier.name().equals("String") || identifier.name().equals("Number")))) {
                    // Direct conversions lower to algorithm selectors, not binding loads.
                    walkExpression(callee, module, scan, checkerScope);
                }
                for (ExpressionNode argument : callExpr.args()) {
                    walkExpression(argument, module, scan, checkerScope);
                }
            }
            case MemberAccessExpr memberAccessExpr -> {
                scan.cover(ConstructKind.MEMBER_ACCESS);
                // A reserved builtin namespace is syntax for the checked
                // direct operation, not a runtime identifier/export read.
                boolean builtinNamespace = memberAccessExpr.object() instanceof IdentifierExpr namespace
                    && deal.checker.BuiltinCall.resolve(namespace.name(), memberAccessExpr.field()) != null;
                if (!builtinNamespace) walkExpression(memberAccessExpr.object(), module, scan, checkerScope);
                // The plan-time CLASSES arm: a member read on a class-typed
                // (or cross-module nullable class) receiver lowers to
                // FIELD_READ.
                if (isClassReceiverType(checkedType(module, memberAccessExpr.object()))) {
                    scan.classConstruct = true;
                }
            }
            case IndexExpr indexExpr -> {
                scan.cover(ConstructKind.INDEX_ACCESS);
                walkExpression(indexExpr.array(), module, scan, checkerScope);
                walkExpression(indexExpr.index(), module, scan, checkerScope);
            }
            case ArrayLiteralExpr arrayLiteralExpr -> {
                scan.cover(ConstructKind.ARRAY_OBJECT_LITERAL);
                walkElements(arrayLiteralExpr.elements(), module, scan, checkerScope);
            }
            case ObjectLiteralExpr objectLiteralExpr -> {
                // A class-typed object literal constructs a class
                // (CLASS_NEW/CLASS_FACTORY); every other object literal
                // constructs an insertion-ordered table (TABLE_NEW).
                Type type = checkedType(module, objectLiteralExpr);
                scan.cover(type instanceof Type.Class
                    ? ConstructKind.CLASS_OBJECT_LITERAL
                    : ConstructKind.ARRAY_OBJECT_LITERAL);
                // The plan-time CLASSES arm: a class-typed literal is
                // CLASS_NEW construction — the builtin Error literal of a
                // throw statement has no declaring declaration in the
                // module, so the literal position claims CLASSES itself
                // (the declaration arm never sees it; the claim is a
                // consistency fact, never an arm selector). The nullable
                // wrapper is
                // included defensively (a nullable-class literal position).
                if (type instanceof Type.Class
                        || (type instanceof Type.Nullable nullable
                            && nullable.inner() instanceof Type.Class)) {
                    scan.classConstruct = true;
                }
                for (Property property : objectLiteralExpr.properties()) {
                    if (property.key() != null) {
                        scan.classConstruct = true;
                        walkExpression(property.key(), module, scan, checkerScope);
                    }
                    walkExpression(property.value(), module, scan, checkerScope);
                }
            }
            case FunctionExpr functionExpr ->
                walkFunctionExpr(functionExpr, module, scan, checkerScope, false);
            case HasExpr hasExpr -> {
                scan.cover(ConstructKind.HAS);
                // A checked class field name is embedded in HAS_FIELD;
                // only a computed Record key produces an operand op.
                scan.classConstruct = true;
                walkExpression(hasExpr.object(), module, scan, checkerScope);
                if (hasExpr.field() == null && hasExpr.key() != null)
                    walkExpression(hasExpr.key(), module, scan, checkerScope);
            }
            case AssignmentExpr assignmentExpr -> {
                scan.cover(ConstructKind.ASSIGNMENT);
                // The target's own member/index access is the write
                // position of the address chain (D14: MEMBER_WRITE/
                // INDEX_WRITE commit ops — never MEMBER_READ/INDEX_READ),
                // so it records no MEMBER_ACCESS/INDEX_ACCESS row; its
                // receiver and key sub-expressions are ordinary reads and
                // walk normally.
                walkWriteTarget(assignmentExpr.target(), module, scan, checkerScope);
                walkExpression(assignmentExpr.value(), module, scan, checkerScope);

                if (assignmentExpr.target() instanceof IdentifierExpr identifier) {
                    noteAdapterCreation(module, scan, checkerScope, identifier.name(),
                        assignmentExpr.value());
                }
            }
            case TemplateLiteralExpr templateLiteralExpr -> {
                scan.cover(ConstructKind.STRING_CONCAT_TEMPLATE);
                walkElements(templateLiteralExpr.parts(), module, scan, checkerScope);
            }
            case AwaitExpression awaitExpression -> {
                scan.cover(ConstructKind.AWAIT_ASYNC_CALL);
                scan.awaitsAsync = true;
                walkExpression(awaitExpression.callee(), module, scan, checkerScope);
            }
        }
    }

    private static void walkFunctionExpr(FunctionExpr functionExpr,
                                         CheckedModuleInput module, ModuleScan scan,
                                         SymbolTable checkerScope,
                                         boolean directlyInvoked) throws FactDefect {
        scan.cover(ConstructKind.FUNCTION_DECLARATION_EXPRESSION);
        if (functionExpr.isAsync()) {
            scan.declaresAsyncFunction = true;
        }
        if (!directlyInvoked) {
            scan.storedFunctionExpression = true;
        }
        scan.functionBodyDepth++;
        try {
            walkStatement(functionExpr.body(), module, scan, checkerScope);
        } finally {
            scan.functionBodyDepth--;
        }
    }

    private static void walkElements(List<ExpressionNode> elements, CheckedModuleInput module,
                                     ModuleScan scan, SymbolTable checkerScope)
            throws FactDefect {
        for (ExpressionNode element : elements) {
            walkExpression(element, module, scan, checkerScope);
        }
    }

    /** True iff the checked type carries a function type (arrays and
     *  nullables recurse). */
    private static boolean containsFunction(Type type) {
        if (type instanceof Type.Func) {
            return true;
        }
        if (type instanceof Type.Array array) {
            return containsFunction(array.element());
        }
        if (type instanceof Type.Nullable nullable) {
            return containsFunction(nullable.inner());
        }
        return false;
    }

    private static void noteAdapterCreation(CheckedModuleInput module, ModuleScan scan,
                                            SymbolTable checkerScope, String name,
                                            ExpressionNode source) throws FactDefect {
        if (source == null) return;
        Symbol symbol = checkerScope.resolve(name);
        if (!(symbol instanceof Symbol.VariableSymbol variable)
                || !(variable.type() instanceof Type.Func target)) {
            return;
        }
        Type sourceType = checkedType(module, source);
        if (sourceType instanceof Type.Func sourceFunc && !sourceFunc.equals(target)) {
            scan.adapterCreation = true;
        }
    }

    /**
     * Walks an assignment/delete target's sub-expressions without
     * recording a read row for the target's own member/index access: the
     * write position of the address chain (D14) produces the commit ops
     * ({@code MEMBER_WRITE}/{@code INDEX_WRITE},
     * {@code MEMBER_DELETE}/{@code INDEX_DELETE}), which are named by the
     * {@code ASSIGNMENT}/{@code DELETE} rows, never by the
     * {@code MEMBER_ACCESS}/{@code INDEX_ACCESS} read rows. The target's
     * receiver and key sub-expressions are ordinary reads and record
     * their own rows ({@code INDEX_ACCESS} for a chained receiver, etc.).
     * A bare identifier target is the same write position for a binding
     * cell: it produces the chain's {@code BINDING_STORE} commit (named by
     * the {@code ASSIGNMENT} row), never a {@code BINDING_LOAD}, so the
     * {@code IDENTIFIER} read row must not claim it — a module whose only
     * identifier occurrence is an assignment target has no identifier read
     * to cover.
     */
    private static void walkWriteTarget(ExpressionNode target, CheckedModuleInput module,
                                        ModuleScan scan, SymbolTable checkerScope)
            throws FactDefect {
        switch (target) {
            case MemberAccessExpr member -> {
                // The plan-time CLASSES arm: a class-field assignment or
                // delete lowers the FIELD_WRITE/FIELD_DELETE commit op.
                if (isClassReceiverType(checkedType(module, member.object()))) {
                    scan.classConstruct = true;
                }
                walkExpression(member.object(), module, scan, checkerScope);
            }
            case IndexExpr index -> {
                walkExpression(index.array(), module, scan, checkerScope);
                walkExpression(index.index(), module, scan, checkerScope);
            }
            case IdentifierExpr identifier -> {
                // The ASSIGNMENT/DELETE row owns the identifier write
                // position; no IDENTIFIER read row is produced for it.
            }
            default -> walkExpression(target, module, scan, checkerScope);
        }
    }

    /**
     * The closed class-receiver type predicate of the plan-time
     * {@code CLASSES} arm: a class type, or the cross-module nullable
     * class read shape the checker unwraps for member access
     * ({@code ?C} over a foreign identity). Every other type is not a
     * class receiver.
     */
    private static boolean isClassReceiverType(Type type) {
        return type instanceof Type.Class
            || (type instanceof Type.Nullable nullable
                && nullable.inner() instanceof Type.Class);
    }

    /**
     * The defensive checked-fact guard (F2/F3): a position the detector
     * classifies on must carry its checked type — a missing
     * {@code typeMap} entry or the internal checker sentinel
     * {@link Type.Error} is a producer defect (E6005), never a silent
     * under-claim and never a crash. Post-phase-3 success every checked
     * expression carries its type, so this guard never fires on valid
     * input.
     */
    private static boolean nullishOnly(Type type) {
        Type base = type instanceof Type.Nullable n ? n.inner() : type;
        return base instanceof Type.Null || base instanceof Type.Undefined;
    }

    private static Type checkedType(CheckedModuleInput module, ExpressionNode expression)
            throws FactDefect {
        Type type = module.checks().typeMap().get(expression);
        if (type == null || type == Type.Error.INSTANCE) {
            throw new FactDefect(module.moduleId(),
                "expression at " + expression.span().file() + ":"
                    + expression.span().startLine() + ":" + expression.span().startColumn()
                    + " has no usable checked type (missing checked facts / internal "
                    + "checker sentinel)");
        }
        return type;
    }

    // =========================================================================
    // E6005 through the failure contract registry
    // =========================================================================

    /** An internally inconsistent checked/interface fact (never a crash). */
    private static final class FactDefect extends Exception {
        private final ModuleId module;

        FactDefect(ModuleId module, String message) {
            super(message);
            this.module = Objects.requireNonNull(module, "module must not be null");
        }

        ModuleId module() {
            return module;
        }
    }

    private static RequirementManifestResult failedResult(CompilerInvocation invocation,
                                                          ModuleId module, String reason) {
        LoweringFailureDetail detail = new LoweringFailureDetail(module.path(),
            SemanticCapability.FOUNDATION_VALUES, MANIFEST_INTERNAL_ERROR_SENTINEL,
            invocation.semanticProfile(), LoweredModuleUnit.FORMAT_VERSION,
            "LoweringSupport " + MANIFEST_INTERNAL_ERROR_SENTINEL + " (" + reason + ")");
        return new RequirementManifestResult(null,
            List.of(FailureContractRegistry.e6005(detail)));
    }
}
