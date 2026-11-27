package deal.ast;

/** C-style loop; null header positions are omitted. Initializer is a declaration or expression statement. */
public record ForStatement(Span span, StatementNode initializer, ExpressionNode condition,
                           ExpressionNode update, Block body) implements StatementNode {}
