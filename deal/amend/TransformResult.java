package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record TransformResult(boolean accepted, SourceSnapshot snapshot, Map<BindingRef,BindingRef> bindings,
        List<CompilerDiagnostic> diagnostics, List<OriginLink> origins, List<Map<BindingRef,BindingRef>> clones) {
    public TransformResult(boolean accepted, SourceSnapshot snapshot, Map<BindingRef,BindingRef> bindings,
            List<CompilerDiagnostic> diagnostics, List<OriginLink> origins) {
        this(accepted,snapshot,bindings,diagnostics,origins,List.of());
    }

    public TransformResult {
        Objects.requireNonNull(snapshot, "snapshot");
        bindings = Map.copyOf(bindings);
        diagnostics = List.copyOf(diagnostics);
        origins = List.copyOf(origins);
        clones = clones.stream().map(Map::copyOf).toList();
    }
}
