package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.testdesign.TestDesignValidator;
import com.hsbc.cmb.hk.dbb.automation.framework.testdesign.TestDesignWorkbookExporter;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;

/**
 * Validate structured test-design assets and export a review-preview workbook.
 */
final class CasesCommand implements PwCommand {

    private final TestDesignValidator validator;
    private final TestDesignWorkbookExporter exporter;

    CasesCommand() {
        this(new TestDesignValidator(), new TestDesignWorkbookExporter());
    }

    CasesCommand(TestDesignValidator validator, TestDesignWorkbookExporter exporter) {
        this.validator = validator;
        this.exporter = exporter;
    }

    @Override
    public String name() {
        return "cases";
    }

    @Override
    public String summary() {
        return "结构化测试设计资产校验与单向 Excel 导出";
    }

    @Override
    public String usage() {
        return """
                用法：pw cases <validate|export-xlsx> --change-dir <directory> [options]

                validate:
                  pw cases validate --change-dir <directory>
                  检查 requirements.yaml、test-cases.yaml 与 coverage.yaml 的结构及引用。

                export-xlsx:
                  pw cases export-xlsx --change-dir <directory> --output <file.xlsx> [--force]
                  仅从通过校验的 YAML 资产生成 Cases、Steps、Checks、Traceability、
                  DesignBasis、Metadata 工作表；不会从 Excel 回写 YAML。

                退出码：0 通过；1 参数非法；2 文件/目录不可读或输出冲突；3 资产校验失败
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("change-dir", "output", "force");
        if (options.positionals().size() != 1) {
            throw new IllegalArgumentException("必须指定 validate 或 export-xlsx");
        }
        String operation = options.positionals().get(0);
        Path changeDirectory = options.path("change-dir", "变更资产目录");

        if ("validate".equals(operation)) {
            if (options.has("output") || options.has("force")) {
                throw new IllegalArgumentException("validate 不接受 --output 或 --force");
            }
            return validate(changeDirectory, out, err);
        }
        if ("export-xlsx".equals(operation)) {
            Path output = options.path("output", "Excel 输出文件");
            try {
                TestDesignWorkbookExporter.ExportResult result =
                        exporter.export(changeDirectory, output, options.flag("force"));
                out.println("评审预览导出成功（非批准版）：" + result.workbook());
                out.println("workbook_sha256=" + result.workbookSha256());
                out.println("source_sha256=" + result.sourceSha256());
                return PwCli.EXIT_OK;
            } catch (TestDesignWorkbookExporter.ValidationException e) {
                printIssues(e.report(), err);
                return PwCli.EXIT_FAILED;
            } catch (IOException e) {
                err.println("导出失败：" + e.getMessage());
                return PwCli.EXIT_INPUT;
            }
        }
        throw new IllegalArgumentException("不支持的操作：" + operation);
    }

    private int validate(Path changeDirectory, PrintStream out, PrintStream err) {
        TestDesignValidator.ValidationReport report;
        try {
            report = validator.validate(changeDirectory);
        } catch (IOException e) {
            err.println("无法读取测试设计资产：" + e.getMessage());
            return PwCli.EXIT_INPUT;
        }
        if (report.valid()) {
            out.println("测试设计资产校验通过");
            return PwCli.EXIT_OK;
        }
        printIssues(report, err);
        return PwCli.EXIT_FAILED;
    }

    private static void printIssues(TestDesignValidator.ValidationReport report, PrintStream err) {
        err.println("测试设计资产校验失败：" + report.issues().size() + " 个问题");
        for (TestDesignValidator.Issue issue : report.issues()) {
            err.printf("%s %s:%s - %s%n", issue.code(), issue.file(), issue.path(), issue.message());
        }
    }
}
