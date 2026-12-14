package deal.run;

import java.util.ArrayList;
import java.util.List;

/**
 * The typed argument list of one evaluation call, shared by every backend.
 *
 * <p>Without {@code --run-args} each trailing token is read by literal form:
 * {@code true}/{@code false} boolean, {@code null} null, a decimal numeral
 * number, anything else text. With {@code --run-args} the JSON array supplies
 * the exact literal types (number, string, boolean, null); anything else is an
 * operational error.</p>
 */
final class RunArgs {

    /** One typed literal: number, text, boolean or null. */
    sealed interface Arg permits NumberArg, TextArg, BoolArg, NullArg {}
    record NumberArg(double value) implements Arg {}
    record TextArg(String value) implements Arg {}
    record BoolArg(boolean value) implements Arg {}
    record NullArg() implements Arg {}

    private RunArgs() {}

    /** The tagged wire form one shim reads: {@code n:} number, {@code s:} text, {@code b:} boolean, {@code z:} null. */
    static String wire(Arg arg) {
        return switch (arg) {
            case NumberArg n -> "n:" + n.value();
            case TextArg t -> "s:" + t.value();
            case BoolArg b -> "b:" + b.value();
            case NullArg ignored -> "z:";
        };
    }

    static List<String> wireAll(List<Arg> args) {
        List<String> encoded = new ArrayList<>(args.size());
        for (Arg arg : args) encoded.add(wire(arg));
        return encoded;
    }

    /** The exact-type argument list of {@code --run-args <json-array>}. */
    static List<Arg> fromJson(String json) {
        Parser p = new Parser(json);
        List<Arg> args = p.array();
        p.end();
        return args;
    }

    /** The literal-form argument list of {@code -- <args>…}. */
    static List<Arg> fromLiterals(List<String> tokens) {
        List<Arg> args = new ArrayList<>(tokens.size());
        for (String text : tokens) {
            if (text.equals("true") || text.equals("false")) {
                args.add(new BoolArg(Boolean.parseBoolean(text)));
            } else if (text.equals("null")) {
                args.add(new NullArg());
            } else if (isNumber(text)) {
                args.add(new NumberArg(Double.parseDouble(text)));
            } else {
                args.add(new TextArg(text));
            }
        }
        return args;
    }

    private static boolean isNumber(String text) {
        if (text.isEmpty()) return false;
        int i = 0;
        if (text.charAt(i) == '-' || text.charAt(i) == '+') i++;
        int digits = 0;
        while (i < text.length() && Character.isDigit(text.charAt(i))) { i++; digits++; }
        if (i < text.length() && text.charAt(i) == '.') {
            i++;
            while (i < text.length() && Character.isDigit(text.charAt(i))) { i++; digits++; }
        }
        if (digits == 0) return false;
        if (i < text.length() && (text.charAt(i) == 'e' || text.charAt(i) == 'E')) {
            i++;
            if (i < text.length() && (text.charAt(i) == '-' || text.charAt(i) == '+')) i++;
            int expDigits = 0;
            while (i < text.length() && Character.isDigit(text.charAt(i))) { i++; expDigits++; }
            if (expDigits == 0) return false;
        }
        return i == text.length();
    }

    /** A strict JSON reader for the array of literals. */
    private static final class Parser {
        final String text;
        int i;
        Parser(String text) { this.text = text; }
        List<Arg> array() {
            skip();
            expect('[');
            List<Arg> args = new ArrayList<>();
            skip();
            if (peek() == ']') { i++; return args; }
            while (true) {
                args.add(value());
                skip();
                char c = next();
                if (c == ']') return args;
                if (c != ',') throw new RunError("deal run: --run-args is not a JSON array");
            }
        }
        Arg value() {
            skip();
            char c = peek();
            if (c == '"') return new TextArg(string());
            if (text.startsWith("true", i)) { i += 4; return new BoolArg(true); }
            if (text.startsWith("false", i)) { i += 5; return new BoolArg(false); }
            if (text.startsWith("null", i)) { i += 4; return new NullArg(); }
            return number();
        }
        Arg number() {
            int start = i;
            if (peek() == '-' || peek() == '+') i++;
            while (i < text.length() && (Character.isDigit(text.charAt(i)) || ".eE+-".indexOf(text.charAt(i)) >= 0)) i++;
            String token = text.substring(start, i);
            if (!isNumber(token)) throw new RunError("deal run: --run-args holds a non-literal value");
            return new NumberArg(Double.parseDouble(token));
        }
        String string() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (i < text.length()) {
                char c = next();
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    char e = next();
                    switch (e) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        default -> throw new RunError("deal run: bad string escape in --run-args");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new RunError("deal run: unterminated string in --run-args");
        }
        void skip() { while (i < text.length() && Character.isWhitespace(text.charAt(i))) i++; }
        char peek() { if (i >= text.length()) throw new RunError("deal run: --run-args is not a JSON array"); return text.charAt(i); }
        char next() { if (i >= text.length()) throw new RunError("deal run: --run-args is not a JSON array"); return text.charAt(i++); }
        void expect(char c) { if (next() != c) throw new RunError("deal run: --run-args is not a JSON array"); }
        void end() { skip(); if (i != text.length()) throw new RunError("deal run: --run-args is not a JSON array"); }
    }
}
