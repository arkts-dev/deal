package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record TransformResult(boolean accepted, SourceSnapshot snapshot, Map<BindingRef,BindingRef> bindings, List<CompilerDiagnostic> diagnostics, List<OriginLink> origins) {
    public TransformResult {
        Objects.requireNonNull(snapshot, "snapshot");
        bindings = Map.copyOf(bindings);
        diagnostics = List.copyOf(diagnostics);
        origins = List.copyOf(origins);
    }
}
