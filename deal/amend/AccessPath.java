package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record AccessPath(HeapRoot root, List<PathStep> steps) {
    public AccessPath {
        Objects.requireNonNull(root, "root");
        steps = List.copyOf(steps);
    }
}
