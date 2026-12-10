package deal.checker;

import deal.ast.*;
import deal.diagnostics.CompilerDiagnostic;
import deal.identity.CanonicalClassIdentity;
import deal.identity.CanonicalModuleIdentity;
import deal.types.Type;
import deal.types.Types;

import java.util.function.Function;

import java.util.*;
import deal.diagnostics.DiagnosticCode;

/**
 * Pass 1 of the type checker: name resolution.
 *
 * <p>Builds the hierarchical symbol table:
 * <ol>
 *   <li>Creates the module scope and seeds it with intrinsic bindings</li>
 *   <li>Processes imports, binding each alias to a {@link Symbol.ModuleSymbol}</li>
 *   <li>Hoists {@code class} declarations (name available anywhere in module)</li>
 *   <li>Hoists {@code function} declarations (name available anywhere in module)</li>
 *   <li>Walks statements in order, entering/exiting block scopes,
 *       defining {@code let} variables at their declaration point</li>
 * </ol>
 *
 * <p>Also produces a {@code scopeMap} mapping each scoped statement
 * (Block, FunctionDeclaration, ForOfStatement, TryStatement, and
 * FunctionExpr) to its {@link SymbolTable} scope, used by the TypeChecker
 * for scope-aware name resolution.</p>
 *
 * <p>Errors produced: E2001–E2008, E4006.</p>
 */
public final class NameResolver {

    private final String modulePath;
    private final ModuleResolver moduleResolver;

    /**
     * The module-path classification supplied by the module-identity
     * layer (E2's producer): checked module path &rarr; the canonical
     * public module identity, {@code null} for a module the layer
     * classified without one.  Every class type and ClassSymbol this
     * resolver builds obtains its {@link CanonicalClassIdentity}
     * exclusively from this function — never from dotted-path
     * reconstruction (descriptor-identity-propagation D1).
     */
    private final Function<String, CanonicalModuleIdentity> moduleClassification;

    private final SymbolTable root;
    private final List<CompilerDiagnostic> diagnostics = new ArrayList<>();

    private SymbolTable currentScope;

    /** Rechecking an annotation must not publish the same unresolved occurrence twice. */
    private final Set<deal.diagnostics.DiagnosticRange> unknownTypeOccurrences = new HashSet<>();

    /** Declaration evidence uses exact symbol identity, never a spelling lookup across scopes. */
    private final Map<Symbol, Span> declarationSpans = new IdentityHashMap<>();

    /** Maps scoped AST nodes to their symbol table scope. */
    private final Map<StatementNode, SymbolTable> scopeMap = new HashMap<>();

    /**
     * The exact AST declaration behind every class symbol this resolver
     * defined (module-level hoists and nested block declarations), keyed
     * by symbol identity. Imported classes and synthetic symbols have no
     * entry — their declarations live in another module or in declaration
     * metadata. The checker publishes the entry for an object literal's
     * construction declaration, so consumers select that declaration's
     * own artifact instead of re-resolving the (possibly shadowed)
     * lexical class name (ISSUE-0717 review 0007).
     */
    private final Map<Symbol.ClassSymbol, ClassDeclaration> classDeclarationNodes =
        new IdentityHashMap<>();

    private FunctionDeclaration fragmentScope;

    public enum FragmentMode { BODY, INFER_EXPRESSION, CONTEXTUAL_EXPRESSION }
    private FragmentMode fragmentMode;

    ReturnStatement fragmentExpression() {
        if (fragmentMode == FragmentMode.BODY || fragmentScope == null || fragmentScope.body() == null) return null;
        var statements = fragmentScope.body().statements();
        return statements.size() == 1 && statements.getFirst() instanceof ReturnStatement r ? r : null;
    }

    boolean inferFragmentExpression() { return fragmentMode == FragmentMode.INFER_EXPRESSION; }

    /** Loop nesting depth — used to validate break/continue (F8). */
    private int loopDepth = 0;

    private final Set<String> modulesInProgress;

    public NameResolver(String modulePath, ModuleResolver moduleResolver) {
        this(modulePath, moduleResolver, new HashSet<>());
    }

    public NameResolver(String modulePath, ModuleResolver moduleResolver,
                 Set<String> modulesInProgress) {
        this(modulePath, moduleResolver, modulesInProgress,
            standaloneClassification(modulePath));
    }

    /**
     * The module-identity-layer-seeded constructor: the production
     * orchestrator and identity-aware harnesses supply the compilation's
     * module-path classification so every class identity this resolver
     * assigns is the layer's own (descriptor-identity-propagation D1).
     * The two-argument constructor keeps the single-module standalone
     * adapter default for direct test callers.
     */
    public NameResolver(String modulePath, ModuleResolver moduleResolver,
                 Set<String> modulesInProgress,
                 Function<String, CanonicalModuleIdentity> moduleClassification) {
        this(modulePath, moduleResolver, modulesInProgress, moduleClassification, new SymbolTable());
    }

    private NameResolver(String modulePath, ModuleResolver moduleResolver,
                 Set<String> modulesInProgress,
                 Function<String, CanonicalModuleIdentity> moduleClassification, SymbolTable root) {
        this.modulePath = modulePath;
        this.moduleResolver = moduleResolver;
        this.moduleClassification = Objects.requireNonNull(
            moduleClassification, "moduleClassification must not be null");
        this.root = root;
        this.currentScope = root;
        this.modulesInProgress = modulesInProgress;
    }

    /**
     * The single-module standalone classification adapter (the
     * standalone-surface classification convention): the empty
     * module path is the intrinsic builtin Error module and the module
     * path itself is a project module whose configured root text is the
     * path — byte-identical to the pre-carriage
     * {@code @<modulePath>/<Name>} single-module shape.
     */
    private static Function<String, CanonicalModuleIdentity> standaloneClassification(
            String modulePath) {
        return deal.module.FrontendPreparation.isolatedIdentities(
            List.of(modulePath == null ? "" : modulePath));
    }

    /**
     * The intrinsic builtin {@code Error} synthesis pinned by E2's
     * identity layer: {@code CanonicalClassIdentity(BuiltinModule,
     * "Error")} — the only intrinsic class identity.  Never derived
     * from text.
     */
    public static CanonicalClassIdentity intrinsicErrorIdentity() {
        return new CanonicalClassIdentity(
            CanonicalModuleIdentity.BuiltinModule.INSTANCE, "Error");
    }

