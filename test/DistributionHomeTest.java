package deal.test;

import deal.distribution.DistributionHome;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/** Runtime resources use classpath, distribution home, then checkout fallback. */
public class DistributionHomeTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("deal-runtime-distribution-");
        String previous = System.getProperty(DistributionHome.DEAL_HOME_PROPERTY);
        try {
            Path project = Files.createDirectories(root.resolve("project/deal"));
            Path resources = Files.createDirectories(root.resolve("resources/deal"));
            Path home = Files.createDirectories(root.resolve("home/deal"));
            for (String name : new String[]{"runtime.lua", "runtime.js", "json.lua"}) {
                Files.writeString(project.resolve(name), "project");
                Files.writeString(resources.resolve(name), "resource");
                Files.writeString(home.resolve(name), "home");
            }
            System.setProperty(DistributionHome.DEAL_HOME_PROPERTY, home.getParent().toString());
            try (var loader = new URLClassLoader(new java.net.URL[]{resources.getParent().toUri().toURL()}, null)) {
                var distribution = DistributionHome.withResources(loader);
                for (String name : new String[]{"runtime.lua", "runtime.js", "json.lua"}) {
                    verify(distribution, "deal/" + name, DistributionHome.TIER_CLASSPATH_RESOURCES, "resource");
                }
            }
            try (var loader = new URLClassLoader(new java.net.URL[0], null)) {
                var distribution = DistributionHome.withResources(loader);
                for (String name : new String[]{"runtime.lua", "runtime.js", "json.lua"}) {
                    verify(distribution, "deal/" + name, DistributionHome.TIER_DISTRIBUTION_HOME, "home");
                }
                System.setProperty(DistributionHome.DEAL_HOME_PROPERTY, root.resolve("absent").toString());
                var fallback = DistributionHome.withResources(loader);
                verify(fallback, "deal/runtime.js", DistributionHome.TIER_CWD_FALLBACK, Files.readString(Path.of("deal/runtime.js")));
                if (fallback.resolveRuntimeSource("deal/missing-resource.lua").isPresent()) throw new AssertionError("missing resource");
            }
        } finally {
            if (previous == null) System.clearProperty(DistributionHome.DEAL_HOME_PROPERTY);
            else System.setProperty(DistributionHome.DEAL_HOME_PROPERTY, previous);
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("DistributionHomeTest passed");
    }

    private static void verify(DistributionHome home, String name, String tier, String bytes) throws Exception {
        var source = home.resolveRuntimeSource(name).orElseThrow();
        if (!source.tier().equals(tier)) throw new AssertionError(name + ": " + source);
        try (var stream = source.open()) {
            if (!new String(stream.readAllBytes(), StandardCharsets.UTF_8).equals(bytes)) throw new AssertionError(name + ": bytes");
        }
        if (home.resolveRuntimeSource(name).orElseThrow() != source) throw new AssertionError("cache identity");
    }
}
