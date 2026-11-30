package deal.distribution;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Read-only runtime resource resolution: classpath, distribution home, then checkout. */
public final class DistributionHome {

    /** The classpath-resource distribution tier name. */
    public static final String TIER_CLASSPATH_RESOURCES =
        "distribution-classpath-resources";

    /** The {@code DEAL_HOME} filesystem distribution tier name. */
    public static final String TIER_DISTRIBUTION_HOME = "distribution-home";

    /** The checkout CWD dev-fallback tier name. */
    public static final String TIER_CWD_FALLBACK = "cwd-fallback";

    /** The {@code deal.home} system property name (D3). */
    public static final String DEAL_HOME_PROPERTY = "deal.home";

    /** The {@code DEAL_HOME} environment variable name (D3). */
    public static final String DEAL_HOME_ENV = "DEAL_HOME";

    /**
     * One resolved readable source of a requested file: a filesystem
     * path (distribution-home or CWD tier) or a classpath
     * resource URL. Exactly one source is produced per request.
     */
    public static final class ResolvedSource {
        private final String tier;
        private final Path path;
        private final URL resource;

        private ResolvedSource(String tier, Path path, URL resource) {
            this.tier = Objects.requireNonNull(tier, "tier");
            this.path = path;
            this.resource = resource;
        }

        /** The pinned tier name this source resolved from. */
        public String tier() {
            return tier;
        }

        /** The filesystem path, present exactly for the file tiers. */
        public Optional<Path> path() {
            return Optional.ofNullable(path);
        }

        /**
         * Opens the source for reading. Never null; a filesystem source
         * opens a fresh stream, a resource source opens the resource
         * stream.
         */
        public InputStream open() throws IOException {
            if (path != null) {
                return Files.newInputStream(path);
            }
            if (resource != null) {
                return resource.openStream();
            }
            throw new IllegalStateException(
                "resolved source carries no location (internal invariant"
                    + " violation)");
        }

        /** The human-readable source location (path or resource URL). */
        public String locationText() {
            if (path != null) {
                return path.toString();
            }
            return resource.toExternalForm();
        }

        @Override
        public String toString() {
            return tier + " " + locationText();
        }
    }

    /** The resolved-source cache (per composite resolution key). */
    private static final Map<String, Optional<ResolvedSource>>
        SOURCE_CACHE = new HashMap<>();

    private final ClassLoader resourceLoader;

    private DistributionHome(ClassLoader resourceLoader) {
        this.resourceLoader = Objects.requireNonNull(resourceLoader, "resourceLoader");
    }

    /** Resolve runtime resources from the installed distribution or checkout. */
    public static DistributionHome current() {
        return withResources(DistributionHome.class.getClassLoader());
    }

    /** Resolve with an explicit resource loader, including isolated distributions. */
    public static DistributionHome withResources(ClassLoader resourceLoader) {
        return new DistributionHome(resourceLoader);
    }

    /**
     * Resolves one runtime source ({@code deal/runtime.lua} or
     * {@code deal/runtime.js}) in the pinned order: classpath resources,
     * then the distribution home, then the CWD dev fallback (no
     * project-local location is pinned for the runtime). Cached per
     * JVM.
     */
    public Optional<ResolvedSource> resolveRuntimeSource(
            String relativeName) {
        String key = cachePrefix() + "|runtime:" + relativeName;
        synchronized (SOURCE_CACHE) {
            Optional<ResolvedSource> cached = SOURCE_CACHE.get(key);
            if (cached != null) {
                return cached;
            }
        }
        Optional<ResolvedSource> resolved =
            probeRuntimeSource(relativeName);
        synchronized (SOURCE_CACHE) {
            SOURCE_CACHE.putIfAbsent(key, resolved);
        }
        return resolved;
    }

    // =========================================================================
    // Per-file resolution
    // =========================================================================

    private Optional<ResolvedSource> probeRuntimeSource(String relativeName) {
        // No project-local location is pinned for the runtime: classpath
        // resources first, then the distribution home, then the CWD.
        Optional<ResolvedSource> resource = resourceSource(
            TIER_CLASSPATH_RESOURCES, relativeName);
        if (resource.isPresent()) {
            return resource;
        }
        Optional<ResolvedSource> home = fileSource(TIER_DISTRIBUTION_HOME,
            dealHomeText(), relativeName);
        if (home.isPresent()) {
            return home;
        }
        return fileSource(TIER_CWD_FALLBACK, cwdText(), relativeName);
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    /**
     * The effective distribution-home text: the {@code deal.home} system
     * property when set to a non-blank value, else the {@code DEAL_HOME}
     * environment variable when set to a non-blank value, else null.
     */
    private static String dealHomeText() {
        String property = System.getProperty(DEAL_HOME_PROPERTY);
        if (property != null && !property.isBlank()) {
            return property;
        }
        String env = System.getenv(DEAL_HOME_ENV);
        if (env != null && !env.isBlank()) {
            return env;
        }
        return null;
    }

    /** The normalized absolute process-CWD text. */
    private static String cwdText() {
        return Path.of("").toAbsolutePath().normalize().toString();
    }

    /**
     * Resolves {@code relativeName} under {@code baseText} to a
     * normalized absolute path with no existence requirement; null when
     * the base is null or cannot be materialized.
     */
    private static Path resolveBase(String baseText, String relativeName) {
        if (baseText == null) {
            return null;
        }
        try {
            return Path.of(baseText).resolve(relativeName)
                .toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return null;
        }
    }

    /** One filesystem source when the file exists as a regular file. */
    private static Optional<ResolvedSource> fileSource(String tier,
            String baseText, String relativeName) {
        Path candidate = resolveBase(baseText, relativeName);
        if (candidate == null || !Files.isRegularFile(candidate)) {
            return Optional.empty();
        }
        return Optional.of(new ResolvedSource(tier, candidate, null));
    }

    /** One classpath-resource source when the resource exists. */
    private Optional<ResolvedSource> resourceSource(String tier,
            String relativeName) {
        URL url = resourceLoader.getResource(relativeName);
        if (url == null) {
            return Optional.empty();
        }
        return Optional.of(new ResolvedSource(tier, null, url));
    }

    /**
     * The composite cache key: working directory, resource-loader
     * identity, and the current effective distribution-home value — a
     * changed environment never shares a cached resolution.
     */
    private String cachePrefix() {
        return cwdText() + "|"
            + System.identityHashCode(resourceLoader) + "|"
            + dealHomeText();
    }
}
