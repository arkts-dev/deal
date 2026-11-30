package deal.amend;

import deal.ast.*;
import deal.checker.*;
import deal.diagnostics.*;
import deal.types.Type;
import java.util.*;

/** Compiler-owned source API value. */
public record EffectSummary(Set<AccessPath> reads, Set<AccessPath> writes, Set<CallTarget> calls, Set<AccessPath> escapes, Set<AccessPath> returns, Set<Alias> aliases, Set<Unknown> unknowns) {
    public EffectSummary {
        reads = Set.copyOf(reads);
        writes = Set.copyOf(writes);
        calls = Set.copyOf(calls);
        escapes = Set.copyOf(escapes);
        returns = Set.copyOf(returns);
        aliases = Set.copyOf(aliases);
        unknowns = Set.copyOf(unknowns);
    }
}
