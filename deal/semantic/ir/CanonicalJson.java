package deal.semantic.ir;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The single canonical JSON facility of {@code deal.semantic-ir/2}
 * (schema S2; foundation F8): one generic value model, one serializer, one
 * parser, and one SHA-256 helper. Every foundation component serializes
 * through this serializer and parses through this parser — no component
 * serializes or parses canonical JSON for itself; the
 * {@link ContractSnapshotCanonicalizer} maps the snapshot records onto
 * this value model and the later validator/dumper/harness components
 * consume exactly this facility.
 *
 * <p>Canonical JSON rules (S2, exact): UTF-8; sorted object keys
 * (lexicographic {@code String} order — every pinned schema key is ASCII);
 * signed32 integers rendered as decimal integers; IEEE-754 numbers
 * rendered as unique hex floats ({@code 0x1.921fb54442d18p1}-style,
 * {@code NaN}, {@code Infinity}, {@code -Infinity}, negative zero
 * preserved as {@code -0x0.0p0}); explicit nulls (never omitted);
 * ordered arrays. Serialization never iterates a {@code Map} or
 * {@code Set}: objects carry an ordered entry list, and the serializer
 * sorts a defensive copy of it, so the output bytes are fully determined
 * by the value model. Strings carry UTF-16 units; lone surrogates serialize
 * as lowercase Unicode escapes, keeping the byte transport valid UTF-8.</p>
 *
 * <p>The parser is the exact inverse of the serializer over the pinned
 * schema: it accepts every serializer output, and re-serializing a parsed
 * tree reproduces the input bytes exactly. It is a strict transport: only
 * canonical number forms are accepted (decimal signed32 integers and
 * hex floats in the unique {@code Double.toHexString} spelling), duplicate
 * object keys, invalid UTF-8, malformed syntax, and
 * trailing content raise {@link SemanticIrTextDecodeException}. It performs
 * no closed-enum, reserved-name, policy, or profile validation — those are
 * the validator's rules (T6).</p>
 */
public final class CanonicalJson {

    private CanonicalJson() {
        // Static utility; no instances.
    }

    // =========================================================================
    // Value model (ordered, map-free)
    // =========================================================================

    /** A canonical JSON value: exactly the seven shapes below. */
    public sealed interface Value permits Null, Bool, Int, Num, Str, Arr, Obj {
    }

    /** The canonical JSON {@code null}. */
    public enum Null implements Value {
        INSTANCE
    }

    /** A canonical JSON boolean. */
    public record Bool(boolean value) implements Value {
    }

    /** A canonical JSON signed32 integer (rendered as a decimal integer). */
    public record Int(int value) implements Value {
    }

    /** A canonical JSON IEEE-754 number (rendered as a unique hex float). */
    public record Num(double value) implements Value {
    }

    /** A canonical JSON string of UTF-16 code units. */
    public record Str(String value) implements Value {

        public Str {
            Objects.requireNonNull(value, "value must not be null");
        }
    }

    /** A canonical JSON array of ordered values. */
    public record Arr(List<Value> items) implements Value {

        public Arr(List<Value> items) {
            Objects.requireNonNull(items, "items must not be null");
            List<Value> copy = new ArrayList<>(items);
            for (Value item : copy) {
                Objects.requireNonNull(item, "array items must not be null");
            }
            this.items = List.copyOf(copy);
        }
    }

    /** One key/value entry of a canonical JSON object. */
    public record Entry(String key, Value value) {

        public Entry {
            Objects.requireNonNull(key, "key must not be null");
            Objects.requireNonNull(value, "value must not be null");
        }
    }

    /**
     * A canonical JSON object carrying an ordered entry list. The
     * serializer sorts the entries by key, so the output is independent of
     * the construction order; duplicate keys are rejected at construction
     * (a producer defect — canonical objects are maps by name only).
     */
    public record Obj(List<Entry> entries) implements Value {

        public Obj(List<Entry> entries) {
            Objects.requireNonNull(entries, "entries must not be null");
            List<Entry> copy = new ArrayList<>(entries);
            for (int i = 0; i < copy.size(); i++) {
                Entry entry = Objects.requireNonNull(copy.get(i), "entries must not contain null");
                for (int j = i + 1; j < copy.size(); j++) {
                    if (entry.key().equals(copy.get(j).key())) {
                        throw new IllegalArgumentException(
                            "duplicate object key \"" + entry.key() + "\" in canonical JSON object");
                    }
                }
            }
            this.entries = List.copyOf(copy);
        }
    }

