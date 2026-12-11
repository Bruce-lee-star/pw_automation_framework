package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class CasesCommandContractTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void validatesAssetsAndReportsStructuralFailuresWithExitCodes() throws Exception {
        Path directory = temporaryFolder.newFolder().toPath();
        writeAssets(directory, "ACTIVE", "COVERED");

        Result valid = run("cases", "validate", "--change-dir", directory.toString());
        assertEquals(PwCli.EXIT_OK, valid.exitCode);
        assertTrue(valid.stdout.contains("校验通过"));

        writeAssets(directory, "ACTIVE", "NOT_COVERED");
        Result invalid = run("cases", "validate", "--change-dir", directory.toString());
        assertEquals(PwCli.EXIT_FAILED, invalid.exitCode);
        assertTrue(invalid.stderr.contains("COVERAGE_BLOCKED"));
    }

    @Test
    public void recordsHumanJiraLinksWithoutContactingJira() throws Exception {
        Path root = temporaryFolder.getRoot().toPath();
        Path changeDirectory = root.resolve("v1");
        Files.createDirectories(changeDirectory);
        writeAssets(changeDirectory, "ACTIVE", "COVERED");

        Path workbook = root.resolve("approved.xlsx");
        Files.writeString(workbook, "approved-workbook-bytes");
        Path mapping = root.resolve("jira-keys.csv");
        Files.writeString(mapping, """
                caseId,jiraNumber,status
                CASE-1,PAY-T456,RECONCILED
                """);
        Path ledger = root.resolve("integrations/jira-test-links.yaml");

        Result first = run("cases", "record-jira-links", "--change-dir", changeDirectory.toString(),
                "--mapping", mapping.toString(), "--workbook", workbook.toString(),
                "--baseline-id", "B0001", "--operator", "qa.lead",
                "--uploaded-at", "2026-12-08T00:00:00Z", "--ledger", ledger.toString());
        assertEquals(PwCli.EXIT_OK, first.exitCode);
        assertTrue(first.stdout.contains("recorded=1"));

        Result second = run("cases", "record-jira-links", "--change-dir", changeDirectory.toString(),
                "--mapping", mapping.toString(), "--workbook", workbook.toString(),
                "--baseline-id", "B0001", "--operator", "qa.lead",
                "--uploaded-at", "2026-12-08T00:00:00Z", "--ledger", ledger.toString());
        assertEquals(PwCli.EXIT_OK, second.exitCode);
        assertTrue(second.stdout.contains("recorded=0, skipped=1"));

        String content = Files.readString(ledger);
        assertTrue(content.contains("schemaVersion: 1"));
        assertTrue(content.contains("jiraNumber: PAY-T456"));
        assertTrue(content.contains("baselineId: B0001"));
    }

    @Test
    public void rejectsUnknownOptionsAndSupportsHelp() {
        Result invalid = run("cases", "validate", "--change-dir", "unused", "--typo");
        assertEquals(PwCli.EXIT_USAGE, invalid.exitCode);

        Result help = run("help", "cases");
        assertEquals(PwCli.EXIT_OK, help.exitCode);
        assertTrue(help.stdout.contains("export-xlsx"));
        assertTrue(help.stdout.contains("record-jira-links"));
    }

    private static Result run(String... args) {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int exitCode;
        try (PrintStream out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
             PrintStream err = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
            exitCode = PwCli.run(args, out, err);
        }
        return new Result(exitCode, stdout.toString(StandardCharsets.UTF_8),
                stderr.toString(StandardCharsets.UTF_8));
    }

    private static void writeAssets(Path directory, String requirementStatus, String coverageStatus)
            throws Exception {
        Files.writeString(directory.resolve("requirements.yaml"), """
                schemaVersion: 1
                requirements:
                  - requirementItemId: REQ-1
                    text: Verify the page.
                    status: @STATUS@
                """.replace("@STATUS@", requirementStatus));
        Files.writeString(directory.resolve("test-cases.yaml"), """
                schemaVersion: 1
                cases:
                  - caseId: CASE-1
                    caseRevision: 1
                    name: Verify page
                    lifecycle: ACTIVE
                    type: functional
                    priority: high
                    requirementRefs: [REQ-1]
                    designBasis:
                      - requirementRef: REQ-1
                        technique: equivalence_partitioning
                        conditionOrPartition: Supported locale
                        rationale: Verify a supported locale.
                    steps:
                      - stepId: STEP-1
                        step: Open page.
                        expectedResult: Correct page is displayed.
                """);
        Files.writeString(directory.resolve("coverage.yaml"), """
                schemaVersion: 1
                coverage:
                  - requirementItemId: REQ-1
                    status: @STATUS@
                    caseIds: [CASE-1]
                    reason: Deliberate test state.
                """.replace("@STATUS@", coverageStatus));
    }

    private record Result(int exitCode, String stdout, String stderr) {
    }
}
