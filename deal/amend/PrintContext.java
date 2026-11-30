package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record PrintContext(Map<BindingRef,String> names, Map<BindingRef,String> importSpecifiers) {
    public PrintContext {
        names = Map.copyOf(names);
        importSpecifiers = Map.copyOf(importSpecifiers);
    }
}
