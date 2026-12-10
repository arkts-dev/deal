package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record FragmentResult(SourceSnapshot snapshot, Optional<NodeRef<?>> root) {
    public FragmentResult {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(root, "root");
    }

    /** Projects a range wholly inside the authored fragment; wrapper and context ranges have no projection. */
    public Optional<DiagnosticRange> authoredRange(DiagnosticRange moduleRange) {
        return SourceAnalysis.checkedSnapshot(snapshot).authoredRange(moduleRange);
    }
}
