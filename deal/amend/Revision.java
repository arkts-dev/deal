package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record Revision(String digest) {
    public Revision {
        Objects.requireNonNull(digest, "digest");
    }
}
