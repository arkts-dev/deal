package deal.parser;

import deal.ast.ProgramNode;
import deal.diagnostics.CompilerDiagnostic;

import java.util.List;

/**
 * Result of parsing: a {@link ProgramNode} AST and a list of ranged
 * {@link CompilerDiagnostic}s.
 */
public record ParseResult(ProgramNode program, List<CompilerDiagnostic> diagnostics,
                          java.util.Map<deal.ast.ExpressionNode,deal.ast.Span> expressionEnvelopes) {

    public ParseResult(ProgramNode program, List<CompilerDiagnostic> diagnostics) {
        this(program, diagnostics, java.util.Map.of());
    }

    public ParseResult {
        if (program == null) throw new IllegalArgumentException("program must not be null");
        if (diagnostics == null) throw new IllegalArgumentException("diagnostics must not be null");
        expressionEnvelopes = java.util.Collections.unmodifiableMap(new java.util.IdentityHashMap<>(expressionEnvelopes));
    }

    public boolean hasErrors() {
        return diagnostics.stream().anyMatch(d -> "error".equals(d.severity()));
    }
}
