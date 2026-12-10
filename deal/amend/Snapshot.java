package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** One immutable checked closure and its exact occurrence index. */
final class Snapshot implements SourceSnapshot {
    final SourceAnalysis.Engine engine;
    final Map<String,SourceModule> modules;
    final Revision revision;
    final Map<NodeRef<?>,DiagnosticRange> nodes = new LinkedHashMap<>();
    final Map<NodeRef<?>,Object> syntax = new LinkedHashMap<>();
    final IdentityHashMap<Object,NodeRef<?>> handles = new IdentityHashMap<>();
    final Map<DiagnosticRange,BindingRef> declarationRanges = new HashMap<>();
    final Map<BindingRef,Binding> bindings = new LinkedHashMap<>();
    final IdentityHashMap<Object,BindingRef> declarations = new IdentityHashMap<>();
    final IdentityHashMap<Object,SymbolTable> scopes = new IdentityHashMap<>();
    final IdentityHashMap<Symbol,BindingRef> symbolTargets=new IdentityHashMap<>();
    final Map<String,List<deal.lexer.Token>> tokens=new java.util.concurrent.ConcurrentHashMap<>();
    final Map<String,NavigableMap<Integer,deal.lexer.Token>> tokenPositions=new HashMap<>();
    final Map<NodeRef<?>,BindingRef> targets = new LinkedHashMap<>();
    final Map<NodeRef<CallExpr>,CallTarget> calls = new LinkedHashMap<>();
    final Set<NodeRef<?>> invalid = new HashSet<>();
    final List<Reference> references = new ArrayList<>();
    final Map<BindingRef,List<Reference>> bindingReferences = new HashMap<>();
    final List<CompilerDiagnostic> diagnostics;
    final SourceAnalysis.FragmentOrigins fragmentOrigins;
    final Map<String,SourcePrinter.Positions> positions=new HashMap<>();
    final SourcePrinter.Positions fragmentPositions;
    final String fragmentRevision;

    private final Map<String,List<Object>> moduleNodes=new LinkedHashMap<>();
    private final Map<String,List<Reference>> moduleReferences=new LinkedHashMap<>();
    // Scope and type consumers need checked facts, not the entire occurrence graph.
    // Materialize that graph once, before any occurrence/validity query or edit.
    final NodeRef<?> fragmentRoot;
    private final Object fragmentPayload;
    private Snapshot indexBase;
    private volatile boolean indexed;

    Snapshot(SourceAnalysis.Engine engine) { this(engine,null); }
    Snapshot(SourceAnalysis.Engine engine, Snapshot previous) {
        this(engine,previous,null);
    }
    Snapshot(SourceAnalysis.Engine engine, Snapshot previous, Object payload) {
        this.engine=engine;
        this.fragmentPayload=payload;
        this.fragmentOrigins=engine.fragmentOrigins;
        this.fragmentPositions=fragmentOrigins==null?null:new SourcePrinter.Positions(fragmentOrigins.text());
        this.fragmentRevision=fragmentOrigins==null?null:DiagnosticOccurrence.sourceRevision(fragmentOrigins.sourceId(),fragmentOrigins.text());
        var moduleCopies = new LinkedHashMap<String,SourceModule>();
        var scopeCopies = new IdentityHashMap<SymbolTable,SymbolTable>();
        new TreeMap<>(engine.modules).forEach((path,m) -> {
            if(previous!=null && previous.engine.modules.get(path)==m) {
                moduleCopies.put(path,previous.modules.get(path));
                return;
            }
            CheckResult c=m.checks();
            var scopes=new LinkedHashMap<StatementNode,SymbolTable>();
            c.scopeMap().forEach((n,s)->scopes.put(n,SymbolTable.immutableCopy(s,scopeCopies)));
            var classes=new LinkedHashMap<ClassDeclaration,SymbolTable>();
            c.classScopes().forEach((n,s)->classes.put(n,SymbolTable.immutableCopy(s,scopeCopies)));
            var copy=new CheckResult(Map.copyOf(c.typeMap()),SymbolTable.immutableCopy(c.symbolTable(),scopeCopies),
                Map.copyOf(scopes),List.copyOf(c.diagnostics()),Map.copyOf(classes),Map.copyOf(c.constructedClassDecls()),
                Map.copyOf(c.exactClassDeclarations()),c.narrowedReads(),c.instanceofTargets(),c.assignmentReads(),c.declaredReadTypes(),c.resolvedBindings(),c.selections());
            moduleCopies.put(path,new SourceModule(m.source(),m.ast(),copy));
        });
        modules=Collections.unmodifiableMap(moduleCopies);
        var fingerprint=new SourceAnalysis.RevisionDigest().append("source-api-v1;frontend-v1.6;");
        engine.sources.forEach((path,text)->fingerprint.append(Integer.toString(path.length())).append(':').append(path)
            .append(Integer.toString(text.length())).append(':').append(text));
        fingerprint.append(engine.external.fingerprint());
        if(fragmentOrigins!=null)fingerprint.append(fragmentOrigins.toString()).append(';')
            .append(String.valueOf(engine.fragmentKind)).append(';').append(String.valueOf(engine.fragmentMode));
        revision=new Revision(fingerprint.finish());
        diagnostics=engine.diagnostics.stream().map(this::diagnostic).toList();
        engine.external.sealed=true;
        indexBase=previous!=null&&previous.indexed?previous:null;
        fragmentRoot=payload==null?null:rootHandle(indexBase,payload);
    }

