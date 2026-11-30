package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record Alias(NodeRef<?> at, AccessPath slot, Set<AccessPath> targets) {
    public Alias {
        Objects.requireNonNull(at, "at");
        Objects.requireNonNull(slot, "slot");
        targets = Set.copyOf(targets);
    }
}
