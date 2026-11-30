package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record SourceModule(String source, ProgramNode ast, CheckResult checks) {
    public SourceModule {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(ast, "ast");
        Objects.requireNonNull(checks, "checks");
    }
}