    private NodeRef<?> rootHandle(Snapshot previous,Object payload) {
        String module=fragmentOrigins.module();
        long id=0;
        for(var entry:modules.entrySet()) {
            String path=entry.getKey();
            if(path.equals(module)) {
                long local=ordinal(entry.getValue().ast(),payload,new long[1]);
                // The declaration-fragment ProgramNode follows its module's ordinary syntax.
                if(local<0&&payload==engine.declarationFragment)local=countNodes(entry.getValue().ast());
                if(local<0)throw new IllegalStateException("Fragment root is not in the checked module");
                return new NodeRef<>(revision,module,id+local);
            }
            id+=previous!=null&&previous.modules.get(path)==entry.getValue()
                ? previous.moduleNodes.get(path).size() : countNodes(entry.getValue().ast());
        }
        throw new IllegalStateException("Missing fragment module");
    }

    private static long ordinal(Object node,Object target,long[] next) {
        long id=next[0]++;
        if(node==target)return id;
        for(Object child:SourceSyntax.children(node)) {
            long found=ordinal(child,target,next);
            if(found>=0)return found;
        }
        return -1;
    }
    private static long countNodes(Object node) {
        long[] count={0};
        SourceSyntax.walk(node,ignored->count[0]++);
        return count[0];
    }

    void ensureIndexed() {
        if(indexed)return;
        synchronized(this) {
            if(indexed)return;
            buildIndex(indexBase);
            indexBase=null;
            indexed=true;
        }
    }

