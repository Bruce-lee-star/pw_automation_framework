package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.intent.cli.SkeletonCli;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * 业务页面文案目录：多文件合并、宽松加载、可见形态归一、反向查 key、查询工具契约。
 *
 * <p>这里的夹具刻意复刻业务仓的真实形状：顶层带 {@code log} 数据表、只有大小写差异的 key、
 * 值里混着 {@code <strong>} / {@code &nbsp;} / {@code {{user}}}。这些都是现有资产，
 * 加载器必须吃下去而不是要求业务仓先改文件。</p>
 */
public class PageNlsContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @After
    public void clearState() {
        PageNls.reset();
        System.clearProperty(PageNls.FILE_PROPERTY);
        System.clearProperty(PageNls.DIR_PROPERTY);
        System.clearProperty(PageNls.FILTER_PROPERTY);
        System.clearProperty(PageNls.LOCALE_PROPERTY);
        System.clearProperty("pw.root");
    }

    // ------------------------------------------------------------------ 加载

    @Test
    public void directoryMergesEveryJsonAndKeepsLanguagesTogether() throws IOException {
        Path dir = bundle("""
                {"en-US": {"button_next": "Next", "user_name": "Username"},
                 "zh-HK": {"button_next": "下一頁", "user_name": "用戶名稱"}}
                """, """
                {"en-US": {"reset_password_1": "Reset Password"},
                 "zh-HK": {"reset_password_1": "重設密碼"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "zh-HK");

        PageNls.Bundle bundle = PageNls.current();
        assertEquals(3, bundle.entries().size());
        assertEquals("zh-HK", bundle.language());
        assertEquals(List.of("en-US", "zh-HK"), bundle.languages());
        PageNls.Entry entry = bundle.byKey("button_next");
        assertNotNull(entry);
        //  两种语言必须落在同一条 Entry 上，否则按 key 查只会碰运气命中某个语言
        assertEquals("下一頁", entry.visible("zh-HK"));
        assertEquals("Next", entry.raw("en-US"));
    }

    @Test
    public void nonLanguageTablesAndCaseTwinsAreTolerated() throws IOException {
        Path dir = bundle("""
                {"en-US": {"AnyOf2NotSame": "a", "ANYOF2NOTSAME": "b"},
                 "log": {"screen": "logon", "level": "INFO"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");

        PageNls.Bundle bundle = PageNls.current();
        assertTrue(bundle.available());
        //  log 是数据表不是语言：跳过并记账，而不是让整张目录加载失败
        assertTrue(bundle.skipped().toString(), bundle.skipped().stream()
                .anyMatch(line -> line.endsWith(":log")));
        //  仅大小写不同的 key 在业务仓是两条不同文案，按不同 key 保留
        assertEquals("a", bundle.byKey("AnyOf2NotSame").visible("en-US"));
        assertEquals("b", bundle.byKey("ANYOF2NOTSAME").visible("en-US"));
    }

    @Test
    public void sameKeyWithDifferentTextAcrossFilesIsReportedNotSwallowed() throws IOException {
        Path dir = bundle("""
                {"en-US": {"button_next": "Next"}}
                """, """
                {"en-US": {"button_next": "Next Step"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");

        PageNls.Bundle bundle = PageNls.current();
        assertEquals(1, bundle.conflicts().size());
        assertTrue(bundle.conflicts().get(0), bundle.conflicts().get(0).contains("button_next@en-US"));
        //  先到先得：文件名排序在前的那份生效，结果稳定可复现
        assertEquals("Next", bundle.byKey("button_next").visible("en-US"));
    }

    @Test
    public void explicitDirectoryOrderDeterminesConflictWinner() throws IOException {
        Path root = Files.createTempDirectory("page-nls-order");
        Path first = Files.createDirectories(root.resolve("z-new"));
        Path second = Files.createDirectories(root.resolve("a-old"));
        Files.writeString(first.resolve("NLS.json"),
                "{\"en-US\":{\"button_next\":\"New\"}}", StandardCharsets.UTF_8);
        Files.writeString(second.resolve("NLS.json"),
                "{\"en-US\":{\"button_next\":\"Old\"}}", StandardCharsets.UTF_8);

        PageNls.Bundle bundle = PageNls.inspect(root, first + ";" + second, null, null, "en-US");

        assertEquals("New", bundle.byKey("button_next").visible("en-US"));
        assertEquals(1, bundle.conflicts().size());
    }

    @Test
    public void filterKeepsOnlyTheCurrentFeatureFiles() throws IOException {
        Path dir = bundle("""
                @NLS_idv_logon.json
                {"en-US": {"button_next": "Next"}}
                """, """
                @NLS_reset.json
                {"en-US": {"reset_password_1": "Reset Password"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        System.setProperty(PageNls.FILTER_PROPERTY, "reset");
        PageNls.configure(null, "en-US");

        PageNls.Bundle bundle = PageNls.current();
        assertEquals(1, bundle.files().size());
        assertNull(bundle.byKey("button_next"));
        assertNotNull(bundle.byKey("reset_password_1"));
    }

    @Test
    public void inspectUsesTheSuppliedFilterInsteadOfProcessProperties() throws IOException {
        Path dir = bundle("""
                @NLS_idv_logon.json
                {"en-US": {"button_next": "Next"}}
                """, """
                @NLS_reset.json
                {"en-US": {"reset_password_1": "Reset"}}
                """);

        PageNls.Bundle filtered = PageNls.inspect(dir, dir.toString(), null, "reset", "en-US");

        assertEquals(1, filtered.files().size());
        assertEquals("NLS_reset.json", filtered.files().get(0).getFileName().toString());
        assertEquals("reset_password_1", filtered.entries().get(0).key());
    }

    @Test
    public void missingExplicitDirectoryDegradesWithAVisibleProblem() {
        Path missing = Path.of(System.getProperty("java.io.tmpdir"), "pw-no-such-nls-dir");
        System.setProperty(PageNls.DIR_PROPERTY, missing.toString());
        PageNls.Bundle bundle = PageNls.current();

        //  业务表是数据不是契约：配错目录只降级，不能让桥起不来
        assertFalse(bundle.available());
        assertTrue(bundle.problem(), bundle.problem().contains("directory not found"));
        assertTrue(bundle.problem(), bundle.problem().contains(missing.toString()));
        assertTrue(PageNls.hint(), PageNls.hint().contains("directory not found"));
        assertTrue(PageNls.describe(), PageNls.describe().contains("directory not found"));
    }

    @Test
    public void aBrokenJsonFileDoesNotTakeTheBridgeDown() throws IOException {
        Path file = Files.createTempFile("page-nls-broken", ".json");
        file.toFile().deleteOnExit();
        Files.writeString(file, "{\"zh-CN\": {\"k\": \"v\"", StandardCharsets.UTF_8);
        System.clearProperty(PageNls.DIR_PROPERTY);
        System.setProperty(PageNls.FILE_PROPERTY, file.toString());
        //  configure(null) 会清掉 FILE_PROPERTY，这里只丢弃缓存，让下面按属性重新加载
        PageNls.reset();

        PageNls.Bundle bundle = PageNls.current();
        assertFalse(bundle.available());
        assertNotNull(bundle.problem());
        assertTrue(bundle.problem(), bundle.problem().contains("cannot read"));
    }

    @Test
    public void emptyConfiguredDirectorySaysSoInsteadOfFallingBackSilently() throws IOException {
        Path dir = Files.createTempDirectory("page-nls-empty-dir");
        dir.toFile().deleteOnExit();
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, null);

        assertFalse(PageNls.current().available());
        String hint = PageNls.hint();
        assertTrue(hint, hint.contains(dir.toString()));
        assertTrue(hint, hint.contains("no *.json under"));
    }

    @Test
    public void noBundleAtAllIsAnEmptyTableNotAnException() {
        //  没配业务表：桥照常启动，nls 工具回 available=false
        System.setProperty("pw.root", Path.of(System.getProperty("java.io.tmpdir"), "pw-empty-root").toString());
        PageNls.configure(null, null);
        assertFalse(PageNls.current().available());
        assertTrue(PageNls.describe().startsWith("pageNls=none"));
    }

    // ------------------------------------------------------------------ 可见形态

    @Test
    public void visibleTextDropsMarkupEntitiesAndPlaceholders() {
        assertEquals("Log on as another user. if you don't want to log on as",
                PageNls.visible("<a href=\"/portalserver/logon\" class=\"global-link\">Log on as another "
                        + "user.</a> if you don't want to log on as <strong>{{current_username}}</strong>"));
        assertEquals("Mobile Security Key", PageNls.visible("Mobile Security Key&nbsp; <img src=\"/x.png\">"));
        assertEquals("© Copyright.", PageNls.visible("&copy; Copyright."));
        assertEquals("ICP 15029387(Chinese Only)",
                PageNls.visible("ICP 15029387&#40;Chinese Only&#41;"));
        //  全角半角统一：页面上可能渲成全角括号，NLS 里是半角
        assertEquals("Submit(1)", PageNls.visible("Submit（１）"));
    }

    @Test
    public void fullWidthAndMarkupDoNotBlockTheMatch() throws IOException {
        Path dir = bundle("""
                {"zh-HK": {"reset_password_3": "<strong>保安編碼</strong>（６位）"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "zh-HK");

        assertEquals("reset_password_3", PageNls.uniqueKeyFor("保安編碼(6位)"));
    }

    // ------------------------------------------------------------------ 反向查

    @Test
    public void uniqueTextResolvesToItsKeyButAmbiguousTextDoesNot() throws IOException {
        Path dir = bundle("""
                {"en-US": {"button_next": "Next", "reset_password_4": "Cancel",
                           "reset_password_5": "Continue", "button_continue": "Continue"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");

        assertEquals("button_next", PageNls.uniqueKeyFor("Next"));
        //  Continue 被两个功能各自定义：给一个"猜的 key"会让生成脚本断言到别的功能
        assertNull(PageNls.uniqueKeyFor("Continue"));
        assertNull(PageNls.uniqueKeyFor(""));
    }

    @Test
    public void currentLanguageUniquenessWinsOverCollisionsInOtherLanguages() throws IOException {
        Path dir = bundle("""
                {"en-US": {"target": "Open", "other": "開啟", "other_2": "開啟"},
                 "zh-HK": {"target": "開啟", "other": "其他", "other_2": "其他"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "zh-HK");

        assertEquals("target", PageNls.uniqueKeyFor("開啟"));
        assertNull(PageNls.uniqueKeyFor("其他"));
        assertEquals("target", PageNls.uniqueKeyFor("Open"));
    }

    @Test
    public void threeLetterIsoLanguageTagsAreAccepted() throws IOException {
        Path dir = bundle("""
                {"fil": {"next": "Susunod"}, "en-US": {"next": "Next"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "fil");

        assertEquals("fil", PageNls.language());
        assertEquals("Susunod", PageNls.lookup("next").visible("fil"));
    }

    @Test
    public void explicitReloadReadsUpdatedFiles() throws IOException {
        Path file = Files.createTempFile("page-nls-reload", ".json");
        file.toFile().deleteOnExit();
        Files.writeString(file, "{\"en-US\":{\"save\":\"Save\"}}", StandardCharsets.UTF_8);
        PageNls.configure(file.toString(), "en-US");
        assertEquals("Save", PageNls.lookup("save").visible("en-US"));

        Files.writeString(file, "{\"en-US\":{\"save\":\"Save changes\"}}", StandardCharsets.UTF_8);
        PageNls.reload();

        assertEquals("Save changes", PageNls.lookup("save").visible("en-US"));
    }

    @Test
    public void searchPutsExactMatchesBeforePartialOnes() throws IOException {
        Path dir = bundle("""
                {"en-US": {"user_name": "Username", "user_name_tip": "Username is case sensitive"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");

        List<PageNls.Entry> hits = PageNls.search("Username", 10);
        assertEquals(2, hits.size());
        assertEquals("user_name", hits.get(0).key());
    }

    // ------------------------------------------------------------------ 工具契约

    @Test
    public void lookupReturnsEveryLanguageAndTheSourceFile() throws Exception {
        Path dir = bundle("""
                {"en-US": {"button_next": "Next"}, "zh-HK": {"button_next": "下一頁"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "zh-HK");

        JsonNode payload = query("lookup", "button_next", null, null, null);
        assertTrue(payload.path("found").asBoolean());
        assertEquals("zh-HK", payload.path("language").asText());
        assertEquals("下一頁", payload.path("text").asText());
        assertEquals("Next", payload.path("values").path("en-US").asText());
        assertTrue(payload.path("file").asText().endsWith(".json"));
        assertFalse("本机绝对路径不应暴露给模型", payload.has("path"));
    }

    @Test
    public void lookupMissSuggestsSimilarKeys() throws Exception {
        Path dir = bundle("""
                {"en-US": {"reset_password_1": "Reset Password", "button_next": "Next"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");

        JsonNode payload = query("lookup", "reset_password", null, null, null);
        assertFalse(payload.path("found").asBoolean());
        assertEquals(1, payload.path("similarKeys").size());
        assertEquals("reset_password_1", payload.path("similarKeys").get(0).asText());
    }

    @Test
    public void searchReportsUniqueKeyOnlyWhenThereIsOneMatch() throws Exception {
        Path dir = bundle("""
                {"en-US": {"button_next": "Next", "button_previous": "Previous"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");

        JsonNode payload = query("search", null, "Next", null, null);
        assertEquals(1, payload.path("returned").asInt());
        assertEquals("button_next", payload.path("uniqueKey").asText());
    }

    @Test
    public void listShowsFilesCountsAndDiagnostics() throws Exception {
        Path dir = bundle("""
                {"en-US": {"button_next": "Next"}, "log": {"screen": "logon"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");

        JsonNode payload = query("list", null, null, "button", null);
        assertEquals(1, payload.path("keys").asInt());
        assertEquals(1, payload.path("matched").asInt());
        assertEquals("button_next", payload.path("sample").get(0).asText());
        assertEquals(1, payload.path("skippedTables").size());
    }

    @Test
    public void limitIsClampedInsteadOfTrusted() throws Exception {
        Path dir = bundle("""
                {"en-US": {"a_1": "A1", "a_2": "A2", "a_3": "A3"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");

        JsonNode payload = query("list", null, null, "a_", 2);
        assertEquals(3, payload.path("matched").asInt());
        assertEquals(2, payload.path("returned").asInt());
        assertTrue(payload.path("truncatedForMcp").asBoolean());
    }

    @Test
    public void badOpAndMissingArgumentsAreArgumentErrors() throws IOException {
        Path dir = bundle("""
                {"en-US": {"button_next": "Next"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");

        NlsToolAdapter adapter = new NlsToolAdapter();
        assertThrows(IllegalArgumentException.class,
                () -> adapter.query("fuzzy", null, null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> adapter.query("lookup", null, null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> adapter.query("search", null, null, null, null));
    }

    @Test
    public void badOpIsRejectedEvenWhenNoBundleIsAvailable() {
        System.setProperty("pw.root", Path.of(System.getProperty("java.io.tmpdir"), "pw-empty-root-3").toString());
        PageNls.configure(null, null);

        assertThrows(IllegalArgumentException.class,
                () -> new NlsToolAdapter().query("fuzzy", null, null, null, null));
    }

    @Test
    public void missingKeyIsArgumentErrorEvenWhenBundleIsUnavailable() {
        System.setProperty("pw.root", Path.of(System.getProperty("java.io.tmpdir"), "pw-empty-root-4").toString());
        PageNls.configure(null, null);
        assertFalse("前置条件：文案表不可用", PageNls.current().available());

        assertThrows(IllegalArgumentException.class,
                () -> new NlsToolAdapter().query("lookup", null, null, null, null));
    }

    @Test
    public void missingTextIsArgumentErrorEvenWhenBundleIsUnavailable() {
        System.setProperty("pw.root", Path.of(System.getProperty("java.io.tmpdir"), "pw-empty-root-5").toString());
        PageNls.configure(null, null);
        assertFalse("前置条件：文案表不可用", PageNls.current().available());

        assertThrows(IllegalArgumentException.class,
                () -> new NlsToolAdapter().query("search", null, null, null, null));
    }

    @Test
    public void emptyOpIsInvalidParams() {
        System.setProperty("pw.root", Path.of(System.getProperty("java.io.tmpdir"), "pw-empty-root-6").toString());
        PageNls.configure(null, null);
        NlsToolAdapter adapter = new NlsToolAdapter();

        assertThrows("空 op 不得被猜成 list", IllegalArgumentException.class,
                () -> adapter.query("", null, null, null, null));
        assertThrows("纯空白 op 不得被猜成 list", IllegalArgumentException.class,
                () -> adapter.query("   ", null, null, null, null));
    }

    @Test
    public void reloadOperationRefreshesAndReturnsTheCurrentTable() throws Exception {
        Path dir = bundle("""
                {"en-US": {"before": "Before"}}
                """);
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");
        Files.writeString(dir.resolve("NLS_feature_1.json"),
                "{\"en-US\":{\"after\":\"After\"}}", StandardCharsets.UTF_8);

        JsonNode payload = query("reload", null, null, null, null);

        assertEquals("reload", payload.path("op").asText());
        assertTrue(payload.path("reloaded").asBoolean());
        assertTrue(payload.path("sample").toString(), payload.path("sample").toString().contains("after"));
    }

    @Test
    public void toolSchemaAdvertisesReloadOperation() {
        JsonNode tools = McpToolCatalog.tools();
        JsonNode nls = null;
        for (JsonNode tool : tools) {
            if ("nls".equals(tool.path("name").asText())) {
                nls = tool;
                break;
            }
        }

        assertNotNull(nls);
        assertTrue(nls.at("/inputSchema/properties/op/enum").toString().contains("\"reload\""));
    }

    @Test
    public void oversizedFileIsSkippedWithoutDiscardingOtherFiles() throws IOException {
        Path dir = bundle("{\"en-US\":{\"button_next\":\"Next\"}}");
        Path oversized = dir.resolve("NLS_oversized.json");
        Files.write(oversized, new byte[10 * 1024 * 1024 + 1]);
        oversized.toFile().deleteOnExit();
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.reset();

        PageNls.Bundle bundle = PageNls.current();

        assertTrue(bundle.available());
        assertEquals("Next", bundle.byKey("button_next").visible("en-US"));
        assertTrue(bundle.skipped().toString(), bundle.skipped().stream()
                .anyMatch(item -> item.contains("NLS_oversized.json")
                        && item.contains("exceeds 10 MiB limit")));
        assertNull(bundle.problem());
    }

    @Test
    public void noBundleAnswersWithAHintInsteadOfFailing() throws Exception {
        System.setProperty("pw.root", Path.of(System.getProperty("java.io.tmpdir"), "pw-empty-root-2").toString());
        PageNls.configure(null, null);

        JsonNode payload = query("list", null, null, null, null);
        assertTrue("资源缺失也必须显式声明 available", payload.has("available"));
        assertFalse(payload.path("available").asBoolean());
        assertTrue(payload.path("hint").asText().contains(PageNls.DIR_PROPERTY));
    }

    @Test
    public void recordsDoNotExposeTheirMutableCollections() {
        Map<String, String> raw = new LinkedHashMap<>();
        raw.put("en-US", "Next");
        Map<String, String> visible = new LinkedHashMap<>();
        visible.put("en-US", "Next");
        PageNls.Entry entry = new PageNls.Entry("button_next", "/tmp/a.json", raw, visible);
        raw.put("en-US", "tampered");
        visible.put("en-US", "tampered");
        assertEquals("Next", entry.raw("en-US"));
        assertEquals("Next", entry.visible("en-US"));
        assertThrows(UnsupportedOperationException.class, () -> entry.raw().put("zh-HK", "x"));
        assertThrows(UnsupportedOperationException.class, () -> entry.visible().put("zh-HK", "x"));

        List<PageNls.Entry> entries = new ArrayList<>();
        entries.add(entry);
        List<Path> files = new ArrayList<>();
        files.add(Path.of("/tmp/a.json"));
        PageNls.Bundle bundle = new PageNls.Bundle(entries, files, new ArrayList<>(),
                new ArrayList<>(), new ArrayList<>(), "en-US", null);
        entries.clear();
        files.clear();
        assertEquals(1, bundle.entries().size());
        assertEquals(1, bundle.files().size());
        assertThrows(UnsupportedOperationException.class, () -> bundle.entries().clear());
        assertThrows(UnsupportedOperationException.class, () -> bundle.files().clear());
    }

    // ------------------------------------------------------------------ 夹具

    private static Path bundle(String... contents) throws IOException {
        Path dir = Files.createTempDirectory("page-nls");
        dir.toFile().deleteOnExit();
        int index = 0;
        for (String content : contents) {
            //  "@名字\n{...}" 指定文件名：filter 用例要按功能文件名裁剪，默认名字会把它滤掉
            String name = "NLS_feature_" + index++ + ".json";
            String json = content;
            if (content.startsWith("@")) {
                int split = content.indexOf('\n');
                name = content.substring(1, split).trim();
                json = content.substring(split + 1);
            }
            Path file = dir.resolve(name);
            Files.writeString(file, json, StandardCharsets.UTF_8);
            file.toFile().deleteOnExit();
        }
        return dir;
    }

    private static JsonNode query(String op, String key, String text, String prefix, Integer limit)
            throws IOException {
        SkeletonToolAdapter.Outcome outcome = new NlsToolAdapter().query(op, key, text, prefix, limit);
        assertEquals(SkeletonCli.EXIT_OK, outcome.cliExit());
        return MAPPER.readTree(outcome.text());
    }
}