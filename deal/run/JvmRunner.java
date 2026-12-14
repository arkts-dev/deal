package deal.run;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The JVM backend's invocation shim: the emitted {@code Main.java} is compiled
 * against the compiler's own runtime classes and a tiny generated launcher
 * calls {@code Main.dealMain()} then reads the export from
 * {@code JvmRuntime.exportSurface(module)} and invokes it with the given
 * literals.
 *
 * <p>The module loading rule is the runtime's own: {@code dealMain} publishes
 * the surfaces, {@code JvmRuntime.exportSurface(module).read(name)} returns the
 * export carrier, and a function carrier is invoked through {@code fn.invoke}.</p>
 */
final class JvmRunner {

    private JvmRunner() {}

    static int run(Path dir, String export, List<RunArgs.Arg> typedArgs, boolean json) throws IOException {
        if (export == null) {
            return runMain(dir, List.of(), json);
        }
        if (!export.contains(".")) {
            throw new RunError("deal run: expected <module>.<export>, got '" + export + "'");
        }
        int dot = export.lastIndexOf('.');
        String module = export.substring(0, dot);
        String name = export.substring(dot + 1);
        String className = jvmClassName(module);
        Path artifact = dir.resolve(className + ".java");
        if (!Files.isRegularFile(artifact)) {
            // The output holds exactly one entry artifact under the entry module's class name.
            artifact = soleJavaFile(dir);
            className = artifact.getFileName().toString().replaceFirst("\\.java$", "");
        }
        Path classes = Files.createTempDirectory("deal-run-jvm-");
        try {
            List<String> compile = new ArrayList<>(List.of("javac", "--release", "25",
                "-proc:none", "-cp", System.getProperty("java.class.path", "."),
                "-d", classes.toString()));
            compile.add(artifact.toString());
            Path launcher = classes.resolve("DealRunLauncher.java");
            Files.writeString(launcher, launcherSource(className, module, name), StandardCharsets.UTF_8);
            compile.add(launcher.toString());
            Process javac = new ProcessBuilder(compile).redirectErrorStream(true).start();
            String javacOut = new String(javac.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (javac.waitFor() != 0) {
                throw new RunError("deal run: cannot compile the JVM artifact: " + javacOut.trim());
            }
            List<String> run = new ArrayList<>(List.of("java", "-cp",
                classes + java.io.File.pathSeparator + System.getProperty("java.class.path", "."),
                "DealRunLauncher"));
            run.addAll(RunArgs.wireAll(typedArgs));
            Process process = new ProcessBuilder(run).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int status = process.waitFor();
            return emit(dir, module, name, output, status, json);
        } catch (IOException e) {
            throw new RunError("deal run: cannot run the JVM artifact: " + e.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RunError("deal run: interrupted");
        } finally {
            try (var s = Files.walk(classes)) {
                for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    /** Render the machine line of the launcher into the one output form, with the source line. */
    private static int emit(Path dir, String module, String name, String output, int status, boolean json) {
        String line = output.trim();
        if (status == 2 || !(line.startsWith("value=") || line.startsWith("failure="))) {
            if (status == 0) status = 2;
            if (json) System.out.println("{\"error\":{\"code\":\"RUN_ERROR\",\"message\":" + SourceLookup.quote(line) + "},\"exit\":" + status + "}");
            else System.err.println(line);
            return status;
        }
        SourceLookup.SourceLine source = SourceLookup.forExport(dir, module, name, SourceLookup.artifactText(dir, module));
        if (line.startsWith("failure=")) {
            String rest = line.substring("failure=".length());
            int tab = rest.indexOf('\t');
            String code = tab < 0 ? rest : rest.substring(0, tab);
            System.out.println(ResultPrinter.render(null, code, tab < 0 ? "" : rest.substring(tab + 1), source, json));
            return 1;
        }
        System.out.println(ResultPrinter.render(ResultPrinter.valueText(line), null, null, source, json));
        return 0;
    }

    private static int runMain(Path dir, List<String> trailing, boolean json) throws IOException {
        Path classes = Files.createTempDirectory("deal-run-jvm-");
        try {
            List<String> compile = new ArrayList<>(List.of("javac", "--release", "25",
                "-proc:none", "-cp", System.getProperty("java.class.path", "."),
                "-d", classes.toString()));
            try (var s = Files.list(dir)) {
                for (Path p : s.toList()) if (p.toString().endsWith(".java")) compile.add(p.toString());
            }
            Process javac = new ProcessBuilder(compile).redirectErrorStream(true).start();
            javac.getInputStream().readAllBytes();
            if (javac.waitFor() != 0) throw new RunError("deal run: cannot compile the JVM artifact");
            List<String> run = new ArrayList<>(List.of("java", "-cp",
                classes + java.io.File.pathSeparator + System.getProperty("java.class.path", "."), "Main"));
            run.addAll(trailing);
            Process process = new ProcessBuilder(run).inheritIO().start();
            return process.waitFor();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RunError("deal run: interrupted");
        } finally {
            try (var s = Files.walk(classes)) {
                for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    /** The emitted class name of one module path (mirrors JvmNames.classNameFor). */
    static String jvmClassName(String modulePath) {
        StringBuilder sb = new StringBuilder();
        for (String segment : modulePath.split("[/.]")) {
            if (segment.isEmpty()) continue;
            sb.append(Character.toUpperCase(segment.charAt(0))).append(segment.substring(1));
        }
        return sb.length() == 0 ? "Main" : sb.toString();
    }

    private static Path soleJavaFile(Path dir) throws IOException {
        try (var s = Files.list(dir)) {
            List<Path> files = s.filter(p -> p.toString().endsWith(".java")).toList();
            if (files.size() != 1) throw new RunError("deal run: expected one JVM artifact source in " + dir);
            return files.get(0);
        }
    }

    private static String launcherSource(String className, String module, String name) {
        StringBuilder sb = new StringBuilder();
        sb.append("import deal.codegen.jvm.JvmRuntime;\n");
        sb.append("public final class DealRunLauncher {\n");
        sb.append("  public static void main(String[] a) throws Exception {\n");
        sb.append("    " + className + ".dealMain();\n");
        sb.append("    Object v = JvmRuntime.exportSurface(\"" + module + "\").read(\"" + name + "\");\n");
        sb.append("    if (v instanceof JvmRuntime.FunctionValue f) {\n");
        sb.append("      Object[] argv = new Object[a.length];\n");
        sb.append("      for (int i = 0; i < a.length; i++) argv[i] = literal(a[i]);\n");
        sb.append("      String[] params = paramDescriptors(f.spec != null ? f.spec : f.signature);\n");
        sb.append("      if (params != null && params.length != argv.length) {\n");
        sb.append("        System.out.println(\"failure=E8010\\t expected \" + params.length + \" arguments, got \" + argv.length);\n");
        sb.append("        System.exit(1);\n");
        sb.append("      }\n");
        sb.append("      for (int i = 0; params != null && i < argv.length; i++) {\n");
        sb.append("        try { JvmRuntime.bcheck(params[i], \"data\", argv[i]); }\n");
        sb.append("        catch (JvmRuntime.DealError e) {\n");
        sb.append("          System.out.println(\"failure=\" + e.code + \"\\t\" + (e.getMessage() == null ? \"\" : e.getMessage()));\n");
        sb.append("          System.exit(1);\n");
        sb.append("        }\n");
        sb.append("      }\n");
        sb.append("      try {\n");
        sb.append("        Object r = f.fn.invoke(argv);\n");
        sb.append("        System.out.println(\"value=\" + String.valueOf(r));\n");
        sb.append("        return;\n");
        sb.append("      } catch (JvmRuntime.DealError e) {\n");
        sb.append("        System.out.println(\"failure=\" + e.code + \"\\t\" + (e.getMessage() == null ? \"\" : e.getMessage()));\n");
        sb.append("        System.exit(1);\n");
        sb.append("      }\n");
        sb.append("    }\n");
        sb.append("    System.out.println(\"value=\" + String.valueOf(v));\n");
        sb.append("  }\n");
        // Generated helper: escape backslash then quote for a JSON string.
        sb.append("  static String esc(String s) { return s.replace(String.valueOf((char) 92), String.valueOf((char) 92) + String.valueOf((char) 92)).replace(String.valueOf((char) 34), String.valueOf((char) 92) + String.valueOf((char) 34)); }\n");
        sb.append("  static String[] paramDescriptors(String sig) {\n");
        sb.append("    if (sig == null || sig.isEmpty() || sig.charAt(0) != '(') return null;\n");
        sb.append("    java.util.List<String> out = new java.util.ArrayList<>();\n");
        sb.append("    int depth = 0, start = 1;\n");
        sb.append("    for (int i = 1; i < sig.length(); i++) {\n");
        sb.append("      char c = sig.charAt(i);\n");
        sb.append("      if (c == '(' || c == '[') depth++;\n");
        sb.append("      else if (c == ')' || c == ']') {\n");
        sb.append("        if (c == ')' && depth == 0) { String part = sig.substring(start, i); if (!part.isEmpty()) out.add(part); return out.toArray(new String[0]); }\n");
        sb.append("        depth--;\n");
        sb.append("      } else if (c == ',' && depth == 0) { out.add(sig.substring(start, i)); start = i + 1; }\n");
        sb.append("    }\n");
        sb.append("    return null;\n");
        sb.append("  }\n");
        sb.append("  static Object literal(String text) {\n");
        sb.append("    if (text.startsWith(\"n:\")) return Double.valueOf(text.substring(2));\n");
        sb.append("    if (text.startsWith(\"b:\")) return Boolean.valueOf(text.substring(2));\n");
        sb.append("    if (text.startsWith(\"z:\")) return null;\n");
        sb.append("    return text.substring(2);\n");
        sb.append("  }\n");
        sb.append("}\n");
        return sb.toString();
    }
}
