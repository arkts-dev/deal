package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.identity.CanonicalModuleIdentity;
import deal.semantic.CanonicalTypeText;
import deal.types.Type;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Frontend-only, supplied-source analysis. No filesystem reads or execution. */
public final class SourceAnalysis {
    private SourceAnalysis() {}

    public static SourceSnapshot check(Map<String,String> sources, ModuleResolver resolver) {
        Objects.requireNonNull(resolver, "resolver");
        var engine = new Engine(sources, resolver);
        engine.checkAll();
        return new Snapshot(engine);
    }

    /** Extend with explicitly supplied modules, without opening the frozen resolver. */
    public static SourceSnapshot extend(SourceSnapshot source, Map<String,String> additions) {
        var base=snapshot(source);
        var sources=base.sources();
        for(var entry:Map.copyOf(additions).entrySet())
            if(sources.putIfAbsent(entry.getKey(),entry.getValue())!=null)
                throw new IllegalArgumentException("Dependency already supplied: "+entry.getKey());
        if(additions.isEmpty())return base;
        var engine=new Engine(sources,base.engine.external,base.engine);
        // Extension can fill unavailable imports, but cannot redirect an existing dependency.
        base.engine.parsed.forEach((module,prepared)->{
            for(var statement:prepared.parse().program().statements())if(statement instanceof ImportDeclaration imp) {
                String spec=imp.modulePath();
                String before=base.engine.target(spec,module),after=engine.target(spec,module);
                if(!Objects.equals(before,after)&&(before!=null||base.engine.external.exports.containsKey(engine.external.key(spec,module))))
                    throw new IllegalArgumentException("Extension would redirect dependency: "+module+" -> "+spec);
            }
        });
        return recheck(engine,base,base.fragmentOrigins,base.engine.fragmentScopeStart);
    }

    static SourceSnapshot recheck(Map<String,String> sources, Snapshot base, FragmentOrigins origins, int scopeStart) {
        return recheck(new Engine(sources,base.engine.external,base.engine),base,origins,scopeStart);
    }

    private static SourceSnapshot recheck(Engine engine, Snapshot base, FragmentOrigins origins, int scopeStart) {
        engine.fragmentOrigins=origins;
        engine.fragmentKind=base.engine.fragmentKind;
        engine.fragmentScopeStart=scopeStart;
        engine.fragmentMode=base.engine.fragmentMode;
        engine.checkAll();
        return new Snapshot(engine,base,origins==null?null:fragmentPayload(engine));
    }

    public static FragmentResult checkFragment(FragmentInput input, FragmentContext context) {
        return checkFragment(input,context,null);
    }

    /** Reusable checked declaration environment for independent fragment probes. */
    public static PreparedFragments prepareFragments(SourceSnapshot source, String module) {
        return new PreparedFragments(checkedSnapshot(source),module);
    }

    public static final class PreparedFragments {
        private final Snapshot base;
        private final String module;
        private final deal.source.ScalarSourceCursor.Mark boundary;
        private PreparedFragments(Snapshot base,String module) {
            this.base=base;this.module=module;
            var unit=Objects.requireNonNull(base.modules.get(module),"Unknown context module");
            // An appended wrapper cannot change checked importers or executable declarations.
            boolean reusable=base.diagnostics.isEmpty() && base.fragmentOrigins==null && !module.endsWith(".d.deal")
                && unit.ast().statements().stream().allMatch(s->s instanceof ImportDeclaration || s instanceof ClassDeclaration
                    || s instanceof ExportDeclaration e && e.declaration() instanceof ClassDeclaration)
                && base.engine.dependencies.values().stream().noneMatch(d->d.contains(module));
            var eof=base.engine.parsed.get(module).lex().tokens().getLast();
            int offset=eof.startScalarOffset();
            boundary=reusable?new deal.source.ScalarSourceCursor.Mark(eof.line(),eof.column(),offset,offset):null;
        }
        public FragmentResult check(FragmentInput input,Map<String,Type> variables,boolean async) {
            return checkFragment(input,new FragmentContext(base,module,variables,Map.of(),async),this);
        }
    }

