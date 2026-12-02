package deal.test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Exercises the actual runner with controlled suite processes, not source assertions. */
public final class GateRunnerTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("temporary-probe")) {
            Path root = Path.of(System.getProperty("java.io.tmpdir"));
            check(root.isAbsolute() && root.equals(Path.of(System.getenv("TMPDIR"))),
                "JVM temporary root matches the suite environment");
            check(System.getenv("TMP").equals(root.toString())
                && System.getenv("TEMP").equals(root.toString()), "native temp variables agree");
            Path own = Files.createTempDirectory("boundary-corpus-");
            // Every simultaneously running suite deliberately uses the same prefix.
            try (var listing = Files.list(root)) {
                check(listing.filter(p -> p.getFileName().toString().startsWith("boundary-corpus-"))
                    .count() == 1, "suite cannot observe another suite's scratch directories");
            }
            Files.writeString(Path.of("markers", "temp-" + args[1]), root.toString());
            Files.delete(own);
            return;
        }
        Path scratch = Files.createTempDirectory("gate-runner-controls-");
        try {
            Path tools = Files.createDirectories(scratch.resolve("tools"));
            Path bin = Files.createDirectories(scratch.resolve("bin"));
            Files.createDirectories(scratch.resolve("deal"));
            Files.createDirectories(scratch.resolve("test"));
            Files.copy(Path.of("run_tests.sh"), scratch.resolve("run_tests.sh"));
            Files.copy(Path.of("tools/tool-preflight.sh"), tools.resolve("tool-preflight.sh"));
            tools.resolve("tool-preflight.sh").toFile().setExecutable(true);
            for (String name : List.of("javac", "luajit", "node", "gcc", "clang")) {
                executable(bin.resolve(name), "#!/bin/bash\nexit 0\n");
            }
            executable(bin.resolve("java"), """
                #!/bin/bash
                set -e
                name="${!#}"
                temporary=""
                for argument in "$@"; do
                  case "$argument" in -Djava.io.tmpdir=*) temporary="$argument";; esac
                done
                test -n "$temporary"
                mkdir -p markers running
                "$REAL_JAVA" "$temporary" -cp "$CONTROL_CLASSPATH" deal.test.GateRunnerTest temporary-probe "$name"
                # A child found through PATH must keep its parent's root and launcher.
                if [[ "$name" != child-* ]]; then
                  java -cp build "child-$name"
                  test "$(< "markers/temp-$name")" = "$(< "markers/temp-child-$name")"
                else
                  exit 0
                fi
                touch "markers/$name" "running/$$"
                echo "$name" >> starts
                trap 'rm -f "running/$$"' EXIT
                if [ "${CONTROL_PARALLEL:-0}" = 1 ] && [[ "$name" = first || "$name" = third ]]; then
                  # Observe concurrent admission, not accidental overlap of short sleeps.
                  while [ ! -f markers/first ] || [ ! -f markers/third ]; do sleep .01; done
                fi
                count=$(find running -type f | wc -l)
                if [ "$count" -gt 2 ]; then echo budget-exceeded; exit 9; fi
                echo "executed:$name active=$count"
                if [ "${CONTROL_PARALLEL:-0}" = 1 ] && [[ "$name" = first || "$name" = third ]]; then
                  touch "markers/observed-$name"
                  while [ ! -f markers/observed-first ] || [ ! -f markers/observed-third ]; do sleep .01; done
                fi
                if [ "$name" = fail ]; then
                  while [ ! -f markers/peer ]; do sleep .01; done
                  exit 7
                fi
                if [ "$name" = peer ]; then sleep 30; else sleep .1; fi
                """);
            Files.writeString(tools.resolve("gate-manifest.sh"), """
                TEST_MAINS=(
                  'fg|short|java -ea -cp build second'
                  'bg|long|java -ea -cp build first'
                  'fg|short|java -ea -cp build fourth'
                  'bg|long|java -ea -cp build third'
                )
                """);
            // The coverage marker must no longer silently override the suite budget.
            Map<String, String> env = Map.of("PATH", bin + ":" + System.getenv("PATH"),
                "DEAL_COVERAGE_AGENT", "isolated-by-launcher", "CONTROL_PARALLEL", "1",
                // The controlled runner has stub compilers and no production
                // classes; it must not inherit the real gate's preparation hook.
                "DEAL_COVERAGE_JACOCO", "",
                "REAL_JAVA", Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "CONTROL_CLASSPATH", java.util.Arrays.stream(System.getProperty("java.class.path")
                    .split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)))
                    .map(p -> Path.of(p).toAbsolutePath().toString())
                    .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator)));
            var passed = BoundedProcess.runCaptured(
                List.of("/bin/bash", "run_tests.sh", "--jobs", "2"), scratch, env);
            check(passed.exitCode() == 0, "successful selection passes: " + passed);
            check(passed.stdout().contains("active=2"),
                "coverage marker preserves requested parallel suite budget: " + passed);
            for (String name : List.of("first", "second", "third", "fourth")) {
                check(passed.stdout().contains("executed:" + name), "every suite executes: " + name);
            }
            check(passed.stdout().contains("Selected Tests Passed"), "selected success is explicit");
            check(passed.stdout().lines().anyMatch(line -> line.equals("=== Selected Tests Passed ===")),
                "success reports the executed selection without obsolete omission warnings");
            check(new java.util.HashSet<>(Files.readAllLines(scratch.resolve("starts")).subList(0, 2))
                .equals(java.util.Set.of("first", "third")), "long lanes get the first bounded slots");
            checkTemporaryRoots(scratch, List.of("first", "second", "third", "fourth"));
            Files.delete(scratch.resolve("starts"));
            var serialEnv = new java.util.HashMap<>(env);
            serialEnv.put("CONTROL_PARALLEL", "0");
            var serial = BoundedProcess.runCaptured(
                List.of("/bin/bash", "run_tests.sh", "--jobs", "1"), scratch, serialEnv);
            check(serial.exitCode() == 0 && !serial.stdout().contains("active=2"),
                "one job is strictly sequential: " + serial);
            check(Files.readAllLines(scratch.resolve("starts")).equals(
                List.of("first", "third", "second", "fourth")),
                "priority is stable and every remaining suite executes exactly once");
            checkTemporaryRoots(scratch, List.of("first", "second", "third", "fourth"));
            for (String tool : List.of("node", "luajit")) {
                executable(bin.resolve(tool), """
                    #!/bin/bash
                    set -e
                    test "$TMPDIR" = "$TMP" && test "$TMPDIR" = "$TEMP"
                    java -cp build "child-$1"
                    echo "executed:$1"
                    """);
            }
            Files.writeString(tools.resolve("gate-manifest.sh"), """
                TEST_MAINS=(
                  'node|node temp|node shell-node'
                  'luajit|lua temp|luajit shell-lua'
                )
                """);
            var scripts = BoundedProcess.runCaptured(
                List.of("/bin/bash", "run_tests.sh", "--jobs", "2"), scratch, env);
            check(scripts.exitCode() == 0, "script suites propagate temp roots to Java children: " + scripts);
            checkTemporaryRoots(scratch, List.of("child-shell-node", "child-shell-lua"));
            Files.writeString(tools.resolve("gate-manifest.sh"), """
                TEST_MAINS=(
                  'bg|negative|java -ea -cp build fail'
                  'fg|peer|java -ea -cp build peer'
                  'fg|not admitted|java -ea -cp build forbidden'
                )
                """);
            var failed = BoundedProcess.runCaptured(
                List.of("/bin/bash", "run_tests.sh", "--jobs", "2"), scratch, env);
            check(failed.exitCode() == 7, "suite failure is the gate's status: " + failed);
            check(failed.stdout().contains("executed:fail"), "failure output is retained");
            check(!failed.stdout().contains("Selected Tests Passed"), "failure never prints success");
            check(!Files.exists(scratch.resolve("markers/forbidden")), "failure stops admission");
            checkTemporaryRoots(scratch, List.of("fail", "peer"));
            Files.writeString(tools.resolve("gate-manifest.sh"), """
                TEST_MAINS=('fg|interrupted|java -ea -cp build peer')
                """);
            Files.delete(scratch.resolve("markers/peer"));
            var interrupted = BoundedProcess.runCaptured(List.of("/bin/bash", "-c", """
                bash run_tests.sh --jobs 1 &
                runner=$!
                while [ ! -f markers/peer ]; do
                  kill -0 "$runner" || exit 99
                  sleep .01
                done
                kill -TERM "$runner"
                wait "$runner"
                """), scratch, env);
            check(interrupted.exitCode() == 143, "termination retains signal status: " + interrupted);
            checkTemporaryRoots(scratch, List.of("peer"));
            var invalid = BoundedProcess.runCaptured(
                List.of("/bin/bash", "run_tests.sh", "--jobs", "0"), scratch, env);
            check(invalid.exitCode() == 2, "invalid budget fails before building");
        } finally {
            try (var paths = Files.walk(scratch)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
        var coverage = BoundedProcess.runCaptured(
            List.of("python3", "test/coverage_controls.py"), Path.of("."), Map.of());
        check(coverage.exitCode() == 0, "coverage workflow controls: " + coverage);
        System.out.println("Gate runner controls: passed");
    }

    private static void checkTemporaryRoots(Path scratch, List<String> names) throws Exception {
        var roots = new java.util.HashSet<Path>();
        for (String name : names) {
            Path root = Path.of(Files.readString(scratch.resolve("markers/temp-" + name)));
            check(roots.add(root), "every suite has a distinct temporary root: " + name);
            check(!Files.exists(root), "suite temporary root removed: " + root);
        }
        try (var listing = Files.list(scratch.resolve("build"))) {
            check(listing.noneMatch(p -> p.getFileName().toString().startsWith("suite-tmp-")),
                "success and failure clean the gate's owned temporary tree");
        }
    }

    private static void executable(Path file, String text) throws Exception {
        Files.writeString(file, text);
        if (!file.toFile().setExecutable(true)) throw new AssertionError("cannot make tool executable");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