    /**
     * The canonical public module identity of the module being resolved
     * (the classification of {@link #modulePath}), or {@code null} for a
     * module the layer classified without one.
     */
    public CanonicalModuleIdentity moduleIdentity() {
        return moduleClassification.apply(modulePath);
    }

    /**
     * Builds the canonical class identity for a class declared in the
     * module with the given wiring path, exclusively through the
     * module-identity layer's classification.  A module without a public
     * identity fails closed here (the pinned invariant violation — the
     * E2010 declaration gate fires before this for published projects).
     */
    private CanonicalClassIdentity classIdentityFor(String wiringPath,
                                                    String className) {
        String mp = wiringPath == null ? "" : wiringPath;
        CanonicalModuleIdentity moduleIdentity = moduleClassification.apply(mp);
        if (moduleIdentity == null) {
            throw new IllegalStateException(
                "no canonical public module identity for module path '" + mp
                    + "': a class there can never carry an identity "
                    + "(internal invariant violation — the identity "
                    + "representability gate precedes class typing)");
        }
        return new CanonicalClassIdentity(moduleIdentity, className);
    }

    /** A Class type carrying the layer-resolved identity and the
     * defining provider module (the declaring module's own wiring key). */
    private Type.Class classTypeFor(String name, String wiringPath) {
        return Types.classType(name, classIdentityFor(wiringPath, name),
            Types.providerModule(wiringPath));
    }

    /** The intrinsic Error class type (E2's synthesis). */
    private Type.Class errorClassType() {
        return Types.classType("Error", intrinsicErrorIdentity());
    }

    // =======================================================================
    // Public API
    // =======================================================================

    /**
     * Runs name resolution on a program and returns the populated symbol table.
     */
    public SymbolTable resolve(ProgramNode program) {
        return resolve(program, null, FragmentMode.BODY);
    }

    /** A fragment's synthetic function owns a body scope, not a lexical name. */
    public SymbolTable resolve(ProgramNode program, FunctionDeclaration fragmentScope, FragmentMode fragmentMode) {
        this.fragmentScope = fragmentScope;
        this.fragmentMode = fragmentMode;
        seedIntrinsics();
        processImports(program);
        hoistClassDeclarations(program);
        hoistFunctionDeclarations(program);
        walkStatements(program.statements());
        return root;
    }

    /** Resolve only the synthetic function against a previously checked module scope. */
    public static NameResolver resolveFragment(String module, ModuleResolver resolver,
            Function<String,CanonicalModuleIdentity> identities, CheckResult base,
            FunctionDeclaration wrapper, FragmentMode mode) {
        if (!base.symbolTable().frozenModuleScope()) throw new IllegalArgumentException("Expected frozen module scope");
        var names = new NameResolver(module, resolver, new HashSet<>(), identities, base.symbolTable());
        names.fragmentScope = wrapper;
        names.fragmentMode = mode;
        base.selections().declarations().forEach((node,symbol) -> {
            if (node instanceof ClassDeclaration cls && symbol instanceof Symbol.ClassSymbol cs)
                names.classDeclarationNodes.put(cs, cls);
        });
        names.walkStatement(wrapper);
        return names;
    }

    /**
     * Returns the scope map: scoped statement → its SymbolTable.
     * Used by TypeChecker for scope-aware name resolution.
     */
    public Map<StatementNode, SymbolTable> scopeMap() {
        return scopeMap;
    }

    /**
     * Positions the resolver's scope pointer for Pass-2 type
     * resolution: the type checker walks statement scopes during
     * checking and keeps this pointer in sync with its own
     * {@code currentScope}, so {@link #resolveTypeNode} resolves
     * nested class names against the scope that lexically contains the
     * resolved annotation (a class declared inside a function body
     * resolves there, never against the stale module root).
     */
    public void setCurrentScope(SymbolTable scope) {
        this.currentScope = scope;
    }

    public List<CompilerDiagnostic> diagnostics() {
        return diagnostics;
    }

    // =======================================================================
    // Intrinsics
    // =======================================================================

    private void seedIntrinsics() {
        Span synth = Span.synthetic(modulePath);

        BuiltinErrorDeclaration builtinError =
            BuiltinErrorDeclaration.synthesized(synth);
        List<ClassField> errorFields = new ArrayList<>();
        for (BuiltinErrorDeclaration.Field field : builtinError.fields()) {
            errorFields.add(field.declaration());
        }
        root.define("String", new Symbol.IntrinsicSymbol("String",
            new Type.Func(List.of(Type.Number.INSTANCE), Type.String.INSTANCE),
            (call, args, ctx) -> Type.String.INSTANCE));
        root.define("Number", new Symbol.IntrinsicSymbol("Number",
            new Type.Func(List.of(Type.String.INSTANCE), Type.Number.INSTANCE),
            (call, args, ctx) -> Type.Number.INSTANCE));
        root.define("Error", new Symbol.ClassSymbol("Error", errorFields, "",
            builtinError.identity()));
    }

    // =======================================================================
    // Imports
    // =======================================================================

    private void processImports(ProgramNode program) {
        for (StatementNode stmt : program.statements()) {
            if (stmt instanceof ImportDeclaration imp) {
                processImport(imp);
            }
        }
    }

    private void processImport(ImportDeclaration imp) {
        int before=diagnostics.size();
        resolveImport(imp);
        markInvalid(imp,before);
    }

    private void resolveImport(ImportDeclaration imp) {
        String alias = imp.alias();
        String path = imp.modulePath();

        // Check for $ in import alias (E2008)
        checkNoDollar(alias, imp.span());

        // F2: Circular import detection — check if the IMPORTED module
        // is already being resolved (not the importing module). Every
        // import cycle is a compile-time error (v1.4); the
        // orchestrator's phase-2 complete-graph admission owns the
        // production rejection, and this recursion guard keeps the
        // frontend entrypoints fail-closed when a resolver recurses.
        if (modulesInProgress.contains(path)) {
            error(DiagnosticCode.E2005, "Circular import: '" + path + "'",
                imp.span());
            return;
        }

        try {
            // F2: Track the IMPORTED module, not the importing module.
            modulesInProgress.add(path);
            Map<String, Type> exports = moduleResolver.resolveModule(
                path, modulePath, modulesInProgress);
            Map<String, Symbol.ClassSymbol> importedClasses =
                moduleResolver.resolveModuleClassSymbols(
                    path, modulePath, modulesInProgress);
            Map<String, Symbol.FunctionSymbol> importedFunctions =
                moduleResolver.resolveModuleFunctionSymbols(
                    path, modulePath, modulesInProgress);
            root.define(alias, new Symbol.ModuleSymbol(alias, exports, imp.span(),
                importedClasses, importedFunctions));
            selectedDeclarations.put(imp,root.resolveLocal(alias));
        } catch (ModuleResolver.ModuleNotFoundException e) {
            error(DiagnosticCode.E2003, "Module not found: '" + path + "'", imp.span());
        } finally {
            modulesInProgress.remove(path);
        }
    }

