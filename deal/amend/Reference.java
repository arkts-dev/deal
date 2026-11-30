package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record Reference(NodeRef<?> occurrence, ReferenceKind kind, Optional<BindingRef> target, DiagnosticRange range) {
    public Reference {
        Objects.requireNonNull(occurrence, "occurrence");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(range, "range");
    }
}
