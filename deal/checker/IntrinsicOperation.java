package deal.checker;

/** Exact direct operation selected by checking; spelling is a projection, not a resolver. */
public enum IntrinsicOperation {
    CONSOLE_LOG("console.log"), CONSOLE_ERROR("console.error"),
    MATH_FLOOR("Math.floor"), MATH_CEIL("Math.ceil"), MATH_SQRT("Math.sqrt"),
    MATH_ABS("Math.abs"), MATH_MIN("Math.min"), MATH_MAX("Math.max"),
    MATH_POW("Math.pow"), MATH_ROUND("Math.round"),
    NUMBER_IS_FINITE("Number.isFinite"), NUMBER_IS_NAN("Number.isNaN"),
    DATE_NOW("Date.now"), ARRAY_IS_ARRAY("Array.isArray"), ARRAY_FROM("Array.from"),
    OBJECT_KEYS("Object.keys"), JSON_PARSE("JSON.parse"), JSON_STRINGIFY("JSON.stringify"),
    STRING_CONVERT("String"), NUMBER_CONVERT("Number"), NUMBER_TO_FIXED("Number.prototype.toFixed"),
    ARRAY_PUSH("Array.prototype.push"), ARRAY_POP("Array.prototype.pop"), ARRAY_SPLICE("Array.prototype.splice"),
    ARRAY_SLICE("Array.prototype.slice"), ARRAY_CONCAT("Array.prototype.concat"),
    ARRAY_INCLUDES("Array.prototype.includes"), ARRAY_INDEX_OF("Array.prototype.indexOf"), ARRAY_JOIN("Array.prototype.join"),
    ARRAY_MAP("Array.prototype.map"), ARRAY_FIND("Array.prototype.find"), ARRAY_FIND_INDEX("Array.prototype.findIndex"),
    ARRAY_FILTER("Array.prototype.filter"), ARRAY_SOME("Array.prototype.some"), ARRAY_EVERY("Array.prototype.every"),
    ARRAY_TO_SORTED("Array.prototype.toSorted"),
    STRING_SUBSTRING("String.prototype.substring"), STRING_SLICE("String.prototype.slice"),
    STRING_TO_LOWER_CASE("String.prototype.toLowerCase"), STRING_TO_UPPER_CASE("String.prototype.toUpperCase"),
    STRING_INDEX_OF("String.prototype.indexOf"), STRING_LAST_INDEX_OF("String.prototype.lastIndexOf"),
    STRING_INCLUDES("String.prototype.includes"), STRING_STARTS_WITH("String.prototype.startsWith"),
    STRING_ENDS_WITH("String.prototype.endsWith"), STRING_REPLACE("String.prototype.replace"),
    STRING_SPLIT("String.prototype.split"), STRING_TRIM("String.prototype.trim");

    private final String id;
    IntrinsicOperation(String id) { this.id = id; }
    public String id() { return id; }

    public static IntrinsicOperation builtin(BuiltinCall call) {
        return switch (call) {
            case CONSOLE_LOG -> CONSOLE_LOG;
            case CONSOLE_ERROR -> CONSOLE_ERROR;
            case MATH_FLOOR -> MATH_FLOOR;
            case MATH_CEIL -> MATH_CEIL;
            case MATH_SQRT -> MATH_SQRT;
            case MATH_ABS_NUMBER -> MATH_ABS;
            case MATH_MIN -> MATH_MIN;
            case MATH_MAX -> MATH_MAX;
            case MATH_POW -> MATH_POW;
            case MATH_ROUND -> MATH_ROUND;
            case NUMBER_IS_FINITE -> NUMBER_IS_FINITE;
            case NUMBER_IS_NAN -> NUMBER_IS_NAN;
            case TIME_NOW_MILLIS -> DATE_NOW;
            case ARRAY_IS_ARRAY -> ARRAY_IS_ARRAY;
            case ARRAY_FROM -> ARRAY_FROM;
            case OBJECT_KEYS -> OBJECT_KEYS;
            case JSON_PARSE -> JSON_PARSE;
            case JSON_STRINGIFY -> JSON_STRINGIFY;
        };
    }

    public static IntrinsicOperation string(StringIntrinsic operation) {
        return switch (operation) {
            case SUBSTRING -> STRING_SUBSTRING;
            case SLICE -> STRING_SLICE;
            case TO_LOWER_CASE -> STRING_TO_LOWER_CASE;
            case TO_UPPER_CASE -> STRING_TO_UPPER_CASE;
            case INDEX_OF -> STRING_INDEX_OF;
            case LAST_INDEX_OF -> STRING_LAST_INDEX_OF;
            case INCLUDES -> STRING_INCLUDES;
            case STARTS_WITH -> STRING_STARTS_WITH;
            case ENDS_WITH -> STRING_ENDS_WITH;
            case REPLACE -> STRING_REPLACE;
            case SPLIT -> STRING_SPLIT;
            case TRIM -> STRING_TRIM;
        };
    }

    static IntrinsicOperation array(String member) {
        return switch (member) {
            case "push" -> ARRAY_PUSH; case "pop" -> ARRAY_POP; case "splice" -> ARRAY_SPLICE;
            case "slice" -> ARRAY_SLICE; case "concat" -> ARRAY_CONCAT;
            case "includes" -> ARRAY_INCLUDES; case "indexOf" -> ARRAY_INDEX_OF; case "join" -> ARRAY_JOIN;
            case "map" -> ARRAY_MAP; case "find" -> ARRAY_FIND; case "findIndex" -> ARRAY_FIND_INDEX;
            case "filter" -> ARRAY_FILTER; case "some" -> ARRAY_SOME; case "every" -> ARRAY_EVERY;
            case "toSorted" -> ARRAY_TO_SORTED;
            default -> throw new IllegalArgumentException("Unselected array operation: " + member);
        };
    }
}
