package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record CallTarget(Dispatch dispatch, Set<BindingRef> candidates, Optional<String> intrinsicId, boolean complete) {
    public CallTarget {
        Objects.requireNonNull(dispatch, "dispatch");
        candidates = Set.copyOf(candidates);
        Objects.requireNonNull(intrinsicId, "intrinsicId");
    }
}
