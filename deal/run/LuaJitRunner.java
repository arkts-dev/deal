package deal.run;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The LuaJIT backend's invocation shim: a Lua chunk loads the compiled module
 * (the compiled chunk publishes its export surface on {@code dofile}),
 * defers the chunk-end {@code main} when a named export is called, calls the
 * export with the given literals and prints the value or the DEAL failure.
 *
 * <p>The chunk loading rule is the runtime's own: the artifact root is on
 * {@code package.path} so {@code deal.runtime} and the compiled module
 * imports resolve exactly as the emitted chunk expects.</p>
 */
final class LuaJitRunner {

    private LuaJitRunner() {}

    static int run(Path dir, String export, List<RunArgs.Arg> typedArgs, boolean json) throws IOException {
        if (export == null) {
            // Plain compiled directory: run the entry chunk's own main.
            return runChunk(dir, null, null, List.of(), json);
        }
        if (!export.contains(".")) {
            throw new RunError("deal run: expected <module>.<export>, got '" + export + "'");
        }
        int dot = export.lastIndexOf('.');
        String module = export.substring(0, dot);
        String name = export.substring(dot + 1);
        return runChunk(dir, module, name, RunArgs.wireAll(typedArgs), json);
    }

    private static int runChunk(Path dir, String module, String export,
            List<String> args, boolean json) throws IOException {
        Path script = Files.createTempFile("deal-run-", ".lua");
        try {
            Files.writeString(script, LUA_SHIM, StandardCharsets.UTF_8);
            ProcessBuilder builder = new ProcessBuilder("luajit", script.toString(),
                dir.toString(), module == null ? "" : module,
                export == null ? "" : export);
            builder.command().add("--");
            builder.command().addAll(args);
            if (module != null) {
                builder.environment().put("DEAL_DEFER_MAIN", "1");
            }
            builder.redirectErrorStream(true);
            builder.environment().put("LUA_PATH",
                dir.toString() + "/?.lua;" + dir.toString() + "/?/init.lua;;");
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
            int status = process.waitFor();
            return emit(dir, module, export, output, status, json);
        } catch (IOException e) {
            throw new RunError("deal run: cannot start luajit: " + e.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RunError("deal run: interrupted");
        } finally {
            Files.deleteIfExists(script);
        }
    }

    /** Render the machine line of the shim into the one output form, with the source line. */
    private static int emit(Path dir, String module, String export, String output, int status, boolean json) {
        String line = output.trim();
        if (status == 0 && line.isEmpty() && export == null) {
            System.out.println(ResultPrinter.render("undefined", null, null, null, json));
            return 0;
        }
        if (status == 2 || !(line.startsWith("value=") || line.startsWith("failure="))) {
            if (status == 0) status = 2;
            if (json) System.out.println("{\"error\":{\"code\":\"RUN_ERROR\",\"message\":" + SourceLookup.quote(line) + "},\"exit\":" + status + "}");
            else System.err.println(line);
            return status;
        }
        SourceLookup.SourceLine source = export == null ? null
            : SourceLookup.forExport(dir, module, export, SourceLookup.artifactText(dir, module));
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

    /**
     * The Lua side: {@code dofile} the module chunk (it publishes
     * {@code __exportSurfaces[module]} and returns it), call the export,
     * render the result or the DEAL failure. Exit status: 0 value, 1
     * failure, 2 misuse.
     */
    private static final String LUA_SHIM = """
        local dir, moduleName, exportName = arg[1], arg[2], arg[3]
        local sep = 4
        package.path = dir .. "/?.lua;" .. dir .. "/?/init.lua;" .. package.path
        local function fail(code, message)
          io.stderr:write(message .. "\\n")
          os.exit(2)
        end
        local function render(v)
          if v == nil then return "nil" end
          local t = type(v)
          if t == "number" or t == "boolean" or t == "string" then return tostring(v) end
          return "<" .. t .. ">"
        end
        local function decode(text)
          local tag = text:sub(1, 2)
          if tag == "n:" then return tonumber(text:sub(3)) end
          if tag == "b:" then return text:sub(3) == "true" end
          if tag == "z:" then return nil end
          return text:sub(3)
        end
        if moduleName == "" then
          -- Plain compiled directory: run the chunk's own main, exactly as emitted.
          local entryFile = dir .. "/main.lua"
          if not io.open(entryFile) then fail("RUN_MODULE", "no main.lua in " .. dir) end
          dofile(entryFile)
          os.exit(0)
        end
        local ok, chunk = pcall(dofile, dir .. "/" .. moduleName .. ".lua")
        if not ok then fail("RUN_LOAD", tostring(chunk)) end
        -- With DEAL_DEFER_MAIN=1 the chunk publishes its surfaces and leaves
        -- module initialization to the driver: run it exactly once.
        if type(__dealMain) == "function" then
          local mainOk, mainErr = pcall(__dealMain)
          if not mainOk then fail("RUN_LOAD", tostring(mainErr)) end
        end
        local entry = chunk
        local fn = entry[exportName]
        if fn == nil then fail("RUN_EXPORT", "unknown export: " .. moduleName .. "." .. exportName) end
        local argv = {}
        for i = sep + 1, #arg do
          argv[#argv + 1] = decode(arg[i])
        end
        -- Check each argument against the export's declared parameter
        -- descriptors through the runtime's own checker, as the host-call
        -- boundary does: a wrong type is the same DEAL failure on every backend.
        local rt = require("deal.runtime")
        local function paramDescriptors(sig)
          if type(sig) ~= "string" then return nil end
          local open = sig:find("(", 1, true)
          if not open or sig:sub(1, open - 1) ~= "" then return nil end
          local depth, start = 0, open + 1
          local out = {}
          for i = start, #sig do
            local c = sig:sub(i, i)
            if c == "(" or c == "[" or c == "?" or c == "!" or c == "-" then
              if c == "(" or c == "[" then depth = depth + 1 end
            elseif c == ")" or c == "]" then
              if c == ")" and depth == 0 then
                local part = sig:sub(start, i - 1)
                if part ~= "" then out[#out + 1] = part end
                return out
              end
              depth = depth - 1
            elseif c == "," and depth == 0 then
              out[#out + 1] = sig:sub(start, i - 1)
              start = i + 1
            end
          end
          return nil
        end
        local descriptors = paramDescriptors(fn.sig)
        if descriptors ~= nil and #argv ~= #descriptors then
          io.write("failure=E8010\\t" .. ("expected " .. #descriptors .. " arguments, got " .. #argv) .. "\\n")
          os.exit(1)
        end
        for i = 1, #argv do
          local okCheck, checked = pcall(rt.check_type, descriptors[i], argv[i], "host", 0, 0)
          if not okCheck then
            io.write("failure=" .. tostring(checked.code or "E8001") .. "\\t" .. tostring(checked.message or checked) .. "\\n")
            os.exit(1)
          end
        end
        local called, value = pcall(function() return fn.f(unpack(argv)) end)
        if not called then
          local e = value
          if type(e) == "table" and e.code ~= nil then
            io.write("failure=" .. tostring(e.code) .. "\\t" .. tostring(e.message or ""):gsub("\\t", " ") .. "\\n")
            os.exit(1)
          end
          fail("RUN_FAILURE", tostring(e))
        end
        io.write("value=" .. render(value) .. "\\n")
        os.exit(0)
        """;
}
