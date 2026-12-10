package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/** 只托管 VS Code {@code mcpServers.pw}，不碰其他 MCP server。 */
public final class McpIdeConfigEditor {

    /** 托管的 server key。 */
    public static final String SERVER_KEY = "pw";
    /** 稳定入口命令。 */
    public static final String COMMAND = "pw-mcp";
    /** VS Code 工作区变量形态，同样视为稳定入口。 */
    public static final String WORKSPACE_PREFIX = "${workspaceFolder}/";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String BACKUP_SUFFIX = ".pw-mcp.bak";

    private McpIdeConfigEditor() {
    }

    /** 合并结果：changed 表示是否发生写入，detail 给出人可读说明。 */
    public record MergeResult(boolean changed, String detail) {
    }

    /** 合并或新增 pw 段；configRelative 必须是相对业务仓库的路径。 */
    public static MergeResult merge(Path mcpJson, String configRelative, boolean force) throws IOException {
        return McpLocks.withLock(McpDistributionPaths.defaultPaths().lockFile(),
                () -> mergeInternal(mcpJson, configRelative, force));
    }

    private static MergeResult mergeInternal(Path mcpJson, String configRelative, boolean force)
            throws IOException {
        if (configRelative == null || configRelative.isBlank()
                || Path.of(configRelative).isAbsolute() || configRelative.contains("..")) {
            throw McpDistributionException.usage("--config 必须是相对业务仓库的安全路径：" + configRelative);
        }
        Path target = mcpJson.toAbsolutePath().normalize();
        ObjectNode root;
        if (Files.notExists(target)) {
            root = MAPPER.createObjectNode();
        } else {
            JsonNode parsed = MAPPER.readTree(Files.readString(target, StandardCharsets.UTF_8));
            if (parsed == null || !parsed.isObject()) {
                throw McpDistributionException.input("mcp.json 顶层必须是 JSON 对象：" + target);
            }
            root = (ObjectNode) parsed;
        }

        ObjectNode servers = servers(root);
        JsonNode existing = servers.get(SERVER_KEY);
        if (existing != null && isStable(existing, configRelative)) {
            return new MergeResult(false, "已使用稳定入口，无需修改");
        }
        if (existing != null && !force) {
            throw McpDistributionException.conflict(
                    "mcpServers.pw 不是稳定入口，需 --force 才替换：" + target);
        }
        if (Files.exists(target)) {
            Path backup = target.resolveSibling(target.getFileName() + BACKUP_SUFFIX);
            Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING);
        }
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("command", COMMAND);
        ArrayNode args = entry.putArray("args");
        args.add("serve");
        args.add("--config");
        args.add(configRelative);
        servers.set(SERVER_KEY, entry);
        McpFiles.atomicWrite(target, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
        return new MergeResult(true, existing == null ? "已新增 mcpServers.pw"
                : "已替换 mcpServers.pw 并备份原配置");
    }

    /** 判断现有 server 是否已经指向稳定入口。 */
    public static boolean isStable(JsonNode server, String configRelative) {
        if (server == null || !server.isObject()
                || !COMMAND.equals(server.path("command").asText())) {
            return false;
        }
        List<String> args = new ArrayList<>();
        JsonNode node = server.get("args");
        if (node != null && node.isArray()) {
            node.forEach(item -> args.add(item.asText()));
        }
        return List.of("serve", "--config", configRelative).equals(args)
                || List.of("serve", "--config", WORKSPACE_PREFIX + configRelative).equals(args);
    }

    private static ObjectNode servers(ObjectNode root) {
        JsonNode node = root.get("mcpServers");
        if (node == null || node.isNull()) {
            return root.putObject("mcpServers");
        }
        if (!node.isObject()) {
            throw McpDistributionException.input("mcpServers 必须是 JSON 对象");
        }
        return (ObjectNode) node;
    }
}
