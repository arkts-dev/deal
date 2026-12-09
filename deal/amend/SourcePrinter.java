package deal.amend;

import deal.ast.*;
import deal.diagnostics.*;
import deal.lexer.Token;
import java.util.*;

/** Source spelling, never type inference. Checked syntax retains its authored token values. */
public final class SourcePrinter {
    private SourcePrinter() {}
    record Patch(int start,int end,String text,Optional<DiagnosticRange> origin) {}

    public static PrintedSource print(SourceSnapshot source,NodeRef<?> node,PrintContext context) {
        Snapshot snapshot=SourceAnalysis.snapshot(source);
        Object syntax=snapshot.node(node);
        if(syntax instanceof OptionalGuardExpr)throw new IllegalArgumentException("Optional guard requires its enclosing chain");
        context.names().forEach((binding,name)->{snapshot.binding(binding);spelling(name);});
        context.importSpecifiers().keySet().forEach(snapshot::binding);
        String text=snapshot.modules.get(node.module()).source();
        int start=snapshot.start(syntax),end=snapshot.end(syntax);
        List<Patch> patches=namePatches(snapshot,node.module(),context.names(),context.importSpecifiers());
        patches=patches.stream().filter(p->p.start()>=start&&p.end()<=end).toList();
        return render(snapshot,node.module(),start,end,patches);
    }

    public static PrintedSource print(ProgramNode syntax) {
        String text=syntax(syntax);
        var origins=new ArrayList<OriginLink>();
        for(Token t:SourceSyntax.tokens(text,""))if(t.scalarLength()>0)origins.add(new OriginLink(t.range(""),Optional.empty()));
        return new PrintedSource(text,origins);
    }