    // =========================================================================
    // Value constructors
    // =========================================================================

    /** The canonical JSON {@code null} value. */
    /**
     * The unique canonical hex-float spelling of an IEEE-754 number
     * ({@code Double.toHexString}; the single renderer of hex floats in
     * deal/semantic).
     */
    public static String numberHex(double value) {
        return Double.toHexString(value);
    }

    /**
     * The single decimal-number decode surface of {@code deal/semantic}
     * (schema S2): the nearest IEEE-754 double of a decimal numeral text
     * — the RFC-8259 integer/fraction/exponent forms the
     * {@code SharedStdlibSemantics} JSON parser validates. Grammar
     * ownership stays split: the stdlib parser owns the RFC-8259 numeral
     * grammar, this facility owns the decimal-to-IEEE conversion, and no
     * other semantic production component calls the JDK decimal
     * converter directly (the structural single-implementation
     * assertion). A magnitude beyond the IEEE range yields ±Infinity —
     * the parser's later consumers decide the projection.
     *
     */
    public static double decodeDecimal(String text) {
        Objects.requireNonNull(text, "text must not be null");
        return Double.parseDouble(text);
    }

    public static Null nullValue() {
        return Null.INSTANCE;
    }

    /** A canonical JSON boolean value. */
    public static Bool bool(boolean value) {
        return new Bool(value);
    }

    /** A canonical JSON signed32 integer value. */
    public static Int intValue(int value) {
        return new Int(value);
    }

    /** A canonical JSON IEEE-754 number value. */
    public static Num number(double value) {
        return new Num(value);
    }

    /** A canonical JSON string value. */
    public static Str str(String value) {
        return new Str(value);
    }

    /** A canonical JSON array over the given ordered values. */
    public static Arr arr(Value... items) {
        return new Arr(List.of(items));
    }

    /** A canonical JSON array over the given ordered values. */
    public static Arr arr(List<Value> items) {
        return new Arr(items);
    }

    /** A canonical JSON object entry. */
    public static Entry e(String key, Value value) {
        return new Entry(key, value);
    }

    /** A canonical JSON object over the given entries (keys sorted at serialization). */
    public static Obj obj(Entry... entries) {
        return new Obj(List.of(entries));
    }

    /** A canonical JSON object over the given entries (keys sorted at serialization). */
    public static Obj obj(List<Entry> entries) {
        return new Obj(entries);
    }

    // =========================================================================
    // Serialization
    // =========================================================================

    /**
     * Serializes the value to canonical JSON UTF-8 bytes (S2 rules).
     *
     */
    public static byte[] serializeBytes(Value value) {
        Objects.requireNonNull(value, "value must not be null");
        return serializeText(value).getBytes(StandardCharsets.UTF_8);
    }

    /** Serializes the value to canonical JSON text (debug/trace surface only). */
    public static String serializeText(Value value) {
        Objects.requireNonNull(value, "value must not be null");
        TextSink sink = new TextSink();
        append(sink, value);
        return sink.text.toString();
    }

    private static final ThreadLocal<SerializationScope> SERIALIZATION = new ThreadLocal<>();

    /** Bounded immutable object fragments, never parsed values or admission verdicts. */
    public static SerializationScope retainSerializationWorkspace() { return new SerializationScope(); }

    public static final class SerializationScope implements AutoCloseable {
        private final SerializationScope previous;
        private final java.util.IdentityHashMap<Obj, String> fragments = new java.util.IdentityHashMap<>();
        private final java.util.IdentityHashMap<Obj, Boolean> retained = new java.util.IdentityHashMap<>();
        private int characters;
        private SerializationScope() {
            previous = SERIALIZATION.get();
            SERIALIZATION.set(this);
        }
        @Override public void close() {
            fragments.clear(); retained.clear(); characters = 0;
            if (previous == null) SERIALIZATION.remove(); else SERIALIZATION.set(previous);
        }
    }