    // =======================================================================
    // Hoisting
    // =======================================================================

    private void hoistClassDeclarations(ProgramNode program) {
        for (StatementNode stmt : program.statements()) {
            if (stmt instanceof ClassDeclaration cd) {
                hoistClass(cd);
            } else if (stmt instanceof ExportDeclaration exp
                    && exp.declaration() instanceof ClassDeclaration cd) {
                hoistClass(cd);
            }
        }
    }

    private void hoistClass(ClassDeclaration cd) {
        int before=diagnostics.size();
        declareClass(cd);
        markInvalid(cd,before);
    }

    private void declareClass(ClassDeclaration cd) {
        String name = cd.name();

        // Check for $ in class name (E2008)
        checkNoDollar(name, cd.span());

        // Check for user-declared class Error (E4006)
        if (name.equals("Error")) {
            error(DiagnosticCode.E4006, "Cannot declare class 'Error': 'Error' is a built-in type", cd.span());
            return;
        }

        if (root.containsLocally(name)) {
            if (shadowsImport(name, cd.span())) {
                return;
            } else {
                redeclaration(name, cd.span(), root);
                return;
            }
        }
        Symbol.ClassSymbol classSymbol = new Symbol.ClassSymbol(name, cd.fields(),
            modulePath, classIdentityFor(modulePath, name), cd.span().range());
        classDeclarationNodes.put(classSymbol, cd);
        define(root, name, classSymbol, cd.span());
        selectedDeclarations.put(cd,classSymbol);

        Map<String, ClassField> fieldsByName = new java.util.LinkedHashMap<>();
        for (ClassField cf : cd.fields()) {
            checkPropertyName(cf.name(), cf.span());
            ClassField previous = fieldsByName.putIfAbsent(cf.name(), cf);
            if (previous != null) {
                diagnostics.add(CompilerDiagnostic.error(DiagnosticCode.E2002,
                        "Redeclaration of field '" + cf.name() + "'", cf.span())
                        .withFacts(new deal.diagnostics.DiagnosticFacts("declaration.duplicate-field", "declare.field",
                                "unique field name in " + cd.name(), cf.name(), List.of("Choose which declaration is intended.")))
                        .withNote("Previous field declaration", previous.span().range()));
            }
        }

    }

    private void hoistFunctionDeclarations(ProgramNode program) {
        for (StatementNode stmt : program.statements()) {
            if (stmt instanceof FunctionDeclaration fd) {
                if(fd != fragmentScope) hoistFunction(fd);
            } else if (stmt instanceof ExportDeclaration exp
                    && exp.declaration() instanceof FunctionDeclaration fd) {
                hoistFunction(fd);
            }
        }
    }

    private void hoistFunction(FunctionDeclaration fd) {
        int before=diagnostics.size();
        declareFunction(fd);
        markInvalid(fd,before);
    }

    private void declareFunction(FunctionDeclaration fd) {
        String name = fd.name();

        // Declaration files obey the same user-identifier rules as source modules.
        checkNoDollar(name, fd.span());

        if (root.containsLocally(name)) {
            if (shadowsImport(name, fd.span())) {
                return;
            } else {
                redeclaration(name, fd.span(), root);
                return;
            }
        }

        Type funcType = resolveResultTypeNode(fd.returnType());
        List<Type> paramTypes = new ArrayList<>();
        for (Parameter p : fd.params()) {
            paramTypes.add(resolveTypeNode(p.type()));
        }

        Type.Func ft = new Type.Func(paramTypes, funcType, fd.isAsync());
        define(root, name, new Symbol.FunctionSymbol(name, ft, fd, modulePath), fd.span());
        selectedDeclarations.put(fd,root.resolveLocal(name));
    }

    /**
     * Checks whether the existing symbol at root with the given name is a
     * ModuleSymbol (import).
     *
     * <p>F7 fix: Compares source positions to distinguish E2006 from E2007.
     * <ul>
     *   <li>If the declaration came BEFORE the import in source order,
     *       the import should have been rejected with E2006. The import
     *       was processed first (before hoisting), so we correct this by
     *       emitting E2006 at the import's span and removing the import.</li>
     *   <li>If the declaration came AFTER the import, emit E2007.</li>
     * </ul>
     *
     */
    private boolean shadowsImport(String name, Span declSpan) {
        Symbol existing = root.resolveLocal(name);
        if (existing instanceof Symbol.ModuleSymbol ms) {
            if (ms.importSpan() != null
                    && spanIsBefore(declSpan, ms.importSpan())) {
                // F7: Declaration came first in source order.
                // The import was processed before hoisting, so it didn't see
                // the declaration.  The real error is the import, not the
                // declaration.  Emit E2006 and remove the import so the
                // declaration can be used.
                diagnostics.add(CompilerDiagnostic.error(DiagnosticCode.E2006,
                        "Import '" + name + "' shadows module-level declaration", ms.importSpan())
                        .withFacts(new deal.diagnostics.DiagnosticFacts("name.import-shadows-declaration", "import.bind",
                                "distinct module-level binding", name, List.of("Choose a nonconflicting import alias.")))
                        .withNote("Shadowed module-level declaration", declSpan.range()));
                root.remove(name);
                return false; // allow the declaration to be added below
            }
            // Declaration came after import → E2007
            CompilerDiagnostic diagnostic = CompilerDiagnostic.error(DiagnosticCode.E2007,
                    "Module-level declaration '" + name + "' shadows import", declSpan)
                    .withFacts(new deal.diagnostics.DiagnosticFacts("name.declaration-shadows-import", "declare.binding",
                            "distinct module-level binding", name, List.of("Choose a nonconflicting declaration name or import alias.")));
            if (ms.importSpan() != null) diagnostic = diagnostic.withNote("Shadowed import", ms.importSpan().range());
            diagnostics.add(diagnostic);
            return true;
        }
        return false;
    }

    /** Returns true if span a comes strictly before span b in source order. */
    private static boolean spanIsBefore(Span a, Span b) {
        if (a.startLine() < b.startLine()) return true;
        if (a.startLine() > b.startLine()) return false;
        return a.startColumn() < b.startColumn();
    }

