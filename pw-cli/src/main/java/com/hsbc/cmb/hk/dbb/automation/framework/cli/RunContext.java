package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 一次编排的产物目录：{@code target/pw-run/<runId>/}。
 *
 * <h2>为什么要有 runId</h2>
 * <p>同一个需求会跑很多次。<b>每次一套目录</b>，才能回答"这次失败用的是哪份脚本、哪份日志、哪份审计"；
 * 覆盖式输出会让旧证据消失，事故复盘时最缺的就是它。ID 用"时间 + 随机后缀"：按名字排序即按时间排序，
 * 随机后缀避免同一秒并发（CI 分片）时互相覆盖。</p>
 *
 * <h2>布局</h2>
 * <pre>
 *   target/pw-run/20261204-101500-a1b2/
 *     gen/features/*.feature      生成的用例
 *     gen/glue/*.java             生成的 Glue / Steps
 *     gen/gen.json                生成台账（需求摘要、写入文件、校验结论）
 *     run/mvn.log                 Maven 原始输出
 *     run/summary.json            surefire 汇总
 *     audit/summary.json          审计汇总
 *     run.json                    整轮编排台账（pw flow 写）
 * </pre>
 */
record RunContext(String id, Path dir) {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** 在 {@code runRoot} 下新建一次运行（目录已存在时换后缀重试，不覆盖任何历史产物）。 */
    static RunContext create(Path runRoot) throws IOException {
        for (int attempt = 0; attempt < 8; attempt++) {
            String id = STAMP.format(LocalDateTime.now()) + "-" + suffix();
            Path dir = runRoot.resolve(id);
            if (Files.exists(dir)) {
                continue;
            }
            Files.createDirectories(dir);
            return new RunContext(id, dir);
        }
        throw new IOException("无法在 " + runRoot + " 下分配唯一的 runId（连续 8 次重名）");
    }

    /** 复用既有目录（{@code --run-dir}），用于续跑与把 gen/run/audit 串到同一轮。 */
    static RunContext at(Path dir) {
        Path name = dir.getFileName();
        return new RunContext(name == null ? "run" : name.toString(), dir);
    }

    Path genDir() {
        return dir.resolve("gen");
    }

    Path featuresDir() {
        return genDir().resolve("features");
    }

    Path glueDir() {
        return genDir().resolve("glue");
    }

    Path genReport() {
        return genDir().resolve("gen.json");
    }

    Path runDir() {
        return dir.resolve("run");
    }

    Path auditDir() {
        return dir.resolve("audit");
    }

    Path ledger() {
        return dir.resolve("run.json");
    }

    private static String suffix() {
        return String.format("%04x", ThreadLocalRandom.current().nextInt(0x10000));
    }
}
