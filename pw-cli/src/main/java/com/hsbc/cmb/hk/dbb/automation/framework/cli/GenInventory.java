package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.AssetInventory;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureInventory;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 盘点仓里已有的测试资产（四类路径：feature / glue / steps / pageObject），结论落到用户目录，不写业务仓。
 *
 * <p>它是"已有用例没进资产索引"这件事的答案：先说清哪些在标准布局里、哪些还在旧位置、
 * 各自建议落到哪个功能，以及跨文件才能看出来的问题（重复注册的步骤短语、feature 与 steps 对不上），
 * 再决定采用或合并。工具只读，不搬文件。</p>
 */
final class GenInventory {

    private GenInventory() {}

    /**
     * 扫描并写两份报告（feature 视角、四类资产视角）。
     *
     * @param layout      产物布局（四个 base 都来自配置）
     * @param projectRoot 用例工程根（决定报告落在哪个状态目录）
     * @param out         控制台输出
     * @return 资产报告的路径
     * @throws IOException 目录不可写
     */
    static Path write(ArtifactLayout layout, Path projectRoot, PrintStream out) throws IOException {
        Path featuresRoot = FeatureInventory.rootOf(layout.featureBase());
        FeatureInventory.Report features = FeatureInventory.scan(featuresRoot);
        AssetInventory.Report assets = AssetInventory.scan(featuresRoot, layout.javaRoot(),
                layout.glueBase(), layout.stepsBase(), layout.pageBase());

        Path dir = McpProjectHome.of(projectRoot).resolve("inventory");
        Files.createDirectories(dir);
        Path featureReport = dir.resolve("features.md");
        Path assetReport = dir.resolve("assets.md");
        Files.writeString(featureReport, features.markdown(), StandardCharsets.UTF_8);
        Files.writeString(assetReport, assets.markdown(), StandardCharsets.UTF_8);

        out.println("inventory: " + featureReport);
        out.println("           " + assetReport);
        out.println("  features: " + features.entries().size()
                + " (managed " + features.managed()
                + ", legacy " + features.legacy()
                + ", drafts " + features.drafts() + ")"
                + ", scenarios " + features.scenarios()
                + (features.duplicateTitles().isEmpty() ? ""
                : ", duplicate titles: " + features.duplicateTitles().size()));
        out.println("  assets: feature " + assets.count(AssetInventory.Kind.FEATURE)
                + ", glue " + assets.count(AssetInventory.Kind.GLUE)
                + ", steps " + assets.count(AssetInventory.Kind.STEPS)
                + ", pageObject " + assets.count(AssetInventory.Kind.PAGE)
                + "; in place " + assets.inPlace()
                + ", legacy location " + assets.misplaced());
        out.println("  problems: files " + assets.problems()
                + ", duplicate step phrases " + assets.duplicatePhrases().size());
        if (assets.layoutMismatch()) {
            out.println("  layout: 0 asset is inside the configured base - fix pw.artifacts.* or migrate,");
            out.println("          do not read the per-file legacy lines as 48 separate mistakes");
        }
        out.println("下一步：按报告里的 suggested command 在标准落点生成，生成器按场景比对，");
        out.println("        已有同名场景不会重复追加；旧文件不用搬，也先别删。");
        return assetReport;
    }
}