    // =======================================================================
    // Statement walking
    // =======================================================================

    private void walkStatements(List<StatementNode> statements) {
        for (StatementNode stmt : statements) {
            walkStatement(stmt);
        }
    }

    private void walkStatement(StatementNode stmt) {
        int before=diagnostics.size();
        resolveStatement(stmt);
        markInvalid(stmt,before);
    }

    private void resolveStatement(StatementNode stmt) {
        switch (stmt) {
            case VariableDeclaration vd -> walkVarDecl(vd);
            case FunctionDeclaration fd  -> walkFuncDecl(fd);
            case ClassDeclaration cd     -> walkClassDecl(cd);
            case Block b                 -> walkBlock(b);
            case IfStatement is          -> walkIf(is);
            case WhileStatement ws       -> walkWhile(ws);
            case ForStatement loop       -> walkFor(loop);

            case ForOfStatement fos      -> walkForOf(fos);
            case TryStatement ts         -> walkTry(ts);
            case ImportDeclaration id    -> { /* already processed */ }
            case ExportDeclaration ed    -> walkStatement(ed.declaration());
            case BreakStatement bs       -> walkBreak(bs);
            case ContinueStatement cs    -> walkContinue(cs);
            // F1: Walk expressions in these contexts to find FunctionExpr nodes
            case ReturnStatement rs      -> rs.expr().ifPresent(this::walkExpression);
            case ExpressionStatement es  -> walkExpression(es.expr());
            case DeleteStatement ds      -> walkExpression(ds.target());
            case ThrowStatement ts2      -> walkExpression(ts2.expr());
            default                      -> { /* no declarations */ }
        }
    }

    // =======================================================================
    // F1: Expression walking — finds FunctionExpr nodes for Pass 1
    // =======================================================================

    /**
     * Recursively walk an expression tree to find and process any
     * {@link FunctionExpr} nodes.  This ensures that let-declarations
     * inside function expression bodies are resolved during Pass 1
     * and visible during Pass 2.
     */
    private void walkExpression(ExpressionNode expr) {
        if(expr==null)return;
        int before=diagnostics.size();
        resolveExpression(expr);
        markInvalid(expr,before);
    }

    private void resolveExpression(ExpressionNode expr) {
        if (expr == null) return;
        switch (expr) {
            case OptionalGuardExpr guard -> walkExpression(guard.value());
            case OptionalChainExpr chain -> walkExpression(chain.expression());
            case FunctionExpr fe -> walkFunctionExpr(fe);
            case ConditionalExpr conditional -> {
                walkExpression(conditional.condition());
                walkExpression(conditional.consequent());
                walkExpression(conditional.alternate());
            }
            case BinaryExpr bin -> {
                walkExpression(bin.left());
                walkExpression(bin.right());
            }
            case UnaryExpr un -> walkExpression(un.expr());
            case AssertionExpr assertion -> { walkExpression(assertion.value()); resolveTypeNode(assertion.target()); }
            case InstanceofExpr test -> { walkExpression(test.value()); resolveTypeNode(test.target()); }
            case CallExpr call -> {
                walkExpression(call.callee());
                for (ExpressionNode arg : call.args()) {
                    walkExpression(arg);
                }
            }
            case MemberAccessExpr mae -> walkExpression(mae.object());
            case IndexExpr idx -> {
                walkExpression(idx.array());
                walkExpression(idx.index());
            }
            case ArrayLiteralExpr arr -> {
                for (ExpressionNode elem : arr.elements()) {
                    walkExpression(elem);
                }
            }
            case ObjectLiteralExpr obj -> {
                for (Property prop : obj.properties()) {
                    if (prop.key() != null) walkExpression(prop.key());
                    walkExpression(prop.value());
                }
            }
            case HasExpr has -> { walkExpression(has.object()); walkExpression(has.key()); }
            case AssignmentExpr assign -> {
                walkExpression(assign.target());
                walkExpression(assign.value());
            }
            case TemplateLiteralExpr tl -> {
                for (ExpressionNode part : tl.parts()) {
                    walkExpression(part);
                }
            }
            case AwaitExpression await -> walkExpression(await.callee());
            default -> { /* leaf expression — no nested FunctionExpr possible */ }
        }
    }

    private void walkVarDecl(VariableDeclaration vd) {
        String name = vd.name();

        // Check for $ in let-variable name (E2008)
        checkNoDollar(name, vd.span());

        Type type = vd.typeAnnotation().map(this::resolveTypeNode).orElse(null);
        Symbol.ClassSymbol declaredClass =
            vd.typeAnnotation().map(this::declaredClassSymbolOf).orElse(null);
        if (currentScope.containsLocally(name)) {
            if (currentScope == root && shadowsImport(name, vd.span())) {
                return;
            } else {
                redeclaration(name, vd.span(), currentScope);
                return;
            }
        }
        if (vd.initializer() instanceof FunctionExpr fe) {
            Type bindingType = type != null ? type : new Type.Func(
                fe.params().stream().map(p -> resolveTypeNode(p.type())).toList(),
                resolveResultTypeNode(fe.returnType()), fe.isAsync());
            define(currentScope, name, new Symbol.VariableSymbol(name, bindingType, false,
                declaredClass, vd.typeAnnotation().orElse(null), vd.isConst(), vd.span().range()), vd.span());
            selectedDeclarations.put(vd,currentScope.resolveLocal(name));
            walkExpression(fe);
        } else {
            walkExpression(vd.initializer());
            define(currentScope, name, new Symbol.VariableSymbol(name, type, false,
                declaredClass, vd.typeAnnotation().orElse(null), vd.isConst(), vd.span().range()), vd.span());
            selectedDeclarations.put(vd,currentScope.resolveLocal(name));
        }
    }

    /**
     * The local or imported class declaration a type annotation names, or
     * {@code null} when the annotation does not pin one (primitives,
     * function types, unresolvable surfaces). The pin travels on the
     * declared variable so the assignment gate can tell two same-named
     * class declarations apart (ISSUE-0717 defect snippet 47) and the
     * exact receiver resolution can select the declaring provider of a
     * qualified annotation (ISSUE-0809): a bare name resolves its local
     * symbol, a qualified name the alias's own declared class symbol, and
     * nullable/array wrappers recurse to their inner class leaf.
     */
    public Symbol.ClassSymbol declaredClassSymbolOf(TypeNode tn) {
        return classSymbolInScope(currentScope, tn);
    }

