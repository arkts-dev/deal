package deal.run;

/**
 * The one output rendering of a {@code deal run} result, shared by every
 * backend: the text form {@code value=… line=…} / {@code failure=…}, and the
 * structured form {@code {"value":…,"source":…,"exit":0}}.
 */
final class ResultPrinter {

    private ResultPrinter() {}

    static String render(String rawValue, String failureCode, String failureMessage,
            SourceLookup.SourceLine source, boolean json) {
        if (failureCode != null) {
            if (json) {
                return "{\"failure\":{\"code\":" + SourceLookup.quote(failureCode)
                    + ",\"message\":" + SourceLookup.quote(failureMessage == null ? "" : failureMessage)
                    + "},\"exit\":1}";
            }
            String line = source == null ? ""
                : " line=" + source.file() + ":" + source.line() + ": " + source.text();
            return "failure=" + failureCode + " " + (failureMessage == null ? "" : failureMessage) + line;
        }
        if (json) {
            String src = source == null ? "null"
                : "{\"file\":" + SourceLookup.quote(source.file()) + ",\"line\":" + source.line()
                    + ",\"text\":" + SourceLookup.quote(source.text()) + "}";
            return "{\"value\":" + SourceLookup.quote(rawValue == null ? "" : rawValue)
                + ",\"source\":" + src + ",\"exit\":0}";
        }
        String line = source == null ? ""
            : " line=" + source.file() + ":" + source.line() + ": " + source.text();
        return "value=" + (rawValue == null ? "" : rawValue) + line;
    }

    static String valueText(String rawline) {
        if (rawline.startsWith("value=")) return rawline.substring("value=".length());
        return null;
    }
}
