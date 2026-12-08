package deal.amend;

import deal.ast.*;
import deal.types.Type;
import java.util.*;

/** Bounded, conservative interprocedural may-effect and heap-origin analysis. */
public final class EffectAnalysis {
    private EffectAnalysis() {}
    private static final int CALL_LIMIT=32, PATH_LIMIT=24, LOOP_LIMIT=32;

    /**
     * Trusted host-memory behavior, never permission or determinism.
     * READ_ONLY reads argument graphs without mutation, retention or source callbacks;
     * it cannot mutate other source storage. An exceptional result is either a fresh
     * Error or an Error reachable from the arguments, never a hidden borrowed alias.
     */
    public enum ExternalMemory { READ_ONLY }

    public static Map<BindingRef,EffectSummary> summarize(SourceSnapshot source,Set<BindingRef> roots) {
        return summarize(source,roots,Map.of());
    }

    /** Contracts are keyed by this snapshot's external declaration bindings, not routing names. */
    public static Map<BindingRef,EffectSummary> summarize(SourceSnapshot source,Set<BindingRef> roots,
            Map<BindingRef,ExternalMemory> externalMemory) {
        Snapshot snapshot=SourceAnalysis.snapshot(source);var out=new LinkedHashMap<BindingRef,EffectSummary>();
        externalMemory=Map.copyOf(externalMemory);
        for(var entry:externalMemory.entrySet()) {
            Binding binding=snapshot.binding(entry.getKey());
            if(!(snapshot.node(binding.declaration()) instanceof FunctionDeclaration function)
                ||!(function.isExternal()||function.body()==null)||!entry.getKey().module().endsWith(".d.deal")
                ||!(binding.type() instanceof Type.Func signature)||!Analysis.scalarBoundary(signature.returnType())||signature.returnType() instanceof Type.Never)
                throw new IllegalArgumentException("External memory contract requires a scalar-result host declaration");
        }
        var ordered=new TreeSet<BindingRef>(Comparator.comparing(BindingRef::module).thenComparingLong(BindingRef::id));
        ordered.addAll(roots);
        for(BindingRef root:ordered) {
            snapshot.binding(root);var analysis=new Analysis(snapshot,externalMemory);Object declaration=snapshot.node(snapshot.binding(root).declaration());
            analysis.invoke(declaration,List.of(),new State(),List.of(),new LinkedHashSet<>());
            out.put(root,analysis.result());
        }
        return Collections.unmodifiableMap(out);
    }
    private static final class State {
        final Map<BindingRef,Set<AccessPath>> variables=new LinkedHashMap<>();
        // Heap slots own their mutable origin sets; expression results may be immutable
        // or shared between fields. Never retain either as mutable analysis storage.
        final Map<AccessPath,LinkedHashSet<AccessPath>> heap=new LinkedHashMap<>();
        void initialize(AccessPath slot,Set<AccessPath> values){heap.put(slot,new LinkedHashSet<>(values));}
        boolean reachable=true;
        State copy(){var s=new State();s.replace(this);return s;}
        void replace(State other){
            if(other==this)return;
            reachable=other.reachable;variables.clear();heap.clear();
            other.variables.forEach((k,v)->variables.put(k,new LinkedHashSet<>(v)));
            other.heap.forEach((k,v)->heap.put(k,new LinkedHashSet<>(v)));
        }
        static State unreachable(){var state=new State();state.reachable=false;return state;}
        void join(State other){
            if(!other.reachable)return;
            if(!reachable){replace(other);return;}
            var bindings=new LinkedHashSet<>(variables.keySet());bindings.addAll(other.variables.keySet());
            for(BindingRef key:bindings){
                AccessPath original=new AccessPath(new HeapRoot.Binding(key),List.of());
                var joined=new LinkedHashSet<>(variables.getOrDefault(key,Set.of(original)));
                joined.addAll(other.variables.getOrDefault(key,Set.of(original)));variables.put(key,joined);
            }
            // An absent heap slot represents its borrowed path, not an empty set.
            var keys=new LinkedHashSet<>(heap.keySet());keys.addAll(other.heap.keySet());
            for(AccessPath key:keys){
                Set<AccessPath> left=heap.get(key),right=other.heap.get(key);
                if(left==null)left=new LinkedHashSet<>(key.root() instanceof HeapRoot.Binding?Set.of(key):Set.of());
                if(right==null)right=key.root() instanceof HeapRoot.Binding?Set.of(key):Set.of();
                var joined=new LinkedHashSet<>(left);joined.addAll(right);heap.put(key,joined);
            }
        }
        @Override public boolean equals(Object other){return other instanceof State s&&reachable==s.reachable&&variables.equals(s.variables)&&heap.equals(s.heap);}
        @Override public int hashCode(){return Objects.hash(reachable,variables,heap);}
    }
    /** Abrupt states never execute the remainder of their lexical block. Loops consume only their own exits. */
    private static final class Exits {
        final State breaks=State.unreachable(),continues=State.unreachable(),returns=State.unreachable();
        void join(Exits other){breaks.join(other.breaks);continues.join(other.continues);returns.join(other.returns);}
    }
    private static final class Handler {
        final State state=State.unreachable();
        final Set<AccessPath> values=new LinkedHashSet<>();
    }
    private static final class Analysis {
        final Snapshot source;
        final Set<AccessPath> reads=new LinkedHashSet<>(),writes=new LinkedHashSet<>(),escapes=new LinkedHashSet<>(),returns=new LinkedHashSet<>();
        final Set<CallTarget> calls=new LinkedHashSet<>();
        final Set<Alias> aliases=new LinkedHashSet<>();final Set<Unknown> unknowns=new LinkedHashSet<>();
        final Map<NodeRef<?>,Set<AccessPath>> results=new LinkedHashMap<>();
        final Map<BindingRef,Set<AccessPath>> captures=new LinkedHashMap<>();
        // A declaration can stand for several runtime cells. Once captured, retain
        // every environment represented by that binding, including later writes.
        final Map<BindingRef,Set<AccessPath>> capturedValues=new LinkedHashMap<>();
        void assign(State state,BindingRef binding,Set<AccessPath> values){
            state.variables.put(binding,new LinkedHashSet<>(values));
            if(capturedValues.containsKey(binding))capturedValues.get(binding).addAll(values);
        }
        final Deque<Handler> handlers=new ArrayDeque<>();
        final Set<HeapRoot> decoded=new LinkedHashSet<>();
        final Map<NodeRef<?>,Boolean> readOnly=new HashMap<>();
        final Map<BindingRef,ExternalMemory> externalMemory;
        final Set<BindingRef> invalidBindings=new LinkedHashSet<>();
        int remaining=100_000;
        boolean admit(Object node){if(remaining-- > 0)return true;unknown(node,UnknownKind.ANALYSIS_LIMIT);return false;}
        void mayThrow(State state,Set<AccessPath> values){
            if(!state.reachable)return;
            Handler handler=handlers.peek();
            if(handler!=null){handler.state.join(state);handler.values.addAll(values);}
        }
        Analysis(Snapshot source,Map<BindingRef,ExternalMemory> externalMemory){
            this.source=source;this.externalMemory=externalMemory;
            var dependencies=new LinkedHashMap<BindingRef,Set<BindingRef>>();
            source.bindings.forEach((binding,fact)->{
                Object declaration=source.node(fact.declaration());Span span=SourceSyntax.span(declaration);
                var used=new LinkedHashSet<BindingRef>();dependencies.put(binding,used);
                SourceSyntax.walk(declaration,node->{
                    BindingRef target=source.target(node),local=source.declarations.get(node);
                    if(target!=null)used.add(target);if(local!=null)used.add(local);
                });
                typeDependencies(fact.type(),used);
                if(fact.type()==Type.Error.INSTANCE&&!(declaration instanceof ImportDeclaration)||source.engine.diagnostics.stream().anyMatch(d->
                    d.severity().equals("error")&&d.file().equals(span.file())
                    &&d.range().startScalarOffset()>=span.startScalarOffset()
                    &&d.range().startScalarOffset()<span.endScalarOffset()))invalidBindings.add(binding);
            });
            boolean changed;
            do { changed=false;
                for(var entry:dependencies.entrySet())if(!invalidBindings.contains(entry.getKey())
                    &&entry.getValue().stream().anyMatch(invalidBindings::contains))changed|=invalidBindings.add(entry.getKey());
            } while(changed);
        }
        void typeDependencies(Type type,Set<BindingRef> used){
            if(type instanceof Type.Array array)typeDependencies(array.element(),used);
            else if(type instanceof Type.Nullable nullable)typeDependencies(nullable.inner(),used);
            else if(type instanceof Type.Func function){function.paramTypes().forEach(t->typeDependencies(t,used));typeDependencies(function.returnType(),used);}
            else if(type instanceof Type.Class cls)source.bindings.forEach((binding,fact)->{
                if(source.node(fact.declaration()) instanceof ClassDeclaration&&fact.type() instanceof Type.Class declared
                    &&declared.identity().equals(cls.identity()))used.add(binding);
            });
        }
        EffectSummary result(){return new EffectSummary(reads,writes,calls,escapes,returns,aliases,unknowns);}
        AccessPath binding(BindingRef binding){return new AccessPath(new HeapRoot.Binding(binding),List.of());}
        void unknown(Object n,UnknownKind kind){unknowns.add(new Unknown(source.ref(n),kind));}
        Set<AccessPath> union(Set<AccessPath> a,Set<AccessPath> b){var result=new LinkedHashSet<>(a);result.addAll(b);return result;}
        Set<AccessPath> step(Set<AccessPath> roots,PathStep step,Object at){
            var out=new LinkedHashSet<AccessPath>();for(AccessPath path:roots){
                if(decoded.contains(path.root())){out.add(new AccessPath(path.root(),List.of()));continue;}
                if(path.steps().size()>=PATH_LIMIT){unknown(at,UnknownKind.ANALYSIS_LIMIT);continue;}
                var steps=new ArrayList<>(path.steps());steps.add(step);out.add(new AccessPath(path.root(),steps));
            }return out;
        }
        Set<AccessPath> dereference(Set<AccessPath> paths,State state){
            var out=new LinkedHashSet<AccessPath>();
            for(AccessPath path:paths){
                Set<AccessPath> values=state.heap.get(path);if(values==null)out.add(path);else out.addAll(values);
                for(var entry:state.heap.entrySet())if(overlaps(path,entry.getKey()))out.addAll(entry.getValue());
            }return out;
        }
        boolean overlaps(AccessPath left,AccessPath right){
            if(!left.root().equals(right.root())||left.steps().size()!=right.steps().size())return false;
            for(int i=0;i<left.steps().size();i++)if(!(left.steps().get(i) instanceof PathStep.Element)
                &&!(right.steps().get(i) instanceof PathStep.Element)&&!left.steps().get(i).equals(right.steps().get(i)))return false;
            return true;
        }
        void alias(Object at,AccessPath slot,Set<AccessPath> targets){if(!targets.isEmpty())aliases.add(new Alias(source.ref(at),slot,targets));}
        boolean aggregate(Type t){return t instanceof Type.Array||t instanceof Type.Class||t instanceof Type.Func||t instanceof Type.Nullable||t instanceof Type.Table||t==Type.Unknown.INSTANCE;}
        Set<AccessPath> allocation(Object at,List<NodeRef<CallExpr>> context){return Set.of(new AccessPath(new HeapRoot.Allocation(source.ref(at),context),List.of()));}
        List<Parameter> parameters(Object n){return n instanceof FunctionDeclaration f?f.params():n instanceof FunctionExpr f?f.params():List.of();}
        Block body(Object n){return n instanceof FunctionDeclaration f?(f.isExternal()?null:f.body()):n instanceof FunctionExpr f?f.body():null;}
        Set<AccessPath> invoke(Object declaration,List<Set<AccessPath>> arguments,State state,List<NodeRef<CallExpr>> context,Set<NodeRef<?>> active){
            if(!admit(declaration))return Set.of();
            if(invalidBindings.contains(source.declarations.get(declaration)))unknown(declaration,UnknownKind.UNRESOLVED_TYPE);
            Block body=body(declaration);
            if(declaration instanceof FunctionDeclaration function && function.isExternal())body=null;
            if(body==null){mayThrow(state,Set.of());unknown(declaration,UnknownKind.UNRESOLVED_CALL);arguments.forEach(this::escape);return Set.of();}
            if(active.contains(source.ref(declaration)) && readOnlyScalar(declaration)) {
                // Whole-root reads cover every recursively reached descendant.
                arguments.forEach(values->reads.addAll(reachable(values,state)));mayThrow(state,Set.of());return Set.of();
            }
            if(context.size()>=CALL_LIMIT||!active.add(source.ref(declaration))){unknown(declaration,UnknownKind.ANALYSIS_LIMIT);arguments.forEach(this::escape);return Set.of();}
            Span declarationSpan=SourceSyntax.span(declaration);
            if(source.engine.diagnostics.stream().anyMatch(d->d.severity().equals("error")&&d.file().equals(declarationSpan.file())
                &&d.range().startScalarOffset()>=declarationSpan.startScalarOffset()&&d.range().startScalarOffset()<declarationSpan.endScalarOffset()))
                unknown(declaration,UnknownKind.UNRESOLVED_TYPE);
            List<Parameter> params=parameters(declaration);
            for(int i=0;i<params.size();i++) {
                BindingRef b=source.declarations.get(params.get(i));
                if(b==null){unknown(params.get(i),UnknownKind.UNRESOLVED_TYPE);continue;}
                Set<AccessPath> value=i<arguments.size()?arguments.get(i):Set.of(binding(b));
                assign(state,b,value);alias(params.get(i),binding(b),value);
            }
            var returned=new LinkedHashSet<AccessPath>();Exits exits=statement(body,state,context,active,returned);
            state.join(exits.returns);
            if(exits.breaks.reachable||exits.continues.reachable)unknown(declaration,UnknownKind.UNSUPPORTED);
            active.remove(source.ref(declaration));return Set.copyOf(returned);
        }
        Exits statement(Object node,State state,List<NodeRef<CallExpr>> context,Set<NodeRef<?>> active,Set<AccessPath> returned){
            var exits=new Exits();
            if(!state.reachable||!admit(node))return exits;
            switch(node) {
                case Block n -> {for(StatementNode child:n.statements()) {
                    exits.join(statement(child,state,context,active,returned));if(!state.reachable)break;
                }}
                case VariableDeclaration n -> {
                    Set<AccessPath> value=n.initializer()==null?Set.of():expression(n.initializer(),state,context,active);BindingRef target=source.declarations.get(n);
                    if(target!=null){assign(state,target,value);alias(n,binding(target),value);}
                }
                case FunctionDeclaration n -> {BindingRef b=source.declarations.get(n);if(b!=null){state.variables.put(b,Set.of(binding(b)));capture(n,b,state);}}
                case ClassDeclaration ignored -> { }
                case ExpressionStatement n -> expression(n.expr(),state,context,active);
                case ReturnStatement n -> {
                    Set<AccessPath> values=n.expr().map(e->expression(e,state,context,active)).orElse(Set.of());
                    returned.addAll(values);if(context.isEmpty()){returns.addAll(values);escape(values,state);}
                    exits.returns.join(state);state.reachable=false;
                }
                case ThrowStatement n -> {
                    Set<AccessPath> value=expression(n.expr(),state,context,active);escape(value,state);
                    mayThrow(state,value);state.reachable=false;
                }
                case DeleteStatement n -> {writes.addAll(storage(n.target(),state,context,active));mayThrow(state,Set.of());}
                case IfStatement n -> {
                    expression(n.condition(),state,context,active);State left=state.copy(),right=state.copy();
                    exits.join(statement(n.thenBlock(),left,context,active,returned));
                    n.elseBranch().ifPresent(branch->exits.join(statement(branch instanceof Either.Left<IfStatement,Block> l?l.value():((Either.Right<IfStatement,Block>)branch).value(),right,context,active,returned)));
                    state.replace(left);state.join(right);
                }
                case WhileStatement n -> exits.join(loop(n,n.condition(),null,n.body(),state,context,active,returned,null,Set.of()));
                case ForStatement n -> {
                    if(n.initializer()!=null)exits.join(statement(n.initializer(),state,context,active,returned));
                    exits.join(loop(n,n.condition(),n.update(),n.body(),state,context,active,returned,null,Set.of()));
                }
                case ForOfStatement n -> {
                    Set<AccessPath> items=expression(n.iterable(),state,context,active);
                    exits.join(loop(n,null,null,n.body(),state,context,active,returned,source.declarations.get(n),items));
                }
                case TryStatement n -> {
                    var handler=new Handler();handlers.push(handler);
                    exits.join(statement(n.tryBlock(),state,context,active,returned));handlers.pop();
                    if(handler.state.reachable){
                        BindingRef b=source.declarations.get(n);
                        if(b!=null){
                            handler.values.add(binding(b));handler.state.variables.put(b,handler.values);alias(n,binding(b),handler.values);
                        }
                        exits.join(statement(n.catchBlock(),handler.state,context,active,returned));state.join(handler.state);
                    }
                }
                case ExportDeclaration n -> exits.join(statement(n.declaration(),state,context,active,returned));
                case ImportDeclaration ignored -> { }
                case BreakStatement ignored -> {exits.breaks.join(state);state.reachable=false;}
                case ContinueStatement ignored -> {exits.continues.join(state);state.reachable=false;}
                default -> unknown(node,UnknownKind.UNSUPPORTED);
            }
            return exits;
        }
        Exits loop(Object at,ExpressionNode condition,ExpressionNode update,Block body,State state,List<NodeRef<CallExpr>> context,Set<NodeRef<?>> active,Set<AccessPath> returned,BindingRef iterator,Set<AccessPath> items){
            var exits=new Exits();State head=state.copy(),after=State.unreachable();
            boolean canFinish=at instanceof ForOfStatement||condition!=null&&!(condition instanceof LiteralExpr literal&&literal.value() instanceof LiteralValue.BooleanLiteral value&&value.value());
            for(int i=0;i<LOOP_LIMIT;i++) {
                State prior=head.copy(),iteration=head.copy();
                if(condition!=null)expression(condition,iteration,context,active);
                if(canFinish)after.join(iteration);
                if(at instanceof ForOfStatement){
                    Set<AccessPath> elements=step(items,new PathStep.Element(),at);reads.addAll(elements);
                    if(at instanceof ForOfStatement loop&&source.typeOf(loop.iterable()) instanceof Type.Array)mayThrow(iteration,Set.of());
                    if(iterator!=null)assign(iteration,iterator,dereference(elements,iteration));
                }
                Exits bodyExits=statement(body,iteration,context,active,returned);
                after.join(bodyExits.breaks);exits.returns.join(bodyExits.returns);
                iteration.join(bodyExits.continues);
                if(iteration.reachable&&update!=null)expression(update,iteration,context,active);
                head.join(iteration);
                if(head.equals(prior)){state.replace(after);return exits;}
            }
            unknown(at,UnknownKind.ANALYSIS_LIMIT);after.join(head);state.replace(after);return exits;
        }
        Set<AccessPath> storage(ExpressionNode expr,State state,List<NodeRef<CallExpr>> context,Set<NodeRef<?>> active){
            if(expr instanceof IdentifierExpr){BindingRef b=source.target(expr);return b==null?Set.of():Set.of(binding(b));}
            if(expr instanceof MemberAccessExpr n){
                Set<AccessPath> roots=expression(n.object(),state,context,active);BindingRef field=source.target(n);
                return step(roots,field==null?new PathStep.Key(n.field()):new PathStep.Field(field),n);
            }
            if(expr instanceof IndexExpr n){Set<AccessPath> roots=expression(n.array(),state,context,active);expression(n.index(),state,context,active);
                PathStep key=n.index() instanceof LiteralExpr l&&l.value() instanceof LiteralValue.StringLiteral s?new PathStep.Key(s.value()):new PathStep.Element();return step(roots,key,n);}
            unknown(expr,UnknownKind.UNSUPPORTED);expression(expr,state,context,active);return Set.of();
        }
        Set<AccessPath> expression(ExpressionNode node,State state,List<NodeRef<CallExpr>> context,Set<NodeRef<?>> active){
            if(!admit(node))return Set.of();
            if(!state.reachable)return Set.of();
            if(source.typeOf(node)==Type.Error.INSTANCE)unknown(node,UnknownKind.UNRESOLVED_TYPE);
            // Lowering admits narrowed reads at their use site. A captured write
            // can invalidate the refinement without invalidating the checked AST.
            if(source.module(node).checks().narrowedReads().contains(node)
                && (!(node instanceof IdentifierExpr) || capturedValues.containsKey(source.target(node))))
                mayThrow(state,Set.of());
            Set<AccessPath> value=switch(node) {
                case IdentifierExpr n -> {BindingRef target=source.target(n);
                    if(target==null){if(source.typeOf(n)==Type.Error.INSTANCE)unknown(n,UnknownKind.UNRESOLVED_TYPE);yield Set.of();}
                    AccessPath slot=binding(target);reads.add(slot);
                    yield union(state.variables.getOrDefault(target,Set.of(slot)),capturedValues.getOrDefault(target,Set.of()));
                }
                case LiteralExpr ignored -> Set.of();
                case MemberAccessExpr n -> {
                    BindingRef target=source.target(n);
                    if(target!=null&&source.node(source.binding(target).declaration()) instanceof FunctionDeclaration){expression(n.object(),state,context,active);yield Set.of(binding(target));}
                    Set<AccessPath> slots=storage(n,state,context,active);reads.addAll(slots);
                    if(source.typeOf(n.object()) instanceof Type.Nullable
                        ||(source.typeOf(n.object()) instanceof Type.Table||source.typeOf(n.object()) instanceof Type.Class)
                            &&slots.stream().anyMatch(slot->!state.heap.containsKey(slot)))mayThrow(state,Set.of());
                    yield dereference(slots,state);
                }
                case IndexExpr n -> {Set<AccessPath> slots=storage(n,state,context,active);reads.addAll(slots);mayThrow(state,Set.of());yield dereference(slots,state);}
                case AssignmentExpr n -> {
                    Set<AccessPath> slots=storage(n.target(),state,context,active);
                    if(n.operator()!=AssignmentOperator.ASSIGN){
                        reads.addAll(slots);
                        if(!(n.target() instanceof IdentifierExpr))mayThrow(state,Set.of());
                    }
                    Set<AccessPath> result=expression(n.value(),state,context,active);
                    if(!(n.target() instanceof IdentifierExpr))mayThrow(state,Set.of());
                    writes.addAll(slots);
                    if(n.target() instanceof IdentifierExpr&&source.target(n.target())!=null)assign(state,source.target(n.target()),result);
                    else for(AccessPath slot:slots) {
                        if(!state.heap.containsKey(slot))state.heap.put(slot,new LinkedHashSet<>(Set.of(slot)));
                        state.heap.get(slot).addAll(result);
                        if(slot.root() instanceof HeapRoot.Binding)escape(result,state);
                    }
                    for(AccessPath slot:slots)alias(n,slot,result);yield result;
                }
                case ArrayLiteralExpr n -> {
                    Set<AccessPath> roots=allocation(n,context),items=new LinkedHashSet<>();
                    for(ExpressionNode e:n.elements())items.addAll(expression(e,state,context,active));
                    for(AccessPath slot:step(roots,new PathStep.Element(),n)){state.initialize(slot,items);alias(n,slot,items);}yield roots;
                }
                case ObjectLiteralExpr n -> {
                    Set<AccessPath> roots=allocation(n,context);
                    for(Property p:n.properties()) {
                        if(p.key()!=null)expression(p.key(),state,context,active);Set<AccessPath> v=expression(p.value(),state,context,active);
                        if(n.properties().size()>1&&n.properties().stream().anyMatch(property->property.staticName()==null))mayThrow(state,Set.of());
                        BindingRef field=source.target(p);PathStep key=field!=null?new PathStep.Field(field):p.staticName()!=null?new PathStep.Key(p.staticName()):new PathStep.Element();
                        for(AccessPath slot:step(roots,key,p)){state.initialize(slot,v);alias(p,slot,v);}
                    }yield roots;
                }
                case FunctionExpr n -> {
                    BindingRef b=source.declarations.get(n);
                    if(b==null)yield Set.of();
                    capture(n,b,state);yield Set.of(binding(b));
                }
                case CallExpr n -> call(n,state,context,active);
                case ConditionalExpr n -> {
                    expression(n.condition(),state,context,active);State left=state.copy(),right=state.copy();
                    Set<AccessPath> l=expression(n.consequent(),left,context,active),r=expression(n.alternate(),right,context,active);
                    state.replace(left);state.join(right);yield union(l,r);
                }
                case BinaryExpr n -> {Set<AccessPath> l=expression(n.left(),state,context,active);State branch=state.copy();Set<AccessPath> r=expression(n.right(),branch,context,active);
                    if(n.op()==BinaryOp.AND||n.op()==BinaryOp.OR||n.op()==BinaryOp.COALESCE)state.join(branch);else state.replace(branch);
                    yield n.op()==BinaryOp.COALESCE?union(l,r):Set.of();}
                case UnaryExpr n -> {expression(n.expr(),state,context,active);yield Set.of();}
                case AssertionExpr n -> {
                    Set<AccessPath> asserted=expression(n.value(),state,context,active);
                    if(!deal.types.Types.isAssignable(source.typeOf(n.value()),source.typeOf(n)))mayThrow(state,Set.of());
                    yield asserted;
                }
                case InstanceofExpr n -> {expression(n.value(),state,context,active);yield Set.of();}
                case OptionalGuardExpr n -> expression(n.value(),state,context,active);
                case OptionalChainExpr n -> {State branch=state.copy();Set<AccessPath> result=expression(n.expression(),branch,context,active);state.join(branch);yield result;}
                case AwaitExpression n -> expression(n.callee(),state,context,active);
                case TemplateLiteralExpr n -> {for(ExpressionNode part:n.parts())expression(part,state,context,active);yield Set.of();}
                case HasExpr n -> {Set<AccessPath> roots=expression(n.object(),state,context,active);expression(n.key(),state,context,active);reads.addAll(step(roots,new PathStep.Element(),n));yield Set.of();}
            };
            results.computeIfAbsent(source.ref(node),k->new LinkedHashSet<>()).addAll(value);
            if(aggregate(source.typeOf(node)))for(AccessPath slot:value)alias(node,slot,value);
            return value;
        }
        Set<AccessPath> call(CallExpr call,State state,List<NodeRef<CallExpr>> context,Set<NodeRef<?>> active){
            CallTarget target=source.resolvedCall(source.ref(call));calls.add(target);
            Set<AccessPath> callee=expression(call.callee(),state,context,active);
            var arguments=new ArrayList<Set<AccessPath>>();for(ExpressionNode arg:call.args())arguments.add(expression(arg,state,context,active));
            List<NodeRef<CallExpr>> nested=new ArrayList<>(context);nested.add(source.ref(call));
            if(target.dispatch()==Dispatch.INTRINSIC&&target.complete())return intrinsic(call,
                source.module(call).checks().selections().intrinsics().get(call),arguments,state,nested,active);
            var candidates=new LinkedHashSet<BindingRef>();
            if(target.dispatch()==Dispatch.STATIC)candidates.addAll(target.candidates());
            for(AccessPath path:callee)if(path.root() instanceof HeapRoot.Binding b&&path.steps().isEmpty())candidates.add(b.binding());
            Set<AccessPath> result=new LinkedHashSet<>();boolean complete=!candidates.isEmpty();
            for(AccessPath path:callee)if(!(path.root() instanceof HeapRoot.Binding b&&path.steps().isEmpty()
                &&(body(source.node(source.binding(b.binding()).declaration()))!=null||scalarDeclaration(b.binding())
                    ||externalMemory.containsKey(b.binding()))))complete=false;
            State before=state.copy(),normal=State.unreachable();
            for(BindingRef candidate:candidates){
                Object declaration=source.node(source.binding(candidate).declaration());
                if(invalidBindings.contains(candidate))unknown(call,UnknownKind.UNRESOLVED_TYPE);
                if(body(declaration)!=null){State branch=before.copy();result.addAll(invoke(declaration,arguments,branch,nested,active));normal.join(branch);}
                else if(externalMemory.containsKey(candidate)) {
                    normal.join(before);
                    arguments.forEach(values->reads.addAll(reachable(values,normal)));
                    // A host can fail by throwing an argument: preserve that identity.
                    mayThrow(normal,arguments.stream().flatMap(values->reachable(values,normal).stream()).collect(java.util.stream.Collectors.toSet()));
                }
                else if(scalarDeclaration(candidate)) {
                    // A declared host call with only scalar inputs/results cannot
                    // obtain a caller heap alias. Keep the call fact and exception
                    // edge; this is a memory proof, not a determinism/effect proof.
                    mayThrow(before,arguments.stream().flatMap(Set::stream).collect(java.util.stream.Collectors.toSet()));
                    if(!(((Type.Func)source.binding(candidate).type()).returnType() instanceof Type.Never))normal.join(before);
                } else complete=false;
            }
            if(!complete){normal.join(before);mayThrow(normal,arguments.stream().flatMap(Set::stream).collect(java.util.stream.Collectors.toSet()));unknown(call,UnknownKind.UNRESOLVED_CALL);arguments.forEach(a->escape(a,normal));escape(callee,normal);}
            state.replace(normal);
            return result;
        }
        /** Prove a recursive scalar-result closure has no stores/escapes or opaque calls. */
        private boolean readOnlyScalar(Object declaration) {
            NodeRef<?> ref=source.ref(declaration);
            return readOnly.computeIfAbsent(ref,key->readOnlyScalar(declaration,new HashSet<>()));
        }
        private boolean readOnlyScalar(Object declaration,Set<NodeRef<?>> visiting) {
            if(invalidBindings.contains(source.declarations.get(declaration)))return false;
            if(!visiting.add(source.ref(declaration)))return true;
            if(visiting.size()>CALL_LIMIT)return false;
            if(!(source.binding(source.declarations.get(declaration)).type() instanceof Type.Func signature)
                ||!scalarBoundary(signature.returnType())||signature.returnType() instanceof Type.Never||body(declaration)==null)return false;
            var locals=new HashSet<BindingRef>();
            SourceSyntax.walk(declaration,n->{BindingRef b=source.declarations.get(n);if(b!=null)locals.add(b);});
            final boolean[] valid={true};
            SourceSyntax.walk(body(declaration),n->{
                if(!valid[0])return;
                if(n instanceof ThrowStatement||n instanceof DeleteStatement||n instanceof FunctionExpr
                    ||n instanceof FunctionDeclaration){valid[0]=false;return;}
                if(n instanceof AssignmentExpr a && (!(a.target() instanceof IdentifierExpr)
                    ||!locals.contains(source.target(a.target())))){valid[0]=false;return;}
                if(n instanceof IdentifierExpr id) {
                    BindingRef b=source.target(id);
                    if(b!=null && !locals.contains(b)) {
                        Object target=source.node(source.binding(b).declaration());
                        if(!(target instanceof FunctionDeclaration||target instanceof ImportDeclaration))valid[0]=false;
                    }
                }
                if(n instanceof CallExpr call) {
                    CallTarget target=source.resolvedCall(source.ref(call));
                    if(target.dispatch()==Dispatch.INTRINSIC && target.complete()) {
                        IntrinsicMemory effect=memory(source.module(call).checks().selections().intrinsics().get(call));
                        if(effect!=IntrinsicMemory.SCALAR && effect!=IntrinsicMemory.READ
                            &&!target.intrinsicId().orElse("").equals("Object.keys"))valid[0]=false;
                    } else if(target.dispatch()==Dispatch.STATIC && target.complete()) {
                        for(BindingRef b:target.candidates())if(!readOnlyScalar(source.node(source.binding(b).declaration()),visiting))valid[0]=false;
                    } else valid[0]=false;
                }
            });
            return valid[0];
        }
        private Set<AccessPath> reachable(Set<AccessPath> roots,State state) {
            var result=new LinkedHashSet<>(roots);boolean changed;
            do {
                changed=false;
                for(var entry:state.heap.entrySet())if(result.stream().anyMatch(p->p.root().equals(entry.getKey().root())))
                    changed|=result.addAll(entry.getValue());
            } while(changed);
            return result;
        }
        private boolean scalarDeclaration(BindingRef binding) {
            return source.node(source.binding(binding).declaration()) instanceof FunctionDeclaration function && (function.isExternal()||function.body()==null)
                && binding.module().endsWith(".d.deal") && source.binding(binding).type() instanceof Type.Func signature
                && signature.paramTypes().stream().allMatch(Analysis::scalarBoundary) && scalarBoundary(signature.returnType());
        }
        private static boolean scalarBoundary(Type type) {
            if(type instanceof Type.Nullable nullable)return scalarBoundary(nullable.inner());
            return type instanceof Type.Number || type instanceof Type.String || type instanceof Type.Boolean
                || type instanceof Type.Null || type instanceof Type.Undefined || type instanceof Type.Void || type instanceof Type.Never;
        }
        Set<AccessPath> intrinsic(CallExpr call,deal.checker.IntrinsicOperation operation,List<Set<AccessPath>> arguments,State state,List<NodeRef<CallExpr>> context,Set<NodeRef<?>> active){
            IntrinsicMemory memory=memory(operation);
            // Intrinsic argument/range checks and callbacks may throw after earlier argument effects.
            if(memory!=IntrinsicMemory.SCALAR||operation==deal.checker.IntrinsicOperation.NUMBER_TO_FIXED)mayThrow(state,Set.of());
            if(memory==IntrinsicMemory.SCALAR)return Set.of();
            if(memory==IntrinsicMemory.SPLIT)return allocation(call,context);
            if(memory==IntrinsicMemory.OPAQUE){
                arguments.forEach(a->escape(a,state));unknown(call,UnknownKind.UNSUPPORTED);return Set.of();
            }
            String id=operation.id();
            String method=id.substring(id.lastIndexOf('.')+1);
            Set<AccessPath> receiver=call.callee() instanceof MemberAccessExpr m?results.getOrDefault(source.ref(m.object()),Set.of()):Set.of();
            boolean array=id.startsWith("Array.prototype.");
            Set<AccessPath> elements=array?step(receiver,new PathStep.Element(),call):Set.of();
            if(array)reads.addAll(elements);
            if(array&&Set.of("push","pop","splice").contains(method)) {
                writes.addAll(elements);writes.addAll(step(receiver,new PathStep.Key("length"),call));
                if(method.equals("push")&&!arguments.isEmpty())for(AccessPath slot:elements){
                    if(!state.heap.containsKey(slot))state.heap.put(slot,new LinkedHashSet<>(Set.of(slot)));
                    state.heap.get(slot).addAll(arguments.get(0));alias(call,slot,state.heap.get(slot));
                    if(slot.root() instanceof HeapRoot.Binding)escape(arguments.get(0),state);
                }
                if(method.equals("splice")) {
                    Set<AccessPath> fresh=allocation(call,context),items=dereference(elements,state);
                    for(AccessPath slot:step(fresh,new PathStep.Element(),call)){state.heap.put(slot,new LinkedHashSet<>(items));alias(call,slot,items);}
                    return fresh;
                }
                return method.equals("pop")?dereference(elements,state):Set.of();
            }
            if(id.equals("JSON.stringify")) {
                // The runtime traverses arbitrary depth without invoking source hooks.
                // A whole-root read conservatively includes every reachable descendant;
                // there is no alias-bearing result, mutation or external escape.
                arguments.forEach(values->reads.addAll(reachable(values,state)));
                return Set.of();
            }
            if(id.equals("Object.keys")||id.equals("Object.hasOwn"))
                arguments.forEach(a->reads.addAll(step(a,new PathStep.Element(),call)));
            if(array&&Set.of("slice","concat","filter","toSorted","map").contains(method)||id.equals("Array.from")||id.equals("Object.keys")||id.equals("JSON.parse")) {
                Set<AccessPath> fresh=allocation(call,context),items=new LinkedHashSet<>();
                if(array)items.addAll(dereference(elements,state));
                if(method.equals("concat")&&!arguments.isEmpty())reads.addAll(step(arguments.get(0),new PathStep.Element(),call));
                if(id.equals("JSON.parse")) {
                    // Collapse the entirely fresh decoded graph, not its later stores.
                    // A borrowed value injected into it must still be dereferenced.
                    for(AccessPath root:fresh){decoded.add(root.root());items.add(root);}
                }
                if(method.equals("concat")&&!arguments.isEmpty())items.addAll(dereference(step(arguments.get(0),new PathStep.Element(),call),state));
                int callback=method.equals("map")||method.equals("filter")||method.equals("toSorted")?0:id.equals("Array.from")?1:-1;
                if(id.equals("Array.from")&&!arguments.isEmpty()){Set<AccessPath> slots=step(arguments.get(0),new PathStep.Element(),call);reads.addAll(slots);items.addAll(dereference(slots,state));}
                if(callback>=0&&callback<arguments.size()) {
                    // toSorted sorts a copied sequence; other traversals read each
                    // unvisited element from the evolving source heap (including
                    // Array.from's live appends). Never freeze mapper inputs.
                    Set<AccessPath> copied=Set.copyOf(items);
                    Set<AccessPath> traversal=id.equals("Array.from")?step(arguments.get(0),new PathStep.Element(),call):elements;
                    Set<AccessPath> mapped=callback(call,arguments.get(callback),()->method.equals("toSorted")
                        ?List.of(copied,copied):id.equals("Array.from")
                        ?List.of(dereference(traversal,state),Set.of())
                        :List.of(dereference(traversal,state),Set.of(),receiver),state,context,active);
                    if(method.equals("map")||id.equals("Array.from"))items=mapped;
                    else if(method.equals("filter"))items.addAll(dereference(elements,state));
                }
                for(AccessPath slot:step(fresh,new PathStep.Element(),call)){state.heap.put(slot,new LinkedHashSet<>(items));alias(call,slot,items);}return fresh;
            }
            if(array&&Set.of("forEach","some","every","find","findIndex").contains(method)&&!arguments.isEmpty()) {
                callback(call,arguments.get(0),()->List.of(dereference(elements,state),Set.of(),receiver),state,context,active);
                return method.equals("find")?dereference(elements,state):Set.of();
            }
            // Every non-scalar operation must be accounted for above.
            if(memory!=IntrinsicMemory.READ)unknown(call,UnknownKind.UNSUPPORTED);
            return Set.of();
        }
        private enum IntrinsicMemory { SCALAR, SPLIT, READ, MUTATE, COPY, CALLBACK, OPAQUE }
        private static IntrinsicMemory memory(deal.checker.IntrinsicOperation operation){
            // No default: each new checker-selected operation requires an effect decision.
            return switch(operation){
                case CONSOLE_LOG, CONSOLE_ERROR -> IntrinsicMemory.OPAQUE;
                case JSON_STRINGIFY -> IntrinsicMemory.READ;
                case MATH_FLOOR, MATH_CEIL, MATH_SQRT, MATH_ABS, MATH_MIN, MATH_MAX, MATH_POW, MATH_ROUND,
                    NUMBER_IS_FINITE, NUMBER_IS_NAN, DATE_NOW, ARRAY_IS_ARRAY,
                    STRING_CONVERT, NUMBER_CONVERT, NUMBER_TO_FIXED,
                    STRING_SUBSTRING, STRING_SLICE, STRING_TO_LOWER_CASE, STRING_TO_UPPER_CASE,
                    STRING_INDEX_OF, STRING_LAST_INDEX_OF, STRING_INCLUDES, STRING_STARTS_WITH,
                    STRING_ENDS_WITH, STRING_REPLACE, STRING_TRIM -> IntrinsicMemory.SCALAR;
                case STRING_SPLIT -> IntrinsicMemory.SPLIT;
                case ARRAY_INCLUDES, ARRAY_INDEX_OF, ARRAY_JOIN -> IntrinsicMemory.READ;
                case ARRAY_PUSH, ARRAY_POP, ARRAY_SPLICE -> IntrinsicMemory.MUTATE;
                case ARRAY_SLICE, ARRAY_CONCAT, ARRAY_MAP, ARRAY_FILTER, ARRAY_TO_SORTED,
                    ARRAY_FROM, OBJECT_KEYS, JSON_PARSE -> IntrinsicMemory.COPY;
                case ARRAY_FIND, ARRAY_FIND_INDEX, ARRAY_SOME, ARRAY_EVERY -> IntrinsicMemory.CALLBACK;
            };
        }
        void capture(Object node,BindingRef binding,State state){
            var locals=new HashSet<BindingRef>();SourceSyntax.walk(node,child->{BindingRef local=source.declarations.get(child);if(local!=null)locals.add(local);});
            var captured=new LinkedHashSet<AccessPath>();SourceSyntax.walk(node,child->{BindingRef target=source.target(child);
                if(target!=null&&!locals.contains(target)){
                    captured.add(binding(target));
                    Set<AccessPath> values=state.variables.getOrDefault(target,Set.of(binding(target)));
                    capturedValues.computeIfAbsent(target,k->new LinkedHashSet<>()).addAll(values);
                    captured.addAll(capturedValues.get(target));
                }});
            captures.computeIfAbsent(binding,k->new LinkedHashSet<>()).addAll(captured);alias(node,binding(binding),captured);
        }
        void escapeCaptures(Set<AccessPath> paths){
            for(AccessPath path:paths)if(path.root() instanceof HeapRoot.Binding b) {
                Set<AccessPath> values=captures.getOrDefault(b.binding(),Set.of());
                escapes.addAll(values);
                for(AccessPath value:values)if(value.root() instanceof HeapRoot.Binding captured)
                    escapes.addAll(capturedValues.getOrDefault(captured.binding(),Set.of()));
            }
        }
        void escape(Set<AccessPath> paths){escapes.addAll(paths);escapeCaptures(paths);}
        void escape(Set<AccessPath> paths,State state){
            var reachable=new LinkedHashSet<>(paths);boolean changed;
            do{
                changed=false;
                for(var entry:state.heap.entrySet())if(reachable.stream().anyMatch(p->p.root().equals(entry.getKey().root())
                    &&entry.getKey().steps().size()>=p.steps().size()&&entry.getKey().steps().subList(0,p.steps().size()).equals(p.steps())))
                    changed|=reachable.addAll(entry.getValue());
            }while(changed);
            escape(reachable);
        }
        Set<AccessPath> callback(Object at,Set<AccessPath> paths,java.util.function.Supplier<List<Set<AccessPath>>> inputs,State state,List<NodeRef<CallExpr>> context,Set<NodeRef<?>> active){
            var out=new LinkedHashSet<AccessPath>();boolean complete=!paths.isEmpty();
            for(AccessPath path:paths) {
                if(path.root() instanceof HeapRoot.Binding b&&path.steps().isEmpty()) {
                    Object declaration=source.node(source.binding(b.binding()).declaration());
                    if(body(declaration)!=null){
                        boolean stable=false;
                        for(int iteration=0;iteration<LOOP_LIMIT;iteration++){
                            State prior=state.copy(),invocation=state.copy();
                            out.addAll(invoke(declaration,inputs.get(),invocation,context,active));state.join(invocation);
                            if(state.equals(prior)){stable=true;break;}
                        }
                        if(!stable)unknown(at,UnknownKind.ANALYSIS_LIMIT);
                        continue;
                    }
                }complete=false;
            }
            if(!complete){mayThrow(state,Set.of());unknown(at,UnknownKind.UNRESOLVED_CALL);inputs.get().forEach(a->escape(a,state));}return out;
        }
    }
}
