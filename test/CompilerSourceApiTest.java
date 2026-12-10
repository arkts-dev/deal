package deal.test;

import deal.amend.*;
import deal.ast.*;
import deal.checker.*;
import deal.types.Type;
import java.util.*;

/** Executable embedding-shaped consumers of the public compiler source contract. */
@SuppressWarnings("unchecked")
public final class CompilerSourceApiTest {
    private static int checks;
    private static final ModuleResolver NONE=new ModuleResolver(){
        public Map<String,Type> resolveModule(String p,String f,Set<String>s)throws ModuleNotFoundException{throw new ModuleNotFoundException(p);}
        public Symbol.ClassSymbol resolveClassSymbol(String n,String p,String f)throws ModuleNotFoundException{throw new ModuleNotFoundException(p);}
    };
    static void require(boolean b,Object message){checks++;if(!b)throw new AssertionError(message);}
    static SourceSnapshot check(String text){return check(Map.of("main.deal",text));}
    static SourceSnapshot check(Map<String,String> text){var s=SourceAnalysis.check(text,NONE);require(s.diagnostics().isEmpty(),s.diagnostics());return s;}
    static BindingRef binding(SourceSnapshot s,String name){return s.references().stream().filter(r->r.kind()==ReferenceKind.DECLARATION)
        .filter(r->name.equals(name(s.node(r.occurrence())))).map(r->r.target().orElseThrow()).findFirst().orElseThrow();}
    static String name(Object n){return switch(n){case FunctionDeclaration x->x.name();case ClassDeclaration x->x.name();case ClassField x->x.name();case Parameter x->x.name();case VariableDeclaration x->x.name();case ImportDeclaration x->x.alias();default->null;};}
    @SuppressWarnings("unchecked") static <N>NodeRef<N> node(SourceSnapshot s,Class<N> cls){return (NodeRef<N>)s.nodes().keySet().stream().filter(r->cls.isInstance(s.node(r))).findFirst().orElseThrow();}
    static void accepted(TransformResult r){require(r.accepted(),r.diagnostics());}
    public static void main(String[] args) throws Exception {
        EffectStateMapTest.run();suppliedDirectoryImports();basic();revisionEncoding();rename();fragments();preparedFragments();assembly();printer();modules();importedNominals();selectedOperations();geometry();closureReuse();closureScaling();productionFrontendParity();invalidClosures();effects();heapLifecycles();clockEffects();scalarHostEffects();boundaryEffects();splicing();callbacks();rebindings();visibility();replacementForms();dependencySnapshots();unicodeOrigins();qualifiersAndEffects();adversarialEdits();effectOperations();uninitializedEffects();parenthesizedPrinter();cStyleLoops();printerCorpus();runtime();
        System.out.println("CompilerSourceApiTest: "+checks+" checks passed");
    }
    private static void revisionEncoding() throws Exception {
        var sources=Map.of("z.deal","//"+"a".repeat(16_384)+"\uD800\n",
            "a.deal","// 😀 \uDC00\n");
        var snapshot=check(sources);
        var oldStream=new StringBuilder("source-api-v1;frontend-v1.6;");
        new TreeMap<>(sources).forEach((path,text)->oldStream.append(path.length()).append(':').append(path)
            .append(text.length()).append(':').append(text));
        oldStream.append("{}[]"); // No external facts or missing imports.
        var sha=java.security.MessageDigest.getInstance("SHA-256");
        for(int i=0;i<oldStream.length();i++) {
            char unit=oldStream.charAt(i);
            sha.update((byte)(unit>>>8));sha.update((byte)unit);
        }
        require(snapshot.revision().digest().equals(HexFormat.of().formatHex(sha.digest())),
            "batched hashing preserves ordered UTF-16 revision framing, including lone surrogates");
    }
    private static void suppliedDirectoryImports(){
        relativeSuppliedImports();
        for(String suffix:List.of("/index.deal","/index.d.deal")) {
            var sources=new LinkedHashMap<String,String>();
            sources.put("src/main.deal","import * as p from \"./provider\"; class State { value: p.Value; } function get(s: State): number { return s.value.n; }");
            sources.put("src/provider"+suffix,"export class Value { n: number; }");
            var snapshot=check(sources);
            require(snapshot.modules().get("src/main.deal").checks().symbolTable().resolve("p") instanceof Symbol.ModuleSymbol,"directory provider checked");
            var field=snapshot.references().stream().filter(r->r.kind()==ReferenceKind.FIELD&&r.target().isPresent()).findFirst().orElseThrow();
            require(snapshot.binding(field.target().orElseThrow())!=null,"directory member has checked declaration");
            sources.put("src/provider.deal","export class Value { n: string; }");
            require(SourceAnalysis.check(sources,NONE).diagnostics().stream().anyMatch(d->d.severity().equals("error")),"file candidate precedes directory candidate");
        }
    }
    private static void relativeSuppliedImports(){
        for(String spec:List.of("./provider","../provider")) {
            String importer=spec.startsWith("../")?"src/sub/main.deal":"src/main.deal";
            var snapshot=check(Map.of(importer,"import * as p from \""+spec+"\"; function probe(): number { return p.value(); }",
                spec,"export function value(): number { return 9; }",
                "src/provider.deal","export function value(): number { return 1; }"));
            var call=node(snapshot,CallExpr.class);
            require(snapshot.resolvedCall(call).candidates().stream().map(BindingRef::module).toList().equals(List.of("src/provider.deal")),
                "importer-relative candidate precedes a raw supplied key: "+spec);
        }
        var bare=check(Map.of("src/main.deal","import * as p from \"provider\"; function probe(): number { return p.value(); }",
            "provider","export function value(): number { return 9; }",
            "src/provider.deal","export function value(): number { return 1; }"));
        require(bare.resolvedCall(node(bare,CallExpr.class)).candidates().stream().map(BindingRef::module).toList().equals(List.of("provider")),
            "bare specifiers still honor an exact supplied key");
    }
    private static void cStyleLoops(){
        for(String header:List.of("let i = 0; i < 2; i++", "; ;", "i = 0; i < 2; i++")){
            var source=check("class Box { n: number; } function f(box: Box): number { let i = 9; for ("+header+") { box.n += i; break; } return i; }");
            String printed=SourcePrinter.print(source.modules().get("main.deal").ast()).source();
            var roundTrip=check(printed);
            require(roundTrip.nodes().keySet().stream().anyMatch(n->roundTrip.node(n) instanceof ForStatement),"C-style loop survives syntax printing");
            var summary=EffectAnalysis.summarize(source,Set.of(binding(source,"f"))).get(binding(source,"f"));
            require(summary.unknowns().isEmpty(),"C-style loop has known effects: "+summary.unknowns());
            require(summary.writes().stream().anyMatch(p->p.root().equals(new HeapRoot.Binding(binding(source,"box")))&&p.steps().equals(List.of(new PathStep.Field(binding(source,"n"))))),"loop body writes borrowed field");
            var vars=source.references().stream().filter(r->r.kind()==ReferenceKind.DECLARATION&&source.node(r.occurrence()) instanceof VariableDeclaration v&&v.name().equals("i")).map(r->r.target().orElseThrow()).toList();
            require(vars.size()==(header.startsWith("let")?2:1),"loop initializer has distinct declaration identity");
            if(vars.size()==2){
                var renamed=SourceTransform.apply(source,List.of(new SourceEdit.Rename(vars.get(1),"index")));accepted(renamed);
                require(renamed.snapshot().modules().get("main.deal").source().contains("return i;"),"loop rename preserves outer binding");
                require(renamed.snapshot().modules().get("main.deal").source().contains("box.n += index"),"loop rename follows body binding");
            }
        }
        var phases=check("class Box { init: number; test: number; body: number; step: number; } function f(box: Box): void { for (box.init = 1; box.test < 2; box.step++) { box.body += 1; } }");
        var effect=EffectAnalysis.summarize(phases,Set.of(binding(phases,"f"))).get(binding(phases,"f"));
        require(effect.unknowns().isEmpty(),effect.unknowns());
        for(String field:List.of("init","body","step"))require(effect.writes().contains(new AccessPath(new HeapRoot.Binding(binding(phases,"box")),List.of(new PathStep.Field(binding(phases,field))))),"C-style loop "+field+" write");
        require(effect.reads().contains(new AccessPath(new HeapRoot.Binding(binding(phases,"box")),List.of(new PathStep.Field(binding(phases,"test"))))),"C-style loop condition read");
    }
    private static void basic(){
        String text="class State { ns: number[]; } function probe(state: State): number { let own = true ? state : state; return own.ns.slice().length; }";
        var s=check(text);require(s.revision().equals(check(text).revision()),"deterministic revision");
        require(s.references().stream().anyMatch(r->r.kind()==ReferenceKind.FIELD&&r.target().filter(binding(s,"ns")::equals).isPresent()),"conditional alias exact field");
        require(s.references().stream().filter(r->s.node(r.occurrence()) instanceof IdentifierExpr id&&id.name().equals("state")).allMatch(r->r.target().filter(binding(s,"state")::equals).isPresent()),"parameter targets");
        try{s.modules().clear();throw new AssertionError("mutable modules");}catch(UnsupportedOperationException expected){checks++;}
        try{s.modules().get("main.deal").ast().statements().clear();throw new AssertionError("mutable ast");}catch(UnsupportedOperationException expected){checks++;}
        try{s.modules().get("main.deal").checks().symbolTable().remove("State");throw new AssertionError("mutable scopes");}catch(UnsupportedOperationException expected){checks++;}
        var equal=check(text);
        var handle=node(s,ClassDeclaration.class);
        require(equal.node(handle).equals(s.node(handle))&&equal.node(handle)!=s.node(handle),"equal revisions transport handles, not AST objects");
        require(equal.binding(binding(s,"State")).equals(s.binding(binding(s,"State"))),"equal revisions transport bindings");
        var foreign=check(text+"\n");
        try{foreign.node(node(s,ClassDeclaration.class));throw new AssertionError("foreign handle");}catch(IllegalArgumentException expected){checks++;}
    }
    private static void rename(){
        var s=check("class State { ns: number[]; } function probe(state: State): number { let own = true ? state : state; return own.ns.length; }");
        var r=SourceTransform.apply(s,List.of(new SourceEdit.Rename(binding(s,"ns"),"f_p_ns")));accepted(r);
        require(r.snapshot().modules().get("main.deal").source().contains("own.f_p_ns.length"),"field uses renamed");
        require(r.bindings().containsKey(binding(s,"ns")),"binding mapping");
        var capture=check("function f(x: number): number { { let y: number = 1; return x + y; } }");
        var bad=SourceTransform.apply(capture,List.of(new SourceEdit.Rename(binding(capture,"x"),"y")));
        require(!bad.accepted()&&bad.snapshot()==capture,"type-compatible capture rejected atomically");
        var literal=check("class S { field: string; } function f(s: S): S { return { field: \"field\" }; }");
        var changed=SourceTransform.apply(literal,List.of(new SourceEdit.Rename(binding(literal,"field"),"other")));accepted(changed);
        require(changed.snapshot().modules().get("main.deal").source().contains("other: \"field\""),"contextual keys, not string values");
    }
    private static void preparedFragments() {
        var base=check(Map.of("a.deal","export class Item { n: number; }",
            "main.deal","import * as A from './a';\r\nclass State { rows: readonly A.Item[]; } // 😀"));
        var prepared=SourceAnalysis.prepareFragments(base,"main.deal");
        Type state=base.binding(binding(base,"State")).type();
        var variables=Map.of("state",state);
        var context=new FragmentContext(base,"main.deal",variables,Map.of());
        var inputs=List.of(
            new FragmentInput("expr.deal","(state.rows[0].n)",FragmentKind.EXPRESSION,Optional.empty()),
            new FragmentInput("expr.deal","{rows: [{n: 1}]}",FragmentKind.EXPRESSION,Optional.of(state)),
            new FragmentInput("type.deal","readonly A.Item[]",FragmentKind.TYPE,Optional.empty()),
            new FragmentInput("body.deal","let row: A.Item = state.rows[0]; return row.n;",FragmentKind.STATEMENTS,Optional.of(Type.Number.INSTANCE)),
            new FragmentInput("bad.deal","state.missing",FragmentKind.EXPRESSION,Optional.empty()),
            new FragmentInput("bad.deal","1; } function another(): void {",FragmentKind.EXPRESSION,Optional.empty()),
            new FragmentInput("bad.deal","row",FragmentKind.EXPRESSION,Optional.empty()));
        for(var input:inputs) {
            var actual=prepared.check(input,variables,false);
            var legacy=SourceAnalysis.checkFragment(input,context);
            require(actual.snapshot().revision().equals(legacy.snapshot().revision()),input);
            require(actual.snapshot().diagnostics().equals(legacy.snapshot().diagnostics()),input);
            require(actual.root().equals(legacy.root()),input);
            require(actual.snapshot().references().equals(legacy.snapshot().references()),input);
            require(actual.snapshot().nodes().equals(legacy.snapshot().nodes()),input);
            if(actual.snapshot().diagnostics().isEmpty()) {
                var unit=actual.snapshot().modules().get("main.deal");
                require(unit.ast().statements().get(1)==base.modules().get("main.deal").ast().statements().get(1),
                    "prepared probes must not reparse or recheck declarations: "+input);
                require(unit.checks().symbolTable()==base.modules().get("main.deal").checks().symbolTable(),input);
                var expected=legacy.snapshot().modules().get("main.deal").checks();
                require(unit.checks().typeMap().equals(expected.typeMap()),input);
                require(new HashMap<>(unit.checks().selections().annotations()).equals(new HashMap<>(expected.selections().annotations())),input);
            }
        }
        var changed=check(Map.of("a.deal","export class Item { n: string; }", "main.deal",base.modules().get("main.deal").source()));
        require(changed.diagnostics().isEmpty(),changed.diagnostics());
        var oldResult=prepared.check(inputs.getFirst(),variables,false);
        var newResult=SourceAnalysis.prepareFragments(changed,"main.deal").check(inputs.getFirst(),variables,false);
        var expr=(ExpressionNode)oldResult.snapshot().node(oldResult.root().orElseThrow());
        var newExpr=(ExpressionNode)newResult.snapshot().node(newResult.root().orElseThrow());
        require(oldResult.snapshot().modules().get("main.deal").checks().typeMap().get(expr)==Type.Number.INSTANCE
            &&newResult.snapshot().modules().get("main.deal").checks().typeMap().get(newExpr)==Type.String.INSTANCE,
            "prepared probe remains bound to its checked dependency revision");
    }