    private static FragmentResult checkFragment(FragmentInput input, FragmentContext context, PreparedFragments prepared) {
        var base = checkedSnapshot(context.declarations());
        if (!base.modules.containsKey(context.module())) throw new IllegalArgumentException("Unknown context module");
        String module = context.module();
        String original = base.modules.get(module).source();
        context.variables().keySet().forEach(SourcePrinter::identifier);
        context.imports().keySet().forEach(SourcePrinter::identifier);
        boolean declarations=input.kind()==FragmentKind.DECLARATIONS;
        if(declarations&&!context.variables().isEmpty())
            throw new IllegalArgumentException("Declaration fragments do not have a parameter scope");
        String name = "fragment";

        StringBuilder prefix = new StringBuilder();
        new TreeMap<>(context.imports()).forEach((alias,path) -> prefix.append("import * as ")
            .append(alias).append(" from ").append(SourcePrinter.quote(path)).append(";\n"));
        Snapshot typing=base;
        if(!context.imports().isEmpty()) {
            var contextSources=base.sources();contextSources.put(module,prefix+original);
            typing=(Snapshot)check(contextSources,base.engine.external);
        }
        final Snapshot typeContext=typing;
        String params = String.join(", ", new TreeMap<>(context.variables()).entrySet().stream()
            .map(e -> e.getKey() + ": " + typeText(e.getValue(), typeContext, module)).toList());
        String expected = input.expected().map(t -> typeText(t, typeContext, module)).orElse("unknown");
        if(context.async() && (declarations || input.kind()==FragmentKind.TYPE))
            throw new IllegalArgumentException("Only executable fragments have an async context");
        String function = context.async()?"async function ":"function ";
        String result = input.kind()==FragmentKind.STATEMENTS && input.expected().isEmpty()?"void":expected;
        if(context.async()) result="Promise<"+result+">";
        String head = switch (input.kind()) {
            case DECLARATIONS -> "";
            case TYPE -> "function " + name + "(): ";
            case EXPRESSION -> function + name + "(" + params + "): " + result + " { return ";
            case STATEMENTS -> function + name + "(" + params + "): " + result + " {\n";
        };
        String tail = switch (input.kind()) {
            case DECLARATIONS -> "";
            case TYPE -> "\n { let fragmentError: Error = { name: \"Fragment\", message: \"type\" }; throw fragmentError; }";
            case EXPRESSION -> "\n; }";
            case STATEMENTS -> "\n}";
        };
        // Keep the declaring module identity: no copied classes or invented nominal identities.
        int split=original.length();
        if(declarations) for(StatementNode statement:base.modules.get(module).ast().statements()) {
            if(!(statement instanceof ImportDeclaration)) { split=statement.span().startScalarOffset(); break; }
        }
        String before=prefix+original.substring(0,split)+"\n"+head;
        String text=before+input.text()+tail+(declarations?"\n"+original.substring(split):"");
        int start = before.length();
        int end = start + input.text().length();
        Engine engine=null;
        var mode=input.kind()!=FragmentKind.EXPRESSION?NameResolver.FragmentMode.BODY:input.expected().isEmpty()
            ?NameResolver.FragmentMode.INFER_EXPRESSION:NameResolver.FragmentMode.CONTEXTUAL_EXPRESSION;
        if(prepared!=null && prepared.boundary!=null && !declarations) {
            engine=preparedEngine(prepared,text,start-head.length(),mode);
        }
        boolean reused=engine!=null;
        if(!reused) {
            var sources=base.sources();
            sources.put(module,text);
            engine=new Engine(sources,base.engine.external,base.engine);
        }
        engine.fragmentOrigins=new FragmentOrigins(module,input.sourceId(),start,end,input.text());
        engine.fragmentKind=input.kind();
        if(input.kind()!=FragmentKind.DECLARATIONS) engine.fragmentScopeStart=start-head.length();
        engine.fragmentMode=mode;
        if(!reused)engine.checkAll();
        Object payload=fragmentPayload(engine);
        if(reused && payload==null)return checkFragment(input,context,null);
        Snapshot checked=new Snapshot(engine,base,payload);
        return new FragmentResult(checked,Optional.ofNullable(checked.fragmentRoot));
    }

