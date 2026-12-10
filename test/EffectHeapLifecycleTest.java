package deal.test;

import deal.amend.*;
import deal.codegen.Backend;
import java.nio.file.*;
import java.util.*;

/** Heap-slot ownership and observable alias effects, through public source APIs only. */
public final class EffectHeapLifecycleTest {
    private record Case(String name,String body,Set<String> borrowedWrites) {}
    private static final List<Case> CASES=List.of(
        new Case("scalar-initializer", "let own: Box = {notes: \"\"}; own.notes = \"x\"; return own;",Set.of()),
        new Case("rebound-parameter", "borrowed = {notes: \"\"}; borrowed.notes = \"x\"; return borrowed;",Set.of()),
        new Case("asserted-initializer", "let own: Box = {notes: ((null as unknown) as string)}; own.notes = \"x\"; return own;",Set.of()),
        new Case("nested-initializer", "let own: Pair = {left: {notes: \"\"}, right: {notes: \"\"}}; own.left.notes = \"x\"; return own.left;",Set.of()),
        new Case("borrowed-injection", "let own: Pair = {left: {notes: \"\"}, right: {notes: \"\"}}; own.left = borrowed; own.left.notes = \"x\"; return own.left;",Set.of("borrowed")),
        new Case("field-independence", "let item: Box = {notes: \"\"}; let own: Pair = {left: item, right: item}; own.left = borrowed; own.right.notes = \"x\"; return own.right;",Set.of()),
        new Case("array-injection", "let own: Box[] = []; own.push(borrowed); own[0].notes = \"x\"; return own[0];",Set.of("borrowed")),
        new Case("array-independence", "let first: Box[] = []; let own: Box[][] = [first, first]; own[0] = [borrowed]; first.push(other); first[0].notes = \"x\"; return first[0];",Set.of("other")),
        new Case("borrowed-field", "borrowed.notes = \"x\"; return borrowed;",Set.of("borrowed")),
        new Case("nested-borrowed", "let own: Pair = {left: borrowed, right: other}; own.left.notes = \"x\"; return own.left;",Set.of("borrowed")),
        new Case("branch-copy", "let own: Pair = {left: borrowed, right: other}; if(flag) { own.left = other; } own.left.notes = \"x\"; return own.left;",Set.of("borrowed","other")),
        new Case("loop-copy", "let own: Box = {notes: \"\"}; while(flag) { own.notes = \"x\"; break; } return own;",Set.of()),
        new Case("catch-copy", "let own: Box = {notes: \"\"}; try { let error: Error = {name: \"Error\", message: \"stop\"}; throw error; } catch(e) { own.notes = \"x\"; } return own;",Set.of()),
        new Case("returned-alias", "let own: Pair = {left: borrowed, right: other}; let held = own.left; own.left = other; held.notes = \"x\"; return held;",Set.of("borrowed"))
    );
    static void run(){
        for(Case test:CASES) {
            var source=CompilerSourceApiTest.check("class Box { notes: string; } class Pair { left: Box; right: Box; } "
                +"function probe(borrowed: Box, other: Box, flag: boolean): Box { "+test.body()+" }");
            var summary=EffectAnalysis.summarize(source,Set.of(CompilerSourceApiTest.binding(source,"probe")))
                .get(CompilerSourceApiTest.binding(source,"probe"));
            var writes=new LinkedHashSet<String>();
            for(String parameter:List.of("borrowed","other")) {
                var root=new HeapRoot.Binding(CompilerSourceApiTest.binding(source,parameter));
                if(summary.writes().contains(new AccessPath(root,List.of(new PathStep.Field(CompilerSourceApiTest.binding(source,"notes"))))))writes.add(parameter);
            }
            CompilerSourceApiTest.require(summary.unknowns().isEmpty(),test.name()+": complete effects: "+summary.unknowns());
            CompilerSourceApiTest.require(writes.equals(test.borrowedWrites()),test.name()+": expected borrowed writes "+test.borrowedWrites()+", actual "+writes);
            var returned=new LinkedHashSet<String>();
            for(String parameter:List.of("borrowed","other"))
                if(summary.returns().stream().anyMatch(p->p.root().equals(new HeapRoot.Binding(CompilerSourceApiTest.binding(source,parameter)))))returned.add(parameter);
            Set<String> expectedReturned=switch(test.name()) {
                case "borrowed-injection","array-injection","borrowed-field","nested-borrowed","returned-alias" -> Set.of("borrowed");
                case "array-independence" -> Set.of("other");
                case "branch-copy" -> Set.of("borrowed","other");
                default -> Set.of();
            };
            CompilerSourceApiTest.require(!summary.returns().isEmpty()&&returned.equals(expectedReturned),test.name()+": exact return origins: "+returned);
            CompilerSourceApiTest.require(!summary.writes().isEmpty(),test.name()+": assignment observed");
        }
    }
    static void unrelatedRoots(){
        var noise=new StringBuilder();
        for(int i=0;i<256;i++)noise.append("let unrelated").append(i).append(": number[][] = [[0]];\n");
        var source=CompilerSourceApiTest.check("""
            function probe(borrowed: number[], sibling: number[], key: string, branch: boolean): void {
                let selected: Record<string, unknown> = {fixed: [0]};
                let unrelated: Record<string, unknown> = {fixed: sibling};
            """+noise+"""
                if (branch) selected[key] = borrowed;
                (selected.fixed as number[])[0] = 9;
                JSON.stringify(selected);
            }
            """);
        var root=CompilerSourceApiTest.binding(source,"probe");
        var summary=EffectAnalysis.summarize(source,Set.of(root)).get(root);
        var borrowed=new HeapRoot.Binding(CompilerSourceApiTest.binding(source,"borrowed"));
        var sibling=new HeapRoot.Binding(CompilerSourceApiTest.binding(source,"sibling"));
        CompilerSourceApiTest.require(summary.unknowns().isEmpty(),"unrelated heap roots do not exhaust the effect budget");
        CompilerSourceApiTest.require(summary.writes().contains(new AccessPath(borrowed,List.of(new PathStep.Element())))
            &&summary.writes().stream().noneMatch(p->p.root().equals(sibling)),"wildcard lookup after join stays in the selected root");
        CompilerSourceApiTest.require(summary.reads().contains(new AccessPath(borrowed,List.of()))
            &&summary.reads().stream().noneMatch(p->p.root().equals(sibling)&&!p.steps().isEmpty()),"graph traversal reaches wildcard origins");
    }
    private static void invalidFactDependencies(){
        for(Map<String,String> sources:List.of(
            Map.of("host.d.deal","export function h(x: number,x: number): number;",
                "main.deal","import * as host from \"host\"; function probe(): number { return host.h(1,2); } function clean(): number { return 1; }"),
            Map.of("main.deal","class Box { n: Missing; } function probe(value: Box): void {} function clean(): number { return 1; }"),
            Map.of("host.d.deal","export class Box { n: Missing; } export function h(): Box;",
                "main.deal","import * as host from \"host\"; function probe(): void { host.h(); } function clean(): number { return 1; }"),
            Map.of("main.deal","function h(): number; function probe(): number { return h(); } function clean(): number { return 1; }"),
            Map.of("main.deal","function h(): number { return \"bad\"; } function probe(): number { return h(); } function clean(): number { return 1; }"))) {
            var source=SourceAnalysis.check(sources,new StubModuleResolver());
            CompilerSourceApiTest.require(!source.diagnostics().isEmpty(),"invalid fixture diagnosed");
            var root=CompilerSourceApiTest.binding(source,"probe");
            CompilerSourceApiTest.require(EffectAnalysis.summarize(source,Set.of(root)).get(root).unknowns().stream()
                .anyMatch(u->u.kind()==UnknownKind.UNRESOLVED_TYPE),"consumed invalid fact grants no proof");
            CompilerSourceApiTest.require(!source.valid(source.binding(root).declaration()),"invalid root dependency propagated");
            for(var ref:source.nodes().keySet())if(source.node(ref) instanceof deal.ast.CallExpr) {
                @SuppressWarnings("unchecked") var call=(NodeRef<deal.ast.CallExpr>)ref;
                CompilerSourceApiTest.require(source.resolvedCall(call).complete()&&!source.valid(call),"complete dispatch is not validity");
            }
            var clean=CompilerSourceApiTest.binding(source,"clean");
            CompilerSourceApiTest.require(source.valid(source.binding(clean).declaration()),"unrelated checked declaration valid");
            CompilerSourceApiTest.require(EffectAnalysis.summarize(source,Set.of(clean)).get(clean).unknowns().isEmpty(),
                "unrelated valid function remains usable");
        }
    }
    static void analysisLimits(){
        StringBuilder text=new StringBuilder("class Link { next?: Link; n: number; }\n");
        for(int i=0;i<35;i++)text.append("function hop").append(i).append("(x: Link): void { ")
            .append(i==34?"x.n=9;":"hop"+(i+1)+"(x);").append(" }\n");
        text.append("function deep(x: Link): void { ");
        for(int i=0;i<26;i++)text.append("let x").append(i).append(" = (")
            .append(i==0?"x":"x"+(i-1)).append(".next as Link); ");
        text.append("x25.n=9; }");
        var source=CompilerSourceApiTest.check(text.toString());
        var longRoot=CompilerSourceApiTest.binding(source,"hop0");
        var shortRoot=CompilerSourceApiTest.binding(source,"hop33");
        var deep=CompilerSourceApiTest.binding(source,"deep");
        var effects=EffectAnalysis.summarize(source,Set.of(longRoot,shortRoot,deep));
        CompilerSourceApiTest.require(effects.get(deep).unknowns().stream().anyMatch(u->u.kind()==UnknownKind.ANALYSIS_LIMIT),"bounded access path reports uncertainty");
        CompilerSourceApiTest.require(effects.get(longRoot).unknowns().stream().anyMatch(u->u.kind()==UnknownKind.ANALYSIS_LIMIT),
            "bounded call chain reports uncertainty");
        CompilerSourceApiTest.require(effects.get(shortRoot).unknowns().isEmpty()&&!effects.get(shortRoot).writes().isEmpty(),
            "short call chain still proves its write");
    }
    private static void neverHostCompletion(){
        for(boolean async:List.of(false,true)) {
            var source=CompilerSourceApiTest.check(Map.of("host.d.deal",async
                ?"export function stop(): Promise<never>;":"export function stop(): never;",
                "main.deal","import * as host from \"host\"; "+(async?"async ":"")
                    +"function probe(xs: number[]): "+(async?"Promise<void>":"void")+" { "
                    +(async?"await ":"")+"host.stop(); xs[0]=9; }"));
            var root=CompilerSourceApiTest.binding(source,"probe");
            var summary=EffectAnalysis.summarize(source,Set.of(root)).get(root);
            CompilerSourceApiTest.require(summary.unknowns().isEmpty()&&summary.writes().isEmpty(),
                "never host has no normal continuation: "+summary);
        }
        var caught=CompilerSourceApiTest.check(Map.of("host.d.deal","export function stop(): never;",
            "main.deal","import * as host from \"host\"; function probe(xs: number[]): void { try { host.stop(); } catch(e) { xs[0]=9; } }"));
        var root=CompilerSourceApiTest.binding(caught,"probe");
        CompilerSourceApiTest.require(!EffectAnalysis.summarize(caught,Set.of(root)).get(root).writes().isEmpty(),"never host remains catchable");
    }
    private static void liveCallbackInputs(StringBuilder program, StringBuilder main, StringBuilder expected){
        int index=0;
        for(String traversal:List.of(
                "own.map((row: Box,index: number): number => { if(index === 0) { own[1]=borrowed; } row.n=9; return 0; });",
                "Array.from(own,(row: Box,index: number): number => { if(index === 0) { own.push(borrowed); } row.n=9; return 0; });",
                "own.some((row: Box,index: number): boolean => { if(index === 0) { own[1]=borrowed; } row.n=9; return false; });")) {
            String name="traverse"+index++;
            String probe="function "+name+"(borrowed: Box): void { let own: Box[]="
                +(traversal.startsWith("Array.from")?"[{n:0}]":"[{n:0},{n:1}]")+"; "+traversal+" }\n";
            var source=CompilerSourceApiTest.check("class Box { n: number; } "+probe);
            var root=CompilerSourceApiTest.binding(source,name);
            program.append(probe);
            main.append("{ let borrowed: Box = {n:0}; ").append(name)
                .append("(borrowed); console.log(String(borrowed.n)); }\n");
            expected.append("9\n");
            var summary=EffectAnalysis.summarize(source,Set.of(root)).get(root);
            CompilerSourceApiTest.require(summary.unknowns().isEmpty(),summary.unknowns());
            CompilerSourceApiTest.require(summary.writes().contains(new AccessPath(
                new HeapRoot.Binding(CompilerSourceApiTest.binding(source,"borrowed")),
                List.of(new PathStep.Field(CompilerSourceApiTest.binding(source,"n"))))),
                "traversal reloads future-element origins: "+traversal+" "+summary);
        }
    }
    private static void closureEnvironments(StringBuilder program, StringBuilder main, StringBuilder expected){
        int index=0;
        for(String implementation:List.of(
                "function make(x: Box): () => Box { return (): Box => x; }",
                "function make(x: Box): () => Box { let held = x; return (): Box => held; }")) {
            int occurrence=index++;
            String name="capture"+occurrence;
            String factory="make"+occurrence;
            String probe=implementation.replace("make(",factory+"(")+"\nfunction "+name
                +"(left: Box,right: Box): void { let a="+factory+"(left); let b="+factory+"(right); a().n=9; }\n";
            var source=CompilerSourceApiTest.check("class Box { n: number; } "+probe);
            var root=CompilerSourceApiTest.binding(source,name);
            program.append(probe);
            main.append("{ let left: Box={n:0}; let right: Box={n:0}; ").append(name)
                .append("(left,right); console.log(String(left.n)+\":\"+String(right.n)); }\n");
            expected.append("9:0\n");
            var summary=EffectAnalysis.summarize(source,Set.of(root)).get(root);
            for(String parameter:List.of("left","right"))
                CompilerSourceApiTest.require(summary.writes().contains(new AccessPath(
                    new HeapRoot.Binding(CompilerSourceApiTest.binding(source,parameter)),
                    List.of(new PathStep.Field(CompilerSourceApiTest.binding(source,"n"))))),
                    "shared abstract closure must retain every captured environment: "+parameter+" "+summary);
            CompilerSourceApiTest.require(summary.unknowns().isEmpty(),summary.unknowns());
        }
        var source=CompilerSourceApiTest.check("class Box { n: number; } function probe(left: Box,right: Box): void { "
            +"let held=left; let a=(): Box => held; held=right; a().n=9; }");
        var root=CompilerSourceApiTest.binding(source,"probe");
        var summary=EffectAnalysis.summarize(source,Set.of(root)).get(root);
        CompilerSourceApiTest.require(summary.writes().contains(new AccessPath(
            new HeapRoot.Binding(CompilerSourceApiTest.binding(source,"right")),
            List.of(new PathStep.Field(CompilerSourceApiTest.binding(source,"n"))))),
            "capture observes later binding assignments");
    }
    private static void computedKeyAliases(StringBuilder program, StringBuilder main, StringBuilder expected){
        String probe="function computed(borrowed: number[], a: string, b: string): void { "
            +"let r: Record<string, unknown> = {[a]: borrowed, [b]: []}; (r[a] as number[])[0]=9; }\n";
        var source=CompilerSourceApiTest.check(probe);
        var root=CompilerSourceApiTest.binding(source,"computed");
        var summary=EffectAnalysis.summarize(source,Set.of(root)).get(root);
        CompilerSourceApiTest.require(summary.unknowns().isEmpty()&&summary.writes().contains(new AccessPath(
            new HeapRoot.Binding(CompilerSourceApiTest.binding(source,"borrowed")),List.of(new PathStep.Element()))),
            "computed keys sharing an abstract slot retain the first borrowed origin: "+summary);
        program.append(probe);
        main.append("{ let row: number[]=[0]; computed(row,\"a\",\"b\"); console.log(String(row[0])); }\n");
        expected.append("9\n");
    }
    private static void transitiveEscapes(StringBuilder program, StringBuilder main, StringBuilder expected){
        String cases="""
            class Published { get?: () => number; data?: number[][]; }
            function nestedHeap(borrowed: number[]): () => number {
                let rows: number[][] = [borrowed]; return (): number => rows[0][0];
            }
            function nestedClosure(borrowed: number[]): () => number {
                let inner = (): number => borrowed[0]; return (): number => inner();
            }
            function lateCapture(out: Published, borrowed: number[]): void {
                let held: number[] = [0]; out.get = (): number => held[0]; held = borrowed;
            }
            function lateStore(out: Published, borrowed: number[], flag: boolean): void {
                let rows: number[][] = [[0]]; if (flag) { out.data = rows; } rows[0] = borrowed;
            }
            function latePush(out: Published, borrowed: number[]): void {
                let rows: number[][] = []; out.data = rows; rows.push(borrowed);
            }
            function staysLocal(borrowed: number[]): () => number {
                let local: number[][] = [borrowed]; return (): number => 0;
            }
            """;
        var source=CompilerSourceApiTest.check(cases);
        for(String name:List.of("nestedHeap","nestedClosure","lateCapture","lateStore","latePush","staysLocal")){
            var root=CompilerSourceApiTest.binding(source,name);
            var fn=(deal.ast.FunctionDeclaration)source.node(source.binding(root).declaration());
            var parameter=fn.params().stream().filter(p->p.name().equals("borrowed")).findFirst().orElseThrow();
            var borrowed=source.references().stream().filter(r->r.kind()==ReferenceKind.DECLARATION
                &&source.node(r.occurrence())==parameter).findFirst().orElseThrow().target().orElseThrow();
            var summary=EffectAnalysis.summarize(source,Set.of(root)).get(root);
            CompilerSourceApiTest.require(summary.unknowns().isEmpty()&&summary.escapes().contains(
                new AccessPath(new HeapRoot.Binding(borrowed),List.of()))!=name.equals("staysLocal"),
                name+": borrowed escape via a heap slot or captured cell: "+summary);
        }
        program.append(cases);
        main.append("""
            { let row: number[] = [7]; console.log(String(nestedHeap(row)()) + ":" + String(nestedClosure(row)())); }
            { let out: Published = {}; let row: number[] = [8]; lateCapture(out,row); console.log(String((out.get as () => number)())); }
            { let out: Published = {}; let row: number[] = [9]; lateStore(out,row,true); console.log(String((out.data as number[][])[0][0])); }
            { let out: Published = {}; let row: number[] = [10]; latePush(out,row); row[0]=11; console.log(String((out.data as number[][])[0][0])); }
            """);
        expected.append("7:7\n8\n9\n11\n");
    }
    public static void main(String[] args) throws Exception {
        run();unrelatedRoots();neverHostCompletion();invalidFactDependencies();analysisLimits();
        var program=new StringBuilder("class Box { n: number; }\n");
        var main=new StringBuilder("export function main(): void {\n");
        var expected=new StringBuilder();
        closureEnvironments(program,main,expected);
        liveCallbackInputs(program,main,expected);
        computedKeyAliases(program,main,expected);
        transitiveEscapes(program,main,expected);
        Path root=Files.createTempDirectory("effect-capture-traversal-");
        try { CompositionProductionTest.execute(program.append(main).append('}').toString(),expected.toString(),root,null,
            List.of(Backend.JS,Backend.LUAJIT,Backend.JVM,Backend.LLVM)); }
        finally { CompositionProductionTest.remove(root); }
        System.out.println("EffectHeapLifecycleTest: all cases and cross-backend execution passed");
    }
}
