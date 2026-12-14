package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import java.nio.file.Path;
import java.util.Locale;

/**
 * Per-repository MCP state root, kept outside the repository.
 *
 * <p>Everything the MCP chain writes for one business repo lives under
 * {@code ~/.pw/projects/<repo>-<hash>/}: {@code config.json}, {@code config.browser.json},
 * {@code audit/} and {@code approvals/}. Nothing lands in the repository, so a consumer does
 * not need {@code .gitignore} entries and a {@code git clean -xfd} cannot destroy the audit
 * trail or the approval ledger.</p>
 *
 * <p>The slug carries a hash of the absolute repository path: two checkouts sharing a directory
 * name (common with {@code feature/x/test-automation} and {@code feature/y/test-automation})
 * get separate state instead of silently sharing one config.</p>
 */
public final class McpProjectHome {

    /** Base config written by {@code pw mcp init}. */
    public static final String CONFIG_FILE = "config.json";
    /** Browser profile written by {@code pw mcp browser on}. */
    public static final String BROWSER_CONFIG_FILE = "config.browser.json";
    /** Client (MCP server) definition, ready to paste or to import into any client. */
    public static final String CLIENT_CONFIG_FILE = "mcp.json";

    private McpProjectHome() {
    }

    /** State root for one repository. */
    public static Path of(Path repoRoot) {
        Path absolute = repoRoot.toAbsolutePath().normalize();
        Path name = absolute.getFileName();
        String base = name == null ? "repo" : name.toString();
        String slug = base.replaceAll("[^A-Za-z0-9._-]", "_") + "-" + hash(absolute);
        return stateBase().resolve("projects").resolve(slug);
    }

    /**
     * Root that holds per-repository state, next to the install tree rather than inside it.
     *
     * <p>With the default layout the install tree is {@code ~/.pw/mcp}, so state lands in
     * {@code ~/.pw/projects}. Reinstalling or wiping the distribution must never take the audit
     * trail with it. When {@code PW_HOME} points somewhere that is not named {@code mcp}, that
     * directory is used as-is.</p>
     */
    private static Path stateBase() {
        Path home = McpDistributionPaths.defaultPaths().home().toAbsolutePath().normalize();
        Path parent = home.getParent();
        Path name = home.getFileName();
        if (parent != null && name != null && "mcp".equalsIgnoreCase(name.toString())) {
            return parent;
        }
        return home;
    }

    /** {@code <state>/config.json}. */
    public static Path configFile(Path repoRoot) {
        return of(repoRoot).resolve(CONFIG_FILE);
    }

    /** {@code <state>/config.browser.json}. */
    public static Path browserConfigFile(Path repoRoot) {
        return of(repoRoot).resolve(BROWSER_CONFIG_FILE);
    }

    /** {@code <state>/mcp.json}: the client definition, kept out of the repository like every other artifact. */
    public static Path clientConfigFile(Path repoRoot) {
        return of(repoRoot).resolve(CLIENT_CONFIG_FILE);
    }

    /** Human-readable state root, used by doctor and by the setup script's closing notes. */
    public static String describe(Path repoRoot) {
        return of(repoRoot).toString();
    }

    private static String hash(Path absolute) {
        // Stable for the same path string in any JVM.
        int value = absolute.toString().toLowerCase(Locale.ROOT).hashCode();
        return String.format(Locale.ROOT, "%08x", value);
    }
}