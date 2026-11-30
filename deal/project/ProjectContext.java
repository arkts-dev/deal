package deal.project;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The immutable v1.6 project context published by {@link ProjectLocator}.
 * The normative configuration rules are in docs/spec-v1.6.md.
 *
 * <p>An optional ancestor {@code deal.json} with
 * {@code languageVersion: "1.6"} governs the graph. Without one, the resolved
 * entry directory is the project base and module root. Every field below is
 * validated and converted before publication, and a failed locate
 * publishes no context at all. The record is immutable: the list and map
 * components are defensively copied, and every element is itself
 * immutable.</p>
 *
 * <ul>
 *   <li>{@code manifestPath} — the discovered manifest's fully
 *       symlink-resolved absolute path text (D4 manifest row: regular +
 *       readable + full symlink resolution), or null when absent.</li>
 *   <li>{@code projectRoot} — pinned equal to {@code manifestDirectory}
 *       (there is no separate root field).</li>
 *   <li>{@code manifestDirectory} — the manifest's directory (its
 *       symlink-resolved parent): the base for module-root conversion,
 *       manifest-relative output and externals declarations.</li>
 *   <li>{@code languageVersion} — always {@code "1.6"} (D2 requires it
 *       exactly).</li>
 *   <li>{@code configuredModuleRoots} — the manifest roots in member
 *       order, each completed by step-4 root conversion
 *       ({@code absoluteNormalizedPath} prefix-resolved; existence never
 *       required; duplicates already E2010). No implicit root is
 *       added to a present manifest; a manifest-free project uses its entry directory.</li>
 *   <li>{@code outputPath} — the effective {@code OutputRef} after the
 *       D3 precedence (validated CLI &gt; manifest &gt;
 *       {@code build/lua}/{@code build/jvm} per effective backend),
 *       converted without requiring existence and before any directory
 *       creation.</li>
 *   <li>{@code backend} — the effective backend after the D3 rule
 *       (validated CLI alias &gt; manifest &gt; {@code "luajit"}).</li>
 *   <li>{@code externals} — each raw import specifier (exactly as
 *       written, in member order) mapped to its validated
 *       {@link ExternalEntry} whose declaration file exists, is regular
 *       and readable, and is fully symlink-resolved; declaration paths
 *       are unique across entries.</li>
 *   <li>{@code stdlibVersion} — the manifest {@code stdlib} value after
 *       validation, always {@code "1.6"}.</li>
 *   <li>{@code projectDeploymentIdentity} — the private deployment
 *       identity (canonical symlink-resolved manifest URI + SHA-256 of
 *       the exact manifest bytes; without a manifest, the resolved entry URI
 *       and SHA-256 of empty bytes).</li>
 * </ul>
 *
 * <p>Deterministic: identical deployment inputs (manifest bytes, resolved
 * files, CLI values) produce an equal context; no timestamp, ordinal, or
 * process state enters any component.</p>
 *
 */
public record ProjectContext(
    String manifestPath,
    String projectRoot,
    String manifestDirectory,
    String languageVersion,
    List<ConfiguredModuleRoot> configuredModuleRoots,
    OutputConfigResolver.OutputRef outputPath,
    String backend,
    Map<String, ExternalEntry> externals,
    String stdlibVersion,
    ProjectDeploymentIdentity projectDeploymentIdentity
) {

    public ProjectContext {
        // manifestPath may be null: no file is fabricated for default configuration.
        Objects.requireNonNull(projectRoot, "projectRoot");
        Objects.requireNonNull(manifestDirectory, "manifestDirectory");
        Objects.requireNonNull(languageVersion, "languageVersion");
        Objects.requireNonNull(configuredModuleRoots, "configuredModuleRoots");
        Objects.requireNonNull(outputPath, "outputPath");
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(externals, "externals");
        Objects.requireNonNull(stdlibVersion, "stdlibVersion");
        Objects.requireNonNull(projectDeploymentIdentity, "projectDeploymentIdentity");

        configuredModuleRoots = List.copyOf(configuredModuleRoots);
        externals = Collections.unmodifiableMap(new LinkedHashMap<>(externals));
    }
}
