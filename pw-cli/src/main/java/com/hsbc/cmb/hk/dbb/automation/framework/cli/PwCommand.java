package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import java.io.PrintStream;

/**
 * 一个子命令：只做参数校验、调用既有能力、把内层结果映射成统一退出码。
 *
 * <p>刻意不提供"执行逻辑"之外的钩子（无自动重试、无隐式回退）：编排层一旦替使用者做决定，
 * 失败原因就不可复现了。</p>
 */
interface PwCommand {

    /** 子命令名（小写，与 {@code pw <name>} 一致）。 */
    String name();

    /** 一行摘要，用于 {@code pw help}。 */
    String summary();

    /** 用法正文（不含退出码总表），用于 {@code pw help <name>}。 */
    String usage();

    /**
     * 执行。
     *
     * @return 统一退出码（{@link PwCli#EXIT_OK} 等）
     */
    int run(CliOptions options, PrintStream out, PrintStream err);
}
