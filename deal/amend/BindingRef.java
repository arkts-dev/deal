package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record BindingRef(Revision revision, String module, long id) {
    public BindingRef {
        Objects.requireNonNull(revision, "revision");
        Objects.requireNonNull(module, "module");
        if (id < 0) throw new IllegalArgumentException("Negative identity");
    }
}