    /**
     * The exact AST declaration a class symbol this resolver defined was
     * built from, or {@code null} for imported and synthetic class
     * symbols (whose declarations are not in this module's AST). Keyed by
     * symbol identity: two same-named declarations of one module stay
     * distinct symbols and distinct nodes.
     */
    public ClassDeclaration classDeclarationNode(Symbol.ClassSymbol cs) {
        return classDeclarationNodes.get(cs);
    }

    /**
     * Walk a class declaration in statement context.
     * At module scope, classes are already hoisted.
     * Inside a function or block, we must add them to the current scope.
     */
    private void walkClassDecl(ClassDeclaration cd) {
        String name = cd.name();

        // Check for $ in nested class name (E2008)
        checkNoDollar(name, cd.span());

        // Check for user-declared class Error in nested context (E4006)
        if (name.equals("Error")) {
            error(DiagnosticCode.E4006, "Cannot declare class 'Error': 'Error' is a built-in type", cd.span());
            return;
        }

        // Class fields declare names and structural type annotations only.
        for (ClassField cf : cd.fields()) {
            checkPropertyName(cf.name(), cf.span());
            rejectVoidDataAnnotation(cf.type());
        }

        if (!currentScope.containsLocally(name)) {
            // Not already hoisted (nested class inside a function/block).
            // ISSUE-0717 (defect snippet 47): a nested class may shadow an
            // enclosing class of the same name (the JS scope-local
            // predeclare/assign shape and the declaration-keyed plans rely
            // on it); the two declarations stay distinct symbols. The
            // cross-declaration value assignment is rejected at the
            // assignment gate (E3019), never the declaration.
            Symbol.ClassSymbol classSymbol = new Symbol.ClassSymbol(name,
                cd.fields(), modulePath, classIdentityFor(modulePath, name), cd.span().range());
            classDeclarationNodes.put(classSymbol, cd);
            define(currentScope, name, classSymbol, cd.span());
            selectedDeclarations.put(cd,classSymbol);
        }
    }

    /**
     * Walk a function expression body for Pass 1 name resolution.
     * Defines parameters in a new scope, records the scope in scopeMap,
     * and recurses into the body.
     */
    private void walkFunctionExpr(FunctionExpr fe) {
        SymbolTable saved = currentScope;
        currentScope = currentScope.enterScope();

        // F1: Record the scope so Pass 2 can reuse it
        scopeMap.put(fe.body(), currentScope);

        bindParameters(fe.params());

        // DEAL v1.2: function expressions have no rest parameters.

        // F1: Use walkStatement(fe.body()) so the Block's scope is also recorded
        walkStatement(fe.body());
        currentScope = saved;
    }

    private void walkFuncDecl(FunctionDeclaration fd) {
        // Module functions were validated and hoisted; nested declarations
        // must validate their own name and cannot silently reuse a local.
        if (currentScope != root) {
            checkNoDollar(fd.name(), fd.span());
            if (currentScope.containsLocally(fd.name())) {
                redeclaration(fd.name(), fd.span(), currentScope);
            }
        }
        if (fd == fragmentScope || !currentScope.containsLocally(fd.name())) {
            Type funcType = resolveResultTypeNode(fd.returnType());
            List<Type> paramTypes = new ArrayList<>();
            for (Parameter p : fd.params()) {
                paramTypes.add(resolveTypeNode(p.type()));
            }

            Type.Func ft = new Type.Func(paramTypes, funcType, fd.isAsync());
            var symbol = new Symbol.FunctionSymbol(fd.name(), ft, fd, modulePath);
            if (fd == fragmentScope) selectedDeclarations.put(fd, symbol);
            else {
                define(currentScope, fd.name(), symbol, fd.span());
                selectedDeclarations.put(fd,currentScope.resolveLocal(fd.name()));
            }
        }

        SymbolTable saved = currentScope;
        currentScope = currentScope.enterScope();
        scopeMap.put(fd, currentScope);

        bindParameters(fd.params());

        // DEAL v1.2: function declarations have no rest parameters.

        walkStatement(fd.body());
        currentScope = saved;
    }

    /**
     * Defines one function's parameters in the current scope: the E2008
     * dollar check and the E2002 duplicate-name rejection in declaration
     * order, then the parameter symbol.
     */
    private void bindParameters(List<Parameter> params) {
        Map<String, Parameter> parametersByName = new java.util.LinkedHashMap<>();
        for (Parameter p : params) {
            String name = p.name();

            // Check for $ in parameter name (E2008)
            checkNoDollar(name, p.span());

            Parameter previous = parametersByName.putIfAbsent(name, p);
            if (previous != null) {
                diagnostics.add(CompilerDiagnostic.error(DiagnosticCode.E2002,
                        "Duplicate parameter '" + name + "'", p.span())
                        .withFacts(new deal.diagnostics.DiagnosticFacts("declaration.duplicate-parameter", "declare.parameter",
                                "unique parameter name", name, List.of("Choose distinct parameter names.")))
                        .withNote("Previous parameter declaration", previous.span().range()));
                continue;
            }
            Type paramType = resolveTypeNode(p.type());
            define(currentScope, name, new Symbol.VariableSymbol(name, paramType,
                true, declaredClassSymbolOf(p.type()), p.type(), false, p.span().range()), p.span());
            selectedDeclarations.put(p,currentScope.resolveLocal(name));
        }
    }

    private void walkBlock(Block block) {
        SymbolTable saved = currentScope;
        currentScope = currentScope.enterScope();
        scopeMap.put(block, currentScope);
        walkStatements(block.statements());
        currentScope = saved;
    }

    private void walkIf(IfStatement is) {
        // F1: Walk condition expression to find FunctionExpr nodes
        walkExpression(is.condition());
        walkBlock(is.thenBlock());
        is.elseBranch().ifPresent(eb -> {
            switch (eb) {
                case Either.Left<IfStatement, Block> left -> walkIf(left.value());
                case Either.Right<IfStatement, Block> right -> walkBlock(right.value());
            }
        });
    }

    private void walkFor(ForStatement loop) {
        SymbolTable saved = currentScope;
        currentScope = currentScope.enterScope();
        scopeMap.put(loop, currentScope);
        if (loop.initializer() != null) walkStatement(loop.initializer());
        walkExpression(loop.condition());
        walkExpression(loop.update());
        loopDepth++;
        walkBlock(loop.body());
        loopDepth--;
        currentScope = saved;
    }

