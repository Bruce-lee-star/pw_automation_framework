package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.MultiPageCodegen;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 产物出口（评审 P0-6）：一个代码块 = 一个 UTF-8 {@code .java} 文件，文件名安全且互不覆盖。 */
public class CodegenExporterTest {

    @Test
    public void writesOneJavaFilePerBlock() throws Exception {
        Path dir = Files.createTempDirectory("codegen-export-");
        try {
            MultiPageCodegen.MultiPageResult result = new MultiPageCodegen.MultiPageResult(
                    "PAGE_CODE", "STEP_CODE", "ASSERT_CODE",
                    List.of(block("LoginPage", "public class LoginPage {}"),
                            block("HomePage", "public class HomePage {}")),
                    List.of(block("LoginSteps", "public class LoginSteps {}")),
                    List.of(block("LoginAssert", "public class LoginAssert {}")));

            Path out = CodegenExporter.export(result, dir);

            assertEquals(dir, out);
            assertEquals("public class LoginPage {}", Files.readString(dir.resolve("LoginPage.java")));
            assertEquals("public class HomePage {}", Files.readString(dir.resolve("HomePage.java")));
            assertEquals("public class LoginSteps {}", Files.readString(dir.resolve("LoginSteps.java")));
            assertEquals("public class LoginAssert {}", Files.readString(dir.resolve("LoginAssert.java")));
            try (var files = Files.list(dir)) {
                assertEquals(4, files.count());
            }
        } finally {
            deleteTree(dir);
        }
    }

    /** 重名让位时，声明/构造器/内部类型引用必须同步改名，字符串和注释不得被误改。 */
    @Test
    public void duplicateClassNameRenamesAllJavaReferences() throws Exception {
        Path dir = Files.createTempDirectory("codegen-export-rename-");
        try {
            String code = "package com.example;\n"
                    + "// Duplicate in comment\n"
                    + "public class Duplicate {\n"
                    + "    private Duplicate self = new Duplicate();\n"
                    + "    private String label = \"Duplicate\";\n"
                    + "}\n";
            MultiPageCodegen.MultiPageResult result = new MultiPageCodegen.MultiPageResult(
                    "", "", "", List.of(block("a", code), block("b", code)), List.of(), List.of());

            CodegenExporter.export(result, dir);
            String renamed = Files.readString(dir.resolve("com/example/Duplicate_2.java"));

            assertTrue(renamed.contains("public class Duplicate_2 {"));
            assertTrue(renamed.contains("private Duplicate_2 self = new Duplicate_2();"));
            assertTrue("字符串字面量不得被重命名", renamed.contains("\"Duplicate\""));
            assertTrue("注释不得被重命名", renamed.contains("// Duplicate in comment"));
        } finally {
            deleteTree(dir);
        }
    }

    @Test
    public void unsafeLabelsAreSanitizedAndDuplicatesNeverOverwrite() throws Exception {
        Path dir = Files.createTempDirectory("codegen-export-");
        try {
            MultiPageCodegen.MultiPageResult result = new MultiPageCodegen.MultiPageResult(
                    "", "", "",
                    List.of(block("../../Login/Page", "A"), block("LoginPage", "B"),
                            block("LoginPage", "C"), block("", "D")),
                    List.of(), List.of());

            CodegenExporter.export(result, dir);

            try (var names = Files.list(dir)) {
                for (Path f : names.toList()) {
                    // Path#getFileName() 对根路径返回 null：显式断言，避免 NPE 伪装成断言失败
                    // （也是 SpotBugs NP_NULL_ON_SOME_PATH_FROM_RETURN_VALUE 的语义收口）。
                    Path fileName = f.getFileName();
                    assertNotNull("导出文件必须有文件名: " + f, fileName);
                    assertTrue("文件名不得带路径分隔符: " + fileName,
                            fileName.toString().matches("[A-Za-z0-9_]+\\.java"));
                }
            }
            try (var files = Files.list(dir)) {
                assertEquals("4 个块必须各占一个文件，重名不得覆盖", 4, files.count());
            }
            assertEquals("GeneratedCode.java",
                    CodegenExporter.sanitize("") + ".java");
            assertEquals("Code_1Page.java", CodegenExporter.sanitize("1Page") + ".java");
        } finally {
            deleteTree(dir);
        }
    }

    /** R5-20：重名时源码类名跟着文件名改，且绝不覆盖目标目录已有文件。 */
    @Test
    public void duplicateClassRenamesSourceAndKeepsExistingFile() throws Exception {
        Path dir = Files.createTempDirectory("codegen-export-");
        try {
            Files.writeString(dir.resolve("LoginPage.java"), "KEEP-ME");
            MultiPageCodegen.MultiPageResult result = new MultiPageCodegen.MultiPageResult(
                    "", "", "",
                    List.of(block("LoginPage", "public class LoginPage {}"),
                            block("LoginPage", "public class LoginPage {}")),
                    List.of(), List.of());

            CodegenExporter.export(result, dir);

            assertEquals("已有文件不得覆盖", "KEEP-ME", Files.readString(dir.resolve("LoginPage.java")));
            assertEquals("public class LoginPage_2 {}", Files.readString(dir.resolve("LoginPage_2.java")));
            assertEquals("public class LoginPage_3 {}", Files.readString(dir.resolve("LoginPage_3.java")));
        } finally {
            deleteTree(dir);
        }
    }