    private static Engine preparedEngine(PreparedFragments prepared,String text,int scopeStart,NameResolver.FragmentMode mode) {
        var base=prepared.base;
        String module=prepared.module;
        var old=base.engine.parsed.get(module);
        var lex=new deal.lexer.Lexer(text,module,prepared.boundary).tokenize();
        if(!lex.diagnostics().isEmpty())return null;
        var suffix=new deal.parser.Parser(lex.tokens(),module).parse();
        if(!suffix.diagnostics().isEmpty() || suffix.program().statements().size()!=1
                || !(suffix.program().statements().getFirst() instanceof FunctionDeclaration wrapper)
                || wrapper.span().startScalarOffset()!=scopeStart || wrapper.span().endScalarOffset()!=text.length()
                || wrapper.isExternal())return null;
        if(!deal.module.ModuleShapeValidator.validate(suffix.program(),module,false).isEmpty())return null;
        var engine=new Engine(base.engine,module,text);
        var unit=base.modules.get(module);
        var names=NameResolver.resolveFragment(module,engine,engine.identities,unit.checks(),wrapper,mode);
        var checks=TypeChecker.check(module,unit.checks().symbolTable(),names,suffix.program());
        if(!names.diagnostics().isEmpty()||!checks.diagnostics().isEmpty())return null;
        engine.active.remove(module);
        var statements=new ArrayList<>(unit.ast().statements());statements.add(wrapper);
        var first=statements.getFirst().span();var last=wrapper.span();
        var ast=new ProgramNode(new Span(module,first.startLine(),first.startColumn(),last.endLine(),last.endColumn(),
            first.startScalarOffset(),last.endScalarOffset()),statements);
        var envelopes=new IdentityHashMap<>(old.parse().expressionEnvelopes());envelopes.putAll(suffix.expressionEnvelopes());
        var tokens=new ArrayList<>(old.lex().tokens());tokens.removeLast();tokens.addAll(lex.tokens());
        engine.parsed.put(module,new deal.module.FrontendPreparation.Parsed(new deal.lexer.LexResult(List.copyOf(tokens),List.of()),
            new deal.parser.ParseResult(ast,List.of(),envelopes),List.of(),Set.of()));
        engine.modules.put(module,new SourceModule(text,ast,mergeChecks(unit.checks(),checks)));
        engine.fragmentScope=wrapper;
        return engine;
    }

    private static <K,V> Map<K,V> merged(Map<K,V> base,Map<K,V> delta) {
        var result=new IdentityHashMap<K,V>(base);result.putAll(delta);return result;
    }
    private static CheckResult mergeChecks(CheckResult base,CheckResult delta) {
        var a=base.selections();var b=delta.selections();
        var narrowed=new HashSet<>(base.narrowedReads());narrowed.addAll(delta.narrowedReads());
        var invalid=Collections.newSetFromMap(new IdentityHashMap<Object,Boolean>());invalid.addAll(a.invalid());invalid.addAll(b.invalid());
        return new CheckResult(merged(base.typeMap(),delta.typeMap()),base.symbolTable(),merged(base.scopeMap(),delta.scopeMap()),List.of(),
            merged(base.classScopes(),delta.classScopes()),merged(base.constructedClassDecls(),delta.constructedClassDecls()),
            merged(base.exactClassDeclarations(),delta.exactClassDeclarations()),narrowed,merged(base.instanceofTargets(),delta.instanceofTargets()),
            merged(base.assignmentReads(),delta.assignmentReads()),merged(base.declaredReadTypes(),delta.declaredReadTypes()),
            merged(base.resolvedBindings(),delta.resolvedBindings()),new CheckedSelections(merged(a.intrinsics(),b.intrinsics()),merged(a.members(),b.members()),
                merged(a.types(),b.types()),merged(a.namespaces(),b.namespaces()),merged(a.annotations(),b.annotations()),merged(a.callees(),b.callees()),
                merged(a.declarations(),b.declarations()),invalid));
    }

