package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record Binding(NodeRef<?> declaration, Type type) {
    public Binding {
        Objects.requireNonNull(declaration, "declaration");
        Objects.requireNonNull(type, "type");
    }
}
