package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** 业务仓库中的最小 MCP 配置；不放密钥、Token 或机器绝对路径。 */
public record McpProjectConfig(int schemaVersion,
                               String version,
                               String checksum,
                               Browser browser,
                               List<String> origins,
                               Governance governance,
                               Audit audit,
                               Approval approval,
                               Aliases aliases,
                               Redaction redaction) {

    public McpProjectConfig {
        origins = origins == null ? List.of() : List.copyOf(origins);
        aliases = aliases == null ? new Aliases(List.of(), Map.of()) : aliases;
        redaction = redaction == null ? new Redaction(List.of()) : redaction;
    }

    /** 当前配置 schema。 */
    public static final int CURRENT_SCHEMA = 1;
    /** 框架内置模板中等待替换的版本占位符。 */
    public static final String VERSION_PLACEHOLDER = "${PW_MCP_VERSION}";
    /** 框架内置模板中等待替换的校验值占位符。 */
    public static final String CHECKSUM_PLACEHOLDER = "sha256:REPLACE_WITH_ARCHIVE_SHA256";
    /** 框架内置模板中等待替换的主体占位符。 */
    public static final String PRINCIPAL_PLACEHOLDER = "REPLACE_WITH_YOUR_ID";

    private static final Pattern ALIAS_VALUE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}");
    private static final Pattern HOST_SUFFIX = Pattern.compile("[A-Za-z0-9][A-Za-z0-9.-]{0,253}");
    private static final Pattern ORIGIN_VALUE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/-]{0,253}");

    /** 审批档位的唯一已实现取值。 */
    public static final String DEFAULT_APPROVAL_MODE = "ide-runtime";
    /** 可以要求审批的动作类；拼错必须立即失败，否则等于静默把审批关掉。 */
    public static final java.util.Set<String> APPROVAL_CLASSES = java.util.Set.of("read", "write");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 浏览器工具开关；true 时由 launcher 装配框架封装的浏览器宿主。 */
    public record Browser(boolean enabled) {
    }

    /** 治理主体；仅作为 IDE 运行时契约，不是后端安全边界。 */
    public record Governance(String principal) {
    }

    /** 审计目录（相对业务仓库根）。 */
    public record Audit(String dir) {
    }

    /** 审批目录与模式（相对业务仓库根）。 */
    public record Approval(String dir, List<String> requiredFor, String mode) {
        public Approval {
            requiredFor = requiredFor == null ? List.of() : List.copyOf(requiredFor);
        }
    }

    /** 环境/用户别名白名单；只放非秘密别名，不放 URL、口令、客户号。 */
    public record Aliases(List<String> envProfiles, Map<String, List<String>> usersByEnv) {
        public Aliases {
            envProfiles = envProfiles == null ? List.of() : List.copyOf(envProfiles);
            Map<String, List<String>> normalized = new LinkedHashMap<>();
            if (usersByEnv != null) {
                usersByEnv.forEach((env, users) -> normalized.put(env,
                        users == null ? List.of() : List.copyOf(users)));
            }
            usersByEnv = Collections.unmodifiableMap(normalized);
        }
    }

    /** 需要在 MCP 出参中遮蔽的内部域名后缀；不得写入框架代码常量。 */
    public record Redaction(List<String> internalHostSuffixes) {
        public Redaction {
            internalHostSuffixes = internalHostSuffixes == null
                    ? List.of() : List.copyOf(internalHostSuffixes);
        }
    }

    /** 从内置模板默认值构造配置。 */
    public static McpProjectConfig template(String version, String checksum) {
        return new McpProjectConfig(CURRENT_SCHEMA, McpVersion.validate(version), checksum,
                new Browser(false), List.of("codegen"), new Governance(PRINCIPAL_PLACEHOLDER),
                new Audit("audit"), new Approval("approvals", List.of("write"), "ide-runtime"),
                new Aliases(List.of(), Map.of()), new Redaction(List.of()));
    }

    /** 读取并归一化配置。 */
    public static McpProjectConfig parse(Path file) throws IOException {
        JsonNode node = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        if (node == null || !node.isObject()) {
            throw McpDistributionException.input("config must be a JSON object: " + file);
        }
        ObjectNode object = (ObjectNode) node;
        //  缺省仍按当前版本兼容旧文件；一旦显式给出就必须经 McpJsonInts 无损解析为当前版本。
        JsonNode schemaNode = object.get("schemaVersion");
        Integer schema = schemaNode == null ? Integer.valueOf(CURRENT_SCHEMA) : McpJsonInts.of(schemaNode);
        if (schema == null || schema != CURRENT_SCHEMA) {
            throw McpDistributionException.input("unsupported config schemaVersion: "
                    + (schemaNode == null ? "null" : schemaNode.asText()) + " in " + file
                    + "; this build understands " + CURRENT_SCHEMA);
        }
        String version = McpVersion.validate(object.path("version").asText());
        String checksum = object.path("checksum").asText("");
        JsonNode browserNode = object.get("browser");
        boolean enabled = browserNode != null && browserNode.isObject()
                && browserNode.path("enabled").asBoolean(false);
        List<String> origins = new ArrayList<>();
        JsonNode originsNode = object.get("origins");
        if (originsNode != null && originsNode.isArray()) {
            originsNode.forEach(item -> origins.add(validateOrigin(item.asText())));
        }
        JsonNode governance = object.get("governance");
        JsonNode audit = object.get("audit");
        JsonNode approval = object.get("approval");
        List<String> requiredFor = new ArrayList<>();
        JsonNode requiredNode = approval == null ? null : approval.get("requiredFor");
        if (requiredNode != null && requiredNode.isArray()) {
            requiredNode.forEach(item -> requiredFor.add(validateApprovalClass(item.asText())));
        }
        String approvalMode = approval == null
                ? DEFAULT_APPROVAL_MODE : validateApprovalMode(approval.path("mode").asText(DEFAULT_APPROVAL_MODE));
        JsonNode aliasesNode = object.get("aliases");
        List<String> envProfiles = readValues(aliasesNode == null ? null : aliasesNode.get("envProfiles"),
                "aliases.envProfiles", ALIAS_VALUE);
        Map<String, List<String>> usersByEnv = new LinkedHashMap<>();
        JsonNode usersNode = aliasesNode == null ? null : aliasesNode.get("usersByEnv");
        if (usersNode != null && usersNode.isObject()) {
            usersNode.fields().forEachRemaining(entry -> {
                String env = validateValue("aliases.usersByEnv key", entry.getKey(), ALIAS_VALUE);
                usersByEnv.put(env, readValues(entry.getValue(),
                        "aliases.usersByEnv." + env, ALIAS_VALUE));
            });
        }
        JsonNode redactionNode = object.get("redaction");
        List<String> internalHostSuffixes = readValues(
                redactionNode == null ? null : redactionNode.get("internalHostSuffixes"),
                "redaction.internalHostSuffixes", HOST_SUFFIX);
        return new McpProjectConfig(schema, version, checksum.trim(), new Browser(enabled),
                List.copyOf(origins),
                new Governance(governance == null ? "" : governance.path("principal").asText("")),
                new Audit(audit == null ? "audit" : audit.path("dir").asText("audit")),
                new Approval(approval == null ? "approvals"
                                : approval.path("dir").asText("approvals"),
                        List.copyOf(requiredFor),
                        approvalMode),
                new Aliases(envProfiles, usersByEnv), new Redaction(internalHostSuffixes));
    }

    private static List<String> readValues(JsonNode node, String field, Pattern pattern) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> values.add(validateValue(field, item.asText(), pattern)));
        }
        return List.copyOf(values);
    }

    private static String validateValue(String field, String value, Pattern pattern) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty() || !pattern.matcher(trimmed).matches()
                || trimmed.contains("://") || SensitiveDataSanitizer.looksSensitiveByValue(trimmed)) {
            throw McpDistributionException.input("config." + field + " contains an invalid or non-alias value: " + field);
        }
        return trimmed;
    }

    /** 来源白名单只接受显式主机或别名：通配符与空白一律拒绝，避免"看起来配了"其实是全开。 */
    private static String validateOrigin(String value) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty() || trimmed.contains("*") || !ORIGIN_VALUE.matcher(trimmed).matches()) {
            throw McpDistributionException.input("config.origins accepts explicit hosts or aliases only, got: '"
                    + trimmed + "' (wildcards are not allowed)");
        }
        return trimmed;
    }

    /** 审批动作类只接受 read/write；拼错的类名不会被任何代码读到，等于免审批。 */
    private static String validateApprovalClass(String value) {
        String trimmed = value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT);
        if (!APPROVAL_CLASSES.contains(trimmed)) {
            throw McpDistributionException.input("config.approval.requiredFor accepts only "
                    + APPROVAL_CLASSES + ", got: '" + value + "'");
        }
        return trimmed;
    }

    /** 审批档位只接受已实现的取值；写一个没有实现的名字等于静默退回默认档。 */
    private static String validateApprovalMode(String value) {
        String trimmed = value == null ? "" : value.trim();
        if (!DEFAULT_APPROVAL_MODE.equals(trimmed)) {
            throw McpDistributionException.input("config.approval.mode accepts only '"
                    + DEFAULT_APPROVAL_MODE + "' (out-of-band signing is not implemented), got: '" + value + "'");
        }
        return trimmed;
    }

    /** 写入配置；目录不存在时创建。 */
    public void write(Path file) throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("schemaVersion", schemaVersion);
        root.put("version", version);
        root.put("checksum", checksum);
        ObjectNode browserNode = root.putObject("browser");
        browserNode.put("enabled", browser.enabled);
        var originsNode = root.putArray("origins");
        origins.forEach(originsNode::add);
        ObjectNode governanceNode = root.putObject("governance");
        governanceNode.put("principal", governance.principal);
        ObjectNode auditNode = root.putObject("audit");
        auditNode.put("dir", audit.dir);
        ObjectNode approvalNode = root.putObject("approval");
        approvalNode.put("dir", approval.dir);
        var requiredNode = approvalNode.putArray("requiredFor");
        approval.requiredFor.forEach(requiredNode::add);
        approvalNode.put("mode", approval.mode);
        ObjectNode aliasesNode = root.putObject("aliases");
        var envNode = aliasesNode.putArray("envProfiles");
        aliases.envProfiles().forEach(envNode::add);
        ObjectNode usersNode = aliasesNode.putObject("usersByEnv");
        aliases.usersByEnv().forEach((env, users) -> {
            var userNode = usersNode.putArray(env);
            users.forEach(userNode::add);
        });
        ObjectNode redactionNode = root.putObject("redaction");
        var hostNode = redactionNode.putArray("internalHostSuffixes");
        redaction.internalHostSuffixes().forEach(hostNode::add);
        McpFiles.atomicWrite(file,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
    }

    /**
     * 只覆盖已校验的版本与校验值，原样保留配置里的扩展字段。
     *
     * <p>parse 只识别当前 schema 的字段；直接 write 会把未知字段当成噪声删掉。
     * 业务仓的扩展键可能仍被其他工具读取，setup 升级版本时无权静默丢弃。</p>
     */
    public static void writeVersionAndChecksum(Path file, McpProjectConfig desired) throws IOException {
        JsonNode parsed = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        if (parsed == null || !parsed.isObject()) {
            throw McpDistributionException.input("config must be a JSON object: " + file);
        }
        ObjectNode root = (ObjectNode) parsed;
        root.put("version", desired.version());
        root.put("checksum", desired.checksum());
        McpFiles.atomicWrite(file,
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
    }

    /** 返回替换版本与校验值后的副本。 */
    public McpProjectConfig withVersion(String newVersion, String newChecksum) {
        return new McpProjectConfig(schemaVersion, McpVersion.validate(newVersion), newChecksum,
                browser, origins, governance, audit, approval, aliases, redaction);
    }

    /** 校验值是否为空或仍是模板占位符。 */
    public boolean hasChecksum() {
        return !checksum.isBlank() && !CHECKSUM_PLACEHOLDER.equals(checksum);
    }

    /** 主体是否仍是模板占位符。 */
    public boolean hasPrincipal() {
        return !governance.principal.isBlank() && !PRINCIPAL_PLACEHOLDER.equals(governance.principal);
    }

    /**
     * 逐字段列出与另一份配置的差异（不含 version / checksum）。
     *
     * <p>重置配置是会丢掉运维设置的破坏性动作，调用方必须能把"到底改了什么"说出来，
     * 而不是只打印一句 "config ready"。</p>
     */
    public List<String> differingFields(McpProjectConfig other) {
        List<String> fields = new ArrayList<>();
        if (other == null) {
            return List.of("*");
        }
        if (schemaVersion != other.schemaVersion) {
            fields.add("schemaVersion");
        }
        if (browser.enabled != other.browser.enabled) {
            fields.add("browser.enabled");
        }
        if (!origins.equals(other.origins)) {
            fields.add("origins");
        }
        if (!Objects.equals(governance.principal, other.governance.principal)) {
            fields.add("governance.principal");
        }
        if (!Objects.equals(audit.dir, other.audit.dir)) {
            fields.add("audit.dir");
        }
        if (!approval.equals(other.approval)) {
            fields.add("approval");
        }
        if (!aliases.equals(other.aliases)) {
            fields.add("aliases");
        }
        if (!redaction.equals(other.redaction)) {
            fields.add("redaction");
        }
        return fields;
    }

    /** 保留运维主体，其余字段取模板值：重置不该顺手把签核身份也改回占位符。 */
    public McpProjectConfig withPrincipalOf(McpProjectConfig existing) {
        if (existing == null || !existing.hasPrincipal() || governance.principal.equals(existing.governance.principal)) {
            return this;
        }
        return new McpProjectConfig(schemaVersion, version, checksum, browser, origins,
                existing.governance, audit, approval, aliases, redaction);
    }
}
