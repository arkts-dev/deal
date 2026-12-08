package deal.amend;

import deal.ast.*;
import deal.diagnostics.*;
import java.util.*;

/** Atomic, identity-addressed edits; checking and binding preservation gate publication. */
public final class SourceTransform {
    private SourceTransform() {}
    private record Change(int start,int end,PrintedSource value) {}
    private record Provenance(OriginLink link,Snapshot owner) {}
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
        final Map<BindingRef,Snapshot> bindingSources=new LinkedHashMap<>();
        final Map<BindingRef,BindingRef> rebindings=new LinkedHashMap<>();
        final Set<NodeRef<?>> removed=new HashSet<>();
        final IdentityHashMap<PrintedSource,List<Provenance>> provenance=new IdentityHashMap<>();
        final List<Provenance> outputProvenance=new ArrayList<>();
        final IdentityHashMap<Snapshot,Map<DiagnosticRange,List<OriginLink>>> originIndex=new IdentityHashMap<>();
        List<OriginLink> outputs(Snapshot owner,DiagnosticRange origin) {
            if(owner==base&&!changes.containsKey(origin.file()))return List.of(new OriginLink(origin,Optional.of(origin)));
            return originIndex.getOrDefault(owner,Map.of()).getOrDefault(origin,List.of());
        }
        PrintedSource owned(PrintedSource printed,Snapshot owner){
            provenance.put(printed,printed.origins().stream().map(o->new Provenance(o,owner)).toList());return printed;
        }
        PrintedSource combine(String module,List<PrintedSource> pieces){
            PrintedSource printed=concat(module,pieces);var entries=new ArrayList<Provenance>();int offset=0;
            var positions=new SourcePrinter.Positions(printed.source());
            for(PrintedSource piece:pieces){
                for(Provenance entry:provenance.getOrDefault(piece,List.of())) {
                    var link=entry.link();int a=SourceSyntax.charOffset(piece.source(),link.output().startScalarOffset());
                    int b=SourceSyntax.charOffset(piece.source(),link.output().endScalarOffset());
                    entries.add(new Provenance(new OriginLink(positions.range(module,offset+a,offset+b),link.input()),entry.owner()));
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
                    case SourceEdit.Remove e -> replace(e.target(),new PrintedSource("",List.of()));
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
            for(var entry:changes.entrySet()) {
                String module=entry.getKey(),text=base.modules.get(module).source();
                List<Change> list=entry.getValue();list.sort(Comparator.comparingInt(Change::start));
                var pieces=new ArrayList<PrintedSource>();int cursor=0;
                for(Change change:list) {
                    if(change.start()<cursor ||change.end()<change.start())throw new IllegalArgumentException("Overlapping source edits");
                    pieces.add(owned(SourcePrinter.render(base,module,cursor,change.start(),List.of()),base));pieces.add(change.value());cursor=change.end();
                }
                pieces.add(owned(SourcePrinter.render(base,module,cursor,text.length(),List.of()),base));
                PrintedSource printed=combine(module,pieces);sources.put(module,printed.source());origins.addAll(printed.origins());
                outputProvenance.addAll(provenance.getOrDefault(printed,List.of()));
            }
            Snapshot candidate=(Snapshot)SourceAnalysis.recheck(sources,base);
            if(candidate.diagnostics().stream().anyMatch(d->d.severity().equals("error")))
                return new TransformResult(false,base,Map.of(),candidate.diagnostics().stream()
                    .map(d->d.occurrence()==null?d:d.withOccurrence(d.occurrence().withSnapshotKind(
                        DiagnosticOccurrence.SnapshotKind.REJECTED_CANDIDATE))).toList(),origins);
            for(Provenance entry:outputProvenance) entry.link().input().ifPresent(input ->
                originIndex.computeIfAbsent(entry.owner(),k->new HashMap<>())
                    .computeIfAbsent(input,k->new ArrayList<>()).add(entry.link()));
            Map<BindingRef,BindingRef> mapping=mapBindings(candidate);
            verifyReferences(candidate,mapping);
            return new TransformResult(true,candidate,mapping,candidate.diagnostics(),origins);
        }
        void select(Replacement<?> replacement) {
            Snapshot source=SourceAnalysis.snapshot(replacement.source());Object root=source.node(replacement.node());
            var locals=new LinkedHashSet<BindingRef>();
            SourceSyntax.walk(root,node->{BindingRef b=source.declarations.get(node);if(b!=null)locals.add(b);});
            for(BindingRef b:locals) {
                if(bindingSources.putIfAbsent(b,source)!=null&&source!=base)throw new IllegalArgumentException("Ambiguous duplicated declaration identity");
            }
            selections.add(new Selection(replacement,Set.copyOf(locals)));
        }
        void validateRebindings(Selection selection) {
            var replacement=selection.replacement();Snapshot source=SourceAnalysis.snapshot(replacement.source());
            for(var entry:replacement.rebindings().entrySet()) {
                source.binding(entry.getKey());Snapshot target=bindingSources.get(entry.getValue());
                if(target==null)throw new IllegalArgumentException("Rebinding target is neither base nor inserted declaration");
                target.binding(entry.getValue());
                BindingRef previous=rebindings.putIfAbsent(entry.getKey(),entry.getValue());
                if(previous!=null&&!previous.equals(entry.getValue()))throw new IllegalArgumentException("Inconsistent rebinding");
            }
            Object root=source.node(replacement.node());
            SourceSyntax.walk(root,node->{BindingRef target=source.target(node);
                if(target!=null&&!selection.locals().contains(target)&&!replacement.rebindings().containsKey(target))
                    throw new IllegalArgumentException("Unmapped free binding: "+source.bindingName(target));
            });
        }
        PrintedSource render(Replacement<?> replacement,String destination) {
            Snapshot source=SourceAnalysis.snapshot(replacement.source());var spellings=new LinkedHashMap<BindingRef,String>();
            for(var entry:replacement.rebindings().entrySet()) {
                BindingRef target=entry.getValue();Snapshot owner=bindingSources.get(target);
                String spelling=names.getOrDefault(target,owner.bindingName(target));
                if(!target.module().equals(destination)) {
                    SymbolSpelling qualified=qualified(destination,target,owner,spelling);
                    spelling=qualified.text();
                }
                spellings.put(entry.getKey(),spelling);
            }
            // A clone from base still observes the transaction's explicit renames.
            for(var entry:names.entrySet())if(source.bindings.containsKey(entry.getKey()))spellings.put(entry.getKey(),entry.getValue());
            PrintedSource printed=owned(SourcePrinter.print(source,replacement.node(),new PrintContext(spellings,Map.of())),source);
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
        void replace(NodeRef<?> target,PrintedSource value) {
            Object node=base.node(target);String text=base.modules.get(target.module()).source();
            int start=base.start(node),end=base.end(node);
            changes.computeIfAbsent(target.module(),k->new ArrayList<>()).add(new Change(start,end,value));
            removed.add(target);
        }
        void insert(NodeRef<?> container,List<?> children,int index,List<PrintedSource> nodes) {
            if(index<0||index>children.size())throw new IllegalArgumentException("Invalid base-relative insertion index");
            String text=base.modules.get(container.module()).source();Object parent=base.node(container);
            int position=index<children.size()?SourceSyntax.start(children.get(index),text):parent instanceof ProgramNode?text.length():SourceSyntax.end(parent,text)-1;
            var pieces=new ArrayList<PrintedSource>();
            pieces.add(new PrintedSource("\n",List.of()));
            nodes.forEach(n->{pieces.add(n);pieces.add(new PrintedSource("\n",List.of()));});
            changes.computeIfAbsent(container.module(),k->new ArrayList<>()).add(new Change(position,position,combine(container.module(),pieces)));
        }
        PrintedSource tokenPatch(String module,SourcePrinter.Patch patch) {
            var links=new ArrayList<OriginLink>();
            for(var token:SourceSyntax.tokens(patch.text(),module))if(token.scalarLength()>0)links.add(new OriginLink(token.range(module),patch.origin()));
            return owned(new PrintedSource(patch.text(),links),base);
        }
        private record DeclarationKey(DiagnosticRange range,boolean expression) {}
        Map<BindingRef,BindingRef> mapBindings(Snapshot candidate) {
            var mapping=new LinkedHashMap<BindingRef,BindingRef>();
            var declarations=new HashMap<DeclarationKey,List<BindingRef>>();
            candidate.bindings.forEach((binding,value)->{
                Object node=candidate.node(value.declaration());
                var key=new DeclarationKey(bindingOrigin(candidate,node,binding),node instanceof FunctionExpr);
                declarations.computeIfAbsent(key,k->new ArrayList<>()).add(binding);
            });
            for(var entry:bindingSources.entrySet()) {
                Snapshot owner=entry.getValue();Object declaration=owner.node(owner.binding(entry.getKey()).declaration());
                DiagnosticRange oldRange=bindingOrigin(owner,declaration,entry.getKey());
                if(owner==base && !changes.containsKey(owner.ref(declaration).module())) {
                    var unchanged=declarations.getOrDefault(new DeclarationKey(oldRange,declaration instanceof FunctionExpr),List.of());
                    if(unchanged.size()==1)mapping.put(entry.getKey(),unchanged.getFirst());
                    continue;
                }
                for(OriginLink link:outputs(owner,oldRange))
                    for(BindingRef next:declarations.getOrDefault(new DeclarationKey(link.output(),declaration instanceof FunctionExpr),List.of())) {
                        BindingRef previous=mapping.putIfAbsent(entry.getKey(),next);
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
        void verifyReferences(Snapshot candidate,Map<BindingRef,BindingRef> mapping) {
            // Rechecking alone does not detect type-compatible capture. Verify each surviving bound token.
            var owners=new LinkedHashSet<Snapshot>();owners.add(base);
            selections.forEach(s->owners.add(SourceAnalysis.snapshot(s.replacement().source())));
            var candidateReferences=new HashMap<String,NavigableMap<Integer,List<Reference>>>();
            var candidatePatches=new IdentityHashMap<Reference,SourcePrinter.Patch>();
            for(Reference next:candidate.references) {
                if(next.target().isEmpty()||next.kind()==ReferenceKind.CALL)continue;
                Object target=candidate.node(next.occurrence());if(target instanceof FunctionExpr)continue;
                var patch=SourcePrinter.bindingPatch(candidate,target,next.target().get(),candidate.bindingName(next.target().get()));
                candidatePatches.put(next,patch);
                patch.origin().ifPresent(range -> candidateReferences.computeIfAbsent(range.file(),k->new TreeMap<>())
                    .computeIfAbsent(range.startScalarOffset(),k->new ArrayList<>()).add(next));
            }
            for(Snapshot owner:owners)for(Reference ref:owner.references) {
                if(ref.target().isEmpty()||ref.kind()==ReferenceKind.CALL)continue;
                Object n=owner.node(ref.occurrence());if(n instanceof FunctionExpr)continue;
                if(owner==base&&retargeted(n))continue;
                BindingRef expected=ref.target().get();expected=rebindings.getOrDefault(expected,expected);
                BindingRef mapped=mapping.get(expected);
                SourcePrinter.Patch old=SourcePrinter.bindingPatch(owner,n,ref.target().get(),owner.bindingName(ref.target().get()));
                DiagnosticRange original=old.origin().orElseThrow();
                boolean shorthand=owner.nodes.keySet().stream().map(owner::node).anyMatch(node->node instanceof Property p
                    &&p.key()==null&&p.value() instanceof IdentifierExpr id&&p.name().equals(id.name())
                    &&owner.start(p)==owner.start(n)&&owner.end(p)==owner.end(n));
                boolean roleSurvived=false;
                List<OriginLink> links=outputs(owner,original);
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
                            &&SourcePrinter.namePatch(candidate,candidate.node(r.occurrence()),candidate.bindingName(r.target().get())).origin().filter(link.output()::equals).isPresent());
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
