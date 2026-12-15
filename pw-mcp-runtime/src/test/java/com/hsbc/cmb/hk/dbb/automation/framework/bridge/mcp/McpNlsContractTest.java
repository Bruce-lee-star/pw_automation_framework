package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * MCP 文案（NLS）契约：三种语言都能渲染、占位符由常量注入、脏数据在加载期就被拒。
 */
public class McpNlsContractTest {

    private static final Pattern HAN = Pattern.compile("[\\u4e00-\\u9fa5]");
    private static final Pattern NAMED_PLACEHOLDER = Pattern.compile("\\{[A-Za-z][A-Za-z0-9_]*}");
    private static final Path BUNDLE = Path.of("src", "main", "resources", "mcp", "mcp.nls.json");

    @After
    public void clearNls() {
        McpNls.reset();
        System.clearProperty(McpNls.DIR_PROPERTY);
        System.clearProperty(McpNls.NAME_PROPERTY);
        System.clearProperty(McpNls.FILE_PROPERTY);
        System.clearProperty("pw.root");
    }

    @Test
    public void directoryPlusFileNameLocatesTheUniqueBundle() throws IOException {
        Path dir = Files.createTempDirectory("biz-nls-name");
        dir.toFile().deleteOnExit();
        Path named = dir.resolve("mcp-login.nls.json");
        Files.writeString(named, """
                {"en-US": {"mcp.tool.close_page.desc": "Close the page"}}
                """, StandardCharsets.UTF_8);
        named.toFile().deleteOnExit();
        System.setProperty(McpNls.DIR_PROPERTY, dir.toString());
        System.setProperty(McpNls.NAME_PROPERTY, "mcp-login.nls.json");

        McpNls.configure(null, "en-US");

        assertEquals("en-US", McpNls.language());
        assertEquals(named.toAbsolutePath().normalize().toString(),
                Path.of(McpNls.file()).toAbsolutePath().normalize().toString());
    }

    @Test
    public void directoryMayPointStraightAtTheFile() throws IOException {
        Path dir = Files.createTempDirectory("biz-nls-direct");
        dir.toFile().deleteOnExit();
        Path file = dir.resolve("mcp.nls.json");
        Files.writeString(file, """
                {"zh-CN": {"mcp.tool.close_page.desc": "关闭页面"}}
                """, StandardCharsets.UTF_8);
        file.toFile().deleteOnExit();
        System.setProperty(McpNls.DIR_PROPERTY, file.toString());

        McpNls.configure(null, "zh-CN");

        assertEquals("zh-CN", McpNls.language());
    }

    @Test
    public void relativeFileIsResolvedAgainstTheProjectRoot() throws IOException {
        Path root = Files.createTempDirectory("biz-root-rel");
        root.toFile().deleteOnExit();
        Path nls = Files.createDirectories(root.resolve("src/test/resources/nls"));
        nls.toFile().deleteOnExit();
        Path file = nls.resolve("mcp.nls.json");
        Files.writeString(file, """
                {"zh-HK": {"mcp.tool.close_page.desc": "關閉頁面"}}
                """, StandardCharsets.UTF_8);
        file.toFile().deleteOnExit();
        System.setProperty("pw.root", root.toString());

        McpNls.configure("src/test/resources/nls/mcp.nls.json", "zh-HK");

        assertEquals("zh-HK", McpNls.language());
        assertEquals(file.toAbsolutePath().normalize().toString(),
                Path.of(McpNls.file()).toAbsolutePath().normalize().toString());
    }

