package deal.amend;

import deal.lexer.Lexer;
import java.util.ArrayList;
import java.util.List;

/** Standalone line-comment trivia, with UTF-16 ranges including indentation and line ending. */
public final class ModuleComments {
    private ModuleComments() {}

    public record Line(int start, int end, String text) {}

    @FunctionalInterface
    public interface Editor {
        Result plan(List<Line> lines, java.util.Map<String, String> payload);
    }

    public sealed interface Result permits Edit, Refusal {}

    /** Delete exact issued trivia lines and insert standalone line comments at module start. */
    public record Edit(List<Line> remove, List<String> prepend) implements Result {
        public Edit { remove = List.copyOf(remove); prepend = List.copyOf(prepend); }
    }

    public record Refusal(String code, String message, deal.diagnostics.DiagnosticFacts facts) implements Result {}

    public static List<Line> lines(String source, String module) {
        var result = new ArrayList<Line>();
        int offset = 0;
        for (var token : new Lexer(source, module).tokenize().tokens()) {
            int limit = token.startScalarOffset();
            // Only scan gaps: template/string contents are not comment trivia.
            while (offset < limit) {
                char c = source.charAt(offset);
                if (c == '/' && offset + 1 < limit && source.charAt(offset + 1) == '/') {
                    int start = offset;
                    while (start > 0 && (source.charAt(start - 1) == ' ' || source.charAt(start - 1) == '\t')) start--;
                    int end = offset + 2;
                    while (end < limit && source.charAt(end) != '\r' && source.charAt(end) != '\n') end++;
                    int next = end;
                    if (next < limit && source.charAt(next) == '\r') next++;
                    if (next < limit && source.charAt(next) == '\n') next++;
                    if (start == 0 || source.charAt(start - 1) == '\r' || source.charAt(start - 1) == '\n') {
                        result.add(new Line(start, next, source.substring(offset, end)));
                    }
                    offset = next;
                } else if (c == '/' && offset + 1 < limit && source.charAt(offset + 1) == '*') {
                    int close = source.indexOf("*/", offset + 2);
                    offset = close < 0 ? limit : Math.min(close + 2, limit);
                } else {
                    offset++;
                }
            }
            offset = token.endScalarOffset();
        }
        return List.copyOf(result);
    }
}
