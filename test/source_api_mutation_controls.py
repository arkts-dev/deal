#!/usr/bin/env python3
"""Compare source-API fault detection on identical production mutants; no source edits.

Usage: python3 test/source_api_mutation_controls.py --classes /tmp/plain-classes \
    --baseline 00d69b1d --output /tmp/source-api-mutations
Classes must contain plain production and all Java test dependencies. Java 25 is
required for tests; each mutant compiles with --release 21. Outputs are scratch.
Every mutant is reported, including survivors; compile/timeout errors invalidate
measurement rather than counting as detections. No runtime mutation hooks.
"""
import argparse
from pathlib import Path
import subprocess
import re

ROOT = Path(__file__).resolve().parents[1]
# Fixed panel: both producers x both ownership violations, plus loss of each
# basic effect channel. Do not select or discard mutants based on test results.
MUTANTS = {
    "object-immutable": ("state.initialize(slot,v);", "state.heap.put(slot,Set.copyOf(v));"),
    "array-immutable": ("state.initialize(slot,items);", "state.heap.put(slot,Set.copyOf(items));"),
    "object-shared-origins": ("state.initialize(slot,v);", "state.heap.put(slot,v);"),
    "object-empty-immutable": ("state.initialize(slot,v);", "state.heap.put(slot,v.isEmpty()?Set.of():new LinkedHashSet<>(v));"),
    "lost-writes": ("writes.addAll(slots);", "/* lost writes */"),
    "lost-reads": ("reads.addAll(slots);", "/* lost reads */"),
    "lost-returns": ("return Set.copyOf(returned);", "return Set.of();"),
    "lost-escapes": ("escapes.addAll(paths);", "/* lost escapes */"),
}


def command(args, log, timeout=120):
    with log.open("w") as output:
        result = subprocess.run(args, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT, timeout=timeout)
    return result.returncode


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--classes", type=Path, required=True)
    parser.add_argument("--baseline", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    classes = args.classes.resolve()
    args.output.mkdir(parents=True, exist_ok=False)
    output = args.output.resolve()
    baseline = output / "baseline"
    baseline.mkdir()
    baseline_source = baseline / "CompilerSourceApiTest.java"
    baseline_source.write_bytes(subprocess.check_output(["git", "show", f"{args.baseline}:test/CompilerSourceApiTest.java"], cwd=ROOT))
    if command(["javac", "--release", "25", "-proc:none", "-cp", str(classes), "-d", str(baseline), str(baseline_source)], output / "baseline-compile.log"):
        raise SystemExit("Baseline test compilation failed")
    implementation = (ROOT / "deal/amend/EffectAnalysis.java").read_text()
    # Widen only the generic value type so illegal immutable/shared sets can be
    # injected. This does not itself change executable behavior.
    implementation = implementation.replace("Map<AccessPath,LinkedHashSet<AccessPath>> heap", "Map<AccessPath,Set<AccessPath>> heap")
    scores = dict(baseline=0, revised=0)
    ownership = dict(baseline=0, revised=0)
    for name, (old, new) in {"unmutated": ("", ""), **MUTANTS}.items():
        work = output / name
        work.mkdir()
        source = work / "EffectAnalysis.java"
        if old:
            if old not in implementation:
                raise SystemExit(f"Mutation site missing: {name}")
            text = implementation.replace(old, new)
        else:
            text = implementation
        source.write_text(text)
        if command(["javac", "--release", "21", "-proc:none", "-cp", str(classes), "-d", str(work), str(source)], work / "compile.log"):
            raise SystemExit(f"Invalid mutant compilation: {name}")
        results = []
        for suite in scores:
            cp = f"{baseline}:{work}:{classes}" if suite == "baseline" else f"{work}:{classes}"
            log = work / f"{suite}.log"
            status = command(["java", "-ea", "-cp", cp, "deal.test.CompilerSourceApiTest"], log)
            if not old:
                if status:
                    raise SystemExit(f"Unmutated {suite} failed; measurement invalid: {log}")
                results.append(f"{suite}=PASS")
            else:
                if status and not any(marker in log.read_text() for marker in ("java.lang.AssertionError", "java.lang.UnsupportedOperationException")):
                    raise SystemExit(f"Non-assertion process failure: {log}")
                scores[suite] += bool(status)
                if name.startswith(("object-", "array-")):
                    ownership[suite] += bool(status)
                results.append(f"{suite}={'DETECTED' if status else 'SURVIVED'}")
        print(name + ": " + " ".join(results), flush=True)
    for suite, detected in scores.items():
        print(f"{suite} mutation score: {detected}/{len(MUTANTS)} = {detected/len(MUTANTS):.1%}")
    for suite, detected in ownership.items():
        print(f"{suite} heap-ownership fault detection: {detected}/4 = {detected/4:.1%}")
    escaped = {suite: len(MUTANTS)-detected for suite, detected in scores.items()}
    print(f"Escaped seeded defects: baseline={escaped['baseline']}/{len(MUTANTS)}, revised={escaped['revised']}/{len(MUTANTS)}")
    counts = {}
    for suite in scores:
        match = re.search(r"CompilerSourceApiTest: (\d+) checks passed", (output / "unmutated" / f"{suite}.log").read_text())
        if match is None:
            raise SystemExit(f"Missing assertion count: {suite}")
        counts[suite] = int(match[1])
    print(f"Executed checks: baseline={counts['baseline']}, revised={counts['revised']}")
    if counts['revised']*2 > counts['baseline']:
        raise SystemExit("Check reduction is less than 2x")
    if not ownership['baseline'] or ownership['revised'] < 2*ownership['baseline']:
        raise SystemExit("Heap-ownership fault detection improvement is less than 2x")
    if not escaped['baseline'] or escaped['revised']*2 > escaped['baseline']:
        raise SystemExit("Escaped-defect reduction is less than 2x")


if __name__ == "__main__":
    main()
