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

// SourceAnalysis: deterministic frozen revisions.
static SourceSnapshot check(Map<String,String> sources, ModuleResolver resolver);
static SourceSnapshot extend(SourceSnapshot base, Map<String,String> additions);
static FragmentResult checkFragment(FragmentInput input, FragmentContext context);
static PreparedFragments prepareFragments(SourceSnapshot source, String module);
// PreparedFragments: equivalent independent checks against the same frozen revision.
FragmentResult check(FragmentInput input, Map<String,Type> variables, boolean async);
enum FragmentKind { EXPRESSION, STATEMENTS, DECLARATIONS, TYPE }
record FragmentInput(String sourceId, String text, FragmentKind kind,
                     Optional<Type> expected) {}
record FragmentContext(SourceSnapshot declarations, String module,
    Map<String,Type> variables, Map<String,String> imports, boolean async) {}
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
    boolean valid(NodeRef<?> node);
    CallTarget resolvedCall(NodeRef<CallExpr> call);
}
record Binding(NodeRef<?> declaration, Type type) {}
record Reference(NodeRef<?> occurrence, ReferenceKind kind,
                 Optional<BindingRef> target, DiagnosticRange range) {}
enum ReferenceKind { DECLARATION, READ, WRITE, TYPE, FIELD, IMPORT, CALL }
record CallTarget(Dispatch dispatch, Set<BindingRef> candidates,
                  Optional<String> intrinsicId, boolean complete) {}
enum Dispatch { STATIC, INTRINSIC, DYNAMIC, UNRESOLVED }
// Completeness describes dispatch, not validity/safety.
```

Explicit supplied-module extension; no redirection/live resolution. No execution. Expressions: no contextual type unless supplied; expected `void` admits void/never, not discarded values. Expression/statement async context defaults to false. Declarations extend context module, preserve import order, reject context variables, return payload-only roots. Authored ranges retain fragment revisions, even for matching paths. Node/reference ranges use combined-module coordinates; `authoredRange` projects wholly contained ranges to payload diagnostic UTF-16 coordinates. Reuse unchanged dependency-closed immutable facts/traversal indexes; rebase handles, invalidate changes/importers. Preserve storage/refined types and nominal/nullish/readonly semantics. Canonical notation ≠ source spelling.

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

Atomic; base-relative module/block/class insertion. Allocate before explicitly rebinding free bindings to surviving base or unique insertions. `bindings` maps surviving base and uniquely inserted donor bindings; `clones` maps independent locals per replacement in edit/list order. Reject ambiguous rebindings and stale/overlapping/capturing/colliding edits; return base. Rename uses/contextual fields. Reparse/recheck candidates. Deterministic printing preserves evaluation/operators/precedence/qualifiers/UTF-16. Token origins distinguish synthesis, authored inputs and emitted outputs.

## In-process reuse

```java
// SemanticOracle: lowered project -> named export value; stateless per call.
static SemanticRuntimeModel.ConsumerRun invokeSyncEntry(ExecutableLoweredProject project,
    Map<ModuleId, StructuredBodyTable> tables,
    Map<ModuleId, ClassFactoryRegistry> registries, HostResponder responder,
    ModuleId module, String exportName, List<Value> args);
static SemanticRuntimeModel.ConsumerRun invokeAsyncEntry(ExecutableLoweredProject project,
    Map<ModuleId, StructuredBodyTable> tables, HostResponder responder,
    ModuleId module, String exportName, List<Value> args);
// CompilationOrchestrator: sources -> lowered project (ProjectLocator, then this constructor).
CompilationOrchestrator(ProjectContext context, Path entryFile, boolean verbose,
    boolean dumpIr, boolean sourceMap, boolean sourceMapExplicit,
    Path diagnosticsJsonPath, CompilerInvocation invocation);
boolean compile() throws IOException;
ExecutableLoweredProject producedProject();
// deal.lexer.Lexer / deal.parser.Parser: parse DEAL .deal source only.
// JVM only: JvmRuntime.exportSurface(module).read(name) -> FunctionValue.fn.invoke(args).
```

Lower once, then invoke an export repeatedly: closure inits run in dependency
order before the export body; arguments are `SemanticOracle.Value`; a DEAL
failure is the `DealFailure` terminal; async exports use the async variant.
Stateless per call — no retained module state. `deal run` is the CLI form;
`deal/amend` is for source edits.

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

Substitute arguments transitively; include callbacks/captures/flow/exceptions. Allocation sites abstract executions. Aliases: bindings/results/elements → allocation/borrowed roots; joins union targets. Fresh storage ≠ fresh elements. JSON.parse: fresh graph, arbitrary-depth interior collapsed to allocation root; track injected borrows. Checked read-only scalar-result recursive closures use whole-root reads, not unrolling; mutation/opaque calls/unsupported recursion retain bounded unknowns. Memory completeness does not prove termination.

External reference-bearing calls default to unknown. Trusted host READ_ONLY contracts are keyed by snapshot-issued external declaration bindings: no source-storage mutation/argument retention/source callbacks; scalar result, excluding never. Throws: fresh or argument-reachable Errors, no hidden borrows. Unverified host assertions; record calls/whole-graph reads/exceptions, preserving thrown argument identity. Reject local/foreign/stale/reference-result contracts. No determinism/permission/invocation-currentness guarantees. Consumers supply optional contracts explicitly; no automatic UI/embedding admission changes.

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

Amendments: atomic, revision/fingerprint-checked, module-local; repairs: grant-limited. `SourceAdapter.moduleCommentEditors()`: trivia-only extensions. Transactional caller validation; local acceptance ≠ build proof.

Edit handles are snapshot-scoped, unlike nominal identities. Callers own layout/ports/preservation/recovery. No view-specific APIs. Diagnostics retain [v3 evidence](diagnostics-protocol-v3.md).
