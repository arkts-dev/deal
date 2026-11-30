package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record Replacement<N>(SourceSnapshot source, NodeRef<N> node, Map<BindingRef,BindingRef> rebindings) {
    public Replacement {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(node, "node");
        rebindings = Map.copyOf(rebindings);
    }
}
