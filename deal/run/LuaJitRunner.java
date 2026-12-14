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

    static int run(Path dir, String export, List<String> args, List<String> trailing,
            String runArgs, boolean json) throws IOException {
        if (export == null) {
            // Plain compiled directory: run the entry chunk's own main.
            return runChunk(dir, null, null, trailing, json);
        }
        if (!export.contains(".")) {
            throw new RunError("deal run: expected <module>.<export>, got '" + export + "'");
        }
        int dot = export.lastIndexOf('.');
        String module = export.substring(0, dot);
        String name = export.substring(dot + 1);
        java.util.List<String> argv = new java.util.ArrayList<>(args);
        argv.addAll(trailing);
        if (runArgs != null && argv.isEmpty()) argv = List.of(runArgs);
        return runChunk(dir, module, name, argv, json);
    }

    private static int runChunk(Path dir, String module, String export,
            List<String> args, boolean json) throws IOException {
        Path script = Files.createTempFile("deal-run-", ".lua");
        try {
            Files.writeString(script, LUA_SHIM, StandardCharsets.UTF_8);
            ProcessBuilder builder = new ProcessBuilder("luajit", script.toString(),
                dir.toString(), module == null ? "" : module,
                export == null ? "" : export, json ? "1" : "0");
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
            System.out.print(output);
            return status;
        } catch (IOException e) {
            throw new RunError("deal run: cannot start luajit: " + e.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RunError("deal run: interrupted");
        } finally {
            Files.deleteIfExists(script);
        }
    }

    /**
     * The Lua side: {@code dofile} the module chunk (it publishes
     * {@code __exportSurfaces[module]} and returns it), call the export,
     * render the result or the DEAL failure. Exit status: 0 value, 1
     * failure, 2 misuse.
     */
    private static final String LUA_SHIM = """
        local dir, moduleName, exportName, jsonFlag = arg[1], arg[2], arg[3], arg[4]
        local sep = 5
        local json = jsonFlag == "1"
        package.path = dir .. "/?.lua;" .. dir .. "/?/init.lua;" .. package.path
        local function fail(code, message)
          if json then io.write('{"error":{"code":"' .. code .. '","message":' .. string.format("%q", message) .. '},"exit":2}\\n')
          else io.stderr:write(message .. "\\n") end
          os.exit(2)
        end
        local function render(v)
          if v == nil then return "nil" end
          local t = type(v)
          if t == "number" or t == "boolean" or t == "string" then return tostring(v) end
          return "<" .. t .. ">"
        end
        local function literal(text, allowUndefined)
          if text == "true" then return true end
          if text == "false" then return false end
          if text == "null" then return nil end
          if text == "undefined" then return nil end
          local n = tonumber(text)
          if n ~= nil and text:match("^-?%d+%.?%d*$") then return n end
          return text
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
          if arg[i] == "--run-args" and i + 1 <= #arg then
            -- The JSON array path is handled by the caller; here literals only.
            i = i + 1
          else
            argv[#argv + 1] = literal(arg[i])
          end
        end
        local called, value = pcall(function() return fn.f(unpack(argv)) end)
        if not called then
          local e = value
          if type(e) == "table" and e.code ~= nil then
            if json then io.write('{"failure":{"code":"' .. e.code .. '","message":' .. string.format("%q", tostring(e.message or "")) .. '},"exit":1}\\n')
            else io.write("failure=" .. tostring(e.code) .. " " .. tostring(e.message or "") .. "\\n") end
            os.exit(1)
          end
          fail("RUN_FAILURE", tostring(e))
        end
        if json then io.write('{"value":"' .. render(value):gsub('"', '\\\\"') .. '","exit":0}\\n')
        else io.write("value=" .. render(value) .. "\\n") end
        os.exit(0)
        """;
}
