package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpStdioServer;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditRedactor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 分发领域的契约测试：安装、切换、IDE 合并、配置、诊断。 */
public class McpDistributionContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private String previousPrivateKey;
    private String previousPublicKey;

    @Before
    public void configureDistributionTrust() throws Exception {
        previousPrivateKey = System.getProperty(McpManifestSignatures.PRIVATE_KEY_PROPERTY);
        previousPublicKey = System.getProperty(McpManifestSignatures.PUBLIC_KEY_PROPERTY);
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        Path privateKey = temp.newFile("dist-private.key").toPath();
        Path publicKey = temp.newFile("dist-public.key").toPath();
        Files.writeString(privateKey, Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()),
                StandardCharsets.UTF_8);
        Files.writeString(publicKey, Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()),
                StandardCharsets.UTF_8);
        System.setProperty(McpManifestSignatures.PRIVATE_KEY_PROPERTY, privateKey.toString());
        System.setProperty(McpManifestSignatures.PUBLIC_KEY_PROPERTY, publicKey.toString());
    }

    @After
    public void restoreDistributionTrust() {
        restoreProperty(McpManifestSignatures.PRIVATE_KEY_PROPERTY, previousPrivateKey);
        restoreProperty(McpManifestSignatures.PUBLIC_KEY_PROPERTY, previousPublicKey);
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    public void privateKeyPathDefaultsUnderRuntimeHome() {
        System.clearProperty(McpManifestSignatures.PRIVATE_KEY_PROPERTY);
        org.junit.Assume.assumeTrue(
                "环境变量已指定私钥时默认值不生效", System.getenv(McpManifestSignatures.PRIVATE_KEY_ENV) == null);
        assertEquals(
                McpGovernanceConfig.runtimeHome().resolve("signing/pw-mcp-dist-private.key"),
                McpManifestSignatures.configuredPrivateKeyFile());
    }

    @Test
    public void privateKeyPathHonoursExplicitOverride() {
        Path explicit = temp.getRoot().toPath().resolve("custom/priv.key");
        System.setProperty(McpManifestSignatures.PRIVATE_KEY_PROPERTY, explicit.toString());
        assertEquals(explicit, McpManifestSignatures.configuredPrivateKeyFile());
    }

    @Test
    public void defaultShimCommandUsesUserHomeVariable() {
        String previous = System.getProperty("pw.home");
        Path userHome = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        System.setProperty("pw.home", userHome.resolve(".pw").toString());
        try {
            String suffix = java.io.File.separatorChar == '\\' ? "pw-mcp.cmd" : "pw-mcp";
            assertEquals("${userHome}/.pw/mcp/bin/" + suffix, McpIdeConfigEditor.defaultShimCommand());
        } finally {
            if (previous == null) {
                System.clearProperty("pw.home");
            } else {
                System.setProperty("pw.home", previous);
            }
        }
    }

    @Test
    public void userHomeShimFormCountsAsStable() {
        ObjectNode server = MAPPER.createObjectNode();
        server.put("command", "${userHome}/.pw/mcp/bin/pw-mcp.cmd");
        ArrayNode args = server.putArray("args");
        args.add("serve").add("--config").add(".pw-mcp/config.json");
        assertTrue(McpIdeConfigEditor.isStable(server, ".pw-mcp/config.json"));
    }

    @Test
    public void legacyAbsoluteShimIsUpgradedWithoutForce() throws Exception {
        Path ide = temp.newFile("mcp.json").toPath();
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode servers = root.putObject("servers");
        ObjectNode pw = servers.putObject("pw");
        pw.put("command", "C:\\Users\\someone\\.pw\\mcp\\bin\\pw-mcp.cmd");
        ArrayNode args = pw.putArray("args");
        args.add("serve").add("--config").add(".pw-mcp/config.json");
        Files.writeString(ide, MAPPER.writeValueAsString(root), StandardCharsets.UTF_8);

        McpIdeConfigEditor.MergeResult result =
                McpIdeConfigEditor.merge(ide, ".pw-mcp/config.json", false);
        assertTrue(result.changed());
        String command = MAPPER.readTree(Files.readString(ide, StandardCharsets.UTF_8))
                .path("servers").path("pw").path("command").asText();
        assertTrue(command, command.startsWith("${userHome}/"));
    }

    @Test
    public void versionRejectsPathTraversal() {
        assertEquals("1.2.3", McpVersion.validate(" 1.2.3 "));
        assertThrows(McpDistributionException.class, () -> McpVersion.validate("../../1.2.3"));
        assertThrows(McpDistributionException.class, () -> McpVersion.validate("1.2"));
    }

    @Test
    public void checksumParsingAndTreeVerificationFailClosed() throws IOException {
        assertEquals("a".repeat(64), McpChecksums.parse("sha256:" + "a".repeat(64)));
        assertTrue(McpChecksums.same("sha256:" + "a".repeat(64), " sha256:" + "A".repeat(64) + " "));
        assertThrows(McpDistributionException.class, () -> McpChecksums.parse("sha256:short"));

        Path root = temp.newFolder("tree").toPath();
        Files.writeString(root.resolve("a.txt"), "hello", StandardCharsets.UTF_8);
        String sha = McpChecksums.sha256(root.resolve("a.txt"));
        Files.writeString(root.resolve("SHA256SUMS"), sha + "  a.txt\n", StandardCharsets.UTF_8);
        assertEquals(1, McpChecksums.verifyTree(root, root.resolve("SHA256SUMS")));

        Files.writeString(root.resolve("extra.jar"), "unlisted", StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class,
                () -> McpChecksums.verifyTree(root, root.resolve("SHA256SUMS")));
        Files.delete(root.resolve("extra.jar"));

        Files.writeString(root.resolve("a.txt"), "tampered", StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class,
                () -> McpChecksums.verifyTree(root, root.resolve("SHA256SUMS")));
    }

    @Test
    public void manifestSignatureFailsClosedOnTamperOrMissingSignature() throws Exception {
        Path stage = temp.newFolder("signature-stage").toPath();
        Files.writeString(stage.resolve("manifest.json"), "{}", StandardCharsets.UTF_8);
        McpManifestSignatures.sign(stage, Path.of(System.getProperty(
                McpManifestSignatures.PRIVATE_KEY_PROPERTY)));
        McpManifestSignatures.verify(stage);

        Files.writeString(stage.resolve("manifest.json"), "{ }", StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class, () -> McpManifestSignatures.verify(stage));
        Files.delete(stage.resolve(McpManifestSignatures.SIGNATURE_FILE));
        assertThrows(McpDistributionException.class, () -> McpManifestSignatures.verify(stage));
    }

    @Test
    public void installUseAndRollbackKeepReceiptsAndShims() throws IOException {
        Path home = temp.newFolder("home").toPath();
        McpDistributionPaths paths = McpDistributionPaths.of(home);
        Path first = createDist("1.2.3");
        Path second = createDist("1.2.4");

        McpInstallReceipt firstReceipt = McpLocalState.install(paths, first, "1.2.3",
                "sha256:" + McpChecksums.sha256(first), false, true);
        McpInstallReceipt secondReceipt = McpLocalState.install(paths, second, "1.2.4",
                "sha256:" + McpChecksums.sha256(second), false, true);

        assertEquals("1.2.3", firstReceipt.version());
        assertEquals("1.2.4", secondReceipt.version());
        assertEquals("1.2.4", McpLocalState.currentVersion(paths));
        assertEquals(List.of("1.2.3", "1.2.4"), McpLocalState.installedVersions(paths));
        assertTrue(Files.isRegularFile(paths.shimPosix()));
        assertTrue(Files.isRegularFile(paths.shimWindows()));
        assertEquals(List.of("lib/pw-mcp-stub.jar"),
                McpClasspath.read(paths.versionDir("1.2.4")));
        McpLauncherArgs.validate(paths.versionDir("1.2.4"));

        McpLocalState.use(paths, "1.2.3");
        assertEquals("1.2.3", McpLocalState.currentVersion(paths));
        assertThrows(McpDistributionException.class,
                () -> McpLocalState.install(paths, first, "1.2.3", null, false, false));
    }

    @Test
    public void launcherVerifiesDistributionSignatureBeforeStartup() throws Exception {
        Path home = temp.newFolder("launcher-home").toPath();
        McpDistributionPaths paths = McpDistributionPaths.of(home);
        Path dist = createDist("1.2.3");
        String sha = "sha256:" + McpChecksums.sha256(dist);
        McpLocalState.install(paths, dist, "1.2.3", sha, false, true);
        McpProjectConfig config = McpProjectConfig.template("1.2.3", sha);

        McpLauncher.verifyDistribution(paths, config);

        Files.writeString(paths.versionDir("1.2.3")
                        .resolve(McpManifestSignatures.SIGNATURE_FILE),
                "tampered\n", StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class,
                () -> McpLauncher.verifyDistribution(paths, config));
    }

    @Test
    public void installedJarTamperIsRejectedByLauncher() throws Exception {
        Path home = temp.newFolder("tampered-jar-home").toPath();
        McpDistributionPaths paths = McpDistributionPaths.of(home);
        Path dist = createDist("1.2.3");
        String sha = "sha256:" + McpChecksums.sha256(dist);
        McpLocalState.install(paths, dist, "1.2.3", sha, false, true);
        McpProjectConfig config = McpProjectConfig.template("1.2.3", sha);

        McpLauncher.verifyDistribution(paths, config);

        Files.writeString(paths.versionDir("1.2.3").resolve("lib/pw-mcp-stub.jar"),
                "tampered", StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class,
                () -> McpLauncher.verifyDistribution(paths, config));
    }

    @Test
    public void projectConfigRoundTripAndVersionUpdate() throws IOException {
        Path file = temp.newFolder("config").toPath().resolve("config.json");
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        template.write(file);
        assertEquals(template, McpProjectConfig.parse(file));

        McpProjectConfig configured = new McpProjectConfig(template.schemaVersion(), template.version(),
                template.checksum(), template.browser(), template.origins(), template.governance(),
                template.audit(), template.approval(),
                new McpProjectConfig.Aliases(List.of("O63_SIT1"),
                        Map.of("O63_SIT1", List.of("user.alias"))),
                new McpProjectConfig.Redaction(List.of("internal.example.test")));
        configured.write(file);
        assertEquals(configured, McpProjectConfig.parse(file));

        McpProjectConfig updated = configured.withVersion("1.2.4", "sha256:" + "b".repeat(64));
        updated.write(file);
        McpProjectConfig reread = McpProjectConfig.parse(file);
        assertEquals("1.2.4", reread.version());
        assertEquals(List.of("O63_SIT1"), reread.aliases().envProfiles());
        assertEquals(List.of("user.alias"), reread.aliases().usersByEnv().get("O63_SIT1"));
        assertEquals(List.of("internal.example.test"), reread.redaction().internalHostSuffixes());
        assertFalse(McpProjectConfig.template("1.2.3", "").hasChecksum());
    }

    @Test
    public void legacyConfigWithoutAliasFieldsStillParsesAndSurvivesRoundTrip() throws IOException {
        Path file = temp.newFolder("legacy-config").toPath().resolve("config.json");
        Files.writeString(file, ("{\"schemaVersion\":1,\"version\":\"1.2.3\",\"checksum\":\"sha256:%s\",%n"
                + " \"browser\":{\"enabled\":true},\"origins\":[\"codegen\"],%n"
                + " \"governance\":{\"principal\":\"tester\"},\"audit\":{\"dir\":\".pw/audit\"},%n"
                + " \"approval\":{\"dir\":\".pw/approvals\",\"requiredFor\":[\"write\"],"
                + "\"mode\":\"ide-runtime\"}}%n")
                .formatted("a".repeat(64)), StandardCharsets.UTF_8);

        McpProjectConfig parsed = McpProjectConfig.parse(file);
        assertTrue(parsed.aliases().envProfiles().isEmpty());
        assertTrue(parsed.aliases().usersByEnv().isEmpty());
        assertTrue(parsed.redaction().internalHostSuffixes().isEmpty());

        parsed.write(file);
        assertEquals(parsed, McpProjectConfig.parse(file));
    }

    @Test
    public void ideMergePreservesOtherServersAndRequiresForceForLegacy() throws IOException {
        Path ide = temp.newFolder("ide").toPath().resolve("mcp.json");
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode servers = root.putObject("mcpServers");
        ObjectNode legacy = servers.putObject("pw");
        legacy.put("command", "java");
        ArrayNode args = legacy.putArray("args");
        args.add("-jar");
        args.add("target/old.jar");
        servers.putObject("other").put("command", "other-server");
        Files.writeString(ide, MAPPER.writeValueAsString(root), StandardCharsets.UTF_8);

        assertThrows(McpDistributionException.class,
                () -> McpIdeConfigEditor.merge(ide, ".pw-mcp/config.json", false));
        McpIdeConfigEditor.MergeResult result = McpIdeConfigEditor.merge(ide, ".pw-mcp/config.json", true);
        assertTrue(result.changed());

        JsonNode merged = MAPPER.readTree(Files.readString(ide, StandardCharsets.UTF_8));
        JsonNode pw = merged.path("mcpServers").get("pw");
        assertTrue(McpIdeConfigEditor.isStable(pw, ".pw-mcp/config.json"));
        assertEquals("other-server", merged.path("mcpServers").path("other").path("command").asText());
        assertTrue(Files.isRegularFile(ide.resolveSibling("mcp.json.pw-mcp.bak")));

        McpIdeConfigEditor.MergeResult again = McpIdeConfigEditor.merge(ide, ".pw-mcp/config.json", false);
        assertFalse(again.changed());
    }

    @Test
    public void ideMergeBacksUpExistingFileWhenAddingFirstPwEntry() throws IOException {
        Path ide = temp.newFolder("ide-backup").toPath().resolve("mcp.json");
        Files.writeString(ide, """
                {"mcpServers":{"other":{"command":"other-server"}}}
                """, StandardCharsets.UTF_8);

        assertTrue(McpIdeConfigEditor.merge(ide, ".pw-mcp/config.json", false).changed());

        Path backup = ide.resolveSibling("mcp.json.pw-mcp.bak");
        assertTrue(Files.isRegularFile(backup));
        assertTrue(Files.readString(backup, StandardCharsets.UTF_8).contains("other-server"));
        assertFalse(Files.readString(backup, StandardCharsets.UTF_8).contains("\"pw\""));
    }

    @Test
    public void launcherMapsConfigToBridgeProperties() throws IOException {
        Path root = temp.newFolder("project").toPath();
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        McpProjectConfig config = new McpProjectConfig(template.schemaVersion(), template.version(),
                template.checksum(), template.browser(), template.origins(), template.governance(),
                template.audit(), template.approval(),
                new McpProjectConfig.Aliases(List.of("O63_SIT1"),
                        Map.of("O63_SIT1", List.of("user.alias", "fallback.alias"))),
                new McpProjectConfig.Redaction(List.of("internal.example.test")));
        Map<String, String> saved = saveProperties();
        try {
            McpLauncher.applyProperties(config, root);
            assertEquals("codegen", System.getProperty(McpConfig.ORIGINS_PROPERTY));
            assertEquals("true", System.getProperty(McpConfig.ORIGINS_EXPLICIT_PROPERTY));
            assertEquals("codegen", System.getProperty(McpLauncher.TESTBED_ORIGINS_PROPERTY));
            assertEquals(McpLauncher.DEFAULT_BROWSER_HOST,
                    System.getProperty(McpStdioServer.BROWSER_HOST_PROPERTY));
            assertEquals("O63_SIT1", System.getProperty(McpConfig.ENV_PROFILES_PROPERTY));
            assertEquals("O63_SIT1=user.alias|fallback.alias",
                    System.getProperty(McpConfig.USER_ALIASES_PROPERTY));
            assertEquals("internal.example.test",
                    System.getProperty(McpConfig.INTERNAL_HOST_SUFFIXES_PROPERTY));
            assertTrue(System.getProperty(McpLauncher.AUDIT_FILE_PROPERTY)
                    .endsWith(McpGovernanceConfig.DEFAULT_AUDIT_FILE_NAME));
            assertTrue(System.getProperty(McpLauncher.APPROVAL_FILE_PROPERTY)
                    .endsWith(McpGovernanceConfig.DEFAULT_APPROVAL_FILE_NAME));
            assertTrue(Files.isDirectory(root.resolve("audit")));
        } finally {
            restoreProperties(saved);
        }
    }

    @Test
    public void launcherEmptyOriginsClearsInheritedAllowlist() throws IOException {
        Path root = temp.newFolder("project-empty-origins").toPath();
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        McpProjectConfig config = new McpProjectConfig(template.schemaVersion(), template.version(),
                template.checksum(), template.browser(), List.of(), template.governance(),
                template.audit(), template.approval(), template.aliases(), template.redaction());
        Map<String, String> saved = saveProperties();
        try {
            System.setProperty(McpConfig.ORIGINS_PROPERTY, "inherited-origin");
            System.setProperty(McpLauncher.TESTBED_ORIGINS_PROPERTY, "inherited-origin");
            McpLauncher.applyProperties(config, root);
            assertEquals("", System.getProperty(McpConfig.ORIGINS_PROPERTY));
            assertEquals("", System.getProperty(McpLauncher.TESTBED_ORIGINS_PROPERTY));
            assertEquals("true", System.getProperty(McpConfig.ORIGINS_EXPLICIT_PROPERTY));
            assertEquals(List.of(), McpConfig.approvedOrigins());
            assertEquals("config", McpConfig.originsSource());
        } finally {
            restoreProperties(saved);
        }
    }

    @Test
    public void launcherClearsClientInjectableSecurityProperties() {
        Map<String, String> saved = saveProperties();
        try {
            for (String key : McpLauncher.managedProperties()) {
                System.setProperty(key, "injected-by-client");
            }
            McpLauncher.clearClientInjectableProperties();
            for (String key : McpLauncher.managedProperties()) {
                assertFalse("客户端注入的 " + key + " 必须在启动前被清除",
                        "injected-by-client".equals(System.getProperty(key)));
            }
        } finally {
            restoreProperties(saved);
        }
    }

    @Test
    public void doctorReportsMissingConfigAsError() throws IOException {
        Path root = temp.newFolder("doctor").toPath();
        McpDoctor.Report report = McpDoctor.check(root, root.resolve(".pw-mcp/config.json"), 1000);
        assertTrue(report.hasError());
        assertTrue(report.checks().stream()
                .anyMatch(check -> check.level() == McpDoctor.Level.ERROR
                        && "Config".equals(check.name())));
    }

    @Test
    public void doctorReportsExplicitEmptyOriginSource() throws Exception {
        Path root = temp.newFolder("doctor-empty-origins").toPath();
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        McpProjectConfig config = new McpProjectConfig(template.schemaVersion(), template.version(),
                template.checksum(), template.browser(), List.of(), template.governance(),
                template.audit(), template.approval(), template.aliases(), template.redaction());
        Path configPath = root.resolve(".pw-mcp/config.json");
        Files.createDirectories(Objects.requireNonNull(configPath.getParent()));
        Files.writeString(configPath, MAPPER.writeValueAsString(config), StandardCharsets.UTF_8);

        McpDoctor.Report report = McpDoctor.check(root, configPath, 200);
        var origin = report.checks().stream()
                .filter(check -> "Origin allowlist".equals(check.name()))
                .findFirst().orElseThrow();
        assertEquals(McpDoctor.Level.WARN, origin.level());
        assertTrue(origin.message(), origin.message().contains("effective source=config (none)"));
    }

    @Test
    public void doctorUsesExplicitConfigPathForClientConfigCheck() throws Exception {
        Path root = temp.newFolder("doctor-custom-config").toPath();
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        Path custom = root.resolve("custom/pw-mcp.json");
        Files.createDirectories(Objects.requireNonNull(custom.getParent()));
        Files.writeString(custom, MAPPER.writeValueAsString(template), StandardCharsets.UTF_8);

        Path ide = McpProjectHome.clientConfigFile(root).toAbsolutePath().normalize();
        Files.createDirectories(Objects.requireNonNull(ide.getParent()));
        var config = MAPPER.createObjectNode();
        var server = config.putObject("servers").putObject(McpIdeConfigEditor.SERVER_KEY);
        server.put("command", McpIdeConfigEditor.PORTABLE_COMMAND);
        var args = server.putArray("args");
        args.add("serve").add("--config").add(custom.toAbsolutePath().normalize().toString());
        Files.writeString(ide, MAPPER.writeValueAsString(config), StandardCharsets.UTF_8);
        try {
            McpDoctor.Report report = McpDoctor.check(root, custom, 200);
            var client = report.checks().stream()
                    .filter(check -> "Client config".equals(check.name()))
                    .findFirst().orElseThrow();
            assertEquals(McpDoctor.Level.OK, client.level());
            assertTrue(client.message(), client.message().contains("points at this repo"));
        } finally {
            Files.deleteIfExists(ide);
        }
    }

    @Test
    public void doctorWarnsOnLoopbackSwitchAndLegacyAuditKey() throws Exception {
        Path root = temp.newFolder("doctor-governance").toPath();
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        Path configPath = root.resolve(".pw-mcp/config.json");
        Files.createDirectories(Objects.requireNonNull(configPath.getParent()));
        Files.writeString(configPath, MAPPER.writeValueAsString(template), StandardCharsets.UTF_8);
        // The audit dir is resolved against the config directory (the per-repo state home).
        Path legacyKey = Objects.requireNonNull(configPath.getParent())
                .resolve(Objects.requireNonNull(template.audit().dir()))
                .resolve("audit.chain.key");
        Files.createDirectories(Objects.requireNonNull(legacyKey.getParent()));
        Files.writeString(legacyKey, "legacy-key", StandardCharsets.UTF_8);

        String loopback = McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY;
        String keyFile = com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance
                .McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY;
        String previousLoopback = System.getProperty(loopback);
        String previousKeyFile = System.getProperty(keyFile);
        System.setProperty(loopback, "true");
        System.clearProperty(keyFile);
        try {
            McpDoctor.Report report = McpDoctor.check(root, configPath, 200);
            assertTrue("doctor must surface the test-only loopback switch", report.checks().stream()
                    .anyMatch(check -> "Outbound loopback".equals(check.name())
                            && check.level() == McpDoctor.Level.WARN));
            assertTrue("doctor must report the audit chain key relocation", report.checks().stream()
                    .anyMatch(check -> "Audit chain key".equals(check.name())
                            && check.level() == McpDoctor.Level.WARN));
        } finally {
            if (previousLoopback == null) {
                System.clearProperty(loopback);
            } else {
                System.setProperty(loopback, previousLoopback);
            }
            if (previousKeyFile == null) {
                System.clearProperty(keyFile);
            } else {
                System.setProperty(keyFile, previousKeyFile);
            }
        }
    }

    @Test
    public void auditRedactorMasksSensitiveKeysAndAssignments() {
        assertEquals("<redacted>", AuditRedactor.value("value", "MyP@ssw0rd"));
        assertEquals("<redacted>", AuditRedactor.value("X-API-Key", "abc123"));
        assertTrue(AuditRedactor.text("authorization: \"Bearer eyJhbGciOi\"")
                .contains("<redacted>"));
        assertFalse(AuditRedactor.text("authorization: \"Bearer eyJhbGciOi\"")
                .contains("eyJhbGciOi"));
        assertTrue(AuditRedactor.text("Authorization: Bearer token-abc123")
                .contains("<redacted>"));
        assertFalse(AuditRedactor.text("Authorization: Bearer token-abc123")
                .contains("token-abc123"));
        assertTrue(AuditRedactor.text("retry with Basic dXNlcjpwYXNz now")
                .contains("<redacted>"));
        assertFalse(AuditRedactor.text("retry with Basic dXNlcjpwYXNz now")
                .contains("dXNlcjpwYXNz"));
    }

    private Path createDist(String version) throws IOException {
        Path stage = temp.newFolder("stage-" + version.replace('.', '-')).toPath();
        Files.createDirectories(stage.resolve("bin"));
        Files.createDirectories(stage.resolve("lib"));
        Files.writeString(stage.resolve("bin/pw-mcp"), "#!/bin/sh\nexit 0\n", StandardCharsets.UTF_8);
        Files.writeString(stage.resolve("bin/pw-mcp.cmd"), "@echo off\r\n", StandardCharsets.UTF_8);
        Files.writeString(stage.resolve("lib/pw-mcp-stub.jar"), "stub", StandardCharsets.UTF_8);
        Files.writeString(stage.resolve("classpath.txt"), "lib/pw-mcp-stub.jar\n", StandardCharsets.UTF_8);

        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("schemaVersion", McpArtifactManifest.CURRENT_SCHEMA);
        manifest.put("version", version);
        manifest.put("configSchemaVersion", 1);
        manifest.put("transport", "stdio");
        manifest.put("java", ">=17");
        manifest.put("mainClass", McpLauncherMain.class.getName());
        manifest.put("bridgeMainClass", McpStdioServer.class.getName());
        ObjectNode launchers = manifest.putObject("launchers");
        launchers.put("posix", "bin/pw-mcp");
        launchers.put("windows", "bin/pw-mcp.cmd");
        ArrayNode classpath = manifest.putArray("classpath");
        classpath.add("lib/pw-mcp-stub.jar");
        ObjectNode artifacts = manifest.putObject("artifactSha256");
        artifacts.put("lib/pw-mcp-stub.jar",
                McpChecksums.sha256(stage.resolve("lib/pw-mcp-stub.jar")));
        Files.writeString(stage.resolve("manifest.json"), MAPPER.writeValueAsString(manifest),
                StandardCharsets.UTF_8);
        McpManifestSignatures.sign(stage, Path.of(System.getProperty(
                McpManifestSignatures.PRIVATE_KEY_PROPERTY)));

        List<Path> files;
        try (var walk = Files.walk(stage)) {
            files = walk.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(path -> stage.relativize(path).toString()))
                    .toList();
        }
        StringBuilder sums = new StringBuilder();
        for (Path file : files) {
            sums.append(McpChecksums.sha256(file)).append("  ")
                    .append(stage.relativize(file).toString().replace('\\', '/')).append('\n');
        }
        Files.writeString(stage.resolve("SHA256SUMS"), sums.toString(), StandardCharsets.UTF_8);

        Path zip = temp.newFile("dist-" + version + ".zip").toPath();
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip));
             var walk = Files.walk(stage)) {
            for (Path file : walk.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(path -> stage.relativize(path).toString())).toList()) {
                out.putNextEntry(new ZipEntry(stage.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, out);
                out.closeEntry();
            }
        }
        return zip;
    }

    private static Map<String, String> saveProperties() {
        Map<String, String> saved = new HashMap<>();
        for (String key : McpLauncher.managedProperties()) {
            saved.put(key, System.getProperty(key));
        }
        return saved;
    }

    private static void restoreProperties(Map<String, String> saved) {
        for (Map.Entry<String, String> entry : saved.entrySet()) {
            if (entry.getValue() == null) {
                System.clearProperty(entry.getKey());
            } else {
                System.setProperty(entry.getKey(), entry.getValue());
            }
        }
    }
}
