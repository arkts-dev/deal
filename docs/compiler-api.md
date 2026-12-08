# Compiler API

Java excerpts; [v1.6](spec-v1.6.md) governs semantics.

## Checking

```java
// Lexer / Parser / NameResolver / TypeChecker
LexResult tokenize();
ParseResult parse();
SymbolTable resolve(ProgramNode program);
static CheckResult check(String modulePath, SymbolTable symbols,
                         NameResolver resolver, ProgramNode program);
// Types / CanonicalTypeText
static boolean equals(Type a, Type b);
static boolean isAssignable(Type actual, Type target);
static String render(Type type);
static String render(TypeNode node, CanonicalTypeText.Context context);

// SourceAnalysis: freeze/hash closure/configuration/profile.
static SourceSnapshot check(Map<String,String> sources, ModuleResolver resolver);
static FragmentResult checkFragment(FragmentInput input, FragmentContext context);
enum FragmentKind { EXPRESSION, STATEMENTS, DECLARATIONS, TYPE }
record FragmentInput(String sourceId, String text, FragmentKind kind,
                     Optional<Type> expected) {}
record FragmentContext(SourceSnapshot declarations, String module,
    Map<String,Type> variables, Map<String,String> imports) {}
record FragmentResult(SourceSnapshot snapshot, Optional<NodeRef<?>> root) {
    Optional<DiagnosticRange> authoredRange(DiagnosticRange moduleRange);
}
record Revision(String digest) {}
record NodeRef<N>(Revision revision, String module, long id) {}
record BindingRef(Revision revision, String module, long id) {}
record SourceModule(String source, ProgramNode ast, CheckResult checks) {}
interface SourceSnapshot { // immutable; reject foreign/stale
    Revision revision();
    Map<String,SourceModule> modules();
    Map<NodeRef<?>,DiagnosticRange> nodes();
    <N> N node(NodeRef<N> ref);
    Binding binding(BindingRef ref);
    Type type(NodeRef<ExpressionNode> expression);
    List<CompilerDiagnostic> diagnostics();
    List<Reference> references();
    CallTarget resolvedCall(NodeRef<CallExpr> call);
}
record Binding(NodeRef<?> declaration, Type type) {}
record Reference(NodeRef<?> occurrence, ReferenceKind kind,
                 Optional<BindingRef> target, DiagnosticRange range) {}
enum ReferenceKind { DECLARATION, READ, WRITE, TYPE, FIELD, IMPORT, CALL }
record CallTarget(Dispatch dispatch, Set<BindingRef> candidates,
                  Optional<String> intrinsicId, boolean complete) {}
enum Dispatch { STATIC, INTRINSIC, DYNAMIC, UNRESOLVED }
// Unresolved/incomplete never proves safety.
```

Fragments check supplied declarations/imports/variables/expected-types without execution. Expression fragments with no expected type are inferred without a contextual type; an explicit `void` expects a void expression, not a discarded value. Expression and statement slots have a synchronous enclosing scope; nested authored functions retain their own async context. Declaration fragments extend the context module after its leading imports and expose a root containing only payload statements. They do not accept context variables. Fragment source IDs must differ from context module paths. Node, reference and printer coordinates remain in the combined module; `authoredRange` projects wholly contained ranges into the fragment's UTF-16 coordinate domain used for payload diagnostics. Unchanged dependency-closed modules reuse immutable checked facts and occurrence traversal indexes; all exposed node/binding references are rebased to the new snapshot revision. Changed modules and their importers are invalidated. Invalid facts grant no proof. Preserve storage/refined types, nominal/nullish/readonly semantics. Canonical notation ≠ source spelling.

## Transformation

