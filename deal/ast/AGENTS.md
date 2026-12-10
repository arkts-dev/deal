# AST

Model target-neutral syntax and exact spans, not execution policy or backend APIs.
Update parser, visitors, checker and lowering together. Own immutable child lists
at construction so checked snapshots can share syntax and its identity metadata.

- Preserve let/const binding kind and absent let initializers; absence is not a default value.
  Const does not imply deep immutability.
  Diagnostic declaration identifiers retain their own token spans.
- Function expressions include arrows and optional parameter annotations; retain
  expression-body form for void checks while lowering execution as ordinary blocks.
- C-style loops retain distinct optional initializer/condition/update and body positions.
- Conditionals keep distinct condition/arm nodes. Optional guards mark receivers/
  callees and completed wrappers own postfix chains; parentheses separate chains.
- Properties distinguish decoded static names from computed keys; visit keys before
  values. Classes carry name, fields and spans; fields carry type, presence and compile-time readonly.
- Comments are whitespace, never directives, schemas or synthetic exports. Manifests
  alone select language versions; no version/initializer AST metadata.
