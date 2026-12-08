package deal.amend;

import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record FragmentContext(SourceSnapshot declarations, String module, Map<String,Type> variables,
                              Map<String,String> imports, boolean async) {
    public FragmentContext(SourceSnapshot declarations, String module, Map<String,Type> variables, Map<String,String> imports) {
        this(declarations, module, variables, imports, false);
    }

    public FragmentContext {
        Objects.requireNonNull(declarations, "declarations");
        Objects.requireNonNull(module, "module");
        variables = Map.copyOf(variables);
        imports = Map.copyOf(imports);
    }
}