```java
// SourceTransform
static TransformResult apply(SourceSnapshot base, List<SourceEdit> edits);
record Replacement<N>(SourceSnapshot source, NodeRef<N> node,
                       Map<BindingRef,BindingRef> rebindings) {}
sealed interface SourceEdit {
    record Rename(BindingRef target, String name) implements SourceEdit {}
    record RetargetImport(BindingRef target, String module) implements SourceEdit {}
    record Expression(NodeRef<ExpressionNode> target,
                      Replacement<ExpressionNode> value) implements SourceEdit {}
    record Statement(NodeRef<StatementNode> target,
                     Replacement<StatementNode> value) implements SourceEdit {}
    record Annotation(NodeRef<TypeNode> target,
                      Replacement<TypeNode> value) implements SourceEdit {}
    record InsertStatements(NodeRef<?> container, int index,
        List<Replacement<StatementNode>> nodes) implements SourceEdit {}
    record InsertFields(NodeRef<ClassDeclaration> container, int index,
        List<Replacement<ClassField>> fields) implements SourceEdit {}
    record Remove(NodeRef<?> target) implements SourceEdit {}
}
record TransformResult(boolean accepted, SourceSnapshot snapshot,
    Map<BindingRef,BindingRef> bindings, List<CompilerDiagnostic> diagnostics,
    List<OriginLink> origins, List<Map<BindingRef,BindingRef>> clones) {}
record OriginLink(DiagnosticRange output,
                  Optional<DiagnosticRange> input) {} // token-level; empty = synthetic

// SourcePrinter: spelling-only
static PrintedSource print(SourceSnapshot source, NodeRef<?> node, PrintContext context);
static PrintedSource print(ProgramNode syntax); // unchecked construction
record PrintContext(Map<BindingRef,String> names,
                    Map<BindingRef,String> importSpecifiers) {}
record PrintedSource(String source, List<OriginLink> origins) {}
```

Atomic; base-relative module/block/class insertion. Allocate before rebinding; targets: base/inserted bindings. Return surviving base bindings and uniquely inserted non-base bindings in `bindings`. Clone locals independently per replacement occurrence; `clones` contains the local binding maps in edit order (and list order within insertions). Explicitly rebind free bindings to surviving base or uniquely inserted bindings; ambiguous cross-clone targets reject. Reject stale/overlapping edits/capture/collisions; rejection returns base. Rename uses/contextual fields. Reparse/recheck candidates. Deterministic printing preserves evaluation/operators/precedence/qualifiers/UTF-16; token origins distinguish synthesis.

## Effect facts

```java
// EffectAnalysis
static Map<BindingRef,EffectSummary> summarize(SourceSnapshot source, Set<BindingRef> roots);
static Map<BindingRef,EffectSummary> summarize(SourceSnapshot source, Set<BindingRef> roots,
    Map<BindingRef,ExternalMemory> externalMemory);
enum ExternalMemory { READ_ONLY }
sealed interface HeapRoot {
    record Binding(BindingRef binding) implements HeapRoot {}
    record Allocation(NodeRef<?> site,
                      List<NodeRef<CallExpr>> context) implements HeapRoot {}
}
record AccessPath(HeapRoot root, List<PathStep> steps) {}
sealed interface PathStep {
    record Field(BindingRef declaration) implements PathStep {}
    record Key(String value) implements PathStep {}
    record Element() implements PathStep {} // arbitrary element/key
}
record Alias(NodeRef<?> at, AccessPath slot, Set<AccessPath> targets) {} // may-alias
record Unknown(NodeRef<?> at, UnknownKind kind) {}
enum UnknownKind { UNRESOLVED_CALL, UNRESOLVED_TYPE, UNSUPPORTED, ANALYSIS_LIMIT }
record EffectSummary(Set<AccessPath> reads, Set<AccessPath> writes,
    Set<CallTarget> calls, Set<AccessPath> escapes, Set<AccessPath> returns,
    Set<Alias> aliases, Set<Unknown> unknowns) {}
```

