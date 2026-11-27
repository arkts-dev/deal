package deal.ast;

import java.util.Optional;

/** let/const declaration; null initializer denotes an annotated, unassigned let. */
public record VariableDeclaration(
    Span span,
    String name,
    Optional<TypeNode> typeAnnotation,
    ExpressionNode initializer,
    boolean isConst
) implements StatementNode {
    public VariableDeclaration(Span span, String name, Optional<TypeNode> typeAnnotation,
                               ExpressionNode initializer) {
        this(span, name, typeAnnotation, initializer, false);
    }
}
