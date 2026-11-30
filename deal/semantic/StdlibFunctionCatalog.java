package deal.semantic;

import deal.semantic.ir.RuntimeDescriptor;
import deal.semantic.ir.StdlibFunctionId;
import deal.types.Type;

import java.util.List;
import java.util.Objects;

public final class StdlibFunctionCatalog {

    private StdlibFunctionCatalog() {
        // Static surface only; no instances and no state.
    }

    /** One internal builtin algorithm signature and its diagnostic label. */
    public record Entry(StdlibFunctionId function, String modulePath, String exportName,
                        List<RuntimeDescriptor> parameterDescriptors,
                        RuntimeDescriptor returnDescriptor) {

        public Entry {
            Objects.requireNonNull(function, "function must not be null");
            Objects.requireNonNull(modulePath, "modulePath must not be null");
            Objects.requireNonNull(exportName, "exportName must not be null");
            Objects.requireNonNull(returnDescriptor, "returnDescriptor must not be null");
            parameterDescriptors = List.copyOf(parameterDescriptors);
        }
    }

    // =========================================================================
    // Declared descriptors (DescriptorService domain by construction, D1)
    // =========================================================================

    private static final RuntimeDescriptor STRING =
        DescriptorService.describe(Type.String.INSTANCE);
    private static final RuntimeDescriptor NUMBER =
        DescriptorService.describe(Type.Number.INSTANCE);
    private static final RuntimeDescriptor BOOLEAN =
        DescriptorService.describe(Type.Boolean.INSTANCE);
    private static final RuntimeDescriptor TABLE =
        DescriptorService.describe(Type.Table.INSTANCE);
    private static final RuntimeDescriptor VOID = RuntimeDescriptor.Void.INSTANCE;
    private static final RuntimeDescriptor UNKNOWN = RuntimeDescriptor.Unknown.INSTANCE;
    private static final RuntimeDescriptor OPTIONAL_STRING = new RuntimeDescriptor.Nullable(STRING, false, true);
    private static final RuntimeDescriptor STRING_ARRAY =
        DescriptorService.describe(new Type.Array(Type.String.INSTANCE));

    // =========================================================================
    // Shared algorithm signatures; JSON selectors are internal, not module exports.
    // =========================================================================

