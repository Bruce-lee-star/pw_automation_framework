package com.hsbc.cmb.hk.dbb.automation.framework.report.config;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * pw-reports 配置——{@code pw.report.*} 属性，来源：系统属性 &gt; 环境变量 &gt; 默认值。
 *
 * <p>环境变量名 = 属性名大写、点换下划线（{@code pw.report.output} → {@code PW_REPORT_OUTPUT}）。
 *
 * <h2>配置面设计：只有 4 项需要决策</h2>
 * <p>本类刻意把配置面压到最小——<b>开关与参数不分离</b>（没有 {@code x.enabled} + {@code x.url}
 * 这种二连）。报告产物<b>不设体量上限</b>：console / 证据 / API 记录全部完整保留，
 * 不给"数据被悄悄截断"留任何可能（排障要求看到全量现场）。零配置即可跑，4 项各管一件事：</p>
 *
 * <table border="1">
 *   <caption>配置项（4 项）</caption>
 *   <tr><th>属性</th><th>默认</th><th>作用</th></tr>
 *   <tr><td>{@code pw.report.enabled}</td><td>{@code true}</td><td>kill-switch：false 时整体静默</td></tr>
 *   <tr><td>{@code pw.report.output}</td><td>{@code target/reports}</td><td>产物目录</td></tr>
 *   <tr><td>{@code pw.report.screenshot}</td><td>{@code FOR_FAILURES}</td><td>截图策略（见 {@link ScreenshotMode}）</td></tr>
 *   <tr><td>{@code pw.report.push.url}</td><td>空</td><td>非空即启用推送（不再需要单独的 enabled）</td></tr>
 * </table>
 *
 * <p>其余两项<b>通常不用动</b>，只在特殊场景覆盖：{@code pw.report.scrub.extra-patterns}
 * （补脱敏规则）、{@code jenkins.publish.html.report.name}
 * （Jenkins publishHTML 的 reportName，默认 {@code Test Report}；与页面标题 {@code project.report.name} 独立）。</p>
 *
 * <p>历史兼容：旧的 {@code push.enabled} / {@code history.enabled} / {@code screenshot.mode}
 * / {@code max-evidence-lines} / {@code pw.report.limits} 等体量限制旋钮<b>已移除</b>——证据与日志
 * 现在一律完整保留；旧键被<b>忽略</b>而非报错（不认识的键静默是配置系统的常态，避免升级即崩），
 * 需要迁移的见 README。</p>
 */
public final class PwReportsConfig {

    private static final Logger log = LoggerFactory.getLogger(PwReportsConfig.class);

    private static final String PREFIX = "pw.report.";

    private final boolean enabled;

    private final Path outputDir;

    private final ScreenshotMode screenshotMode;

    private final List<Pattern> extraScrubPatterns;

    private final String pushUrl;

    private PwReportsConfig(Builder b) {
        this.enabled = b.enabled;
        this.outputDir = b.outputDir;
        this.screenshotMode = b.screenshotMode;
        this.extraScrubPatterns = List.copyOf(b.extraScrubPatterns);
        this.pushUrl = b.pushUrl;
    }

    /** 从系统属性 / 环境变量加载。 */
    public static PwReportsConfig load() {
        Builder b = new Builder();
        b.enabled = bool("enabled", true);
        b.outputDir = Paths.get(resolveOutputDir());
        b.screenshotMode = ScreenshotMode.parse(str("screenshot", null),
                msg -> log.warn("pw.report.screenshot: {}", msg));
        b.extraScrubPatterns = parsePatterns(str("scrub.extra-patterns", null));
        b.pushUrl = str("push.url", null);
        return new PwReportsConfig(b);
    }