    static Value retainFragment(Value value) {
        var scope = SERIALIZATION.get();
        if (scope != null && value instanceof Obj object) {
            if (scope.retained.size() >= 8192) { scope.retained.clear(); scope.fragments.clear(); scope.characters = 0; }
            scope.retained.put(object, Boolean.TRUE);
        }
        return value;
    }

    private static final ThreadLocal<DigestScope> DIGEST_SCOPE = new ThreadLocal<>();

    /** Reuse bounded digest scratch space only during this compiler invocation. */
    public static DigestScope retainDigestWorkspace() { return new DigestScope(); }

    public static final class DigestScope implements AutoCloseable {
        private final DigestScope previous;
        private final DigestSink sink = new DigestSink();

        private DigestScope() {
            previous = DIGEST_SCOPE.get();
            DIGEST_SCOPE.set(this);
        }

        @Override public void close() {
            sink.clear();
            if (previous == null) DIGEST_SCOPE.remove();
            else DIGEST_SCOPE.set(previous);
        }
    }

    /** Hash the same canonical UTF-8 stream without materializing document text or bytes. */
    public static String digest(Value value) {
        Objects.requireNonNull(value, "value must not be null");
        DigestScope scope = DIGEST_SCOPE.get();
        // A reentrant call must never reset the active caller's digest state.
        DigestSink sink = scope == null || scope.sink.busy ? new DigestSink() : scope.sink;
        sink.busy = true;
        try {
            sink.digest.reset();
            sink.size = 0;
            append(sink, value);
            sink.flush();
            return HexFormat.of().formatHex(sink.digest.digest());
        } finally {
            sink.clear();
            sink.busy = false;
        }
    }

    private interface Sink {
        void append(char value);
        void append(String value);
        void appendCodePoint(int value);
    }

    private static final class TextSink implements Sink {
        private final StringBuilder text = new StringBuilder();
        public void append(char value) { text.append(value); }
        public void append(String value) { text.append(value); }
        public void appendCodePoint(int value) { text.appendCodePoint(value); }
    }

    private static final class DigestSink implements Sink {
        private final MessageDigest digest = newDigest();
        private final byte[] buffer = new byte[1024];
        private int size;
        private boolean busy;

        private void clear() {
            digest.reset();
            java.util.Arrays.fill(buffer, (byte) 0);
            size = 0;
        }

        private void put(int value) {
            if (size == buffer.length) flush();
            buffer[size++] = (byte) value;
        }
        private void flush() {
            digest.update(buffer, 0, size);
            size = 0;
        }
        public void append(char value) { appendCodePoint(value); }
        public void append(String value) {
            for (int i = 0; i < value.length(); i++) append(value.charAt(i));
        }
        public void appendCodePoint(int value) {
            if (value < 0x80) put(value);
            else if (value < 0x800) {
                put(0xc0 | value >> 6); put(0x80 | value & 0x3f);
            } else if (value < 0x10000) {
                put(0xe0 | value >> 12); put(0x80 | value >> 6 & 0x3f);
                put(0x80 | value & 0x3f);
            } else {
                put(0xf0 | value >> 18); put(0x80 | value >> 12 & 0x3f);
                put(0x80 | value >> 6 & 0x3f); put(0x80 | value & 0x3f);
            }
        }
    }

    private static void append(Sink sb, Value value) {
        var scope = SERIALIZATION.get();
        // Cache object fragments only. No document/unit array is retained, and
        // UTF-8 hashing still traverses the actual value (including surrogate pairs).
        if (scope != null && sb instanceof TextSink && value instanceof Obj object && scope.retained.containsKey(object)) {
            String fragment = scope.fragments.get(object);
            if (fragment == null) {
                TextSink temporary = new TextSink();
                appendValue(temporary, object);
                fragment = temporary.text.toString();
                if (fragment.length() <= 65536) {
                    if (scope.fragments.size() >= 8192 || scope.characters + fragment.length() > 8 * 1024 * 1024) {
                        scope.fragments.clear(); scope.characters = 0;
                    }
                    scope.fragments.put(object, fragment);
                    scope.characters += fragment.length();
                }
            }
            sb.append(fragment);
            return;
        }
        appendValue(sb, value);
    }