    private void buildIndex(Snapshot previous) {
        modules.forEach((path,m)->positions.put(path,previous!=null && previous.modules.get(path)==m
            ? previous.positions.get(path) : new SourcePrinter.Positions(m.source())));
        var reused=new HashSet<String>();
        modules.forEach((module,m)->{
            if(previous!=null && previous.modules.get(module)==m) {
                reused.add(module);
                var ordered=previous.moduleNodes.get(module);
                moduleNodes.put(module,ordered);
                for(Object node:ordered) {
                    NodeRef<?> old=previous.handles.get(node),ref=new NodeRef<>(revision,module,nodes.size());
                    nodes.put(ref,previous.nodes.get(old));syntax.put(ref,node);handles.put(node,ref);
                    scopes.put(node,previous.scopes.get(node));
                }
            } else {
                var ordered=new ArrayList<Object>();moduleNodes.put(module,ordered);
                index(m.ast(),module,m.checks().symbolTable());
                if(engine.declarationFragment!=null && module.equals(fragmentOrigins.module())) {
                    var payload=engine.declarationFragment;
                    NodeRef<?> ref=new NodeRef<>(revision,module,nodes.size());
                    nodes.put(ref,payload.span().range());syntax.put(ref,payload);handles.put(payload,ref);
                    scopes.put(payload,m.checks().symbolTable());ordered.add(payload);
                }
                moduleNodes.put(module,List.copyOf(ordered));
            }
        });
        modules.forEach((module,m)->{
            if(!reused.contains(module))declare(m.ast(),module);
            else for(Object node:moduleNodes.get(module)) {
                BindingRef old=previous.declarations.get(node);
                if(old==null)continue;
                BindingRef binding=new BindingRef(revision,module,ref(node).id());
                bindings.put(binding,new Binding(ref(node),previous.bindings.get(old).type()));
                declarations.put(node,binding);
                Span span=node instanceof TryStatement t?t.catchVarSpan():SourceSyntax.span(node);
                declarationRanges.put(span.range(),binding);
                references.add(new Reference(ref(node),ReferenceKind.DECLARATION,Optional.of(binding),SourceSyntax.span(node).range()));
            }
        });
        if(previous!=null)previous.symbolTargets.forEach((symbol,old)->{
            if(reused.contains(old.module())) {
                BindingRef binding=declarations.get(previous.syntax.get(previous.bindings.get(old).declaration()));
                if(binding!=null)symbolTargets.put(symbol,binding);
            }
        });
        // Rebase every handle into this revision, including cross-module targets.
        // Reuse is dependency-closed: no reused index refers to a changed declaration.
        modules.forEach((module,m)->{
            if(!reused.contains(module))reference(m.ast(),module,null,false);
            else {
                for(Object node:moduleNodes.get(module)) {
                    BindingRef old=previous.targets.get(previous.handles.get(node));
                    if(old!=null)targets.put(ref(node),rebase(previous,old));
                }
                for(Reference old:previous.moduleReferences.get(module))if(old.kind()!=ReferenceKind.DECLARATION)references.add(new Reference(
                    ref(previous.syntax.get(old.occurrence())),old.kind(),old.target().map(b->rebase(previous,b)),old.range()));
            }
        });
        modules.keySet().forEach(module->moduleReferences.put(module,new ArrayList<>()));
        references.forEach(r->moduleReferences.get(r.occurrence().module()).add(r));
        moduleReferences.replaceAll((module,values)->List.copyOf(values));
        references.forEach(reference->reference.target().ifPresent(binding->
            bindingReferences.computeIfAbsent(binding,k->new ArrayList<>()).add(reference)));
        modules.forEach((module,m)->moduleNodes.get(module).forEach(n->{if(n instanceof CallExpr call) calls.put(ref(call),callTarget(call));}));
        propagateValidity();
        for(String module:modules.keySet()) {
            if(reused.contains(module)) {
                tokens.put(module,previous.tokens(module));
                tokenPositions.put(module,previous.tokenPositions.get(module));
                continue;
            }
            var byOffset=new TreeMap<Integer,deal.lexer.Token>();
            tokens(module).forEach(token->byOffset.put(token.startScalarOffset(),token));
            tokenPositions.put(module,Collections.unmodifiableNavigableMap(byOffset));
        }
        if(fragmentRoot!=null&&!fragmentRoot.equals(ref(fragmentPayload)))
            throw new IllegalStateException("Fragment root ordinal disagrees with indexing");
    }
    private void propagateValidity() {
        var dependents=new HashMap<NodeRef<?>,Set<NodeRef<?>>>();
        var nominal=new HashMap<deal.identity.CanonicalClassIdentity,NodeRef<?>>();
        bindings.values().forEach(b->{if(b.type() instanceof Type.Class c && syntax.get(b.declaration()) instanceof ClassDeclaration)
            nominal.put(c.identity(),b.declaration());});
        syntax.forEach((ref,node)->{
            var checked=modules.get(ref.module()).checks();
            var parsed=engine.parsed.get(ref.module());
            if(checked.selections().invalid().contains(node)||engine.invalidShape.contains(node)
                ||engine.invalidFragment&&ref.module().equals(fragmentOrigins.module())
                ||!parsed.lex().diagnostics().isEmpty()||!parsed.parse().diagnostics().isEmpty()) invalid.add(ref);
            for(Object child:SourceSyntax.children(node))dependency(dependents,ref,ref(child));
            if(node instanceof ExpressionNode e)typeValidity(checked.typeMap().get(e),ref,nominal,dependents);
            if(node instanceof TypeNode t)typeValidity(checked.selections().annotations().get(t),ref,nominal,dependents);
        });
        bindings.values().forEach(b->{if(!(syntax.get(b.declaration()) instanceof ImportDeclaration))typeValidity(b.type(),b.declaration(),nominal,dependents);});
        references.forEach(r->r.target().ifPresent(b->dependency(dependents,r.occurrence(),bindings.get(b).declaration())));
        calls.forEach((call,target)->target.candidates().forEach(b->dependency(dependents,call,bindings.get(b).declaration())));
        var pending=new ArrayDeque<>(invalid);
        while(!pending.isEmpty())for(var consumer:dependents.getOrDefault(pending.removeFirst(),Set.of()))
            if(invalid.add(consumer))pending.addLast(consumer);
    }
    private static void dependency(Map<NodeRef<?>,Set<NodeRef<?>>> dependents,NodeRef<?> consumer,NodeRef<?> producer){
        if(producer!=null&&!producer.equals(consumer))dependents.computeIfAbsent(producer,k->new HashSet<>()).add(consumer);
    }
    private void typeValidity(Type type,NodeRef<?> owner,Map<deal.identity.CanonicalClassIdentity,NodeRef<?>> nominal,
            Map<NodeRef<?>,Set<NodeRef<?>>> dependents){
        if(type==Type.Error.INSTANCE)invalid.add(owner);
        else if(type instanceof Type.Class c)dependency(dependents,owner,nominal.get(c.identity()));
        else if(type instanceof Type.Array a)typeValidity(a.element(),owner,nominal,dependents);
        else if(type instanceof Type.Nullable n)typeValidity(n.inner(),owner,nominal,dependents);
        else if(type instanceof Type.Func f){f.paramTypes().forEach(t->typeValidity(t,owner,nominal,dependents));typeValidity(f.returnType(),owner,nominal,dependents);}
    }
    @Override public boolean valid(NodeRef<?> ref){ensureIndexed();validate(ref);return !invalid.contains(ref);}
    private BindingRef rebase(Snapshot previous,BindingRef old) {
        Object declaration=previous.syntax.get(previous.bindings.get(old).declaration());
        BindingRef result=declarations.get(declaration);
        if(result==null)throw new IllegalStateException("Reused reference lost its defining declaration");
        return result;
    }
    @Override public Revision revision(){return revision;}
    @Override public Map<String,SourceModule> modules(){return modules;}
    @Override public Map<NodeRef<?>,DiagnosticRange> nodes(){ensureIndexed();return Collections.unmodifiableMap(nodes);}
    @Override public List<CompilerDiagnostic> diagnostics(){return diagnostics;}
    private CompilerDiagnostic diagnostic(CompilerDiagnostic original){
        DiagnosticRange range=(DiagnosticRange)remapEvidence(original.range());
        var notes=original.notes().stream().map(n->(DiagnosticNote)remapEvidence(n)).toList();
        var mapped=new CompilerDiagnostic(original.code(),original.severity(),original.message(),range,notes,original.diagnosticCode(),
            original.missingSymbols(),(DiagnosticFacts)remapEvidence(original.facts()),null,null);
        String text=range.authoredRevision()!=null?fragmentOrigins.text():
            modules.containsKey(range.file())?modules.get(range.file()).source():null;
        if(text==null)return mapped;
        var revisions=new TreeMap<String,String>();
        modules.forEach((file,module)->revisions.put(file,DiagnosticOccurrence.sourceRevision(file,module.source())));
        if(fragmentOrigins!=null&&!modules.containsKey(fragmentOrigins.sourceId()))revisions.put(fragmentOrigins.sourceId(),fragmentRevision);
        return mapped.withExcerpt(DiagnosticExcerpt.fromSource(range.file(),text,range))
            .withOccurrence(DiagnosticOccurrence.fromSource(range.file(),text,mapped).withSourceRevisions(revisions));
    }
    private Object remapEvidence(Object value){
        if(value==null||fragmentOrigins==null)return value;
        if(value instanceof DiagnosticRange range)return authoredRange(range).orElse(range);
        if(value instanceof List<?> list)return list.stream().map(this::remapEvidence).toList();
        if(!value.getClass().isRecord())return value;
        try{
            var fields=value.getClass().getRecordComponents();Object[] args=new Object[fields.length];Class<?>[] types=new Class<?>[fields.length];
            for(int i=0;i<fields.length;i++){types[i]=fields[i].getType();args[i]=remapEvidence(fields[i].getAccessor().invoke(value));}
            return value.getClass().getConstructor(types).newInstance(args);
        }catch(ReflectiveOperationException error){throw new IllegalStateException("Diagnostic evidence projection",error);}
    }
    Optional<DiagnosticRange> authoredRange(DiagnosticRange range){
        var f=fragmentOrigins;
        if(f!=null&&range.authoredRevision()==null&&range.origin()==RangeOrigin.SOURCE&&range.file().equals(f.module())
            &&range.startScalarOffset()>=f.start()&&range.endScalarOffset()<=f.end())
            return Optional.of(fragmentPositions.range(f.sourceId(),range.startScalarOffset()-f.start(),range.endScalarOffset()-f.start())
                .inAuthoredFragment(fragmentRevision));
        return Optional.empty();
    }
    @Override public List<Reference> references(){ensureIndexed();return List.copyOf(references);}
    @Override @SuppressWarnings("unchecked") public <N>N node(NodeRef<N> ref){
        if(ref.equals(fragmentRoot))return (N)fragmentPayload;
        ensureIndexed();validate(ref);return (N)syntax.get(ref);
    }
    @Override public Binding binding(BindingRef ref){
        ensureIndexed();
        if(!revision.equals(ref.revision())||!bindings.containsKey(ref))throw new IllegalArgumentException("Foreign/stale binding");
        return bindings.get(ref);
    }
    @Override public Type type(NodeRef<ExpressionNode> ref){
        ExpressionNode expr=node(ref);
        return modules.get(ref.module()).checks().typeMap().getOrDefault(expr,Type.Error.INSTANCE);
    }
    @Override public CallTarget resolvedCall(NodeRef<CallExpr> ref){ensureIndexed();validate(ref);return calls.getOrDefault(ref,unresolved());}
    void validate(NodeRef<?> ref){
        if(!revision.equals(ref.revision())||!syntax.containsKey(ref))throw new IllegalArgumentException("Foreign/stale node");
    }
    @SuppressWarnings("unchecked") <N>NodeRef<N> ref(N node){
        NodeRef<?> ref=handles.get(node);if(ref==null)throw new IllegalArgumentException("Foreign syntax");return (NodeRef<N>)ref;
    }
    List<deal.lexer.Token> tokens(String module){return tokens.computeIfAbsent(module,m->SourceSyntax.tokens(modules.get(m).source(),m));}
    Collection<deal.lexer.Token> tokens(String module,int start,int end){
        return tokenPositions.get(module).subMap(start,true,end,true).values();
    }
    Map<String,String> sources(){var out=new LinkedHashMap<String,String>();modules.forEach((p,m)->out.put(p,m.source()));return out;}
    BindingRef target(Object node){return targets.get(handles.get(node));}
    Type typeOf(ExpressionNode n){return module(n).checks().typeMap().getOrDefault(n,Type.Error.INSTANCE);}
    Span envelope(Object node){return node instanceof ExpressionNode e?engine.envelope(e):SourceSyntax.span(node);}
    int start(Object node){return envelope(node).startScalarOffset();}
    int end(Object node){return envelope(node).endScalarOffset();}
    SourceModule module(Object n){return modules.get(ref(n).module());}
    String bindingName(BindingRef ref){return SourceSyntax.name(node(binding(ref).declaration()));}