    @Test
    public void directoryAloneIsRejectedAndListsTheCandidates() throws IOException {
        Path dir = Files.createTempDirectory("biz-nls-candidates");
        dir.toFile().deleteOnExit();
        for (String name : List.of("NLS_idv_logon.json", "reset.json")) {
            Path file = dir.resolve(name);
            Files.writeString(file, "{}", StandardCharsets.UTF_8);
            file.toFile().deleteOnExit();
        }
        System.setProperty(McpNls.DIR_PROPERTY, dir.toString());

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> McpNls.configure(null, "zh-CN"));
        //  业务仓文件名不固定：只给目录时必须让运维看见"可选哪些"，而不是猜一个默认名。
        assertTrue(error.getMessage(), error.getMessage().contains(McpNls.NAME_PROPERTY));
        assertTrue(error.getMessage(), error.getMessage().contains("NLS_idv_logon.json"));
        assertTrue(error.getMessage(), error.getMessage().contains("reset.json"));
    }

    @Test
    public void directoryPropertyPinsTheBusinessBundle() throws IOException {
        Path dir = Files.createTempDirectory("biz-nls");
        dir.toFile().deleteOnExit();
        Path file = dir.resolve("NLS_mcp_bridge.json");
        Files.writeString(file, """
                {"zh-CN": {"mcp.tool.close_page.desc": "关闭页面"}}
                """, StandardCharsets.UTF_8);
        file.toFile().deleteOnExit();
        System.setProperty(McpNls.DIR_PROPERTY, dir.toString());
        System.setProperty(McpNls.NAME_PROPERTY, "NLS_mcp_bridge.json");

        McpNls.configure(null, "zh-CN");
        assertEquals(file.toAbsolutePath().normalize().toString(),
                Path.of(McpNls.file()).toAbsolutePath().normalize().toString());
    }

    @Test
    public void nameAloneIsSearchedUnderTheBusinessRepoNlsDirs() throws IOException {
        Path root = Files.createTempDirectory("biz-nls-nameonly");
        root.toFile().deleteOnExit();
        Path nls = Files.createDirectories(root.resolve("src/test/resources/nls"));
        nls.toFile().deleteOnExit();
        Path file = nls.resolve("NLS_bridge.json");
        Files.writeString(file, """
                {"en-US": {"mcp.tool.close_page.desc": "Close the page"}}
                """, StandardCharsets.UTF_8);
        file.toFile().deleteOnExit();
        System.setProperty("pw.root", root.toString());
        System.setProperty(McpNls.NAME_PROPERTY, "NLS_bridge.json");

        McpNls.configure(null, "en-US");
        assertEquals("en-US", McpNls.language());
        assertEquals(file.toAbsolutePath().normalize().toString(),
                Path.of(McpNls.file()).toAbsolutePath().normalize().toString());
    }

    @Test
    public void directoryPropertyWithoutTheBundleFailsInsteadOfFallingBack() throws IOException {
        Path dir = Files.createTempDirectory("biz-nls-empty");
        dir.toFile().deleteOnExit();
        System.setProperty(McpNls.DIR_PROPERTY, dir.toString());
        System.setProperty(McpNls.NAME_PROPERTY, "NLS_missing.json");

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> McpNls.configure(null, "zh-CN"));
        assertTrue(error.getMessage(), error.getMessage().contains("has no NLS_missing.json"));
    }

    @Test
    public void businessRepoUnderProjectRootWinsOverTheBundledCopy() throws IOException {
        Path root = Files.createTempDirectory("biz-project");
        root.toFile().deleteOnExit();
        Path nls = Files.createDirectories(root.resolve("src/test/resources/nls"));
        nls.toFile().deleteOnExit();
        Path file = nls.resolve("mcp.nls.json");
        Files.writeString(file, """
                {"de-DE": {"mcp.tool.close_page.desc": "Seite schliessen"}}
                """, StandardCharsets.UTF_8);
        file.toFile().deleteOnExit();
        System.setProperty("pw.root", root.toString());
        //  系统 Locale 是 zh-CN，业务文件里没有它 → 落到文件首个语言，证明生效的是业务仓那份，
        //  而不是 classpath 里自带的三语言副本（那份会解析出 zh-CN）。
        McpNls.configure(null, null);

        assertEquals("de-DE", McpNls.language());
        assertEquals("first-key", McpNls.source());
        assertEquals(file.toAbsolutePath().normalize().toString(),
                Path.of(McpNls.file()).toAbsolutePath().normalize().toString());
    }

    @Test
    public void punctuationStaysInsideItsLanguageFamily() {
        //  回执文案里也有占位符（{hits} / {last}）：一并给值，才能把"命中多个"这类文案本身
        //  也纳入标点与全角的检查——它们才是模型最常读到的那几句。
        Map<String, String> vars = Map.of(
                "max", String.valueOf(McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS),
                "default", String.valueOf(McpBoundaries.DEFAULT_SNAPSHOT_PAGE_ELEMENTS),
                "hits", "3",
                "last", "2",
                "property", "pw.mcp.pageNls.dir");
        for (String language : List.of("zh-CN", "zh-HK", "en-US")) {
            McpNls.configure(null, language);
            for (String key : McpToolCatalog.nlsKeys()) {
                String text = McpNls.t(key, vars);
                //  全角空格是复制粘贴最常见的脏字符：看起来是空格，比对永远不相等。
                assertFalse(key + " has U+3000: " + text, text.indexOf('\u3000') >= 0);
                if (language.startsWith("en-")) {
                    assertFalse(key + " mixes CJK punctuation: " + text,
                            Pattern.compile("[，；：！？（）【】「」『』、。]").matcher(text).find());
                    assertFalse(key + " has full-width chars: " + text,
                            Pattern.compile("[\\uFF00-\\uFFEF]").matcher(text).find());
                }
            }
        }
    }

    @Test
    public void zhCnRendersTheSameTextAsBeforeTheMigration() {
        McpNls.configure(null, "zh-CN");
        assertEquals("zh-CN", McpNls.language());
        JsonNode tools = McpToolCatalog.tools(true);

        JsonNode snapshot = find(tools, McpToolCatalog.SNAPSHOT);
        assertNotNull(snapshot);
        String description = snapshot.path("description").asText();
        //  迁移前后逐字一致：既有用例断言过这些片段，NLS 化不能把它们改掉。
        assertTrue(description, description.startsWith("返回当前页面的有界 ARIA 快照与稳定定位符"));
        assertTrue(description, description.contains("单页默认 200 个节点、最多 500 个"));
        assertTrue(description, description.contains("refSchema 声明 ref 形态"));

        JsonNode maxElements = snapshot.path("inputSchema").path("properties").path("maxElements");
        assertEquals("可选：本次最多返回的元素数（1-500，默认 200）",
                maxElements.path("description").asText());
    }

    @Test
    public void englishAndTraditionalChineseAreFullyTranslated() {
        for (String language : List.of("en-US", "zh-HK")) {
            McpNls.configure(null, language);
            JsonNode tools = McpToolCatalog.tools(true);
            List<String> leftovers = new ArrayList<>();
            for (JsonNode tool : tools) {
                String description = tool.path("description").asText();
                if ("en-US".equals(language) && HAN.matcher(description).find()) {
                    leftovers.add(tool.path("name").asText() + ": " + description);
                }
                assertFalse(language + " " + tool.path("name").asText(),
                        NAMED_PLACEHOLDER.matcher(description).find() || description.isBlank());
                for (JsonNode property : tool.path("inputSchema").path("properties")) {
                    String text = property.path("description").asText();
                    assertFalse(language + " schema " + tool.path("name").asText() + " " + text,
                            text.isBlank());
                    //  只抓 {name} 这种命名占位符；inputJson 的 "defaults to {}" 是正当机器值。
                    assertFalse(language + " schema " + tool.path("name").asText() + " " + text,
                            NAMED_PLACEHOLDER.matcher(text).find());
                }
            }
            assertTrue(language + " still has Chinese: " + leftovers, leftovers.isEmpty());
        }
    }

    @Test
    public void placeholdersComeFromBoundaryConstants() {
        assertEquals(String.valueOf(McpBoundaries.DEFAULT_SNAPSHOT_PAGE_ELEMENTS),
                rendered("maxElements").replaceAll(".*默认 (\\d+).*", "$1"));
        McpNls.configure(null, "en-US");
        String english = McpNls.t("mcp.arg.maxElements.desc", Map.of(
                "max", String.valueOf(McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS),
                "default", String.valueOf(McpBoundaries.DEFAULT_SNAPSHOT_PAGE_ELEMENTS)));
        assertTrue(english, english.contains("1-500") && english.contains("default 200"));
    }

    @Test
    public void missingPlaceholderValueFailsInsteadOfShippingHalfATemplate() {
        McpNls.configure(null, "zh-CN");
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> McpNls.t("mcp.arg.maxElements.desc"));
        assertTrue(error.getMessage(), error.getMessage().contains("{max}"));
    }

    @Test
    public void undeclaredLanguageIsRejectedWithTheAvailableList() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> McpNls.configure(null, "fr-FR"));
        assertTrue(error.getMessage(), error.getMessage().contains("zh-CN"));
        assertTrue(error.getMessage(), error.getMessage().contains("en-US"));
    }

    @Test
    public void localeFormatsAreNormalisedBeforeLookup() {
        McpNls.configure(null, "ZH_hk");
        assertEquals("zh-HK", McpNls.language());
    }

    @Test
    public void unknownLocaleFallsBackToTheFirstDeclaredLanguage() throws IOException {
        Path bundle = tempBundle("""
                {"de-DE": {"mcp.tool.close_page.desc": "Seite schliessen"}}
                """);
        McpNls.configure(bundle.toString(), null);
        assertEquals("de-DE", McpNls.language());
        assertEquals("first-key", McpNls.source());
    }

    @Test
    public void nonLanguageTopLevelKeyIsRejected() throws IOException {
        Path bundle = tempBundle("""
                {"log": {"level": "INFO"}, "en-US": {"mcp.tool.close_page.desc": "Close the page"}}
                """);
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> McpNls.configure(bundle.toString(), null));
        assertTrue(error.getMessage(), error.getMessage().contains("is not a language tag"));
        assertTrue(error.getMessage(), error.getMessage().contains("log"));
    }

    @Test
    public void keysThatDifferOnlyByCaseAreRejected() throws IOException {
        Path bundle = tempBundle("""
                {"en-US": {"mcp.tool.close_page.desc": "a", "MCP.TOOL.CLOSE_PAGE.DESC": "b"}}
                """);
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> McpNls.configure(bundle.toString(), null));
        assertTrue(error.getMessage(), error.getMessage().contains("differ only by case"));
    }

    @Test
    public void missingFileFailsWithTheResolvedPath() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> McpNls.configure("no/such/mcp.nls.json", "zh-CN"));
        //  相对路径按工程根展开后回报，所以只断言文件名与"找不到"，不断言原样的相对串。
        assertTrue(error.getMessage(), error.getMessage().contains("mcp.nls.json"));
        assertTrue(error.getMessage(), error.getMessage().contains("file not found"));
    }

    @Test
    public void bundledBundleCoversEveryKeyTheCatalogAsksFor() {
        for (String language : List.of("zh-CN", "en-US", "zh-HK")) {
            McpNls.configure(null, language);
            McpToolCatalog.validateNls();
            for (String key : McpToolCatalog.nlsKeys()) {
                assertTrue(language + " missing " + key, McpNls.hasKey(key));
            }
        }
    }

    /** call_api 是整面可选工具：漏一条文案必须在启动期炸，而不是等客户端 tools/list。 */
    @Test
    public void missingCallApiDescriptionFailsAtStartup() throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode root = (ObjectNode) mapper.readTree(Files.readString(BUNDLE));
        for (JsonNode language : root) {
            ((ObjectNode) language).remove("mcp.tool.call_api.desc");
        }
        Path bundle = tempBundle(mapper.writeValueAsString(root));
        McpNls.configure(bundle.toString(), "en-US");

        IllegalStateException error = assertThrows(IllegalStateException.class,
                McpToolCatalog::validateNls);
        assertTrue(error.getMessage(), error.getMessage().contains("mcp.tool.call_api.desc"));
    }

    private static String rendered(String argument) {
        McpNls.configure(null, "zh-CN");
        return McpNls.t("mcp.arg." + argument + ".desc", Map.of(
                "max", String.valueOf(McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS),
                "default", String.valueOf(McpBoundaries.DEFAULT_SNAPSHOT_PAGE_ELEMENTS)));
    }

    private static JsonNode find(JsonNode tools, String name) {
        for (JsonNode tool : tools) {
            if (name.equals(tool.path("name").asText())) {
                return tool;
            }
        }
        return null;
    }

    private static Path tempBundle(String json) throws IOException {
        Path directory = Files.createTempDirectory("mcp-nls");
        directory.toFile().deleteOnExit();
        Path file = directory.resolve("mcp.nls.json");
        Files.writeString(file, json, StandardCharsets.UTF_8);
        file.toFile().deleteOnExit();
        return file;
    }
}