    private void walkWhile(WhileStatement ws) {
        // F1: Walk condition expression
        walkExpression(ws.condition());
        loopDepth++;
        walkBlock(ws.body());
        loopDepth--;
    }


    /**
     * D13: Walk a for-of statement.
     * The iterable expression and var type are resolved in the PARENT scope.
     * The loop variable is defined in a new child scope.
     * The body Block creates its own scope via walkBlock().
     * ForOfStatement is NOT added to scopeMap — only the body Block.
     */
    private void walkForOf(ForOfStatement fos) {
        // Walk iterable expression in PARENT scope (before scope entry)
        walkExpression(fos.iterable());
        // Resolve var type in PARENT scope
        Type varType = fos.varType() == null ? null : resolveTypeNode(fos.varType());
        Symbol.ClassSymbol varDeclaredClass = fos.varType() == null ? null : declaredClassSymbolOf(fos.varType());

        // Check for $ in for-of loop variable name (E2008)
        checkNoDollar(fos.varName(), fos.span());

        // Enter new scope for loop variable and body
        SymbolTable saved = currentScope;
        currentScope = currentScope.enterScope();
        // NOTE: ForOfStatement is NOT added to scopeMap.
        // Only the body Block gets a scopeMap entry via walkBlock().

        // Define the loop variable in the new scope
        currentScope.define(fos.varName(),
            new Symbol.VariableSymbol(fos.varName(), varType, false,
                varDeclaredClass, fos.varType(), fos.isConst(), fos.span().range()));
        selectedDeclarations.put(fos,currentScope.resolveLocal(fos.varName()));

        loopDepth++;
        walkBlock(fos.body()); // Creates block scope, records in scopeMap
        loopDepth--;
        currentScope = saved;
    }

    private void walkTry(TryStatement ts) {
        walkBlock(ts.tryBlock());

        // A catch identifier declares a local Error variable, so it is a
        // user declaration under the $ prohibition (E2008). The diagnostic
        // anchors on the identifier's own span, not the whole statement.
        checkNoDollar(ts.catchVar(), ts.catchVarSpan());

        SymbolTable saved = currentScope;
        currentScope = currentScope.enterScope();
        scopeMap.put(ts, currentScope);
        currentScope.define(ts.catchVar(),
            new Symbol.VariableSymbol(ts.catchVar(),
                Type.Unknown.INSTANCE, true, null, null, false, ts.catchVarSpan().range()));
        selectedDeclarations.put(ts,currentScope.resolveLocal(ts.catchVar()));
        walkBlock(ts.catchBlock());
        currentScope = saved;
    }

    // F8: Validate break/continue inside loops
    private void walkBreak(BreakStatement bs) {
        if (loopDepth == 0) {
            error(DiagnosticCode.E2000, "'break' must be inside a loop", bs.span());
        }
    }

    private void walkContinue(ContinueStatement cs) {
        if (loopDepth == 0) {
            error(DiagnosticCode.E2000, "'continue' must be inside a loop", cs.span());
        }
    }

    // =======================================================================
    // $ prohibition helper
    // =======================================================================

    /**
     * Validates that a user-declared identifier does not contain '$'.
     * Emits E2008 if it does.
     */
    private void checkNoDollar(String name, Span span) {
        if (java.util.Set.of("Record", "Promise", "Error", "Object", "Array", "String", "JSON", "Number", "Math", "Date", "console", "undefined", "switch", "enum",
                "case", "default", "const", "var", "new", "this", "super", "extends",
                "implements", "interface", "package", "private", "protected", "public",
                "static", "yield", "with", "debugger", "do", "finally", "in", "instanceof",
                "typeof", "void", "eval", "arguments").contains(name)) {
            error(DiagnosticCode.E2008, "Reserved binding identifier '" + name + "'", span);
        }
        checkPropertyName(name, span);
    }

    private final Set<deal.ast.FunctionType> validatedFunctionTypeParameters =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    private void validateFunctionTypeParameters(deal.ast.FunctionType function) {
        if (!validatedFunctionTypeParameters.add(function)) return;
        Map<String, FunctionTypeParam> byName = new java.util.LinkedHashMap<>();
        for (FunctionTypeParam parameter : function.params()) {
            checkNoDollar(parameter.name(), parameter.span());
            FunctionTypeParam previous = byName.putIfAbsent(parameter.name(), parameter);
            if (previous != null) {
                diagnostics.add(CompilerDiagnostic.error(DiagnosticCode.E2002,
                        "Duplicate parameter '" + parameter.name() + "'", parameter.span())
                    .withFacts(new deal.diagnostics.DiagnosticFacts("declaration.duplicate-parameter", "declare.parameter",
                        "unique parameter name", parameter.name(), List.of("Choose distinct parameter names.")))
                    .withNote("Previous parameter declaration", previous.span().range()));
            }
        }
    }

    private void checkPropertyName(String name, Span span) {
        if (name.indexOf('$') >= 0) {
            error(DiagnosticCode.E2008, "Identifier '" + name + "' must not contain '$'", span);
        }
    }

    // =======================================================================
    // Type resolution from TypeNode
    // =======================================================================

    /**
     * Resolves an AST {@link TypeNode} to an internal {@link Type}
     * against the resolver's current lexical scope.
     */
    private void rejectVoidDataAnnotation(TypeNode node) {
        switch (node) {
            case NamedType named -> {
                if (named.name().equals("void") || named.name().equals("never")) error(DiagnosticCode.E3005,
                    named.name() + " is allowed only in function result positions", named.span());
            }
            case deal.ast.ArrayType array -> rejectVoidDataAnnotation(array.elementType());
            case deal.ast.NullableType nullable -> rejectVoidDataAnnotation(nullable.innerType());
            case deal.ast.FunctionType function -> {
                validateFunctionTypeParameters(function);
                for (FunctionTypeParam parameter : function.params()) rejectVoidDataAnnotation(parameter.type());
                if (!(function.returnType() instanceof NamedType named && (named.name().equals("void") || named.name().equals("never"))))
                    rejectVoidDataAnnotation(function.returnType());
            }
            case QualifiedType ignored -> {}
        }
    }

    public Type resolveResultTypeNode(TypeNode tn) {
        if (tn instanceof NamedType named && named.name().equals("void")) return Type.Void.INSTANCE;
        if (tn instanceof NamedType named && named.name().equals("never")) return Type.Never.INSTANCE;
        return resolveTypeNode(tn);
    }

    final Set<Object> invalid = Collections.newSetFromMap(new IdentityHashMap<>());

