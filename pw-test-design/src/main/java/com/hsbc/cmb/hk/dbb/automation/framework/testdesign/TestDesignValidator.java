package com.hsbc.cmb.hk.dbb.automation.framework.testdesign;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Deterministic structural gate for one requirement change directory.
 *
 * <p>This validates the asset contract; it does not decide whether business expectations are
 * correct or approve a baseline.</p>
 */
public final class TestDesignValidator {

    private static final Set<String> CONTENT_SOURCES =
            Set.of("initial_html", "nls", "locale_api", "runtime_api", "unknown");
    private static final Set<String> COVERAGE_STATES =
            Set.of("COVERED", "PARTIAL", "NOT_COVERED", "BLOCKED");
    private static final Pattern JIRA_NUMBER =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(?:-[A-Za-z0-9_]+)+$");

    public ValidationReport validate(Path changeDirectory) throws IOException {
        if (changeDirectory == null || !java.nio.file.Files.isDirectory(changeDirectory)) {
            throw new IOException("Change directory does not exist or is not a directory");
        }

        List<Issue> issues = new ArrayList<>();
        Map<String, Object> requirementsRoot = read(changeDirectory, "requirements.yaml", issues);
        Map<String, Object> casesRoot = read(changeDirectory, "test-cases.yaml", issues);
        Map<String, Object> coverageRoot = read(changeDirectory, "coverage.yaml", issues);
        if (requirementsRoot == null || casesRoot == null || coverageRoot == null) {
            return new ValidationReport(issues);
        }
        requireSchemaVersion(requirementsRoot, "requirements.yaml", issues);
        requireSchemaVersion(casesRoot, "test-cases.yaml", issues);
        requireSchemaVersion(coverageRoot, "coverage.yaml", issues);

        Set<String> activeRequirementIds = new HashSet<>();
        Set<String> requirementIds = validateRequirements(requirementsRoot, activeRequirementIds, issues);
        Set<String> caseIds = validateCases(casesRoot, requirementIds, issues);
        validateCoverage(coverageRoot, requirementIds, activeRequirementIds, caseIds, issues);
        return new ValidationReport(issues);
    }

    public ValidationReport validate(Path changeDirectory, Path sensitivePolicyFile) throws IOException {
        List<Issue> issues = new ArrayList<>(validate(changeDirectory).issues());
        if (sensitivePolicyFile != null) {
            issues.addAll(SensitiveFieldsPolicy.scan(changeDirectory, sensitivePolicyFile));
        }
        return new ValidationReport(issues);
    }

    private static Map<String, Object> read(Path directory, String file, List<Issue> issues) {
        try {
            return YamlAssetReader.read(directory.resolve(file));
        } catch (IOException e) {
            issues.add(new Issue("ASSET_READ", file, "$", e.getMessage()));
            return null;
        }
    }

    private static void requireSchemaVersion(Map<String, Object> root, String file, List<Issue> issues) {
        if (!"1".equals(String.valueOf(root.get("schemaVersion")))) {
            issues.add(new Issue("SCHEMA_VERSION", file, "schemaVersion",
                    "schemaVersion must be 1"));
        }
    }

    private static Set<String> validateRequirements(Map<String, Object> root, Set<String> activeIds,
                                                    List<Issue> issues) {
        Set<String> ids = new HashSet<>();
        List<?> requirements = list(root.get("requirements"));
        if (requirements == null || requirements.isEmpty()) {
            issues.add(new Issue("REQUIREMENTS_EMPTY", "requirements.yaml", "requirements",
                    "At least one requirement item is required"));
            return ids;
        }
        for (int i = 0; i < requirements.size(); i++) {
            String path = "requirements[" + i + "]";
            Map<?, ?> item = mapping(requirements.get(i));
            if (item == null) {
                issues.add(new Issue("REQUIREMENT_SHAPE", "requirements.yaml", path,
                        "Requirement item must be a mapping"));
                continue;
            }
            String id = required(item, "requirementItemId", "requirements.yaml", path, issues);
            if (id != null && !ids.add(id)) {
                issues.add(new Issue("DUPLICATE_REQUIREMENT_ID", "requirements.yaml",
                        path + ".requirementItemId", "Duplicate requirementItemId"));
            }
            optionalJiraNumber(item, "requirements.yaml", path, issues);
            optionalJiraNumberHistory(item, "requirements.yaml", path, issues);
            validateStory(item, "requirements.yaml", path, issues);
            required(item, "text", "requirements.yaml", path, issues);
            String status = required(item, "status", "requirements.yaml", path, issues);
            if (status != null && !Set.of("ACTIVE", "WITHDRAWN", "SUPERSEDED").contains(status)) {
                issues.add(new Issue("REQUIREMENT_STATUS", "requirements.yaml", path + ".status",
                        "Unsupported requirement status"));
            } else if ("ACTIVE".equals(status) && id != null) {
                activeIds.add(id);
            }
        }
        return ids;
    }

