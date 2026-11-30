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
    final Map<BindingRef,Binding> bindings = new LinkedHashMap<>();
    final IdentityHashMap<Object,BindingRef> declarations = new IdentityHashMap<>();
    final IdentityHashMap<Object,SymbolTable> scopes = new IdentityHashMap<>();
    final IdentityHashMap<Symbol,BindingRef> symbolTargets=new IdentityHashMap<>();
    final Map<String,List<deal.lexer.Token>> tokens=new java.util.concurrent.ConcurrentHashMap<>();
    final Map<NodeRef<?>,BindingRef> targets = new LinkedHashMap<>();
    final Map<NodeRef<CallExpr>,CallTarget> calls = new LinkedHashMap<>();
    final List<Reference> references = new ArrayList<>();
    final List<CompilerDiagnostic> diagnostics;
    final SourceAnalysis.FragmentOrigins fragmentOrigins;
    final Map<String,SourcePrinter.Positions> positions=new HashMap<>();
    final SourcePrinter.Positions fragmentPositions;

    Snapshot(SourceAnalysis.Engine engine) {
        this.engine=engine;
        this.fragmentOrigins=engine.fragmentOrigins;
        this.fragmentPositions=fragmentOrigins==null?null:new SourcePrinter.Positions(fragmentOrigins.text());
        var moduleCopies = new LinkedHashMap<String,SourceModule>();
        var scopeCopies = new IdentityHashMap<SymbolTable,SymbolTable>();
        new TreeMap<>(engine.modules).forEach((path,m) -> {
            CheckResult c=m.checks();
            var scopes=new LinkedHashMap<StatementNode,SymbolTable>();
            c.scopeMap().forEach((n,s)->scopes.put(n,SymbolTable.immutableCopy(s,scopeCopies)));
            var classes=new LinkedHashMap<ClassDeclaration,SymbolTable>();
            c.classScopes().forEach((n,s)->classes.put(n,SymbolTable.immutableCopy(s,scopeCopies)));
            var copy=new CheckResult(Map.copyOf(c.typeMap()),SymbolTable.immutableCopy(c.symbolTable(),scopeCopies),
                Map.copyOf(scopes),List.copyOf(c.diagnostics()),Map.copyOf(classes),Map.copyOf(c.constructedClassDecls()),
                Map.copyOf(c.exactClassDeclarations()),c.narrowedReads(),c.instanceofTargets(),c.assignmentReads(),c.declaredReadTypes(),c.resolvedBindings());
            moduleCopies.put(path,new SourceModule(m.source(),m.ast(),copy));
        });
        modules=Collections.unmodifiableMap(moduleCopies);
        modules.forEach((path,m)->positions.put(path,new SourcePrinter.Positions(m.source())));
        var fingerprint=new StringBuilder("source-api-v1;frontend-v1.6;");
        engine.sources.forEach((path,text)->fingerprint.append(path.length()).append(':').append(path)
            .append(text.length()).append(':').append(text));
        fingerprint.append(engine.external.fingerprint());
        if(fragmentOrigins!=null)fingerprint.append(fragmentOrigins);
        revision=new Revision(SourceAnalysis.digest(fingerprint.toString()));
        diagnostics=engine.diagnostics.stream().map(this::diagnostic).toList();
        modules.forEach((module,m)->index(m.ast(),module,m.checks().symbolTable()));
        modules.forEach((module,m)->declare(m.ast(),module));
        modules.forEach((module,m)->reference(m.ast(),module,null,false));
        modules.forEach((module,m)->SourceSyntax.walk(m.ast(),n->{if(n instanceof CallExpr call) calls.put(ref(call),callTarget(call));}));
        for(String module:modules.keySet())tokens(module);
        engine.external.sealed=true;
    }
    @Override public Revision revision(){return revision;}
    @Override public Map<String,SourceModule> modules(){return modules;}
    @Override public Map<NodeRef<?>,DiagnosticRange> nodes(){return Collections.unmodifiableMap(nodes);}
    @Override public List<CompilerDiagnostic> diagnostics(){return diagnostics;}
    private CompilerDiagnostic diagnostic(CompilerDiagnostic original){
        DiagnosticRange range=(DiagnosticRange)remapEvidence(original.range());
        var notes=original.notes().stream().map(n->(DiagnosticNote)remapEvidence(n)).toList();
        var mapped=new CompilerDiagnostic(original.code(),original.severity(),original.message(),range,notes,original.diagnosticCode(),
            original.missingSymbols(),(DiagnosticFacts)remapEvidence(original.facts()),null,null);
        String text=fragmentOrigins!=null&&range.file().equals(fragmentOrigins.sourceId())?fragmentOrigins.text():
            modules.containsKey(range.file())?modules.get(range.file()).source():null;
        if(text==null)return mapped;
        return mapped.withExcerpt(DiagnosticExcerpt.fromSource(range.file(),text,range))
            .withOccurrence(DiagnosticOccurrence.fromSource(range.file(),text,mapped));
    }
    private Object remapEvidence(Object value){
        if(value==null||fragmentOrigins==null)return value;
        if(value instanceof DiagnosticRange range){
            var f=fragmentOrigins;
            if(range.origin()==RangeOrigin.SOURCE&&range.file().equals(f.module())
                &&range.startScalarOffset()>=f.start()&&range.endScalarOffset()<=f.end())
                return fragmentPositions.range(f.sourceId(),range.startScalarOffset()-f.start(),range.endScalarOffset()-f.start());
            return range;
        }
        if(value instanceof List<?> list)return list.stream().map(this::remapEvidence).toList();
        if(!value.getClass().isRecord())return value;
        try{
            var fields=value.getClass().getRecordComponents();Object[] args=new Object[fields.length];Class<?>[] types=new Class<?>[fields.length];
            for(int i=0;i<fields.length;i++){types[i]=fields[i].getType();args[i]=remapEvidence(fields[i].getAccessor().invoke(value));}
            return value.getClass().getConstructor(types).newInstance(args);
        }catch(ReflectiveOperationException error){throw new IllegalStateException("Diagnostic evidence projection",error);}
    }
    @Override public List<Reference> references(){return List.copyOf(references);}
    @Override @SuppressWarnings("unchecked") public <N>N node(NodeRef<N> ref){
        validate(ref);return (N)syntax.get(ref);
    }
    @Override public Binding binding(BindingRef ref){
        if(!revision.equals(ref.revision())||!bindings.containsKey(ref))throw new IllegalArgumentException("Foreign/stale binding");
        return bindings.get(ref);
    }
    @Override public Type type(NodeRef<ExpressionNode> ref){
        ExpressionNode expr=node(ref);
        return modules.get(ref.module()).checks().typeMap().getOrDefault(expr,Type.Error.INSTANCE);
    }
    @Override public CallTarget resolvedCall(NodeRef<CallExpr> ref){node(ref);return calls.getOrDefault(ref,unresolved());}
    void validate(NodeRef<?> ref){
        if(!revision.equals(ref.revision())||!syntax.containsKey(ref))throw new IllegalArgumentException("Foreign/stale node");
    }
    @SuppressWarnings("unchecked") <N>NodeRef<N> ref(N node){
        NodeRef<?> ref=handles.get(node);if(ref==null)throw new IllegalArgumentException("Foreign syntax");return (NodeRef<N>)ref;
    }
    List<deal.lexer.Token> tokens(String module){return tokens.computeIfAbsent(module,m->SourceSyntax.tokens(modules.get(m).source(),m));}
    Map<String,String> sources(){var out=new LinkedHashMap<String,String>();modules.forEach((p,m)->out.put(p,m.source()));return out;}
    BindingRef target(Object node){return targets.get(handles.get(node));}
    Type typeOf(ExpressionNode n){return type(ref(n));}
    SourceModule module(Object n){return modules.get(ref(n).module());}
    String bindingName(BindingRef ref){return SourceSyntax.name(node(binding(ref).declaration()));}

    private void index(Object node,String module,SymbolTable scope){
        CheckResult checks=modules.get(module).checks();
        if(node instanceof StatementNode s)scope=checks.scopeMap().getOrDefault(s,scope);
        if(node instanceof FunctionExpr f)scope=checks.scopeMap().getOrDefault(f.body(),scope);
        NodeRef<?> ref=new NodeRef<>(revision,module,nodes.size());
        nodes.put(ref,SourceSyntax.span(node).range());syntax.put(ref,node);handles.put(node,ref);scopes.put(node,scope);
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
            SymbolTable scope=scopes.get(node);String name=SourceSyntax.name(node);
            Symbol symbol=name==null?null:scope.resolve(name);
            if(node instanceof ForOfStatement f)symbol=scopes.get(f.body()).resolve(f.varName());
            if(node instanceof TryStatement t)symbol=scopes.get(t.catchBlock()).resolve(t.catchVar());
            if(node instanceof Parameter) {
                for(Object candidate:syntax.values()) {
                    List<Parameter> params=candidate instanceof FunctionDeclaration f?f.params():candidate instanceof FunctionExpr f?f.params():List.of();
                    if(params.stream().anyMatch(p->p==node)) {
                        Block body=candidate instanceof FunctionDeclaration f?f.body():((FunctionExpr)candidate).body();
                        if(body!=null)symbol=scopes.get(body).resolve(name);
                        break;
                    }
                }
            }
            if(node instanceof ClassField f){
                NameResolver names=engine.resolvers.get(module);names.setCurrentScope(scope);type=names.resolveTypeNode(f.type());
            } else if(node instanceof FunctionDeclaration function) {
                for(SymbolTable candidate=scopes.get(node);candidate!=null;candidate=candidate.parent()) {
                    Symbol local=candidate.resolveLocal(function.name());
                    if(local instanceof Symbol.FunctionSymbol declared&&declared.declaration()==node){symbol=local;break;}
                }
                type=symbol==null?Type.Error.INSTANCE:SourceAnalysis.symbolType(symbol);
            } else if(node instanceof FunctionExpr f)type=typeOf(f);
            else if(symbol!=null)type=SourceAnalysis.symbolType(symbol);
            if(type==null && node instanceof VariableDeclaration v)type=typeOf(v.initializer());
            if(type==null)type=Type.Error.INSTANCE;
            BindingRef binding=new BindingRef(revision,module,ref(node).id());
            bindings.put(binding,new Binding(ref(node),type));declarations.put(node,binding);
            if(symbol!=null&&!(node instanceof ClassField))symbolTargets.put(symbol,binding);
            targets.put(ref(node),binding);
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
        for(var e:bindings.entrySet()){
            Object n=node(e.getValue().declaration());Span s=SourceSyntax.span(n);
            if(n instanceof TryStatement t)s=t.catchVarSpan();
            if(s.file().equals(range.file())&&s.startScalarOffset()==range.startScalarOffset())return e.getKey();
        }
        return null;
    }
    private BindingRef memberBinding(MemberAccessExpr n){
        SymbolTable scope=scopes.get(n);
        if(n.object() instanceof IdentifierExpr id && scope.resolve(id.name()) instanceof Symbol.ModuleSymbol module) {
            Symbol.FunctionSymbol f=module.functionSymbols().get(n.field());
            if(f!=null)return symbolBinding(f);
            Symbol.ClassSymbol c=module.classSymbols().get(n.field());
            if(c!=null)return symbolBinding(c);
        }
        Symbol.ClassSymbol cls=module(n).checks().exactClassDeclarations().get(n.object());
        if(cls!=null)for(ClassField f:cls.fields())if(f.name().equals(n.field()))return declarations.get(f);
        return null;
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
            Symbol symbol=scope.resolve(t.name());if(symbol instanceof Symbol.ClassSymbol)add(node,ReferenceKind.TYPE,symbolBinding(symbol));
        } else if(node instanceof QualifiedType t){
            Symbol symbol=scope.resolve(t.moduleName());BindingRef target=null;
            if(symbol instanceof Symbol.ModuleSymbol m)target=symbolBinding(m.classSymbols().get(t.typeName()));
            add(node,ReferenceKind.TYPE,target);
            if(symbol instanceof Symbol.ModuleSymbol)add(node,ReferenceKind.IMPORT,symbolBinding(symbol));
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
        BindingRef callee=target(call.callee());
        if(callee!=null){
            Object declaration=node(binding(callee).declaration());
            if(declaration instanceof FunctionDeclaration ||declaration instanceof FunctionExpr)
                return new CallTarget(Dispatch.STATIC,Set.of(callee),Optional.empty(),true);
            return new CallTarget(Dispatch.DYNAMIC,Set.of(callee),Optional.empty(),false);
        }
        // Checked intrinsic dispatch, not an arbitrary same-spelled field.
        ExpressionNode expr=call.callee();
        if(expr instanceof IdentifierExpr id&&scopes.get(expr).resolve(id.name()) instanceof Symbol.IntrinsicSymbol)
            return new CallTarget(Dispatch.INTRINSIC,Set.of(),Optional.of(id.name()),typeOf(call)!=Type.Error.INSTANCE);
        if(expr instanceof MemberAccessExpr member){
            Type receiver=typeOf(member.object());
            String prefix=receiver instanceof Type.Array?"Array.prototype":receiver==Type.String.INSTANCE?"String.prototype":null;
            if(member.object() instanceof IdentifierExpr id && scopes.get(id).resolve(id.name()) instanceof Symbol.IntrinsicSymbol)prefix=id.name();
            if(member.object() instanceof IdentifierExpr id
                && deal.checker.BuiltinCall.resolve(id.name(),member.field())!=null
                && !(scopes.get(id).resolve(id.name()) instanceof Symbol.ModuleSymbol))prefix=id.name();
            if(member.object() instanceof IdentifierExpr id && id.name().equals("Object") && member.field().equals("hasOwn"))prefix="Object";
            if(prefix!=null && typeOf(call)!=Type.Error.INSTANCE)
                return new CallTarget(Dispatch.INTRINSIC,Set.of(),Optional.of(prefix+"."+member.field()),true);
        }
        return unresolved();
    }
    private static CallTarget unresolved(){return new CallTarget(Dispatch.UNRESOLVED,Set.of(),Optional.empty(),false);}
}