    private static void fragments(){
        var empty=check("");
        var emptyContext=new FragmentContext(empty,"main.deal",Map.of(),Map.of());
        var asyncBase=check("async function load(): Promise<number> { return 1; }");
        var sync=new FragmentContext(asyncBase,"main.deal",Map.of(),Map.of());
        var async=new FragmentContext(asyncBase,"main.deal",Map.of(),Map.of(),true);
        var awaited=new FragmentInput("await.deal","await load()",FragmentKind.EXPRESSION,Optional.of(Type.Number.INSTANCE));
        var syncResult=SourceAnalysis.checkFragment(awaited,sync);
        require(syncResult.snapshot().diagnostics().stream().anyMatch(d->d.code().equals("E3012")),"sync default rejects await");
        var asyncResult=SourceAnalysis.checkFragment(awaited,async);
        require(asyncResult.root().isPresent()&&asyncResult.snapshot().diagnostics().isEmpty(),asyncResult.snapshot().diagnostics());
        require(!asyncResult.snapshot().revision().equals(syncResult.snapshot().revision()),"async context pins revision");
        var statements=SourceAnalysis.checkFragment(new FragmentInput("await.deal","let n: number = await load(); return n;",
            FragmentKind.STATEMENTS,Optional.of(Type.Number.INSTANCE)),async);
        require(statements.root().isPresent()&&statements.snapshot().diagnostics().isEmpty(),statements.snapshot().diagnostics());
        var nested=SourceAnalysis.checkFragment(new FragmentInput("await.deal","(): number => await load()",
            FragmentKind.EXPRESSION,Optional.empty()),async);
        require(nested.snapshot().diagnostics().stream().anyMatch(d->d.code().equals("E3012")),"nested sync function does not inherit async");
        for(String expression:List.of("fragment()","fragment_()")) {
            var invalid=SourceAnalysis.checkFragment(new FragmentInput("untyped.deal",expression,FragmentKind.EXPRESSION,Optional.empty()),emptyContext);
            require(invalid.snapshot().diagnostics().stream().anyMatch(d->d.code().equals("E2001")),"no invented binding: "+expression);
        }
        var named=check("function fragment(): number { return 1; }");
        var authored=SourceAnalysis.checkFragment(new FragmentInput("authored.deal","fragment()",FragmentKind.EXPRESSION,Optional.of(Type.Number.INSTANCE)),
            new FragmentContext(named,"main.deal",Map.of(),Map.of()));
        require(authored.snapshot().diagnostics().isEmpty(),authored.snapshot().diagnostics());
        require(authored.snapshot().modules().get("main.deal").checks().symbolTable().resolve("fragment") instanceof deal.checker.Symbol.FunctionSymbol fn
            &&fn.declaration().span().startScalarOffset()==0,"authored name remains visible");
        for(String expression:List.of("[]","{x: 1}")) {
            var inferred=SourceAnalysis.checkFragment(new FragmentInput("infer.deal",expression,FragmentKind.EXPRESSION,Optional.empty()),emptyContext);
            require(!inferred.snapshot().diagnostics().isEmpty(),"no invented contextual unknown: "+expression);
            var contextual=SourceAnalysis.checkFragment(new FragmentInput("infer.deal",expression,FragmentKind.EXPRESSION,Optional.of(Type.Unknown.INSTANCE)),emptyContext);
            require(contextual.snapshot().diagnostics().isEmpty(),contextual.snapshot().diagnostics());
            require(!inferred.snapshot().revision().equals(contextual.snapshot().revision()),"typing context pins fragment revision");
        }
        for(var expected:List.of(Optional.<Type>empty(),Optional.<Type>of(Type.Void.INSTANCE))) {
            var voidCall=SourceAnalysis.checkFragment(new FragmentInput("void.deal","console.log(\"x\")",FragmentKind.EXPRESSION,expected),emptyContext);
            require(voidCall.snapshot().diagnostics().isEmpty(),voidCall.snapshot().diagnostics());
        }
        var notVoid=SourceAnalysis.checkFragment(new FragmentInput("void.deal","1",FragmentKind.EXPRESSION,Optional.of(Type.Void.INSTANCE)),emptyContext);
        require(notVoid.snapshot().diagnostics().stream().anyMatch(d->d.code().equals("E5003")),"expected void is not discard context");
        for(var escape:Map.of(FragmentKind.EXPRESSION,"1; } function injected(): number { return 2",
                FragmentKind.TYPE,"number { return 1; } function another(): number",
                FragmentKind.STATEMENTS,"} function injected(): void {").entrySet()) {
            var rejected=SourceAnalysis.checkFragment(new FragmentInput("escape.deal",escape.getValue(),escape.getKey(),Optional.empty()),
                new FragmentContext(empty,"main.deal",Map.of(),Map.of()));
            require(!rejected.snapshot().diagnostics().isEmpty(),"fragment escape rejected: "+escape.getKey());
        }
        try {
            SourceAnalysis.checkFragment(new FragmentInput("decl.deal","class State {}",FragmentKind.DECLARATIONS,Optional.empty()),
                new FragmentContext(empty,"main.deal",Map.of("state",Type.Number.INSTANCE),Map.of()));
            throw new AssertionError("declaration fragment accepted context variables");
        } catch(IllegalArgumentException expected) { require(expected.getMessage().contains("parameter scope"),expected); }
        var comment=SourceAnalysis.checkFragment(new FragmentInput("comment.deal","1 // trailing",FragmentKind.EXPRESSION,Optional.empty()),
            new FragmentContext(empty,"main.deal",Map.of(),Map.of()));
        require(comment.snapshot().diagnostics().isEmpty(),comment.snapshot().diagnostics());
        var base=check("class State { ns: number[]; }");
        Type state=base.binding(binding(base,"State")).type();
        var context=new FragmentContext(base,"main.deal",Map.of("state",state),Map.of());
        var input=new FragmentInput("hole.deal","state.ns.slice().length",FragmentKind.EXPRESSION,Optional.of(Type.Number.INSTANCE));
        var r=SourceAnalysis.checkFragment(input,context);require(r.snapshot().diagnostics().isEmpty(),r.snapshot().diagnostics());
        require(r.root().isPresent()&&r.snapshot().node(r.root().get()) instanceof MemberAccessExpr,"fragment expression root");
        var bad=SourceAnalysis.checkFragment(new FragmentInput("bad.deal","state.missing",FragmentKind.EXPRESSION,Optional.of(Type.Number.INSTANCE)),context);
        require(!bad.snapshot().diagnostics().isEmpty(),"bad fragment rejected");
        require(bad.snapshot().diagnostics().stream().anyMatch(d->d.file().equals("bad.deal")),"authored diagnostic origin");
        var block=SourceAnalysis.checkFragment(new FragmentInput("body.deal","return state.ns.length;",FragmentKind.STATEMENTS,Optional.of(Type.Number.INSTANCE)),context);
        require(block.snapshot().diagnostics().isEmpty(),block.snapshot().diagnostics());
        var type=SourceAnalysis.checkFragment(new FragmentInput("type.deal","((x: number) => number)[]",FragmentKind.TYPE,Optional.empty()),context);
        require(type.snapshot().diagnostics().isEmpty(),type.snapshot().diagnostics());
    }
    private static void assembly(){
        var base=check("class AppState {} function main(): void {}");
        var donor=check("class Part { ns: number[]; } function helper(x: number): number { return x + 1; }");
        NodeRef<ClassField> field=node(donor,ClassField.class);
        NodeRef<FunctionDeclaration> helper=node(donor,FunctionDeclaration.class);
        @SuppressWarnings("unchecked")NodeRef<StatementNode> statement=(NodeRef<StatementNode>)(NodeRef<?>)helper;
        var r=SourceTransform.apply(base,List.of(
            new SourceEdit.InsertFields(node(base,ClassDeclaration.class),0,List.of(new Replacement<>(donor,field,Map.of()))),
            new SourceEdit.InsertStatements(node(base,ProgramNode.class),1,List.of(new Replacement<>(donor,statement,Map.of())))));
        accepted(r);require(r.bindings().containsKey(binding(donor,"ns")),"inserted field mapped");
        require(r.bindings().containsKey(binding(donor,"helper")),"inserted helper mapped");
        var free=check("function dependency(): number { return 1; } function helper(): number { return dependency(); }");
        @SuppressWarnings("unchecked")NodeRef<StatementNode> h=(NodeRef<StatementNode>)(NodeRef<?>)free.binding(binding(free,"helper")).declaration();
        var reject=SourceTransform.apply(base,List.of(new SourceEdit.InsertStatements(node(base,ProgramNode.class),1,List.of(new Replacement<>(free,h,Map.of())))));
        require(!reject.accepted()&&reject.snapshot()==base,"unmapped free dependency rejected");
    }
    private static void printer(){
        var s=check("function f(): number { let fs: ((x: number) => number)[] = [(x: number): number => x + 1]; return fs[0](2); }");
        var printed=SourcePrinter.print(s,node(s,ProgramNode.class),new PrintContext(Map.of(),Map.of()));
        require(printed.source().equals(s.modules().get("main.deal").source()),"exact checked spelling");
        require(!printed.origins().isEmpty()&&printed.origins().stream().allMatch(o->o.input().isPresent()),"authored token origins");
        String built=SourcePrinter.print(s.modules().get("main.deal").ast()).source();
        check(built);
    }
    private static void splicing(){
        var base=check("function main(): void { console.log(\"old\"); }");
        var donor=check("function body(): void { console.log(\"new\"); console.log(\"tail\"); }");
        NodeRef<ExpressionStatement> target=node(base,ExpressionStatement.class);
        @SuppressWarnings("unchecked")NodeRef<StatementNode> statement=(NodeRef<StatementNode>)(NodeRef<?>)node(donor,ExpressionStatement.class);
        var r=SourceTransform.apply(base,List.of(new SourceEdit.Statement((NodeRef<StatementNode>)(NodeRef<?>)target,new Replacement<>(donor,statement,Map.of()))));
        accepted(r);require(r.snapshot().modules().get("main.deal").source().contains("console.log(\"new\");"),"complete statement replacement");
        var removed=SourceTransform.apply(base,List.of(new SourceEdit.Remove(target)));accepted(removed);
        require(!removed.snapshot().modules().get("main.deal").source().contains("old"),"statement removal");
        var ordered=check("function first(): number { return 1; } function second(): number { return 2; }");
        String source=ordered.modules().get("main.deal").source();
        Object first=ordered.node(ordered.binding(binding(ordered,"first")).declaration());
        Span span=((FunctionDeclaration)first).span();
        require(source.substring(span.startScalarOffset(),span.endScalarOffset()).equals("function first(): number { return 1; }"),"declaration excludes following token");
        structuralOwnership(donor,statement);
        var escaped=check("function f(): string { return \"\\uD800\\u0000😀\"; }");
        check(SourcePrinter.print(escaped.modules().get("main.deal").ast()).source());
        var optional=check("class S { n: number; } function f(s: S | null): number | undefined { return s?.n; }");
        check(SourcePrinter.print(optional.modules().get("main.deal").ast()).source());
        var presence=check("class S { n?: number; } function f(s: S): boolean { return Object.hasOwn(s, \"n\"); }");
        check(SourcePrinter.print(presence.modules().get("main.deal").ast()).source());
    }
    private static void structuralOwnership(SourceSnapshot donor,NodeRef<StatementNode> statement){
        var exported=check("export /* owner */ function drop(): void {} function keep(): void {} export class Kept {}");
        var removal=SourceTransform.apply(exported,List.of(new SourceEdit.Remove(exported.binding(binding(exported,"drop")).declaration())));
        accepted(removal);
        var remaining=removal.snapshot().modules().get("main.deal").ast().statements();
        require(remaining.size()==2 && remaining.getFirst() instanceof FunctionDeclaration f && f.name().equals("keep")
            && remaining.getLast() instanceof ExportDeclaration,"removing an export's declaration cannot export its neighbor");
        var control=check("function f(flag: boolean): void { if (flag) console.log(\"old\"); else console.log(\"else\"); console.log(\"tail\"); }");
        var then=((IfStatement)control.node(node(control,IfStatement.class))).thenBlock();
        var slot=control.nodes().keySet().stream().filter(ref->control.node(ref)==then).findFirst().orElseThrow();
        for(int index:List.of(0,1)) {
            var inserted=SourceTransform.apply(control,List.of(new SourceEdit.InsertStatements(slot,index,
                List.of(new Replacement<>(donor,statement,Map.of())))));
            accepted(inserted);
            var snapshot=inserted.snapshot();
            var body=((FunctionDeclaration)snapshot.node(node(snapshot,FunctionDeclaration.class))).body();
            var branch=(IfStatement)body.statements().getFirst();
            require(body.statements().size()==2&&branch.thenBlock().statements().size()==2&&branch.elseBranch().isPresent(),
                "inserting into an unbraced then slot keeps both statements conditional and retains else");
            var first=branch.thenBlock().statements().getFirst().span();
            require(snapshot.modules().get("main.deal").source().substring(first.startScalarOffset(),first.endScalarOffset())
                .contains(index==0?"new":"old"),"unbraced insertion preserves base-relative order");
        }
        var child=control.nodes().keySet().stream().filter(ref->control.node(ref)==then.statements().getFirst()).findFirst().orElseThrow();
        var removed=SourceTransform.apply(control,List.of(new SourceEdit.Remove(child)));
        accepted(removed);
        var branch=(IfStatement)removed.snapshot().node(node(removed.snapshot(),IfStatement.class));
        require(branch.thenBlock().statements().isEmpty()&&branch.elseBranch().isPresent(),"removal leaves an empty then slot");
    }
    private static void callbacks(){
        var s=check("class Row { n: number; } class State { rows: Row[]; } function f(state: State): number[] { return state.rows.map((row: Row): number => { row.n = 1; return row.n; }); }");
        var effect=EffectAnalysis.summarize(s,Set.of(binding(s,"f"))).get(binding(s,"f"));
        require(effect.writes().stream().anyMatch(p->p.steps().contains(new PathStep.Field(binding(s,"n")))),"callback writes borrowed element: "+effect);
        require(effect.unknowns().isEmpty(),"resolved callback complete: "+effect.unknowns());
        var alias=check("class Row { n: number; } function mutate(row: Row): void { row.n = 1; } function f(row: Row): void { let fn = mutate; fn(row); }");
        var result=EffectAnalysis.summarize(alias,Set.of(binding(alias,"f"))).get(binding(alias,"f"));
        require(result.writes().stream().anyMatch(p->p.steps().contains(new PathStep.Field(binding(alias,"n")))),"function alias substitution");
        require(result.unknowns().isEmpty(),"known alias target");
    }
    private static void canonicalNullishAnnotations(){
        var source=check("function f(x: unknown | null, y: (unknown | undefined)[]): void {} ");
        var context=new deal.semantic.CanonicalTypeText.Context(new deal.semantic.ir.ModuleId("main.deal"),Set.of(),Map.of());
        var function=(FunctionDeclaration)source.node(source.binding(binding(source,"f")).declaration());
        var signature=(Type.Func)source.binding(binding(source,"f")).type();
        for(int i=0;i<function.params().size();i++)require(
            deal.semantic.CanonicalTypeText.render(function.params().get(i).type(),context).equals(
                deal.semantic.CanonicalTypeText.render(signature.paramTypes().get(i))),"canonical nullish absorption agrees across representations");
    }
    private static void diagnosticSnapshots(){
        canonicalNullishAnnotations();
        var base=check("function f(): number { return 1; }");
        var donor=check("function g(): string { return \"bad\"; }");
        var rejected=SourceTransform.apply(base,List.of(new SourceEdit.Expression(node(base,ExpressionNode.class),
            new Replacement<>(donor,node(donor,ExpressionNode.class),Map.of()))));
        require(!rejected.accepted()&&rejected.snapshot()==base,"candidate rejection retains base");
        require(rejected.diagnostics().stream().allMatch(d->d.occurrence()!=null
            &&d.occurrence().snapshotKind()==deal.diagnostics.DiagnosticOccurrence.SnapshotKind.REJECTED_CANDIDATE),
            "rejection diagnostics identify rejected candidate");
        var invalid=SourceAnalysis.check(Map.of("provider.deal","export function h(n: number): void {}",
            "main.deal","import * as p from \"./provider\"; function f(): void { p.h(\"bad\"); }"),new StubModuleResolver());
        var argumentError=invalid.diagnostics().stream().filter(d->d.code().equals("E5001")).findFirst().orElseThrow();
        require(argumentError.occurrence().sourceRevisions().keySet().containsAll(Set.of("provider.deal","main.deal")),
            "cross-module evidence owns source revision inventory");
    }
    private static void shorthandRenames(){
        diagnosticSnapshots();
        String recordText="function f(): string { let x=\"value\"; let r: Record<string,string>={x}; return r[\"x\"] as string; }";
        var record=check(recordText);
        var root=node(record,ProgramNode.class);
        require(SourcePrinter.print(record,root,new PrintContext(Map.of(),Map.of())).source().equals(recordText),"checked printer preserves Record shorthand without a field binding");
        var printed=SourcePrinter.print(record,root,new PrintContext(Map.of(binding(record,"x"),"y"),Map.of()));
        require(printed.source().equals(recordText.replace("let x=","let y=").replace("{x}","{x: y}")),"checked printer renames only the value of Record shorthand");
        check(printed.source());
        var local=SourceTransform.apply(record,List.of(new SourceEdit.Rename(binding(record,"x"),"y")));
        accepted(local);
        require(local.snapshot().modules().get("main.deal").source().contains("{x: y}"),"local rename preserves Record key");
        var object=check("class Box { x: string; } function f(): Box { let x=\"value\"; return {x}; }");
        var field=object.references().stream().filter(r->r.kind()==ReferenceKind.DECLARATION&&object.node(r.occurrence()) instanceof ClassField).findFirst().orElseThrow().target().orElseThrow();
        var value=object.references().stream().filter(r->r.kind()==ReferenceKind.DECLARATION&&object.node(r.occurrence()) instanceof VariableDeclaration).findFirst().orElseThrow().target().orElseThrow();
        var renamedValue=SourceTransform.apply(object,List.of(new SourceEdit.Rename(value,"y")));accepted(renamedValue);
        require(renamedValue.snapshot().modules().get("main.deal").source().contains("{x: y}"),"class shorthand value is independent of field");
        var renamedField=SourceTransform.apply(object,List.of(new SourceEdit.Rename(field,"y")));accepted(renamedField);
        require(renamedField.snapshot().modules().get("main.deal").source().contains("{y: x}"),"class shorthand field is independent of value");
    }
    private static void rebindings(){
        shorthandRenames();
        var base=check("function target(): number { return 7; } function main(): void {}");
        var donor=check("function source(): number { return 1; } function helper(): number { return source(); }");
        NodeRef<StatementNode> helper=(NodeRef<StatementNode>)(NodeRef<?>)donor.binding(binding(donor,"helper")).declaration();
        var r=SourceTransform.apply(base,List.of(new SourceEdit.InsertStatements(node(base,ProgramNode.class),1,
            List.of(new Replacement<>(donor,helper,Map.of(binding(donor,"source"),binding(base,"target")))))));
        accepted(r);require(r.snapshot().modules().get("main.deal").source().contains("return target();"),"explicit free rebinding");
        NodeRef<StatementNode> dependency=(NodeRef<StatementNode>)(NodeRef<?>)donor.binding(binding(donor,"source")).declaration();
        var merged=SourceTransform.apply(base,List.of(new SourceEdit.InsertStatements(node(base,ProgramNode.class),1,
            List.of(new Replacement<>(donor,helper,Map.of(binding(donor,"source"),binding(donor,"source"))),new Replacement<>(donor,dependency,Map.of())))));
        accepted(merged);require(merged.bindings().containsKey(binding(donor,"source")),"forward inserted dependency allocated");
        var imports=check(Map.of("a.deal","export class State { n: number; } export function f(s: State): number { return s.n; }",
            "b.deal","import * as A from \"./a\"; function call(s: A.State): number { return A.f(s); }"));
        var renamed=SourceTransform.apply(imports,List.of(new SourceEdit.Rename(binding(imports,"A"),"Provider")));accepted(renamed);
        require(renamed.snapshot().modules().get("b.deal").source().contains("Provider.State"),"import alias in annotations");
        var presence=check("class S { n?: number; } function f(s: S): boolean { return Object.hasOwn(s, \"n\"); }");
        var field=SourceTransform.apply(presence,List.of(new SourceEdit.Rename(binding(presence,"n"),"other")));accepted(field);
        require(field.snapshot().modules().get("main.deal").source().contains("Object.hasOwn(s, \"other\")"),"presence key bound to field");
        var collision=SourceTransform.apply(base,List.of(new SourceEdit.Rename(binding(base,"target"),"main")));
        require(!collision.accepted()&&collision.snapshot()==base,"declaration collision atomic");
    }
    private static void visibility(){
        var s=check("function f(x: number): number { { let y: number = x; let x: number = 2; return y + x; } }");
        var outer=binding(s,"x");
        var use=s.references().stream().filter(r->s.node(r.occurrence()) instanceof IdentifierExpr i&&i.name().equals("x")).findFirst().orElseThrow();
        require(use.target().filter(outer::equals).isPresent(),"producer-owned declaration-order binding");
        var r=SourceTransform.apply(s,List.of(new SourceEdit.Rename(outer,"outer")));accepted(r);
        require(r.snapshot().modules().get("main.deal").source().contains("let y: number = outer; let x"),"rename avoids later shadow");
        var malformed=SourceAnalysis.check(Map.of("main.deal","function broken(): number { return missing; } function good(): number { return 1; }"),NONE);
        require(!malformed.diagnostics().isEmpty(),"independent errors retained");
        var facts=EffectAnalysis.summarize(malformed,Set.of(binding(malformed,"good")));
        require(facts.get(binding(malformed,"good")).unknowns().isEmpty(),"unrelated error does not poison valid facts");
        var recursive=check("function f(x: number): number { if (x === 0) { return 0; } return f(x - 1); }");
        require(EffectAnalysis.summarize(recursive,Set.of(binding(recursive,"f"))).get(binding(recursive,"f")).unknowns().isEmpty(),"read-only scalar recursion has a finite memory proof");
        var loop=check("class Row { n: number; } function f(rows: Row[]): void { for (let row of rows) { row.n = 1; } }");
        var result=EffectAnalysis.summarize(loop,Set.of(binding(loop,"f"))).get(binding(loop,"f"));
        require(result.writes().stream().anyMatch(p->p.steps().contains(new PathStep.Element())&&p.steps().contains(new PathStep.Field(binding(loop,"n")))),"loop element origin");
        var top=SourceAnalysis.check(Map.of("main.deal","let x: number = 1;"),NONE);
        require(top.diagnostics().stream().anyMatch(d->d.code().equals("E1049")),"module shape checked");
    }
    private static void replacementForms(){
        var base=check("function f(): number { return 10 * 2; }");
        NodeRef<ExpressionNode> literal=(NodeRef<ExpressionNode>)(NodeRef<?>)node(base,LiteralExpr.class);
        var donor=check("function g(): number { return 1 + 2; }");
        NodeRef<ExpressionNode> sum=(NodeRef<ExpressionNode>)(NodeRef<?>)node(donor,BinaryExpr.class);
        var r=SourceTransform.apply(base,List.of(new SourceEdit.Expression(literal,new Replacement<>(donor,sum,Map.of()))));accepted(r);
        require(r.snapshot().modules().get("main.deal").source().contains("(1 + 2) * 2"),"replacement precedence preserved");
        require(r.origins().stream().anyMatch(o->o.input().isEmpty()),"synthesized precedence tokens have empty input origins");
        var sources=new LinkedHashMap<String,String>();
        sources.put("a.deal","export function target(): number { return 3; }");
        sources.put("b.deal","import * as A from \"./a\"; function main(): void {}");
        sources.put("c.deal","export function target(): number { return 4; }");
        var closure=check(sources);
        var helpers=check("function dep(): number { return 0; } function helper(): number { return dep(); }");
        NodeRef<StatementNode> h=(NodeRef<StatementNode>)(NodeRef<?>)helpers.binding(binding(helpers,"helper")).declaration();
        NodeRef<ProgramNode> module=(NodeRef<ProgramNode>)closure.nodes().keySet().stream().filter(n->n.module().equals("b.deal")&&closure.node(n) instanceof ProgramNode).findFirst().orElseThrow();
        var insert=SourceTransform.apply(closure,List.of(new SourceEdit.InsertStatements(module,1,List.of(new Replacement<>(helpers,h,Map.of(binding(helpers,"dep"),binding(closure,"target")))))));
        accepted(insert);require(insert.snapshot().modules().get("b.deal").source().contains("A.target()"),"cross-module rebinding uses import spelling");
        var retarget=SourceTransform.apply(insert.snapshot(),List.of(new SourceEdit.RetargetImport(binding(insert.snapshot(),"A"),"./c")));
        accepted(retarget);require(retarget.snapshot().modules().get("b.deal").source().contains("\"./c\""),"retarget import atomically");
    }
    private static void cloneOccurrences(){
        var base=check("function f(): void { { let x=1; x=x+1; } {} {} }");
        var blocks=base.nodes().keySet().stream().filter(n->base.node(n) instanceof Block).toList();
        var replacement=new Replacement<>(base,(NodeRef<StatementNode>)(NodeRef<?>)blocks.get(1),Map.of());
        var result=SourceTransform.apply(base,List.of(new SourceEdit.InsertStatements(blocks.get(2),0,List.of(replacement)),
            new SourceEdit.InsertStatements(blocks.get(3),0,List.of(replacement))));
        accepted(result);
        var x=binding(base,"x");
        require(Set.of(result.bindings().get(x),result.clones().get(0).get(x),result.clones().get(1).get(x)).size()==3,
            "surviving base binding and repeated clones have distinct identities");
        var donor=check("function helper(dep: number): void { { let x=dep; x=x+1; } }");
        var donorBlock=donor.nodes().keySet().stream().filter(n->donor.node(n) instanceof Block).toList().getLast();
        var destination=check("function f(left: number,right: number): void { {} {} }");
        var slots=destination.nodes().keySet().stream().filter(n->destination.node(n) instanceof Block).toList();
        var dep=binding(donor,"dep");
        var copy=(NodeRef<StatementNode>)(NodeRef<?>)donorBlock;
        var distinct=SourceTransform.apply(destination,List.of(
            new SourceEdit.InsertStatements(slots.get(1),0,List.of(new Replacement<>(donor,copy,Map.of(dep,binding(destination,"left"))))),
            new SourceEdit.InsertStatements(slots.get(2),0,List.of(new Replacement<>(donor,copy,Map.of(dep,binding(destination,"right")))))));
        accepted(distinct);
        require(distinct.clones().size()==2&&!distinct.bindings().containsKey(binding(donor,"x")),"one-to-many donor mapping is occurrence scoped");
        require(distinct.snapshot().modules().get("main.deal").source().contains("let x=left")
            &&distinct.snapshot().modules().get("main.deal").source().contains("let x=right"),"free rebinding is occurrence scoped");
    }
    private static void fragmentCloneEffects(){
        var base=check("class Box { n: number; } function probe(left: Box,right: Box): void { {} {} }");
        var fragment=SourceAnalysis.checkFragment(new FragmentInput("main.deal","let alias=arg; alias.n=9;",FragmentKind.STATEMENTS,Optional.empty()),
            new FragmentContext(base,"main.deal",Map.of("arg",base.binding(binding(base,"Box")).type()),Map.of()));
        require(fragment.snapshot().diagnostics().isEmpty(),fragment.snapshot().diagnostics());
        @SuppressWarnings("unchecked") var block=(NodeRef<StatementNode>)fragment.root().orElseThrow();
        var slots=base.nodes().keySet().stream().filter(n->base.node(n) instanceof Block).toList();
        var edits=new ArrayList<SourceEdit>();
        for(int i=1;i<=2;i++)edits.add(new SourceEdit.InsertStatements(slots.get(i),0,List.of(new Replacement<>(fragment.snapshot(),block,Map.of(
            binding(fragment.snapshot(),"arg"),binding(base,i==1?"left":"right"),
            binding(fragment.snapshot(),"n"),binding(base,"n"))))));
        var transformed=SourceTransform.apply(base,edits);accepted(transformed);
        var snapshot=transformed.snapshot();var root=binding(snapshot,"probe");
        var effect=EffectAnalysis.summarize(snapshot,Set.of(root)).get(root);
        var field=new PathStep.Field(binding(snapshot,"n"));
        require(effect.unknowns().isEmpty(),effect.unknowns());
        require(effect.writes().equals(Set.of(new AccessPath(new HeapRoot.Binding(binding(snapshot,"left")),List.of(field)),
            new AccessPath(new HeapRoot.Binding(binding(snapshot,"right")),List.of(field)))),"cloned fragment writes follow each explicit rebinding: "+effect);
    }
    private static void adversarialEdits(){
        cloneOccurrences();
        fragmentCloneEffects();
        var conflictingBase=check("function f(): void { let x=1; }");
        for(String name:List.of("f","x")) {
            var target=binding(conflictingBase,name);
            var conflict=SourceTransform.apply(conflictingBase,List.of(new SourceEdit.Remove(conflictingBase.binding(target).declaration()),
                new SourceEdit.Rename(target,"renamed")));
            require(!conflict.accepted()&&conflict.snapshot()==conflictingBase,"removing and renaming one binding must reject");
            require(conflict.diagnostics().stream().anyMatch(d->d.message().contains("Overlapping source edits")),
                "logical edit conflict is diagnosed before rechecking");
        }
        var base=check("function f(x: number): number { return x + 1; }");
        var foreign=check("function g(): number { return 3; }");
        var stale=SourceTransform.apply(base,List.of(new SourceEdit.Remove(node(foreign,FunctionDeclaration.class))));
        require(!stale.accepted()&&stale.snapshot()==base,"stale edit rollback");
        var overlap=SourceTransform.apply(base,List.of(new SourceEdit.Remove(node(base,FunctionDeclaration.class)),new SourceEdit.Remove(node(base,ReturnStatement.class))));
        require(!overlap.accepted()&&overlap.snapshot()==base,"overlapping edits rollback");
        var shadow=check("function f(x: number): number { { let x: number = 2; return x; } }");
        var deletion=SourceTransform.apply(shadow,List.of(new SourceEdit.Remove(node(shadow,VariableDeclaration.class))));
        require(!deletion.accepted()&&deletion.snapshot()==shadow,"removal cannot capture surviving reference into outer binding");
        var badName=SourceTransform.apply(base,List.of(new SourceEdit.Rename(binding(base,"x"),"x; injected")));
        require(!badName.accepted()&&badName.snapshot()==base,"invalid spelling rejected");
        var invalidIndex=SourceTransform.apply(base,List.of(new SourceEdit.InsertStatements(node(base,Block.class),99,List.of())));
        require(!invalidIndex.accepted(),"invalid base insertion index");
        var unchanged=SourceTransform.apply(base,List.of());accepted(unchanged);
        require(unchanged.bindings().size()==2,"all surviving bindings mapped without edits");
        var closure=check("function f(): number { let callback = (): number => 1; return callback(); }");
        var closureResult=SourceTransform.apply(closure,List.of());accepted(closureResult);
        BindingRef arrow=closure.references().stream().filter(r->r.kind()==ReferenceKind.DECLARATION&&closure.node(r.occurrence()) instanceof FunctionExpr).findFirst().orElseThrow().target().orElseThrow();
        require(closureResult.bindings().containsKey(arrow),"anonymous callable binding mapped");
        var contextual=SourceTransform.apply(base,List.of(new SourceEdit.Rename(binding(base,"x"),"from")));accepted(contextual);
        var annotated=check("class S { value: number; } function f(): void {}");
        var donor=SourceAnalysis.checkFragment(new FragmentInput("type.deal","number | null",FragmentKind.TYPE,Optional.empty()),new FragmentContext(annotated,"main.deal",Map.of(),Map.of()));
        NodeRef<TypeNode> target=(NodeRef<TypeNode>)(NodeRef<?>)node(annotated,NamedType.class);
        NodeRef<TypeNode> replacement=(NodeRef<TypeNode>)(NodeRef<?>)donor.root().orElseThrow();
        var annotation=SourceTransform.apply(annotated,List.of(new SourceEdit.Annotation(target,new Replacement<>(donor.snapshot(),replacement,Map.of()))));accepted(annotation);
        require(annotation.snapshot().modules().get("main.deal").source().contains("(number | null)"),"annotation replacement");
        var empty=check("");
        NodeRef<StatementNode> declaration=(NodeRef<StatementNode>)(NodeRef<?>)node(foreign,FunctionDeclaration.class);
        var inserted=SourceTransform.apply(empty,List.of(new SourceEdit.InsertStatements(node(empty,ProgramNode.class),0,List.of(new Replacement<>(foreign,declaration,Map.of())))));accepted(inserted);
        require(inserted.bindings().containsKey(binding(foreign,"g")),"empty module insertion");
    }
    private static void importedNominals(){
        var sources=Map.of(
            "embedding/graphics.d.deal","export class Shape { x: number; }",
            "bridge.deal","import * as graphics from \"embedding/graphics\"; "
                +"export function probe(): graphics.Shape[] { return []; } "
                +"export function nested(mapper: (items: readonly graphics.Shape[]) => graphics.Shape | null): graphics.Shape | null { return mapper([]); }",
            "main.deal","import * as bridge from \"./bridge\"; function main(): void { let shapes = bridge.probe(); }");
        var source=check(sources);
        var shape=(Type.Class)source.binding(binding(source,"Shape")).type();
        var probe=(Type.Func)source.binding(binding(source,"probe")).type();
        require(((Type.Array)probe.returnType()).element().equals(shape),"exported signature retains defining nominal identity");
        require(shape.providerModule().equals("embedding/graphics.d.deal"),"alias is not a nominal provider");
        var nested=(Type.Func)source.binding(binding(source,"nested")).type();
        require(((Type.Nullable)nested.returnType()).inner().equals(shape),"nested exported nullable nominal");
        var callback=(Type.Func)nested.paramTypes().getFirst();
        require(((Type.Array)callback.paramTypes().getFirst()).readonly(),"nested readonly callback parameter");
        require(((Type.Array)callback.paramTypes().getFirst()).element().equals(shape),"nested callback identity");
        NodeRef<CallExpr> call=(NodeRef<CallExpr>)(NodeRef<?>)source.nodes().keySet().stream()
            .filter(n->source.node(n) instanceof CallExpr c&&c.callee() instanceof MemberAccessExpr).findFirst().orElseThrow();
        require(source.resolvedCall(call).candidates().equals(Set.of(binding(source,"probe"))),"checker-selected imported callee");
        var renamed=SourceTransform.apply(source,List.of(new SourceEdit.Rename(binding(source,"Shape"),"Outline")));accepted(renamed);
        require(renamed.snapshot().modules().get("bridge.deal").source().contains("graphics.Outline[]"),"rename crosses exported nested signatures");
        require(((Type.Array)((Type.Func)renamed.snapshot().binding(renamed.bindings().get(binding(source,"probe"))).type()).returnType()).element()
            .equals(renamed.snapshot().binding(renamed.bindings().get(binding(source,"Shape"))).type()),"rechecked signature keeps renamed declaration identity");
        var roundTrip=new TreeMap<String,String>();
        renamed.snapshot().modules().forEach((path,module)->roundTrip.put(path,SourcePrinter.print(module.ast()).source()));
        check(roundTrip);
    }