    private void index(Object node,String module,SymbolTable scope){
        CheckResult checks=modules.get(module).checks();
        if(node instanceof StatementNode s)scope=checks.scopeMap().getOrDefault(s,scope);
        if(node instanceof FunctionExpr f)scope=checks.scopeMap().getOrDefault(f.body(),scope);
        NodeRef<?> ref=new NodeRef<>(revision,module,nodes.size());
        nodes.put(ref,SourceSyntax.span(node).range());syntax.put(ref,node);handles.put(node,ref);scopes.put(node,scope);
        moduleNodes.get(module).add(node);
        if(node instanceof ForOfStatement loop) {
            SymbolTable bodyScope=checks.scopeMap().get(loop.body());
            if(bodyScope!=null)scopes.put(node,bodyScope);
        }
        for(Object child:SourceSyntax.children(node)) {
            SymbolTable childScope=scope;
            if(node instanceof FunctionDeclaration||node instanceof FunctionExpr) {
                if(child instanceof TypeNode ||child instanceof Parameter)childScope=scope.parent()==null?scope:scope.parent();
            }
            index(child,module,childScope);
        }
    }
    private void declare(Object node,String module){
        if(node instanceof FunctionDeclaration || node instanceof ClassDeclaration || node instanceof VariableDeclaration
            ||node instanceof Parameter ||node instanceof ImportDeclaration ||node instanceof ClassField
            ||node instanceof ForOfStatement ||node instanceof TryStatement ||node instanceof FunctionExpr) {
            Type type=Type.Error.INSTANCE;
            Symbol symbol=modules.get(module).checks().selections().declarations().get(node);
            if(node instanceof ClassField f){
                type=modules.get(module).checks().selections().annotations().getOrDefault(f.type(),Type.Error.INSTANCE);
            } else if(node instanceof FunctionDeclaration function) {
                type=symbol==null?Type.Error.INSTANCE:SourceAnalysis.symbolType(symbol);
            } else if(node instanceof FunctionExpr f)type=typeOf(f);
            else if(symbol!=null)type=SourceAnalysis.symbolType(symbol);
            if(type==null && node instanceof VariableDeclaration v && v.initializer()!=null)type=typeOf(v.initializer());
            if(type==null)type=Type.Error.INSTANCE;
            BindingRef binding=new BindingRef(revision,module,ref(node).id());
            bindings.put(binding,new Binding(ref(node),type));declarations.put(node,binding);
            if(symbol!=null&&!(node instanceof ClassField))symbolTargets.put(symbol,binding);
            targets.put(ref(node),binding);
            Span declarationSpan=node instanceof TryStatement t?t.catchVarSpan():SourceSyntax.span(node);
            declarationRanges.put(declarationSpan.range(),binding);
            references.add(new Reference(ref(node),ReferenceKind.DECLARATION,Optional.of(binding),SourceSyntax.span(node).range()));
        }
        SourceSyntax.children(node).forEach(n->declare(n,module));
    }
    private static boolean inside(Object inner,Object outer){
        Span a=SourceSyntax.span(inner),b=SourceSyntax.span(outer);
        return a.file().equals(b.file())&&a.startScalarOffset()>=b.startScalarOffset()&&a.endScalarOffset()<=b.endScalarOffset();
    }
    private BindingRef symbolBinding(Symbol symbol){
        if(symbol==null)return null;
        BindingRef exact=symbolTargets.get(symbol);if(exact!=null)return exact;
        if(symbol instanceof Symbol.FunctionSymbol f&&f.declaration()!=null)return declarations.get(f.declaration());
        DiagnosticRange range=switch(symbol){
            case Symbol.VariableSymbol v->v.declarationRange();
            case Symbol.ClassSymbol c->c.declarationRange();
            case Symbol.ModuleSymbol m->m.importSpan().range();
            default->null;
        };
        if(range==null)return null;
        BindingRef result=declarationRanges.get(range);
        if(result!=null)symbolTargets.put(symbol,result);
        return result;
    }
    private BindingRef memberBinding(MemberAccessExpr n){
        Object selected=module(n).checks().selections().members().get(n);
        return selected instanceof Symbol symbol?symbolBinding(symbol):declarations.get(selected);
    }
    private void add(Object node,ReferenceKind kind,BindingRef target){
        if(target!=null)targets.put(ref(node),target);
        references.add(new Reference(ref(node),kind,Optional.ofNullable(target),SourceSyntax.span(node).range()));
    }
    private void reference(Object node,String module,Object parent,boolean write){
        SymbolTable scope=scopes.get(node);
        if(node instanceof IdentifierExpr id) {
            Symbol binding=modules.get(module).checks().resolvedBindings().get(id);
            if(binding==null&&(!modules.get(module).checks().typeMap().containsKey(id)
                ||scope.resolve(id.name()) instanceof Symbol.ModuleSymbol))binding=scope.resolve(id.name());
            add(node,write?ReferenceKind.WRITE:ReferenceKind.READ,symbolBinding(binding));
        }
        else if(node instanceof NamedType t){
            Symbol symbol=modules.get(module).checks().selections().types().get(t);
            if(symbol instanceof Symbol.ClassSymbol)add(node,ReferenceKind.TYPE,symbolBinding(symbol));
        } else if(node instanceof QualifiedType t){
            var selections=modules.get(module).checks().selections();
            add(node,ReferenceKind.TYPE,symbolBinding(selections.types().get(t)));
            Symbol symbol=selections.namespaces().get(t);
            if(symbol!=null)add(node,ReferenceKind.IMPORT,symbolBinding(symbol));
        } else if(node instanceof MemberAccessExpr member)add(node,write?ReferenceKind.WRITE:ReferenceKind.FIELD,memberBinding(member));
        else if(node instanceof Property property){
            Symbol.ClassSymbol cls=parent instanceof ObjectLiteralExpr o?modules.get(module).checks().exactClassDeclarations().get(o):null;
            if(cls==null&&parent instanceof ObjectLiteralExpr o) {
                ClassDeclaration declaration=modules.get(module).checks().constructedClassDecls().get(o);
                if(declaration!=null)for(ClassField field:declaration.fields())if(field.name().equals(property.staticName()))add(node,ReferenceKind.FIELD,declarations.get(field));
            }
            if(cls!=null)for(ClassField field:cls.fields())if(field.name().equals(property.staticName()))add(node,ReferenceKind.FIELD,declarations.get(field));
        } else if(node instanceof ImportDeclaration)add(node,ReferenceKind.IMPORT,declarations.get(node));
        else if(node instanceof CallExpr call) {
            // Callee is visited first; CALL occurrence added after traversal below.
        }
        if(node instanceof AssignmentExpr a){
            reference(a.target(),module,a,true);
            if(a.operator()!=AssignmentOperator.ASSIGN)add(a.target(),ReferenceKind.READ,target(a.target()));
            if(!a.operator().update())reference(a.value(),module,a,false);
            return;
        }
        if(node instanceof DeleteStatement d){reference(d.target(),module,d,true);return;}
        for(Object child:SourceSyntax.children(node))reference(child,module,node,false);
        if(node instanceof HasExpr has&&has.key() instanceof LiteralExpr) {
            Symbol.ClassSymbol cls=modules.get(module).checks().exactClassDeclarations().get(has.object());
            if(cls!=null)for(ClassField field:cls.fields())if(field.name().equals(has.field()))add(has.key(),ReferenceKind.FIELD,declarations.get(field));
        }
        if(node instanceof CallExpr call)add(call,ReferenceKind.CALL,target(call.callee()));
    }
    private CallTarget callTarget(CallExpr call){
        Object selection=module(call).checks().selections().callees().get(call);
        BindingRef callee=selection instanceof Symbol symbol?symbolBinding(symbol):declarations.get(selection);
        if(callee!=null){
            Object declaration=syntax.get(bindings.get(callee).declaration());
            if(declaration instanceof FunctionDeclaration ||declaration instanceof FunctionExpr)
                return new CallTarget(Dispatch.STATIC,Set.of(callee),Optional.empty(),true);
            return new CallTarget(Dispatch.DYNAMIC,Set.of(callee),Optional.empty(),false);
        }
        IntrinsicOperation operation=module(call).checks().selections().intrinsics().get(call);
        if(operation!=null)
            return new CallTarget(Dispatch.INTRINSIC,Set.of(),Optional.of(operation.id()),true);
        return unresolved();
    }
    private static CallTarget unresolved(){return new CallTarget(Dispatch.UNRESOLVED,Set.of(),Optional.empty(),false);}
}
