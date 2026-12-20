package com.hsbc.cmb.hk.dbb.automation.framework.testdesign;

import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * One-way XLSX export from validated YAML assets.
 *
 * <p>The workbook is a review/delivery artifact, never an input to this module. User strings are
 * written as string cells and passed through the framework sanitizer before leaving the process.</p>
 */
public final class TestDesignWorkbookExporter {

    private static final int EXCEL_CELL_MAX_CHARS = 32_767;
    private final TestDesignValidator validator;

    public TestDesignWorkbookExporter() {
        this(new TestDesignValidator());
    }

    TestDesignWorkbookExporter(TestDesignValidator validator) {
        this.validator = validator;
    }

    public ExportResult export(Path changeDirectory, Path output, boolean force) throws IOException {
        Path fileName = output == null ? null : output.getFileName();
        if (fileName == null
                || !fileName.toString().toLowerCase(java.util.Locale.ROOT).endsWith(".xlsx")) {
            throw new IllegalArgumentException("Output path must end with .xlsx");
        }
        TestDesignValidator.ValidationReport report = validator.validate(changeDirectory);
        if (!report.valid()) {
            throw new ValidationException(report);
        }
        Path absoluteOutput = output.toAbsolutePath().normalize();
        if (Files.exists(absoluteOutput) && !force) {
            throw new IOException("Output already exists; pass --force to replace it: "
                    + absoluteOutput.getFileName());
        }
        Path parent = absoluteOutput.getParent();
        if (parent == null) {
            throw new IOException("Cannot resolve output directory");
        }
        Files.createDirectories(parent);

        Map<String, Object> requirementsRoot = YamlAssetReader.read(changeDirectory.resolve("requirements.yaml"));
        Map<String, Object> casesRoot = YamlAssetReader.read(changeDirectory.resolve("test-cases.yaml"));
        Map<String, Object> coverageRoot = YamlAssetReader.read(changeDirectory.resolve("coverage.yaml"));
        String sourceDigest = sha256(
                Files.readAllBytes(changeDirectory.resolve("requirements.yaml")),
                Files.readAllBytes(changeDirectory.resolve("test-cases.yaml")),
                Files.readAllBytes(changeDirectory.resolve("coverage.yaml")));

        Path workbookTemp = Files.createTempFile(parent, ".pw-cases-", ".xlsx.tmp");
        try {
            writeWorkbook(workbookTemp, requirementsRoot, casesRoot, coverageRoot, sourceDigest);
            String workbookDigest = sha256(Files.readAllBytes(workbookTemp));
            moveIntoPlace(workbookTemp, absoluteOutput, force);
            return new ExportResult(absoluteOutput, workbookDigest, sourceDigest);
        } finally {
            Files.deleteIfExists(workbookTemp);
        }
    }

