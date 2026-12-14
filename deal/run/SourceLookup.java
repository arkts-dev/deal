package deal.run;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The source line of an evaluation's export, shared by every backend: read
 * the emitted artifact's {@code // <file>:<line>:<col>} provenance comment
 * above the export's publish and render that source line.
 */
final class SourceLookup {

    /** One source position, when the map sidecar names it. */
    record SourceLine(String file, int line, String text) {}

    private SourceLookup() {}

    /** The source line of {@code module.export} in the compiled directory, or null. */
    static SourceLine forExport(Path dir, String module, String export,
            String artifactText) {
        if (module == null || export == null || artifactText == null) return null;
        List<String> lines = List.of(artifactText.split("\n", -1));
        int at = -1;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if ((line.contains("publishModule(") && line.contains("\"" + export + "\""))
                    || (line.contains("__exportSurfaces") && line.contains("[\"" + export + "\"]"))
                    || (line.contains(".write(\"" + export + "\""))) {
                at = i;
                break;
            }
        }
        if (at < 0) return null;
        for (int i = at; i >= 0; i--) {
            String line = lines.get(i).trim();
            if (line.startsWith("// ")) { }
            else if (line.startsWith("-- ")) { }
            else { continue; }
            String marker = line.substring(3).trim();
            int c1 = marker.lastIndexOf(':');
            if (c1 < 0) continue;
            int c2 = marker.lastIndexOf(':', c1 - 1);
            if (c2 < 0) continue;
            String file = marker.substring(0, c2);
            int sourceLine;
            try {
                sourceLine = Integer.parseInt(marker.substring(c2 + 1, c1));
            } catch (NumberFormatException e) {
                continue;
            }
            String text = "";
            for (Path cand : candidates(dir, file)) {
                if (Files.isRegularFile(cand)) {
                    try {
                        String[] src = Files.readString(cand, StandardCharsets.UTF_8).split("\n", -1);
                        if (sourceLine >= 1 && sourceLine <= src.length) text = src[sourceLine - 1].trim();
                    } catch (IOException ignored) { }
                    break;
                }
            }
            return new SourceLine(file, sourceLine, text);
        }
        return null;
    }

    /** The artifact text of {@code module} in the compiled directory (per backend). */
    static String artifactText(Path dir, String module) {
        if (module == null) return null;
        String base = module.replace('.', '/');
        List<Path> candidates = List.of(dir.resolve(base + ".js"), dir.resolve(base + ".lua"),
            dir.resolve(base + ".java"),
            dir.resolve(jvmClassName(module) + ".java"));
        for (Path p : candidates) {
            try { if (Files.isRegularFile(p)) return Files.readString(p, StandardCharsets.UTF_8); }
            catch (IOException ignored) { }
        }
        return null;
    }

    private static String jvmClassName(String modulePath) {
        StringBuilder sb = new StringBuilder();
        for (String segment : modulePath.split("[/.]")) {
            if (segment.isEmpty()) continue;
            sb.append(Character.toUpperCase(segment.charAt(0))).append(segment.substring(1));
        }
        return sb.length() == 0 ? "Main" : sb.toString();
    }

    private static List<Path> candidates(Path dir, String file) {
        return List.of(dir.resolve(file), dir.resolve("..").resolve("..").resolve(file), Path.of(file));
    }

    /** JSON quoting for one text value. */
    static String quote(String text) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }
}
