# Parser

Parse specification grammar with exact UTF-16 spans and deterministic recovery.
Keep checker/backend policy outside parsing; add focused positive/negative fixtures.
Missing-terminator insertion evidence uses only the parser's exact boundary; no guessed operands or declaration edits.
Recognized rejected return operands own recovery and diagnostics, never a false
missing-terminator instruction before their actual syntax error.

- Comments are whitespace, including inside templates; retain their line breaks
  for grammar restrictions. Manifests alone select versions; no directive metadata.
- Publish expression envelopes in ParseResult, including template subparser envelopes;
  keep them separate from exact identifier/binding spans.
- Preserve identifier token spans beside declaration spans. Object keys may be
  decoded static names or computed expressions; typing decides Record/class
  legality. Shorthand uses an identifier-expression value at the key's exact span;
  keyword/string keys still require colons. Async/as/from/of remain contextual names.
- For headers preserve explicit semicolon separators and omitted positions; for-of
  remains unannotated and distinct. No comma-separated bindings or expression lists.
- Normalize unbraced control bodies as single-statement blocks only after rejecting
  declarations; parse nested ifs before matching else and check inner terminators.
- Initializer-less bindings require annotated let; preserve absence without synthetic values.
- Catch annotations admit only optional `: unknown`; preserve the binding token span
  and existing unknown catch semantics.
- Function/async-function expression statements require parentheses. Nonempty
  call/parameter/type lists admit one trailing comma, not holes/comma-only lists.
- Arrows require parenthesized parameters and explicit results. Expression
  parameters may omit annotations for contextual checking; declarations may not.
  Recover malformed annotation tokens locally without treating them as omitted
  contextual parameters or consuming later list elements.
  Preserve block/expression forms for void checks. No line break after async or
  before =>, including comment-contained breaks. Unannotated arrow lookahead must
  recognize a complete result annotation plus =>, not a ternary colon.
- Coalescing is left-associated over equality; reject unparenthesized &&/|| mixing.
  Ternary binds above assignment/below short-circuit, with assignment arms and right
  association. Optional postfix guards and completed wrappers retain chain ownership;
  parentheses end chains. Chains cannot be assignment targets; deletion keeps its
  terminal target.
- Assignments associate right; numeric prefix/postfix updates retain result form
  and assignable targets. Reject line breaks before postfix updates, including comments.
- Decode validated template/string escapes once while retaining physical spans.
  Remove numeric separators only after lexing; radix integers round once without
  fixed-width overflow.
- Classes contain typed fields/presence only; reject constructor names and field
  initializers (E1007 at =), recovering without initializer AST nodes.