    private static Set<String> validateCases(Map<String, Object> root, Set<String> requirementIds,
                                             List<Issue> issues) {
        Set<String> caseIds = new HashSet<>();
        Set<String> stepIds = new HashSet<>();
        Set<String> checkIds = new HashSet<>();
        List<?> cases = list(root.get("cases"));
        if (cases == null || cases.isEmpty()) {
            issues.add(new Issue("CASES_EMPTY", "test-cases.yaml", "cases",
                    "At least one test case is required"));
            return caseIds;
        }

        for (int i = 0; i < cases.size(); i++) {
            String path = "cases[" + i + "]";
            Map<?, ?> testCase = mapping(cases.get(i));
            if (testCase == null) {
                issues.add(new Issue("CASE_SHAPE", "test-cases.yaml", path,
                        "Test case must be a mapping"));
                continue;
            }
            String caseId = required(testCase, "caseId", "test-cases.yaml", path, issues);
            if (caseId != null && !caseIds.add(caseId)) {
                issues.add(new Issue("DUPLICATE_CASE_ID", "test-cases.yaml", path + ".caseId",
                        "Duplicate caseId"));
            }
            optionalJiraNumber(testCase, "test-cases.yaml", path, issues);
            optionalJiraNumberHistory(testCase, "test-cases.yaml", path, issues);
            required(testCase, "name", "test-cases.yaml", path, issues);
            positiveInteger(testCase.get("caseRevision"), "test-cases.yaml",
                    path + ".caseRevision", issues);
            enumValue(testCase.get("lifecycle"), Set.of("ACTIVE", "RETIRED", "SUPERSEDED"),
                    "test-cases.yaml", path + ".lifecycle", issues);
            required(testCase, "type", "test-cases.yaml", path, issues);
            enumValue(testCase.get("priority"), Set.of("critical", "high", "medium", "low"),
                    "test-cases.yaml", path + ".priority", issues);
            validateRequirementRefs(testCase, requirementIds, path, issues);
            validateDesignBasis(testCase, requirementIds, path, issues);
            validateSteps(testCase, path, stepIds, checkIds, issues,
                    !"ACTIVE".equals(text(testCase.get("lifecycle"))));
        }
        return caseIds;
    }

    private static void validateRequirementRefs(Map<?, ?> testCase, Set<String> requirementIds,
                                               String path, List<Issue> issues) {
        List<?> refs = list(testCase.get("requirementRefs"));
        if (refs == null || refs.isEmpty()) {
            issues.add(new Issue("CASE_REQUIREMENT_REF", "test-cases.yaml",
                    path + ".requirementRefs", "Each case must reference at least one requirement item"));
            return;
        }
        for (int i = 0; i < refs.size(); i++) {
            String ref = text(refs.get(i));
            if (ref == null || !requirementIds.contains(ref)) {
                issues.add(new Issue("UNKNOWN_REQUIREMENT_REF", "test-cases.yaml",
                        path + ".requirementRefs[" + i + "]", "Requirement reference does not exist"));
            }
        }
    }

    private static void validateDesignBasis(Map<?, ?> testCase, Set<String> requirementIds,
                                            String path, List<Issue> issues) {
        List<?> bases = list(testCase.get("designBasis"));
        if (bases == null || bases.isEmpty()) {
            issues.add(new Issue("DESIGN_BASIS_MISSING", "test-cases.yaml",
                    path + ".designBasis", "Each case must document its design basis"));
            return;
        }
        for (int i = 0; i < bases.size(); i++) {
            String basisPath = path + ".designBasis[" + i + "]";
            Map<?, ?> basis = mapping(bases.get(i));
            if (basis == null) {
                issues.add(new Issue("DESIGN_BASIS_SHAPE", "test-cases.yaml", basisPath,
                        "Design basis must be a mapping"));
                continue;
            }
            String ref = required(basis, "requirementRef", "test-cases.yaml", basisPath, issues);
            if (ref != null && !requirementIds.contains(ref)) {
                issues.add(new Issue("UNKNOWN_DESIGN_REQUIREMENT", "test-cases.yaml",
                        basisPath + ".requirementRef", "Design basis requirement does not exist"));
            }
            required(basis, "technique", "test-cases.yaml", basisPath, issues);
            required(basis, "conditionOrPartition", "test-cases.yaml", basisPath, issues);
            required(basis, "rationale", "test-cases.yaml", basisPath, issues);
        }
    }