    private static void selectedOperations(){
        for(BuiltinCall builtin:BuiltinCall.values())require(IntrinsicOperation.builtin(builtin)!=null,"builtin has typed operation: "+builtin);
        for(StringIntrinsic intrinsic:StringIntrinsic.values())require(IntrinsicOperation.string(intrinsic)!=null,"string has typed operation: "+intrinsic);
        var source=check("class Holder { slice: () => number; } function f(holder: Holder, values: number[], text: string, n: number): void { "
            +"holder.slice(); values.slice(); values.map((value: number): number => value + 1); text.trim(); text.split(\",\"); n.toFixed(2); Date.now(); }");
        var operations=source.modules().get("main.deal").checks().selections().intrinsics();
        require(new HashSet<>(operations.values()).equals(Set.of(IntrinsicOperation.ARRAY_SLICE,IntrinsicOperation.ARRAY_MAP,
            IntrinsicOperation.STRING_TRIM,IntrinsicOperation.STRING_SPLIT,IntrinsicOperation.NUMBER_TO_FIXED,IntrinsicOperation.DATE_NOW)),"only selected intrinsics recorded");
        for(var ref:source.nodes().keySet())if(source.node(ref) instanceof CallExpr call){
            var target=source.resolvedCall((NodeRef<CallExpr>)(NodeRef<?>)ref);
            if(call.callee() instanceof MemberAccessExpr member&&member.object() instanceof IdentifierExpr id&&id.name().equals("holder"))
                require(target.dispatch()==Dispatch.DYNAMIC&&!target.complete(),"same-spelled callable field remains dynamic");
            else require(target.dispatch()==Dispatch.INTRINSIC&&target.complete()&&target.intrinsicId().orElseThrow().equals(operations.get(call).id()),"snapshot projects checked operation");
        }
        var summary=EffectAnalysis.summarize(source,Set.of(binding(source,"f"))).get(binding(source,"f"));
        require(summary.unknowns().stream().anyMatch(u->u.kind()==UnknownKind.UNRESOLVED_CALL),"callable field cannot grant a complete effect proof");
        for(IntrinsicOperation operation:IntrinsicOperation.values()){
            String expression=switch(operation){
                case CONSOLE_LOG -> "console.log(text)"; case CONSOLE_ERROR -> "console.error(text)";
                case MATH_MIN, MATH_MAX, MATH_POW -> operation.id()+"(n, n)";
                case MATH_FLOOR, MATH_CEIL, MATH_SQRT, MATH_ABS, MATH_ROUND,
                    NUMBER_IS_FINITE, NUMBER_IS_NAN -> operation.id()+"(n)";
                case DATE_NOW -> "Date.now()"; case ARRAY_IS_ARRAY -> "Array.isArray(values)";
                case ARRAY_FROM -> "Array.from(values, (value: number): number => value)";
                case OBJECT_KEYS -> "Object.keys(record)"; case JSON_PARSE -> "JSON.parse(text)";
                case JSON_STRINGIFY -> "JSON.stringify(record)";
                case STRING_CONVERT -> "String(n)"; case NUMBER_CONVERT -> "Number(text)";
                case NUMBER_TO_FIXED -> "n.toFixed(2)";
                case ARRAY_PUSH, ARRAY_INCLUDES, ARRAY_INDEX_OF -> "values."+operation.id().substring(operation.id().lastIndexOf('.')+1)+"(n)";
                case ARRAY_POP -> "values.pop()"; case ARRAY_SPLICE -> "values.splice(0, 1)";
                case ARRAY_SLICE -> "values.slice()"; case ARRAY_CONCAT -> "values.concat(values)";
                case ARRAY_JOIN -> "texts.join(text)";
                case ARRAY_MAP -> "values.map((value: number): number => value)";
                case ARRAY_FIND, ARRAY_FIND_INDEX, ARRAY_FILTER, ARRAY_SOME, ARRAY_EVERY ->
                    "values."+operation.id().substring(operation.id().lastIndexOf('.')+1)+"((value: number): boolean => value > 0)";
                case ARRAY_TO_SORTED -> "values.toSorted((a: number, b: number): number => a - b)";
                case STRING_SUBSTRING, STRING_SLICE -> "text."+operation.id().substring(operation.id().lastIndexOf('.')+1)+"(0, 1)";
                case STRING_TO_LOWER_CASE, STRING_TO_UPPER_CASE, STRING_TRIM -> "text."+operation.id().substring(operation.id().lastIndexOf('.')+1)+"()";
                case STRING_INDEX_OF, STRING_LAST_INDEX_OF, STRING_INCLUDES, STRING_STARTS_WITH, STRING_ENDS_WITH, STRING_SPLIT ->
                    "text."+operation.id().substring(operation.id().lastIndexOf('.')+1)+"(text)";
                case STRING_REPLACE -> "text.replace(text, text)";
            };
            var checked=check("function f(values: number[], texts: string[], text: string, n: number, record: Record<string, unknown>): void { "+expression+"; }");
            var effects=EffectAnalysis.summarize(checked,Set.of(binding(checked,"f"))).get(binding(checked,"f"));
            require(effects.calls().contains(new CallTarget(Dispatch.INTRINSIC,Set.of(),Optional.of(operation.id()),true)),"selected operation exposed: "+operation);
            boolean unsupported=Set.of(IntrinsicOperation.CONSOLE_LOG,IntrinsicOperation.CONSOLE_ERROR).contains(operation);
            require(effects.unknowns().isEmpty()!=unsupported,"explicit memory classification: "+operation+" "+effects.unknowns());
            if(operation==IntrinsicOperation.JSON_STRINGIFY) {
                require(effects.reads().stream().anyMatch(path -> path.root() instanceof HeapRoot.Binding b
                    && ((Parameter)checked.node(checked.binding(b.binding()).declaration())).name().equals("record") && path.steps().isEmpty()),"stringify whole-root recursive read");
                require(effects.writes().isEmpty()&&effects.escapes().isEmpty(),"stringify neither mutates nor escapes input");
            }
            if(operation==IntrinsicOperation.STRING_SPLIT)require(effects.aliases().stream().anyMatch(alias->alias.targets().stream().anyMatch(path->path.root() instanceof HeapRoot.Allocation)),"split retains fresh array origin");
        }
    }

