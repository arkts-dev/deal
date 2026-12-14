package deal.run;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The JavaScript backend's invocation shim: a Node process loads the compiled
 * output through the module table, resolves the host modules the compile
 * recorded in {@code deal/hosts.json} from the caller's {@code --js-host}
 * table, calls the named export with the given literals and prints the value,
 * the failure verdict and the emitted source line.
 *
 * <p>The module loading rule is the runtime's own: one raw require per
 * compiled module, {@code deal/runtime.js} loaded through the same table, the
 * entry module's published surface read from {@code $module.exports}.</p>
 */
final class JsRunner {

    private JsRunner() {}

    static int run(Path dir, String export, List<RunArgs.Arg> typedArgs,
            boolean json, List<String> jsHosts) throws IOException {
        if (jsHosts.isEmpty() && hasHosts(dir)) {
            throw new RunError("deal run: " + dir + " requires host modules "
                + String.join(", ", hostNames(dir))
                + "; supply them with --js-host <file.js>");
        }
        // The export call form: <dir> <module>.<export>.
        if (export != null && !export.contains(".")) {
            throw new RunError("deal run: expected <module>.<export>, got '" + export + "'");
        }
        Path script = Files.createTempFile("deal-run-", ".js");
        try {
            Files.writeString(script, HOST_NODE_SHIM, StandardCharsets.UTF_8);
            ProcessBuilder builder = new ProcessBuilder("node", script.toString(),
                dir.toString(), export == null ? "" : export, json ? "1" : "0");
            builder.command().addAll(jsHosts);
            builder.command().add("--");
            builder.command().addAll(RunArgs.wireAll(typedArgs));
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
            int status = process.waitFor();
            return emit(dir, export, output, status, json);
        } catch (IOException e) {
            throw new RunError("deal run: cannot start node: " + e.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RunError("deal run: interrupted");
        } finally {
            Files.deleteIfExists(script);
        }
    }

    /** Render the machine line of the shim into the one output form, with the source line. */
    private static int emit(Path dir, String export, String output, int status, boolean json) {
        String line = output.trim();
        if (status == 2 || line.startsWith("error=") || !(line.startsWith("value=") || line.startsWith("failure="))) {
            if (status == 0) status = 2;
            if (json) System.out.println("{\"error\":{\"code\":\"RUN_ERROR\",\"message\":" + SourceLookup.quote(line) + "},\"exit\":" + status + "}");
            else System.err.println(line);
            return status;
        }
        RunResult.SourceLine source = null;
        if (export != null) {
            int dot = export.lastIndexOf('.');
            source = SourceLookup.forExport(dir, export.substring(0, dot), export.substring(dot + 1),
                SourceLookup.artifactText(dir, export.substring(0, dot)));
        }
        if (line.startsWith("failure=")) {
            String rest = line.substring("failure=".length());
            int tab = rest.indexOf('\t');
            String code = tab < 0 ? rest : rest.substring(0, tab);
            String message = tab < 0 ? "" : rest.substring(tab + 1);
            System.out.println(ResultPrinter.render(null, code, message, source, json));
            return 1;
        }
        System.out.println(ResultPrinter.render(ResultPrinter.valueText(line), null, null, source, json));
        return 0;
    }

    private static boolean hasHosts(Path dir) {
        return !hostNames(dir).isEmpty();
    }

    private static List<String> hostNames(Path dir) {
        Path sidecar = dir.resolve("deal/hosts.json");
        if (!Files.isRegularFile(sidecar)) return List.of();
        try {
            java.util.TreeSet<String> names = new java.util.TreeSet<>();
            for (String line : Files.readAllLines(sidecar, StandardCharsets.UTF_8)) {
                String[] parts = line.split("\t");
                if (parts.length == 3) names.add(parts[2]);
            }
            return List.copyOf(names);
        } catch (IOException e) {
            throw new RunError("deal run: cannot read " + sidecar + ": " + e.getMessage());
        }
    }

    /**
     * The Node side: build the module table from the output directory, merge
     * the caller's host table, require the entry, call the export, print the
     * result. The exit status is the contract: 0 value, 1 failure, 2 misuse.
     */
    private static final String HOST_NODE_SHIM = """
        'use strict';
        // The run shim: one invocation of a compiled DEAL module.
        // Usage: node shim.js <dir> <module.export|> <json:0|1> [hostFile.js ...] [--run-args <json>] -- [args...]
        const fs = require('fs'), path = require('path');
        const [dir, exportId, jsonFlag, ...rest] = process.argv.slice(2);
        const sep = rest.indexOf('--');
        const before = sep < 0 ? rest : rest.slice(0, sep);
        const wireArgs = sep < 0 ? rest : rest.slice(sep + 1);
        const json = jsonFlag === '1';
        const hostFiles = before;
        function fail(code, message) {
          process.stderr.write(message + '\\n');
          process.exit(2);
        }
        // ---- host table from the compile-time sidecar and the caller's --js-host files
        const hosts = {};
        for (const file of hostFiles) {
          let loaded;
          try { loaded = require(path.resolve(file)); }
          catch (e) { fail('RUN_HOST', 'cannot load host file ' + file + ': ' + e.message); }
          Object.assign(hosts, loaded.hosts || {});
        }
        const sidecar = path.join(dir, 'deal', 'hosts.json');
        const hostIds = new Set();
        // (importing module, emitted require text) -> host module id, from the compile-time rows.
        const requireHosts = new Map();
        if (fs.existsSync(sidecar)) {
          for (const line of fs.readFileSync(sidecar, 'utf8').split('\\n')) {
            if (!line.trim()) continue;
            const parts = line.split('\t');
            if (parts.length !== 3) continue;
            hostIds.add(parts[2]);
            requireHosts.set(parts[0] + '\u0000' + parts[1], parts[2]);
          }
        }
        for (const id of hostIds) {
          if (!(id in hosts)) fail('RUN_HOST', 'host module not supplied: ' + id + ' (pass --js-host <file.js>)');
        }
        // ---- module table: every emitted .js in the output, plus the runtime and hosts
        const sources = {};
        for (const f of fs.readdirSync(dir)) {
          if (f.endsWith('.js')) sources[f.slice(0, -3)] = fs.readFileSync(path.join(dir, f), 'utf8');
        }
        const factories = {};
        for (const [id, source] of Object.entries(sources)) {
          factories[id] = new Function('require', 'module', 'exports', 'process', 'console', source);
        }
        const cache = Object.create(null);
        function resolve(parent, name) {
          if (name === './deal/runtime' || name === 'deal/runtime.js') return 'deal/runtime';
          const host = requireHosts.get(parent + '\u0000' + name);
          if (host !== undefined) return 'host:' + host;
          for (const id of hostIds) {
            if (name === id || name === './' + id || name === '../' + id) return 'host:' + id;
          }
          if (name.startsWith('./') || name.startsWith('../')) {
            if (parent === 'deal/runtime') return name.replace(/^\\\\.\\//, '');
            const base = path.dirname(parent.replace('host:', ''));
            const joined = path.normalize(path.join(base, name)).replace(/^\\.\\//, '');
            return joined;
          }
          return name;
        }
        const runtimeBody = fs.readFileSync(path.join(dir, 'deal', 'runtime.js'), 'utf8');
        const runtimeFactory = new Function('require', 'module', 'exports', 'process', 'console', runtimeBody);
        function load(id) {
          if (id.startsWith('host:')) return hosts[id.slice(5)];
          if (Object.hasOwn(cache, id)) return cache[id].exports;
          const module = {exports: Object.create(null)};
          cache[id] = module;
          const requireFn = name => load(resolve(id, name));
          if (id === 'deal/runtime') runtimeFactory(requireFn, module, module.exports, process, console);
          else if (Object.hasOwn(factories, id)) factories[id](requireFn, module, module.exports, process, console);
          else fail('RUN_MODULE', 'module not in output: ' + id);
          return module.exports;
        }
        // ---- call
        const entryFile = exportId ? exportId.slice(0, exportId.lastIndexOf('.')) : '';
        const exportName = exportId ? exportId.slice(exportId.lastIndexOf('.') + 1) : '';
        let moduleId = exportId ? resolve('', './' + entryFile.replace(/\\./g, '/')) : '';
        if (!exportId) {
          // Plain compiled directory: the sidecar names the entry module; loading it
          // runs its initialization and its own main.
          let entryPath = null;
          if (fs.existsSync(sidecar)) {
            for (const line of fs.readFileSync(sidecar, 'utf8').split('\\n')) {
              if (line.startsWith('#entry\\t')) entryPath = line.slice(7).trim();
            }
          }
          if (entryPath) moduleId = entryPath.replace(/\\./g, '/');
          else moduleId = Object.keys(factories)[0] || '';
        }
        let mod;
        try { mod = load(moduleId); }
        catch (e) { fail('RUN_LOAD', 'cannot load module ' + moduleId + ': ' + (e && e.message || e)); }
        let value;
        if (exportId) {
          const surface = mod;
          const fn = surface[exportName];
          if (fn == null) fail('RUN_EXPORT', 'unknown export: ' + exportId);
          const argv = wireArgs.map(w => {
            if (w.startsWith('n:')) return Number(w.slice(2));
            if (w.startsWith('b:')) return w.slice(2) === 'true';
            if (w.startsWith('z:')) return null;
            return w.slice(2);
          });
          try {
            value = fn.$f ? fn.$f(...argv) : (typeof fn === 'function' ? fn(...argv) : fn);
          } catch (e) {
            const code = (e && e.$code) || 'RUN_FAILURE';
            const message = (e && e.$message) || (e && e.message) || String(e);
            process.stdout.write('failure=' + code + '\\t' + String(message).replace(/\\t/g, ' ') + '\\n');
            process.exit(1);
          }
        }
        const rendered = renderValue(value);
        process.stdout.write('value=' + rendered + '\\n');
        process.exit(0);
        // The source line of the named export: the emitter writes a
        // `// <file>:<line>:<col>` provenance comment above every op, so the
        // last one above the export's publish line names the export.
        function sourceLine(exportId) {
          if (!exportId) return null;
          const dot = exportId.lastIndexOf('.');
          const moduleFile = exportId.slice(0, dot).replace(/\\./g, '/');
          const name = exportId.slice(dot + 1);
          const artPath = path.join(dir, moduleFile + '.js');
          try {
            if (!fs.existsSync(artPath)) return null;
            const lines = fs.readFileSync(artPath, 'utf8').split('\\n');
            const at = lines.findIndex(l => l.includes('$rt.publishModule(') && l.includes('"' + name + '"'));
            if (at < 0) return null;
            // The publish line names the function constant; its definition line
            // carries the export's own provenance comment.
            const pub = /publishModule\\([^,]+,\\s*"[^"]+",\\s*(\\$[A-Za-z0-9_]+)\\)/.exec(lines[at]);
            let anchor = at;
            if (pub) {
              const defAt = lines.findIndex(l => l.includes(' = $rt.function(') && l.includes('function ' + name + '$f('));
              if (defAt >= 0) anchor = defAt;
            }
            for (let i = anchor; i >= 0; i--) {
              const m = /^\\s*\\/\\/ (.+):(\\d+):(\\d+)\\s*$/.exec(lines[i]);
              if (m) {
                const file = m[1], line = Number(m[2]);
                let text = '';
                for (const cand of [path.resolve(dir, '..', '..', file), path.join(dir, file), file]) {
                  if (fs.existsSync(cand)) { text = (fs.readFileSync(cand, 'utf8').split('\\n')[line - 1] || '').trim(); break; }
                }
                return {file, line, text};
              }
            }
            return null;
          } catch (e) { return null; }
        }
        function renderValue(v) {
          if (v === null || v === undefined) return String(v);
          if (typeof v === 'number' || typeof v === 'boolean' || typeof v === 'string') return String(v);
          try { return JSON.stringify(v); } catch (e) { return String(v); }
        }
        """;
}