    private static Object fragmentPayload(Engine engine) {
        var origins=engine.fragmentOrigins;
        String module=origins.module(),text=engine.sources.get(module);
        int start=origins.start(),end=origins.end();
        // A clean combined module does not prove that the payload occupied its
        // requested slot. Check the wrapper's exact producer-owned geometry.
        Object payload=null;
        if(engine.fragmentKind==FragmentKind.DECLARATIONS) {
            var authored=new ArrayList<StatementNode>();
            boolean bounded=true;
            for(var statement:engine.modules.get(module).ast().statements()) {
                var span=statement.span();
                if(span.endScalarOffset()<=start||span.startScalarOffset()>=end)continue;
                if(span.startScalarOffset()<start||span.endScalarOffset()>end
                    || !(statement instanceof ImportDeclaration || statement instanceof ExportDeclaration
                        || statement instanceof FunctionDeclaration || statement instanceof ClassDeclaration)) {
                    bounded=false; break;
                }
                authored.add(statement);
            }
            // Require the same statement boundaries at payload EOF as in context.
            var lexed=new deal.lexer.Lexer(origins.text(),origins.sourceId()).tokenize();
            var parsed=new deal.parser.Parser(lexed.tokens(),origins.sourceId()).parse();
            var standalone=parsed.program().statements();
            bounded&=lexed.diagnostics().isEmpty()&&parsed.diagnostics().isEmpty()&&standalone.size()==authored.size();
            for(int i=0;bounded&&i<authored.size();i++) {
                var local=standalone.get(i).span(); var combined=authored.get(i).span();
                bounded=combined.startScalarOffset()==start+local.startScalarOffset()
                    &&combined.endScalarOffset()==start+local.endScalarOffset();
            }
            if(bounded) {
                var first=authored.isEmpty()?null:authored.getFirst().span();
                var last=authored.isEmpty()?null:authored.getLast().span();
                var range=first==null?SourcePrinter.range(module,text,start,start):null;
                var span=first==null?new Span(module,range.startLine(),range.startColumn(),
                    range.startLine(),range.startColumn(),start,start):new Span(module,
                    first.startLine(),first.startColumn(),last.endLine(),last.endColumn(),
                    first.startScalarOffset(),last.endScalarOffset());
                engine.declarationFragment=new ProgramNode(span,List.copyOf(authored));
                payload=engine.declarationFragment;
            }
        } else {
            FunctionDeclaration wrapper=engine.fragmentScope;
            if(wrapper!=null&&wrapper.body()!=null&&wrapper.span().endScalarOffset()==text.length()) {
                payload=switch(engine.fragmentKind) {
                    case STATEMENTS -> wrapper.body();
                    case TYPE -> wrapper.body().span().startScalarOffset()>=end?wrapper.returnType():null;
                    case EXPRESSION -> wrapper.body().statements().size()==1
                        &&wrapper.body().statements().getFirst() instanceof ReturnStatement returned
                        &&returned.span().endScalarOffset()==end+2?returned.expr().orElse(null):null;
                    case DECLARATIONS -> throw new AssertionError();
                };
            }
        }
        if(payload==null){
            engine.diagnostics.add(CompilerDiagnostic.error(DiagnosticCode.E6005,
                "Fragment must occupy exactly the requested syntax slot",SourcePrinter.range(module,text,start,end)));
            // An escaped wrapper can insert or reshape declarations anywhere in this module.
            engine.invalidFragment=true;
        }
        return payload;
    }

    static String typeText(Type type, Snapshot source, String module) {
        if (type instanceof Type.Class cls) {
            var symbols = source.modules.get(module).checks().symbolTable();
            for (var entry : symbols.symbols().entrySet()) {
                if (entry.getValue() instanceof Symbol.ClassSymbol c && c.identity().equals(cls.identity()))
                    return entry.getKey();
                if (entry.getValue() instanceof Symbol.ModuleSymbol m)
                    for (var c : m.classSymbols().values()) if (c.identity().equals(cls.identity()))
                        return entry.getKey() + "." + c.name();
            }
            throw new IllegalArgumentException("Type has no accessible source spelling: " + cls.name());
        }
        if (type instanceof Type.Array a)
            return (a.readonly() ? "readonly " : "") + "(" + typeText(a.element(),source,module) + ")[]";
        if (type instanceof Type.Nullable n)
            return "(" + typeText(n.inner(),source,module) + ")" + (n.admitsNull()?" | null":"")
                + (n.admitsUndefined()?" | undefined":"");
        if (type instanceof Type.Func f)
            return "(" + String.join(", ", java.util.stream.IntStream.range(0,f.paramTypes().size())
                .mapToObj(i -> "p"+i+": "+typeText(f.paramTypes().get(i),source,module)).toList()) + ") => "
                + (f.isAsync()?"Promise<":"") + typeText(f.returnType(),source,module) + (f.isAsync()?">":"");
        return CanonicalTypeText.render(type);
    }

    static Snapshot snapshot(SourceSnapshot source) {
        var snapshot=checkedSnapshot(source);
        snapshot.ensureIndexed();
        return snapshot;
    }
    static Snapshot checkedSnapshot(SourceSnapshot source) {
        if (!(source instanceof Snapshot snapshot)) throw new IllegalArgumentException("Foreign snapshot implementation");
        return snapshot;
    }
    static CompilerDiagnostic defect(String message, String module) {
        return CompilerDiagnostic.error(DiagnosticCode.E6005, message, Span.synthetic(module));
    }
    private static String typeFingerprint(Type type){
        if(type==null)return "absent";
        if(type==Type.Error.INSTANCE)return "checker-error";
        if(type instanceof Type.Class cls)return "class:"+cls.identity()+":"+cls.providerModule();
        if(type instanceof Type.Array array)return "array:"+array.readonly()+":"+typeFingerprint(array.element());
        if(type instanceof Type.Nullable nullable)return "nullish:"+nullable.admitsNull()+":"+nullable.admitsUndefined()+":"+typeFingerprint(nullable.inner());
        if(type instanceof Type.Func function)return "function:"+function.isAsync()+":"+function.paramTypes().stream().map(SourceAnalysis::typeFingerprint).toList()+":"+typeFingerprint(function.returnType());
        return type.getClass().getName()+":"+CanonicalTypeText.render(type);
    }
    static final class RevisionDigest {
        private final MessageDigest digest;
        private final byte[] buffer = new byte[8192];
        private int size;

