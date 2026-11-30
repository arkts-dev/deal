package deal.amend;
import deal.ast.CallExpr;
import java.util.List;
public sealed interface HeapRoot {
    record Binding(BindingRef binding) implements HeapRoot {}
    record Allocation(NodeRef<?> site, List<NodeRef<CallExpr>> context) implements HeapRoot {
        public Allocation { context = List.copyOf(context); }
    }
}
