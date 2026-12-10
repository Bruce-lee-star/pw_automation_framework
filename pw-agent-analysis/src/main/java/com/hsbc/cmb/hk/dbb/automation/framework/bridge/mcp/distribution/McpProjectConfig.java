package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 业务仓库中的最小 MCP 配置；不放密钥、Token 或机器绝对路径。 */
public record McpProjectConfig(int schemaVersion,
                               String version,
                               String checksum,
                               Browser browser,
                               List<String> origins,
                               Governance governance,
                               Audit audit,
                               Approval approval) {

    public McpProjectConfig {
        origins = origins == null ? List.of() : List.copyOf(origins);
    }

    /** 当前配置 schema。 */
    public static final int CURRENT_SCHEMA = 1;
    /** 框架内置模板中等待替换的版本占位符。 */
    public static final String VERSION_PLACEHOLDER = "${PW_MCP_VERSION}";
    /** 框架内置模板中等待替换的校验值占位符。 */
    public static final String CHECKSUM_PLACEHOLDER = "sha256:REPLACE_WITH_ARCHIVE_SHA256";
    /** 框架内置模板中等待替换的主体占位符。 */
    public static final String PRINCIPAL_PLACEHOLDER = "REPLACE_WITH_YOUR_ID";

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

    /** 从内置模板默认值构造配置。 */
    public static McpProjectConfig template(String version, String checksum) {
        return new McpProjectConfig(CURRENT_SCHEMA, McpVersion.validate(version), checksum,
                new Browser(true), List.of("codegen"), new Governance(PRINCIPAL_PLACEHOLDER),
                new Audit(".pw/audit"), new Approval(".pw/approvals", List.of("write"), "ide-runtime"));
    }

    /** 读取并归一化配置。 */
    public static McpProjectConfig parse(Path file) throws IOException {
        JsonNode node = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        if (node == null || !node.isObject()) {
            throw McpDistributionException.input("config 必须是 JSON 对象：" + file);
        }
        ObjectNode object = (ObjectNode) node;
        int schema = object.path("schemaVersion").asInt(CURRENT_SCHEMA);
        if (schema != CURRENT_SCHEMA) {
            throw McpDistributionException.input("不支持的 config schemaVersion：" + schema);
        }
        String version = McpVersion.validate(object.path("version").asText());
        String checksum = object.path("checksum").asText("");
        JsonNode browserNode = object.get("browser");
        boolean enabled = browserNode == null || !browserNode.isObject()
                || browserNode.path("enabled").asBoolean(true);
        List<String> origins = new ArrayList<>();
        JsonNode originsNode = object.get("origins");
        if (originsNode != null && originsNode.isArray()) {
            originsNode.forEach(item -> origins.add(item.asText()));
        }
        JsonNode governance = object.get("governance");
        JsonNode audit = object.get("audit");
        JsonNode approval = object.get("approval");
        List<String> requiredFor = new ArrayList<>();
        JsonNode requiredNode = approval == null ? null : approval.get("requiredFor");
        if (requiredNode != null && requiredNode.isArray()) {
            requiredNode.forEach(item -> requiredFor.add(item.asText()));
        }
        return new McpProjectConfig(schema, version, checksum.trim(), new Browser(enabled),
                List.copyOf(origins),
                new Governance(governance == null ? "" : governance.path("principal").asText("")),
                new Audit(audit == null ? ".pw/audit" : audit.path("dir").asText(".pw/audit")),
                new Approval(approval == null ? ".pw/approvals"
                                : approval.path("dir").asText(".pw/approvals"),
                        List.copyOf(requiredFor),
                        approval == null ? "ide-runtime"
                                : approval.path("mode").asText("ide-runtime")));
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
        Path parent = file.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n",
                StandardCharsets.UTF_8);
    }

    /** 返回替换版本与校验值后的副本。 */
    public McpProjectConfig withVersion(String newVersion, String newChecksum) {
        return new McpProjectConfig(schemaVersion, McpVersion.validate(newVersion), newChecksum,
                browser, origins, governance, audit, approval);
    }

    /** 校验值是否为空或仍是模板占位符。 */
    public boolean hasChecksum() {
        return !checksum.isBlank() && !CHECKSUM_PLACEHOLDER.equals(checksum);
    }

    /** 主体是否仍是模板占位符。 */
    public boolean hasPrincipal() {
        return !governance.principal.isBlank() && !PRINCIPAL_PLACEHOLDER.equals(governance.principal);
    }
}