    private static void writeWorkbook(Path path, Map<String, Object> requirements,
                                      Map<String, Object> cases, Map<String, Object> coverage,
                                      String sourceDigest) throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            CellStyle headerStyle = headerStyle(workbook);
            createCasesSheet(workbook, headerStyle, cases);
            createStepsSheet(workbook, headerStyle, cases);
            createChecksSheet(workbook, headerStyle, cases);
            createTraceabilitySheet(workbook, headerStyle, requirements, cases, coverage);
            createDesignBasisSheet(workbook, headerStyle, cases);
            createMetadataSheet(workbook, headerStyle, sourceDigest);
            try (OutputStream output = Files.newOutputStream(path)) {
                workbook.write(output);
            }
        }
    }

    private static CellStyle headerStyle(XSSFWorkbook workbook) {
        Font font = workbook.createFont();
        font.setBold(true);
        CellStyle style = workbook.createCellStyle();
        style.setFont(font);
        style.setWrapText(true);
        return style;
    }

    private static void createCasesSheet(XSSFWorkbook workbook, CellStyle header, Map<String, Object> root) {
        Sheet sheet = workbook.createSheet("Cases");
        String[] columns = {"case_id", "case_name", "step_id", "step_no", "step", "expect_result"};
        addHeader(sheet, header, columns);
        int rowNo = 1;
        for (Map<?, ?> testCase : maps(root.get("cases"))) {
            List<Map<?, ?>> steps = maps(testCase.get("steps"));
            if (steps.isEmpty()) {
                putCaseStepRow(sheet.createRow(rowNo++), testCase, null, null, null, null);
                continue;
            }
            for (int i = 0; i < steps.size(); i++) {
                Map<?, ?> step = steps.get(i);
                putCaseStepRow(sheet.createRow(rowNo++), testCase, step.get("stepId"),
                        i + 1, step.get("step"), step.get("expectedResult"));
            }
        }
        finishSheet(sheet, columns.length);
    }

    private static void putCaseStepRow(Row row, Map<?, ?> testCase, Object stepId,
                                       Object stepNo, Object step, Object expectResult) {
        put(row, 0, testCase.get("caseId"));
        put(row, 1, testCase.get("name"));
        put(row, 2, stepId);
        put(row, 3, stepNo);
        put(row, 4, step);
        put(row, 5, expectResult);
    }

    private static void createStepsSheet(XSSFWorkbook workbook, CellStyle header, Map<String, Object> root) {
        Sheet sheet = workbook.createSheet("Steps");
        String[] columns = {"case_id", "step_id", "case_name", "step_no", "step", "expect_result",
                "test_data_ref"};
        addHeader(sheet, header, columns);
        int rowNo = 1;
        for (Map<?, ?> testCase : maps(root.get("cases"))) {
            int stepNo = 1;
            for (Map<?, ?> step : maps(testCase.get("steps"))) {
                Row row = sheet.createRow(rowNo++);
                put(row, 0, testCase.get("caseId"));
                put(row, 1, step.get("stepId"));
                put(row, 2, testCase.get("name"));
                put(row, 3, stepNo++);
                put(row, 4, step.get("step"));
                put(row, 5, step.get("expectedResult"));
                put(row, 6, testCase.get("testDataRef"));
            }
        }
        finishSheet(sheet, columns.length);
    }

    private static void createChecksSheet(XSSFWorkbook workbook, CellStyle header, Map<String, Object> root) {
        Sheet sheet = workbook.createSheet("Checks");
        String[] columns = {"case_id", "step_id", "check_id", "target", "expected",
                "content_source", "source_evidence"};
        addHeader(sheet, header, columns);
        int rowNo = 1;
        for (Map<?, ?> testCase : maps(root.get("cases"))) {
            for (Map<?, ?> step : maps(testCase.get("steps"))) {
                for (Map<?, ?> check : maps(step.get("checks"))) {
                    Row row = sheet.createRow(rowNo++);
                    put(row, 0, testCase.get("caseId"));
                    put(row, 1, step.get("stepId"));
                    put(row, 2, check.get("checkId"));
                    put(row, 3, check.get("target"));
                    put(row, 4, check.get("expected"));
                    put(row, 5, check.get("contentSource"));
                    put(row, 6, check.get("sourceEvidence"));
                }
            }
        }
        finishSheet(sheet, columns.length);
    }

    private static void createTraceabilitySheet(XSSFWorkbook workbook, CellStyle header,
                                                Map<String, Object> requirements,
                                                Map<String, Object> cases,
                                                Map<String, Object> coverage) {
        Sheet sheet = workbook.createSheet("Traceability");
        String[] columns = {"requirement_item_id", "requirement_text", "case_ids", "coverage_status", "reason"};
        addHeader(sheet, header, columns);
        Map<String, Object> requirementText = new java.util.LinkedHashMap<>();
        for (Map<?, ?> requirement : maps(requirements.get("requirements"))) {
            requirementText.put(string(requirement.get("requirementItemId")),
                    string(requirement.get("text")));
        }
        int rowNo = 1;
        for (Map<?, ?> rowData : maps(coverage.get("coverage"))) {
            Row row = sheet.createRow(rowNo++);
            put(row, 0, rowData.get("requirementItemId"));
            put(row, 1, requirementText.get(string(rowData.get("requirementItemId"))));
            put(row, 2, join(rowData.get("caseIds")));
            put(row, 3, rowData.get("status"));
            put(row, 4, rowData.get("reason"));
        }
        finishSheet(sheet, columns.length);
    }

    private static void createDesignBasisSheet(XSSFWorkbook workbook, CellStyle header,
                                               Map<String, Object> root) {
        Sheet sheet = workbook.createSheet("DesignBasis");
        String[] columns = {"case_id", "requirement_ref", "technique",
                "condition_or_partition", "rationale"};
        addHeader(sheet, header, columns);
        int rowNo = 1;
        for (Map<?, ?> testCase : maps(root.get("cases"))) {
            for (Map<?, ?> basis : maps(testCase.get("designBasis"))) {
                Row row = sheet.createRow(rowNo++);
                put(row, 0, testCase.get("caseId"));
                put(row, 1, basis.get("requirementRef"));
                put(row, 2, basis.get("technique"));
                put(row, 3, basis.get("conditionOrPartition"));
                put(row, 4, basis.get("rationale"));
            }
        }
        finishSheet(sheet, columns.length);
    }

    private static void createMetadataSheet(XSSFWorkbook workbook, CellStyle header, String sourceDigest) {
        Sheet sheet = workbook.createSheet("Metadata");
        addHeader(sheet, header, "key", "value");
        String[][] metadata = {
                {"schema_version", "1"},
                {"source_sha256", sourceDigest},
                {"generated_at", Instant.now().toString()},
                {"workbook_format_version", "1"}
        };
        for (int i = 0; i < metadata.length; i++) {
            Row row = sheet.createRow(i + 1);
            put(row, 0, metadata[i][0]);
            put(row, 1, metadata[i][1]);
        }
        finishSheet(sheet, 2);
    }

    private static void addHeader(Sheet sheet, CellStyle header, String... columns) {
        Row row = sheet.createRow(0);
        for (int i = 0; i < columns.length; i++) {
            Cell cell = row.createCell(i);
            cell.setCellValue(columns[i]);
            cell.setCellStyle(header);
        }
        sheet.createFreezePane(0, 1);
        sheet.setAutoFilter(new org.apache.poi.ss.util.CellRangeAddress(0, 0, 0, columns.length - 1));
    }

    private static void finishSheet(Sheet sheet, int columns) {
        for (int i = 0; i < columns; i++) {
            sheet.setColumnWidth(i, i == 0 ? 20 * 256 : 32 * 256);
        }
    }

    private static void put(Row row, int column, Object value) {
        Cell cell = row.createCell(column);
        if (value == null) {
            return;
        }
        String raw = value instanceof List<?> list
                ? join(list) : String.valueOf(value);
        String sanitized = SensitiveDataSanitizer.sanitizeFreeText(raw);
        if (sanitized.length() > EXCEL_CELL_MAX_CHARS) {
            throw new IllegalArgumentException("Cell content exceeds Excel limit at row "
                    + (row.getRowNum() + 1) + ", column " + (column + 1));
        }
        cell.setCellValue(sanitized);
    }

    private static List<Map<?, ?>> maps(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<Map<?, ?>> result = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                result.add(map);
            }
        }
        return result;
    }

    private static String join(Object value) {
        if (!(value instanceof List<?> list)) {
            return string(value);
        }
        return list.stream().map(TestDesignWorkbookExporter::string)
                .filter(s -> !s.isBlank()).collect(java.util.stream.Collectors.joining("\n"));
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String sha256(byte[]... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (byte[] part : parts) {
                digest.update(part);
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void moveIntoPlace(Path source, Path target, boolean replace) throws IOException {
        try {
            if (replace) {
                Files.move(source, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(source, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            if (replace) {
                Files.move(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(source, target);
            }
        }
    }

    public record ExportResult(Path workbook, String workbookSha256, String sourceSha256) {
    }

    public static final class ValidationException extends IOException {
        private final TestDesignValidator.ValidationReport report;

        public ValidationException(TestDesignValidator.ValidationReport report) {
            super("Test design validation failed with " + report.issues().size() + " issue(s)");
            this.report = report;
        }

        public TestDesignValidator.ValidationReport report() {
            return report;
        }
    }
}
