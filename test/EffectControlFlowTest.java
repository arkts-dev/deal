package deal.test;

import deal.amend.*;
import deal.ast.*;
import deal.codegen.Backend;
import java.nio.file.*;
import java.util.*;

/** A complete memory summary must cover every reachable completion, not just lexical fallthrough. */
public final class EffectControlFlowTest {
    private static int checks;
    private static void require(boolean value,Object message){checks++;if(!value)throw new AssertionError(message);}
    private record Case(String name,String body,boolean borrowed) {}
    private static final String HEAD="class State { menu: number[]; } ";
    private static final String WRITE="held[0] = 9; return held.length;";
    private static final List<Case> CASES=List.of(
        new Case("break_if","let held: number[] = []; let n = 0; while(n < 1) { held = state.menu; if(n === 0) { break; } held = []; n++; } "+WRITE,true),
        new Case("break_block","let held: number[] = []; while(flag) { held = state.menu; { if(flag) { break; } } held = []; } "+WRITE,true),
        new Case("break_else","let held: number[] = []; while(flag) { held = state.menu; if(!flag) { held = []; } else { break; } held = []; } "+WRITE,true),
        new Case("break_for","let held: number[] = []; for(let n = 0; n < 1; held = []) { held = state.menu; if(flag) { break; } held = []; } "+WRITE,true),
        new Case("break_forof","let held: number[] = []; for(let item of state.menu) { held = state.menu; if(flag) { break; } held = []; } "+WRITE,true),
        new Case("continue_while","let held: number[] = []; let n = 0; while(n < 2) { held[0] = 9; held = state.menu; n++; if(flag) { continue; } held = []; } return 0;",true),
        new Case("continue_for","let held: number[] = []; for(let n = 0; n < 2; n++) { held[0] = 9; held = state.menu; if(flag) { continue; } held = []; } return 0;",true),
        new Case("continue_forof","let held: number[] = []; for(let item of state.menu) { held[0] = 9; held = state.menu; if(flag) { continue; } held = []; } return 0;",true),
        new Case("continue_update","let held: number[] = []; for(let n = 0; n < 1; held[0] = 9) { held = state.menu; n++; if(flag) { continue; } held = []; } return 0;",true),
        new Case("catch_break","let held: number[] = []; while(flag) { try { held = state.menu; if(flag) { break; } held = []; } catch(e) { held = []; } } "+WRITE,true),
        new Case("catch_continue","let held: number[] = []; let n = 0; while(n < 2) { held[0] = 9; try { held = state.menu; n++; if(flag) { continue; } held = []; } catch(e) { held = []; } } return 0;",true),
        new Case("caught_throw","let held: number[] = []; try { held = state.menu; if(flag) { throw {name: \"X\", message: \"Y\"}; } held = []; } catch(e) {} "+WRITE,true),
        new Case("caught_refined_read","let held: number[] = []; let n: number | null = 1; let clear=(): void => { n=null; }; if(n !== null) { clear(); try { held=state.menu; let k: number=n; held=[]; } catch(e) {} } "+WRITE,true),
        new Case("caught_index","let held: number[] = []; let empty: number[] = []; try { held = state.menu; let n = empty[0]; held = []; } catch(e) {} "+WRITE,true),
        new Case("caught_write","let held: number[] = []; let empty: number[] = []; try { held = state.menu; empty[9] = 1; held = []; } catch(e) {} "+WRITE,true),
        new Case("caught_compound","let held: number[] = []; let empty: number[] = []; try { held = state.menu; empty[9] += (held = []).length; } catch(e) {} "+WRITE,true),
        new Case("caught_digits","let held: number[] = []; let number = 1; try { held = state.menu; let text = number.toFixed(101); held = []; } catch(e) {} "+WRITE,true),
        new Case("caught_assertion","let held: number[] = []; let record: Record<string, unknown> = {id: 1}; try { held = state.menu; let value = record.id; let text = value as string; held = []; } catch(e) {} "+WRITE,true),
        new Case("caught_record","let held: number[] = []; let record: Record<string, unknown> = {}; try { held = state.menu; let value = record.length as number; held = []; } catch(e) {} "+WRITE,true),
        new Case("caught_duplicate","let held: number[] = []; let key: string = \"id\"; try { held = state.menu; let record: Record<string, unknown> = {[key]: 1, id: 2}; held = []; } catch(e) {} "+WRITE,true),
        new Case("catch_rethrow","let held: number[] = []; try { try { throw {name: \"X\", message: \"Y\"}; } catch(e) { held = state.menu; throw e as Error; } } catch(e) {} "+WRITE,true),
        new Case("fresh_overwrite","let held: number[] = []; let n = 0; while(n < 1) { held = state.menu; held = []; n++; } "+WRITE,false),
        new Case("fresh_backedge","let held: number[] = []; let n = 0; while(n < 2) { held[0] = 9; held = state.menu; held = []; n++; } return 0;",false),
        new Case("fresh_continue_update","let held: number[] = []; for(let n = 0; n < 2; held = []) { held[0] = 9; held = state.menu; n++; if(flag) { continue; } held = []; } return 0;",false),
        new Case("fresh_inner_break","let held: number[] = []; let n = 0; while(n < 1) { held = state.menu; while(flag) { if(flag) { break; } } held = []; n++; } "+WRITE,false),
        new Case("fresh_return_branch","let held: number[] = []; if(flag) { held = state.menu; return held.length; } held = []; "+WRITE,false),
        new Case("fresh_try","let held: number[] = []; try { held = state.menu; held = []; } catch(e) {} "+WRITE,false),
        new Case("fresh_length","let held: number[] = []; try { held = state.menu; let n = held.length; held = []; } catch(e) {} "+WRITE,false),
        new Case("fresh_inner_catch","let held: number[] = []; try { held = state.menu; try { throw {name: \"X\", message: \"Y\"}; } catch(e) { held = []; } held = []; } catch(e) {} "+WRITE,false),
        new Case("fresh_record","let held: number[] = []; try { held = state.menu; let own: Record<string, unknown> = {id: \"ok\"}; let id = own.id; held = []; } catch(e) {} "+WRITE,false),
        new Case("fresh_no_assertion","let held: number[] = []; try { held = state.menu; let value: unknown = 1; let copy: unknown = value; held = []; } catch(e) {} "+WRITE,false),
        new Case("fresh_throw_branch","let held: number[] = []; try { if(flag) { held = state.menu; throw {name: \"X\", message: \"Y\"}; } held = []; } catch(e) { return 0; } "+WRITE,false)
    );
    private static boolean borrowed(SourceSnapshot snapshot,EffectSummary summary){
        BindingRef state=CompilerSourceApiTest.binding(snapshot,"state"),menu=CompilerSourceApiTest.binding(snapshot,"menu");
        return summary.writes().contains(new AccessPath(new HeapRoot.Binding(state),List.of(new PathStep.Field(menu),new PathStep.Element())));
    }
    private static void matrix(){
        for(Case test:CASES){
            var snapshot=CompilerSourceApiTest.check(HEAD+"function probe(state: State, flag: boolean): number { "+test.body()+" }");
            var root=CompilerSourceApiTest.binding(snapshot,"probe");
            var summary=EffectAnalysis.summarize(snapshot,Set.of(root)).get(root);
            require(summary.unknowns().isEmpty(),test.name()+": unexpected uncertainty "+summary.unknowns());
            require(borrowed(snapshot,summary)==test.borrowed(),test.name()+": borrowed="+test.borrowed()+" writes="+summary.writes());
        }
    }
    private static void helpers(){
        for(String body:List.of(
                "if(flag) { return state.menu; } return [];",
                "while(flag) { if(flag) { return state.menu; } } return [];",
                "try { if(flag) { return state.menu; } } catch(e) {} return [];")){
            var snapshot=CompilerSourceApiTest.check(HEAD+"function pick(state: State, flag: boolean): number[] { "+body+" } function probe(state: State, flag: boolean): number { let held = pick(state,flag); "+WRITE+" }");
            var root=CompilerSourceApiTest.binding(snapshot,"probe");
            var summary=EffectAnalysis.summarize(snapshot,Set.of(root)).get(root);
            // Parameter names repeat across functions; compare the root's actual parameter identity.
            var function=(FunctionDeclaration)snapshot.node(snapshot.binding(root).declaration());
            var parameter=snapshot.references().stream().filter(r->r.kind()==ReferenceKind.DECLARATION&&snapshot.node(r.occurrence())==function.params().getFirst()).findFirst().orElseThrow().target().orElseThrow();
            require(summary.unknowns().isEmpty(),summary.unknowns());
            require(summary.writes().contains(new AccessPath(new HeapRoot.Binding(parameter),List.of(new PathStep.Field(CompilerSourceApiTest.binding(snapshot,"menu")),new PathStep.Element()))),"callee return completion loses borrow: "+body);
        }
        var snapshot=CompilerSourceApiTest.check(HEAD+"function fail(): void { throw {name: \"X\", message: \"Y\"}; } function probe(state: State): number { let held: number[] = []; try { held = state.menu; fail(); held = []; } catch(e) {} "+WRITE+" }");
        var root=CompilerSourceApiTest.binding(snapshot,"probe");var summary=EffectAnalysis.summarize(snapshot,Set.of(root)).get(root);
        require(summary.unknowns().isEmpty()&&borrowed(snapshot,summary),"callee exception completion loses borrow");
        for(String body:List.of("held = clear();", "held = flag ? clear() : [];", "clear(); held = [];")){
            var clean=CompilerSourceApiTest.check(HEAD+"function clear(): number[] { return []; } function probe(state: State, flag: boolean): number { let held = state.menu; "+body+" "+WRITE+" }");
            var entry=CompilerSourceApiTest.binding(clean,"probe");var fact=EffectAnalysis.summarize(clean,Set.of(entry)).get(entry);
            require(fact.unknowns().isEmpty()&&!borrowed(clean,fact),"normal callee completion must not retain pre-call aliases: "+body);
        }
        var callback=CompilerSourceApiTest.check(HEAD+"function probe(state: State): number { let held: number[] = []; state.menu.map((value: number): number => { held = state.menu; let n = 0; while(n < 1) { if(value > 0) { break; } held = []; n++; } return value; }); "+WRITE+" }");
        var entry=CompilerSourceApiTest.binding(callback,"probe");var fact=EffectAnalysis.summarize(callback,Set.of(entry)).get(entry);
        require(fact.unknowns().isEmpty()&&borrowed(callback,fact),"callback break completion must retain captured borrow");
        var escaped=CompilerSourceApiTest.check(HEAD+"function probe(state: State, flag: boolean): () => number { let held: number[] = []; while(flag) { held = state.menu; if(flag) { break; } held = []; } return (): number => held.length; }");
        entry=CompilerSourceApiTest.binding(escaped,"probe");fact=EffectAnalysis.summarize(escaped,Set.of(entry)).get(entry);
        require(fact.unknowns().isEmpty()&&fact.escapes().stream().anyMatch(path->path.root() instanceof HeapRoot.Binding captured&&captured.binding().equals(CompilerSourceApiTest.binding(escaped,"state"))&&!path.steps().isEmpty()),"escaping capture must retain break borrow");
        var limited=CompilerSourceApiTest.check("class Node { child: Node; } function probe(node: Node, flag: boolean): Node { while(flag) { node = node.child; } return node; }");
        entry=CompilerSourceApiTest.binding(limited,"probe");fact=EffectAnalysis.summarize(limited,Set.of(entry)).get(entry);
        require(fact.unknowns().stream().anyMatch(unknown->unknown.kind()==UnknownKind.ANALYSIS_LIMIT),"bounded path expansion is not a completeness proof");
        var imported=CompilerSourceApiTest.check(Map.of("types.deal","export class State { menu: number[]; }",
            "helper.deal","import * as T from \"./types\"; export function pick(state: T.State, flag: boolean): number[] { let held: number[] = []; while(flag) { held = state.menu; if(flag) { break; } held = []; } return held; }",
            "main.deal","import * as T from \"./types\"; import * as H from \"./helper\"; function probe(state: T.State, flag: boolean): number { let held = H.pick(state,flag); "+WRITE+" }"));
        entry=CompilerSourceApiTest.binding(imported,"probe");fact=EffectAnalysis.summarize(imported,Set.of(entry)).get(entry);
        var probe=(FunctionDeclaration)imported.node(imported.binding(entry).declaration());
        var state=imported.references().stream().filter(reference->reference.kind()==ReferenceKind.DECLARATION&&imported.node(reference.occurrence())==probe.params().getFirst()).findFirst().orElseThrow().target().orElseThrow();
        require(fact.unknowns().isEmpty()&&fact.writes().contains(new AccessPath(new HeapRoot.Binding(state),List.of(new PathStep.Field(CompilerSourceApiTest.binding(imported,"menu")),new PathStep.Element()))),"cross-module break/return substitution retains defining field");
        for(String completion:List.of("return;","throw {name: \"X\", message: \"Y\"};")){
            var unreachable=CompilerSourceApiTest.check(HEAD+"function probe(state: State): void { { "+completion+" } state.menu[0] = 9; }");
            entry=CompilerSourceApiTest.binding(unreachable,"probe");fact=EffectAnalysis.summarize(unreachable,Set.of(entry)).get(entry);
            require(!borrowed(unreachable,fact),"nested abrupt completion must not execute later writes: "+completion);
        }
    }
    private static void runtime() throws Exception {
        var source=new StringBuilder(HEAD);
        for(Case test:CASES)source.append("function ").append(test.name()).append("(state: State, flag: boolean): number { ").append(test.body()).append(" }\n");
        source.append("export function main(): void {\n");
        var expected=new StringBuilder();
        for(Case test:CASES){
            source.append("{ let state: State = {menu: [1, 2]}; let result = ").append(test.name()).append("(state,true); console.log(String(state.menu[0])); }\n");
            expected.append(test.borrowed()?"9\n":"1\n");
        }
        source.append("}");
        Path root=Files.createTempDirectory("effect-completion-execution-");
        try { CompositionProductionTest.execute(source.toString(),expected.toString(),root,null,
            List.of(Backend.JS,Backend.LUAJIT,Backend.JVM,Backend.LLVM)); }
        finally { CompositionProductionTest.remove(root); }
    }
    public static void main(String[] args) throws Exception {
        matrix();helpers();runtime();
        System.out.println("EffectControlFlowTest: "+checks+" checks and cross-backend execution passed");
    }
}