    private void markInvalid(Object owner, int before) {
        for(int i=before;i<diagnostics.size();i++)if(diagnostics.get(i).severity().equals("error")) {
            invalid.add(owner);
            break;
        }
    }

    final Map<Object,Symbol> selectedDeclarations = new IdentityHashMap<>();
    final Map<TypeNode,Type> selectedAnnotations = new IdentityHashMap<>();
    final Map<TypeNode,Symbol> selectedTypes = new IdentityHashMap<>();
    final Map<QualifiedType,Symbol.ModuleSymbol> selectedNamespaces = new IdentityHashMap<>();

    public Type resolveTypeNode(TypeNode tn) {
        if (tn == null) return Type.Error.INSTANCE; // Contextual expression parameter; resolved by the checker.
        int before=diagnostics.size();
        Type resolved = switch (tn) {
            case NamedType nt -> {
                if (nt.name().equals("void") || nt.name().equals("never")) {
                    error(DiagnosticCode.E3005, nt.name() + " is allowed only in function result positions", nt.span());
                    yield Type.Error.INSTANCE;
                }
                yield resolveNamedType(nt);
            }
            case QualifiedType qt -> resolveQualifiedType(qt);
            case deal.ast.ArrayType at -> {
                Type elem = resolveTypeNode(at.elementType());
                if (elem == Type.Error.INSTANCE) yield Type.Error.INSTANCE;
                yield new Type.Array(elem, at.readonly());
            }
            case deal.ast.NullableType nt -> {
                // Check the surface union before unknown absorbs its nullish members.
                for (TypeNode nested = nt.innerType(); nested instanceof deal.ast.NullableType n;
                        nested = n.innerType()) {
                    if (n.undefinedMember() == nt.undefinedMember()) {
                        error(DiagnosticCode.E3005, "Invalid nullable type: Duplicate nullish member", tn.span());
                        yield Type.Error.INSTANCE;
                    }
                }
                Type inner = resolveTypeNode(nt.innerType());
                if (inner == Type.Error.INSTANCE) yield Type.Error.INSTANCE;
                try {
                    yield Types.withNullish(inner, nt.undefinedMember(), true);
                } catch (IllegalArgumentException e) {
                    error(DiagnosticCode.E3005, "Invalid nullable type: " + e.getMessage(), tn.span());
                    yield Type.Error.INSTANCE;
                }
            }
            case deal.ast.FunctionType ft -> {
                List<Type> paramTypes = new ArrayList<>();
                validateFunctionTypeParameters(ft);
                for (FunctionTypeParam p : ft.params()) {
                    Type pt = resolveTypeNode(p.type());
                    if (pt == Type.Error.INSTANCE) yield Type.Error.INSTANCE;
                    paramTypes.add(pt);
                }
                Type ret = resolveResultTypeNode(ft.returnType());
                if (ret == Type.Error.INSTANCE) yield Type.Error.INSTANCE;
                yield new Type.Func(paramTypes, ret, ft.isAsync());
            }
        };
        if(resolved==Type.Error.INSTANCE)invalid.add(tn);
        markInvalid(tn,before);
        selectedAnnotations.put(tn,resolved);
        return resolved;
    }

    /**
     * Resolves a qualified type reference like {@code ModuleAlias.ClassName}.
     * Looks up the module alias in scope, then the class in that module's exports.
     */
    private Type resolveQualifiedType(QualifiedType qt) {
        Symbol sym = currentScope.resolve(qt.moduleName());
        if (!(sym instanceof Symbol.ModuleSymbol ms)) {
            error(DiagnosticCode.E3004, "Unknown module '" + qt.moduleName() + "'", qt.span());
            return Type.Error.INSTANCE;
        }
        selectedNamespaces.put(qt, ms);
        Symbol selected = ms.classSymbols().get(qt.typeName());
        if (selected != null) selectedTypes.put(qt, selected);
        Type exportType = ms.exports().get(qt.typeName());
        if (exportType == null) {
            diagnostics.add(MissingExportDiagnostic.create(ms, qt.typeName(), "module.type", qt.span()));
            return Type.Error.INSTANCE;
        }
        return exportType;
    }

    private Type resolveNamedType(NamedType nt) {
        String name = nt.name();
        return switch (name) {
            case "null"      -> Type.Null.INSTANCE;
            case "boolean"   -> Type.Boolean.INSTANCE;
            case "number"    -> Type.Number.INSTANCE;
            case "string"    -> Type.String.INSTANCE;
            case "Record<string, unknown>" -> Type.Table.INSTANCE;
            case "Record<string, string>" -> Type.Table.STRING;
            case "undefined" -> Type.Undefined.INSTANCE;
            case "unknown"   -> Type.Unknown.INSTANCE;
            case "void"      -> Type.Void.INSTANCE;
            case "Error"     -> errorClassType();

            default -> {
                Symbol sym = currentScope.resolve(name);
                if (sym instanceof Symbol.ClassSymbol cs) {
                    selectedTypes.put(nt, cs);
                    yield Types.classType(cs.name(), cs.identity(),
                        Types.providerModule(cs.modulePath()));
                }
                if (unknownTypeOccurrences.add(nt.span().range())) {
                    var diagnostic = CompilerDiagnostic.error(DiagnosticCode.E3004, "Unknown type '" + name + "'", nt.span())
                            .withMissingSymbol("TYPE", name, modulePath, List.of("class"));
                    if (Set.of("any", "object", "bigint", "int", "table", "float").contains(name)) {
                        String guidance = switch (name) {
                            case "any" -> "DEAL has no unchecked any type; choose unknown and narrow or use a checked assertion before typed operations.";
                            case "object" -> "DEAL has no predefined object type; choose an intended nominal class, Record<string, unknown>, array or unknown contract.";
                            case "bigint" -> "DEAL has no BigInt type; number is binary64 and may lose integer precision. Choose an explicit exact-integer representation when needed.";
                            case "table" -> "DEAL has no predefined table type; use Record<string, unknown> for a string-keyed container or a nominal class for typed fields.";
                            default -> "DEAL's sole numeric type is number (binary64); it does not imply integral values. Validate integrality explicitly when required.";
                        };
                        diagnostic = diagnostic.withFacts(new deal.diagnostics.DiagnosticFacts("type.absent-predefined", "type.resolve",
                                "declared type or supported builtin", name, List.of(guidance))
                                .withLanguageDifference(deal.diagnostics.LanguageDifference.api("predefined-type-" + name)));
                    }
                    diagnostics.add(diagnostic);
                }
                yield Type.Error.INSTANCE;
            }
        };
    }

