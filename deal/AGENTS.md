# Compiler

Production Java supports `--release 21`; release/test tooling uses Java 25.
Preserve deterministic diagnostics and transactional publication. Lower checked
facts into validated semantic IR; backends never fall back to ASTs.

- Diagnostics retain producer-owned facts, source snapshot identities and exact
  ranges without reconstructing evidence from prose or changing validation order.
  Share repeated rule guidance; keep evidence producer-owned and advice consistent with the specification.
  Compiler diagnostic transport follows `docs/diagnostics-protocol-v3.md`. Runtime
  export is opt-in, bounded and must not invoke user hooks or change Error identity.
- Private metadata owns identities/descriptors/presence/order, never user string
  keys. Normalize documented host shapes at ingress and validate complete live
  graphs before publication, preserving sharing/cycles and rollback.
- Keep binary64 specials/signed zero. Integral positions validate before access,
  never truncate. Diagnostic numbers use shared hexadecimal spelling.
- Strings retain UTF-16 units: length/order/slicing count units; iteration combines
  pairs and retains lone units. Reject malformed byte transport, not legal units;
  retain available rejecting-scanner byte positions without revisiting rejected bytes.
- Refined consumers use admitted results at the recorded read origin, not stale
  raw values. Typed boundaries retain their own projections.
- Evaluate a lowered project's export through `SemanticOracle.invokeSyncEntry`/
  `invokeAsyncEntry`; lower through `CompilationOrchestrator.compile()`/
  `producedProject()`; parse DEAL source with `deal.lexer`/`deal.parser`; JVM
  in-process invoke is `JvmRuntime.exportSurface(...).read(name).fn.invoke(args)`.
  Never fold the AST, write a second opcode interpreter, or re-parse `.deal`
  source; parsing an application string your module defines (a formula) is fine.
  Parse DEAL source through `deal.lexer`/`deal.parser`, whole modules through
  `SourceAnalysis.check`, fragments through `SourceAnalysis.prepareFragments(…).check`;
  never re-lex fragment or source text.
- Descriptors enforce recursive data/result positions. Void/never are result-only;
  functions returning either are legal data. Never admits no normal completion. Null/undefined/absence stay distinct;
  missing reads become undefined. Required nullable fields still require presence.
- Class construction checks supplied values before publication, with omitted
  optionals absent. No initializer/default hooks or synthetic helper exports.
- Throw/catch/rethrow preserves Error identity/causes and mutable name/message.
  First throw binds diagnostic code once; later name writes cannot rewrite it.
- JSON uses exact contextual schemas, fresh typed reconstruction, extras-first
  checks and no factories. Stringify validates reached positions, preserves cycle
  identity and field presence/order, and retains E8003 leaf causes/origins.
  Records use generic omission/substitution/numeric-key rules; Error exposes only
  name/message. Finite numbers share ECMAScript spelling.
- Lua deploys internal deal/json.lua algorithms with runtime resources.
  Scanner/reconstruction paths share grammar, failure
  offsets and explicit canonical targets. Preserve class plans/host identities
  across emitted/deployed runtime load orders.