        RevisionDigest() {
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        }

        RevisionDigest append(String text) {
            // Preserve the v1 stream exactly: big-endian UTF-16 code units,
            // including lone surrogates. No whole-project string or byte copy.
            for (int start=0; start<text.length();) {
                int count=Math.min((buffer.length-size)/2,text.length()-start);
                for (int end=start+count;start<end;start++) {
                    char c=text.charAt(start);
                    buffer[size++]=(byte)(c>>>8);
                    buffer[size++]=(byte)c;
                }
                if (size==buffer.length) flush();
            }
            return this;
        }

        RevisionDigest append(char c) {
            buffer[size++]=(byte)(c>>>8);
            buffer[size++]=(byte)c;
            if (size==buffer.length) flush();
            return this;
        }

        private void flush() {
            digest.update(buffer,0,size);
            size=0;
        }

        String finish() {
            flush();
            return HexFormat.of().formatHex(digest.digest());
        }
    }

    record FragmentOrigins(String module, String sourceId, int start, int end, String text) {}

    static final class Engine implements ModuleResolver {
        final Map<String,String> sources = new TreeMap<>();
        final Map<String,SourceModule> modules = new LinkedHashMap<>();
        final List<CompilerDiagnostic> diagnostics = new ArrayList<>();
        final Set<String> active = new HashSet<>();
        final Set<Object> invalidShape = Collections.newSetFromMap(new IdentityHashMap<>());
        final FrozenResolver external;
        final Map<String,deal.module.FrontendPreparation.Parsed> parsed = new TreeMap<>();
        final Map<String,Set<String>> dependencies = new TreeMap<>();
        final java.util.function.Function<String,CanonicalModuleIdentity> identities;
        FragmentOrigins fragmentOrigins;
        FragmentKind fragmentKind;
        boolean invalidFragment;
        int fragmentScopeStart=-1;
        FunctionDeclaration fragmentScope;
        ProgramNode declarationFragment;
        NameResolver.FragmentMode fragmentMode=NameResolver.FragmentMode.BODY;
        Engine(Map<String,String> sources, ModuleResolver external) { this(sources,external,null); }
        Engine(Engine base,String module,String text) {
            sources.putAll(base.sources);sources.put(module,text);
            modules.putAll(base.modules);
            // Mirror the legacy resolver while this module is still being checked.
            modules.remove(module);active.add(module);
            parsed.putAll(base.parsed);dependencies.putAll(base.dependencies);
            external=base.external.copy();identities=base.identities;
        }
        Engine(Map<String,String> sources, ModuleResolver external, Engine previous) {
            if(!(external instanceof FrozenResolver))
                external.diagnosticSources().forEach((k,v)->this.sources.put(Objects.requireNonNull(k),Objects.requireNonNull(v)));
            sources.forEach((k,v) -> this.sources.put(Objects.requireNonNull(k),Objects.requireNonNull(v)));
            this.external = external instanceof FrozenResolver f ? f.copy() : new FrozenResolver(external);
            identities=deal.module.FrontendPreparation.isolatedIdentities(this.sources.keySet());
            this.sources.forEach((module,text) -> parsed.put(module,
                previous!=null && text.equals(previous.sources.get(module)) ? previous.parsed.get(module) :
                deal.module.FrontendPreparation.parse(text,module,module.endsWith(".d.deal"))));
            parsed.forEach((module,prepared) -> {
                var imports = new LinkedHashSet<String>();
                for (StatementNode statement : prepared.parse().program().statements())
                    if (statement instanceof ImportDeclaration imp) {
                        String imported = target(imp.modulePath(),module);
                        if (imported != null) imports.add(imported);
                    }
                dependencies.put(module,Collections.unmodifiableSet(imports));
            });
            // Reuse only a dependency-closed, unchanged part of a successful
            // frozen closure. A changed import target invalidates its importers.
            if(previous!=null && previous.diagnostics.isEmpty()) {
                var invalid=new HashSet<String>();
                for(String module:this.sources.keySet())
                    if(!this.sources.get(module).equals(previous.sources.get(module))
                        || !dependencies.get(module).equals(previous.dependencies.get(module))
                        || previous.fragmentOrigins!=null&&module.equals(previous.fragmentOrigins.module())) invalid.add(module);
                boolean changed;
                do { changed=false;
                    for(String module:this.sources.keySet()) if(!invalid.contains(module)
                        && dependencies.get(module).stream().anyMatch(invalid::contains)) changed|=invalid.add(module);
                } while(changed);
                for(String module:this.sources.keySet()) if(!invalid.contains(module)) {
                    SourceModule cached=previous.modules.get(module);
                    if(cached!=null) modules.put(module,cached);
                }
            }
        }
        Span envelope(ExpressionNode expression) {
            var module=parsed.get(expression.span().file());
            return module==null?expression.span():module.parse().expressionEnvelopes().getOrDefault(expression,expression.span());
        }
        void checkAll() {
            var edges = new LinkedHashMap<String,Map<String,Span>>();
            var programs = new LinkedHashMap<String,Span>();
            parsed.forEach((module,prepared) -> {
                var spans = new LinkedHashMap<String,Span>();
                for (StatementNode statement : prepared.parse().program().statements())
                    if (statement instanceof ImportDeclaration imp) {
                        String imported = target(imp.modulePath(),module);
                        if (imported != null) spans.put(imported,imp.span());
                    }
                edges.put(module,spans); programs.put(module,prepared.parse().program().span());
            });
            var graph = deal.module.FrontendPreparation.graph(new ArrayList<>(sources.keySet()), dependencies, edges, programs);
            diagnostics.addAll(graph.diagnostics());
            for (String module : graph.diagnostics().isEmpty() ? graph.order() : sources.keySet()) check(module);
        }
        SourceModule check(String module) {
            if (modules.containsKey(module)) return modules.get(module);
            if (!active.add(module)) return null;
            try {
                String text = sources.get(module);
                var prepared = parsed.get(module);
                var ast = prepared.parse().program();
                diagnostics.addAll(prepared.shape());
                invalidShape.addAll(prepared.invalidShape());
                diagnostics.addAll(deal.module.FrontendPreparation.declarations(ast, module.endsWith(".d.deal"),invalidShape));
                FunctionDeclaration scope=null;
                if(fragmentScopeStart>=0 && module.equals(fragmentOrigins.module())) {
                    scope=ast.statements().stream().filter(s->s instanceof FunctionDeclaration
                        &&s.span().startScalarOffset()==fragmentScopeStart)
                        .map(FunctionDeclaration.class::cast).findFirst().orElse(null);
                    fragmentScope=scope;
                }
                var resolved = deal.module.FrontendPreparation.resolve(module, ast, this, identities, scope, fragmentMode);
                var names = resolved.names();
                var checks = deal.module.FrontendPreparation.check(module, ast, resolved);
                diagnostics.addAll(prepared.lex().diagnostics()); diagnostics.addAll(prepared.parse().diagnostics());
                diagnostics.addAll(names.diagnostics()); diagnostics.addAll(checks.diagnostics());
                var result = new SourceModule(text,ast,checks);
                modules.put(module,result);
                return result;
            } finally { active.remove(module); }
        }
        String target(String spec, String importer) {
            boolean relative=spec.startsWith("./")||spec.startsWith("../");
            if (!relative && sources.containsKey(spec)) return spec;
            String resolved = Path.of(importer).resolveSibling(spec).normalize().toString().replace('\\','/');
            String target=suppliedCandidate(resolved);
            return target!=null?target:suppliedCandidate(spec);
        }
        private String suppliedCandidate(String base) {
            for (String candidate : List.of(base,base+".deal",base+"/index.deal",base+".d.deal",base+"/index.d.deal"))
                if (sources.containsKey(candidate)) return candidate;
            return null;
        }
        SourceModule imported(String path,String from) throws ModuleNotFoundException {
            String target=target(path,from);
            if (target==null) return null;
            if (active.contains(target)) throw new ModuleNotFoundException("Circular import: " + target);
            return check(target);
        }
        Map<String,Symbol> exports(SourceModule module) {
            var out=new LinkedHashMap<String,Symbol>();
            for (var statement: module.ast().statements()) if(statement instanceof ExportDeclaration e) {
                String name=SourceSyntax.name(e.declaration());
                if(name!=null) { Symbol symbol=module.checks().symbolTable().resolve(name); if(symbol!=null) out.put(name,symbol); }
            }
            return out;
        }
        @Override public Map<String,Type> resolveModule(String path,String from,Set<String> progress) throws ModuleNotFoundException {
            SourceModule m=imported(path,from); if(m==null)return external.resolveModule(path,from,progress);
            var out=new LinkedHashMap<String,Type>(); exports(m).forEach((n,s)->out.put(n,symbolType(s)));return Map.copyOf(out);
        }
        @Override public Map<String,Symbol.ClassSymbol> resolveModuleClassSymbols(String path,String from,Set<String> progress) throws ModuleNotFoundException {
            SourceModule m=imported(path,from);if(m==null)return external.resolveModuleClassSymbols(path,from,progress);
            var out=new LinkedHashMap<String,Symbol.ClassSymbol>();exports(m).forEach((n,s)->{if(s instanceof Symbol.ClassSymbol c)out.put(n,c);});return Map.copyOf(out);
        }
        @Override public Map<String,Symbol.FunctionSymbol> resolveModuleFunctionSymbols(String path,String from,Set<String> progress) throws ModuleNotFoundException {
            SourceModule m=imported(path,from);if(m==null)return external.resolveModuleFunctionSymbols(path,from,progress);
            var out=new LinkedHashMap<String,Symbol.FunctionSymbol>();exports(m).forEach((n,s)->{if(s instanceof Symbol.FunctionSymbol f)out.put(n,f);});return Map.copyOf(out);
        }
        @Override public Symbol.ClassSymbol resolveClassSymbol(String name,String path,String from) throws ModuleNotFoundException {
            String target=sources.containsKey(path)?path:target(path,from);
            if(target!=null){SourceModule m=check(target);Symbol s=m==null?null:m.checks().symbolTable().resolve(name);return s instanceof Symbol.ClassSymbol c?c:null;}
            return external.resolveClassSymbol(name,path,from);
        }
        @Override public Symbol.ClassSymbol resolveClassSymbol(String name,CanonicalModuleIdentity identity,String from) throws ModuleNotFoundException {
            for(String module:sources.keySet()) {
                SourceModule m=modules.get(module);
                if(m!=null)for(Symbol s:m.checks().symbolTable().symbols().values())
                    if(s instanceof Symbol.ClassSymbol c && c.name().equals(name)&&c.identity().moduleIdentity().equals(identity))return c;
            }
            return external.resolveClassSymbol(name,identity,from);
        }
        @Override public Type resolveTypeNodeInModule(TypeNode type,String module,String from) throws ModuleNotFoundException {
            if(sources.containsKey(module)){SourceModule checked=check(module);return checked==null?null:checked.checks().selections().annotations().get(type);}
            return external.resolveTypeNodeInModule(type,module,from);
        }
        @Override public Symbol.ClassSymbol resolveTypeNodeClassSymbolInModule(TypeNode type,String module,String from) throws ModuleNotFoundException {
            if(sources.containsKey(module)){
                SourceModule checked=check(module);if(checked==null)return null;
                while(type instanceof NullableType || type instanceof ArrayType) {
                    type=type instanceof NullableType n?n.innerType():((ArrayType)type).elementType();
                }
                Symbol symbol=checked.checks().selections().types().get(type);
                return symbol instanceof Symbol.ClassSymbol cls?cls:null;
            }
            return external.resolveTypeNodeClassSymbolInModule(type,module,from);
        }
        @Override public Map<String,String> diagnosticSources(){return Map.copyOf(sources);}
    }

