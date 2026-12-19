package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code pw check} 的覆盖率门禁：按各模块报告的<b>总计</b>行 / 分支覆盖率与下限比较。
 *
 * <p>门禁只判「有数字且低于下限」：没有可统计行时 {@link CoverageReport#linePercent()} 返回
 * {@code -1}，此时既不能算通过也不能当 0%——按 fail-closed 记为无法判定，交给出错信息说清楚。</p>
 *
 * <p>下限默认取当前实测基线之下的一档（行 66.6% / 分支 56.8%，见 2026-12-19 全量报告），
 * 可由 {@code --min-line} / {@code --min-branch} 覆盖；覆盖只用于本地按需收紧，不构成放宽承诺。</p>
 */
record CoverageGate(int minLinePercent, int minBranchPercent) {

    static final int DEFAULT_MIN_LINE = 60;
    static final int DEFAULT_MIN_BRANCH = 50;

    CoverageGate {
        if (minLinePercent < 0 || minLinePercent > 100
                || minBranchPercent < 0 || minBranchPercent > 100) {
            throw new IllegalArgumentException("覆盖率下限必须在 0–100 之间");
        }
    }

    static CoverageGate from(CliOptions options) {
        return new CoverageGate(
                options.intValue("min-line", DEFAULT_MIN_LINE, 0, 100),
                options.intValue("min-branch", DEFAULT_MIN_BRANCH, 0, 100));
    }

    /** 返回全部未达标项；空列表表示通过。 */
    List<String> violations(CoverageReport report) {
        List<String> violations = new ArrayList<>();
        check(violations, "行", report.linePercent(), minLinePercent);
        check(violations, "分支", report.branchPercent(), minBranchPercent);
        return violations;
    }

    private static void check(List<String> violations, String label, double actual, int minimum) {
        if (actual < 0) {
            violations.add(label + "覆盖率无可统计数据，门禁无法判定");
            return;
        }
        if (actual < minimum) {
            violations.add(String.format(Locale.ROOT, "%s覆盖率 %.1f%% 低于下限 %d%%",
                    label, actual, minimum));
        }
    }

    String describe() {
        return String.format(Locale.ROOT, "行>=%d%%，分支>=%d%%", minLinePercent, minBranchPercent);
    }
}
