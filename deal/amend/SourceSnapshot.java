package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Immutable analysis; handles are valid only for their exact revision and module. */
public interface SourceSnapshot {
    Revision revision();
    Map<String,SourceModule> modules();
    Map<NodeRef<?>,DiagnosticRange> nodes();
    <N> N node(NodeRef<N> ref);
    Binding binding(BindingRef ref);
    Type type(NodeRef<ExpressionNode> expression);
    List<CompilerDiagnostic> diagnostics();
    List<Reference> references();
    /** Checked validity, independent of dispatch completeness. */
    boolean valid(NodeRef<?> node);
    CallTarget resolvedCall(NodeRef<CallExpr> call);
}