    static List<Patch> namePatches(Snapshot source,String module,Map<BindingRef,String> names,Map<BindingRef,String> imports) {
        var result=new TreeMap<Integer,Patch>();
        String text=source.modules.get(module).source();
        for(var entry:names.entrySet())
            for(Reference reference:source.bindingReferences.getOrDefault(entry.getKey(),List.of()))
                if(reference.kind()!=ReferenceKind.CALL&&reference.occurrence().module().equals(module)) {
                    Object node=source.node(reference.occurrence());
                    Patch patch=bindingPatch(source,node,entry.getKey(),entry.getValue());
                    result.put(patch.start(),patch);
                }
        // Shorthand has two independent roles at one token: the authored key
        // and the checked value binding. Render both roles together, once.
        for(var occurrence:source.nodes.keySet())if(occurrence.module().equals(module)
                &&source.node(occurrence) instanceof Property property
                &&property.key()==null&&property.value() instanceof IdentifierExpr value
                &&property.name().equals(value.name())
                &&source.start(property)==source.start(value)&&source.end(property)==source.end(value)) {
            BindingRef field=source.target(property),binding=source.target(value);
            String key=field==null?property.name():names.getOrDefault(field,property.name());
            String expression=binding==null?value.name():names.getOrDefault(binding,value.name());
            if(!key.equals(property.name())||!expression.equals(value.name())) {
                int start=source.start(property),end=source.end(property);
                result.put(start,new Patch(start,end,key.equals(expression)?key:key+": "+expression,
                    Optional.of(origin(source,module,start,end))));
            }
        }
        for(var entry:imports.entrySet()) {
            Object node=source.node(source.binding(entry.getKey()).declaration());
            if(!(node instanceof ImportDeclaration))throw new IllegalArgumentException("Not an import binding");
            if(!source.ref(node).module().equals(module))continue;
            for(Token token:source.tokens(module,SourceSyntax.span(node).startScalarOffset(),SourceSyntax.span(node).endScalarOffset()))
                if(token.endScalarOffset()<=SourceSyntax.span(node).endScalarOffset()&&token.type()==TokenType.STRING_LITERAL) {
                int a=SourceSyntax.charOffset(text,token.startScalarOffset()),b=SourceSyntax.charOffset(text,token.endScalarOffset());
                result.put(a,new Patch(a,b,quote(entry.getValue()),Optional.of(origin(source,module,a,b))));
            }
        }
        return List.copyOf(result.values());
    }
    static Patch bindingPatch(Snapshot source,Object node,BindingRef binding,String replacement) {
        if(node instanceof QualifiedType n && source.node(source.binding(binding).declaration()) instanceof ImportDeclaration) {
            String module=source.ref(node).module(),text=source.modules.get(module).source();
            for(Token token:source.tokens(module,n.span().startScalarOffset(),n.span().startScalarOffset())) {
                if(token.startScalarOffset()==n.span().startScalarOffset()) {
                    int start=SourceSyntax.charOffset(text,token.startScalarOffset()),end=SourceSyntax.charOffset(text,token.endScalarOffset());
                    return new Patch(start,end,replacement,Optional.of(origin(source,module,start,end)));
                }
            }
        }
        return namePatch(source,node,replacement);
    }
    static Patch namePatch(Snapshot source,Object node,String replacement) {
        String module=source.ref(node).module(),text=source.modules.get(module).source();
        String old=SourceSyntax.name(node);Token chosen=null;
        if(node instanceof LiteralExpr n&&n.value() instanceof LiteralValue.StringLiteral s)old=s.value();
        int start=SourceSyntax.start(node,text),end=SourceSyntax.end(node,text);
        if(node instanceof TryStatement n){start=SourceSyntax.charOffset(text,n.catchVarSpan().startScalarOffset());end=SourceSyntax.charOffset(text,n.catchVarSpan().endScalarOffset());}
        if(node instanceof MemberAccessExpr n)start=SourceSyntax.end(n.object(),text);
        if(node instanceof QualifiedType n)old=n.typeName();
        for(Token token:source.tokens(module,start,end)) {
            int a=SourceSyntax.charOffset(text,token.startScalarOffset()),b=SourceSyntax.charOffset(text,token.endScalarOffset());
            if(a<start||b>end)continue;
            if(token.lexeme().equals(old)||node instanceof LiteralExpr && token.type()==TokenType.STRING_LITERAL
                ||node instanceof Property && token.type()==TokenType.STRING_LITERAL
                ||node instanceof ClassField && token.type()==TokenType.STRING_LITERAL) {
                chosen=token;break;
            }
        }
        if(chosen==null) {
            // The outer lexer represents a template as one token; nested parser spans
            // already identify its exact interpolation syntax. Lex only that slice.
            String slice=text.substring(start,end);
            for(Token token:SourceSyntax.tokens(slice,module))if(token.lexeme().equals(old)||token.type()==TokenType.STRING_LITERAL&&node instanceof LiteralExpr) {
                int a=start+SourceSyntax.charOffset(slice,token.startScalarOffset()),b=start+SourceSyntax.charOffset(slice,token.endScalarOffset());
                String spelling=token.type()==TokenType.STRING_LITERAL?quote(replacement):replacement;
                return new Patch(a,b,spelling,Optional.of(origin(source,module,a,b)));
            }
            throw new IllegalArgumentException("No binding token at "+SourceSyntax.span(node));
        }
        String spelling=chosen.type()==TokenType.STRING_LITERAL?quote(replacement):replacement;
        int a=SourceSyntax.charOffset(text,chosen.startScalarOffset()),b=SourceSyntax.charOffset(text,chosen.endScalarOffset());
        return new Patch(a,b,spelling,Optional.of(origin(source,module,a,b)));
    }
    static DiagnosticRange origin(Snapshot source,String module,int start,int end) {
        var f=source.fragmentOrigins;
        if(f!=null&&f.module().equals(module)&&start>=f.start()&&end<=f.end())
            return source.authoredRange(source.positions.get(module).range(module,start,end)).orElseThrow();
        return source.positions.get(module).range(module,start,end);
    }
    static PrintedSource render(Snapshot snapshot,String module,int start,int end,List<Patch> patches) {
        String original=snapshot.modules.get(module).source();
        var sorted=new ArrayList<>(patches);sorted.sort(Comparator.comparingInt(Patch::start));
        StringBuilder out=new StringBuilder();
        // Mapping per emitted code unit, then reduced to exact output tokens.
        var mapping=new ArrayList<Optional<DiagnosticRange>>();int cursor=start;
        for(Patch patch:sorted) {
            if(patch.start()<cursor||patch.end()<patch.start()||patch.end()>end)throw new IllegalArgumentException("Overlapping source edits");
            appendOriginal(snapshot,module,original,cursor,patch.start(),out,mapping);
            out.append(patch.text());for(int i=0;i<patch.text().length();i++)mapping.add(patch.origin());cursor=patch.end();
        }
        appendOriginal(snapshot,module,original,cursor,end,out,mapping);
        String result=out.toString();var origins=new ArrayList<OriginLink>();
        Positions positions=new Positions(result);
        for(Token token:SourceSyntax.originTokens(result,module))if(token.scalarLength()>0) {
            int a=SourceSyntax.charOffset(result,token.startScalarOffset()),b=SourceSyntax.charOffset(result,token.endScalarOffset());
            Optional<DiagnosticRange> origin=mapping.get(a);
            if(origin.isPresent()) {
                DiagnosticRange first=origin.get(),last=mapping.get(b-1).orElse(first);
                if(first.file().equals(last.file())&&Objects.equals(first.authoredRevision(),last.authoredRevision()))origin=Optional.of(new DiagnosticRange(first.file(),first.startLine(),first.startColumn(),
                    last.endLine(),last.endColumn(),first.startScalarOffset(),last.endScalarOffset(),
                    last.endScalarOffset()-first.startScalarOffset(),RangeOrigin.SOURCE,first.authoredRevision()));
                else origin=Optional.empty();
            }
            origins.add(new OriginLink(positions.range(module,a,b),origin));
        }
        return new PrintedSource(result,origins);
    }
    private static void appendOriginal(Snapshot source,String module,String text,int start,int end,StringBuilder out,List<Optional<DiagnosticRange>> map) {
        out.append(text,start,end);
        for(int i=start;i<end;i++) {
            map.add(Optional.of(origin(source,module,i,i+1)));
        }
    }
    static DiagnosticRange range(String file,String source,int start,int end) {
        return new Positions(source).range(file,start,end);
    }
    /** One cursor traversal per source; token mapping must not rescan every prefix. */
    static final class Positions {
        final int[] lines,columns;
        Positions(String text){
            lines=new int[text.length()+1];columns=new int[text.length()+1];
            var cursor=new deal.source.ScalarSourceCursor(text);
            while(!cursor.atEnd()){
                int start=cursor.index();lines[start]=cursor.line();columns[start]=cursor.column();cursor.advance();
                if(cursor.index()==start+2){
                    // A coordinate between a surrogate pair follows the cursor's lone-unit recovery.
                    var prefix=new deal.source.ScalarSourceCursor(text.substring(start,start+1));prefix.advance();
                    lines[start+1]=lines[start];columns[start+1]=columns[start]+prefix.column()-1;
                }
            }
            lines[text.length()]=cursor.line();columns[text.length()]=cursor.column();
        }
        DiagnosticRange range(String file,int start,int end){
            return new DiagnosticRange(file,lines[start],columns[start],lines[end],columns[end],start,end,end-start,RangeOrigin.SOURCE);
        }
    }
    private static void spelling(String name) {
        String[] parts=name.split("\\.",-1);
        for(String part:parts)identifier(part);
    }
    static void identifier(String name) {
        var lex=new deal.lexer.Lexer(name,"").tokenize();
        Set<TokenType> contextual=Set.of(TokenType.IDENTIFIER,TokenType.ASYNC,TokenType.AS,TokenType.FROM,TokenType.OF);
        if(!lex.diagnostics().isEmpty()||lex.tokens().size()!=2||!contextual.contains(lex.tokens().get(0).type())
            ||!lex.tokens().get(0).lexeme().equals(name)||name.indexOf('$')>=0)
            throw new IllegalArgumentException("Invalid identifier: "+name);
    }
    static String quote(String text) {
        StringBuilder out=new StringBuilder("\"");
        for(int i=0;i<text.length();i++) {char c=text.charAt(i);
            switch(c){case '"'->out.append("\\\"");case '\\'->out.append("\\\\");case '\n'->out.append("\\n");
                case '\r'->out.append("\\r");case '\t'->out.append("\\t");default->{
                    if(c<32||Character.isSurrogate(c)||c=='\u2028'||c=='\u2029')out.append(String.format(Locale.ROOT,"\\u%04x",(int)c));else out.append(c);
                }}
        }return out.append('"').toString();
    }
    private static String chain(ExpressionNode n) {
        if(n instanceof OptionalGuardExpr g)return chain(g.value());
        if(n instanceof IdentifierExpr||n instanceof MemberAccessExpr||n instanceof IndexExpr||n instanceof CallExpr)return syntax(n);
        return "("+syntax(n)+")";
    }
    private static String operator(BinaryOp op) {
        return switch(op) {
            case ADD->"+"; case SUB->"-"; case MUL->"*"; case DIV->"/"; case REM->"%";
            case POW->"**"; case EQ->"==="; case NEQ->"!=="; case LT->"<"; case LTE->"<=";
            case GT->">"; case GTE->">="; case AND->"&&"; case OR->"||"; case COALESCE->"??";
        };
    }
    private static String operator(UnaryOp op) {
        return switch(op) { case NOT->"!"; case NEG->"-"; case TYPEOF->"typeof"; };
    }
    private static String joined(List<?> nodes,String separator){return String.join(separator,nodes.stream().map(SourcePrinter::syntax).toList());}
    static String syntax(Object node) {
        if(node==null)return "";
        return switch(node) {
            case ProgramNode n -> joined(n.statements(),"\n");
            case Block n -> "{\n"+joined(n.statements(),"\n")+"\n}";
            case ImportDeclaration n -> "import * as "+n.alias()+" from "+quote(n.modulePath())+";";
            case ExportDeclaration n -> "export "+syntax(n.declaration());
            case ClassDeclaration n -> "class "+n.name()+" {\n"+joined(n.fields(),"\n")+"\n}";
            case ClassField n -> (n.readonly()?"readonly ":"")+n.name()+(n.optional()?"?":"")+": "+syntax(n.type())+";";
            case Parameter n -> n.name()+(n.type()==null?"":": "+syntax(n.type()));
            case FunctionTypeParam n -> n.name()+": "+syntax(n.type());
            case FunctionDeclaration n -> (n.isAsync()&&!n.isExternal()?"async ":"")+"function "+n.name()+"("+joined(n.params(),", ")+"): "+(n.isAsync()?"Promise<":"")+syntax(n.returnType())+(n.isAsync()?">":"")+(n.isExternal()?";":" "+syntax(n.body()));
            case FunctionExpr n -> {
                String head=(n.isAsync()?"async ":"")+"("+joined(n.params(),", ")+"): "+(n.isAsync()?"Promise<":"")+syntax(n.returnType())+(n.isAsync()?">":"")+" => ";
                if(n.expressionBody()&&n.body().statements().size()==1&&n.body().statements().get(0) instanceof ReturnStatement r&&r.expr().isPresent())yield "("+head+"("+syntax(r.expr().get())+"))";
                yield "("+head+syntax(n.body())+")";
            }
            case VariableDeclaration n -> (n.isConst()?"const ":"let ")+n.name()+n.typeAnnotation().map(t->": "+syntax(t)).orElse("")+(n.initializer()==null?"":" = "+syntax(n.initializer()))+";";
            case ExpressionStatement n -> syntax(n.expr())+";";
            case ReturnStatement n -> "return"+n.expr().map(e->" "+syntax(e)).orElse("")+";";
            case ThrowStatement n -> "throw "+syntax(n.expr())+";";
            case DeleteStatement n -> "delete "+syntax(n.target())+";";
            case BreakStatement ignored -> "break;";
            case ContinueStatement ignored -> "continue;";
            case IfStatement n -> "if ("+syntax(n.condition())+") "+syntax(n.thenBlock())+n.elseBranch().map(b->" else "+(b instanceof Either.Left<IfStatement,Block> l?syntax(l.value()):syntax(((Either.Right<IfStatement,Block>)b).value()))).orElse("");
            case WhileStatement n -> "while ("+syntax(n.condition())+") "+syntax(n.body());
            case ForStatement n -> {
                String initializer=syntax(n.initializer());
                if(initializer.endsWith(";"))initializer=initializer.substring(0,initializer.length()-1);
                yield "for ("+initializer+"; "+syntax(n.condition())+"; "+syntax(n.update())+") "+syntax(n.body());
            }
            case ForOfStatement n -> "for ("+(n.isConst()?"const ":"let ")+n.varName()+" of "+syntax(n.iterable())+") "+syntax(n.body());
            case TryStatement n -> "try "+syntax(n.tryBlock())+" catch ("+n.catchVar()+") "+syntax(n.catchBlock());
            case NamedType n -> n.name();
            case QualifiedType n -> n.moduleName()+"."+n.typeName();
            case ArrayType n -> (n.readonly()?"readonly ":"")+"("+syntax(n.elementType())+")[]";
            case NullableType n -> "("+syntax(n.innerType())+") | "+(n.undefinedMember()?"undefined":"null");
            case FunctionType n -> "("+joined(n.params(),", ")+") => "+(n.isAsync()?"Promise<":"")+syntax(n.returnType())+(n.isAsync()?">":"");
            case IdentifierExpr n -> n.name();
            case LiteralExpr n -> switch(n.value()) {
                case LiteralValue.StringLiteral v -> quote(v.value());
                case LiteralValue.NumberLiteral v -> Double.isNaN(v.value())?"(0 / 0)":v.value()==Double.POSITIVE_INFINITY?"(1 / 0)":v.value()==Double.NEGATIVE_INFINITY?"(-1 / 0)":Double.toString(v.value());
                case LiteralValue.BooleanLiteral v -> Boolean.toString(v.value());
                case LiteralValue.NullLiteral ignored -> "null";
            };
            case MemberAccessExpr n -> chain(n.object())+(n.object() instanceof OptionalGuardExpr?"?.":".")+n.field();
            case IndexExpr n -> chain(n.array())+(n.array() instanceof OptionalGuardExpr?"?.[":"[")+syntax(n.index())+"]";
            case CallExpr n -> chain(n.callee())+(n.callee() instanceof OptionalGuardExpr?"?.(":"(")+joined(n.args(),", ")+")";
            case BinaryExpr n -> "("+syntax(n.left())+" "+operator(n.op())+" "+syntax(n.right())+")";
            case UnaryExpr n -> "("+operator(n.op())+" "+syntax(n.expr())+")";
            case AssignmentExpr n -> n.operator().update()?"("+(n.operator().postfix()?syntax(n.target())+n.operator().text():n.operator().text()+syntax(n.target()))+")":"("+syntax(n.target())+" "+n.operator().text()+" "+syntax(n.value())+")";
            case ConditionalExpr n -> "("+syntax(n.condition())+" ? "+syntax(n.consequent())+" : "+syntax(n.alternate())+")";
            case AssertionExpr n -> "("+syntax(n.value())+" as "+syntax(n.target())+")";
            case InstanceofExpr n -> "("+syntax(n.value())+" instanceof "+syntax(n.target())+")";
            case OptionalGuardExpr n -> syntax(n.value());
            case OptionalChainExpr n -> syntax(n.expression());
            case HasExpr n -> "Object.hasOwn("+syntax(n.object())+", "+syntax(n.key())+")";
            case ArrayLiteralExpr n -> "["+joined(n.elements(),", ")+"]";
            case ObjectLiteralExpr n -> "({"+joined(n.properties(),", ")+"})";
            case Property n -> (n.key()!=null?"["+syntax(n.key())+"]":quote(n.name()))+": "+syntax(n.value());
            case AwaitExpression n -> "(await "+syntax(n.callee())+")";
            case TemplateLiteralExpr n -> {
                StringBuilder out=new StringBuilder("`");
                for(int i=0;i<n.parts().size();i++) {
                    if(i%2==1)out.append("${").append(syntax(n.parts().get(i))).append('}');
                    else {String value=((LiteralValue.StringLiteral)((LiteralExpr)n.parts().get(i)).value()).value();
                        String quoted=quote(value);out.append(quoted.substring(1,quoted.length()-1).replace("`","\\`").replace("${","\\${"));}
                }yield out.append('`').toString();
            }
            default -> throw new IllegalArgumentException("Unsupported syntax: "+node.getClass());
        };
    }
}