    /** 测试/框架内嵌构造入口。 */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * 产物目录只由报告模块专用键 {@code pw.report.output}（系统属性 / 环境变量 {@code PW_REPORT_OUTPUT}）
     * 决定，缺省为 {@code target/reports}。
     *
     * <p>旧的通用键 {@code framework.output.directory} 兼容回落已移除：报告目录归属报告模块单一配置，
     * 不再跨模块回落，避免两处配置含义重叠、优先级难辨。</p>
     */
    private static String resolveOutputDir() {
        String out = str("output", null);
        return (out != null && !out.isBlank()) ? out.trim() : "target/reports";
    }

    // ---------------------------------------------------------------- getters

    public boolean isEnabled() {
        return enabled;
    }

    public Path getOutputDir() {
        return outputDir;
    }

    public ScreenshotMode getScreenshotMode() {
        return screenshotMode;
    }

    public List<Pattern> getExtraScrubPatterns() {
        return extraScrubPatterns;
    }

    /** 推送目标；<b>非空即启用</b>（原 {@code push.enabled} 冗余开关已移除）。 */
    public String getPushUrl() {
        return pushUrl;
    }

    public boolean isPushEnabled() {
        return pushUrl != null && !pushUrl.isBlank();
    }

    // ---------------------------------------------------------------- hosted base url

    /**
     * 报告托管基准 URL：CI（Jenkins）环境<b>自动</b>由构建信息推导，本地返回空串（渲染为相对链接 /
     * {@code file://} 链接），因此本地与 CI 都<b>不需要额外配置</b>。
     *
     * <p>推导规则：Jenkins 通过 {@code publishHTML}（HTML Publisher）把报告发布到
     * {@code BUILD_URL/<reportName>/}；{@code reportName} 取自配置项
     * {@code jenkins.publish.html.report.name}（环境变量 {@code JENKINS_PUBLISH_HTML_REPORT_NAME}），
     * 默认 {@code Test Report}。HTML Publisher 对 reportName 中的空格采用自己的转义规则
     * ——下划线 + 字符的十六进制 ASCII 码，空格即 {@code _20}（对应插件的 {@code escapeUnderscores} 行为），
     * 故 URL 段为 {@code Test_20Report}，基准为
     * {@code https://jenkins.example/job/regression/123/Test_20Report/}。
     * 注意：这里<b>不能</b>用 URL 标准的 {@code %20}——那会指向不存在的路径，导致
     * {@code <base href>} 下的 CSS / JS / 截图全部 404（报告整页无样式）。</p>
     *
     * <p>非空时，渲染器会在每个 HTML 页 {@code <head>} 注入 {@code <base href>}，使页内相对链接
     * （index.html / feature-*.html / 用例页 / 截图）解析为绝对地址；值被规范化成以 {@code /} 结尾。</p>
     */
    public static String baseUrl() {
        return baseUrl(System.getenv());
    }

    /** 测试 / 嵌入式重载：注入环境变量映射（生产传 {@link System#getenv()}）。 */
    public static String baseUrl(Map<String, String> env) {
        if (env == null) {
            return "";
        }
        String buildUrl = firstNonBlank(env.get("BUILD_URL"));
        if (buildUrl == null) {
            return "";
        }
        String base = buildUrl.endsWith("/") ? buildUrl : buildUrl + "/";
        String reportName = firstNonBlank(env.get("JENKINS_PUBLISH_HTML_REPORT_NAME"),
                ConfigReader.resolve(ConfigRegistry.JENKINS_PUBLISH_HTML_REPORT_NAME.key(),
                        ConfigRegistry.JENKINS_PUBLISH_HTML_REPORT_NAME.defaultValue()));
        return base + encodeSegment(reportName) + "/";
    }

