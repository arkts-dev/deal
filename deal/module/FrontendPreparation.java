package deal.module;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.CompilerDiagnostic;
import deal.identity.CanonicalModuleIdentity;
import deal.lexer.*;
import deal.parser.*;
import deal.types.Type;
import java.util.*;
import java.util.function.Function;

/** Source-only frontend stages. Resolution and identity authority are supplied by the caller. */
public final class FrontendPreparation {
    private FrontendPreparation() {}

    public record Parsed(LexResult lex, ParseResult parse, List<CompilerDiagnostic> shape, Set<Object> invalidShape) {}
    public record Resolved(NameResolver names, SymbolTable symbols, Map<String,Type> exports) {}
    public record Graph(List<String> order, List<CompilerDiagnostic> diagnostics) {}

    public static Graph graph(List<String> nodes, Map<String,? extends Collection<String>> dependencies,
            Map<String,Map<String,Span>> edges, Map<String,Span> programs) {
        var diagnostics = ModuleDependencyGraph.importCycleDiagnostics(nodes, dependencies, edges, programs);
        return new Graph(diagnostics.isEmpty() ? ModuleDependencyGraph.initializationOrder(nodes, dependencies) : List.of(), diagnostics);
    }

    public static CompilerDiagnostic cycleDiagnostic(List<String> cycle,
            Map<String,Map<String,Span>> edges, Map<String,Span> programs, String message) {
        var members=new HashSet<>(cycle);
        Span anchor=null;
        for(String module:cycle) {
            boolean targetsMember=false;
            for(var edge:edges.getOrDefault(module,Map.of()).entrySet()) if(members.contains(edge.getKey())) {
                targetsMember=true;
                if(edge.getValue()!=null){anchor=edge.getValue();break;}
            }
            if(targetsMember){if(anchor==null)anchor=programs.get(module);break;}
        }
        CompilerDiagnostic diagnostic=anchor!=null
            ? CompilerDiagnostic.error(deal.diagnostics.DiagnosticCode.E2005,message,anchor)
            : CompilerDiagnostic.syntheticError(deal.diagnostics.DiagnosticCode.E2005,message,cycle.isEmpty()?"":cycle.getFirst(),
                "missing anchor: import declaration closing the module cycle " + String.join(" -> ",cycle));
        var witness=new ArrayList<deal.diagnostics.DiagnosticFacts.CycleEdge>();
        int count=Math.max(0,cycle.size()-1);
        for(int i=0;i<count;i++) {
            String from=cycle.get(i),to=cycle.get(i+1);
            Span span=edges.getOrDefault(from,Map.of()).get(to);
            witness.add(new deal.diagnostics.DiagnosticFacts.CycleEdge(from,to,span==null?null:span.range()));
        }
        return diagnostic.withFacts(new deal.diagnostics.DiagnosticFacts("module.import-cycle","module.graph",
            "acyclic import graph","closed import cycle",List.of(
                "Inspect the witnessed imports and choose an intended dependency restructuring; no edge removal is authorized."))
            .withCycle(new deal.diagnostics.DiagnosticFacts.CycleContext(witness.subList(0,Math.min(count,32)),count,count>32)));
    }

    public static Parsed parse(String source, String file, boolean declaration) {
        LexResult lex = new Lexer(source, file).tokenize();
        ParseResult parse = new Parser(lex.tokens(), file).parse();
        var shape = ModuleShapeValidator.inspect(parse.program(), declaration);
        return new Parsed(lex, parse, shape.diagnostics(), shape.invalid());
    }

    /** Existing isolated-source identity convention, shared with direct checker callers. */
    public static Function<String,CanonicalModuleIdentity> isolatedIdentities(Collection<String> modules) {
        var identities = new HashMap<String,CanonicalModuleIdentity>();
        identities.put("", CanonicalModuleIdentity.BuiltinModule.INSTANCE);
        for (String module : modules) if (!module.isEmpty()) identities.put(module,
            new CanonicalModuleIdentity.ProjectModule(
                new deal.identity.ProjectModuleIdentity(module, module, List.of())));
        return identities::get;
    }

    public static Resolved resolve(String module, ProgramNode ast, ModuleResolver resolver,
            Function<String,CanonicalModuleIdentity> identities) {
        return resolve(module, ast, resolver, identities, null, NameResolver.FragmentMode.BODY);
    }

    public static Resolved resolve(String module, ProgramNode ast, ModuleResolver resolver,
            Function<String,CanonicalModuleIdentity> identities, FunctionDeclaration fragmentScope,
            NameResolver.FragmentMode fragmentMode) {
        NameResolver names = new NameResolver(module, resolver, new HashSet<>(), identities);
        SymbolTable symbols = names.resolve(ast, fragmentScope, fragmentMode);
        return new Resolved(names, symbols, exports(ast, symbols));
    }

    public static Resolved resolveDeclarations(String module, ProgramNode ast, ModuleResolver resolver,
            Function<String,CanonicalModuleIdentity> identities) {
        Resolved resolved=resolve(module,ast,resolver,identities);
        // Declaration-only consumers have no implementation checker turn.
        for(StatementNode statement:ast.statements()) {
            StatementNode declaration=statement instanceof ExportDeclaration e?e.declaration():statement;
            if(declaration instanceof ClassDeclaration cls)
                for(ClassField field:cls.fields())resolved.names().resolveTypeNode(field.type());
        }
        return resolved;
    }

    public static List<CompilerDiagnostic> declarations(ProgramNode ast, boolean declaration) {
        return ExportExtractor.validateDeclarations(ast, declaration);
    }

    public static List<CompilerDiagnostic> declarations(ProgramNode ast, boolean declaration, Set<Object> invalid) {
        return ExportExtractor.validateDeclarations(ast, declaration, invalid);
    }

    public static CheckResult check(String module, ProgramNode ast, Resolved resolved) {
        return TypeChecker.check(module, resolved.symbols(), resolved.names(), ast);
    }

    /** Export signatures come from resolved declarations, never alias-shaped nominal placeholders. */
    public static Map<String,Type> exports(ProgramNode ast, SymbolTable symbols) {
        var result = new LinkedHashMap<String,Type>();
        for (StatementNode statement : ast.statements()) if (statement instanceof ExportDeclaration export) {
            String name = switch (export.declaration()) {
                case FunctionDeclaration function -> function.name();
                case ClassDeclaration cls -> cls.name();
                default -> null;
            };
            Symbol symbol = name == null ? null : symbols.resolve(name);
            if (symbol instanceof Symbol.FunctionSymbol function) result.put(name, function.funcType());
            if (symbol instanceof Symbol.ClassSymbol cls)
                result.put(name, new Type.Class(cls.name(), cls.identity(), cls.modulePath()));
        }
        return Collections.unmodifiableMap(result);
    }
}
