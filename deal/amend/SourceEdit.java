package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

public sealed interface SourceEdit {
    record Rename(BindingRef target, String name) implements SourceEdit {}
    record RetargetImport(BindingRef target, String module) implements SourceEdit {}
    record Expression(NodeRef<ExpressionNode> target, Replacement<ExpressionNode> value) implements SourceEdit {}
    record Statement(NodeRef<StatementNode> target, Replacement<StatementNode> value) implements SourceEdit {}
    record Annotation(NodeRef<TypeNode> target, Replacement<TypeNode> value) implements SourceEdit {}
    record InsertStatements(NodeRef<?> container, int index, List<Replacement<StatementNode>> nodes) implements SourceEdit {
        public InsertStatements { nodes = List.copyOf(nodes); }
    }
    record InsertFields(NodeRef<ClassDeclaration> container, int index, List<Replacement<ClassField>> fields) implements SourceEdit {
        public InsertFields { fields = List.copyOf(fields); }
    }
    record Remove(NodeRef<?> target) implements SourceEdit {}
}
