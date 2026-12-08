package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.testdesign.JiraLinkRecorder;
import com.hsbc.cmb.hk.dbb.automation.framework.testdesign.TestDesignValidator;
import com.hsbc.cmb.hk.dbb.automation.framework.testdesign.TestDesignWorkbookExporter;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Set;

/**
 * Validate structured test-design assets and export a review-preview workbook.
 */
final class CasesCommand implements PwCommand {

    private static final Set<String> ALL_OPTIONS = Set.of("change-dir", "output", "force",
            "mapping", "workbook", "baseline-id", "operator", "uploaded-at", "ledger", "policy");
    private static final Set<String> VALIDATE_OPTIONS = Set.of("change-dir", "policy");
    private static final Set<String> EXPORT_OPTIONS = Set.of("change-dir", "output", "force", "policy");
    private static final Set<String> RECORD_OPTIONS = Set.of("change-dir", "mapping", "workbook",
            "baseline-id", "operator", "uploaded-at", "ledger");

    private final TestDesignValidator validator;
    private final TestDesignWorkbookExporter exporter;
    private final JiraLinkRecorder jiraLinkRecorder;

    CasesCommand() {
        this(new TestDesignValidator(), new TestDesignWorkbookExporter(), new JiraLinkRecorder());
    }

    CasesCommand(TestDesignValidator validator, TestDesignWorkbookExporter exporter) {
        this(validator, exporter, new JiraLinkRecorder());
    }

    CasesCommand(TestDesignValidator validator, TestDesignWorkbookExporter exporter,
                 JiraLinkRecorder jiraLinkRecorder) {
        this.validator = validator;
        this.exporter = exporter;
        this.jiraLinkRecorder = jiraLinkRecorder;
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
                用法：pw cases <validate|export-xlsx|record-jira-links> --change-dir <directory> [options]

                validate:
                  pw cases validate --change-dir <directory> [--policy <file.yaml>]
                  检查 requirements.yaml、test-cases.yaml 与 coverage.yaml 的结构及引用。
                  requirements/story/case 可包含 jiraNumber 与 jiraNumberHistory。
                  --policy 会校验业务敏感字段清单并扫描结构化资产。

                export-xlsx:
                  pw cases export-xlsx --change-dir <directory> --output <file.xlsx> [--force] [--policy <file.yaml>]
                  仅从通过校验的 YAML 资产生成 Cases、Steps、Checks、Traceability、
                  DesignBasis、Metadata 工作表；不会从 Excel 回写 YAML。

                record-jira-links:
                  pw cases record-jira-links --change-dir <directory> --mapping <file.csv>
                    --workbook <approved.xlsx> --baseline-id <id> --operator <name>
                    [--uploaded-at <ISO-8601>] [--ledger <file.yaml>]
                  人工上传 Excel 后，把 Jira number 追加到 integrations/jira-test-links.yaml。
                  本命令不连接 Jira、不读取任何凭据。

                退出码：0 通过；1 参数非法；2 文件/目录不可读或输出冲突；3 资产校验失败
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly(ALL_OPTIONS.toArray(String[]::new));
        if (options.positionals().size() != 1) {
            throw new IllegalArgumentException("必须指定 validate、export-xlsx 或 record-jira-links");
        }
        String operation = options.positionals().get(0);
        Path changeDirectory = options.path("change-dir", "变更资产目录");

        if ("validate".equals(operation)) {
            rejectUnexpected(options, operation, VALIDATE_OPTIONS);
            Path policy = options.has("policy")
                    ? options.path("policy", "业务敏感字段清单") : null;
            return validate(changeDirectory, policy, out, err);
        }
        if ("export-xlsx".equals(operation)) {
            rejectUnexpected(options, operation, EXPORT_OPTIONS);
            Path policy = options.has("policy")
                    ? options.path("policy", "业务敏感字段清单") : null;
            if (policy != null) {
                int gate = validate(changeDirectory, policy, out, err);
                if (gate != PwCli.EXIT_OK) {
                    return gate;
                }
            }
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
        if ("record-jira-links".equals(operation)) {
            rejectUnexpected(options, operation, RECORD_OPTIONS);
            return recordJiraLinks(changeDirectory, options, out, err);
        }
        throw new IllegalArgumentException("不支持的操作：" + operation);
    }

    private int recordJiraLinks(Path changeDirectory, CliOptions options,
                                PrintStream out, PrintStream err) {
        Path mapping = options.path("mapping", "人工 Jira number 映射 CSV");
        Path workbook = options.path("workbook", "已批准 Excel 工作簿");
        String baselineId = options.require("baseline-id", "基线编号");
        String operator = options.require("operator", "人工上传操作者");
        String uploadedAt = options.get("uploaded-at");
        Path ledger = options.has("ledger")
                ? options.path("ledger", "Jira 映射台账") : jiraLinkRecorder.defaultLedger(changeDirectory);
        try {
            JiraLinkRecorder.RecordResult result = jiraLinkRecorder.record(changeDirectory,
                    mapping, workbook, baselineId, operator, uploadedAt, ledger);
            out.println("Jira number 映射已追加：" + result.ledger());
            out.println("recorded=" + result.recorded() + ", skipped=" + result.skipped());
            return PwCli.EXIT_OK;
        } catch (JiraLinkRecorder.RecordException e) {
            err.println("Jira number 映射校验失败：" + e.issues().size() + " 个问题");
            for (String issue : e.issues()) {
                err.println(issue);
            }
            return PwCli.EXIT_FAILED;
        } catch (IOException e) {
            err.println("Jira number 映射写入失败：" + e.getMessage());
            return PwCli.EXIT_INPUT;
        }
    }

    private int validate(Path changeDirectory, Path sensitivePolicyFile,
                         PrintStream out, PrintStream err) {
        TestDesignValidator.ValidationReport report;
        try {
            report = validator.validate(changeDirectory, sensitivePolicyFile);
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

    private static void rejectUnexpected(CliOptions options, String operation, Set<String> allowed) {
        for (String key : options.keys()) {
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException(operation + " 不接受 --" + key);
            }
        }
    }

    private static void printIssues(TestDesignValidator.ValidationReport report, PrintStream err) {
        err.println("测试设计资产校验失败：" + report.issues().size() + " 个问题");
        for (TestDesignValidator.Issue issue : report.issues()) {
            err.printf("%s %s:%s - %s%n", issue.code(), issue.file(), issue.path(), issue.message());
        }
    }
}
