package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record OriginLink(DiagnosticRange output, Optional<DiagnosticRange> input) {
    public OriginLink {
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(input, "input");
    }
}
