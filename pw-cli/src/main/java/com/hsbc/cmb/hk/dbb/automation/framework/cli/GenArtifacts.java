package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureChangeAnalyzer;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.PageObjectGenerator;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class GenArtifacts {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private GenArtifacts() {
    }

    /**
     * 读取外部补齐的定位表（canonical → role/testid）。
     *
     * <p>只收 Role-First 的两种写法：{@code --locators} 的意义是"这个控件其实是 role=button;name=提交"，
     * 而不是"再给我一个更脆的 css"。别的写法一律忽略，并在返回值里不出现——生成期会把它记成缺口提醒。</p>
     */
    static Map<String, String> readLocatorOverrides(Path file) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("根节点必须是 JSON 对象");
        }
        Map<String, String> overrides = new LinkedHashMap<>();
        root.fields().forEachRemaining(e -> {
            String key = e.getKey() == null ? "" : e.getKey().trim();
            String value = e.getValue() == null || e.getValue().isNull() ? "" : e.getValue().asText("").trim();
            if (!key.isEmpty() && isRoleFirst(value)) {
                overrides.put(key, value);
            }
        });
        return overrides;
    }

    private static boolean isRoleFirst(String locator) {
        String lower = locator.toLowerCase(Locale.ROOT);
        return lower.startsWith("role=") || lower.startsWith("testid=");
    }

    static Path archivePrevious(Path projectRoot, String reportKey,
                               List<FeatureChangeAnalyzer.Change> changes, PrintStream err) {
        List<FeatureChangeAnalyzer.Change> replaced = changes.stream()
                .filter(c -> c.applied() && c.previous() != null && !c.previous().isBlank())
                .toList();
        if (replaced.isEmpty()) {
            return null;
        }
        Path dir = McpProjectHome.of(projectRoot).resolve("changes").resolve("previous")
                .resolve(reportKey);
        try {
            Files.createDirectories(dir);
            for (FeatureChangeAnalyzer.Change change : replaced) {
                Path file = dir.resolve(slug(change.title()) + ".feature");
                atomicWrite(file, archiveHeader(reportKey, change) + change.previous());
            }
            return dir;
        } catch (IOException e) {
            err.println("旧场景块归档失败（" + dir + "）：" + e.getMessage());
            return null;
        }
    }

    private static String archiveHeader(String reportKey, FeatureChangeAnalyzer.Change change) {
        return "# archived by pw gen: " + reportKey + " / " + change.kind()
                + " / " + change.title() + "\n\n";
    }

    private static String slug(String title) {
        String s = title == null ? "scenario" : title.toLowerCase(Locale.ROOT);
        s = s.replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        return s.isEmpty() ? "scenario" : s;
    }

    static Path writeLocatorGaps(Path projectRoot, String reportKey,
                                 List<PageObjectGenerator.Gap> gaps, PrintStream err) {
        if (gaps == null || gaps.isEmpty()) {
            return null;
        }
        Path dir = McpProjectHome.of(projectRoot).resolve("locators");
        Path file = dir.resolve(reportKey + ".gaps.md");
        try {
            Files.createDirectories(dir);
            atomicWrite(file, gapsMarkdown(reportKey, gaps));
            return file;
        } catch (IOException e) {
            err.println("定位缺口清单写不进 " + file + "：" + e.getMessage());
            return null;
        }
    }

    /** 与 impact.md 同口径：临时文件 + 原子替换，并发生成不会读到半截清单。 */
    private static void atomicWrite(Path file, String content) throws IOException {
        Path dir = file.getParent();
        Path tmp = Files.createTempFile(dir == null ? Path.of(".") : dir, ".gaps-", ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static String gapsMarkdown(String reportKey, List<PageObjectGenerator.Gap> gaps) {
        StringBuilder sb = new StringBuilder();
        sb.append("# locator gaps: ").append(reportKey).append("\n\n");
        sb.append("These controls had no role/testid in the recording, so no field was generated.\n");
        sb.append("Fill the right-hand column and pass the file back with --locators.\n\n");
        sb.append("| # | recorded locator | why it is a gap | suggested (role/testid) |\n");
        sb.append("|---|---|---|---|\n");
        int i = 1;
        for (PageObjectGenerator.Gap gap : gaps) {
            sb.append("| ").append(i++).append(" | `").append(gap.canonical()).append("` | ")
                    .append(gap.reason()).append(" |  |\n");
        }
        return sb.toString();
    }
}