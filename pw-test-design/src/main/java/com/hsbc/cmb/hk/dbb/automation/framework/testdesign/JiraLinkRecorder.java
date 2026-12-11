package com.hsbc.cmb.hk.dbb.automation.framework.testdesign;

import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Records human-confirmed Jira numbers into an append-only ledger.
 *
 * <p>This class never contacts Jira and never handles credentials. The mapping CSV is produced
 * after a human uploads the approved workbook; this recorder only validates local evidence and
 * appends the external number mapping.</p>
 */
public final class JiraLinkRecorder {

    private static final Pattern JIRA_NUMBER =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(?:-[A-Za-z0-9_]+)+$");
    private static final Set<String> REQUIRED_HEADERS = Set.of("caseId", "jiraNumber");
    private static final Set<String> ALLOWED_HEADERS =
            Set.of("caseId", "jiraNumber", "status");
    private static final Set<String> STATUSES =
            Set.of("LINKED", "RECONCILED", "PENDING_RECONCILIATION");

    public Path defaultLedger(Path changeDirectory) {
        Path normalized = changeDirectory.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent == null) {
            throw new IllegalArgumentException("--change-dir 没有上级目录，无法定位 integrations/");
        }
        return parent.resolve("integrations").resolve("jira-test-links.yaml");
    }

    public RecordResult record(Path changeDirectory, Path mappingFile, Path workbook,
                               String baselineId, String operator, String uploadedAt,
                               Path ledger) throws IOException, RecordException {
        String effectiveUploadedAt = uploadedAt == null || uploadedAt.isBlank()
                ? Instant.now().toString() : uploadedAt.trim();
        if (!isJiraSafeToken(baselineId)) {
            throw new RecordException(List.of("baselineId 必须是非空单行文本"));
        }
        if (!isJiraSafeToken(operator)) {
            throw new RecordException(List.of("operator 必须是非空单行文本"));
        }
        try {
            Instant.parse(effectiveUploadedAt);
        } catch (RuntimeException e) {
            throw new RecordException(List.of("uploadedAt 必须是 ISO-8601 时间"));
        }

        Map<String, Map<?, ?>> casesByCaseId = readCases(changeDirectory);
        List<CsvRow> rows = readMapping(mappingFile);
        String workbookSha256 = fileSha256(workbook);
        Map<String, ExistingLink> existing = readExisting(ledger);

        List<AppendRow> append = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        int skipped = 0;
        Set<String> seen = new LinkedHashSet<>();

        for (CsvRow row : rows) {
            if (!seen.add(row.caseId())) {
                errors.add("mapping 中 caseId 重复：" + row.caseId());
                continue;
            }
            Map<?, ?> testCase = casesByCaseId.get(row.caseId());
            if (testCase == null) {
                errors.add("mapping 中的 caseId 不存在于 test-cases.yaml：" + row.caseId());
                continue;
            }
            String caseContentSha256 = canonicalHash(testCase);
            String key = recordKey(row.caseId(), baselineId, workbookSha256, row.jiraNumber());
            ExistingLink previous = existing.get(key);
            if (previous != null) {
                skipped++;
                continue;
            }
            String conflict = findConflict(existing, row.caseId(), baselineId, row.jiraNumber(),
                    workbookSha256);
            if (conflict != null) {
                errors.add(conflict);
                continue;
            }
            append.add(new AppendRow(row.caseId(), text(testCase.get("caseRevision")),
                    caseContentSha256, row.jiraNumber(), baselineId, workbookSha256,
                    row.status(), operator, effectiveUploadedAt));
        }
        if (!errors.isEmpty()) {
            throw new RecordException(errors);
        }
        if (append.isEmpty()) {
            return new RecordResult(ledger, 0, skipped);
        }

        StringBuilder block = new StringBuilder();
        if (!Files.exists(ledger)) {
            block.append("schemaVersion: 1\nlinks:\n");
        } else if (!Files.readString(ledger, StandardCharsets.UTF_8).endsWith("\n")) {
            block.append('\n');
        }
        for (AppendRow row : append) {
            block.append("  - caseId: ").append(yaml(row.caseId())).append('\n');
            block.append("    caseRevision: ").append(yaml(row.caseRevision())).append('\n');
            block.append("    caseContentSha256: ").append(yaml(row.caseContentSha256())).append('\n');
            block.append("    jiraNumber: ").append(yaml(row.jiraNumber())).append('\n');
            block.append("    baselineId: ").append(yaml(row.baselineId())).append('\n');
            block.append("    workbookSha256: ").append(yaml(row.workbookSha256())).append('\n');
            block.append("    state: ").append(yaml(row.state())).append('\n');
            block.append("    operator: ").append(yaml(row.operator())).append('\n');
            block.append("    recordedAt: ").append(yaml(row.recordedAt())).append('\n');
        }
        Path parent = ledger.getParent();
        if (parent == null) {
            throw new IOException("Cannot resolve ledger directory: " + ledger);
        }
        Files.createDirectories(parent);
        Files.writeString(ledger, block.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        return new RecordResult(ledger, append.size(), skipped);
    }

    private static Map<String, Map<?, ?>> readCases(Path changeDirectory) throws IOException {
        Map<String, Object> root = YamlAssetReader.read(changeDirectory.resolve("test-cases.yaml"));
        Map<String, Map<?, ?>> result = new LinkedHashMap<>();
        if (!(root.get("cases") instanceof List<?> cases)) {
            return result;
        }
        for (Object item : cases) {
            if (item instanceof Map<?, ?> map && map.get("caseId") instanceof String id) {
                result.put(id, map);
            }
        }
        return result;
    }

    private static List<CsvRow> readMapping(Path file) throws IOException, RecordException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        if (lines.isEmpty()) {
            throw new RecordException(List.of("mapping CSV 为空"));
        }
        List<String> header = parseCsvLine(stripBom(lines.get(0)), 1);
        Map<String, Integer> columns = new LinkedHashMap<>();
        for (int i = 0; i < header.size(); i++) {
            String name = header.get(i);
            if (!ALLOWED_HEADERS.contains(name)) {
                throw new RecordException(List.of("mapping CSV 含未知列：" + name));
            }
            columns.put(name, i);
        }
        for (String required : REQUIRED_HEADERS) {
            if (!columns.containsKey(required)) {
                throw new RecordException(List.of("mapping CSV 缺少必需列：" + required));
            }
        }
        List<CsvRow> rows = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            List<String> cells = parseCsvLine(line, i + 1);
            String caseId = cell(cells, columns, "caseId");
            String jiraNumber = cell(cells, columns, "jiraNumber");
            String status = cell(cells, columns, "status");
            if (status == null || status.isBlank()) {
                status = "RECONCILED";
            }
            if (caseId == null || !isJiraSafeToken(caseId)) {
                errors.add("第 " + (i + 1) + " 行 caseId 非法");
            }
            if (jiraNumber == null || !JIRA_NUMBER.matcher(jiraNumber).matches()) {
                errors.add("第 " + (i + 1) + " 行 jiraNumber 非法：" + jiraNumber);
            }
            if (!STATUSES.contains(status)) {
                errors.add("第 " + (i + 1) + " 行 status 非法：" + status);
            }
            if (caseId != null && jiraNumber != null && STATUSES.contains(status)) {
                rows.add(new CsvRow(caseId, jiraNumber, status));
            }
        }
        if (errors.isEmpty() && rows.isEmpty()) {
            errors.add("mapping CSV 没有数据行");
        }
        if (!errors.isEmpty()) {
            throw new RecordException(errors);
        }
        return rows;
    }

    private static List<String> parseCsvLine(String line, int lineNumber) throws RecordException {
        List<String> cells = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        current.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    current.append(c);
                }
                continue;
            }
            if (c == '"') {
                if (current.length() != 0) {
                    throw new RecordException(List.of("第 " + lineNumber + " 行引号位置非法"));
                }
                quoted = true;
            } else if (c == ',') {
                cells.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (quoted) {
            throw new RecordException(List.of("第 " + lineNumber + " 行引号未闭合"));
        }
        cells.add(current.toString().trim());
        return cells;
    }

    private static String cell(List<String> cells, Map<String, Integer> columns, String name) {
        Integer index = columns.get(name);
        if (index == null || index >= cells.size()) {
            return null;
        }
        return cells.get(index).trim();
    }

    private static String stripBom(String value) {
        return value.startsWith("\uFEFF") ? value.substring(1) : value;
    }

    private static Map<String, ExistingLink> readExisting(Path ledger)
            throws IOException, RecordException {
        if (!Files.exists(ledger)) {
            return Map.of();
        }
        Map<String, Object> root = YamlAssetReader.read(ledger);
        if (!"1".equals(String.valueOf(root.get("schemaVersion")))) {
            throw new RecordException(List.of("台账 schemaVersion 必须为 1"));
        }
        if (!(root.get("links") instanceof List<?> links)) {
            throw new RecordException(List.of("台账 links 必须是列表"));
        }
        Map<String, ExistingLink> result = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        for (Object item : links) {
            if (!(item instanceof Map<?, ?> link)) {
                errors.add("台账 link 必须是 mapping");
                continue;
            }
            String caseId = text(link.get("caseId"));
            String baselineId = text(link.get("baselineId"));
            String jiraNumber = text(link.get("jiraNumber"));
            String workbookSha256 = text(link.get("workbookSha256"));
            if (caseId == null || baselineId == null || jiraNumber == null || workbookSha256 == null) {
                errors.add("台账 link 缺少 caseId/baselineId/jiraNumber/workbookSha256");
                continue;
            }
            result.put(recordKey(caseId, baselineId, workbookSha256, jiraNumber),
                    new ExistingLink(caseId, baselineId, jiraNumber, workbookSha256));
        }
        if (!errors.isEmpty()) {
            throw new RecordException(errors);
        }
        return result;
    }

    private static String findConflict(Map<String, ExistingLink> existing, String caseId,
                                       String baselineId, String jiraNumber,
                                       String workbookSha256) {
        for (ExistingLink link : existing.values()) {
            if (caseId.equals(link.caseId()) && baselineId.equals(link.baselineId())
                    && (!jiraNumber.equals(link.jiraNumber())
                    || !workbookSha256.equals(link.workbookSha256()))) {
                return "同 caseId 与 baselineId 已存在不同 Jira 映射：" + caseId + " / " + baselineId;
            }
        }
        return null;
    }

    private static String recordKey(String caseId, String baselineId, String workbookSha256,
                                    String jiraNumber) {
        return caseId + "\u0000" + baselineId + "\u0000" + workbookSha256 + "\u0000" + jiraNumber;
    }

    private static String fileSha256(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("Excel 文件不存在：" + file);
        }
        return hex(Files.readAllBytes(file));
    }

    private static String canonicalHash(Object value) {
        return hex(canonical(value).getBytes(StandardCharsets.UTF_8));
    }

    private static String canonical(Object value) {
        if (value == null) {
            return "null;";
        }
        if (value instanceof Map<?, ?> map) {
            StringBuilder result = new StringBuilder("map{");
            map.keySet().stream().map(String::valueOf).sorted(Comparator.naturalOrder())
                    .forEach(key -> result.append(part(key)).append(part(canonical(map.get(key)))));
            return result.append('}').toString();
        }
        if (value instanceof List<?> list) {
            StringBuilder result = new StringBuilder("list[");
            for (Object item : list) {
                result.append(part(canonical(item)));
            }
            return result.append(']').toString();
        }
        return "scalar" + part(String.valueOf(value));
    }

    private static String part(String value) {
        return value.length() + ":" + value;
    }

    private static String hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static boolean isJiraSafeToken(String value) {
        return value != null && !value.isBlank() && value.lines().count() == 1
                && value.equals(value.trim()) && !value.contains("\u0000");
    }

    private static String text(Object value) {
        return value instanceof String string && !string.isBlank() ? string.trim() : null;
    }

    private static String yaml(String value) {
        String sanitized = SensitiveDataSanitizer.sanitizeFreeText(value == null ? "" : value);
        if (!sanitized.isBlank() && sanitized.matches("[A-Za-z0-9_.:/@+\\-]+")) {
            return sanitized;
        }
        return "\"" + sanitized.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "") + "\"";
    }

    public record RecordResult(Path ledger, int recorded, int skipped) {
    }

    public record CsvRow(String caseId, String jiraNumber, String status) {
    }

    private record AppendRow(String caseId, String caseRevision, String caseContentSha256,
                             String jiraNumber, String baselineId, String workbookSha256,
                             String state, String operator, String recordedAt) {
    }

    private record ExistingLink(String caseId, String baselineId, String jiraNumber,
                                String workbookSha256) {
    }

    public static final class RecordException extends Exception {
        private final List<String> issues;

        public RecordException(List<String> issues) {
            super(String.join("; ", issues));
            this.issues = List.copyOf(issues);
        }

        public List<String> issues() {
            return issues;
        }
    }
}
