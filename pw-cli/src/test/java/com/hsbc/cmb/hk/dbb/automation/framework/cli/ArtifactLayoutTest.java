package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * {@link ArtifactLayout} 的落点与包名推导。
 *
 * <p>这一层是"产物落在哪"的唯一事实来源：目录与包名必须同构，否则 javac 报错；
 * 而这类错误在文件已经生成之后最难发现，所以推导失败要在这里就拒绝。</p>
 */
public class ArtifactLayoutTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void derivesFeatureAndRolePathsFromConfiguredBases() throws Exception {
        Path root = folder.newFolder("project").toPath();
        writeConf(root, """
                pw.artifacts.java.root = src/test/java
                pw.artifacts.feature.base = src/test/resources/features/function
                pw.artifacts.glue.base = src/test/java/com/acme/tests/function
                pw.artifacts.steps.base = src/test/java/com/acme/tests/function
                pw.artifacts.pages.base = src/test/java/com/acme/tests/function
                """);

        ArtifactLayout layout = ArtifactLayout.fromConfig(root);
        ArtifactLayout.Targets targets = layout.targets("login", "v2");

        assertEquals(root.resolve("src/test/resources/features/function/login.v2.feature"),
                targets.featureFile());
        assertEquals(root.resolve("src/test/java/com/acme/tests/function/login/glue/LoginGlue.java"),
                targets.glueFile());
        assertEquals(root.resolve("src/test/java/com/acme/tests/function/login/steps/LoginSteps.java"),
                targets.stepsFile());
        assertEquals(root.resolve("src/test/java/com/acme/tests/function/login/page/LoginPage.java"),
                targets.pageFile());
    }

    @Test
    public void derivesPackageFromDirectorySoPathAndPackageStayInSync() throws Exception {
        Path root = folder.newFolder("project").toPath();
        writeConf(root, """
                pw.artifacts.java.root = src/test/java
                pw.artifacts.glue.base = src/test/java/com/acme/tests/function
                pw.artifacts.steps.base = src/test/java/com/acme/tests/function
                pw.artifacts.pages.base = src/test/java/com/acme/tests/function
                """);

        ArtifactLayout.Targets targets = ArtifactLayout.fromConfig(root).targets("payment_transfer", "v1");

        assertEquals("com.acme.tests.function.payment_transfer.glue", targets.gluePackage());
        assertEquals("com.acme.tests.function.payment_transfer.steps", targets.stepsPackage());
        assertEquals("com.acme.tests.function.payment_transfer.page", targets.pagePackage());
        assertEquals("PaymentTransferGlue", targets.glueClassName());
    }

    @Test
    public void areaGroupsArtifactsAndPrefixesClassNames() throws Exception {
        Path root = folder.newFolder("project").toPath();
        writeConf(root, """
                pw.artifacts.java.root = src/test/java
                pw.artifacts.feature.base = src/test/resources/features
                pw.artifacts.glue.base = src/test/java/com/acme/tests
                pw.artifacts.steps.base = src/test/java/com/acme/tests
                pw.artifacts.pages.base = src/test/java/com/acme/tests
                """);

        ArtifactLayout layout = ArtifactLayout.fromConfig(root);
        ArtifactLayout.Targets targets = layout.targets("username_validation", "v1", "logon");

        assertEquals(root.resolve("src/test/java/com/acme/tests/logon/username_validation/glue/LogonUsernameValidationGlue.java"),
                targets.glueFile());
        assertEquals("com.acme.tests.logon.username_validation.glue", targets.gluePackage());
        assertEquals("LogonUsernameValidationSteps", targets.stepsClassName());
        assertEquals("LogonUsernameValidationPage", targets.pageClassName());
        assertEquals("feature 文件名跟着分区进目录，标题仍是功能名",
                root.resolve("src/test/resources/features/logon/username_validation.v1.feature"),
                targets.featureFile());
        assertEquals("username_validation", targets.featureName());
    }

    @Test
    public void areaWithHyphenIsNormalisedAndPrefixIsNotDuplicated() throws Exception {
        Path root = folder.newFolder("project").toPath();
        writeConf(root, """
                pw.artifacts.java.root = src/test/java
                pw.artifacts.glue.base = src/test/java/com/acme/tests
                """);
        ArtifactLayout layout = ArtifactLayout.fromConfig(root);

        //  写成 pre-logon 也接受：连字符进不了包名，规范成下划线
        ArtifactLayout.Targets preLogon = layout.targets("register", "v1", "pre-logon");
        assertEquals("com.acme.tests.pre_logon.register.glue", preLogon.gluePackage());
        assertEquals("PreLogonRegisterGlue", preLogon.glueClassName());

        //  功能名已经带分区前缀时不再叠加
        ArtifactLayout.Targets logon = layout.targets("logon_username_validation", "v1", "logon");
        assertEquals("LogonUsernameValidationGlue", logon.glueClassName());
    }

    @Test
    public void areaEqualToFunctionIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> ArtifactLayout.validateArea("logon", "logon"));
        assertThrows(IllegalArgumentException.class, () -> ArtifactLayout.validateArea("Logon X", "login"));
        assertEquals("pre_logon", ArtifactLayout.validateArea("pre-logon", "register"));
    }

    @Test
    public void baseOutsideJavaRootIsRejectedInsteadOfWritingUncompilableFiles() throws Exception {
        Path root = folder.newFolder("project").toPath();
        writeConf(root, """
                pw.artifacts.java.root = src/test/java
                pw.artifacts.glue.base = ../elsewhere
                """);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ArtifactLayout.fromConfig(root).targets("login", "v1"));

        assertTrue(error.getMessage().contains("包名无法推导"));
    }

    @Test
    public void functionMustBeALegalPackageSegment() {
        assertThrows(IllegalArgumentException.class, () -> ArtifactLayout.validateFunction("Login"));
        assertThrows(IllegalArgumentException.class, () -> ArtifactLayout.validateFunction("login-x"));
        assertThrows(IllegalArgumentException.class, () -> ArtifactLayout.validateFunction("../etc"));
        assertThrows(IllegalArgumentException.class, () -> ArtifactLayout.validateFunction(""));
        assertEquals("login", ArtifactLayout.validateFunction(" login "));
    }

    @Test
    public void versionMustBeVPlusNumber() {
        assertThrows(IllegalArgumentException.class, () -> ArtifactLayout.validateVersion("2"));
        assertThrows(IllegalArgumentException.class, () -> ArtifactLayout.validateVersion("v2.1"));
        assertThrows(IllegalArgumentException.class, () -> ArtifactLayout.validateVersion("latest"));
        assertEquals("v3", ArtifactLayout.validateVersion(" v3 "));
    }

    @Test
    public void requirementFileFollowsTheRequirementsTree() throws Exception {
        Path root = folder.newFolder("project").toPath();
        writeConf(root, "pw.requirements.root = docs/requirements");

        Path file = ArtifactLayout.fromConfig(root).requirementFile("login", "v2");

        assertEquals(root.resolve("docs/requirements/login/v2/requirement.md"), file);
    }

    @Test
    public void projectConfigParsesFlatKeysAndIgnoresBlocks() {
        java.util.Map<String, String> parsed = ProjectConfig.parse("""
                # 注释
                pw.artifacts.glue.base = src/test/java/com/acme/function
                pw.artifacts.feature.base : "src/test/resources/features/function"
                nested {
                  pw.artifacts.glue.base = ignored
                }
                """);

        assertEquals("src/test/java/com/acme/function", parsed.get("pw.artifacts.glue.base"));
        assertEquals("src/test/resources/features/function", parsed.get("pw.artifacts.feature.base"));
        assertEquals("块内的键不参与解析：布局配置是扁平的", 2, parsed.size());
    }

    private static void writeConf(Path root, String content) throws IOException {
        Files.writeString(root.resolve("pw.conf"), content, StandardCharsets.UTF_8);
    }
}
