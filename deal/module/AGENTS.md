# Modules

Own resolution, dependency order, checked-project orchestration and identities.
Validate the complete graph before lowering/publication. Entry must export
synchronous zero-parameter main():void. TypeChecker alone owns definite returns.
Use active version constants in discovery and isolated constructors.
FrontendPreparation owns shared source-only parsing, graph admission, declaration
validation, resolution and checking stages. Callers supply resolution and identity
authority; provisional export extraction must not invent identities for unresolved types.

## Resolution

- Resolve source modules through ordinary roots, relative paths and authoritative
  externals. No prefix has a supplied module surface or special whitelist.
  Runtime resources use distribution tiers, never project overrides.
- Carry exact providers through imports, annotations, literals, calls and inferred
  carriers, including under namespace/parameter shadowing. Nominal identities name
  defining files; never retag across providers. Project path spellings must not
  reject classes: share injective descriptor-component escaping across production
  and isolated indexes, preserving ordinary atoms and configured identity.
  Project indexes include declarations reached indirectly through fields/parameters/results.
  Relative class-free sources may resolve outside roots; class declarations require
  a rooted implementation or registered external declaration, even when unused.
- Record optional guards/completed chains separately; preserve callee providers and
  propagate result context through completed wrappers/conditional arms, not guards.
  Visit computed keys before values without giving keys the value's class provider.
- Comments grant no symbols/exports. Declaration files share identifier restrictions;
  report annotation-resolution errors. Class plans contain structural fields only,
  with no executable initializer/default dependencies. Preserve ordinary body
  dependencies, resource ranges and provider digests.

## Emission and timing

`ProductionProjectEmission` owns one lowering, closure guard and render per target.
JS stages per-unit CommonJS artifacts/maps; LuaJIT/JVM/LLVM stage one project artifact.
LLVM adds the closed runtime set without sidecars/tools. No retry, purpose flag or
AST fallback selects another renderer; returned paths belong to that invocation.

Stage artifacts/maps/dumps/runtime in one publication transaction. Missing
resources publish nothing. Lua includes internal deal/json.lua. Source maps/comments
are default; --source-map selects no alternate behavior.

`CompilationTiming` observes monotonic current-thread phases, restores nested scopes
and contains observer RuntimeExceptions. Use shared phase names; codegen-total
includes lowering, excludes publication and never changes artifact bytes.
