package deal.amend;

import deal.ast.*;
import deal.lexer.Lexer;
import deal.lexer.Token;
import java.lang.reflect.InvocationTargetException;
import java.util.*;
import java.util.function.Consumer;

/** Record traversal only; name/type decisions come from the checked frontend. */
final class SourceSyntax {
    private SourceSyntax() {}

    static boolean isNode(Object value) {
        return value instanceof ProgramNode || value instanceof StatementNode
            || value instanceof ExpressionNode || value instanceof TypeNode
            || value instanceof ClassField || value instanceof Parameter
            || value instanceof Property || value instanceof FunctionTypeParam;
    }

    private static final ClassValue<java.lang.reflect.Method> SPANS=new ClassValue<>() {
        @Override protected java.lang.reflect.Method computeValue(Class<?> type) {
            try{return type.getMethod("span");}
            catch(NoSuchMethodException error){throw new IllegalArgumentException("Not syntax",error);}
        }
    };
    private static final ClassValue<List<java.lang.reflect.Method>> CHILDREN=new ClassValue<>() {
        @Override protected List<java.lang.reflect.Method> computeValue(Class<?> type) {
            return Arrays.stream(type.getRecordComponents()).filter(c->!c.getName().equals("span"))
                .map(java.lang.reflect.RecordComponent::getAccessor).toList();
        }
    };
    static Span span(Object node) {
        try { return (Span) SPANS.get(node.getClass()).invoke(node); }
        catch (ReflectiveOperationException e) { throw new IllegalArgumentException("Not syntax", e); }
    }

    static List<Object> children(Object node) {
        var result = new ArrayList<Object>();
        components(node, value -> collect(value, result));
        return List.copyOf(result);
    }

    private static void collect(Object value, List<Object> into) {
        if (isNode(value)) into.add(value);
        else if (value instanceof List<?> list) list.forEach(v -> collect(v, into));
        else if (value instanceof Optional<?> option) option.ifPresent(v -> collect(v, into));
        else if (value instanceof Either.Left<?,?> left) collect(left.value(), into);
        else if (value instanceof Either.Right<?,?> right) collect(right.value(), into);
    }

    private static void components(Object node, Consumer<Object> visit) {
        try {
            for (var accessor : CHILDREN.get(node.getClass()))visit.accept(accessor.invoke(node));
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }

    static void walk(Object node, Consumer<Object> visit) {
        visit.accept(node);
        children(node).forEach(child -> walk(child, visit));
    }

    /** Freeze all collection-bearing AST records without changing node identities within this copy. */
    static Object freeze(Object value) { return freeze(value, new IdentityHashMap<>()); }

    static Object freeze(Object value, IdentityHashMap<Object,Object> copies) {
        if (value == null) return null;
        if (value instanceof List<?> list) return list.stream().map(v -> freeze(v, copies)).toList();
        if (value instanceof Optional<?> option) return option.map(v -> freeze(v, copies));
        if (value instanceof Either.Left<?,?> left) return new Either.Left<>(freeze(left.value(), copies));
        if (value instanceof Either.Right<?,?> right) return new Either.Right<>(freeze(right.value(), copies));
        if (!isNode(value)) return value;
        try {
            var parts = value.getClass().getRecordComponents();
            var args = new Object[parts.length];
            var types = new Class<?>[parts.length];
            for (int i = 0; i < parts.length; i++) {
                types[i] = parts[i].getType();
                args[i] = freeze(parts[i].getAccessor().invoke(value), copies);
            }
            Object copy = value.getClass().getConstructor(types).newInstance(args);
            copies.put(value, copy);
            return copy;
        } catch (InvocationTargetException e) { throw new IllegalStateException(e.getCause()); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }

    static int start(Object node, String text) { return charOffset(text, span(node).startScalarOffset()); }
    static int end(Object node, String text) { return charOffset(text, span(node).endScalarOffset()); }
    static int charOffset(String text, int scalar) {
        if (scalar < 0) throw new IllegalArgumentException("Syntax has no source coordinates");
        if(scalar>text.length())throw new IllegalArgumentException("Source offset out of bounds");
        return scalar;
    }
    static List<Token> tokens(String text, String module) { return new Lexer(text, module).tokenize().tokens(); }
    static List<Token> originTokens(String text,String module) {
        List<Token> outer=tokens(text,module);
        if(outer.stream().noneMatch(t->t.type()==TokenType.TEMPLATE_LITERAL))return outer;
        var result=new ArrayList<>(outer);
        var positions=new SourcePrinter.Positions(text);
        ProgramNode program=new deal.parser.Parser(outer,module).parse().program();
        walk(program,node->{if(node instanceof TemplateLiteralExpr template) {
            for(int i=1;i<template.parts().size();i+=2) {
                ExpressionNode expression=template.parts().get(i);
                int start=start(expression,text),end=end(expression,text);
                String slice=text.substring(start,end);int delta=start;
                for(Token token:tokens(slice,module))if(token.scalarLength()>0) {
                    int a=start+charOffset(slice,token.startScalarOffset()),b=start+charOffset(slice,token.endScalarOffset());
                    var range=positions.range(module,a,b);
                    result.add(new Token(token.type(),token.lexeme(),range.startLine(),range.startColumn(),b-a,
                        delta+token.startScalarOffset(),token.scalarLength()));
                }
            }
        }});
        result.sort(Comparator.comparingInt(Token::startScalarOffset).thenComparingInt(Token::scalarLength));
        return List.copyOf(result);
    }
    static String name(Object node) {
        return switch (node) {
            case FunctionDeclaration n -> n.name();
            case ClassDeclaration n -> n.name();
            case ClassField n -> n.name();
            case Parameter n -> n.name();
            case VariableDeclaration n -> n.name();
            case ImportDeclaration n -> n.alias();
            case ForOfStatement n -> n.varName();
            case TryStatement n -> n.catchVar();
            case IdentifierExpr n -> n.name();
            case MemberAccessExpr n -> n.field();
            case NamedType n -> n.name();
            case QualifiedType n -> n.typeName();
            case Property n -> n.staticName();
            default -> null;
        };
    }
}