    /**
     * Jenkins HTML Publisher 的 reportName 路径段转义：空格 → {@code _20}。
     *
     * <p>HTML Publisher 不是按 URL 标准把空格编码成 {@code %20}，而是把特殊字符替换为
     * {@code _<hex>}（hex 为字符 ASCII 码的大写十六进制），空格 0x20 即 {@code _20}；构建日志里
     * 形如 {@code [htmlpublisher] Archiving ... to Test_20Report}。若沿用 {@code %20}，{@code <base href>}
     * 会锚定到错误路径，页面内所有相对资源（CSS / JS / 截图 / 子页）404 —— 报告整页无样式。
     *
     * <p>reportName 通常为含空格的普通英文名（Test Report）；此处仅把空格转成 {@code _20}，
     * 其余字符原样保留（下划线自身是否再转义取决于插件的 {@code escapeUnderscores} 配置，
     * 在此不重复处理以免双重编码）。
     */
    private static String encodeSegment(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ' ') {
                sb.append("_20");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    /**
     * Playwright Trace Viewer 基准 URL（可选，默认 {@code https://trace.playwright.dev}）。
     * 报告内 "Play trace" 链接 = {@code <base>/?trace=<path>}；自托管 Trace Viewer 时覆盖。
     *
     * <p>对应属性 {@code pw.report.trace.viewer.base.url} / 环境变量
     * {@code PW_REPORT_TRACE_VIEWER_BASE_URL}。</p>
     */
    public static String traceViewerBaseUrl() {
        return str("trace.viewer.base.url", "https://trace.playwright.dev");
    }

    /**
     * 报告展示时区（默认 JVM 时区）。
     *
     * <p>对应属性 {@code pw.report.timezone} / 环境变量 {@code PW_REPORT_TIMEZONE}，
     * 例如 {@code Asia/Shanghai}、{@code +08:00}。报告里的 Generated / Started / Ended
     * 统一按该时区渲染并带 {@code (UTC+08:00)} 后缀——CI（常为 UTC）与本机看同一份报告时
     * 口径一致，不会出现"差 8 小时"。非法值回退 JVM 默认时区并告警。</p>
     */
    public static ZoneId reportZone() {
        String raw = str("timezone", "");
        if (raw.isEmpty()) {
            return ZoneId.systemDefault();
        }
        try {
            return ZoneId.of(raw);
        } catch (DateTimeException e) {
            log.warn("invalid pw.report.timezone '{}', falling back to JVM default {}",
                    raw, ZoneId.systemDefault());
            return ZoneId.systemDefault();
        }
    }



    // ---------------------------------------------------------------- helpers

    private static String str(String key, String def) {
        String v = ConfigReader.getProperty(PREFIX + key);
        if (v != null && !v.isBlank()) {
            return v.trim();
        }
        return def;
    }

    private static boolean bool(String key, boolean def) {
        String v = str(key, null);
        return v == null ? def : Boolean.parseBoolean(v);
    }

    private static List<Pattern> parsePatterns(String raw) {
        List<Pattern> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String p : raw.split(",")) {
            String t = p.trim();
            if (t.isEmpty()) {
                continue;
            }
            try {
                out.add(Pattern.compile(t));
            } catch (PatternSyntaxException e) {
                log.warn("pw.report.scrub.extra-patterns: invalid regex '{}' ignored", t);
            }
        }
        return out;
    }

    /** 构建器（测试用；生产走 {@link #load()}）。 */
    public static final class Builder {

        private boolean enabled = true;
        private Path outputDir = Paths.get("target/reports");
        private ScreenshotMode screenshotMode = ScreenshotMode.FOR_FAILURES;
        private List<Pattern> extraScrubPatterns = new ArrayList<>();
        private String pushUrl;

        public Builder enabled(boolean v) {
            this.enabled = v;
            return this;
        }

        public Builder outputDir(Path v) {
            this.outputDir = Objects.requireNonNull(v);
            return this;
        }

        public Builder screenshotMode(ScreenshotMode v) {
            this.screenshotMode = v;
            return this;
        }

        public Builder extraScrubPatterns(List<Pattern> v) {
            this.extraScrubPatterns = new ArrayList<>(v);
            return this;
        }

        public Builder pushUrl(String v) {
            this.pushUrl = v;
            return this;
        }

        public PwReportsConfig build() {
            return new PwReportsConfig(this);
        }
    }
}
