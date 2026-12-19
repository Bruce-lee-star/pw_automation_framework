package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * MCP 桥的<b>服务端配置</b>：集中承载启动进程提供的白名单，客户端不得注入。
 *
 * <p>为什么不能由 IDE client 传 {@code origins}：{@code SkeletonCli check --origin} 是
 * 确定性基线翻译器的取值域白名单（批准裁决的一部分）。若交给第三方模型驱动的 client 任意指定，
 * 等于让被校验方自己定义校验基准，统一门禁形同虚设。因此该值只从启动进程的系统属性
 * {@code -Dpw.mcp.approved.origins=...} 或环境变量 {@code PW_MCP_APPROVED_ORIGINS} 读取，
 * <b>未配置即 fail-closed</b>（check 工具拒绝执行，而不是放空跑）。</p>
 *
 * <p>刻意不提供 {@code exposeImpact} 之类开关：{@code impact} 允许 {@code --sources} 扫描任意
 * 目录并把源码命中行原文回传，暴露给 IDE client 等于开出「任意文件读 + 内容出域」通道；
 * 该能力保留在本地 CLI，不进协议面（见 {@link McpToolCatalog}）。</p>
 */
public final class McpConfig {

    /** 仓库侧默认审计文件名：CLI、doctor 与治理配置共用。 */
    public static final String DEFAULT_AUDIT_FILE_NAME = "mcp-audit.jsonl";

    /** 已批准来源（逗号分隔）；优先于环境变量。 */
    public static final String ORIGINS_PROPERTY = "pw.mcp.approved.origins";
    /**
     * 启动器已翻译过项目配置的标记：设置后 {@link #ORIGINS_PROPERTY} 为空即代表显式清空，
     * 不再回退环境变量，避免空 origins 意外继承更宽的进程级白名单。
     */
    public static final String ORIGINS_EXPLICIT_PROPERTY = "pw.mcp.origins.explicit";
    /** 已批准来源的环境变量形态（CI / IDE MCP 配置里更方便）。 */
    public static final String ORIGINS_ENV = "PW_MCP_APPROVED_ORIGINS";
    /** 非秘密环境别名（逗号分隔）。 */
    public static final String ENV_PROFILES_PROPERTY = "pw.mcp.aliases.envProfiles";
    /** 非秘密环境别名的环境变量形态。 */
    public static final String ENV_PROFILES_ENV = "PW_MCP_ALIASES_ENV_PROFILES";
    /** 用户别名映射：{@code env=user1|user2,env2=user3}。 */
    public static final String USER_ALIASES_PROPERTY = "pw.mcp.aliases.usersByEnv";
    /** 用户别名映射的环境变量形态。 */
    public static final String USER_ALIASES_ENV = "PW_MCP_ALIASES_USERS_BY_ENV";
    /** 需要遮蔽的内部域名后缀（逗号分隔）。 */
    public static final String INTERNAL_HOST_SUFFIXES_PROPERTY = "pw.mcp.redaction.internalHostSuffixes";
    /** 内部域名后缀的环境变量形态。 */
    public static final String INTERNAL_HOST_SUFFIXES_ENV = "PW_MCP_REDACTION_INTERNAL_HOST_SUFFIXES";
    /** 允许的出站 scheme（逗号分隔）；默认仅 http/https。 */
    public static final String OUTBOUND_SCHEMES_PROPERTY = "pw.mcp.outbound.schemes";
    /** 允许的出站 scheme 环境变量形态。 */
    public static final String OUTBOUND_SCHEMES_ENV = "PW_MCP_OUTBOUND_SCHEMES";
    /** 显式开启 file 后允许的本地 fixture 根（逗号分隔的 URI 路径前缀）。 */
    public static final String OUTBOUND_FILE_ROOTS_PROPERTY = "pw.mcp.outbound.fileRoots";
    /** 本地 fixture 根的环境变量形态。 */
    public static final String OUTBOUND_FILE_ROOTS_ENV = "PW_MCP_OUTBOUND_FILE_ROOTS";
    /**
     * 仅用于本机测试进程：显式放行回环目标（localhost / 127.0.0.1 / ::1）。
     *
     * <p>生产默认关闭。它只放宽回环，不放行任意 IP 字面量或内部域名；file 目标仍需显式配置
     * scheme 与 fixture 根。不要把该属性写进生产 MCP 启动配置。</p>
     */
    public static final String OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY = "pw.mcp.outbound.testAllowLoopback";
    /**
     * 是否允许本地解析失败的目标交给企业代理/受控 DNS 继续处理。
     *
     * <p>默认关闭（fail-closed）：解析不出来就拒绝，不能把“查不到”等同于“可信任”。只有明确
     * 由企业代理统一解析并已把该属性纳入受信任启动配置时才允许打开；不接受客户端参数注入。</p>
     */
    public static final String OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY = "pw.mcp.outbound.allowUnresolvedHost";
    /** 解析失败放行的环境变量形态。 */
    public static final String OUTBOUND_ALLOW_UNRESOLVED_HOST_ENV = "PW_MCP_OUTBOUND_ALLOW_UNRESOLVED_HOST";
    /**
     * 治理快照读不出时的救急开关：把坏文件改名留证，按首次启动重建。
     *
     * <p>默认关闭（fail-closed）：快照读不出就拒绝启动，防止"删掉快照"被当成首次启动。
     * 只有在人工确认快照是被误改/截断、且审计链本身仍可信时才临时打开。</p>
     */
    public static final String GOVERNANCE_ACCEPT_NEW_STATE_PROPERTY = "pw.mcp.governance.acceptNewState";

