package com.hsbc.cmb.hk.dbb.automation.framework.testdesign;

import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Validates the versioned business-sensitive-field policy and scans structured assets.
 *
 * <p>This does not implement a second sanitizer. The policy declares business fields and levels;
 * value-level detection stays in {@link SensitiveDataSanitizer}.</p>
 */
public final class SensitiveFieldsPolicy {

    private static final Set<String> LEVELS = Set.of("L0", "L1", "L2", "L3", "L4");
    private static final Set<String> ACTIONS = Set.of("ALLOW", "MASK", "MASK_RANGE", "DROP", "BLOCK");
    private static final Set<String> SCOPES =
            Set.of("requirement", "testcase", "coverage", "analysis", "jira", "excel", "report");

    private SensitiveFieldsPolicy() {
    }

    public static List<TestDesignValidator.Issue> scan(Path changeDirectory, Path policyFile) {
        List<TestDesignValidator.Issue> issues = new ArrayList<>();
        Map<String, Object> root;
        try {
            root = YamlAssetReader.read(policyFile);
        } catch (IOException e) {
            issues.add(new TestDesignValidator.Issue("SENSITIVE_POLICY_READ",
                    displayName(policyFile), "$", e.getMessage()));
            return issues;
        }
        Map<String, String> actions = validatePolicy(root, policyFile, issues);
        if (!issues.isEmpty()) {
            return issues;
        }

        scanAsset(changeDirectory.resolve("requirements.yaml"), "requirements.yaml", actions, issues);
        scanAsset(changeDirectory.resolve("test-cases.yaml"), "test-cases.yaml", actions, issues);
        scanAsset(changeDirectory.resolve("coverage.yaml"), "coverage.yaml", actions, issues);
        return issues;
    }

    private static Map<String, String> validatePolicy(Map<String, Object> root, Path policyFile,
                                                      List<TestDesignValidator.Issue> issues) {
        String file = displayName(policyFile);
        if (!"1".equals(String.valueOf(root.get("schemaVersion")))) {
            issues.add(new TestDesignValidator.Issue("SENSITIVE_POLICY_SCHEMA", file,
                    "schemaVersion", "schemaVersion must be 1"));
        }
        if (!hasText(root.get("owner"))) {
            issues.add(new TestDesignValidator.Issue("SENSITIVE_POLICY_OWNER", file,
                    "owner", "Policy owner is required"));
        }
        if (!hasText(root.get("securityOwner"))) {
            issues.add(new TestDesignValidator.Issue("SENSITIVE_POLICY_SECURITY_OWNER", file,
                    "securityOwner", "Security owner is required"));
        }
        Map<String, String> actions = new HashMap<>();
        if (!(root.get("fields") instanceof List<?> fields) || fields.isEmpty()) {
            issues.add(new TestDesignValidator.Issue("SENSITIVE_POLICY_FIELDS", file,
                    "fields", "At least one sensitive field is required"));
            return actions;
        }
        Set<String> names = new HashSet<>();
        for (int i = 0; i < fields.size(); i++) {
            String path = "fields[" + i + "]";
            if (!(fields.get(i) instanceof Map<?, ?> field)) {
                issues.add(new TestDesignValidator.Issue("SENSITIVE_POLICY_FIELD_SHAPE", file,
                        path, "Field must be a mapping"));
                continue;
            }
            String name = text(field.get("field"));
            if (name == null || !names.add(name)) {
                issues.add(new TestDesignValidator.Issue("SENSITIVE_POLICY_FIELD_NAME", file,
                        path + ".field", "Field name is missing or duplicated"));
                continue;
            }
            String level = text(field.get("level"));
            if (level == null || !LEVELS.contains(level)) {
                issues.add(new TestDesignValidator.Issue("SENSITIVE_POLICY_LEVEL", file,
                        path + ".level", "Unsupported sensitivity level"));
            }
            String action = text(field.get("action"));
            if (action == null || !ACTIONS.contains(action)) {
                issues.add(new TestDesignValidator.Issue("SENSITIVE_POLICY_ACTION", file,
                        path + ".action", "Unsupported sensitivity action"));
            } else {
                actions.put(name, action);
            }
            if (!(field.get("scope") instanceof List<?> scopes) || scopes.isEmpty()) {
                issues.add(new TestDesignValidator.Issue("SENSITIVE_POLICY_SCOPE", file,
                        path + ".scope", "Scope must be a non-empty list"));
            } else {
                for (int j = 0; j < scopes.size(); j++) {
                    String scope = text(scopes.get(j));
                    if (scope == null || !SCOPES.contains(scope)) {
                        issues.add(new TestDesignValidator.Issue("SENSITIVE_POLICY_SCOPE", file,
                                path + ".scope[" + j + "]", "Unsupported scope"));
                    }
                }
            }
        }
        return actions;
    }

    private static void scanAsset(Path file, String fileName, Map<String, String> actions,
                                  List<TestDesignValidator.Issue> issues) {
        Map<String, Object> root;
        try {
            root = YamlAssetReader.read(file);
        } catch (IOException e) {
            issues.add(new TestDesignValidator.Issue("SENSITIVE_ASSET_READ", fileName, "$",
                    e.getMessage()));
            return;
        }
        walk(root, fileName, "$", actions, issues);
    }

    private static void walk(Object value, String file, String path, Map<String, String> actions,
                             List<TestDesignValidator.Issue> issues) {
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                String childPath = path + "." + key;
                String action = actions.get(key);
                if (("BLOCK".equals(action) || "DROP".equals(action)) && hasText(entry.getValue())) {
                    issues.add(new TestDesignValidator.Issue("SENSITIVE_FIELD_BLOCKED", file,
                            childPath, "Field with BLOCK/DROP action must not contain a value"));
                }
                walk(entry.getValue(), file, childPath, actions, issues);
            }
            return;
        }
        if (value instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                walk(list.get(i), file, path + "[" + i + "]", actions, issues);
            }
            return;
        }
        if (value instanceof String string && !string.isBlank()) {
            String sanitized = SensitiveDataSanitizer.sanitizeLine(string);
            if (!sanitized.equals(string)) {
                issues.add(new TestDesignValidator.Issue("SENSITIVE_VALUE", file, path,
                        "Value must be sanitized before entering versioned test assets"));
            }
        }
    }

    private static boolean hasText(Object value) {
        return text(value) != null;
    }

    private static String text(Object value) {
        return value instanceof String string && !string.isBlank() ? string.trim() : null;
    }

    /** 路径可能没有文件名（例如根路径），诊断文案退回完整路径而不是解引用 null。 */
    private static String displayName(Path path) {
        Path fileName = path == null ? null : path.getFileName();
        return fileName == null ? String.valueOf(path) : fileName.toString();
    }
}