Transitively substitute arguments; include callbacks/captures/control-flow/exceptions. Allocation sites abstract executions. Aliases: bindings/results/elements → allocation/borrowed roots; joins union targets. Fresh storage ≠ fresh elements. JSON.parse reconstructs a fresh graph whose arbitrary-depth interior is collapsed to its allocation root; injected borrowed aliases remain tracked. Checked scalar-result read-only recursive closures use whole-root reads rather than recursive unrolling; mutation, opaque calls and unsupported recursion retain bounded unknowns. Memory completeness does not prove termination.

External reference-bearing calls remain unknown by default. Trusted hosts may supply READ_ONLY contracts keyed by snapshot-issued external declaration bindings: no source-storage mutation, argument retention or source callbacks; scalar result only (not never). Exceptional results must be fresh Errors or Errors reachable from arguments, not hidden borrowed aliases. Contracts assert host behavior; the compiler does not verify native implementations. Calls, whole-graph reads and exceptional paths remain recorded, including an argument Error thrown without replacement. Local, foreign/stale and reference-result contracts reject. No contract grants determinism, permission or invocation currentness. Consumers must thread this optional inventory explicitly; adding core support does not change existing UI/embedding admission automatically.

Missing facts/limits produce unknowns. Caller decides admission.

## Amendment and compilation

```java
// AmendWorkspace; CompilerProtocol
static Inspection inspect(String source, String modulePath, ModuleResolver resolver);
static ContextResult queryContext(String source, String modulePath, ContextRequest request);
static ChangeResult applyChecked(String source, String modulePath,
    ChangeSetPrecondition precondition, List<? extends Operation> operations);
static RepairWorkspaceResult stageChange(String source, String modulePath,
    ChangeSetPrecondition precondition, ChangeInspection inspection,
    List<? extends Operation> operations);
static RepairWorkspaceResult patchRepairWorkspace(String source, String modulePath,
    RepairWorkspaceSnapshot workspace, List<SlotPatch> patches);
static RepairWorkspaceResult applyRepairTransaction(String source, String modulePath,
    RepairWorkspaceSnapshot workspace, RepairWorkspaceProtocol.Grant grant,
    List<SlotPatch> patches, List<RepairWorkspaceProtocol.Dependency> dependencies);
interface CandidateValidator {
    List<StructuredDiagnostic> validate(String candidateSource,
        Inspection inspection, List<? extends Operation> operations);
}
// RepairDependencyGraph: mechanics only; callers discover dependencies/own repair policy.
// Vertices/edges are valid list indexes; caller iteration order determines group numbering.
static SccResult stronglyConnectedComponents(List<Set<Integer>> dependencies);
static boolean groupDependsOn(int group, int target, List<Set<Integer>> dependencies);
record SccResult(int[] groupByNode, List<Set<Integer>> groupDependencies) {}
// Fresh mutable result belongs to caller. Reachability is reflexive/transitive.
// CheckedProjectBuilder
static CheckedProjectBuildResult build(CompilerInvocation invocation,
    ModuleId entryModule, List<ModuleFact> dependencyOrderedModules);
// SemanticLowerer
static LoweringResult lowerModule(CheckedModuleInput module, SemanticProfile profile,
    Map<ConstructKind,List<SemanticOpKind>> coverage, String interfaceHash,
    String capabilityRegistryHash, SemanticIdAllocator allocator);
// CompilationOrchestrator
boolean compile() throws IOException;
CheckedProjectBuildResult checkedProject();
CompilationOutcome outcome();
List<CompilerDiagnostic> diagnostics();
```

Amendments: atomic, revision/fingerprint-checked, module-local; repairs: grant-limited. Validators integrate caller checks; local acceptance ≠ project-build proof. Compilation resolves/checks/lowers/emits projects.

Edit handles are snapshot-scoped, unlike nominal identities. Callers own layout/ports/preservation/recovery. No view-specific APIs. Diagnostics retain [v3 evidence](diagnostics-protocol-v3.md).
