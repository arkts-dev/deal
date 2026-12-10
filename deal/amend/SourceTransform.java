package deal.amend;

import deal.ast.*;
import deal.diagnostics.*;
import java.util.*;

/** Atomic, identity-addressed edits; checking and binding preservation gate publication. */
public final class SourceTransform {
    private SourceTransform() {}
    private record Change(int start,int end,PrintedSource value) {}
    private record Provenance(OriginLink link,int occurrence) {}
    private static final int BASE=-1;
    private record Selection(Replacement<?> replacement,Set<BindingRef> locals) {}

    public static TransformResult apply(SourceSnapshot source,List<SourceEdit> edits) {
        Snapshot base=SourceAnalysis.snapshot(source);
        try { return new Transaction(base,List.copyOf(edits)).apply(); }
        catch(IllegalArgumentException | IndexOutOfBoundsException e) {
            return new TransformResult(false,base,Map.of(),List.of(SourceAnalysis.defect(e.getMessage(),"")),List.of());
        }
    }
    private static final class Transaction {
        final Snapshot base;
        final List<SourceEdit> edits;
        final Map<BindingRef,String> names=new LinkedHashMap<>();
        final Map<BindingRef,String> imports=new LinkedHashMap<>();
        final Map<String,List<Change>> changes=new LinkedHashMap<>();
        final List<Selection> selections=new ArrayList<>();
        final IdentityHashMap<Object,Object> parents=new IdentityHashMap<>();
        final Set<String> indexedParents=new HashSet<>();
        Object parent(NodeRef<?> ref,Object node){
            // Use the owning module tree, not the synthetic declaration-fragment view.
            if(indexedParents.add(ref.module())){
                Object root=base.modules.get(ref.module()).ast();
                SourceSyntax.walk(root,n->SourceSyntax.children(n).forEach(child->parents.put(child,n)));
            }
            return parents.get(node);
        }
        final Map<BindingRef,Snapshot> bindingSources=new LinkedHashMap<>();
        int rendering;
        final Map<BindingRef,Integer> donorCounts=new HashMap<>();
        final IdentityHashMap<PrintedSource,List<Provenance>> provenance=new IdentityHashMap<>();
        final List<Provenance> outputProvenance=new ArrayList<>();
        final Map<Integer,Map<DiagnosticRange,List<OriginLink>>> originIndex=new HashMap<>();
        List<OriginLink> outputs(int occurrence,DiagnosticRange origin) {
            if(occurrence==BASE){
                DiagnosticRange combined=combinedRange(base,origin);
                if(!changes.containsKey(combined.file()))return List.of(new OriginLink(combined,Optional.of(origin)));
            }
            return originIndex.getOrDefault(occurrence,Map.of()).getOrDefault(origin,List.of());
        }
        PrintedSource owned(PrintedSource printed,int occurrence){
            provenance.put(printed,printed.origins().stream().map(o->new Provenance(o,occurrence)).toList());return printed;
        }
        PrintedSource combine(String module,List<PrintedSource> pieces){
            PrintedSource printed=concat(module,pieces);var entries=new ArrayList<Provenance>();int offset=0;
            var positions=new SourcePrinter.Positions(printed.source());
            for(PrintedSource piece:pieces){
                for(Provenance entry:provenance.getOrDefault(piece,List.of())) {
                    var link=entry.link();int a=SourceSyntax.charOffset(piece.source(),link.output().startScalarOffset());
                    int b=SourceSyntax.charOffset(piece.source(),link.output().endScalarOffset());
                    entries.add(new Provenance(new OriginLink(positions.range(module,offset+a,offset+b),link.input()),entry.occurrence()));
                }offset+=piece.source().length();
            }provenance.put(printed,List.copyOf(entries));return printed;
        }
        Transaction(Snapshot base,List<SourceEdit> edits){this.base=base;this.edits=edits;}
        TransformResult apply() {
            // First allocate all inserted declarations, including forward/mutual references.
            for(var e:base.bindings.keySet())bindingSources.put(e,base);
            for(SourceEdit edit:edits) {
                if(edit instanceof SourceEdit.Rename rename){base.binding(rename.target());SourcePrinter.identifier(rename.name());
                    if(names.putIfAbsent(rename.target(),rename.name())!=null)throw new IllegalArgumentException("Duplicate rename");}
                else if(edit instanceof SourceEdit.RetargetImport retarget){base.binding(retarget.target());
                    if(!(base.node(base.binding(retarget.target()).declaration()) instanceof ImportDeclaration))throw new IllegalArgumentException("Not an import");
                    if(imports.putIfAbsent(retarget.target(),retarget.module())!=null)throw new IllegalArgumentException("Duplicate import retarget");}
                else if(edit instanceof SourceEdit.Expression replacement)select(replacement.value());
                else if(edit instanceof SourceEdit.Statement replacement)select(replacement.value());
                else if(edit instanceof SourceEdit.Annotation replacement)select(replacement.value());
                else if(edit instanceof SourceEdit.InsertStatements insert)insert.nodes().forEach(this::select);
                else if(edit instanceof SourceEdit.InsertFields insert)insert.fields().forEach(this::select);
            }
            for(Selection selection:selections)validateRebindings(selection);
            for(SourceEdit edit:edits) {
                switch(edit) {
                    case SourceEdit.Rename ignored -> { }
                    case SourceEdit.RetargetImport ignored -> { }
                    case SourceEdit.Expression e -> {if(!(base.node(e.target()) instanceof ExpressionNode))throw new IllegalArgumentException("Not expression");replace(e.target(),render(e.value(),e.target().module()));}
                    case SourceEdit.Statement e -> {if(!(base.node(e.target()) instanceof StatementNode))throw new IllegalArgumentException("Not statement");replace(e.target(),render(e.value(),e.target().module()));}
                    case SourceEdit.Annotation e -> {if(!(base.node(e.target()) instanceof TypeNode))throw new IllegalArgumentException("Not annotation");replace(e.target(),render(e.value(),e.target().module()));}
                    case SourceEdit.Remove e -> {
                        Object node=base.node(e.target());
                        Object owner=parent(e.target(),node);
                        // `export` owns its declaration, and cannot survive its removal.
                        replace(owner instanceof ExportDeclaration?base.ref(owner):e.target(),new PrintedSource("",List.of()));
                    }
                    case SourceEdit.InsertStatements e -> {
                        Object container=base.node(e.container());
                        List<StatementNode> statements=container instanceof ProgramNode p?p.statements():container instanceof Block b?b.statements():null;
                        if(statements==null)throw new IllegalArgumentException("Not a module/block");
                        insert(e.container(),statements,e.index(),e.nodes().stream().map(n->render(n,e.container().module())).toList());
                    }
                    case SourceEdit.InsertFields e -> {
                        Object container=base.node(e.container());
                        if(!(container instanceof ClassDeclaration c))throw new IllegalArgumentException("Not class");
                        insert(e.container(),c.fields(),e.index(),e.fields().stream().map(n->render(n,e.container().module())).toList());
                    }
                }
            }
            for(String module:base.modules.keySet()) {
                for(var patch:SourcePrinter.namePatches(base,module,names,imports)) {
                    List<Change> list=changes.computeIfAbsent(module,k->new ArrayList<>());
                    boolean replaced=list.stream().anyMatch(c->patch.start()>=c.start()&&patch.end()<=c.end()&&c.start()!=c.end());
                    if(replaced)throw new IllegalArgumentException("Overlapping source edits: binding edit inside replacement");
                    list.add(new Change(patch.start(),patch.end(),tokenPatch(module,patch)));
                }
            }
            var sources=base.sources();var origins=new ArrayList<OriginLink>();
            var fragment=base.fragmentOrigins;
            int scopeStart=base.engine.fragmentScopeStart;
            for(var entry:changes.entrySet()) {
                String module=entry.getKey(),text=base.modules.get(module).source();
                List<Change> list=entry.getValue();list.sort(Comparator.comparingInt(Change::start));
                var pieces=new ArrayList<PrintedSource>();int cursor=0;
                for(Change change:list) {
                    if(change.start()<cursor ||change.end()<change.start())throw new IllegalArgumentException("Overlapping source edits");
                    pieces.add(owned(SourcePrinter.render(base,module,cursor,change.start(),List.of()),BASE));pieces.add(change.value());cursor=change.end();
                }
                pieces.add(owned(SourcePrinter.render(base,module,cursor,text.length(),List.of()),BASE));
                PrintedSource printed=combine(module,pieces);sources.put(module,printed.source());origins.addAll(printed.origins());
                if(fragment!=null&&module.equals(fragment.module())) {
                    int start=fragment.start(),end=fragment.end();
                    for(Change change:list) {
                        int delta=change.value().source().length()-(change.end()-change.start());
                        // Coordinates are base-relative. Insertions at either authored
                        // boundary belong to the payload, not its synthetic surroundings.
                        if(change.end()<=fragment.start()&&change.start()<fragment.start()) {
                            start+=delta;end+=delta;
                        } else if(change.start()>=fragment.start()&&change.end()<=fragment.end()) end+=delta;
                        else if(change.start()<fragment.end())
                            throw new IllegalArgumentException("Edit crosses fragment boundary");
                        if(scopeStart>=0&&change.start()<base.engine.fragmentScopeStart) {
                            if(change.end()>base.engine.fragmentScopeStart)throw new IllegalArgumentException("Edit crosses fragment scope");
                            scopeStart+=delta;
                        }
                    }
                    fragment=new SourceAnalysis.FragmentOrigins(module,fragment.sourceId(),start,end,printed.source().substring(start,end));
                }
                outputProvenance.addAll(provenance.getOrDefault(printed,List.of()));
            }
            Snapshot candidate=(Snapshot)SourceAnalysis.recheck(sources,base,fragment,scopeStart);
            if(candidate.diagnostics().stream().anyMatch(d->d.severity().equals("error")))
                return new TransformResult(false,base,Map.of(),candidate.diagnostics().stream()
                    .map(d->d.occurrence()==null?d:d.withOccurrence(d.occurrence().withSnapshotKind(
                        DiagnosticOccurrence.SnapshotKind.REJECTED_CANDIDATE))).toList(),origins);
            for(Provenance entry:outputProvenance) entry.link().input().ifPresent(input ->
                originIndex.computeIfAbsent(entry.occurrence(),k->new HashMap<>())
                    .computeIfAbsent(input,k->new ArrayList<>()).add(entry.link()));
            candidate.ensureIndexed();
            var declarations=indexDeclarations(candidate);
            var mapping=new LinkedHashMap<>(mapBindings(base,BASE,base.bindings.keySet(),declarations));
            var clones=new ArrayList<Map<BindingRef,BindingRef>>();
            for(int i=0;i<selections.size();i++) {
                var selection=selections.get(i);
                var local=mapBindings(SourceAnalysis.snapshot(selection.replacement().source()),i,selection.locals(),declarations);
                if(local.size()!=selection.locals().size())throw new IllegalArgumentException("Cloned declaration lost after edit");
                clones.add(local);
                local.forEach((old,next)->{
                    if(!base.bindings.containsKey(old)&&donorCounts.get(old)==1)mapping.put(old,next);
                });
            }
            verifyReferences(candidate,mapping,clones);
            return new TransformResult(true,candidate,mapping,candidate.diagnostics(),origins,clones);
        }
        void select(Replacement<?> replacement) {
            Snapshot source=SourceAnalysis.snapshot(replacement.source());Object root=source.node(replacement.node());
            if(!source.valid(replacement.node()))throw new IllegalArgumentException("Invalid replacement node");
            var locals=new LinkedHashSet<BindingRef>();
            SourceSyntax.walk(root,node->{BindingRef b=source.declarations.get(node);if(b!=null)locals.add(b);});
            for(BindingRef b:locals) {
                bindingSources.putIfAbsent(b,source);
                donorCounts.merge(b,1,Integer::sum);
            }
            selections.add(new Selection(replacement,Set.copyOf(locals)));
        }
        void validateRebindings(Selection selection) {
            var replacement=selection.replacement();Snapshot source=SourceAnalysis.snapshot(replacement.source());
            for(var entry:replacement.rebindings().entrySet()) {
                source.binding(entry.getKey());Snapshot target=bindingSources.get(entry.getValue());
                if(target==null)throw new IllegalArgumentException("Rebinding target is neither base nor inserted declaration");
                target.binding(entry.getValue());
                if(selection.locals().contains(entry.getKey()))
                    throw new IllegalArgumentException("Cannot rebind a clone-local binding");
                if(!base.bindings.containsKey(entry.getValue())&&donorCounts.getOrDefault(entry.getValue(),0)>1)
                    throw new IllegalArgumentException("Ambiguous free rebinding to multiple clone occurrences");
            }
            Object root=source.node(replacement.node());
            SourceSyntax.walk(root,node->{BindingRef target=source.target(node);
                if(target!=null&&!selection.locals().contains(target)&&!replacement.rebindings().containsKey(target))
                    throw new IllegalArgumentException("Unmapped free binding: "+source.bindingName(target));
            });
        }
        PrintedSource render(Replacement<?> replacement,String destination) {
            int occurrence=rendering++;
            Snapshot source=SourceAnalysis.snapshot(replacement.source());var spellings=new LinkedHashMap<BindingRef,String>();
            // A clone from base still observes the transaction's explicit renames.
            for(var entry:names.entrySet())if(source.bindings.containsKey(entry.getKey()))spellings.put(entry.getKey(),entry.getValue());
            for(var entry:replacement.rebindings().entrySet()) {
                BindingRef target=entry.getValue();Snapshot owner=bindingSources.get(target);
                String spelling=names.getOrDefault(target,owner.bindingName(target));
                if(!target.module().equals(destination)) {
                    SymbolSpelling qualified=qualified(destination,target,owner,spelling);
                    spelling=qualified.text();
                }
                spellings.put(entry.getKey(),spelling);
            }
            PrintedSource printed=owned(SourcePrinter.print(source,replacement.node(),new PrintContext(spellings,Map.of())),occurrence);
            Object root=source.node(replacement.node());
            if(root instanceof ExpressionNode||root instanceof TypeNode)
                printed=combine(destination,List.of(new PrintedSource("(",List.of()),printed,new PrintedSource(")",List.of())));
            return printed;
        }
        private record SymbolSpelling(String text) {}
        SymbolSpelling qualified(String destination,BindingRef target,Snapshot owner,String name) {
            Object declaration=owner.node(owner.binding(target).declaration());
            if(declaration instanceof ClassField||declaration instanceof Parameter||declaration instanceof VariableDeclaration)return new SymbolSpelling(name);
            for(StatementNode statement:base.modules.get(destination).ast().statements())if(statement instanceof ImportDeclaration imp) {
                String module=base.engine.target(imports.getOrDefault(base.declarations.get(imp),imp.modulePath()),destination);
                if(target.module().equals(module))return new SymbolSpelling(names.getOrDefault(base.declarations.get(imp),imp.alias())+"."+name);
            }
            throw new IllegalArgumentException("Rebound declaration has no destination import");
        }
        boolean implicitBlock(Object node,String text){
            return node instanceof Block && text.charAt(base.start(node))!='{';
        }
        PrintedSource braced(String module,PrintedSource value){
            return combine(module,List.of(new PrintedSource("{\n",List.of()),value,new PrintedSource("\n}",List.of())));
        }
        void replace(NodeRef<?> target,PrintedSource value) {
            Object node=base.node(target);String module=target.module(),text=base.modules.get(module).source();
            Object owner=node instanceof StatementNode?parent(target,node):null;
            // Keep mandatory body slots and protect surrounding `else` tokens.
            if(!value.source().startsWith("{") && (implicitBlock(owner,text)
                ||node instanceof Block && owner!=null && !(owner instanceof Block)
                ||node instanceof IfStatement && owner instanceof IfStatement))value=braced(module,value);
            changes.computeIfAbsent(module,k->new ArrayList<>()).add(new Change(base.start(node),base.end(node),value));
        }
        void insert(NodeRef<?> container,List<?> children,int index,List<PrintedSource> nodes) {
            if(index<0||index>children.size())throw new IllegalArgumentException("Invalid base-relative insertion index");
            if(nodes.isEmpty())return;
            String module=container.module(),text=base.modules.get(module).source();Object parent=base.node(container);
            var pieces=new ArrayList<PrintedSource>();
            pieces.add(new PrintedSource("\n",List.of()));
            nodes.forEach(n->{pieces.add(n);pieces.add(new PrintedSource("\n",List.of()));});
            var moduleChanges=changes.computeIfAbsent(module,k->new ArrayList<>());
            if(implicitBlock(parent,text)) {
                int start=base.start(parent),end=base.end(parent);
                var original=owned(SourcePrinter.render(base,module,start,end,List.of()),BASE);
                if(index==0)pieces.add(original);else pieces.addFirst(original);
                moduleChanges.add(new Change(start,end,braced(module,combine(module,pieces))));
            } else {
                boolean fragmentContainer=parent==base.engine.declarationFragment
                    ||base.engine.fragmentKind==FragmentKind.STATEMENTS&&base.engine.fragmentScope!=null
                        &&parent==base.engine.fragmentScope.body();
                int position=index<children.size()?SourceSyntax.start(children.get(index),text):fragmentContainer
                    ?base.fragmentOrigins.end():parent instanceof ProgramNode?text.length():SourceSyntax.end(parent,text)-1;
                moduleChanges.add(new Change(position,position,combine(module,pieces)));
            }
        }
        PrintedSource tokenPatch(String module,SourcePrinter.Patch patch) {
            var links=new ArrayList<OriginLink>();
            for(var token:SourceSyntax.tokens(patch.text(),module))if(token.scalarLength()>0)links.add(new OriginLink(token.range(module),patch.origin()));
            return owned(new PrintedSource(patch.text(),links),BASE);
        }
        private record DeclarationKey(DiagnosticRange range,boolean expression) {}
        Map<DeclarationKey,List<BindingRef>> indexDeclarations(Snapshot candidate) {
            var declarations=new HashMap<DeclarationKey,List<BindingRef>>();
            candidate.bindings.forEach((binding,value)->{
                Object node=candidate.node(value.declaration());
                var key=new DeclarationKey(combinedRange(candidate,bindingOrigin(candidate,node,binding)),node instanceof FunctionExpr);
                declarations.computeIfAbsent(key,k->new ArrayList<>()).add(binding);
            });
            return declarations;
        }
        Map<BindingRef,BindingRef> mapBindings(Snapshot owner,int occurrence,Set<BindingRef> bindings,
                Map<DeclarationKey,List<BindingRef>> declarations) {
            var mapping=new LinkedHashMap<BindingRef,BindingRef>();
            for(var binding:bindings) {
                Object declaration=owner.node(owner.binding(binding).declaration());
                DiagnosticRange oldRange=bindingOrigin(owner,declaration,binding);
                for(OriginLink link:outputs(occurrence,oldRange))
                    for(BindingRef next:declarations.getOrDefault(new DeclarationKey(link.output(),declaration instanceof FunctionExpr),List.of())) {
                        BindingRef previous=mapping.putIfAbsent(binding,next);
                        if(previous!=null&&!previous.equals(next))throw new IllegalArgumentException("Ambiguous cloned binding mapping");
                    }
            }
            return Map.copyOf(mapping);
        }
        DiagnosticRange bindingOrigin(Snapshot owner,Object declaration,BindingRef binding){
            if(!(declaration instanceof FunctionExpr))return SourcePrinter.namePatch(owner,declaration,owner.bindingName(binding)).origin().orElseThrow();
            String module=owner.ref(declaration).module(),text=owner.modules.get(module).source();
            int start=SourceSyntax.start(declaration,text),end=SourceSyntax.end(declaration,text);
            return SourceSyntax.originTokens(text,module).stream().filter(t->t.scalarLength()>0&&t.startScalarOffset()>=start&&t.endScalarOffset()<=end)
                .findFirst().map(t->SourcePrinter.origin(owner,module,t.startScalarOffset(),t.endScalarOffset())).orElseThrow();
        }
        boolean retargeted(Object node) {
            if(node instanceof MemberAccessExpr member&&member.object() instanceof IdentifierExpr id)
                return imports.containsKey(base.target(id));
            if(node instanceof QualifiedType type) {
                for(Reference reference:base.references)if(reference.occurrence().equals(base.ref(type))&&reference.kind()==ReferenceKind.IMPORT
                    &&reference.target().filter(imports::containsKey).isPresent())return true;
            }
            return false;
        }
        void verifyReferences(Snapshot candidate,Map<BindingRef,BindingRef> mapping,List<Map<BindingRef,BindingRef>> clones) {
            // Rechecking alone does not detect type-compatible capture. Verify each surviving bound token.
            var candidateReferences=new HashMap<String,NavigableMap<Integer,List<Reference>>>();
            var candidatePatches=new IdentityHashMap<Reference,SourcePrinter.Patch>();
            for(Reference next:candidate.references) {
                if(next.target().isEmpty()||next.kind()==ReferenceKind.CALL)continue;
                Object target=candidate.node(next.occurrence());if(target instanceof FunctionExpr)continue;
                var raw=SourcePrinter.bindingPatch(candidate,target,next.target().get(),candidate.bindingName(next.target().get()));
                var patch=new SourcePrinter.Patch(raw.start(),raw.end(),raw.text(),raw.origin().map(r->combinedRange(candidate,r)));
                candidatePatches.put(next,patch);
                patch.origin().ifPresent(range -> candidateReferences.computeIfAbsent(range.file(),k->new TreeMap<>())
                    .computeIfAbsent(range.startScalarOffset(),k->new ArrayList<>()).add(next));
            }
            for(int occurrence=BASE;occurrence<selections.size();occurrence++) {
                Selection selection=occurrence==BASE?null:selections.get(occurrence);
                Snapshot owner=selection==null?base:SourceAnalysis.snapshot(selection.replacement().source());
                var shorthandNodes=Collections.newSetFromMap(new IdentityHashMap<Object,Boolean>());
                for(Object node:owner.syntax.values()) if(node instanceof Property p&&p.key()==null
                    &&p.value() instanceof IdentifierExpr id&&p.name().equals(id.name())
                    &&owner.start(p)==owner.start(id)&&owner.end(p)==owner.end(id)) {
                    shorthandNodes.add(p);shorthandNodes.add(id);
                }
                for(Reference ref:owner.references) {
                if(ref.target().isEmpty()||ref.kind()==ReferenceKind.CALL)continue;
                Object n=owner.node(ref.occurrence());if(n instanceof FunctionExpr)continue;
                if(selection==null&&retargeted(n))continue;
                BindingRef expected=ref.target().get();
                BindingRef mapped=selection==null?mapping.get(expected):clones.get(occurrence).get(expected);
                if(selection!=null&&mapped==null)mapped=mapping.get(selection.replacement().rebindings().get(expected));
                SourcePrinter.Patch old=SourcePrinter.bindingPatch(owner,n,ref.target().get(),owner.bindingName(ref.target().get()));
                DiagnosticRange original=old.origin().orElseThrow();
                boolean shorthand=shorthandNodes.contains(n);
                boolean roleSurvived=false;
                List<OriginLink> links=outputs(occurrence,original);
                for(OriginLink link:links) {
                    if(mapped==null)throw new IllegalArgumentException("Surviving occurrence lost its binding: "+owner.bindingName(ref.target().get()));
                    boolean found=false;
                    var located=candidateReferences.getOrDefault(link.output().file(),Collections.emptyNavigableMap())
                        .subMap(link.output().startScalarOffset(),true,link.output().endScalarOffset(),true)
                        .values().stream().flatMap(Collection::stream).toList();
                    for(Reference next:located) {
                        if(next.target().isEmpty()||next.kind()==ReferenceKind.CALL)continue;
                        if(shorthand&&next.kind()!=ref.kind())continue;
                        Object target=candidate.node(next.occurrence());if(target instanceof FunctionExpr)continue;
                        var patch=candidatePatches.get(next);
                        boolean namespacePrefix=next.kind()==ReferenceKind.READ&&candidate.node(candidate.binding(next.target().get()).declaration()) instanceof ImportDeclaration;
                        if(namespacePrefix&&!(owner.node(owner.binding(ref.target().get()).declaration()) instanceof ImportDeclaration))continue;
                        if(patch.origin().filter(r->r.file().equals(link.output().file())&&r.startScalarOffset()>=link.output().startScalarOffset()
                            &&r.endScalarOffset()<=link.output().endScalarOffset()).isPresent()&&(ref.kind()==ReferenceKind.IMPORT||next.kind()!=ReferenceKind.IMPORT)) {
                            found=true;roleSurvived=true;
                            if(!next.target().get().equals(mapped))throw new IllegalArgumentException("Binding capture/collision after edit: "+owner.bindingName(ref.target().get())+" expected="+mapped+" actual="+next.target().get()+" kind="+next.kind());
                        }
                    }
                    if(!found&&!shorthand) {
                        // A qualified spelling has a separate namespace-prefix token. Its member token
                        // carries the same authored origin and is validated by the next link.
                        boolean qualifiedPrefix=located.stream().anyMatch(r->r.kind()==ReferenceKind.READ&&r.target().isPresent()
                            &&candidate.node(candidate.binding(r.target().get()).declaration()) instanceof ImportDeclaration
                            &&SourcePrinter.namePatch(candidate,candidate.node(r.occurrence()),candidate.bindingName(r.target().get())).origin()
                                .map(range->combinedRange(candidate,range)).filter(link.output()::equals).isPresent());
                        String emitted=candidate.modules.get(link.output().file()).source();
                        int tokenStart=SourceSyntax.charOffset(emitted,link.output().startScalarOffset());
                        int tokenEnd=SourceSyntax.charOffset(emitted,link.output().endScalarOffset());
                        if(emitted.substring(tokenStart,tokenEnd).equals("."))qualifiedPrefix=true;
                        if(!qualifiedPrefix)throw new IllegalArgumentException("Lost bound occurrence after edit: "+owner.bindingName(ref.target().get())+" token="+link.output());
                    }
                }
                if(shorthand&&!links.isEmpty()&&!roleSurvived)
                    throw new IllegalArgumentException("Lost shorthand binding role: "+owner.bindingName(ref.target().get()));
                }
            }
        }
    }
    private static DiagnosticRange combinedRange(Snapshot owner,DiagnosticRange range) {
        if(range.authoredRevision()==null)return range;
        var fragment=owner.fragmentOrigins;
        return owner.positions.get(fragment.module()).range(fragment.module(),fragment.start()+range.startScalarOffset(),
            fragment.start()+range.endScalarOffset());
    }
    private static PrintedSource concat(String module,List<PrintedSource> pieces) {
        String text=String.join("",pieces.stream().map(PrintedSource::source).toList());
        var links=new ArrayList<OriginLink>();int offset=0;
        var positions=new SourcePrinter.Positions(text);
        for(PrintedSource piece:pieces) {
            List<OriginLink> pieceOrigins=piece.origins().isEmpty()?SourceSyntax.tokens(piece.source(),module).stream()
                .filter(t->t.scalarLength()>0).map(t->new OriginLink(t.range(module),Optional.<DiagnosticRange>empty())).toList():piece.origins();
            for(OriginLink link:pieceOrigins) {
                int start=SourceSyntax.charOffset(piece.source(),link.output().startScalarOffset());
                int end=SourceSyntax.charOffset(piece.source(),link.output().endScalarOffset());
                links.add(new OriginLink(positions.range(module,offset+start,offset+end),link.input()));
            }
            offset+=piece.source().length();
        }
        return new PrintedSource(text,links);
    }
}