    private McpConfig() {
    }

    /** 已批准来源列表（去空白、去重、保序）；未配置返回空列表。 */
    public static List<String> approvedOrigins() {
        String raw = originsRaw();
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> origins = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                origins.add(trimmed);
            }
        }
        return List.copyOf(origins);
    }

    /** 有效来源：{@code config} / {@code property} / {@code environment} / {@code none}。 */
    public static String originsSource() {
        if (System.getProperty(ORIGINS_EXPLICIT_PROPERTY) != null) {
            return "config";
        }
        String raw = System.getProperty(ORIGINS_PROPERTY);
        if (raw != null && !raw.isBlank()) {
            return "property";
        }
        raw = System.getenv(ORIGINS_ENV);
        return raw == null || raw.isBlank() ? "none" : "environment";
    }

    private static String originsRaw() {
        if (System.getProperty(ORIGINS_EXPLICIT_PROPERTY) != null) {
            //  启动器明确翻译过配置：空串是"清空"语义，不再继承环境变量。
            return System.getProperty(ORIGINS_PROPERTY);
        }
        String raw = System.getProperty(ORIGINS_PROPERTY);
        return raw == null || raw.isBlank() ? System.getenv(ORIGINS_ENV) : raw;
    }

    /** {@code SkeletonCli --origin} 的实参形态；空配置返回空串（调用方须先判空并拒绝）。 */
    public static String originsArgument() {
        return String.join(",", approvedOrigins());
    }

    /** 非秘密环境别名列表；未配置返回空列表。 */
    public static List<String> envProfileAliases() {
        return csv(property(ENV_PROFILES_PROPERTY, ENV_PROFILES_ENV));
    }

    /** 所有已配置用户的非秘密别名；未配置返回空集合。 */
    public static Set<String> userAliases() {
        String raw = property(USER_ALIASES_PROPERTY, USER_ALIASES_ENV);
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> users = new LinkedHashSet<>();
        for (String entry : raw.split(",")) {
            int equals = entry.indexOf('=');
            if (equals <= 0 || equals >= entry.length() - 1) {
                continue;
            }
            for (String user : entry.substring(equals + 1).split("\\|")) {
                String trimmed = user.trim();
                if (!trimmed.isEmpty()) {
                    users.add(trimmed);
                }
            }
        }
        return Set.copyOf(users);
    }

    /** 内部域名后缀列表；未配置返回空列表。 */
    public static List<String> internalHostSuffixes() {
        return csv(property(INTERNAL_HOST_SUFFIXES_PROPERTY, INTERNAL_HOST_SUFFIXES_ENV));
    }

    /**
     * host 与内部后缀的唯一匹配口径：大小写无关，忽略根点（{@code foo.internal.corp.}），
     * 且只认完整标签边界，避免 {@code notinternal.corp} 被误判。
     */
    public static boolean hostMatchesSuffix(String host, String suffix) {
        String normalizedHost = normalizeHost(host);
        String normalizedSuffix = normalizeHost(suffix);
        return !normalizedHost.isEmpty() && !normalizedSuffix.isEmpty()
                && (normalizedHost.equals(normalizedSuffix)
                    || normalizedHost.endsWith("." + normalizedSuffix));
    }

    private static String normalizeHost(String value) {
        if (value == null) {
            return "";
        }
        String host = value.trim().toLowerCase(Locale.ROOT);
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        return host;
    }

    /** 允许的出站 scheme；未配置时 fail-closed 为 http/https。 */
    public static List<String> outboundSchemes() {
        List<String> configured = csv(property(OUTBOUND_SCHEMES_PROPERTY, OUTBOUND_SCHEMES_ENV));
        return configured.isEmpty() ? List.of("http", "https") : configured;
    }

    /** 本地 file fixture 根；未配置返回空列表，file scheme 因此不可用。 */
    public static List<String> outboundFileRoots() {
        return csv(property(OUTBOUND_FILE_ROOTS_PROPERTY, OUTBOUND_FILE_ROOTS_ENV));
    }

    /** 测试进程专用的回环放行开关；默认关闭，生产 MCP 配置不得设置。 */
    public static boolean outboundTestAllowLoopback() {
        return Boolean.parseBoolean(System.getProperty(OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, "false"));
    }

    /**
     * 进程开关与外部配置（IDE args / 启动脚本）合并后的回环放行状态。
     *
     * <p>两个 doctor 必须共用这一口径：只看其中一处会出现“一个说开、一个说关”。</p>
     */
    public static boolean outboundTestAllowLoopback(Map<String, String> configuredProperties) {
        return outboundTestAllowLoopback() || (configuredProperties != null
                && Boolean.parseBoolean(configuredProperties.getOrDefault(
                        OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, "false")));
    }

    /** 是否把本地解析失败的目标交给企业代理；默认关闭，fail-closed。 */
    public static boolean outboundAllowUnresolvedHost() {
        return Boolean.parseBoolean(property(OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY,
                OUTBOUND_ALLOW_UNRESOLVED_HOST_ENV));
    }

    /** 治理快照读不出时是否允许"改名留证 + 重建"；默认关闭，只给人工救急用。 */
    public static boolean governanceAcceptNewState() {
        return Boolean.parseBoolean(System.getProperty(GOVERNANCE_ACCEPT_NEW_STATE_PROPERTY, "false"));
    }

    private static String property(String systemKey, String envKey) {
        String raw = System.getProperty(systemKey);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(envKey);
        }
        return raw;
    }

    private static List<String> csv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> values = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                values.add(trimmed);
            }
        }
        return List.copyOf(values);
    }
}