    /**
     * Resolves the class symbol a {@link Type.Class} names through the
     * carried canonical identity (descriptor-identity-propagation D1):
     * a class whose identity's module equals this module's resolves
     * locally; every other identity routes through the module
     * resolver's identity-keyed lookup (imported classes carry the
     * declaring source's identity — never a reconstructed dotted
     * path).
     *
     */
    public Symbol.ClassSymbol resolveClassSymbol(Type.Class cls) {
        CanonicalModuleIdentity mine = moduleIdentity();
        if (mine != null
                && cls.identity().moduleIdentity().equals(mine)) {
            // Local class — look it up in the current scope first (the
            // name-based local precedence today's behavior has).
            Symbol sym = currentScope.resolve(cls.name());
            if (sym instanceof Symbol.ClassSymbol cs) return cs;
        }
        // Fall through to the module resolver's identity-keyed routing:
        // a harness-shared (synthetic) identity can equal this module's,
        // so the declaring module's symbol table is the only authority
        // for a foreign class.
        try {
            return moduleResolver.resolveClassSymbol(
                cls.name(), cls.identity().moduleIdentity(), this.modulePath);
        } catch (ModuleResolver.ModuleNotFoundException e) {
            return null;
        }
    }

    /**
     * Resolves a class symbol from another module by its wiring path
     * (retained for the declaration-metadata and legacy routing
     * consumers that hold the private deployment module id, never
     * public text).
     *
     */
    public Symbol.ClassSymbol resolveClassSymbol(String className, String modulePath) {
        if (modulePath == null || modulePath.isEmpty()
                || modulePath.equals(this.modulePath)) {
            // Local class — look it up in the current scope
            Symbol sym = currentScope.resolve(className);
            if (sym instanceof Symbol.ClassSymbol cs) return cs;
            return null;
        }
        try {
            return moduleResolver.resolveClassSymbol(className, modulePath, this.modulePath);
        } catch (ModuleResolver.ModuleNotFoundException e) {
            return null;
        }
    }

    /**
     * Resolves a type node against the scope of another module.
     *
     * <p>Delegates to the module resolver; used by the type checker for
     * cross-module class-field type annotations. Returns {@code null}
     * when the target module cannot be found or does not support the
     * resolution (callers fall back to local resolution).</p>
     *
     */
    public Type resolveTypeNodeInModule(TypeNode typeNode, String modulePath) {
        if (modulePath == null || modulePath.isEmpty()
                || modulePath.equals(this.modulePath)) {
            return resolveTypeNode(typeNode);
        }
        try {
            return moduleResolver.resolveTypeNodeInModule(
                typeNode, modulePath, this.modulePath);
        } catch (ModuleResolver.ModuleNotFoundException e) {
            return null;
        }
    }

    /**
     * Resolves the exact module-level class declaration a class-typed
     * annotation names in this module's scope, or {@code null} for a
     * primitive/function/foreign-surfaceless annotation: a qualified
     * spelling resolves the alias's own declared class symbol (the
     * imported module's class surface), a bare name its local symbol.
     * The canonical identity names the defining file; a harness-shared
     * identity still has no identity-keyed answer, so the declared
     * symbol — never an identity-first or textual lookup — names the
     * declaration the annotation selected.
     */
    public Symbol.ClassSymbol resolveTypeNodeClassSymbol(TypeNode typeNode) {
        return classSymbolInScope(root, typeNode);
    }

    /**
     * The declaring module's exact declared class symbol of one
     * annotation: this module's scope for a same-module (or empty)
     * declaring module, the module resolver's declared-symbol surface
     * otherwise (implementation modules carry their own checked symbol
     * tables; declaration modules resolve through their synthesized
     * resolver). {@code null} when no exact class declaration resolves.
     */
    public Symbol.ClassSymbol resolveTypeNodeClassSymbolInModule(
            TypeNode typeNode, String modulePath) {
        if (modulePath == null || modulePath.isEmpty()
                || modulePath.equals(this.modulePath)) {
            return resolveTypeNodeClassSymbol(typeNode);
        }
        try {
            return moduleResolver.resolveTypeNodeClassSymbolInModule(
                typeNode, modulePath, this.modulePath);
        } catch (ModuleResolver.ModuleNotFoundException e) {
            return null;
        }
    }

    /**
     * The exact class symbol one annotation names in the supplied scope
     * (the same shape {@code TypeChecker#exactAnnotationClassSymbol}
     * consumes): the local declaration of a bare name, the imported
     * module's own class symbol of a qualified name, and the recursive
     * inner forms of nullable/array annotations.
     */
    public static Symbol.ClassSymbol classSymbolInScope(SymbolTable scope,
                                                        TypeNode typeNode) {
        if (scope == null || typeNode == null) {
            return null;
        }
        return switch (typeNode) {
            case NamedType nt -> {
                Symbol sym = scope.resolve(nt.name());
                yield sym instanceof Symbol.ClassSymbol cs ? cs : null;
            }
            case QualifiedType qt -> {
                Symbol sym = scope.resolve(qt.moduleName());
                yield sym instanceof Symbol.ModuleSymbol ms
                    ? ms.classSymbols().get(qt.typeName()) : null;
            }
            case NullableType nt -> classSymbolInScope(scope, nt.innerType());
            case ArrayType at -> classSymbolInScope(scope, at.elementType());
            default -> null;
        };
    }

    // =======================================================================
    // Helpers
    // =======================================================================

    private void define(SymbolTable scope, String name, Symbol symbol, Span span) {
        scope.define(name, symbol);
        declarationSpans.put(symbol, span);
    }

    private void redeclaration(String name, Span span, SymbolTable scope) {
        CompilerDiagnostic diagnostic = CompilerDiagnostic.error(DiagnosticCode.E2002,
                "Redeclaration of '" + name + "'", span)
                .withFacts(new deal.diagnostics.DiagnosticFacts("declaration.duplicate-binding", "declare.binding",
                        "unique binding in this scope", name, List.of("Choose which declaration is intended; an inner scope may shadow an outer binding.")));
        Span previous = declarationSpans.get(scope.resolve(name));
        if (previous != null) diagnostic = diagnostic.withNote("Previous declaration", previous.range());
        diagnostics.add(diagnostic);
    }

    private void error(DiagnosticCode code, String message, Span span) {
        diagnostics.add(CompilerDiagnostic.error(code, message, span));
    }
}