    static Type symbolType(Symbol symbol) {
        return switch(symbol) {
            case Symbol.VariableSymbol s -> s.type();
            case Symbol.FunctionSymbol s -> s.funcType();
            case Symbol.ClassSymbol s -> new Type.Class(s.name(),s.identity(),s.modulePath());
            case Symbol.IntrinsicSymbol s -> s.type();
            case Symbol.ModuleSymbol ignored -> Type.Error.INSTANCE;
        };
    }

    /** Captures each provider answer once; the published snapshot never calls its live provider. */
    static final class FrozenResolver implements ModuleResolver {
        final ModuleResolver provider;
        final Map<String,Map<String,Type>> exports=new TreeMap<>();
        final Map<String,Map<String,Symbol.ClassSymbol>> classes=new TreeMap<>();
        final Map<String,Map<String,Symbol.FunctionSymbol>> functions=new TreeMap<>();
        final Map<String,Symbol.ClassSymbol> exact=new TreeMap<>();
        final Map<String,Type> types=new TreeMap<>();
        final Set<String> missing=new HashSet<>();
        boolean sealed;
        FrozenResolver(ModuleResolver provider){this.provider=provider;}
        FrozenResolver copy(){
            var copy=new FrozenResolver(provider);
            copy.exports.putAll(exports);copy.classes.putAll(classes);copy.functions.putAll(functions);
            copy.exact.putAll(exact);copy.types.putAll(types);copy.missing.addAll(missing);copy.sealed=sealed;
            return copy;
        }
        String key(String a,String b){return a.length()+":"+a+b;}
        void available(String key) throws ModuleNotFoundException {
            if(sealed || missing.contains(key))throw new ModuleNotFoundException("Unavailable frozen dependency: "+key);
        }
        @Override public Map<String,Type> resolveModule(String p,String f,Set<String> s)throws ModuleNotFoundException{
            String k=key(p,f);if(exports.containsKey(k))return exports.get(k);available(k);
            try{var result=Map.copyOf(provider.resolveModule(p,f,s));exports.put(k,result);return result;}
            catch(ModuleNotFoundException e){missing.add(k);throw e;}
        }
        @Override public Map<String,Symbol.ClassSymbol> resolveModuleClassSymbols(String p,String f,Set<String> s)throws ModuleNotFoundException{
            String k=key(p,f);if(classes.containsKey(k))return classes.get(k);available(k);
            var result=new TreeMap<String,Symbol.ClassSymbol>();
            provider.resolveModuleClassSymbols(p,f,s).forEach((name,symbol)->result.put(name,freeze(symbol)));
            classes.put(k,Map.copyOf(result));return classes.get(k);
        }
        @Override public Map<String,Symbol.FunctionSymbol> resolveModuleFunctionSymbols(String p,String f,Set<String> s)throws ModuleNotFoundException{
            String k=key(p,f);if(functions.containsKey(k))return functions.get(k);available(k);
            var result=new TreeMap<String,Symbol.FunctionSymbol>();
            provider.resolveModuleFunctionSymbols(p,f,s).forEach((name,symbol)->result.put(name,freeze(symbol)));
            functions.put(k,Map.copyOf(result));return functions.get(k);
        }
        @Override public Symbol.ClassSymbol resolveClassSymbol(String n,String p,String f)throws ModuleNotFoundException{
            String k="class:"+key(n,key(p,f));if(exact.containsKey(k))return exact.get(k);available(k);
            var result=freeze(provider.resolveClassSymbol(n,p,f));exact.put(k,result);return result;
        }
        @Override public Symbol.ClassSymbol resolveClassSymbol(String n,CanonicalModuleIdentity p,String f)throws ModuleNotFoundException{
            String k="identity:"+key(n,key(p.toString(),f));if(exact.containsKey(k))return exact.get(k);available(k);
            var result=freeze(provider.resolveClassSymbol(n,p,f));exact.put(k,result);return result;
        }
        @Override public Type resolveTypeNodeInModule(TypeNode n,String p,String f)throws ModuleNotFoundException{
            String k="type:"+key(n.toString(),key(p,f));if(types.containsKey(k))return types.get(k);available(k);
            var result=provider.resolveTypeNodeInModule(n,p,f);types.put(k,result);return result;
        }
        @Override public Symbol.ClassSymbol resolveTypeNodeClassSymbolInModule(TypeNode n,String p,String f)throws ModuleNotFoundException{
            String k="type-class:"+key(n.toString(),key(p,f));if(exact.containsKey(k))return exact.get(k);available(k);
            var result=freeze(provider.resolveTypeNodeClassSymbolInModule(n,p,f));exact.put(k,result);return result;
        }
        private static Symbol.ClassSymbol freeze(Symbol.ClassSymbol symbol){
            if(symbol==null)return null;
            return new Symbol.ClassSymbol(symbol.name(),symbol.fields(),
                symbol.modulePath(),symbol.identity(),symbol.declarationRange());
        }
        private static Symbol.FunctionSymbol freeze(Symbol.FunctionSymbol symbol){
            return new Symbol.FunctionSymbol(symbol.name(),symbol.funcType(),
                symbol.declaration(),symbol.declaringModulePath());
        }
        String fingerprint(){
            var result=new StringBuilder();
            exports.forEach((k,v)->{result.append(k);new TreeMap<>(v).forEach((n,t)->result.append(n).append(typeFingerprint(t)));});
            classes.forEach((k,v)->{result.append(k);new TreeMap<>(v).forEach((n,c)->result.append(n).append(c));});
            functions.forEach((k,v)->{result.append(k);new TreeMap<>(v).forEach((n,f)->result.append(n).append(typeFingerprint(f.funcType())).append(f.declaration()));});
            result.append(exact);
            types.forEach((k,v)->result.append(k).append(typeFingerprint(v)));
            return result.append(new TreeSet<>(missing)).toString();
        }
    }
}
