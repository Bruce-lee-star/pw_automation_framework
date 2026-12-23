package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 只托管 VS Code {@code servers}（兼容旧 {@code mcpServers}）里的 pw 段，不碰其他 server。 */
public final class McpIdeConfigEditor {

    /** 托管的 server key。 */
    public static final String SERVER_KEY = "pw";
    /** VS Code {@code .vscode/mcp.json} 的容器键。 */
    public static final String SERVERS_KEY = "servers";
    /** Cursor / Claude Desktop 等使用的容器键，读到就沿用，避免同一文件出现两套容器。 */
    public static final String LEGACY_SERVERS_KEY = "mcpServers";
    /** 便携入口命令：依赖 PATH 上有 pw-mcp；仅在 --portable 时使用。 */
    public static final String PORTABLE_COMMAND = "pw-mcp";
    /** 历史常量，等价于 {@link #PORTABLE_COMMAND}。 */
    public static final String COMMAND = PORTABLE_COMMAND;
    /** VS Code 工作区变量形态，同样视为稳定入口。 */
    public static final String WORKSPACE_PREFIX = "${workspaceFolder}/";
    /** VS Code 预定义变量 {@code ${userHome}}：换人、换机器都不用改配置。 */
    public static final String USER_HOME_PREFIX = "${userHome}/";
    /** 状态目录迁移前的相对配置路径；init 可将指向它的稳定入口无损迁到当前配置。 */
    public static final String LEGACY_CONFIG_RELATIVE = ".pw-mcp/config.json";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String BACKUP_PREFIX = ".pw-mcp.bak.";

    private McpIdeConfigEditor() {
    }

    /** 合并结果：changed 表示是否发生写入，detail 给出人可读说明。 */
    public record MergeResult(boolean changed, String detail) {
    }

    /**
     * IDE 入口命令：shim 落在用户目录时写 {@code ${userHome}/.pw/mcp/bin/pw-mcp.cmd}。
     *
     * <p>VS Code 会展开 {@code ${userHome}}，所以这份配置不再绑死某个盘符或用户名——
     * 同一条配置换人、换机器都能用，也不要求 {@code pw-mcp} 出现在 PATH 上。
     * 只有把 {@code PW_HOME} 指到用户目录之外时才退回绝对路径，那种情况没有变量可用。</p>
     */
    public static String defaultShimCommand() {
        McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
        Path shim = (java.io.File.separatorChar == '\\' ? paths.shimWindows() : paths.shimPosix())
                .toAbsolutePath().normalize();
        Path home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        if (shim.startsWith(home)) {
            return USER_HOME_PREFIX + home.relativize(shim).toString().replace('\\', '/');
        }
        return shim.toString();
    }

    /** 合并或新增 pw 段；configPath 指向用户的 MCP 配置文件（通常为绝对路径）。 */
    public static MergeResult merge(Path mcpJson, String configRelative, boolean force) throws IOException {
        return merge(mcpJson, configRelative, force, false);
    }

    /** 合并或新增 pw 段；portable=true 时写 {@code pw-mcp}，否则写本机 shim 绝对路径。 */
    public static MergeResult merge(Path mcpJson, String configRelative, boolean force, boolean portable)
            throws IOException {
        return merge(mcpJson, configRelative, force, portable, List.of());
    }

    /**
     * 合并或新增 pw 段，并允许把指向 {@code upgradeFromRelatives} 的稳定入口无损迁移到当前配置。
     *
     * <p>与 {@code init} 的只读预检使用同一份迁移清单，避免"预检说稳定、合并却要求 --force"。</p>
     */
    public static MergeResult merge(Path mcpJson, String configRelative, boolean force, boolean portable,
                                    List<String> upgradeFromRelatives) throws IOException {
        return mergeServer(mcpJson, SERVER_KEY, configRelative, force, portable, upgradeFromRelatives);
    }

    /**
     * 只读预检：已有托管 server 不是稳定入口且未给 {@code --force} 时拒绝。
     *
     * <p>写配置、写定义等副作用必须发生在预检之后，失败时才不会留下半更新状态。</p>
     */
    public static void rejectNonStableServer(Path mcpJson, String serverKey, String configRelative,
                                             boolean force) throws IOException {
        if (force || !Files.isRegularFile(mcpJson)) {
            return;
        }
        JsonNode node = MAPPER.readTree(Files.readString(mcpJson, StandardCharsets.UTF_8));
        if (node == null || !node.isObject()) {
            throw McpDistributionException.input(
                    "mcp.json top level must be a JSON object: " + mcpJson.toAbsolutePath().normalize());
        }
        ObjectNode root = (ObjectNode) node;
        JsonNode existing = serverOf(root, serverKey);
        if (existing != null && !isStable(existing, configRelative)) {
            throw McpDistributionException.conflict(serversKey(root) + "." + serverKey
                    + " is not the stable entry; --force is required to replace it: "
                    + mcpJson.toAbsolutePath().normalize());
        }
    }