    private static void validateSteps(Map<?, ?> testCase, String casePath, Set<String> stepIds,
                                     Set<String> checkIds, List<Issue> issues, boolean historicalCase) {
        List<?> steps = list(testCase.get("steps"));
        if (steps == null || steps.isEmpty()) {
            if (!historicalCase) {
                issues.add(new Issue("CASE_STEPS_EMPTY", "test-cases.yaml", casePath + ".steps",
                        "Each active case must contain at least one step"));
            }
            return;
        }
        for (int i = 0; i < steps.size(); i++) {
            String path = casePath + ".steps[" + i + "]";
            Map<?, ?> step = mapping(steps.get(i));
            if (step == null) {
                issues.add(new Issue("STEP_SHAPE", "test-cases.yaml", path, "Step must be a mapping"));
                continue;
            }
            String stepId = required(step, "stepId", "test-cases.yaml", path, issues);
            if (stepId != null && !stepIds.add(stepId)) {
                issues.add(new Issue("DUPLICATE_STEP_ID", "test-cases.yaml",
                        path + ".stepId", "Duplicate stepId"));
            }
            required(step, "step", "test-cases.yaml", path, issues);
            required(step, "expectedResult", "test-cases.yaml", path, issues);
            List<?> checks = list(step.get("checks"));
            if (checks == null) {
                continue;
            }
            for (int j = 0; j < checks.size(); j++) {
                String checkPath = path + ".checks[" + j + "]";
                Map<?, ?> check = mapping(checks.get(j));
                if (check == null) {
                    issues.add(new Issue("CHECK_SHAPE", "test-cases.yaml", checkPath,
                            "Check must be a mapping"));
                    continue;
                }
                String checkId = required(check, "checkId", "test-cases.yaml", checkPath, issues);
                if (checkId != null && !checkIds.add(checkId)) {
                    issues.add(new Issue("DUPLICATE_CHECK_ID", "test-cases.yaml",
                            checkPath + ".checkId", "Duplicate checkId"));
                }
                required(check, "target", "test-cases.yaml", checkPath, issues);
                required(check, "expected", "test-cases.yaml", checkPath, issues);
                Object rawSource = check.get("contentSource");
                if (rawSource != null) {
                    String source = text(rawSource);
                    if (source == null || !CONTENT_SOURCES.contains(source)) {
                        issues.add(new Issue("CONTENT_SOURCE", "test-cases.yaml",
                                checkPath + ".contentSource", "Unsupported contentSource"));
                    } else if (!"unknown".equals(source)
                            && !hasText(check.get("sourceEvidence"))) {
                        issues.add(new Issue("CONTENT_SOURCE_EVIDENCE", "test-cases.yaml",
                                checkPath + ".sourceEvidence",
                                "Known content sources require sourceEvidence"));
                    }
                }
            }
        }
    }

    private static void validateCoverage(Map<String, Object> root, Set<String> requirementIds,
                                        Set<String> activeRequirementIds, Set<String> caseIds,
                                        List<Issue> issues) {
        List<?> coverage = list(root.get("coverage"));
        if (coverage == null) {
            issues.add(new Issue("COVERAGE_MISSING", "coverage.yaml", "coverage",
                    "coverage must be a list"));
            return;
        }
        Set<String> coveredRequirements = new HashSet<>();
        for (int i = 0; i < coverage.size(); i++) {
            String path = "coverage[" + i + "]";
            Map<?, ?> row = mapping(coverage.get(i));
            if (row == null) {
                issues.add(new Issue("COVERAGE_SHAPE", "coverage.yaml", path,
                        "Coverage row must be a mapping"));
                continue;
            }
            String requirementId = required(row, "requirementItemId", "coverage.yaml", path, issues);
            if (requirementId != null && !requirementIds.contains(requirementId)) {
                issues.add(new Issue("COVERAGE_REQUIREMENT_REF", "coverage.yaml",
                        path + ".requirementItemId", "Coverage references an unknown requirement"));
            }
            if (requirementId != null && !coveredRequirements.add(requirementId)) {
                issues.add(new Issue("DUPLICATE_COVERAGE", "coverage.yaml",
                        path + ".requirementItemId", "Requirement coverage must be represented once"));
            }
            String status = required(row, "status", "coverage.yaml", path, issues);
            if (status != null && !COVERAGE_STATES.contains(status)) {
                issues.add(new Issue("COVERAGE_STATUS", "coverage.yaml", path + ".status",
                        "Unsupported coverage status"));
            }
            List<?> refs = list(row.get("caseIds"));
            if (refs != null) {
                for (int j = 0; j < refs.size(); j++) {
                    String caseId = text(refs.get(j));
                    if (caseId == null || !caseIds.contains(caseId)) {
                        issues.add(new Issue("COVERAGE_CASE_REF", "coverage.yaml",
                                path + ".caseIds[" + j + "]", "Coverage references an unknown case"));
                    }
                }
            }
            if ("COVERED".equals(status) && (refs == null || refs.isEmpty())) {
                issues.add(new Issue("COVERED_WITHOUT_CASE", "coverage.yaml",
                        path + ".caseIds", "COVERED requirement must reference at least one case"));
            }
            if (("PARTIAL".equals(status) || "NOT_COVERED".equals(status) || "BLOCKED".equals(status))
                    && !hasText(row.get("reason"))) {
                issues.add(new Issue("COVERAGE_REASON", "coverage.yaml", path + ".reason",
                        "Incomplete or blocked coverage requires a reason"));
            }
            if (activeRequirementIds.contains(requirementId)
                    && ("NOT_COVERED".equals(status) || "BLOCKED".equals(status))) {
                issues.add(new Issue("COVERAGE_BLOCKED", "coverage.yaml", path + ".status",
                        "Requirement coverage is " + status));
            }
        }
        for (String id : activeRequirementIds) {
            if (!coveredRequirements.contains(id)) {
                issues.add(new Issue("COVERAGE_GAP", "coverage.yaml", "coverage",
                        "Requirement item has no coverage record"));
            }
        }
    }

