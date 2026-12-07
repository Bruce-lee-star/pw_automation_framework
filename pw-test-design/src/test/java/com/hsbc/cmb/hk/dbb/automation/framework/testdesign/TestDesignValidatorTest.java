package com.hsbc.cmb.hk.dbb.automation.framework.testdesign;

import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TestDesignValidatorTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private final TestDesignValidator validator = new TestDesignValidator();

    @Test
    public void acceptsActiveAndHistoricalAssetsAndExportsChecksAsRows() throws Exception {
        Path changeDirectory = writeAssets(validRequirements(), validCases(), validCoverage());
        TestDesignValidator.ValidationReport report = validator.validate(changeDirectory);
        assertTrue(report.issues().toString(), report.valid());

        Path output = temporaryFolder.getRoot().toPath().resolve("review.xlsx");
        TestDesignWorkbookExporter.ExportResult result =
                new TestDesignWorkbookExporter(validator).export(changeDirectory, output, false);
        assertTrue(Files.isRegularFile(output));
        assertEquals(64, result.workbookSha256().length());
        assertEquals(64, result.sourceSha256().length());
        try (InputStream input = Files.newInputStream(output);
             var workbook = WorkbookFactory.create(input)) {
            assertEquals(6, workbook.getNumberOfSheets());
            assertEquals("Cases", workbook.getSheetAt(0).getSheetName());
            assertEquals(3, workbook.getSheet("Checks").getPhysicalNumberOfRows());
            assertEquals(CellType.STRING,
                    workbook.getSheet("Steps").getRow(1).getCell(4).getCellType());
        }
    }

    @Test
    public void reportsDuplicateIdsBrokenReferencesAndCoverageGaps() throws Exception {
        String cases = validCases().replace("requirementRefs: [REQ-1]", "requirementRefs: [MISSING]")
                .replace("checkId: CHECK-2", "checkId: CHECK-1");
        String coverage = """
                schemaVersion: 1
                coverage: []
                """;
        Path changeDirectory = writeAssets(validRequirements(), cases, coverage);

        var report = validator.validate(changeDirectory);
        assertFalse(report.valid());
        assertTrue(report.issues().stream().anyMatch(issue -> issue.code().equals("UNKNOWN_REQUIREMENT_REF")));
        assertTrue(report.issues().stream().anyMatch(issue -> issue.code().equals("DUPLICATE_CHECK_ID")));
        assertTrue(report.issues().stream().anyMatch(issue -> issue.code().equals("COVERAGE_GAP")));
    }

    @Test
    public void rejectsDuplicateYamlKeysAndUnsupportedContentSources() throws Exception {
        Path changeDirectory = writeAssets(validRequirements(),
                validCases().replace("contentSource: nls", "contentSource: made_up"), validCoverage());
        assertTrue(validator.validate(changeDirectory).issues().stream()
                .anyMatch(issue -> issue.code().equals("CONTENT_SOURCE")));

        Files.writeString(changeDirectory.resolve("requirements.yaml"), """
                schemaVersion: 1
                schemaVersion: 1
                requirements:
                  - requirementItemId: REQ-1
                    text: Example
                    status: ACTIVE
                """);
        assertTrue(validator.validate(changeDirectory).issues().stream()
                .anyMatch(issue -> issue.code().equals("ASSET_READ")));
    }

    @Test
    public void refusesToOverwriteExistingWorkbookUnlessForced() throws Exception {
        Path changeDirectory = writeAssets(validRequirements(), validCases(), validCoverage());
        Path output = temporaryFolder.getRoot().toPath().resolve("existing.xlsx");
        Files.writeString(output, "keep existing");

        try {
            new TestDesignWorkbookExporter(validator).export(changeDirectory, output, false);
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("already exists"));
            assertEquals("keep existing", Files.readString(output));
            return;
        }
        throw new AssertionError("Expected output conflict");
    }

    private Path writeAssets(String requirements, String cases, String coverage) throws Exception {
        Path directory = temporaryFolder.newFolder().toPath();
        Files.writeString(directory.resolve("requirements.yaml"), requirements);
        Files.writeString(directory.resolve("test-cases.yaml"), cases);
        Files.writeString(directory.resolve("coverage.yaml"), coverage);
        return directory;
    }

    private static String validRequirements() {
        return """
                schemaVersion: 1
                requirements:
                  - requirementItemId: REQ-1
                    text: Active requirement
                    status: ACTIVE
                  - requirementItemId: REQ-OLD
                    text: Withdrawn requirement
                    status: WITHDRAWN
                """;
    }

    private static String validCases() {
        return """
                schemaVersion: 1
                cases:
                  - caseId: CASE-1
                    caseRevision: 1
                    name: Verify localized page
                    lifecycle: ACTIVE
                    type: functional
                    priority: high
                    requirementRefs: [REQ-1]
                    designBasis:
                      - requirementRef: REQ-1
                        technique: equivalence_partitioning
                        conditionOrPartition: Supported locale
                        rationale: Verify the localized flow.
                    steps:
                      - stepId: STEP-1
                        step: Open the page.
                        expectedResult: Page title and help text are correct.
                        checks:
                          - checkId: CHECK-1
                            target: page.title
                            expected: Localized title
                            contentSource: nls
                            sourceEvidence: NLS_idv_logon.json
                          - checkId: CHECK-2
                            target: page.help
                            expected: Localized help
                            contentSource: nls
                            sourceEvidence: NLS_idv_logon.json
                  - caseId: CASE-OLD
                    caseRevision: 1
                    name: Retired historical case
                    lifecycle: RETIRED
                    type: functional
                    priority: low
                    requirementRefs: [REQ-OLD]
                    designBasis:
                      - requirementRef: REQ-OLD
                        technique: equivalence_partitioning
                        conditionOrPartition: Withdrawn condition
                        rationale: Retained for history.
                    steps: []
                """;
    }

    private static String validCoverage() {
        return """
                schemaVersion: 1
                coverage:
                  - requirementItemId: REQ-1
                    status: COVERED
                    caseIds: [CASE-1]
                """;
    }
}