    private static void geometry(){
        for(String expression:List.of("((value))", "(/*before*/ value /*after*/)", "((value + 1))")){
            var source=check("function f(value: number): number { return "+expression+"; }");
            var function=(FunctionDeclaration)source.node(source.binding(binding(source,"f")).declaration());
            ExpressionNode value=((ReturnStatement)function.body().statements().getFirst()).expr().orElseThrow();
            NodeRef<ExpressionNode> ref=(NodeRef<ExpressionNode>)(NodeRef<?>)source.nodes().keySet().stream().filter(n->source.node(n)==value).findFirst().orElseThrow();
            var printed=SourcePrinter.print(source,ref,new PrintContext(Map.of(),Map.of()));
            require(printed.source().equals(expression),"root expression envelope retained separately: "+printed.source());
            var renamed=SourceTransform.apply(source,List.of(new SourceEdit.Rename(binding(source,"value"),"argument")));accepted(renamed);
            require(renamed.snapshot().modules().get("main.deal").source().contains(expression.replace("value","argument")),"binding token rename preserves envelope");
            var donor=check("function constant(): number { return 7; }");
            var literal=node(donor,LiteralExpr.class);
            var changed=SourceTransform.apply(source,List.of(new SourceEdit.Expression(ref,new Replacement<>(donor,(NodeRef<ExpressionNode>)(NodeRef<?>)literal,Map.of()))));accepted(changed);
            require(changed.snapshot().modules().get("main.deal").source().contains("return (7);"),"replacement consumes full expression envelope");
        }
        var template=check("function f(value: number): string { return `${(/*😀*/value)}`; }");
        var id=template.nodes().keySet().stream().filter(n->template.node(n) instanceof IdentifierExpr i&&i.name().equals("value")).findFirst().orElseThrow();
        require(SourcePrinter.print(template,id,new PrintContext(Map.of(),Map.of())).source().equals("(/*😀*/value)"),"template subparser exports envelope facts");
    }

