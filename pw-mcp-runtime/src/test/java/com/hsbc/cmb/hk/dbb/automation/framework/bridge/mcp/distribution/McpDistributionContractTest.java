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
import org.junit.Assume;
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
    public void streamingChecksumMatchesTheKnownDigestAcrossBufferBoundaries() throws Exception {
        Path file = temp.newFolder("sha-stream").toPath().resolve("big.bin");
        //  跨越 64 KiB 缓冲边界，专门盯循环写错（只算出最后一块）这类回归
        byte[] content = new byte[200_000];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ('a' + (i % 7));
        }
        Files.write(file, content);

        java.security.MessageDigest reference = java.security.MessageDigest.getInstance("SHA-256");
        String expected = java.util.HexFormat.of().formatHex(reference.digest(content));

        assertEquals(expected, McpChecksums.sha256(file));

        Path empty = temp.newFolder("sha-empty").toPath().resolve("empty.bin");
        Files.write(empty, new byte[0]);
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                McpChecksums.sha256(empty));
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
    public void upgradeOverPreviousStateRootKeepsRuntimeStateAndSwitchesCurrent() throws Exception {
        Path home = temp.newFolder("upgrade-home").toPath();
        McpDistributionPaths paths = McpDistributionPaths.of(home);
        Path oldDist = createDist("1.2.3", "upgrade-1.2.3.zip");
        Path newDist = createDist("1.2.4", "upgrade-1.2.4.zip");
        String oldSha = "sha256:" + McpChecksums.sha256(oldDist);
        String newSha = "sha256:" + McpChecksums.sha256(newDist);

        McpLocalState.install(paths, oldDist, "1.2.3", oldSha, false, true);
        //  旧状态根上运行期积累的现场：审计链密钥、待审批记录、旧版本目录里的运维备注。
        Path auditDir = home.resolve("audit");
        Files.createDirectories(auditDir);
        Path auditKey = auditDir.resolve("chain.key");
        Files.writeString(auditKey, "old-chain-key", StandardCharsets.UTF_8);
        Path approvalDir = home.resolve("approvals");
        Files.createDirectories(approvalDir);
        Path approval = approvalDir.resolve("pending-1.json");
        Files.writeString(approval, "{\"id\":\"pending-1\"}", StandardCharsets.UTF_8);
        Path oldMarker = paths.versionDir("1.2.3").resolve("operator-note.txt");
        Files.writeString(oldMarker, "keep-across-upgrade", StandardCharsets.UTF_8);

        McpLocalState.install(paths, newDist, "1.2.4", newSha, false, true);

        assertEquals("新版本安装后当前指针必须切到新版本", "1.2.4", McpLocalState.currentVersion(paths));
        assertEquals(List.of("1.2.3", "1.2.4"), McpLocalState.installedVersions(paths));
        assertEquals("old-chain-key", Files.readString(auditKey, StandardCharsets.UTF_8));
        assertEquals("{\"id\":\"pending-1\"}", Files.readString(approval, StandardCharsets.UTF_8));
        assertEquals("旧版本目录必须原样保留", "keep-across-upgrade",
                Files.readString(oldMarker, StandardCharsets.UTF_8));
        assertEquals("stable shim 必须指向新版本安装目录的启动器",
                Files.readString(paths.versionDir("1.2.4").resolve("bin/pw-mcp"), StandardCharsets.UTF_8),
                Files.readString(paths.shimPosix(), StandardCharsets.UTF_8));
        McpLauncher.verifyDistribution(paths, McpProjectConfig.template("1.2.4", newSha));

        //  同版本覆盖安装（force）必须原子替换版本目录，且不能动到旧版本与运行期状态。
        Path newMarker = paths.versionDir("1.2.4").resolve("operator-note.txt");
        Files.writeString(newMarker, "replaced-by-force", StandardCharsets.UTF_8);
        McpLocalState.install(paths, newDist, "1.2.4", newSha, true, true);

        assertFalse("force 覆盖安装后旧文件不得残留", Files.exists(newMarker));
        assertEquals("force 覆盖安装不得影响旧版本目录", "keep-across-upgrade",
                Files.readString(oldMarker, StandardCharsets.UTF_8));
        assertEquals("{\"id\":\"pending-1\"}", Files.readString(approval, StandardCharsets.UTF_8));
        assertEquals(List.of("1.2.3", "1.2.4"), McpLocalState.installedVersions(paths));
        McpLauncher.verifyDistribution(paths, McpProjectConfig.template("1.2.4", newSha));
        try (var files = Files.list(paths.cache())) {
            assertFalse("成功覆盖安装后不得残留 backup- 目录",
                    files.anyMatch(path -> path.getFileName().toString().startsWith("backup-")));
        }

        //  升级后仍可回切旧版本：旧回执与旧版本目录必须完好。
        McpLocalState.use(paths, "1.2.3");
        assertEquals("1.2.3", McpLocalState.currentVersion(paths));
        assertEquals(oldSha, McpLocalState.receipt(paths, "1.2.3").archiveSha256());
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
    public void failedForceInstallRestoresPreviousVersionTree() throws Exception {
        Path home = temp.newFolder("rollback-home").toPath();
        McpDistributionPaths paths = McpDistributionPaths.of(home);
        Path first = createDist("1.2.3", "dist-first.zip");
        Path second = createDist("1.2.3", "dist-second.zip");
        McpLocalState.install(paths, first, "1.2.3", "sha256:" + McpChecksums.sha256(first), false, false);
        Path marker = paths.versionDir("1.2.3").resolve("marker.txt");
        Files.writeString(marker, "old", StandardCharsets.UTF_8);

        //  current.version 被非文件占位后，use() 会在安装后段失败，从而触发 force 覆盖回滚。
        Path current = paths.currentVersionFile();
        Files.createDirectories(current);
        Files.writeString(current.resolve("occupied"), "blocked", StandardCharsets.UTF_8);

        assertThrows(Exception.class, () -> McpLocalState.install(paths, second, "1.2.3",
                "sha256:" + McpChecksums.sha256(second), true, true));

        assertEquals("old", Files.readString(marker, StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(paths.versionDir("1.2.3").resolve("lib/pw-mcp-stub.jar")));
        try (var files = Files.list(paths.cache())) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().startsWith("backup-")));
        }
    }

    @Test
    public void failedFreshInstallRemovesHalfInstalledTarget() throws Exception {
        Path home = temp.newFolder("fresh-rollback-home").toPath();
        McpDistributionPaths paths = McpDistributionPaths.of(home);
        Path dist = createDist("1.2.3", "dist-fresh.zip");

        //  全新安装没有旧版本可备份（backedUp=false）。current.version 被目录占位后，
        //  use() 会在安装后段失败；此时临时树已经搬到 target，必须被清理掉，
        //  否则留下无回执的半安装目录，下一次会被 installedVersions/ensureInstalled 误判。
        Path current = paths.currentVersionFile();
        Files.createDirectories(current);
        Files.writeString(current.resolve("occupied"), "blocked", StandardCharsets.UTF_8);

        assertThrows(Exception.class, () -> McpLocalState.install(paths, dist, "1.2.3",
                "sha256:" + McpChecksums.sha256(dist), false, true));

        assertFalse("全新安装失败后不得留下半安装的 target 目录",
                Files.exists(paths.versionDir("1.2.3")));
        try (var files = Files.list(paths.cache())) {
            assertFalse("失败安装不得残留临时 install- 目录",
                    files.anyMatch(path -> path.getFileName().toString().startsWith("install-")));
        }
    }

    @Test
    public void launcherRejectsTamperedArgsAndInstalledShims() throws Exception {
        Path home = temp.newFolder("launcher-integrity-home").toPath();
        McpDistributionPaths paths = McpDistributionPaths.of(home);
        Path dist = createDist("1.2.3");
        String sha = "sha256:" + McpChecksums.sha256(dist);
        McpLocalState.install(paths, dist, "1.2.3", sha, false, true);
        McpProjectConfig config = McpProjectConfig.template("1.2.3", sha);
        Path args = paths.versionDir("1.2.3").resolve(McpLauncherArgs.FILE_NAME);
        byte[] originalArgs = Files.readAllBytes(args);
        Path shim = paths.shimPosix();
        byte[] originalShim = Files.readAllBytes(shim);

        McpLauncher.verifyDistribution(paths, config);

        Files.writeString(args, "tampered\n", StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class, () -> McpLauncher.verifyDistribution(paths, config));
        Files.write(args, originalArgs);

        Files.writeString(shim, "tampered\n", StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class, () -> McpLauncher.verifyDistribution(paths, config));
        Files.write(shim, originalShim);
        McpLauncher.verifyDistribution(paths, config);
    }

    @Test
    public void resetKeepsOperatorPrincipalAndReportsWhatItChanges() {
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        McpProjectConfig operator = new McpProjectConfig(template.schemaVersion(), template.version(),
                template.checksum(), new McpProjectConfig.Browser(true), List.of("codegen"),
                new McpProjectConfig.Governance("12745"), template.audit(), template.approval(),
                template.aliases(), template.redaction());

        McpProjectConfig reset = template.withPrincipalOf(operator);

        //  主体是签核身份，不是模板默认值：重置其它开关不该把它改回占位符。
        assertEquals("12745", reset.governance().principal());
        assertTrue(reset.hasPrincipal());
        assertFalse(reset.differingFields(operator).contains("governance.principal"));
        //  真正被重置的开关必须能逐项说出来，而不是只打印一句 config ready。
        assertEquals(List.of("browser.enabled"), reset.differingFields(operator));
        assertEquals(List.of("*"), reset.differingFields(null));
    }

    @Test
    public void resetIgnoresAPlaceholderPrincipal() {
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        McpProjectConfig placeholder = template.withPrincipalOf(null);
        assertEquals(McpProjectConfig.PRINCIPAL_PLACEHOLDER, placeholder.governance().principal());
        assertEquals(McpProjectConfig.PRINCIPAL_PLACEHOLDER,
                template.withPrincipalOf(template).governance().principal());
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
        try (var files = Files.list(file.getParent())) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().startsWith("config.json.tmp-")));
        }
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
        assertTrue(Files.isRegularFile(ide.resolveSibling("mcp.json.pw-mcp.bak.1")));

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

        Path backup = ide.resolveSibling("mcp.json.pw-mcp.bak.1");
        assertTrue(Files.isRegularFile(backup));
        assertTrue(Files.readString(backup, StandardCharsets.UTF_8).contains("other-server"));
        assertFalse(Files.readString(backup, StandardCharsets.UTF_8).contains("\"pw\""));

        assertTrue(McpIdeConfigEditor.merge(ide, ".pw-mcp/config-2.json", true).changed());
        Path secondBackup = ide.resolveSibling("mcp.json.pw-mcp.bak.2");
        assertTrue(Files.isRegularFile(secondBackup));
        assertTrue(Files.readString(secondBackup, StandardCharsets.UTF_8).contains(".pw-mcp/config.json"));
        assertTrue(Files.readString(backup, StandardCharsets.UTF_8).contains("other-server"));
    }

    @Test
    public void mergeDefinitionsRejectsMalformedServerContainerWithoutRewriting() throws IOException {
        Path ide = temp.newFolder("malformed-container").toPath().resolve("mcp.json");
        String original = "{\"servers\":[],\"keep\":{\"owner\":\"team\"}}";
        Files.writeString(ide, original, StandardCharsets.UTF_8);
        ObjectNode definitions = MAPPER.createObjectNode();
        definitions.putObject(McpIdeConfigEditor.SERVER_KEY).put("command", "pw-mcp");

        assertThrows(McpDistributionException.class,
                () -> McpIdeConfigEditor.mergeDefinitions(ide, definitions));

        assertEquals("畸形容器必须原样保留，不能被静默替换", original,
                Files.readString(ide, StandardCharsets.UTF_8));
    }

    @Test
    public void mergeRejectsExplicitNullServerContainer() throws IOException {
        Path ide = temp.newFolder("null-container").toPath().resolve("mcp.json");
        String original = "{\"mcpServers\":null,\"keep\":1}";
        Files.writeString(ide, original, StandardCharsets.UTF_8);
        ObjectNode definitions = MAPPER.createObjectNode();
        definitions.putObject(McpIdeConfigEditor.SERVER_KEY).put("command", "pw-mcp");

        assertThrows(McpDistributionException.class,
                () -> McpIdeConfigEditor.mergeDefinitions(ide, definitions));

        assertEquals("显式 null 容器也是畸形输入，不得补一个新容器掩盖它", original,
                Files.readString(ide, StandardCharsets.UTF_8));
    }

    @Test
    public void doctorReportsMalformedServerContainerAsError() throws Exception {
        Path root = temp.newFolder("doctor-malformed-container").toPath();
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        Path configPath = root.resolve(".pw-mcp/config.json");
        Files.createDirectories(Objects.requireNonNull(configPath.getParent()));
        Files.writeString(configPath, MAPPER.writeValueAsString(template), StandardCharsets.UTF_8);
        Path ide = McpProjectHome.clientConfigFile(root).toAbsolutePath().normalize();
        Files.createDirectories(Objects.requireNonNull(ide.getParent()));
        Files.writeString(ide, "{\"servers\":[]}", StandardCharsets.UTF_8);

        McpDoctor.Report report = McpDoctor.check(root, configPath, 200);

        assertTrue("畸形容器不能只报 WARN: " + report.checks(), report.checks().stream()
                .anyMatch(check -> check.level() == McpDoctor.Level.ERROR
                        && "Client config".equals(check.name())
                        && check.message().contains("must be a JSON object")));
        assertTrue("出站开关检查也必须把畸形容器报成 ERROR: " + report.checks(), report.checks().stream()
                .anyMatch(check -> check.level() == McpDoctor.Level.ERROR
                        && "Outbound loopback".equals(check.name())));
    }

    @Test
    public void launcherMapsConfigToBridgeProperties() throws IOException {
        Path root = temp.newFolder("project").toPath();
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        McpProjectConfig config = new McpProjectConfig(template.schemaVersion(), template.version(),
                template.checksum(), new McpProjectConfig.Browser(true), template.origins(), template.governance(),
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
    public void doctorLauncherNeverConcatenatesConfigIntoCmdString() throws Exception {
        Path root = temp.newFolder("doctor-cmd-safe").toPath();
        McpDistributionPaths paths = McpDistributionPaths.of(root);
        //  含 & 与 ^ 的路径（Windows 文件名合法）：旧实现拼接进 cmd.exe /c 后会变成命令分隔符。
        Path config = root.resolve("cfg & injected ^ -c.json");

        List<String> windows = McpDoctor.launcherCommand(paths, config, true);
        assertEquals("Windows shim 必须是独立首元素", paths.shimWindows().toString(), windows.get(0));
        assertEquals("--config", windows.get(2));
        assertEquals("配置路径必须原样作为单独参数，不嵌入 cmd 命令串",
                config.toAbsolutePath().normalize().toString(), windows.get(3));
        assertFalse("不得再用 cmd.exe /c 拼接命令串",
                windows.stream().anyMatch(part -> part.equalsIgnoreCase("cmd.exe")
                        || "/c".equals(part)));
        assertFalse("参数中不得残留注入后的拼接命令",
                windows.stream().anyMatch(part -> part.contains(" serve --config \"")));

        List<String> posix = McpDoctor.launcherCommand(paths, config, false);
        assertEquals(paths.shimPosix().toString(), posix.get(0));
        assertEquals(config.toAbsolutePath().normalize().toString(), posix.get(3));
    }

    @Test
    public void doctorDoesNotCreateTheDirectoriesItOnlyChecks() throws Exception {
        Path root = temp.newFolder("doctor-readonly").toPath();
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        Path configPath = root.resolve(".pw-mcp/config.json");
        Files.createDirectories(Objects.requireNonNull(configPath.getParent()));
        Files.writeString(configPath, MAPPER.writeValueAsString(template), StandardCharsets.UTF_8);

        McpDoctor.Report report = McpDoctor.check(root, configPath, 200);

        //  诊断顺手建目录，会让排障结果依赖执行顺序，也让只读现场（镜像、审计快照）跑不动
        assertFalse("doctor 不得创建 audit 目录",
                Files.exists(root.resolve(template.audit().dir())));
        assertTrue("缺目录必须照实说成警告，而不是报错或静默建出来: " + report.checks(),
                report.checks().stream()
                        .anyMatch(check -> check.message() != null
                                && check.message().contains("created on first write")));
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
    public void doctorReportsEffectiveTimeoutAndItsSource() throws IOException {
        Path root = temp.newFolder("doctor-timeout-source").toPath();

        McpDoctor.Report defaults = McpDoctor.check(root);
        assertTimeoutCheck(defaults, McpDoctor.DEFAULT_TIMEOUT_MS, "default");

        McpDoctor.Report explicit = McpDoctor.check(root, root.resolve(".pw-mcp/config.json"),
                15_000, McpDoctor.TimeoutSource.CLI_OPTION);
        assertTimeoutCheck(explicit, 15_000, "--timeout");
    }

    private static void assertTimeoutCheck(McpDoctor.Report report, int timeoutMs, String source) {
        McpDoctor.Check check = report.checks().stream()
                .filter(candidate -> "Timeout".equals(candidate.name()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("doctor must report the effective timeout: "
                        + report.checks()));
        assertEquals(McpDoctor.Level.OK, check.level());
        assertEquals("effective " + timeoutMs + "ms (source=" + source + ")", check.message());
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
        assertEquals("泛型 value 键不得被过度遮蔽", "MyP@ssw0rd",
                AuditRedactor.value("value", "MyP@ssw0rd"));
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

        //  带前缀/后缀的键名不得绕过脱敏：value() 按键名、text() 按赋值键都要命中。
        assertEquals("<redacted>", AuditRedactor.value("mytoken", "abc123"));
        assertEquals("<redacted>", AuditRedactor.value("myApiKey", "abc123"));
        assertTrue(AuditRedactor.text("mytoken=abc123").contains("<redacted>"));
        assertFalse(AuditRedactor.text("mytoken=abc123").contains("abc123"));

        //  text() 与 value() 同口径：泛型 value/auth 整值不再被遮蔽，诊断现场得以保留。
        assertEquals("value=42", AuditRedactor.text("value=42"));
        assertEquals("auth=true", AuditRedactor.text("auth=true"));
        assertEquals("author=bob", AuditRedactor.text("author=bob"));
    }

    private Path createDist(String version) throws IOException {
        return createDist(version, "dist-" + version + ".zip");
    }

    private Path createDist(String version, String archiveName) throws IOException {
        Path stage = temp.newFolder("stage-" + archiveName.replace(".zip", "").replace('-', '_')).toPath();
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

        Path zip = temp.newFile(archiveName).toPath();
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

    @Test
    public void configWithoutBrowserSectionKeepsBrowserOff() throws IOException {
        Path file = temp.newFile("config-no-browser.json").toPath();
        Files.writeString(file, "{\"schemaVersion\":1,\"version\":\"1.2.3\",\"checksum\":\"sha256:"
                + "a".repeat(64) + "\",\"origins\":[\"codegen\"]}", StandardCharsets.UTF_8);
        McpProjectConfig parsed = McpProjectConfig.parse(file);
        assertFalse("missing browser section must not enable browser tools",
                parsed.browser().enabled());
    }

    @Test
    public void configRejectsWildcardAndBlankOrigins() throws IOException {
        Path wildcard = temp.newFile("config-wildcard.json").toPath();
        Files.writeString(wildcard, "{\"schemaVersion\":1,\"version\":\"1.2.3\",\"checksum\":\"sha256:"
                + "a".repeat(64) + "\",\"origins\":[\"*\"]}", StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class, () -> McpProjectConfig.parse(wildcard));

        Path blank = temp.newFile("config-blank-origin.json").toPath();
        Files.writeString(blank, "{\"schemaVersion\":1,\"version\":\"1.2.3\",\"checksum\":\"sha256:"
                + "a".repeat(64) + "\",\"origins\":[\" \"]}", StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class, () -> McpProjectConfig.parse(blank));
    }

    @Test
    public void configRejectsUnknownApprovalClass() throws IOException {
        Path file = temp.newFile("config-bad-approval.json").toPath();
        Files.writeString(file, "{\"schemaVersion\":1,\"version\":\"1.2.3\",\"checksum\":\"sha256:"
                + "a".repeat(64) + "\",\"origins\":[\"codegen\"],"
                + "\"approval\":{\"dir\":\"approvals\",\"requiredFor\":[\"wirte\"],\"mode\":\"ide-runtime\"}}",
                StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class, () -> McpProjectConfig.parse(file));
    }

    @Test
    public void configRejectsUnimplementedApprovalMode() throws IOException {
        Path file = temp.newFile("config-bad-mode.json").toPath();
        Files.writeString(file, "{\"schemaVersion\":1,\"version\":\"1.2.3\",\"checksum\":\"sha256:"
                + "a".repeat(64) + "\",\"origins\":[\"codegen\"],"
                + "\"approval\":{\"dir\":\"approvals\",\"requiredFor\":[\"write\"],\"mode\":\"out-of-band\"}}",
                StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class, () -> McpProjectConfig.parse(file));
    }

    @Test
    public void configRejectsNonIntegerSchemaVersion() throws IOException {
        for (String schema : new String[]{"true", "1.5", "\"1\"", "null"}) {
            Path file = temp.newFile("config-schema-" + schema.replaceAll("[^a-zA-Z0-9]", "") + ".json").toPath();
            Files.writeString(file, "{\"schemaVersion\":" + schema + ",\"version\":\"1.2.3\",\"checksum\":\"sha256:"
                    + "a".repeat(64) + "\",\"origins\":[\"codegen\"]}", StandardCharsets.UTF_8);
            assertThrows("非整数 schemaVersion " + schema + " 不得经 asInt 伪装成版本 1",
                    McpDistributionException.class, () -> McpProjectConfig.parse(file));
        }
    }

    @Test
    public void manifestRejectsNonIntegerSchemaVersion() throws IOException {
        Path file = temp.newFile("manifest-decimal.json").toPath();
        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("schemaVersion", 2.5);
        manifest.put("version", "1.2.3");
        manifest.put("configSchemaVersion", 1);
        manifest.put("transport", "stdio");
        manifest.put("mainClass", McpLauncherMain.class.getName());
        manifest.put("bridgeMainClass", McpStdioServer.class.getName());
        manifest.putObject("launchers").put("posix", "bin/pw-mcp").put("windows", "bin/pw-mcp.cmd");
        manifest.putArray("classpath").add("lib/pw-mcp-stub.jar");
        manifest.putObject("artifactSha256").put("lib/pw-mcp-stub.jar", "a".repeat(64));
        Files.writeString(file, MAPPER.writeValueAsString(manifest), StandardCharsets.UTF_8);

        assertThrows("清单 schemaVersion 为小数时 canConvertToInt 仍为 true，不得被当成整数 2",
                McpDistributionException.class, () -> McpArtifactManifest.parse(file));
    }

    @Test
    public void receiptRejectsNonIntegerConfigSchemaVersion() throws IOException {
        Path file = temp.newFile("receipt-bool.json").toPath();
        Files.writeString(file, "{\"version\":\"1.2.3\",\"configSchemaVersion\":true}",
                StandardCharsets.UTF_8);

        assertThrows("回执 configSchemaVersion 不得由布尔值伪装成 1",
                McpDistributionException.class, () -> McpInstallReceipt.read(file));
    }

    @Test
    public void launcherDerivesBrowserWriteFromRequiredFor() throws IOException {
        Path root = temp.newFolder("project-write-policy").toPath();
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        Map<String, String> saved = saveProperties();
        try {
            McpLauncher.applyProperties(new McpProjectConfig(template.schemaVersion(), template.version(),
                    template.checksum(), new McpProjectConfig.Browser(false), template.origins(),
                    template.governance(), template.audit(),
                    new McpProjectConfig.Approval("approvals", List.of("write"), "ide-runtime"),
                    template.aliases(), template.redaction()), root);
            assertEquals("ASK", System.getProperty(McpLauncher.BROWSER_WRITE_PROPERTY));

            McpLauncher.applyProperties(new McpProjectConfig(template.schemaVersion(), template.version(),
                    template.checksum(), new McpProjectConfig.Browser(false), template.origins(),
                    template.governance(), template.audit(),
                    new McpProjectConfig.Approval("approvals", List.of("read"), "ide-runtime"),
                    template.aliases(), template.redaction()), root);
            assertEquals("DENY", System.getProperty(McpLauncher.BROWSER_WRITE_PROPERTY));
        } finally {
            restoreProperties(saved);
        }
    }

    @Test
    public void auditDirCannotEscapeStateRootViaDriveRelativePath() {
        Path root = temp.getRoot().toPath();
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        McpProjectConfig escaping = new McpProjectConfig(template.schemaVersion(), template.version(),
                template.checksum(), new McpProjectConfig.Browser(false), template.origins(),
                template.governance(), new McpProjectConfig.Audit("C:pw"),
                template.approval(), template.aliases(), template.redaction());
        Map<String, String> saved = saveProperties();
        try {
            assertThrows(McpDistributionException.class, () -> McpLauncher.applyProperties(escaping, root));
        } finally {
            restoreProperties(saved);
        }
    }

    @Test
    public void driveRelativeArchiveAndChecksumPathsAreRejected() throws Exception {
        Path zip = temp.newFile("drive-relative.zip").toPath();
        try (ZipOutputStream zipped = new ZipOutputStream(Files.newOutputStream(zip))) {
            zipped.putNextEntry(new ZipEntry("C:escape.jar"));
            zipped.write(new byte[] {1});
            zipped.closeEntry();
        }
        Path dest = temp.newFolder("drive-relative-dest").toPath();
        assertThrows(McpDistributionException.class, () -> McpFiles.unzip(zip, dest));

        Path sums = temp.newFile("drive-relative.sums").toPath();
        Files.writeString(sums, "a".repeat(64) + "  C:escape.jar\n", StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class,
                () -> McpChecksums.verifyTree(dest, sums));
    }

    @Test
    public void unzipEnforcesEntryAndTotalSizeLimits() throws Exception {
        Path zip = temp.newFile("size-limits.zip").toPath();
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("a.bin"));
            out.write(new byte[6]);
            out.closeEntry();
            out.putNextEntry(new ZipEntry("b.bin"));
            out.write(new byte[5]);
            out.closeEntry();
        }

        Path tooLargeEntry = temp.newFolder("size-entry").toPath();
        assertThrows(McpDistributionException.class,
                () -> McpFiles.unzip(zip, tooLargeEntry, 4, 100));
        Path tooLargeTotal = temp.newFolder("size-total").toPath();
        assertThrows(McpDistributionException.class,
                () -> McpFiles.unzip(zip, tooLargeTotal, 6, 10));
        assertEquals("单条目限制必须在写盘前拒绝", 0, countRegularFiles(tooLargeEntry));
        assertEquals("总量预检必须挡住后续条目，而不是先写半份再失败", 1,
                countRegularFiles(tooLargeTotal));
    }

    @Test
    public void unzipRejectsSymlinkedParentInTarget() throws Exception {
        Path root = temp.newFolder("unzip-symlink").toPath();
        Path target = root.resolve("target");
        Files.createDirectories(target);
        Path outside = root.resolve("outside");
        Files.createDirectories(outside);
        Path linkedParent = target.resolve("linked");
        try {
            Files.createSymbolicLink(linkedParent, outside);
        } catch (IOException | UnsupportedOperationException e) {
            Assume.assumeTrue("当前环境不允许创建符号链接", false);
        }
        Path zip = temp.newFile("symlink-parent.zip").toPath();
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("linked/escaped.txt"));
            out.write("outside".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        assertThrows(McpDistributionException.class, () -> McpFiles.unzip(zip, target));

        assertFalse("不得通过目标目录中的符号链接写到外面",
                Files.exists(outside.resolve("escaped.txt")));
    }

    @Test
    public void launcherBootstrapDoesNotWriteConfigWhenDistributionVerificationFails() throws IOException {
        String previousHome = System.getProperty("pw.home");
        Path home = temp.newFolder("pw-home-bootstrap").toPath();
        System.setProperty("pw.home", home.toString());
        try {
            McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
            Files.createDirectories(paths.receipts());
            Path versionFile = paths.currentVersionFile();
            Path versionDir = versionFile.getParent();
            if (versionDir != null) {
                Files.createDirectories(versionDir);
            }
            Files.writeString(versionFile, "1.2.4\n", StandardCharsets.UTF_8);
            McpInstallReceipt.write(paths.receiptFile("1.2.4"),
                    McpInstallReceipt.create("1.2.4", "test", "sha256:" + "a".repeat(64),
                            "sha256:" + "b".repeat(64), 1));
            Path config = home.resolve("state/config.json");

            assertThrows(McpDistributionException.class,
                    () -> McpLauncher.serve(new String[]{"serve", "--config", config.toString()}));

            assertFalse("分发校验失败时不得留下半初始化配置", Files.exists(config));
        } finally {
            if (previousHome == null) {
                System.clearProperty("pw.home");
            } else {
                System.setProperty("pw.home", previousHome);
            }
        }
    }

    private static long countRegularFiles(Path root) throws IOException {
        if (!Files.exists(root)) {
            return 0;
        }
        try (var walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).count();
        }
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