    /** N-07：带生成标记的文件是上一轮产物，允许导出覆盖更新；无标记的用户文件仍保留。 */
    @Test
    public void existingGeneratedFileIsOverwrittenOnReExport() throws Exception {
        Path dir = Files.createTempDirectory("codegen-export-");
        try {
            Files.writeString(dir.resolve("New.java"),
                    "// GENERATED BY CodegenInspector V3\npublic class Old {}");
            MultiPageCodegen.MultiPageResult result = new MultiPageCodegen.MultiPageResult(
                    "", "", "", List.of(block("LoginPage", "public class New {}")), List.of(), List.of());

            CodegenExporter.export(result, dir);

            assertEquals("public class New {}", Files.readString(dir.resolve("New.java")));
        } finally {
            deleteTree(dir);
        }
    }

    /** package 声明必须落成同名子目录：产物拷进 src/main/java 后路径与包名一致（T17）。 */
    @Test
    public void packageDeclarationCreatesMatchingSubdirectories() throws Exception {
        Path dir = Files.createTempDirectory("codegen-export-");
        try {
            String pageCode = "package com.acme.pages;\n\npublic class LoginPage {}";
            MultiPageCodegen.MultiPageResult result = new MultiPageCodegen.MultiPageResult(
                    "", "", "",
                    List.of(block("LoginPage", pageCode)),
                    List.of(block("LoginSteps", "package com.acme.steps;\npublic class LoginSteps {}")),
                    List.of());

            CodegenExporter.export(result, dir);

            Path page = dir.resolve("com/acme/pages/LoginPage.java");
            assertTrue("必须按 package 建子目录", Files.exists(page));
            assertEquals(pageCode, Files.readString(page));
            assertTrue(Files.exists(dir.resolve("com/acme/steps/LoginSteps.java")));
        } finally {
            deleteTree(dir);
        }
    }

    /** 非法 package 声明不得参与路径拼接（防路径穿越），产物落回导出根目录。 */
    @Test
    public void suspiciousPackageCannotEscapeExportDir() throws Exception {
        Path dir = Files.createTempDirectory("codegen-export-");
        try {
            MultiPageCodegen.MultiPageResult result = new MultiPageCodegen.MultiPageResult(
                    "", "", "",
                    List.of(block("Evil", "package ../../evil;\npublic class Evil {}")),
                    List.of(), List.of());

            CodegenExporter.export(result, dir);

            assertTrue("非法 package 应退回根目录", Files.exists(dir.resolve("Evil.java")));
            assertEquals("", CodegenExporter.packageOf("package ../../evil;"));
            assertEquals("", CodegenExporter.packageOf("package com.acme; import x;"));
        } finally {
            deleteTree(dir);
        }
    }

    /** P2-04：文件名必须与源码里的 public class 同名（含中文类名），否则拷进工程 javac 报错。 */
    @Test
    public void fileNameMatchesPublicClassEvenForCjkName() throws Exception {
        Path dir = Files.createTempDirectory("codegen-export-");
        try {
            MultiPageCodegen.MultiPageResult result = new MultiPageCodegen.MultiPageResult(
                    "public class 登录页 {}", "", "",
                    List.of(block("登录页", "public class 登录页 {}")), List.of(), List.of());
            CodegenExporter.export(result, dir);

            assertTrue("必须按 public class 名命名，而不是把中文净化成下划线",
                    Files.exists(dir.resolve("登录页.java")));
            assertEquals("public class 登录页 {}", Files.readString(dir.resolve("登录页.java")));
            assertEquals("登录页", CodegenExporter.publicClassName("public class 登录页 extends Base {}"));
            assertEquals("LoginPage", CodegenExporter.publicClassName("public class LoginPage {"));
            assertEquals(null, CodegenExporter.publicClassName("// public class Fake {"));
            assertEquals("Real", CodegenExporter.publicClassName(
                    "/*\npublic class Fake {}\n*/\npublic class Real {}"));
        } finally {
            deleteTree(dir);
        }
    }

    @Test
    public void missingOrEmptyResultIsRejected() throws Exception {
        assertThrows(IllegalStateException.class, () -> CodegenExporter.export(null, Path.of("target")));
        Path dir = Files.createTempDirectory("codegen-export-");
        try {
            MultiPageCodegen.MultiPageResult empty = new MultiPageCodegen.MultiPageResult(
                    "", "", "", List.of(), List.of(), List.of());
            assertThrows(IllegalStateException.class, () -> CodegenExporter.export(empty, dir));
        } finally {
            deleteTree(dir);
        }
    }

    private static MultiPageCodegen.CodeBlock block(String label, String code) {
        return new MultiPageCodegen.CodeBlock(label, code);
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
