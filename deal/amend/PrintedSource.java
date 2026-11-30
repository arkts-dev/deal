package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record PrintedSource(String source, List<OriginLink> origins) {
    public PrintedSource {
        Objects.requireNonNull(source, "source");
        origins = List.copyOf(origins);
    }
}