    private static void appendValue(Sink sb, Value value) {
        switch (value) {
            case Null ignored -> sb.append("null");
            case Bool b -> sb.append(b.value() ? "true" : "false");
            case Int i -> sb.append(Integer.toString(i.value()));
            case Num n -> sb.append(numberHex(n.value()));
            case Str s -> appendString(sb, s.value());
            case Arr a -> {
                sb.append('[');
                for (int i = 0; i < a.items().size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    append(sb, a.items().get(i));
                }
                sb.append(']');
            }
            case Obj o -> {
                sb.append('{');
                List<Entry> sorted = new ArrayList<>(o.entries());
                sorted.sort(Comparator.comparing(Entry::key));
                for (int i = 0; i < sorted.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    appendString(sb, sorted.get(i).key());
                    sb.append(':');
                    append(sb, sorted.get(i).value());
                }
                sb.append('}');
            }
        }
    }

    private static void appendString(Sink sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            switch (cp) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (cp < 0x20 || cp >= 0xd800 && cp <= 0xdfff) {
                        sb.append("\\u");
                        for (int shift = 12; shift >= 0; shift -= 4) {
                            sb.append("0123456789abcdef".charAt(cp >> shift & 0xf));
                        }
                    } else {
                        sb.appendCodePoint(cp);
                    }
                }
            }
        }
        sb.append('"');
    }

    // =========================================================================
    // SHA-256
    // =========================================================================

    /**
     * The canonical digest encoding of this facility: lowercase SHA-256
     * hex over the given bytes. The single digest helper — every canonical
     * digest (contract snapshots, lowering-context hashes, index digests,
     * invocation hashes) flows through this method.
     *
     */
    public static String sha256Hex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes must not be null");
        return HexFormat.of().formatHex(newDigest().digest(bytes));
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable on this platform", e);
        }
    }

    // =========================================================================
    // Parsing (the exact inverse)
    // =========================================================================

    /** The unique hex-float spelling accepted by the parser (S2 number rule). */
    private static final Pattern HEX_FLOAT = Pattern.compile(
        "-?0[xX][0-9a-fA-F]+(\\.[0-9a-fA-F]*)?([pP][+-]?[0-9]+)?");

    /**
     * Parses canonical JSON UTF-8 text into the value model. Accepts every
     * serializer output and reproduces it byte-exactly on re-serialization;
     * raises {@link SemanticIrTextDecodeException} for invalid UTF-8,
     * malformed syntax, non-canonical numbers, duplicate keys, or trailing
     * content. Escaped UTF-16 units, including lone surrogates, are preserved.
     *
     */
    public static Value parse(byte[] utf8) {
        Objects.requireNonNull(utf8, "utf8 must not be null");
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(utf8))
                .toString();
        } catch (CharacterCodingException e) {
            throw new SemanticIrTextDecodeException("invalid UTF-8 input: " + e.getMessage());
        }
        return parse(text);
    }

    /**
     * Parses canonical JSON text into the value model.
     *
     */
    public static Value parse(String text) {
        Objects.requireNonNull(text, "text must not be null");
        Parser parser = new Parser(text);
        Value value = parser.parseValue();
        parser.skipWhitespace();
        if (!parser.atEnd()) {
            throw parser.err("trailing content after the top-level value");
        }
        return value;
    }

    private static final class Parser extends JsonScan.CharCursor {

        Parser(String text) {
            super(text);
        }

        @Override
        public SemanticIrTextDecodeException err(String reason) {
            return new SemanticIrTextDecodeException(
                reason + " at offset " + pos + " in canonical JSON text");
        }

        Value parseValue() {
            skipWhitespace();
            if (atEnd()) {
                throw err("unexpected end of input (expected a value)");
            }
            char c = peek();
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", new Bool(true));
                case 'f' -> parseLiteral("false", new Bool(false));
                case 'n' -> parseLiteral("null", Null.INSTANCE);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9') || c == 'N' || c == 'I') {
                        yield parseNumber();
                    }
                    throw err("unexpected character '" + printable(c) + "' (expected a value)");
                }
            };
        }

        Value parseNumber() {
            int start = pos;
            while (!atEnd()) {
                char c = peek();
                if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || c == '-' || c == '+' || c == '.' || c == 'x' || c == 'X'
                        || c == 'p' || c == 'P') {
                    pos++;
                } else {
                    break;
                }
            }
            String token = text.substring(start, pos);
            if (token.isEmpty()) {
                throw err("expected a number");
            }
            if (token.equals("NaN")) {
                return new Num(Double.NaN);
            }
            if (token.equals("Infinity")) {
                return new Num(Double.POSITIVE_INFINITY);
            }
            if (token.equals("-Infinity")) {
                return new Num(Double.NEGATIVE_INFINITY);
            }
            if (token.startsWith("0x") || token.startsWith("-0x") || token.startsWith("0X")
                    || token.startsWith("-0X")) {
                if (!HEX_FLOAT.matcher(token).matches()) {
                    throw err("malformed hex float \"" + token + "\"");
                }
                double d = Double.parseDouble(token);
                String canonical = Double.toHexString(d);
                if (!canonical.equals(token)) {
                    throw err("non-canonical hex float \"" + token + "\" (the unique canonical "
                        + "spelling is \"" + canonical + "\")");
                }
                return new Num(d);
            }
            if (token.matches("-?[0-9]+")) {
                try {
                    return new Int(Integer.parseInt(token));
                } catch (NumberFormatException e) {
                    throw err("integer \"" + token + "\" is outside the canonical signed32 range");
                }
            }
            throw err("non-canonical number \"" + token + "\" (canonical JSON admits decimal "
                + "signed32 integers and unique IEEE-754 hex floats only)");
        }

        Str parseString() {
            if (peek() != '"') {
                throw err("expected a string");
            }
            pos++;
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (atEnd()) {
                    throw err("unterminated string");
                }
                char c = text.charAt(pos++);
                if (c == '"') {
                    break;
                }
                if (c == '\\') {
                    if (atEnd()) {
                        throw err("unterminated string escape");
                    }
                    char esc = text.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> sb.append(readHexEscape());
                        default -> throw err("invalid string escape \\" + printable(esc));
                    }
                } else if (c < 0x20) {
                    throw err("raw control character 0x" + Integer.toHexString(c)
                        + " inside a string (must be escaped)");
                } else {
                    sb.append(c);
                }
            }
            String result = sb.toString();
            return new Str(result);
        }

        char readHexEscape() {
            if (pos + 4 > text.length()) {
                throw err("truncated \\u escape");
            }
            int value = 0;
            for (int i = 0; i < 4; i++) {
                int digit = Character.digit(text.charAt(pos + i), 16);
                if (digit < 0) {
                    throw err("invalid \\u escape digit");
                }
                value = (value << 4) | digit;
            }
            pos += 4;
            return (char) value;
        }

        Value parseArray() {
            pos++; // '['
            List<Value> items = new ArrayList<>();
            skipWhitespace();
            if (!atEnd() && peek() == ']') {
                pos++;
                return new Arr(items);
            }
            while (true) {
                skipWhitespace();
                items.add(parseValue());
                skipWhitespace();
                if (atEnd()) {
                    throw err("unterminated array");
                }
                char c = peek();
                if (c == ',') {
                    pos++;
                } else if (c == ']') {
                    pos++;
                    return new Arr(items);
                } else {
                    throw err("expected ',' or ']' in array");
                }
            }
        }

        Value parseObject() {
            pos++; // '{'
            List<Entry> entries = new ArrayList<>();
            skipWhitespace();
            if (!atEnd() && peek() == '}') {
                pos++;
                return new Obj(entries);
            }
            while (true) {
                skipWhitespace();
                if (atEnd() || peek() != '"') {
                    throw err("expected a string key in object");
                }
                Str key = parseString();
                skipWhitespace();
                if (atEnd() || peek() != ':') {
                    throw err("expected ':' after object key \"" + key.value() + "\"");
                }
                pos++;
                skipWhitespace();
                Value value = parseValue();
                for (Entry existing : entries) {
                    if (existing.key().equals(key.value())) {
                        throw err("duplicate object key \"" + key.value() + "\"");
                    }
                }
                entries.add(new Entry(key.value(), value));
                skipWhitespace();
                if (atEnd()) {
                    throw err("unterminated object");
                }
                char c = peek();
                if (c == ',') {
                    pos++;
                } else if (c == '}') {
                    pos++;
                    return new Obj(entries);
                } else {
                    throw err("expected ',' or '}' in object");
                }
            }
        }

        static String printable(char c) {
            return c >= 0x20 && c < 0x7f ? String.valueOf(c)
                : String.format("\\u%04x", (int) c);
        }
    }
}
