package deal.test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The {@code compile} + {@code run} CLI contract: two backend-neutral verbs,
 * backend-qualified options, the removed spellings, and the run exit-status
 * rows.
 */
public final class RunCommandTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("deal-run-cli-");
        try {
            runContract(root);
        } finally {
            delete(root);
        }
        System.out.println();
        System.out.println("Passed: " + passed + ", Failed: " + failed);
        if (failed > 0) System.exit(1);
    }

    private record Captured(int exitCode, String out, String err) {}

    private static Captured capture(String... args) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalOut = System.out, originalErr = System.err;
        int exitCode;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            exitCode = deal.Main.run(args);
            System.out.flush();
            System.err.flush();
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        return new Captured(exitCode, out.toString(StandardCharsets.UTF_8).trim(),
            err.toString(StandardCharsets.UTF_8).trim());
    }

    private static void runContract(Path root) throws Exception {
        Path project = Files.createDirectories(root.resolve("proj/src"));
        Files.writeString(root.resolve("proj/deal.json"),
            "{\"languageVersion\":\"1.6\",\"moduleRoots\":[\"src\"]}");
        Files.writeString(project.resolve("main.deal"), """
            export function twice(a: number): number { return a + a; }
            export function main(): void { return; }
            """);
        String entry = project.resolve("main.deal").toString();
        Path out = root.resolve("out");

        // The removed spellings and wrong verbs.
        Captured lua = capture("compile", entry, "--backend", "lua", "--output", out.toString());
        check(lua.exitCode() == 1 && lua.err().contains("lua"),
            "the removed lua backend spelling is rejected: " + lua.err());
        Captured nativeVerb = capture("native", "build", entry);
        check(nativeVerb.exitCode() == 1 && nativeVerb.err().contains("unknown command 'native'"),
            "the removed native verb is rejected: " + nativeVerb.err());
        Captured llvmOptNoBackend = capture("compile", entry, "--llvm-opt-level", "0");
        check(llvmOptNoBackend.exitCode() == 1
                && llvmOptNoBackend.err().contains("--llvm-* options require --backend llvm"),
            "an --llvm-* option without --backend llvm is rejected: " + llvmOptNoBackend.err());
        Captured oldHost = capture("compile", entry, "--host", "x.c");
        check(oldHost.exitCode() == 1 && oldHost.err().contains("--llvm-host"),
            "the unqualified --host spelling is rejected with the qualified name: " + oldHost.err());

        // compile + hosts sidecar
        Captured compiled = capture("compile", entry, "--backend", "js", "--output", out.toString());
        check(compiled.exitCode() == 0, "js compile succeeds: " + compiled.err());
        Path sidecar = out.resolve("deal/hosts.json");
        check(Files.isRegularFile(sidecar), "the hosts sidecar is written beside the output");

        // run on a compiled directory: export call with scalar arg
        Captured call = capture("run", out.toString(), "main.twice", "--", "2.5");
        check(call.exitCode() == 0, "deal run calls the export: " + call.err() + call.out());
        check(call.out().contains("value=5"), "the scalar result is the exported value: " + call.out());
        check(call.out().contains("line=") && call.out().contains("main.deal"),
            "the source line names the export: " + call.out());

        Captured jsonCall = capture("run", out.toString(), "main.twice", "--json", "--", "2.5");
        check(jsonCall.exitCode() == 0 && jsonCall.out().contains("\"value\":\"5\""),
            "the json result carries the value: " + jsonCall.out());
        check(jsonCall.out().contains("\"source\"") && jsonCall.out().contains("main.deal"),
            "the json result carries the source line: " + jsonCall.out());

        // unknown export -> operational error, exit 2
        Captured unknown = capture("run", out.toString(), "main.absent");
        check(unknown.exitCode() == 2, "an unknown export is an operational error: " + unknown.exitCode());
        check(unknown.out().contains("unknown export") || unknown.err().contains("unknown export"),
            "the unknown export is named: " + unknown.out() + unknown.err());

        // no host imports in this tiny project: the call works without a host table
        Captured noHost = capture("run", out.toString(), "main.twice", "--", "1");
        check(noHost.exitCode() == 0, "a project without host imports runs without --js-host: " + noHost.exitCode() + " " + noHost.out());

        // source-entry form
        Path srcOut = root.resolve("src-out");
        Captured fromSource = capture("run", entry, "--backend", "js", "--output", srcOut.toString(),
            "--json", "main.twice", "--", "3");
        check(fromSource.exitCode() == 0 && fromSource.out().contains("\"value\":\"6\""),
            "deal run on a source entry compiles and runs: " + fromSource.err() + fromSource.out());

        // --backend disagreement with the compiled output -> operational error
        Captured wrongBackend = capture("run", out.toString(), "--backend", "jvm", "main.twice");
        check(wrongBackend.exitCode() == 2, "a --backend disagreeing with the output is an operational error");
        check(wrongBackend.err().contains("disagrees"), "the disagreement is named: " + wrongBackend.err());

        // a wrong-typed argument is the same DEAL failure on every backend
        Captured jsBadArg = capture("run", out.toString(), "main.twice", "--run-args", "[\"abc\"]");
        check(jsBadArg.exitCode() == 1 && jsBadArg.out().contains("failure=E8001"),
            "js reports the typed failure for a wrong argument: " + jsBadArg.out());
        Captured jsBadArgText = capture("run", out.toString(), "main.twice", "--", "abc");
        check(jsBadArgText.out().contains("line="), "the failure text carries the source line: " + jsBadArgText.out());

        // compile-only flags are refused on a compiled directory
        Captured dirCompileFlag = capture("run", out.toString(), "--dump-ir", "main.twice");
        check(dirCompileFlag.exitCode() == 2 && dirCompileFlag.err().contains("source entry"),
            "a compile-only flag on a compiled directory is refused by name: " + dirCompileFlag.err());

        // --json carries exit 0 and the source line
        check(jsonCall.out().contains("\"exit\":0"), "the json result carries exit 0: " + jsonCall.out());

        // plain compiled directory (form 1): runs the entry module's main
        Captured plainDir = capture("run", out.toString());
        check(plainDir.exitCode() == 0, "deal run <dir> runs the compiled directory: " + plainDir.err() + plainDir.out());
        Captured plainVerbose = capture("run", out.toString(), "--verbose");
        check(plainVerbose.out().contains("Backend: js"), "--verbose reports the detected backend: " + plainVerbose.out());

        // LuaJIT backend: compile, run export, run plain, json exit
        Path luaOut = root.resolve("lua-out");
        Captured luaCompile = capture("compile", entry, "--backend", "luajit", "--output", luaOut.toString());
        check(luaCompile.exitCode() == 0, "luajit compile succeeds: " + luaCompile.err());
        if (luaCompile.exitCode() == 0) {
            Captured luaCall = capture("run", luaOut.toString(), "main.twice", "--", "2.5");
            check(luaCall.exitCode() == 0 && luaCall.out().contains("value=5"),
                "the luajit runner calls the export: " + luaCall.out() + luaCall.err());
            Captured luaJson = capture("run", luaOut.toString(), "main.twice", "--json", "--", "2.5");
            check(luaJson.out().contains("\"value\":\"5\"") && luaJson.out().contains("\"exit\":0"),
                "the luajit json result carries value and exit: " + luaJson.out());
            Captured luaPlain = capture("run", luaOut.toString());
            check(luaPlain.exitCode() == 0, "deal run on a luajit directory runs main: " + luaPlain.err());
            Captured luaBad = capture("run", luaOut.toString(), "main.twice", "--run-args", "[\"abc\"]");
            check(luaBad.exitCode() == 1 && luaBad.out().contains("failure=E8001"),
                "luajit reports the same typed failure: " + luaBad.out());
            Captured luaText = capture("run", luaOut.toString(), "main.twice", "--", "2.5");
            check(luaText.out().contains("line="), "the luajit result carries the source line: " + luaText.out());
        }

        // JVM backend: compile, run export, run plain, json exit
        Path jvmOut = root.resolve("jvm-out");
        Captured jvmCompile = capture("compile", entry, "--backend", "jvm", "--output", jvmOut.toString());
        check(jvmCompile.exitCode() == 0, "jvm compile succeeds: " + jvmCompile.err());
        if (jvmCompile.exitCode() == 0) {
            Captured jvmCall = capture("run", jvmOut.toString(), "main.twice", "--", "2.5");
            check(jvmCall.exitCode() == 0 && jvmCall.out().contains("value=5"),
                "the jvm runner calls the export: " + jvmCall.out() + jvmCall.err());
            Captured jvmJson = capture("run", jvmOut.toString(), "main.twice", "--json", "--", "2.5");
            check(jvmJson.out().contains("\"value\":") && jvmJson.out().contains("\"exit\":0"),
                "the jvm json result carries value and exit: " + jvmJson.out());
            Captured jvmPlain = capture("run", jvmOut.toString());
            check(jvmPlain.exitCode() == 0, "deal run on a jvm directory runs main: " + jvmPlain.err());
            Captured jvmBad = capture("run", jvmOut.toString(), "main.twice", "--run-args", "[\"abc\"]");
            check(jvmBad.exitCode() == 1 && jvmBad.out().contains("failure=E8001"),
                "jvm reports the same typed failure: " + jvmBad.out());
            Captured jvmText = capture("run", jvmOut.toString(), "main.twice", "--", "2.5");
            check(jvmText.out().contains("line="), "the jvm result carries the source line: " + jvmText.out());
        }
        // source-entry form for the other backends
        Path luaSrc = root.resolve("lua-src-out");
        Captured luaFromSrc = capture("run", entry, "--backend", "luajit", "--output", luaSrc.toString(),
            "main.twice", "--", "2.5");
        check(luaFromSrc.exitCode() == 0 && luaFromSrc.out().contains("value=5"),
            "deal run on a luajit source entry compiles and runs: " + luaFromSrc.out() + luaFromSrc.err());
        Path jvmSrc = root.resolve("jvm-src-out");
        Captured jvmFromSrc = capture("run", entry, "--backend", "jvm", "--output", jvmSrc.toString(),
            "main.twice", "--", "2.5");
        check(jvmFromSrc.exitCode() == 0 && jvmFromSrc.out().contains("value=5"),
            "deal run on a jvm source entry compiles and runs: " + jvmFromSrc.out() + jvmFromSrc.err());

        // LLVM product exit status is the program's own (skipped when the pinned toolchain is absent).
        Path llvmOut = root.resolve("llvm-out");
        Captured llvmCompile = capture("compile", entry, "--backend", "llvm", "--output", llvmOut.toString());
        if (llvmCompile.exitCode() == 0) {
            Path productDir = root.resolve("proj/build/native/native");
            Captured llvmRun = capture("run", productDir.toString());
            check(llvmRun.exitCode() == 0, "deal run on the linked product returns its status: " + llvmRun.err());
            Captured llvmJson = capture("run", productDir.toString(), "--json");
            check(llvmJson.out().contains("\"exit\":0"), "the llvm json result carries exit: " + llvmJson.out());
            Captured llvmMisuse = capture("run", productDir.toString(), "main.twice");
            check(llvmMisuse.exitCode() == 2 && llvmMisuse.err().contains("linked llvm product"),
                "an export name on an llvm product is named misuse: " + llvmMisuse.err());
            Path llvmSrcOut = root.resolve("llvm-src-out");
            Captured llvmFromSrc = capture("run", entry, "--backend", "llvm", "--output", llvmSrcOut.toString());
            check(llvmFromSrc.exitCode() == 0,
                "deal run on an llvm source entry links and runs the product: " + llvmFromSrc.out() + llvmFromSrc.err());
        } else {
            check(llvmCompile.err().contains("clang") || llvmCompile.err().contains("native"),
                "without the pinned clang the llvm compile fails closed by name: " + llvmCompile.err());
        }
    }

    private static void check(boolean condition, String message) {
        if (condition) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + message);
        }
    }

    private static void delete(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var s = Files.walk(root)) {
            for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }
}