    /**
     * The closed algorithm signatures in declaration order. The JSON rows
     * support internal semantic execution only: contextual parsing has its own
     * operation, and stringify is a direct-call builtin. Neither is a module
     * export or a callable value.
     */
    private static final List<Entry> ENTRIES = List.of(
        // Console algorithms
        new Entry(StdlibFunctionId.CONSOLE_LOG, "builtin.console", "log",
            List.of(STRING), VOID),
        new Entry(StdlibFunctionId.CONSOLE_ERROR, "builtin.console", "error",
            List.of(STRING), VOID),
        // String algorithms
        new Entry(StdlibFunctionId.STRING_LENGTH, "builtin.string", "length",
            List.of(STRING), NUMBER),
        new Entry(StdlibFunctionId.STRING_SUBSTRING, "builtin.string", "substring",
            List.of(STRING, NUMBER, NUMBER), STRING),
        new Entry(StdlibFunctionId.STRING_CONTAINS, "builtin.string", "contains",
            List.of(STRING, STRING), BOOLEAN),
        new Entry(StdlibFunctionId.STRING_STARTS_WITH, "builtin.string", "startsWith",
            List.of(STRING, STRING), BOOLEAN),
        new Entry(StdlibFunctionId.STRING_ENDS_WITH, "builtin.string", "endsWith",
            List.of(STRING, STRING), BOOLEAN),
        new Entry(StdlibFunctionId.STRING_REPLACE, "builtin.string", "replace",
            List.of(STRING, STRING, STRING), STRING),
        new Entry(StdlibFunctionId.STRING_SPLIT, "builtin.string", "split",
            List.of(STRING, STRING), STRING_ARRAY),
        new Entry(StdlibFunctionId.STRING_TRIM, "builtin.string", "trim",
            List.of(STRING), STRING),
        // Record algorithms
        new Entry(StdlibFunctionId.TABLE_KEYS, "builtin.table", "keys",
            List.of(TABLE), STRING_ARRAY),
        // Internal JSON algorithms: never exposed through module lookup.
        new Entry(StdlibFunctionId.JSON_PARSE, "builtin.json", "parse",
            List.of(STRING), TABLE),
        new Entry(StdlibFunctionId.JSON_STRINGIFY, "builtin.json", "stringify",
            List.of(UNKNOWN), OPTIONAL_STRING),
        // Numeric algorithms
        new Entry(StdlibFunctionId.MATH_FLOOR, "builtin.math", "floor",
            List.of(NUMBER), NUMBER),
        new Entry(StdlibFunctionId.MATH_CEIL, "builtin.math", "ceil",
            List.of(NUMBER), NUMBER),
        new Entry(StdlibFunctionId.MATH_SQRT, "builtin.math", "sqrt",
            List.of(NUMBER), NUMBER),
        new Entry(StdlibFunctionId.MATH_ABS_NUMBER, "builtin.math", "abs",
            List.of(NUMBER), NUMBER),
        // Clock algorithm
        new Entry(StdlibFunctionId.TIME_NOW_MILLIS, "builtin.time", "now",
            List.of(), NUMBER),
        // Further direct builtin algorithms
        new Entry(StdlibFunctionId.MATH_MIN, "builtin.math", "min", List.of(NUMBER, NUMBER), NUMBER),
        new Entry(StdlibFunctionId.MATH_MAX, "builtin.math", "max", List.of(NUMBER, NUMBER), NUMBER),
        new Entry(StdlibFunctionId.MATH_ROUND, "builtin.math", "round", List.of(NUMBER), NUMBER),
        new Entry(StdlibFunctionId.NUMBER_IS_FINITE, "builtin.number", "isFinite", List.of(UNKNOWN), BOOLEAN),
        new Entry(StdlibFunctionId.NUMBER_IS_NAN, "builtin.number", "isNaN", List.of(UNKNOWN), BOOLEAN),
        new Entry(StdlibFunctionId.STRING_SLICE, "builtin.string", "slice", List.of(STRING, NUMBER, NUMBER), STRING),
        new Entry(StdlibFunctionId.STRING_INCLUDES_POSITION, "builtin.string", "includes", List.of(STRING, STRING, NUMBER), BOOLEAN),
        new Entry(StdlibFunctionId.STRING_STARTS_WITH_POSITION, "builtin.string", "startsWith", List.of(STRING, STRING, NUMBER), BOOLEAN),
        new Entry(StdlibFunctionId.STRING_ENDS_WITH_POSITION, "builtin.string", "endsWith", List.of(STRING, STRING, NUMBER), BOOLEAN),
        new Entry(StdlibFunctionId.STRING_INDEX_OF, "builtin.string", "indexOf", List.of(STRING, STRING, NUMBER), NUMBER),
        new Entry(StdlibFunctionId.STRING_LAST_INDEX_OF, "builtin.string", "lastIndexOf", List.of(STRING, STRING, NUMBER), NUMBER),
        new Entry(StdlibFunctionId.STRING_TO_LOWER_CASE, "builtin.string", "toLowerCase", List.of(STRING), STRING),
        new Entry(StdlibFunctionId.STRING_TO_UPPER_CASE, "builtin.string", "toUpperCase", List.of(STRING), STRING),
        new Entry(StdlibFunctionId.STRING_TO_NUMBER, "builtin.number", "Number", List.of(STRING), NUMBER),
        new Entry(StdlibFunctionId.MATH_POW, "builtin.math", "pow", List.of(NUMBER, NUMBER), NUMBER),
        new Entry(StdlibFunctionId.NUMBER_TO_FIXED, "builtin.number", "toFixed", List.of(NUMBER, NUMBER), STRING),
        new Entry(StdlibFunctionId.ARRAY_IS_ARRAY, "builtin.array", "isArray", List.of(UNKNOWN), BOOLEAN)
    );

    /** Internal algorithm signatures, never module exports. */
    public static List<Entry> entries() {
        return ENTRIES;
    }

    public static Entry entry(StdlibFunctionId function) {
        return ENTRIES.stream().filter(row -> row.function() == function)
            .findFirst().orElseThrow();
    }
}