    private static void closureReuse(){
        var source=check(Map.of("a.deal","export function value(): number { return 1; }",
            "b.deal","import * as A from \"./a\"; export function result(): number { return A.value(); }",
            "main.deal","import * as B from \"./b\"; function main(): void { let x = B.result(); }",
            "unrelated.deal","export function untouched(): number { return 3; }"));
        var changed=SourceTransform.apply(source,List.of(new SourceEdit.Rename(binding(source,"x"),"local")));accepted(changed);
        for(String module:List.of("a.deal","b.deal","unrelated.deal"))
            require(source.modules().get(module).ast()==changed.snapshot().modules().get(module).ast(),"unchanged checked dependency reused: "+module);
        var upstream=SourceTransform.apply(source,List.of(new SourceEdit.Rename(binding(source,"value"),"renamed")));accepted(upstream);
        require(source.modules().get("main.deal").checks()!=upstream.snapshot().modules().get("main.deal").checks(),"transitive importer rechecked");
        require(source.modules().get("main.deal").ast()==upstream.snapshot().modules().get("main.deal").ast(),"unchanged immutable syntax shared across rechecks");
        require(source.modules().get("unrelated.deal").ast()==upstream.snapshot().modules().get("unrelated.deal").ast(),"unrelated closure retained");
        require(changed.bindings().containsKey(binding(source,"untouched")),"unchanged module bindings map to new revision");
        var fragment=SourceAnalysis.checkFragment(new FragmentInput("reuse-expression","B.result()",FragmentKind.EXPRESSION,Optional.empty()),
            new FragmentContext(source,"main.deal",Map.of(),Map.of())).snapshot();
        for(String module:List.of("a.deal","b.deal","unrelated.deal"))
            require(fragment.modules().get(module)==source.modules().get(module),"immutable checked dependency/index reused: "+module);
        var rebuilt=check(fragment.modules().entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,e->e.getValue().source())));
        require(fragment.modules().get("main.deal").checks().symbolTable().resolve("fragment")==null,
            "fragment wrapper has no lexical binding");
        var probe=SourceAnalysis.checkFragment(new FragmentInput("reuse-expression","B.result()",FragmentKind.EXPRESSION,Optional.empty()),
            new FragmentContext(source,"main.deal",Map.of(),Map.of()));
        var probeRoot=(NodeRef<ExpressionNode>)(NodeRef<?>)probe.root().orElseThrow();
        Object rootBeforeIndex=probe.snapshot().node(probeRoot);
        require(probe.snapshot().type(probeRoot)==Type.Number.INSTANCE,"fragment root type available before occurrence indexing");
        require(probe.snapshot().nodes().containsKey(probeRoot)&&probe.snapshot().node(probeRoot)==rootBeforeIndex,
            "root handle and syntax survive occurrence indexing");
        require(probe.snapshot().references().equals(fragment.references()),"first-query order preserves checked references");
        require(fragment.references().stream().map(r->r.kind()+":"+r.occurrence().module()+":"+r.occurrence().id()+":"+r.target().map(b->b.module()+":"+b.id())).toList()
            .equals(rebuilt.references().stream().map(r->r.kind()+":"+r.occurrence().module()+":"+r.occurrence().id()+":"+r.target().map(b->b.module()+":"+b.id())).toList()),"rebased cached references equal independent full indexing");
        for(var ref:fragment.nodes().keySet()) {
            require(fragment.node(ref)==rebuilt.node(new NodeRef<>(rebuilt.revision(),ref.module(),ref.id()))
                ||fragment.node(ref).equals(rebuilt.node(new NodeRef<>(rebuilt.revision(),ref.module(),ref.id()))),"rebased node order stable");
            if(fragment.node(ref) instanceof CallExpr) {
                var actual=fragment.resolvedCall((NodeRef<CallExpr>)(NodeRef<?>)ref);
                var expected=rebuilt.resolvedCall(new NodeRef<CallExpr>(rebuilt.revision(),ref.module(),ref.id()));
                require(actual.dispatch()==expected.dispatch()&&actual.complete()==expected.complete()
                    &&actual.intrinsicId().equals(expected.intrinsicId())
                    &&actual.candidates().stream().map(b->b.module()+":"+b.id()).collect(java.util.stream.Collectors.toSet())
                        .equals(expected.candidates().stream().map(b->b.module()+":"+b.id()).collect(java.util.stream.Collectors.toSet())),"cached cross-module call identity equals rebuilt identity");
            }
        }
        var capture=check(Map.of("a.deal","export class Shape { x: number; }",
            "b.deal","import * as A from \"./a\"; function use(value: A.Shape): number { return value.x; }"));
        var donor=check("export class Shape { x: number; }");
        var replaced=SourceTransform.apply(capture,List.of(new SourceEdit.Remove(node(capture,ExportDeclaration.class)),
            new SourceEdit.InsertStatements((NodeRef<ProgramNode>)(NodeRef<?>)capture.nodes().keySet().stream()
                .filter(n->n.module().equals("a.deal")&&capture.node(n) instanceof ProgramNode).findFirst().orElseThrow(),0,
                List.of(new Replacement<>(donor,(NodeRef<StatementNode>)(NodeRef<?>)node(donor,ExportDeclaration.class),Map.of())))));
        require(!replaced.accepted()&&replaced.snapshot()==capture,"unchanged importer cannot silently bind a replacement declaration");
        require(source.revision().equals(check(source.modules().entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,e->e.getValue().source()))).revision()),"reuse never mutates old revision");
        try{upstream.snapshot().binding(binding(source,"value"));throw new AssertionError("stale binding admitted");}catch(IllegalArgumentException expected){checks++;}
    }

    private static void closureScaling(){
        for(int count:List.of(64,128,256)){
            var sources=new TreeMap<String,String>();
            StringBuilder declarations=new StringBuilder();
            for(int i=0;i<count;i++)declarations.append("export function f").append(i)
                .append("(x: number): number { return x + ").append(i).append("; }\n");
            sources.put("main.deal",declarations.toString());
            for(int i=0;i<16;i++)sources.put("dependency"+i+".deal","export class Dependency"+i+" { value: number; }");
            long start=System.nanoTime();var source=check(sources);long checked=System.nanoTime();
            var renamed=SourceTransform.apply(source,List.of(new SourceEdit.Rename(binding(source,"f0"),"renamed")));accepted(renamed);
            long edited=System.nanoTime();
            require(renamed.bindings().size()==source.references().stream().filter(r->r.kind()==ReferenceKind.DECLARATION).count(),"complete binding mapping at scale");
            for(String module:sources.keySet())if(!module.equals("main.deal"))
                require(source.modules().get(module).ast()==renamed.snapshot().modules().get(module).ast(),"unchanged dependency reuse at scale");
            require(source.modules().get("main.deal").source().contains("function f0("),"base remains unchanged at scale");
            System.out.printf(Locale.ROOT,"Source closure functions=%d dependencies=16 check_ms=%.3f edit_ms=%.3f%n",
                count,(checked-start)/1e6,(edited-checked)/1e6);
        }
    }

    private static void productionFrontendParity() throws Exception {
        var root=java.nio.file.Files.createTempDirectory("deal-source-parity-");
        try {
            var texts=Map.of("shape.deal","export class Shape { x: number; }",
                "bridge.deal","import * as graphics from \"./shape\"; export function probe(): readonly graphics.Shape[] { return []; }",
                "api.d.deal","import * as graphics from \"./shape\"; export function shapes(): readonly graphics.Shape[];",
                "main.deal","import * as bridge from \"./bridge\"; import * as api from \"api\"; export function main(): void { let shapes = bridge.probe(); }");
            var src=root.resolve("src");java.nio.file.Files.createDirectories(src);
            for(var entry:texts.entrySet())java.nio.file.Files.writeString(src.resolve(entry.getKey()),entry.getValue());
            var invocation=deal.semantic.CompilerProfileProvider.resolve(deal.semantic.ReleaseConfiguration.CURRENT_RELEASE_STATE,
                deal.semantic.ReleaseConfiguration.releaseCapabilityRegistry());
            var compiler=new deal.module.CompilationOrchestrator(src.resolve("main.deal").toAbsolutePath(),root.resolve("out"),
                false,false,false,false,deal.codegen.Backend.JS,Map.of("api",src.resolve("api.d.deal").toAbsolutePath().toString()),List.of(src.toAbsolutePath()),null,invocation);
            require(compiler.compile()&&compiler.diagnostics().isEmpty(),compiler.diagnostics());
            var modules=new HashMap<String,deal.semantic.CheckedModuleInput>();
            compiler.checkedProject().input().modules().forEach(module->modules.put(module.moduleId().path(),module));
            Symbol.ModuleSymbol api=(Symbol.ModuleSymbol)modules.get("main").checks().symbolTable().resolve("api");
            Symbol.ClassSymbol productionShape=(Symbol.ClassSymbol)modules.get("shape").checks().symbolTable().resolve("Shape");
            require(((Type.Array)((Type.Func)api.exports().get("shapes")).returnType()).element()
                .equals(new Type.Class(productionShape.name(),productionShape.identity(),productionShape.modulePath())),
                "declaration exports corrected with canonical imported identity before importer checking");
            var supplied=check(texts);
            require(((Type.Array)((Type.Func)((Symbol.ModuleSymbol)supplied.modules().get("main.deal").checks().symbolTable().resolve("api"))
                .exports().get("shapes")).returnType()).element().equals(supplied.binding(binding(supplied,"Shape")).type()),
                "supplied declaration closure retains its own defining identity");
            var identities=new HashMap<String,deal.identity.CanonicalModuleIdentity>();
            identities.put("",deal.identity.CanonicalModuleIdentity.BuiltinModule.INSTANCE);
            modules.forEach((path,module)->module.checks().symbolTable().symbols().values().forEach(symbol->{
                if(symbol instanceof Symbol.ClassSymbol cls&&cls.modulePath().equals(path))identities.put(path,cls.identity().moduleIdentity());
            }));
            ModuleResolver resolver=new ModuleResolver(){
                String target(String path){return path.startsWith("./")?path.substring(2):path;}
                public Map<String,Type> resolveModule(String path,String from,Set<String> progress){
                    if(path.equals("api"))return api.exports();
                    var module=modules.get(target(path));return deal.module.FrontendPreparation.exports(module.ast(),module.checks().symbolTable());
                }
                public Map<String,Symbol.ClassSymbol> resolveModuleClassSymbols(String path,String from,Set<String> progress){
                    var result=new HashMap<String,Symbol.ClassSymbol>();
                    if(path.equals("api"))return result;
                    modules.get(target(path)).checks().symbolTable().symbols().forEach((name,symbol)->{if(symbol instanceof Symbol.ClassSymbol cls)result.put(name,cls);});return result;
                }
                public Map<String,Symbol.FunctionSymbol> resolveModuleFunctionSymbols(String path,String from,Set<String> progress){
                    var result=new HashMap<String,Symbol.FunctionSymbol>();
                    if(path.equals("api"))return result;
                    modules.get(target(path)).checks().symbolTable().symbols().forEach((name,symbol)->{if(symbol instanceof Symbol.FunctionSymbol function)result.put(name,function);});return result;
                }
                public Symbol.ClassSymbol resolveClassSymbol(String name,String path,String from){
                    var module=modules.get(target(path));if(module==null)return null;
                    Symbol symbol=module.checks().symbolTable().resolve(name);return symbol instanceof Symbol.ClassSymbol cls?cls:null;
                }
            };
            for(var module:modules.values()){
                String path=module.moduleId().path();
                var parsed=deal.module.FrontendPreparation.parse(texts.get(path+".deal"),module.sourceId(),false);
                var resolved=deal.module.FrontendPreparation.resolve(path,parsed.parse().program(),resolver,identities::get);
                var checked=deal.module.FrontendPreparation.check(path,parsed.parse().program(),resolved);
                require(parsed.shape().isEmpty()&&resolved.names().diagnostics().isEmpty()&&checked.diagnostics().isEmpty(),"shared preparation diagnostics match production");
                require(resolved.exports().equals(deal.module.FrontendPreparation.exports(module.ast(),module.checks().symbolTable())),"exact production canonical identities and signatures: "+path);
                require(new HashSet<>(checked.selections().intrinsics().values()).equals(new HashSet<>(module.checks().selections().intrinsics().values())),"production intrinsic selection parity");
            }
        } finally { CompositionProductionTest.remove(root); }
    }

    private static void invalidClosures(){
        for(String type:List.of("missing.Shape", "NoSuchType", "missing.Shape[]", "(x: missing.Shape) => missing.Shape")){
            var invalid=SourceAnalysis.check(Map.of("main.deal","export function f(value: "+type+"): void {}"),NONE);
            require(!invalid.diagnostics().isEmpty(),"invalid exported signature is diagnostic, not invariant exception: "+type);
        }
        var declaration=SourceAnalysis.check(Map.of("bad.d.deal","export function f(): number { return 1; }"),NONE);
        require(declaration.diagnostics().stream().anyMatch(d->d.code().equals("E7001")),"declaration validation independent of export typing");
        var cycle=SourceAnalysis.check(Map.of("a.deal","import * as B from \"./b\"; export class A {}",
            "b.deal","import * as A from \"./a\"; export class B {}"),NONE);
        require(cycle.diagnostics().stream().anyMatch(d->d.code().equals("E2005")&&d.facts().reason().equals("module.import-cycle")),"shared complete graph admission");
        for(String text:List.of("export function broken(value:): number { return ; }", "function f(): void { let pending: number; }"))
            require(SourceAnalysis.check(Map.of("main.deal",text),NONE).nodes()!=null,"recovery and absent forms remain traversable");
    }

    private static void scalarHostEffects(){
        var source=check(Map.of("host.d.deal","export function scalar(value: string): Promise<string | null>; export function aggregate(value: unknown): number;",
            "main.deal","import * as host from \"host\"; class State { text: string; } async function safe(state: State): Promise<string | null> { return await host.scalar(state.text); } function unsafe(borrowed: State): number { return host.aggregate(borrowed); }"));
        var summaries=EffectAnalysis.summarize(source,Set.of(binding(source,"safe"),binding(source,"unsafe")));
        var safe=summaries.get(binding(source,"safe"));
        require(safe.unknowns().isEmpty()&&safe.writes().isEmpty()&&safe.escapes().isEmpty(),"scalar host boundary cannot obtain caller heap: "+safe);
        require(safe.calls().size()==1&&safe.calls().iterator().next().complete(),"scalar host call fact retained for caller effect policy");
        var unsafe=summaries.get(binding(source,"unsafe"));
        require(unsafe.unknowns().stream().anyMatch(u->u.kind()==UnknownKind.UNRESOLVED_CALL),"reference-bearing external remains conservative");
        require(unsafe.escapes().stream().anyMatch(p->p.root().equals(new HeapRoot.Binding(binding(source,"borrowed")))),"external reference escape retained");
        var root=EffectAnalysis.summarize(source,Set.of(binding(source,"scalar"))).get(binding(source,"scalar"));
        require(root.unknowns().stream().anyMatch(u->u.kind()==UnknownKind.UNRESOLVED_CALL),"missing root body remains unknown");
        var catches=check(Map.of("host.d.deal","export function scalar(value: number): void;",
            "main.deal","import * as host from \"host\"; class Box { ns: number[]; } function f(box: Box): void { let xs:number[]=[]; try { xs=box.ns; host.scalar(1); xs=[]; } catch(e) {xs[0]=9;} }"));
        var caught=EffectAnalysis.summarize(catches,Set.of(binding(catches,"f"))).get(binding(catches,"f"));
        require(caught.unknowns().isEmpty(),"scalar host call memory proof keeps checked exception edges");
        require(caught.writes().stream().anyMatch(p->p.root().equals(new HeapRoot.Binding(binding(catches,"box")))&&!p.steps().isEmpty()),"scalar host call can throw before alias reset");
    }
    private static void boundaryEffects(){
        var caught=check(Map.of("host.d.deal","export function read(): Promise<number>; export function outcome(error: unknown): number;",
            "main.deal","import * as host from \"host\"; async function probe(): Promise<number> { try { return await host.read(); } catch(e) { return host.outcome(e); } }"));
        require(!EffectAnalysis.summarize(caught,Set.of(binding(caught,"probe"))).get(binding(caught,"probe")).unknowns().isEmpty(),"caught identity alone grants no native memory proof");
        var summary=EffectAnalysis.summarize(caught,Set.of(binding(caught,"probe")),Map.of(binding(caught,"outcome"),EffectAnalysis.ExternalMemory.READ_ONLY)).get(binding(caught,"probe"));
        require(summary.unknowns().isEmpty(),"contracted read-only Error boundary: "+summary);
        require(summary.calls().size()==2,"native calls remain visible");
        require(summary.escapes().isEmpty()&&summary.writes().isEmpty(),"read-only contract cannot retain or mutate Error");
        try { EffectAnalysis.summarize(caught,Set.of(binding(caught,"probe")),Map.of(binding(caught,"probe"),EffectAnalysis.ExternalMemory.READ_ONLY));throw new AssertionError("local contract accepted"); }
        catch(IllegalArgumentException expected){checks++;}
        var foreign=check("function other(): number { return 1; }");
        try { EffectAnalysis.summarize(caught,Set.of(binding(caught,"probe")),Map.of(binding(foreign,"other"),EffectAnalysis.ExternalMemory.READ_ONLY));throw new AssertionError("foreign contract accepted"); }
        catch(IllegalArgumentException expected){checks++;}
        for(String body:List.of("try { throw error; } catch(e) { return host.outcome(e); }",
            "let own: Box = {error: error}; return host.outcome(own);",
            "try { host.touch(error); } catch(e) { return host.outcome(e); } return 0;")) {
            var borrowed=check(Map.of("host.d.deal","export function outcome(error: unknown): number; export function touch(error: unknown): void;",
                "main.deal","import * as host from \"host\"; class Box { error: Error; } function probe(error: Error): number { "+body+" }"));
            var effects=EffectAnalysis.summarize(borrowed,Set.of(binding(borrowed,"probe"))).get(binding(borrowed,"probe"));
            require(!effects.unknowns().isEmpty(),"borrowed caught/nested host input remains unknown: "+body);
        }
        var json=check("function probe(text: string): number { let value: Record<string, unknown> = JSON.parse(text); return Object.keys(value).length; }");
        require(EffectAnalysis.summarize(json,Set.of(binding(json,"probe"))).get(binding(json,"probe")).unknowns().isEmpty(),"contextual JSON parse memory proof");
        var injected=check("function probe(text: string, borrowed: number[]): void { let value: Record<string, unknown> = JSON.parse(text); value[\"x\"] = borrowed; let alias = value[\"x\"] as number[]; alias[0] = 9; }");
        var injection=EffectAnalysis.summarize(injected,Set.of(binding(injected,"probe"))).get(binding(injected,"probe"));
        require(injection.writes().stream().anyMatch(p->p.root().equals(new HeapRoot.Binding(binding(injected,"borrowed")))),"decoded graph cannot hide injected borrowed alias");
        var observed=check("function probe(text: string, borrowed: number[]): string | undefined { let value: Record<string, unknown> = JSON.parse(text); value[\"x\"] = borrowed; return JSON.stringify(value); }");
        var observations=EffectAnalysis.summarize(observed,Set.of(binding(observed,"probe"))).get(binding(observed,"probe"));
        require(observations.reads().stream().anyMatch(p->p.root().equals(new HeapRoot.Binding(binding(observed,"borrowed")))),"whole-graph reads include borrowed values stored into decoded graph");
        String recursive="function equal(left: unknown, right: unknown): boolean { if (Array.isArray(left) && Array.isArray(right)) { let a = left as readonly unknown[]; let b = right as readonly unknown[]; let i = 0; while(i < a.length) { if(!equal(a[i],b[i])) { return false; } i = i+1; } } return left === right; }";
        var equality=check(recursive+" function probe(left: string,right: string): boolean { return equal(JSON.parse(left),JSON.parse(right)); }");
        require(EffectAnalysis.summarize(equality,Set.of(binding(equality,"probe"))).get(binding(equality,"probe")).unknowns().isEmpty(),"recursive equality over fresh JSON");
        var objectEquality=check("function equal(left: unknown,right: unknown): boolean { if(typeof left === \"object\" && typeof right === \"object\" && left !== null && right !== null) { let a = left as Record<string, unknown>; let b = right as Record<string, unknown>; for(let key of Object.keys(a)) { if(!Object.hasOwn(b,key) || !equal(a[key],b[key])) { return false; } } return true; } return left === right; }");
        var objectEffects=EffectAnalysis.summarize(objectEquality,Set.of(binding(objectEquality,"equal"))).get(binding(objectEquality,"equal"));
        require(objectEffects.unknowns().isEmpty()&&objectEffects.writes().isEmpty(),"read-only recursive Record traversal: "+objectEffects.unknowns());
        for(String param:List.of("left","right"))require(objectEffects.reads().stream().anyMatch(p->p.root().equals(new HeapRoot.Binding(binding(objectEquality,param)))&&p.steps().isEmpty()),"recursive traversal conservatively reads argument root: "+param);
        var mutation=check("class Box { n: number; } function recur(box: Box, n: number): number { if(n === 0) { box.n = 9; return 0; } return recur(box,n-1); }");
        require(EffectAnalysis.summarize(mutation,Set.of(binding(mutation,"recur"))).get(binding(mutation,"recur")).unknowns().stream().anyMatch(u->u.kind()==UnknownKind.ANALYSIS_LIMIT),"mutating recursion keeps bounded fallback");
        for(String implementation:List.of(
            "function a(xs: number[], n: number): number { return b(xs,n); } function b(xs: number[], n: number): number { if(n === 0) { xs[0] = 9; return 0; } return a(xs,n-1); }",
            "function a(xs: number[], n: number): number { return a(xs,n-1); }")) {
            var checked=check(implementation);var effect=EffectAnalysis.summarize(checked,Set.of(binding(checked,"a"))).get(binding(checked,"a"));
            if(implementation.contains("xs[0]"))require(!effect.unknowns().isEmpty()&&!effect.writes().isEmpty(),"mutual recursion cannot hide a store");
            else require(effect.unknowns().isEmpty(),"recursive memory proof is not a termination proof");
        }
        var retained=check(Map.of("host.d.deal","export function read(thrown: unknown): number;",
            "main.deal","import * as host from \"host\"; function probe(error: Error): number { try { host.read(error); return 0; } catch(e) { (e as Error).message = \"changed\"; return 1; } }"));
        var retainedEffect=EffectAnalysis.summarize(retained,Set.of(binding(retained,"probe")),Map.of(binding(retained,"read"),EffectAnalysis.ExternalMemory.READ_ONLY)).get(binding(retained,"probe"));
        require(retainedEffect.writes().stream().anyMatch(p->p.root().equals(new HeapRoot.Binding(binding(retained,"error")))),"contracted host throw preserves argument Error identity: "+retainedEffect);
        var referenceResult=check(Map.of("host.d.deal","export function value(error: unknown): unknown;","main.deal","function f(): void {}"));
        try { EffectAnalysis.summarize(referenceResult,Set.of(binding(referenceResult,"f")),Map.of(binding(referenceResult,"value"),EffectAnalysis.ExternalMemory.READ_ONLY));throw new AssertionError("reference result contract accepted"); }
        catch(IllegalArgumentException expected){checks++;}
        var stale=SourceAnalysis.checkFragment(new FragmentInput("test","1",FragmentKind.EXPRESSION,Optional.empty()),new FragmentContext(caught,"main.deal",Map.of(),Map.of())).snapshot();
        try { EffectAnalysis.summarize(stale,Set.of(binding(stale,"probe")),Map.of(binding(caught,"outcome"),EffectAnalysis.ExternalMemory.READ_ONLY));throw new AssertionError("stale contract accepted"); }
        catch(IllegalArgumentException expected){checks++;}
        var never=check(Map.of("host.d.deal","export function stop(error: unknown): never;","main.deal","import * as host from \"host\"; function f(error: Error): never { return host.stop(error); }"));
        try { EffectAnalysis.summarize(never,Set.of(binding(never,"f")),Map.of(binding(never,"stop"),EffectAnalysis.ExternalMemory.READ_ONLY));throw new AssertionError("never contract fabricates completion"); }
        catch(IllegalArgumentException expected){checks++;}
    }
    private static void clockEffects(){
        var source=check("function clock(): number { return Date.now(); }");
        var clock=EffectAnalysis.summarize(source,Set.of(binding(source,"clock"))).get(binding(source,"clock"));
        var target=new CallTarget(Dispatch.INTRINSIC,Set.of(),Optional.of("Date.now"),true);
        require(clock.unknowns().isEmpty(),"clock has complete memory effects: "+clock.unknowns());
        require(clock.calls().equals(Set.of(target)),"clock call retained for consumer policy: "+clock.calls());
        require(clock.writes().isEmpty(),"clock does not write DEAL storage");
        require(clock.escapes().isEmpty(),"clock does not escape DEAL storage");
        require(clock.aliases().isEmpty()&&clock.returns().isEmpty(),"clock number has no heap origins");

        for(String value:List.of("Date.now()","clock()")){
            var update=check("class State { timestamp: number; } function clock(): number { return Date.now(); } "
                +"function stamp(state: State): void { state.timestamp = "+value+"; }");
            var effect=EffectAnalysis.summarize(update,Set.of(binding(update,"stamp"))).get(binding(update,"stamp"));
            var slot=new AccessPath(new HeapRoot.Binding(binding(update,"state")),List.of(new PathStep.Field(binding(update,"timestamp"))));
            require(effect.unknowns().isEmpty(),"clock update has complete memory effects: "+effect.unknowns());
            require(effect.calls().contains(target),"direct/transitive clock call retained");
            require(effect.writes().equals(Set.of(slot)),"clock handling preserves exact state write: "+effect.writes());
            require(effect.escapes().isEmpty(),"timestamp assignment does not escape storage");
        }
    }
    private static void effectOperations(){
        var source=check("class Row { n: number; } function f(rows: Row[], flag: boolean): Row[] { let own = rows.slice(); if (flag) { own = rows.concat([]); } else { own = rows.filter((row: Row): boolean => row.n > 0); } while (flag) { own.push(rows[0]); break; } let removed = own.splice(0, 1); let last = own.pop(); if (last !== undefined) { last.n += 1; } return removed; }");
        var summary=EffectAnalysis.summarize(source,Set.of(binding(source,"f"))).get(binding(source,"f"));
        require(summary.unknowns().isEmpty(),"known copy/filter/splice/pop effects: "+summary.unknowns());
        require(summary.returns().stream().anyMatch(p->p.root() instanceof HeapRoot.Allocation),"splice fresh result");
        require(summary.writes().stream().anyMatch(p->p.root() instanceof HeapRoot.Binding&&p.steps().contains(new PathStep.Field(binding(source,"n")))),"popped shallow element remains borrowed");
        var dynamic=check("function f(first: () => void, flag: boolean): void { let fn = (): void => {}; if (flag) { fn = first; } fn(); }");
        require(EffectAnalysis.summarize(dynamic,Set.of(binding(dynamic,"f"))).get(binding(dynamic,"f")).unknowns().stream().anyMatch(u->u.kind()==UnknownKind.UNRESOLVED_CALL),"mixed resolved/unresolved target remains unknown");
        var keys=check("function f(value: Record<string, unknown>): string[] { let keys = Object.keys(value); delete value[keys[0]]; return keys; }");
        var keyEffects=EffectAnalysis.summarize(keys,Set.of(binding(keys,"f"))).get(binding(keys,"f"));
        require(!keyEffects.reads().isEmpty()&&!keyEffects.writes().isEmpty(),"Record reflection and deletion effects");
        var json=check("function f(text: string): unknown { return JSON.parse(text); }");
        require(EffectAnalysis.summarize(json,Set.of(binding(json,"f"))).get(binding(json,"f")).unknowns().isEmpty(),"decoded recursive interior remains fresh");
    }
    private static void uninitializedEffects(){
        for(String body:List.of(
            "let held: number[]; held = state.ns; held[0] = 9;",
            "let held: number[]; held = state.ns; for (let i = 0; i < 1; i++) held[0] = 9;",
            "let held: number[]; if (flag) { held = state.ns; } else { held = []; } held[0] = 9;")){
            var s=check("class State { ns: number[]; } function f(state: State, flag: boolean): void {"+body+"}");
            var summary=EffectAnalysis.summarize(s,Set.of(binding(s,"f"))).get(binding(s,"f"));
            require(summary.unknowns().isEmpty(),summary.unknowns());
            var field=new AccessPath(new HeapRoot.Binding(binding(s,"state")),List.of(new PathStep.Field(binding(s,"ns"))));
            var element=new AccessPath(field.root(),List.of(new PathStep.Field(binding(s,"ns")),new PathStep.Element()));
            require(summary.writes().contains(element),"assignment after absent initializer retains borrowed write: "+summary);
            require(summary.aliases().stream().anyMatch(a->a.slot().equals(new AccessPath(new HeapRoot.Binding(binding(s,"held")),List.of()))&&a.targets().contains(field)),"assigned alias targets state field");
        }
        var fresh=check("function f(): number { let held: number[]; held = []; held.push(9); return held[0]; }");
        var summary=EffectAnalysis.summarize(fresh,Set.of(binding(fresh,"f"))).get(binding(fresh,"f"));
        require(summary.unknowns().isEmpty(),summary.unknowns());
        require(summary.writes().stream().noneMatch(p->p.root() instanceof HeapRoot.Binding&&!p.steps().isEmpty()),"fresh assignment does not invent borrowed writes");
        var invalid=SourceAnalysis.check(Map.of("main.deal","function f(): number { let held: number; return held; }"),NONE);
        require(!invalid.diagnostics().isEmpty(),"unassigned read rejected by checker");
        require(EffectAnalysis.summarize(invalid,Set.of(binding(invalid,"f"))).get(binding(invalid,"f")).unknowns().stream().anyMatch(u->u.kind()==UnknownKind.UNRESOLVED_TYPE),"invalid unassigned read grants no safety proof");
    }
    private static void parenthesizedPrinter(){
        for(String expression:List.of("(flag ? state : state).ns", "((flag ? state : state)).ns", "( /* 😀 */ flag ? state : state /* end */ ).ns", "(rows)[0].ns", "(get)().ns", "(flag ? 1 : 2) + (3 * 4)", "-(flag ? 1 : 2)", "((state.ns))++", "(flag ? state : state)?.ns")){
            String result=expression.contains("?.")?"number | undefined":"number";
            String text="class State { ns: number; } function f(flag: boolean, state: State, rows: State[], get: () => State): "+result+" { return "+expression+"; }";
            var s=check(text);
            var f=(FunctionDeclaration)s.node(s.binding(binding(s,"f")).declaration());
            var value=((ReturnStatement)f.body().statements().getFirst()).expr().orElseThrow();
            NodeRef<ExpressionNode> ref=(NodeRef<ExpressionNode>)(NodeRef<?>)s.nodes().keySet().stream().filter(n->s.node(n)==value).findFirst().orElseThrow();
            var printed=SourcePrinter.print(s,ref,new PrintContext(Map.of(binding(s,"ns"),"qualified_ns"),Map.of()));
            require(printed.source().equals(expression.replace(".ns",".qualified_ns")),"complete expression envelope: "+printed.source());
            require(printed.origins().stream().allMatch(o->o.input().isPresent()),"authored expression token origins");
            var donor=check("class State { qualified_ns: number; } function f(flag: boolean, state: State, rows: State[], get: () => State): "+result+" { return "+printed.source()+"; }");
            require(donor.diagnostics().isEmpty(),"printed expression checks independently");
            var renamed=SourceTransform.apply(s,List.of(new SourceEdit.Rename(binding(s,"ns"),"qualified_ns")));accepted(renamed);
            require(renamed.snapshot().modules().get("main.deal").source().contains("return "+printed.source()+";"),"rename preserves grouping");
        }
    }
    private static void printerCorpus() throws Exception {
        int count=0;
        try(var paths=java.nio.file.Files.walk(java.nio.file.Path.of("test/conformance"))){
            for(var path:paths.filter(p->p.toString().endsWith(".deal")).sorted().toList()){
                var lex=new deal.lexer.Lexer(java.nio.file.Files.readString(path),path.toString()).tokenize();
                var parsed=new deal.parser.Parser(lex.tokens(),path.toString()).parse();
                if(!lex.diagnostics().isEmpty()||!parsed.diagnostics().isEmpty())continue;
                String text=SourcePrinter.print(parsed.program()).source();
                var emitted=new deal.lexer.Lexer(text,path.toString()).tokenize();
                var reparsed=new deal.parser.Parser(emitted.tokens(),path.toString()).parse();
                require(emitted.diagnostics().isEmpty()&&reparsed.diagnostics().isEmpty(),path+": "+reparsed.diagnostics());
                count++;
            }
        }
        // Five supplied-module fixtures were removed; three ordinary fixtures were added.
        require(count>=1461,"printer corpus unexpectedly reduced: "+count);
        // Recovery is a semantic contract, not one tautological non-null assertion
        // per indexed node in every standalone (often missing-import) corpus file.
        for(String text:List.of(
            "function broken(value:): number { return ; }",
            "function broken(): number { return missing; }",
            "import * as absent from \"./absent\"; function broken(): void {}",
            "class Box { value: Missing; }",
            "function broken(): void { let pending: number; pending; }")) {
            var snapshot=SourceAnalysis.check(Map.of("recovery.deal",text),NONE);
            require(!snapshot.diagnostics().isEmpty(),"invalid source must retain diagnostics: "+text);
            require(snapshot.references().stream().allMatch(r->snapshot.nodes().containsKey(r.occurrence())
                &&r.target().map(b->snapshot.nodes().containsKey(snapshot.binding(b).declaration())).orElse(true)),
                "recovery references and binding declarations belong to returned snapshot");
        }
    }
    private static void runtime() throws Exception {
        String text="class State { ns: number[]; } export function main(): void { let state: State = { ns: [1, 2] }; let own = state.ns.slice(); let alias = own; alias.push(3); let fs: ((x: number) => number)[] = [(x: number): number => x + 1]; console.log(`${state.ns.length}:${own.length}:${fs[0](2)}`); }";
        var original=check(text);
        var changed=SourceTransform.apply(original,List.of(new SourceEdit.Rename(binding(original,"ns"),"f_part_ns")));accepted(changed);
        String loops="export function main(): void { let i = 9; let fs: (() => number)[] = []; for (let i = 0; i < 3; i++) { fs.push((): number => i); } console.log(`${i}:${fs[0]()}:${fs[1]()}:${fs[2]()}`); }";
        var originalLoops=check(loops);
        var loopBindings=originalLoops.references().stream().filter(r->r.kind()==ReferenceKind.DECLARATION&&originalLoops.node(r.occurrence()) instanceof VariableDeclaration v&&v.name().equals("i")).map(r->r.target().orElseThrow()).toList();
        var renamedLoop=SourceTransform.apply(originalLoops,List.of(new SourceEdit.Rename(loopBindings.get(1),"iteration")));accepted(renamedLoop);
        var printedLoop=check(SourcePrinter.print(renamedLoop.snapshot().modules().get("main.deal").ast()).source());
        String grouped="class State { ns: number; } function left(): State { console.log(\"left\"); return {ns: 7}; } function right(): State { console.log(\"right\"); return {ns: 11}; } function pick(flag: boolean): number { return (flag ? left() : right()).ns; } export function main(): void { console.log(String(pick(true))); console.log(String(pick(false))); }";
        var groupedSource=check(grouped);
        var pick=(FunctionDeclaration)groupedSource.node(groupedSource.binding(binding(groupedSource,"pick")).declaration());
        var value=((ReturnStatement)pick.body().statements().getFirst()).expr().orElseThrow();
        var valueRef=groupedSource.nodes().keySet().stream().filter(n->groupedSource.node(n)==value).findFirst().orElseThrow();
        var printedValue=SourcePrinter.print(groupedSource,valueRef,new PrintContext(Map.of(binding(groupedSource,"ns"),"qualified_ns"),Map.of()));
        var renamedGroup=SourceTransform.apply(groupedSource,List.of(new SourceEdit.Rename(binding(groupedSource,"ns"),"qualified_ns")));accepted(renamedGroup);
        String groupedCandidate=renamedGroup.snapshot().modules().get("main.deal").source().replace("(flag ? left() : right()).qualified_ns",printedValue.source());
        check(groupedCandidate);
        var closure=check(Map.of("shape.deal","export class Shape { x: number; }",
            "bridge.deal","import * as graphics from \"./shape\"; export function probe(): graphics.Shape[] { return [{ x: 7 }, { x: 11 }]; }",
            "main.deal","import * as graphics from \"./shape\"; import * as bridge from \"./bridge\"; "
                +"function evaluate(rows: graphics.Shape[], callback: (shape: graphics.Shape) => number): number { return callback(rows[0]); } "
                +"export function main(): void { let rows: graphics.Shape[]; rows = bridge.probe(); "
                +"let own = rows.slice(); own[0].x += 2; let result = evaluate(rows, (shape: graphics.Shape): number => ((shape.x))); "
                +"console.log(`${result}:${rows[1].x}`); }"));
        var closureEffects=EffectAnalysis.summarize(closure,Set.of(binding(closure,"main"))).get(binding(closure,"main"));
        require(closureEffects.writes().stream().anyMatch(path->path.steps().contains(new PathStep.Field(binding(closure,"x")))),"imported shallow alias write inspected before edit");
        var editedClosure=SourceTransform.apply(closure,List.of(new SourceEdit.Rename(binding(closure,"x"),"coordinate")));accepted(editedClosure);
        var printedClosure=new TreeMap<String,String>();
        editedClosure.snapshot().modules().forEach((path,module)->printedClosure.put(path,SourcePrinter.print(module.ast()).source()));
        var recheckedClosure=check(printedClosure);
        var returned=((Type.Array)((Type.Func)recheckedClosure.binding(binding(recheckedClosure,"probe")).type()).returnType()).element();
        require(returned.equals(recheckedClosure.binding(binding(recheckedClosure,"Shape")).type()),"whole operation chain retains imported nominal result");
        var root=java.nio.file.Files.createTempDirectory("deal-source-api-");
        try {
            var dependencies=new TreeMap<>(printedClosure);dependencies.remove("main.deal");
            CompositionProductionTest.execute(printedClosure.get("main.deal"),"9:11\n","",root.resolve("checked-closure"),null,
                List.of(deal.codegen.Backend.JS,deal.codegen.Backend.LUAJIT,deal.codegen.Backend.JVM,deal.codegen.Backend.LLVM),dependencies);
            checks++;
            CompositionProductionTest.execute(groupedCandidate,"left\n7\nright\n11\n",root.resolve("parentheses"),null,
                List.of(deal.codegen.Backend.JS,deal.codegen.Backend.LUAJIT,deal.codegen.Backend.JVM,deal.codegen.Backend.LLVM));
            checks++;
            CompositionProductionTest.execute(printedLoop.modules().get("main.deal").source(),"9:0:1:2\n",root.resolve("loops"),null,
                List.of(deal.codegen.Backend.JS,deal.codegen.Backend.LUAJIT,deal.codegen.Backend.JVM,deal.codegen.Backend.LLVM));
            checks++;
            CompositionProductionTest.execute(changed.snapshot().modules().get("main.deal").source(),"2:3:3\n",root.resolve("copies"),null,
                List.of(deal.codegen.Backend.JS,deal.codegen.Backend.LUAJIT,deal.codegen.Backend.JVM,deal.codegen.Backend.LLVM));
            checks++;
            String heap="class Box { notes: string; } class Pair { left: Box; right: Box; } "
                +"export function main(): void { let borrowed: Box = {notes: \"original\"}; let own: Box = {notes: \"\"}; own.notes = \"fresh\"; "
                +"let item: Box = {notes: \"before\"}; let pair: Pair = {left: item, right: item}; pair.left = borrowed; pair.right.notes = \"after\"; "
                +"console.log(`${borrowed.notes}:${own.notes}:${pair.left.notes}:${pair.right.notes}`); }";
            CompositionProductionTest.execute(heap,"original:fresh:original:after\n",root.resolve("heap-ownership"),null,
                List.of(deal.codegen.Backend.JS,deal.codegen.Backend.LUAJIT,deal.codegen.Backend.JVM,deal.codegen.Backend.LLVM));
            checks++;
            String decoded="function equal(a: unknown,b: unknown): boolean { if(Array.isArray(a) && Array.isArray(b)) { let left = a as readonly unknown[]; let right = b as readonly unknown[]; if(left.length !== right.length) { return false; } let i = 0; while(i < left.length) { if(!equal(left[i],right[i])) { return false; } i = i+1; } return true; } return a === b; } "
                +"export function main(): void { let a: unknown = JSON.parse(\"[[[7]],8]\"); let b: unknown = JSON.parse(\"[[[7]],8]\"); let c: unknown = JSON.parse(\"[[[9]],8]\"); if(equal(a,b) && !equal(a,c)) { console.log(\"equal:unequal\"); } }";
            var decodedSource=check(decoded);
            require(EffectAnalysis.summarize(decodedSource,Set.of(binding(decodedSource,"equal"))).get(binding(decodedSource,"equal")).unknowns().isEmpty(),"executed recursive equality has complete memory summary");
            CompositionProductionTest.execute(decoded,"equal:unequal\n",root.resolve("decoded-equality"),null,
                List.of(deal.codegen.Backend.JS,deal.codegen.Backend.LUAJIT,deal.codegen.Backend.JVM,deal.codegen.Backend.LLVM));
            checks++;
        } finally { CompositionProductionTest.remove(root); }
    }
    private static void dependencySnapshots(){
        var state=new java.util.concurrent.atomic.AtomicReference<Type>(Type.Number.INSTANCE);
        ModuleResolver provider=new ModuleResolver(){
            public Map<String,Type> resolveModule(String p,String f,Set<String> progress){return Map.of("value",new Type.Func(List.of(),state.get()));}
            public Symbol.ClassSymbol resolveClassSymbol(String n,String p,String f){return null;}
        };
        Map<String,String> input=Map.of("main.deal","import * as Host from \"host\"; function f(): number { return Host.value(); }");
        var first=SourceAnalysis.check(input,provider);require(first.diagnostics().isEmpty(),first.diagnostics());
        state.set(Type.String.INSTANCE);
        var second=SourceAnalysis.check(input,provider);require(!first.revision().equals(second.revision()),"provider interface included in digest");
        var changed=SourceTransform.apply(first,List.of(new SourceEdit.Rename(binding(first,"f"),"renamed")));accepted(changed);
        require(changed.snapshot().diagnostics().isEmpty(),"transform uses frozen dependency, not live provider");
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        ModuleResolver noLive=new ModuleResolver(){
            public Map<String,Type> resolveModule(String p,String f,Set<String> progress) throws ModuleNotFoundException {
                calls.incrementAndGet();throw new ModuleNotFoundException(p);
            }
            public Symbol.ClassSymbol resolveClassSymbol(String n,String p,String f){throw new AssertionError("unexpected live resolution");}
        };
        var incomplete=SourceAnalysis.check(Map.of("main.deal","import * as Host from \"./host\"; function f(): number { return Host.value(); }"),noLive);
        require(!incomplete.diagnostics().isEmpty()&&calls.get()==1,"initial provider reported missing dependency");
        var extended=SourceAnalysis.extend(incomplete,Map.of("host.deal","export function value(): number { return 7; }"));
        require(extended.diagnostics().isEmpty()&&calls.get()==1,extended.diagnostics());
        require(!extended.revision().equals(incomplete.revision())&&!incomplete.modules().containsKey("host.deal"),"extension leaves base untouched");
        require(SourceAnalysis.extend(incomplete,Map.of("host.deal","export function value(): number { return 7; }")).revision().equals(extended.revision()),"equal extensions have equal revisions");
        try {
            SourceAnalysis.extend(first,Map.of("host.deal","export function value(): number { return 7; }"));
            throw new AssertionError("extension redirected a frozen external import");
        } catch(IllegalArgumentException expected) { require(expected.getMessage().contains("redirect"),expected); }
        var closure=check(Map.of("a.deal","export class State { n: number; }","main.deal","function f(): void {}"));
        Type type=closure.binding(binding(closure,"State")).type();
        var fragment=SourceAnalysis.checkFragment(new FragmentInput("literal.deal","{ n: 4 }",FragmentKind.EXPRESSION,Optional.of(type)),
            new FragmentContext(closure,"main.deal",Map.of(),Map.of("A","./a")));
        require(fragment.snapshot().diagnostics().isEmpty(),fragment.snapshot().diagnostics());
        var declarationContext=check(Map.of("a.deal","export class State { n: number; }",
            "b.deal","export function value(): number { return 1; }",
            "main.deal","import * as A from \"./a\"; function f(state: A.State): number { return state.n; }"));
        String helpers="import * as B from \"./b\"; function helper(): number { return f({n: B.value()}); }";
        var declarations=SourceAnalysis.checkFragment(new FragmentInput("helpers.deal",helpers,FragmentKind.DECLARATIONS,Optional.empty()),
            new FragmentContext(declarationContext,"main.deal",Map.of(),Map.of()));
        require(declarations.snapshot().diagnostics().isEmpty(),declarations.snapshot().diagnostics());
        var payload=(ProgramNode)declarations.snapshot().node(declarations.root().orElseThrow());
        require(payload.statements().size()==2&&payload.statements().getFirst() instanceof ImportDeclaration i&&i.alias().equals("B")
            &&payload.statements().getLast() instanceof FunctionDeclaration f&&f.name().equals("helper"),"root contains only payload declarations");
        require(SourcePrinter.print(declarations.snapshot(),declarations.root().orElseThrow(),new PrintContext(Map.of(),Map.of())).source().equals(helpers),
            "declaration root prints without context");
        var unclosed=SourceAnalysis.checkFragment(new FragmentInput("helpers.deal","/*",FragmentKind.DECLARATIONS,Optional.empty()),
            new FragmentContext(declarationContext,"main.deal",Map.of(),Map.of()));
        require(unclosed.root().isEmpty()&&!unclosed.snapshot().diagnostics().isEmpty(),"declarations may not consume context");
        fragmentExtension();
        fragmentTransforms();
    }
    private static void fragmentExtension(){
        var context=new FragmentContext(check(""),"main.deal",Map.of(),Map.of());
        var escaped=SourceAnalysis.checkFragment(new FragmentInput("hole.deal",
            "1; } function injected(): number { return 2",FragmentKind.EXPRESSION,Optional.empty()),context);
        require(escaped.root().isEmpty(),"escaped wrapper has no root");
        var extended=SourceAnalysis.extend(escaped.snapshot(),Map.of("unrelated.deal","function clean(): void {}"));
        for(var snapshot:List.of(escaped.snapshot(),extended)) {
            var diagnostic=snapshot.diagnostics().stream().filter(d->d.code().toString().equals("E6005")).findFirst().orElseThrow();
            require(diagnostic.file().equals("hole.deal")&&diagnostic.range().authoredRevision()!=null,"boundary error retains authored coordinates");
            require(!snapshot.valid(snapshot.binding(binding(snapshot,"injected")).declaration()),"escaped wrapper cannot supply valid declarations");
        }
        require(extended.valid(extended.binding(binding(extended,"clean")).declaration()),"independent module remains valid");
        var inferred=SourceAnalysis.checkFragment(new FragmentInput("hole.deal","[1]",FragmentKind.EXPRESSION,Optional.empty()),context);
        var inferredExtended=SourceAnalysis.extend(inferred.snapshot(),Map.of("unrelated.deal",""));
        require(inferredExtended.diagnostics().isEmpty()&&inferredExtended.valid(node(inferredExtended,ArrayLiteralExpr.class))
            &&inferredExtended.modules().get("main.deal").checks().symbolTable().resolve("fragment")==null,
            "extension retains fragment checking mode and hidden wrapper");
    }
    @SuppressWarnings("unchecked")
    private static void fragmentTransforms(){
        var base=check("class X {} function context(): X { return {}; }");
        var ctx=new FragmentContext(base,"main.deal",Map.of("value",Type.Number.INSTANCE),Map.of());
        for(String text:List.of("{a:1}","[]","1; } function injected(): number { return 2")) {
            var bad=SourceAnalysis.checkFragment(new FragmentInput("hole.deal",text,FragmentKind.EXPRESSION,Optional.empty()),ctx);
            require(!bad.snapshot().diagnostics().isEmpty(),"invalid original fragment");
            var result=SourceTransform.apply(bad.snapshot(),List.of());
            require(!result.accepted()&&result.snapshot()==bad.snapshot()&&result.diagnostics().stream().anyMatch(d->d.range().authoredRevision()!=null),"no-op preserves fragment rejection and provenance");
        }
        var voidInput=SourceAnalysis.checkFragment(new FragmentInput("void.deal","console.log(\"ok\")",FragmentKind.EXPRESSION,Optional.of(Type.Void.INSTANCE)),ctx);
        accepted(SourceTransform.apply(voidInput.snapshot(),List.of()));
        var typeInput=SourceAnalysis.checkFragment(new FragmentInput("type.deal","X[]",FragmentKind.TYPE,Optional.empty()),ctx);
        accepted(SourceTransform.apply(typeInput.snapshot(),List.of()));
        var asyncContext=new FragmentContext(check("async function load(): Promise<number> { return 1; }"),"main.deal",Map.of(),Map.of(),true);
        var asyncInput=SourceAnalysis.checkFragment(new FragmentInput("async.deal","await load()",FragmentKind.EXPRESSION,Optional.empty()),asyncContext);
        accepted(SourceTransform.apply(asyncInput.snapshot(),List.of(new SourceEdit.Rename(binding(asyncInput.snapshot(),"load"),"fetchValue"))));
        var escaped=SourceAnalysis.checkFragment(new FragmentInput("hole.deal","1; } function injected(): number { return 2",FragmentKind.EXPRESSION,Optional.empty()),ctx);
        var injected=(NodeRef<StatementNode>)(NodeRef<?>)escaped.snapshot().binding(binding(escaped.snapshot(),"injected")).declaration();
        var clone=SourceTransform.apply(base,List.of(new SourceEdit.InsertStatements(node(base,ProgramNode.class),2,List.of(new Replacement<>(escaped.snapshot(),injected,Map.of())))));
        require(!clone.accepted()&&clone.snapshot()==base,"invalid escaped declaration cannot be cloned");
        for(String sourceId:List.of("hole.deal","main.deal")) {
            var input=SourceAnalysis.checkFragment(new FragmentInput(sourceId,"[value]",FragmentKind.EXPRESSION,Optional.empty()),ctx);
            var s=input.snapshot();
            var noop=SourceTransform.apply(s,List.of());accepted(noop);
            require(noop.bindings().keySet().containsAll(List.of(binding(s,"value"),binding(s,"X"))),"no-op maps fragment and context bindings");
            var renamed=SourceTransform.apply(s,List.of(new SourceEdit.Rename(binding(s,"value"),"longerValue"),new SourceEdit.Rename(binding(s,"X"),"LongerX")));accepted(renamed);
            var n=renamed.snapshot();
            require(n.modules().get("main.deal").checks().symbolTable().resolve("fragment")==null,"wrapper remains hidden");
            var authored=new FragmentResult(n,Optional.of(node(n,ArrayLiteralExpr.class))).authoredRange(n.nodes().get(node(n,ArrayLiteralExpr.class))).orElseThrow();
            require(authored.startScalarOffset()==0&&authored.endScalarOffset()=="[longerValue]".length(),"rebased authored coordinates");
            require(SourceAnalysis.extend(n,Map.of("other.deal","")).diagnostics().isEmpty(),"extension retains transformed context");
        }
        // Appending into the synthetic statement block must remain before its authored EOF.
        var statementInput=SourceAnalysis.checkFragment(new FragmentInput("body.deal","let local = value; // tail",FragmentKind.STATEMENTS,Optional.empty()),ctx);
        var statementDonor=check("function f(): void { let added = 1; }");
        var statement=(NodeRef<StatementNode>)(NodeRef<?>)node(statementDonor,VariableDeclaration.class);
        var appended=SourceTransform.apply(statementInput.snapshot(),List.of(new SourceEdit.InsertStatements(statementInput.root().orElseThrow(),1,List.of(new Replacement<>(statementDonor,statement,Map.of())))));accepted(appended);
        var added=appended.snapshot().binding(binding(appended.snapshot(),"added")).declaration();
        require(new FragmentResult(appended.snapshot(),Optional.of(added)).authoredRange(appended.snapshot().nodes().get(added)).isPresent(),"appended statement retains authored ownership");
        var donor=check("function helper(): void {}");
        var helper=(NodeRef<StatementNode>)(NodeRef<?>)node(donor,FunctionDeclaration.class);
        for(String text:List.of("", "function f(): X { return {}; } // tail")) {
            var input=SourceAnalysis.checkFragment(new FragmentInput("decl.deal",text,FragmentKind.DECLARATIONS,Optional.empty()),new FragmentContext(base,"main.deal",Map.of(),Map.of()));
            var root=input.root().orElseThrow();
            accepted(SourceTransform.apply(input.snapshot(),List.of()));
            int size=((ProgramNode)input.snapshot().node(root)).statements().size();
            var result=SourceTransform.apply(input.snapshot(),List.of(new SourceEdit.InsertStatements(root,size,List.of(new Replacement<>(donor,helper,Map.of())))));accepted(result);
            require(result.snapshot().nodes().keySet().stream().filter(r->result.snapshot().node(r) instanceof ProgramNode p&&p.statements().size()==size+1).anyMatch(r->new FragmentResult(result.snapshot(),Optional.of(r)).authoredRange(result.snapshot().nodes().get(r)).isPresent()),"append belongs to payload, not context");
        }
    }
    private static void unicodeOrigins(){
        var s=check("// 😀\\r\\nfunction f(value: number): string { let text: string = \"😀\"; return `${text}:${value}`; }".replace("\\r\\n","\r\n"));
        var changed=SourceTransform.apply(s,List.of(new SourceEdit.Rename(binding(s,"value"),"renamed")));accepted(changed);
        require(changed.snapshot().modules().get("main.deal").source().contains("${renamed}"),"template rename after supplementary source");
        String output=changed.snapshot().modules().get("main.deal").source();
        require(changed.origins().stream().anyMatch(o->o.output().startScalarOffset()>=0&&output.substring(o.output().startScalarOffset(),o.output().endScalarOffset()).equals("renamed")&&o.input().isPresent()),"template token origin");
        require(changed.origins().stream().allMatch(o->o.output().endScalarOffset()<=output.length()),"UTF-16 offsets in source bounds");
        var fragment=SourceAnalysis.checkFragment(new FragmentInput("unicode-hole.deal","\"😀\" + missing",FragmentKind.EXPRESSION,Optional.of(Type.String.INSTANCE)),new FragmentContext(check("function f(): void {}"),"main.deal",Map.of(),Map.of()));
        var missing=fragment.snapshot().diagnostics().stream().filter(d->d.file().equals("unicode-hole.deal")&&d.range().startScalarOffset()==7).findFirst().orElseThrow();
        var identifier=node(fragment.snapshot(),IdentifierExpr.class);
        require(fragment.authoredRange(fragment.snapshot().nodes().get(identifier)).orElseThrow().equals(missing.range()),
            "node and diagnostic agree in authored UTF-16 coordinates");
        require(fragment.authoredRange(fragment.snapshot().nodes().get(node(fragment.snapshot(),ProgramNode.class))).isEmpty(),
            "context module has no authored fragment projection");
        var withReference=SourceAnalysis.checkFragment(new FragmentInput("ref-hole.deal","\"😀\" + value",FragmentKind.EXPRESSION,Optional.of(Type.String.INSTANCE)),
            new FragmentContext(check(""),"main.deal",Map.of("value",Type.String.INSTANCE),Map.of()));
        var read=withReference.snapshot().references().stream().filter(r->r.kind()==ReferenceKind.READ).findFirst().orElseThrow();
        require(withReference.authoredRange(read.range()).orElseThrow().startScalarOffset()==7,"reference range projects after supplementary text");
        String payload="missing()";
        var collision=SourceAnalysis.checkFragment(new FragmentInput("main.deal",payload,FragmentKind.EXPRESSION,Optional.of(Type.Number.INSTANCE)),
            new FragmentContext(check("function f(): void {}"),"main.deal",Map.of(),Map.of()));
        var error=collision.snapshot().diagnostics().stream().filter(d->d.code().equals("E2001")).findFirst().orElseThrow();
        require(error.range().authoredRevision()!=null&&error.excerpt().sourceLength()==payload.length(),"colliding file retains payload evidence");
        require(error.occurrence().sourceRevision().equals(error.range().authoredRevision()),"authored revision retained");
        require(!error.occurrence().sourceRevisions().get("main.deal").equals(error.range().authoredRevision()),"combined module revision independently retained");
        require(collision.authoredRange(error.range()).isEmpty(),"authored ranges cannot be projected twice");
        var sameFile=SourceAnalysis.checkFragment(new FragmentInput("main.deal","1 + 2",FragmentKind.EXPRESSION,Optional.empty()),
            new FragmentContext(check(""),"main.deal",Map.of(),Map.of()));
        var printed=SourcePrinter.print(sameFile.snapshot(),sameFile.root().orElseThrow(),new PrintContext(Map.of(),Map.of()));
        require(printed.origins().stream().allMatch(o->o.output().authoredRevision()==null&&o.input().orElseThrow().authoredRevision()!=null),"printer separates same-file domains");
    }
    private static void qualifiersAndEffects(){
        var base=check("class S {} function f(): void {}");
        var donor=check("class T { readonly items: readonly number[]; }");
        var inserted=SourceTransform.apply(base,List.of(new SourceEdit.InsertFields(node(base,ClassDeclaration.class),0,
            List.of(new Replacement<>(donor,node(donor,ClassField.class),Map.of())))));accepted(inserted);
        require(inserted.snapshot().modules().get("main.deal").source().contains("readonly items: readonly number[]"),"field and storage readonly preserved");
        require(((ClassField)inserted.snapshot().node(inserted.snapshot().binding(inserted.bindings().get(binding(donor,"items"))).declaration())).readonly(),"inserted readonly field");
        var removed=SourceTransform.apply(inserted.snapshot(),List.of(new SourceEdit.Remove(node(inserted.snapshot(),ClassField.class))));accepted(removed);
        require(!removed.snapshot().modules().get("main.deal").source().contains("readonly"),"remove includes field qualifier");
        var invalid=SourceAnalysis.checkFragment(new FragmentInput("bad-body.deal","let x: number = missing; return x;",FragmentKind.STATEMENTS,Optional.of(Type.Number.INSTANCE)),new FragmentContext(base,"main.deal",Map.of(),Map.of()));
        require(invalid.snapshot().diagnostics().stream().allMatch(d->d.excerpt()!=null&&d.occurrence()!=null),"fragment retains diagnostic snapshot evidence");
        require(invalid.snapshot().diagnostics().stream().filter(d->d.file().equals("bad-body.deal")).allMatch(d->d.excerpt().sourceLength()=="let x: number = missing; return x;".length()),"authored excerpt geometry");
        var captured=check("class Row { n: number; } function f(row: Row): () => number { let read = (): number => row.n; return read; }");
        var capture=EffectAnalysis.summarize(captured,Set.of(binding(captured,"f"))).get(binding(captured,"f"));
        require(capture.escapes().stream().anyMatch(p->p.root() instanceof HeapRoot.Binding b&&b.binding().equals(binding(captured,"row"))),"returned closure escapes captured receiver");
        var exceptional=check("class Row { n: number; } function f(first: Row, middle: Row, last: Row, mayThrow: () => void): void { let current = first; try { current = middle; mayThrow(); current = last; } catch (error) { current.n = 1; } }");
        var caught=EffectAnalysis.summarize(exceptional,Set.of(binding(exceptional,"f"))).get(binding(exceptional,"f"));
        require(caught.writes().stream().anyMatch(p->p.root() instanceof HeapRoot.Binding b&&b.binding().equals(binding(exceptional,"middle"))&&p.steps().contains(new PathStep.Field(binding(exceptional,"n")))),"catch retains intermediate overwritten alias");
        var thrown=check("function f(error: Error): void { try { throw error; } catch (caught) { let same = caught as Error; same.message = \"changed\"; } }");
        var thrownEffects=EffectAnalysis.summarize(thrown,Set.of(binding(thrown,"f"))).get(binding(thrown,"f"));
        require(thrownEffects.writes().stream().anyMatch(p->p.root() instanceof HeapRoot.Binding b&&b.binding().equals(binding(thrown,"error"))&&!p.steps().isEmpty()),"catch aliases thrown Error identity");
        var update=check("function f(x: number): number { x += 2; return x++; }");
        var renamed=SourceTransform.apply(update,List.of(new SourceEdit.Rename(binding(update,"x"),"value")));accepted(renamed);
        require(renamed.snapshot().modules().get("main.deal").source().contains("value += 2; return value++"),"compound/update spelling retained");
        var callback=check("class Row { n: number; } function f(rows: Row[]): void { let current: Row = { n: 0 }; rows.map((row: Row): number => { current.n = 1; current = row; return row.n; }); }");
        var summary=EffectAnalysis.summarize(callback,Set.of(binding(callback,"f"))).get(binding(callback,"f"));
        require(summary.writes().stream().anyMatch(p->p.root() instanceof HeapRoot.Binding b&&b.binding().equals(binding(callback,"rows"))&&p.steps().contains(new PathStep.Field(binding(callback,"n")))),"callback repeated invocation propagates previous element alias");
        var receiver=check("class Row { n: number; } function f(rows: Row[], alternate: Row[]): Row[] { return rows.concat(rows = alternate); }");
        var effects=EffectAnalysis.summarize(receiver,Set.of(binding(receiver,"f"))).get(binding(receiver,"f"));
        require(effects.reads().stream().anyMatch(p->p.root() instanceof HeapRoot.Binding b&&b.binding().equals(binding(receiver,"rows"))&&p.steps().contains(new PathStep.Element())),"method receiver captured before argument assignment");
    }
    private static void heapLifecycles(){
        EffectHeapLifecycleTest.run();
        EffectHeapLifecycleTest.analysisLimits();
    }
    private static void effects(){
        var s=check("class State { ns: number[]; } function read(state: State): number { let own = state; return own.ns.slice().length; } "
            +"function mutate(state: State): number { let own = state.ns.slice(); let other = own; other.push(3); return other.length; } "
            +"function concat(state: State): number { let own = state.ns.concat([3]); own.push(4); return own.length; }");
        var facts=EffectAnalysis.summarize(s,Set.of(binding(s,"read"),binding(s,"mutate"),binding(s,"concat")));
        var read=facts.get(binding(s,"read"));
        require(read.reads().stream().anyMatch(p->p.steps().contains(new PathStep.Field(binding(s,"ns")))),"method receiver read recorded");
        for(String name:List.of("mutate","concat")) {
            var effect=facts.get(binding(s,name));
            require(effect.writes().stream().anyMatch(p->p.root() instanceof HeapRoot.Allocation),"fresh alias mutation: "+effect);
            require(effect.writes().stream().noneMatch(p->p.root() instanceof HeapRoot.Binding b&&b.binding().equals(binding(s,"state"))&&!p.steps().isEmpty()),"no borrowed write: "+effect);
            require(effect.unknowns().isEmpty(),"known fresh operations: "+effect.unknowns());
        }
        var borrowed=check("class Row { n: number; } class State { rows: Row[]; } function helper(row: Row): void { row.n = 9; } function f(state: State): void { let own = state.rows.slice(); helper(own[0]); }");
        var effect=EffectAnalysis.summarize(borrowed,Set.of(binding(borrowed,"f"))).get(binding(borrowed,"f"));
        require(effect.writes().stream().anyMatch(p->p.root() instanceof HeapRoot.Binding&&p.steps().contains(new PathStep.Field(binding(borrowed,"n")))),"shallow copy retains borrowed element writes: "+effect);
        var unknown=check("function f(callback: () => void): void { callback(); }");
        require(!EffectAnalysis.summarize(unknown,Set.of(binding(unknown,"f"))).get(binding(unknown,"f")).unknowns().isEmpty(),"dynamic callback not proof of safety");
    }
    private static void modules(){
        var sources=Map.of("a.deal","export class State { n: number; } export function inc(s: State): number { return s.n + 1; }",
            "b.deal","import * as A from \"./a\"; function f(s: A.State): number { return A.inc(s); }");
        var s=check(sources);
        require(s.references().stream().anyMatch(r->r.kind()==ReferenceKind.CALL&&r.target().filter(binding(s,"inc")::equals).isPresent()),"imported function identity");
        var r=SourceTransform.apply(s,List.of(new SourceEdit.Rename(binding(s,"inc"),"increment")));accepted(r);
        require(r.snapshot().modules().get("b.deal").source().contains("A.increment(s)"),"imported callee renamed");
    }
}
