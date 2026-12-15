package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureInventory;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 盘点仓里已有的 feature，并把结论落到用户目录（不写业务仓）。
 *
 * <p>它是"已有用例没进资产索引"这件事的答案：先说清哪些在标准布局里、哪些还在旧位置、
 * 各自建议落到哪个功能，再决定采用或合并。工具只读，不搬文件。</p>
 */
final class GenInventory {

    private GenInventory() {}

    /**
     * 扫描并写报告。
     *
     * @param featureBase 用例工程的 feature 根目录（{@code pw.artifacts.feature.base}）
     * @param projectRoot 用例工程根（决定报告落在哪个状态目录）
     * @return 写出的 Markdown 报告
     */
    static Path write(Path featureBase, Path projectRoot, PrintStream out) throws IOException {
        FeatureInventory.Report report = FeatureInventory.scan(FeatureInventory.rootOf(featureBase));
        Path dir = McpProjectHome.of(projectRoot).resolve("inventory");
        Files.createDirectories(dir);
        Path file = dir.resolve("features.md");
        Files.writeString(file, report.markdown(), StandardCharsets.UTF_8);
        out.println("inventory: " + file);
        out.println("  files: " + report.entries().size()
                + " (managed " + report.managed()
                + ", legacy " + report.legacy()
                + ", drafts " + report.drafts() + ")");
        out.println("  scenarios: " + report.scenarios()
                + (report.duplicateTitles().isEmpty() ? ""
                : ", duplicate titles: " + report.duplicateTitles().size()));
        out.println("下一步：按报告里的 suggested command 在标准落点生成，生成器按场景比对，");
        out.println("        已有同名场景不会重复追加；旧文件不用搬，也先别删。");
        return file;
    }
}