    /** 把一组现成的 server 定义合入客户端配置；保留原文件的其它字段与 server 容器。 */
    public static void mergeDefinitions(Path mcpJson, ObjectNode definitions) throws IOException {
        if (definitions == null || !definitions.isObject()) {
            throw McpDistributionException.input("client definitions must be a JSON object");
        }
        McpLocks.withLock(McpDistributionPaths.defaultPaths().lockFile(), () -> {
            Path target = mcpJson.toAbsolutePath().normalize();
            ObjectNode root;
            if (Files.notExists(target)) {
                root = MAPPER.createObjectNode();
            } else {
                JsonNode parsed = MAPPER.readTree(Files.readString(target, StandardCharsets.UTF_8));
                if (parsed == null || !parsed.isObject()) {
                    throw McpDistributionException.input("mcp.json top level must be a JSON object: " + target);
                }
                root = (ObjectNode) parsed;
            }
            ObjectNode servers = servers(root);
            definitions.fields().forEachRemaining(entry -> servers.set(entry.getKey(), entry.getValue()));
            if (Files.exists(target)) {
                createNumberedBackup(target);
            }
            McpFiles.atomicWrite(target,
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
            return null;
        });
    }

    /** 合并或新增任意托管的 server 段（如 {@code pw-browser}）；其它 server 一律不动。 */
    public static MergeResult mergeServer(Path mcpJson, String serverKey, String configRelative,
                                          boolean force, boolean portable) throws IOException {
        return mergeServer(mcpJson, serverKey, configRelative, force, portable, List.of());
    }

    private static MergeResult mergeServer(Path mcpJson, String serverKey, String configRelative,
                                           boolean force, boolean portable, List<String> upgradeFromRelatives)
            throws IOException {
        return McpLocks.withLock(McpDistributionPaths.defaultPaths().lockFile(),
                () -> mergeInternal(mcpJson, serverKey, configRelative, force, portable, upgradeFromRelatives));
    }

    private static MergeResult mergeInternal(Path mcpJson, String serverKey, String configRelative,
                                             boolean force, boolean portable, List<String> upgradeFromRelatives)
            throws IOException {
        // The config lives in the per-repo state home now, so an absolute path is the normal case;
        // only traversal is rejected, to keep the entry from pointing anywhere outside the state home.
        if (configRelative == null || configRelative.isBlank() || configRelative.contains("..")) {
            throw McpDistributionException.usage("--config must be a path to the MCP config file: " + configRelative);
        }
        Path target = mcpJson.toAbsolutePath().normalize();
        ObjectNode root;
        if (Files.notExists(target)) {
            root = MAPPER.createObjectNode();
        } else {
            JsonNode parsed = MAPPER.readTree(Files.readString(target, StandardCharsets.UTF_8));
            if (parsed == null || !parsed.isObject()) {
                throw McpDistributionException.input("mcp.json top level must be a JSON object: " + target);
            }
            root = (ObjectNode) parsed;
        }

        ObjectNode servers = servers(root);
        String key = serversKey(root);
        JsonNode existing = servers.get(serverKey);
        boolean stable = existing != null && isStable(existing, configRelative);
        boolean legacyStable = existing != null && upgradeFromRelatives.stream()
                .anyMatch(relative -> isStable(existing, relative)
                        || isStable(existing, WORKSPACE_PREFIX + relative));
        if (stable && !needsPortableUpgrade(existing, portable)) {
            return new MergeResult(false, "stable entry already in use, nothing to change");
        }
        if (existing != null && !stable && !legacyStable && !force) {
            throw McpDistributionException.conflict(
                    key + "." + serverKey + " is not the stable entry; --force is required to replace it: " + target);
        }
        if (Files.exists(target)) {
            createNumberedBackup(target);
        }
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("command", portable ? PORTABLE_COMMAND : defaultShimCommand());
        ArrayNode args = entry.putArray("args");
        args.add("serve");
        args.add("--config");
        args.add(configRelative);
        servers.set(serverKey, entry);
        McpFiles.atomicWrite(target, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
        return new MergeResult(true, existing == null ? "added " + key + "." + serverKey
                : "replaced " + key + "." + serverKey + " and backed up the previous file");
    }

    /** 每次改写都留一份递增编号的备份，避免固定备份名被后一次改写覆盖。 */
    private static void createNumberedBackup(Path target) throws IOException {
        Path fileNamePath = target.getFileName();
        if (fileNamePath == null) {
            throw new IOException("cannot back up a path without a file name: " + target);
        }
        String fileName = fileNamePath.toString();
        int sequence = 1;
        Path backup = target.resolveSibling(fileName + BACKUP_PREFIX + sequence);
        while (Files.exists(backup)) {
            backup = target.resolveSibling(fileName + BACKUP_PREFIX + (++sequence));
        }
        Files.copy(target, backup);
    }

    /** 判断现有 server 是否已经指向稳定入口（变量形态、便携形态、本机 shim 路径都算）。 */
    public static boolean isStable(JsonNode server, String configRelative) {
        if (server == null || !server.isObject()) {
            return false;
        }
        if (!isShimCommand(server.path("command").asText())) {
            return false;
        }
        List<String> args = new ArrayList<>();
        JsonNode node = server.get("args");
        if (node != null && node.isArray()) {
            node.forEach(item -> args.add(item.asText()));
        }
        //  前缀契约：{@code serve --config <本仓配置>} 之后允许用户追加自己的参数
        //  （如 {@code -Dpw.mcp.governance.auditFile=...}）。要求整体相等会把"加了合法参数"判成
        //  非稳定入口，逼用户用 --force——而 --force 会把手改的其余内容一起覆盖掉。
        if (args.size() < 3 || !"serve".equals(args.get(0)) || !"--config".equals(args.get(1))) {
            return false;
        }
        String target = args.get(2);
        return configRelative.equals(target) || (WORKSPACE_PREFIX + configRelative).equals(target);
    }

    /**
     * 是否需要把入口升级成当前期望形态：旧版本写入的绝对路径（能启动但不可移植）
     * 属于这一类，直接重写并备份，不必让使用者再加 {@code --force}。
     * 非框架启动器（用户自定义包装）不会被自动替换。
     *
     * <p>非便携形态的"期望值"必须取自 {@link #defaultShimCommand()}：shim 落在用户目录下时它是
     * {@code ${userHome}/...}，{@code PW_HOME} 指到用户目录之外时它就是绝对路径。只判
     * {@code ${userHome}/} 前缀会把"本来就该是这个绝对路径"的配置判成待升级，于是每跑一次
     * {@code pw mcp setup} 都重写 mcp.json 并新增一个 {@code .pw-mcp.bak.N}，幂等性彻底失效。</p>
     */
    private static boolean needsPortableUpgrade(JsonNode existing, boolean portable) {
        String command = existing.path("command").asText("").trim();
        if (!isShimCommand(command)) {
            return false;
        }
        if (portable) {
            return !PORTABLE_COMMAND.equals(command);
        }
        String normalized = command.replace('\\', '/');
        if (normalized.startsWith(USER_HOME_PREFIX)
                || normalized.equals(defaultShimCommand().replace('\\', '/'))) {
            return false;
        }
        return true;
    }

    /**
     * 是否指向框架的启动器：{@code pw-mcp}、{@code ${userHome}/.../pw-mcp[.cmd]}、
     * 以及历史生成的绝对路径都算——这样升级时旧配置不会因为形态变化被判成"非稳定入口"
     * 而要求 {@code --force}。
     */
    private static boolean isShimCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String normalized = command.trim().replace('\\', '/');
        return normalized.equals(PORTABLE_COMMAND)
                || normalized.endsWith("/pw-mcp")
                || normalized.endsWith("/pw-mcp.cmd");
    }

    /** 选出要读写的 server 容器键：已有 {@code servers}（VS Code）优先，其次 {@code mcpServers}。 */
    public static String serversKey(ObjectNode root) {
        //  has() 而不是 hasNonNull()：显式 null 也是"这个容器存在但畸形"，必须交给 servers() 报错；
        //  用 hasNonNull() 会把它当成键缺失，再 putObject 一个新容器把现场盖掉。
        if (root.has(SERVERS_KEY)) {
            return SERVERS_KEY;
        }
        return root.has(LEGACY_SERVERS_KEY) ? LEGACY_SERVERS_KEY : SERVERS_KEY;
    }

    /**
     * 读取某个 server 段；两种容器键都能命中，供 doctor / init 复用。
     *
     * <p>键缺失返回 {@code null}（首次新增）；容器已存在但不是 object 时抛 input，
     * 避免把"配置坏了"伪装成"还没有 pw 条目"。</p>
     */
    public static JsonNode serverOf(JsonNode root, String serverKey) {
        if (root == null || root.isNull()) {
            return null;
        }
        if (!root.isObject()) {
            throw McpDistributionException.input("mcp.json top level must be a JSON object");
        }
        ObjectNode object = (ObjectNode) root;
        String key = serversKey(object);
        if (!object.has(key)) {
            return null;
        }
        JsonNode servers = object.get(key);
        if (!servers.isObject()) {
            throw McpDistributionException.input(key + " must be a JSON object");
        }
        return servers.get(serverKey);
    }

    /** 取（必要时创建）server 容器；只有键真正缺失时才新建，显式 null/非 object 一律拒绝。 */
    private static ObjectNode servers(ObjectNode root) {
        String key = serversKey(root);
        JsonNode node = root.get(key);
        if (node == null) {
            return root.putObject(key);
        }
        if (!node.isObject()) {
            throw McpDistributionException.input(key + " must be a JSON object");
        }
        return (ObjectNode) node;
    }
}