    private static void validateStory(Map<?, ?> item, String file, String path, List<Issue> issues) {
        Object value = item.get("story");
        if (value == null) {
            return;
        }
        if (!(value instanceof Map<?, ?> story)) {
            issues.add(new Issue("STORY_SHAPE", file, path + ".story",
                    "story must be a mapping"));
            return;
        }
        optionalJiraNumber(story, file, path + ".story", issues);
        optionalJiraNumberHistory(story, file, path + ".story", issues);
    }

    private static void optionalJiraNumber(Map<?, ?> item, String file, String path,
                                           List<Issue> issues) {
        Object value = item.get("jiraNumber");
        if (value == null) {
            return;
        }
        String number = text(value);
        if (number == null || !JIRA_NUMBER.matcher(number).matches()) {
            issues.add(new Issue("JIRA_NUMBER", file, path + ".jiraNumber",
                    "jiraNumber must be a non-blank Jira-style number such as PAY-123"));
        }
    }

    private static void optionalJiraNumberHistory(Map<?, ?> item, String file, String path,
                                                  List<Issue> issues) {
        Object value = item.get("jiraNumberHistory");
        if (value == null) {
            return;
        }
        List<?> history = list(value);
        if (history == null) {
            issues.add(new Issue("JIRA_NUMBER_HISTORY", file, path + ".jiraNumberHistory",
                    "jiraNumberHistory must be a list"));
            return;
        }
        for (int i = 0; i < history.size(); i++) {
            String number = text(history.get(i));
            if (number == null || !JIRA_NUMBER.matcher(number).matches()) {
                issues.add(new Issue("JIRA_NUMBER_HISTORY", file,
                        path + ".jiraNumberHistory[" + i + "]",
                        "Jira number history entry must be Jira-style number"));
            }
        }
    }

    private static void positiveInteger(Object value, String file, String path, List<Issue> issues) {
        if (!(value instanceof Number number) || number.intValue() < 1
                || number.doubleValue() != number.intValue()) {
            issues.add(new Issue("POSITIVE_INTEGER", file, path, "Value must be a positive integer"));
        }
    }

    private static void enumValue(Object value, Set<String> allowed, String file, String path,
                                  List<Issue> issues) {
        String text = text(value);
        if (text == null || !allowed.contains(text)) {
            issues.add(new Issue("ENUM_VALUE", file, path,
                    "Value must be one of: " + String.join(", ", allowed)));
        }
    }

    private static String required(Map<?, ?> map, String key, String file, String path,
                                   List<Issue> issues) {
        String value = text(map.get(key));
        if (value == null) {
            issues.add(new Issue("REQUIRED", file, path + "." + key, "Required value is missing"));
        }
        return value;
    }

    private static boolean hasText(Object value) {
        return text(value) != null;
    }

    private static String text(Object value) {
        if (!(value instanceof String string) || string.isBlank()) {
            return null;
        }
        return string.trim();
    }

    private static List<?> list(Object value) {
        return value instanceof List<?> list ? list : null;
    }

    private static Map<?, ?> mapping(Object value) {
        return value instanceof Map<?, ?> map ? map : null;
    }

    public record Issue(String code, String file, String path, String message) {
    }

    public record ValidationReport(List<Issue> issues) {
        public ValidationReport {
            issues = List.copyOf(issues);
        }

        public boolean valid() {
            return issues.isEmpty();
        }
    }
}
