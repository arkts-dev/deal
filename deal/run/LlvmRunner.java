package deal.run;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** The llvm arm of {@code deal run}: execute the linked product with inherited stdio. */
final class LlvmRunner {

    private LlvmRunner() {}

    static int run(Path dir, List<RunArgs.Arg> typedArgs) {
        List<String> trailing = new java.util.ArrayList<>();
        for (RunArgs.Arg arg : typedArgs) trailing.add(switch (arg) {
            case RunArgs.NumberArg n -> String.valueOf(n.value());
            case RunArgs.TextArg t -> t.value();
            case RunArgs.BoolArg b -> String.valueOf(b.value());
            case RunArgs.NullArg ignored -> "null";
        });
        Path product = dir.resolve("native");
        try (var s = Files.list(dir)) {
            product = s.filter(Files::isExecutable).findFirst().orElse(product);
        } catch (IOException e) {
            throw new RunError("deal run: cannot list " + dir + ": " + e.getMessage());
        }
        if (!Files.isExecutable(product)) {
            throw new RunError("deal run: no executable product in " + dir);
        }
        try {
            ProcessBuilder builder = new ProcessBuilder(product.toString());
            builder.command().addAll(trailing);
            builder.inheritIO();
            return builder.start().waitFor();
        } catch (IOException e) {
            throw new RunError("deal run: cannot execute product " + product + ": " + e.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RunError("deal run: interrupted");
        }
    }
}
