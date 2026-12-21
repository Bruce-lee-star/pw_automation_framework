package com.hsbc.cmb.hk.dbb.automation.framework.common.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 统一配置键注册表 —— 全框架配置键的<b>唯一事实来源（SSoT）</b>（评审08类-7 / C-6 / M-2）。
 *
 * <p>本枚举汇总全框架配置键元数据（{@code key / defaultValue / description}），是所有配置键的
 * <b>唯一定义处</b>：Web（{@code WebFrameworkConfig}）、API（{@code ApiFrameworkConfig}）、
 * Monitor（{@code MonitorConfig}）三侧均已退化为<b>经本注册表读取的门面</b>——它们不再各自持有
 * key / 默认值字面量，而是直接引用本枚举条目。
 *
 * <p><b>分域命名</b>（避免跨域同名冲突，并保留域归属可读性）：
 * <ul>
 *   <li>{@code WEB_*}：Web 域键（映射 {@code WebFrameworkConfig} 同去前缀常量名）；</li>
 *   <li>{@code API_*}：API/HTTP 域键（映射 {@code ApiFrameworkConfig} 同去前缀常量名）；</li>
 *   <li>其余：Monitor / 持久化域键（映射 {@code MonitorConfig} 同名常量）。</li>
 * </ul>
 *
 * <p><b>收敛收益</b>：消除「同键多处定义 / 默认值漂移」——此前 Web/API 侧各自持有字面量、
 * 本枚举另存一份镜像，两处默认值一旦不一致，实际生效值取决于读取路径（历史上
 * {@code serenity.screenshot.strategy} 的镜像默认值即与真实枚举不一致）。收敛后同一键只有一个定义，
 * 该风险在结构上被消除。
 *
 * <p><b>校验</b>：类加载时对所有键做<b>重复键 fail-fast 静态校验</b>（见 {@link #validateUniqueKeys()}），
 * 新增配置键必须且只能在此登记。默认值不漂移由 golden 快照守住。
 *
 * <p><b>运行期自适应默认值</b>：个别键的默认值依赖运行环境（如 {@link #WEB_PLAYWRIGHT_CONCURRENT_MAX}
 * 按 CPU 核数自适应），此类默认值在本枚举类加载时求值一次并固定，语义与收敛前一致
 * （收敛前同样在枚举类加载时求值）。该键在 golden 快照中以 {@code <adaptive>} 标记。
 */
public enum ConfigRegistry {

    // ============ 框架自有开关 / 异步池（P2-1 收口：此前未登记，注册表查不到）============
    //  键名遵循注册表的结构化命名约定（小写点分）。历史读取形式为环境变量 ASYNC_* ——
    //  ConfigReader.toEnvKey 把点转为下划线并大写，故 async.core.threads 归一后仍映射到
    //  ASYNC_CORE_THREADS，**环境变量兼容性零损失**；历史 -D ASYNC_* 形式由 AsyncPool.resolveCfg 兜底。

    /** AsyncPool 核心线程数（环境变量形式：{@code ASYNC_CORE_THREADS}）。 */
    ASYNC_CORE_THREADS("async.core.threads", "2", "AsyncPool 核心线程数"),
    /** AsyncPool 最大线程数（环境变量形式：{@code ASYNC_MAX_THREADS}）。 */
    ASYNC_MAX_THREADS("async.max.threads", "6", "AsyncPool 最大线程数"),
    /** AsyncPool 任务队列容量（有界；满时按拒绝策略丢弃最旧任务并告警）。 */
    ASYNC_QUEUE_CAPACITY("async.queue.capacity", "200", "AsyncPool 任务队列容量"),
    /** AsyncPool 任务默认超时（毫秒）。 */
    ASYNC_TASK_TIMEOUT_MS("async.task.timeout.ms", "30000", "AsyncPool 任务默认超时（毫秒）"),
    /** AsyncPool 队列使用率告警阈值（0~1）。 */
    ASYNC_QUEUE_USAGE_ALERT_THRESHOLD(
        "async.queue.usage.alert.threshold", "0.8", "AsyncPool 队列使用率告警阈值"),
    /** AsyncPool 线程使用率告警阈值（0~1）。 */
    ASYNC_THREAD_USAGE_ALERT_THRESHOLD(
        "async.thread.usage.alert.threshold", "0.9", "AsyncPool 线程使用率告警阈值"),
    /**
     * AsyncPool 在途带超时任务数的<b>告警阈值</b>（仅告警）。
     *
     * <p>CT2-17：该键此前还是「哨兵投递上限」——触顶后跳过投递哨兵，使超时强制取消<b>静默失效</b>。
     * 现超时改由单一周期裁决器统一执行（无上限、无降级路径），本键<b>仅用于阈值告警</b>。
     */
    ASYNC_MAX_PENDING_TIMEOUTS("async.max.pending.timeouts", "500", "AsyncPool 在途超时任务数告警阈值（仅告警，不再触发超时保护降级）"),

    /**
     * 密文解密失败是否失败快（默认 true）。
     * <p>统一到 {@code framework.} 前缀（框架自有开关一律加前缀，与
     * {@link FrameworkFlags#PREFIX} 的约定一致）。</p>
     */
    SECURITY_SECRET_STRICT(
        "framework.security.secret.strict", "true", "密文解密失败是否失败快（false 仅排障降级）"),

    /**
     * 用例边界状态残留是否失败快。默认 false（仅 WARN）；显式开启后，finish 阶段检测到残留
     * 会在完成复位与上下文解绑后抛出，避免把残留归到下一个用例。
     */
    CLEAN_STATE_STRICT(
        "framework.cleanstate.strict", "false", "用例边界状态残留是否失败快（默认仅 WARN）"),


    // ===================== Web（对应 WebFrameworkConfig）=====================

    WEB_FRAMEWORK_PROJECT_NAME(
        "project.report.name",
        "",
        "报告项目名称（所有报告统一使用；<b>未配置时报告显示 Test Report</b>）"
    ),
    REPORT_BROWSERS(
        "pw.report.browsers",
        "",
        "报告浏览器分布（逗号分隔，格式 name:version）"
    ),
    JENKINS_PUBLISH_HTML_REPORT_NAME(
        "jenkins.publish.html.report.name",
        "Test Report",
        "Jenkins publishHTML 的 reportName（用于推导报告托管 URL；与页面标题 project.report.name 独立）"
    ),
    REPORT_BROWSER_DRIVER(
        "pw.report.browser.driver",
        "",
        "报告中展示的 Playwright 浏览器驱动版本"
    ),
    REPORT_TEST_FRAMEWORK(
        "pw.report.test.framework",
        "Cucumber . JUnit",
        "报告中展示的测试框架"
    ),
    REPORT_TARGET(
        "pw.report.target",
        "",
        "报告中展示的测试目标"
    ),
    REPORT_RENDER_TIMEOUT_SECONDS(
        "pw.report.render.timeout.seconds",
        "300",
        "报告渲染超时（秒）"
    ),

    CONSOLE_REPORT_ENABLED(
        "playwright.console.report.enabled",
        "true",
        "是否输出场景级控制台 reporter"
    ),

    /**
     * 失败类型分类规则（报告「Most Frequent Failures」按<b>类型</b>而非整段消息聚合）。
     *
     * <p><b>格式</b>：逗号分隔的 {@code Type=keyword1|keyword2}，大小写不敏感，按声明顺序短路匹配
     * （同时匹配失败消息与异常类名）。示例：
     * <pre>Timeout=timeout|timed out|等待超时,Assertion=expect|assert,Network=ECONNREFUSED|socket|connection reset</pre>
     *
     * <p><b>未配置</b>时回退到用例语义类别 {@code testFailureCause.errorType}
     * （FAILURE / ERROR / COMPROMISED），再回退到异常类简名——保证任何失败都能归类，
     * 报告不再把「哪类失败最多」显示成一堆重复的消息片段。
     */
    REPORT_ERROR_TYPES(
        "report.error.types",
        "",
        "失败类型分类规则（逗号分隔，形如 Type=keyword1|keyword2）；未配置时按 FAILURE/ERROR/COMPROMISED 分类"
    ),

    WEB_PLAYWRIGHT_BROWSER_TYPE(
        "playwright.browser.type",
        "chromium",
        "浏览器类型"
    ),
    WEB_PLAYWRIGHT_PAGE_ERROR_FAIL(
        "playwright.page.error.failOnError",
        "false",
        "页面未捕获 JS 异常是否触发测试失败"
    ),
    /**
     * 页面事件订阅开关组（{@code playwright.page.events.*}）—— 逐事件可关，遇问题改配置即可，无需改代码。
     *
     * <p><b>为什么需要它</b>：Playwright 客户端在事件分发层会用事件 payload 里的 guid 去对象表解析
     * （{@code Connection.getExistingObject}）。句柄一旦已被服务端回收，就抛
     * {@code Object doesn't exist: <type>@…}；或由 {@code Connection.dispatch} 在解析事件目标对象时抛
     * {@code Cannot find object to call <event>: <type>@…}。该异常发生在业务 lambda <b>之前</b>，
     * 回调内 {@code try/catch} 拦不到；又因 {@code Connection} 是共享单连接，会以"此刻正在等结果的
     * 任意调用线程"为宿主抛出（污染在途调用）。<b>不订阅</b>则服务端根本不下发该事件，从根上消除敞口
     * ——实测：零订阅时该 Context 收到的相关事件数为 0。
     *
     * <p><b>默认值取向</b>：诊断类（pageError / console / requestFailed / crash）默认<b>关闭</b>
     * （噪声大、收益低，且其中 console / requestFailed 分支无保护）；交互 / 生命周期类
     * （page / load / frameNavigated / popup / download）默认<b>开启</b>（功能依赖或诊断价值高）。
     */
    WEB_PLAYWRIGHT_PAGE_EVENTS_PAGE_ENABLED(
        "playwright.page.events.page.enabled",
        "true",
        "是否订阅 context.onPage（新页日志 / 受管页判定；关闭则该 Context 下所有页面级订阅一并失效）"
    ),
    WEB_PLAYWRIGHT_PAGE_EVENTS_LOAD_ENABLED(
        "playwright.page.events.load.enabled",
        "true",
        "是否订阅 page.onLoad（新页加载完成 debug 日志）"
    ),
    WEB_PLAYWRIGHT_PAGE_EVENTS_FRAME_NAVIGATED_ENABLED(
        "playwright.page.events.frameNavigated.enabled",
        "true",
        "是否订阅 page.onFrameNavigated（导航轨迹诊断，失败回放用）"
    ),
    WEB_PLAYWRIGHT_PAGE_EVENTS_POPUP_ENABLED(
        "playwright.page.events.popup.enabled",
        "true",
        "是否订阅 page.onPopup（未受管弹窗诊断，失败告警用）"
    ),

    WEB_PLAYWRIGHT_PAGE_EVENTS_CONSOLE_ENABLED(
        "playwright.page.events.console.enabled",
        "false",
        "是否订阅 page.onConsoleMessage（诊断，默认关闭）"
    ),
    WEB_PLAYWRIGHT_PAGE_EVENTS_PAGE_ERROR_ENABLED(
        "playwright.page.events.pageError.enabled",
        "false",
        "是否订阅 page.onPageError（诊断；须开此开关，playwright.page.error.failOnError 才可能生效）"
    ),
    WEB_PLAYWRIGHT_PAGE_EVENTS_REQUEST_FAILED_ENABLED(
        "playwright.page.events.requestFailed.enabled",
        "false",
        "是否订阅 page.onRequestFailed（诊断，默认关闭）"
    ),
    WEB_PLAYWRIGHT_PAGE_EVENTS_CRASH_ENABLED(
        "playwright.page.events.crash.enabled",
        "false",
        "是否订阅 page.onCrash（诊断，默认关闭）"
    ),
    /**
     * 导航「驱动竞态自愈」开关（默认开启）。
     *
     * <p>Playwright Java 在<b>连接/对象生命周期</b>层面存在两类竞态，异常会在<b>任意在途调用</b>上抛出
     * （驱动在 {@code Connection.processOneMessage} 内分发消息时抛出，与本调用语义无关）：
     * <ol>
     *   <li>{@code Object doesn't exist: response@…} —— {@code Connection.getExistingObject} 解析已被服务端
     *       回收的句柄（playwright 1.62 {@code BrowserContextImpl.handleEvent:851-857} 的 {@code response} 分支
     *       未做防御，而 {@code pageError} 分支有）；</li>
     *   <li>{@code … is interrupted by another navigation …} —— 上一次导航（典型：服务端 302 重定向链）尚未收尾。</li>
     * </ol>
     *
     * <p>开启后，导航在命中上述两类错误时先等当前文档收敛（有界），再<b>原样重试一次</b>（仅一次，不循环）；
     * 关闭后行为回到"直接抛 {@code NavigationException}"（web 域异常类型，core 域不持有其类型引用），
     * 供严格模式 / 审计场景使用（不允许任何自动重试）。
     */
    WEB_PLAYWRIGHT_NAVIGATION_SELFHEAL_ENABLED(
        "playwright.navigation.selfheal.enabled",
        "true",
        "导航遇驱动侧竞态错误时收敛后重试一次"
    ),
    WEB_PLAYWRIGHT_BROWSER_HEADLESS(
        "playwright.browser.headless",
        "false",
        "浏览器模式"
    ),
    WEB_PLAYWRIGHT_BROWSER_CHANNEL(
        "playwright.browser.channel",
        "",
        "浏览器 channel"
    ),
    WEB_PLAYWRIGHT_BROWSER_CHROME_EXECUTABLE_PATH(
        "playwright.browser.chrome.executablePath",
        "",
        "Chrome 浏览器可执行文件路径"
    ),
    WEB_PLAYWRIGHT_BROWSER_EDGE_EXECUTABLE_PATH(
        "playwright.browser.edge.executablePath",
        "",
        "Edge 浏览器可执行文件路径"
    ),
    WEB_PLAYWRIGHT_BROWSER_FIREFOX_ARGS(
        "playwright.browser.firefox.args",
        "",
        "Firefox 浏览器启动参数"
    ),
    WEB_PLAYWRIGHT_BROWSER_CHROME_ARGS(
        "playwright.browser.chrome.args",
        "",
        "Chrome 浏览器启动参数"
    ),
    WEB_PLAYWRIGHT_BROWSER_EDGE_ARGS(
        "playwright.browser.edge.args",
        "",
        "Edge 浏览器启动参数"
    ),
    WEB_PLAYWRIGHT_BROWSER_CHROMIUM_ARGS(
        "playwright.browser.chromium.args",
        "",
        "Chromium 浏览器启动参数"
    ),
    WEB_PLAYWRIGHT_BROWSER_WEBKIT_ARGS(
        "playwright.browser.webkit.args",
        "",
        "WebKit 浏览器启动参数"
    ),
    WEB_PLAYWRIGHT_BROWSER_SLOWMO(
        "playwright.browser.slowMo",
        "500",
        "浏览器慢动作延迟"
    ),
    WEB_PLAYWRIGHT_BROWSER_TIMEOUT(
        "playwright.browser.timeout",
        "30000",
        "浏览器超时设置"
    ),

    WEB_BROWSERSTACK_ENABLED(
        "browserstack.enabled",
        "false",
        "是否启用 BrowserStack"
    ),
    WEB_BROWSERSTACK_USERNAME(
        "browserstack.username",
        "",
        "BrowserStack 用户名"
    ),
    WEB_BROWSERSTACK_ACCESS_KEY(
        "browserstack.accessKey",
        "",
        "BrowserStack 访问密钥"
    ),
    WEB_BROWSERSTACK_SESSION_NAME(
        "browserstack.sessionName",
        "",
        "BrowserStack 会话名称"
    ),
    WEB_BROWSERSTACK_BROWSER_NAME(
        "browserstack.browserName",
        "chrome",
        "BrowserStack 浏览器名称（chrome/firefox/webkit/edge）"
    ),
    WEB_BROWSERSTACK_OS(
        "browserstack.os",
        "Windows",
        "BrowserStack 操作系统"
    ),
    WEB_BROWSERSTACK_OS_VERSION(
        "browserstack.osVersion",
        "11",
        "BrowserStack 操作系统版本"
    ),
    WEB_BROWSERSTACK_BROWSER_VERSION(
        "browserstack.browserVersion",
        "latest",
        "BrowserStack 浏览器版本"
    ),
    WEB_BROWSERSTACK_TIMEOUT(
        "browserstack.timeout",
        "300",
        "BrowserStack 超时设置"
    ),
    WEB_BROWSERSTACK_DEBUG(
        "browserstack.debug",
        "true",
        "BrowserStack 调试模式"
    ),
    WEB_BROWSERSTACK_NETWORK_LOGS(
        "browserstack.networkLogs",
        "true",
        "BrowserStack 网络日志"
    ),
    WEB_BROWSERSTACK_VIDEO(
        "browserstack.video",
        "true",
        "BrowserStack 视频录制"
    ),
    WEB_BROWSERSTACK_LOCAL(
        "browserstack.local",
        "false",
        "BrowserStack Local Testing 开关"
    ),
    WEB_BROWSERSTACK_LOCAL_IDENTIFIER(
        "browserstack.local.identifier",
        "",
        "BrowserStack Local 隧道标识符"
    ),
    WEB_BROWSERSTACK_LOCAL_PATH(
        "browserstack.local.path",
        "",
        "BrowserStack Local 二进制文件路径"
    ),
    WEB_BROWSERSTACK_LOCAL_TIMEOUT(
        "browserstack.local.timeout",
        "30",
        "BrowserStack Local 启动超时（秒）"
    ),
    WEB_BROWSERSTACK_CDP_ENDPOINT(
        "browserstack.cdp.endpoint",
        "cdp.browserstack.com",
        "BrowserStack CDP WebSocket 端点域名"
    ),
    WEB_PLAYWRIGHT_WINDOW_MAXIMIZE(
        "framework.playwright.window.maximize",
        "true",
        "窗口最大化"
    ),
    WEB_PLAYWRIGHT_WINDOW_MAXIMIZE_ARGS(
        "framework.playwright.window.maximize.args",
        "--disable-infobars,--no-first-run,--no-default-browser-check",
        "窗口最大化参数"
    ),
    WEB_PLAYWRIGHT_CONCURRENT_PARALLELISM(
        "framework.playwright.concurrent.parallelism",
        "4",
        "并发上下文执行器并行度（同时运行的独立 BrowserContext 任务数）"
    ),
    WEB_PLAYWRIGHT_CONCURRENT_TASK_TIMEOUT_SECONDS(
        "framework.playwright.concurrent.task.timeout.seconds",
        "60",
        "并发执行器单任务超时（秒）"
    ),
    WEB_PLAYWRIGHT_CONCURRENT_USE_VIRTUAL_THREADS(
        "framework.playwright.concurrent.use.virtual.threads",
        "false",
        "并发执行器启用虚拟线程（JDK 21+，启用前审计 BasePage pinning）"
    ),
    WEB_CONCURRENCY_PARTITION_ENABLED(
        "framework.playwright.concurrent.partition.enabled",
        "auto",
        "SSO 感知并发：按身份分区互斥（相同身份串行、不同身份并行）。auto=引擎级并行为真时自动启用"
    ),
    WEB_CONCURRENCY_PARTITION_MAX_WAIT_MS(
        "framework.playwright.concurrent.partition.max.wait.ms",
        "180000",
        "进入并发闸门的最大等待（毫秒）；0 表示无限等待（旧行为，不推荐）"
    ),
    WEB_CONCURRENCY_PARTITION_PER_KEY_PERMITS(
        "framework.playwright.concurrent.partition.per.key.permits",
        "1",
        "每个并发分区键的并发许可数（>1 表示允许同身份 N 路并发）"
    ),
    WEB_CONCURRENCY_PARTITION_FAIL_CLOSED(
        "framework.playwright.concurrent.partition.fail.closed",
        "true",
        "闸门等待超时后的行为：true=失败快（该场景判失败，默认；避免串行化静默失效导致随机 401）；false=放行但失效（逃生舱）"
    ),
    WEB_CONCURRENCY_BROWSER_CRASH_GUARD_ENABLED(
        "framework.playwright.concurrent.browser.crash.guard.enabled",
        "true",
        "浏览器崩溃韧性守卫：共享 Browser 崩溃时单飞重建并重跑失败任务"
    ),
    WEB_PLAYWRIGHT_CONCURRENT_CRASH_CORROBORATION_ENABLED(
        "framework.playwright.concurrent.crash.corroboration.enabled",
        "true",
        "崩溃识别启用「异常类型 + Playwright 断开事件」双重佐证（消息签名仍为主信号）"
    ),
    WEB_PLAYWRIGHT_WAITS_RETRY_INTERVAL_DEFAULT_MS(
        "playwright.waits.retry.interval.default.ms",
        "500",
        "条件驱动重试的默认重试间隔（毫秒）"
    ),
    WEB_PLAYWRIGHT_WAITS_RETRY_COUNT(
        "playwright.waits.retry.count",
        "3",
        "PageWaits.retry 默认重试次数"
    ),
    WEB_PLAYWRIGHT_WAITS_RETRY_INTERVAL_MS(
        "playwright.waits.retry.interval.ms",
        "1000",
        "PageWaits.retry 默认重试间隔（毫秒）"
    ),
    WEB_PLAYWRIGHT_BROWSER_STARTUP_BACKOFF_MS(
        "playwright.browser.startup.backoff.ms",
        "2000",
        "浏览器启动重试退避基数（毫秒，随尝试次数线性放大）"
    ),
    WEB_PLAYWRIGHT_CONCURRENT_EXECUTOR_AWAIT_SECONDS(
        "playwright.concurrent.executor.await.seconds",
        "30",
        "并发上下文执行器线程池关闭等待超时（秒）"
    ),
    WEB_PLAYWRIGHT_BROWSERSTACK_CONNECT_TIMEOUT_SECONDS(
        "playwright.browserstack.connect.timeout.seconds",
        "60",
        "BrowserStack 会话连接超时（秒）"
    ),
    WEB_PLAYWRIGHT_BROWSERSTACK_REQUEST_TIMEOUT_MS(
        "playwright.browserstack.request.timeout.ms",
        "30000",
        "BrowserStack API 连接/读取超时（毫秒）"
    ),
    WEB_PLAYWRIGHT_CRASH_GUARD_MAX_REPLAY(
        "playwright.concurrent.crash.guard.max.replay",
        "1",
        "崩溃重跑严格有界次数"
    ),
    WEB_PLAYWRIGHT_CONTEXT_CLOSE_TRACE_TIMEOUT_SECONDS(
        "playwright.context.close.trace.timeout.seconds",
        "15",
        "关闭上下文时 tracing 写盘等待超时（秒）"
    ),
    WEB_PLAYWRIGHT_CONTEXT_STABILIZE_DELAY_MS(
        "playwright.context.stabilize.delay.ms",
        "300",
        "页面稳定化补偿延迟（毫秒）"
    ),
    WEB_PLAYWRIGHT_CONTEXT_HAS_TOUCH(
        "playwright.context.hasTouch",
        "false",
        "禁用触摸功能"
    ),
    WEB_PLAYWRIGHT_CONTEXT_IS_MOBILE(
        "playwright.context.isMobile",
        "false",
        "移动设备模拟"
    ),
    WEB_PLAYWRIGHT_CONTEXT_RECORD_VIDEO_ENABLED(
        "playwright.context.recordVideo.enabled",
        "false",
        "录屏功能"
    ),
    WEB_PLAYWRIGHT_CONTEXT_RECORD_VIDEO_DIR(
        "playwright.context.recordVideo.dir",
        "target/videos",
        "录屏保存目录"
    ),
    WEB_PLAYWRIGHT_CONTEXT_TRACE_ENABLED(
        "playwright.context.trace.enabled",
        "true",
        "Trace 功能"
    ),
    WEB_PLAYWRIGHT_CONTEXT_TRACE_CHUNK_PER_SCENARIO(
        "playwright.context.trace.chunk.per.scenario",
        "true",
        "trace 按 scenario 分段（每用例一个文件）"
    ),
    WEB_PLAYWRIGHT_CONTEXT_TRACE_RETENTION_ENABLED(
        "playwright.context.trace.retention.enabled",
        "true",
        "trace 目录磁盘治理开关（自动清理上一轮旧 trace.zip，防止磁盘满）"
    ),
    WEB_PLAYWRIGHT_CONTEXT_TRACE_RETENTION_MAX_FILES(
        "playwright.context.trace.retention.max.files",
        "200",
        "trace 目录保留文件数上限（仅清理 mtime 早于本次 run 的旧产物）"
    ),
    WEB_PLAYWRIGHT_CONTEXT_TRACE_RETENTION_MAX_TOTAL_MB(
        "playwright.context.trace.retention.max.total.mb",
        "1024",
        "trace 目录总容量上限（MB）"
    ),
    WEB_PLAYWRIGHT_CONTEXT_TRACE_SCREENSHOTS(
        "playwright.context.trace.screenshots",
        "true",
        "Trace 时截图"
    ),
    WEB_PLAYWRIGHT_CONTEXT_TRACE_SNAPSHOTS(
        "playwright.context.trace.snapshots",
        "true",
        "Trace 时快照"
    ),
    WEB_PLAYWRIGHT_CONTEXT_TRACE_SOURCES(
        "playwright.context.trace.sources",
        "true",
        "Trace 时源码"
    ),
    WEB_PLAYWRIGHT_CONTEXT_TRACE_ARIA_SNAPSHOTS(
        "playwright.context.trace.aria.snapshots",
        "false",
        "Trace 时记录每次操作的 ARIA 快照（Playwright 1.63+）"
    ),
    WEB_PLAYWRIGHT_CONTEXT_TRACE_SCREEN_SNAPSHOTS(
        "playwright.context.trace.screen.snapshots",
        "false",
        "Trace 时记录每次操作的整页截图（Playwright 1.63+，区别于时间线 screenshots）"
    ),

    // ============ HAR 录制（Playwright 1.65 setRecordHarPath）============
    //  HAR 是高危数据面（含请求/响应头、cookie、query、body）：默认关闭；即使开启也强制
    //  OMIT + MINIMAL，且 context.close() 落盘后必须经脱敏再挂报告（见 ScenarioHarRecorder）。

    /** HAR 录制总开关；默认 false（零配置零额外磁盘/隐私开销）。 */
    WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_ENABLED(
        "playwright.context.recordHar.enabled",
        "false",
        "是否启用 HAR 录制（默认 false；HAR 落盘后必须脱敏再挂报告）"
    ),
    /** HAR 原始文件目录；报告给出落点（harTarget）时优先用报告目录。 */
    WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_DIR(
        "playwright.context.recordHar.dir",
        "target/reports/hars",
        "HAR 原始文件目录（报告未指导落点时的兜底目录）"
    ),
    /** HAR 内容策略；只用 OMIT/EMBED/ATTACH，默认 OMIT（不保存 body）。 */
    WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_CONTENT(
        "playwright.context.recordHar.content",
        "OMIT",
        "HAR 内容策略：OMIT（默认，不落 body）/EMBED/ATTACH（后两者需自行评估隐私风险）"
    ),
    /** HAR 录制模式；默认 MINIMAL（不采集 DNS/SSL/连接等网络细节）。 */
    WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_MODE(
        "playwright.context.recordHar.mode",
        "MINIMAL",
        "HAR 录制模式：MINIMAL（默认）/FULL"
    ),
    /** HAR URL 过滤（glob 或正则；空串表示全部）。 */
    WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_URL_FILTER(
        "playwright.context.recordHar.urlFilter",
        "",
        "HAR 录制 URL 过滤（glob 或正则；留空表示全部）"
    ),
    /** HAR 目录保留天数（仿 trace retention：只清 mtime 早于本次 run 且已超期的旧产物）。 */
    WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_RETENTION_DAYS(
        "playwright.context.recordHar.retention.days",
        "7",
        "HAR 目录保留天数（仅清理上一轮且已超期的旧产物；0 表示只按文件数治理）"
    ),
    /** HAR 目录保留文件数上限（仿 trace retention maxFiles）。 */
    WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_RETENTION_MAX_FILES(
        "playwright.context.recordHar.retention.maxFiles",
        "200",
        "HAR 目录保留文件数上限（0 表示只按天数治理）"
    ),
    /** HAR close 后等待原始文件落盘的预算；独立于 trace 超时，避免一个开关影响两类产物。 */
    WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_CLOSE_WAIT_TIMEOUT_SECONDS(
        "playwright.context.recordHar.closeWaitTimeoutSeconds",
        "10",
        "HAR close 后等待原始文件落盘的有界预算（秒；独立于 trace 超时）"
    ),
    /** CDP 域启用命令超时；只订阅事件，短预算即可，避免拾取通道启动被驱动挂死。 */
    WEB_PLAYWRIGHT_CODEGEN_CDP_ENABLE_TIMEOUT_MS(
        "playwright.codegen.cdp.enable.timeout.ms",
        "5000",
        "codegen CDP 域启用命令超时（毫秒）"
    ),
    /** CDP DOM/evaluate 业务命令超时；比 enable 更宽，避免重 DOM 场景误判为未命中。 */
    WEB_PLAYWRIGHT_CODEGEN_CDP_SEND_TIMEOUT_MS(
        "playwright.codegen.cdp.send.timeout.ms",
        "15000",
        "codegen CDP DOM/evaluate 命令超时（毫秒）"
    ),

    WEB_PLAYWRIGHT_CONTEXT_LOCALE(
        "playwright.context.locale",
        "en-US",
        "Context locale 设置"
    ),
    WEB_PLAYWRIGHT_CONTEXT_TIMEZONE_ID(
        "playwright.context.timezoneId",
        "",
        "Context timezone 设置"
    ),
    WEB_PLAYWRIGHT_CONTEXT_USER_AGENT(
        "playwright.context.userAgent",
        "",
        "Context User-Agent 设置"
    ),
    WEB_PLAYWRIGHT_CONTEXT_PERMISSIONS(
        "playwright.context.permissions",
        "",
        "Context 权限设置（逗号分隔）"
    ),
    WEB_PLAYWRIGHT_CONTEXT_COLOR_SCHEME(
        "playwright.context.colorScheme",
        "light",
        "ColorScheme (light, dark, no-preference)"
    ),
    /**
     * Context 强制颜色模式（Playwright 1.65 的 {@code forced-colors} 媒体特性）。
     * <p>留空（默认）表示不设置该选项，保持 Playwright 默认语义（{@code none}）；
     * 填写时只接受 {@code active} / {@code none}（大小写不敏感，连字符归一为下划线）。</p>
     */
    WEB_PLAYWRIGHT_CONTEXT_FORCED_COLORS(
        "playwright.context.forcedColors",
        "",
        "Context 强制颜色模式（active/none；留空则不设置，保持 Playwright 默认）"
    ),
    /**
     * Context 对比度模式（Playwright 1.65 的 {@code prefers-contrast} 媒体特性）。
     * <p>留空（默认）表示不设置该选项，保持 Playwright 默认语义（{@code no-preference}）；
     * 填写时只接受 {@code no-preference} / {@code more}（大小写不敏感，连字符归一为下划线）。</p>
     */
    WEB_PLAYWRIGHT_CONTEXT_CONTRAST(
        "playwright.context.contrast",
        "",
        "Context 对比度模式（no-preference/more；留空则不设置，保持 Playwright 默认）"
    ),
    /**
     * WebAuthn 虚拟凭据总开关（Playwright 1.65 {@code BrowserContext.credentials()}）。
     * <p>默认 false：零配置时不安装任何虚拟 authenticator，页面仍走平台原生 WebAuthn 行为。
     * 开启后按 {@link #WEB_PLAYWRIGHT_CONTEXT_WEBAUTHN_RP_ID} 播种一个默认凭据；
     * 业务也可经 {@code WebAuthnCredentialsManager} 显式提交一次性 spec。</p>
     */
    WEB_PLAYWRIGHT_CONTEXT_WEBAUTHN_ENABLED(
        "playwright.context.webAuthn.enabled",
        "false",
        "是否启用 WebAuthn 虚拟凭据（默认 false，不安装 authenticator）"
    ),
    /** WebAuthn 默认凭据的 Relying Party ID；留空表示不生成默认凭据（仅消费显式 spec）。 */
    WEB_PLAYWRIGHT_CONTEXT_WEBAUTHN_RP_ID(
        "playwright.context.webAuthn.rpId",
        "",
        "WebAuthn 默认凭据的 Relying Party ID（留空表示不生成默认凭据）"
    ),
    /**
     * TLS 客户端证书总开关（Playwright 1.65 {@code Browser.NewContextOptions.setClientCertificates}）。
     * <p>只能在建 Context 时设置；默认 false，避免证书/私钥路径误入报告或日志。</p>
     */
    WEB_PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_ENABLED(
        "playwright.context.clientCertificate.enabled",
        "false",
        "是否启用 TLS 客户端证书（默认 false，仅在建 Context 时生效）"
    ),
    /** 客户端证书适用的精确 origin（https 协议 + 主机名 + 可选端口）。 */
    WEB_PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_ORIGIN(
        "playwright.context.clientCertificate.origin",
        "",
        "客户端证书适用的 origin（https://host[:port]，留空则不启用证书）"
    ),
    /** PEM 证书文件路径（与 keyPath 成对使用；与 pfxPath 二选一）。 */
    WEB_PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_CERT_PATH(
        "playwright.context.clientCertificate.certPath",
        "",
        "客户端 PEM 证书文件路径（需与 keyPath 同时配置）"
    ),
    /** PEM 私钥文件路径（与 certPath 成对使用；与 pfxPath 二选一）。 */
    WEB_PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_KEY_PATH(
        "playwright.context.clientCertificate.keyPath",
        "",
        "客户端 PEM 私钥文件路径（需与 certPath 同时配置）"
    ),
    /** PFX/PKCS12 证书链与私钥文件路径（与 certPath/keyPath 二选一）。 */
    WEB_PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_PFX_PATH(
        "playwright.context.clientCertificate.pfxPath",
        "",
        "客户端 PFX/PKCS12 文件路径（与 certPath/keyPath 二选一）"
    ),
    /**
     * 私钥口令；支持项目既有 {@code ENC(...)} / SecretValue 透明解密语义，任何日志与报告均不回显明文。
     */
    WEB_PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_PASSPHRASE(
        "playwright.context.clientCertificate.passphrase",
        "",
        "客户端私钥口令（支持 ENC(...) 加密；禁止明文回显到日志/报告）"
    ),
    WEB_PLAYWRIGHT_CONTEXT_GEOLOCATION_LATITUDE(
        "playwright.context.geolocation.latitude",
        "",
        "Geolocation 纬度"
    ),
    WEB_PLAYWRIGHT_CONTEXT_GEOLOCATION_LONGITUDE(
        "playwright.context.geolocation.longitude",
        "",
        "Geolocation 经度"
    ),
    WEB_PLAYWRIGHT_CONTEXT_DEVICE_SCALE_FACTOR(
        "playwright.context.deviceScaleFactor",
        "",
        "设备缩放因子（留空则自动检测）"
    ),
    WEB_PLAYWRIGHT_CONTEXT_PROXY(
        "playwright.context.proxy",
        "",
        "Context 代理服务器"
    ),
    WEB_PLAYWRIGHT_CONTEXT_PROXY_ENABLED(
        "playwright.context.proxy.enabled",
        "false",
        "Context 代理启用开关"
    ),
    WEB_PLAYWRIGHT_PAGE_TIMEOUT(
        "playwright.page.timeout",
        "15000",
        "页面操作超时"
    ),
    WEB_PLAYWRIGHT_PAGE_NAVIGATION_TIMEOUT(
        "playwright.page.navigationTimeout",
        "15000",
        "页面导航超时"
    ),
    WEB_PLAYWRIGHT_PAGE_LOAD_STATE(
        "playwright.page.load.state",
        "DOMCONTENTLOADED",
        "页面加载状态"
    ),
    WEB_PLAYWRIGHT_STABILIZE_WAIT_TIMEOUT(
        "playwright.stabilize.wait.timeout",
        "15000",
        "页面稳定化等待超时"
    ),
    WEB_FRAMEWORK_SCREENSHOT_STRATEGY(
        "framework.screenshot.strategy",
        "AFTER_EACH_STEP",
        "截图策略"
    ),
    WEB_PLAYWRIGHT_SCREENSHOT_FULLPAGE(
        "playwright.screenshot.fullpage",
        "true",
        "全页截图配置"
    ),
    WEB_PLAYWRIGHT_SCREENSHOT_WAIT_TIMEOUT(
        "playwright.screenshot.wait.timeout",
        "5000",
        "截图等待超时"
    ),
    WEB_PLAYWRIGHT_SCREENSHOT_FULLPAGE_MAX_HEIGHT(
        "playwright.screenshot.fullpage.max.height",
        "12000",
        "全页截图最大滚动高度（像素），<=0 表示不限制"
    ),
    FRAMEWORK_RECORDING_ENABLED(
        "framework.recording.enabled",
        "true",
        "是否将浏览器动作写入测试报告；与日志级别无关"
    ),
    WEB_FRAMEWORK_FEATURES_ROOT(
        "framework.features.root",
        "src/test/resources/features",
        "特性文件根目录"
    ),

    // ============ 生成产物布局（pw gen / pw init）============
    //  生成物是业务工程里的源码与用例，不是构建产物：落点必须由用例工程配置，不能固定写 target/。
    //  约定：<base>/<function>/<role>/<Function><Role>.java，feature 为 <feature.base>/<function>.<version>.feature。

    PW_REQUIREMENTS_ROOT(
        "pw.requirements.root",
        "requirements",
        "需求树根目录（相对用例工程根）：<root>/<function>/<version>/requirement.md；v1/v2 是同一功能的版本，不是副本"
    ),
    PW_ARTIFACTS_JAVA_ROOT(
        "pw.artifacts.java.root",
        "src/test/java",
        "Java 源码根：包名由此推导，确保「目录与包名同构」，配错会直接拒绝生成而不是产出一个编译不过的文件"
    ),
    PW_ARTIFACTS_FEATURE_BASE(
        "pw.artifacts.feature.base",
        "src/test/resources/features/function",
        "feature 落点基础目录：<base>/<function>.<version>.feature"
    ),
    PW_ARTIFACTS_GLUE_BASE(
        "pw.artifacts.glue.base",
        "src/test/java/com/hsbc/cmb/hk/dbb/automation/tests/function",
        "Glue 落点基础目录：<base>/<function>/glue/<Function>Glue.java"
    ),
    PW_ARTIFACTS_STEPS_BASE(
        "pw.artifacts.steps.base",
        "src/test/java/com/hsbc/cmb/hk/dbb/automation/tests/function",
        "Steps 落点基础目录：<base>/<function>/steps/<Function>Steps.java"
    ),
    PW_ARTIFACTS_PAGES_BASE(
        "pw.artifacts.pages.base",
        "src/test/java/com/hsbc/cmb/hk/dbb/automation/tests/function",
        "Page 落点基础目录：<base>/<function>/page/<Function>Page.java"
    ),

    WEB_FRAMEWORK_BROWSER(
        "framework.browser",
        "playwright",
        "浏览器配置"
    ),

    WEB_FRAMEWORK_PLAYWRIGHT_HANG_WATCHDOG_INTERVAL_MS(
        "framework.playwright.hang.watchdog.interval.ms",
        "60000",
        "卡住诊断看门狗采样间隔（毫秒，<=0 关闭）。用例运行超过该时长后，每间隔打印一次场景线程栈 + 其它线程概览，用于定位无日志的阻塞点"
    ),


    WEB_FRAMEWORK_RERUN_FAILURES_WAIT_TIME(
        "framework.rerun.failures.wait.time",
        "1000",
        "失败测试重跑等待时间（毫秒）"
    ),
    WEB_FRAMEWORK_RETRY_DELAY_STRATEGY(
        "framework.retry.delay.strategy",
        "fixed",
        "重试延迟策略（fixed, exponential）"
    ),
    WEB_FRAMEWORK_RETRY_DELAY_BASE(
        "framework.retry.delay.base",
        "1000",
        "指数退避基础延迟（毫秒）"
    ),
    WEB_FRAMEWORK_RETRY_DELAY_MAX(
        "framework.retry.delay.max",
        "30000",
        "指数退避最大延迟（毫秒）"
    ),
    WEB_FRAMEWORK_RETRY_DELAY_MULTIPLIER(
        "framework.retry.delay.multiplier",
        "2.0",
        "指数退避乘数"
    ),
    WEB_API_MOCK_ENABLED(
        "api.mock.enabled",
        "false",
        "全局启用 API Mock"
    ),
    WEB_API_MOCK_RULES_DIRECTORY(
        "api.mock.rules.directory",
        "src/test/resources/mocks",
        "Mock 规则配置目录"
    ),
    WEB_API_MOCK_LOG_LEVEL(
        "api.mock.log.level",
        "INFO",
        "Mock 日志级别"
    ),
    WEB_PLAYWRIGHT_DRIVER_PATH(
        "playwright.driver.path",
        ".playwright/driver",
        "Playwright Driver 路径"
    ),
    WEB_PLAYWRIGHT_SDK_PATH(
        "playwright.sdk.path",
        ".playwright/sdk",
        "Playwright SDK 目录"
    ),
    WEB_PLAYWRIGHT_DRIVER_TMPDIR(
        "playwright.driver.tmpdir",
        ".playwright/driver",
        "Playwright Driver 临时目录"
    ),
    WEB_PLAYWRIGHT_BROWSERS_PATH(
        "playwright.browsers.path",
        ".playwright/browsers",
        "Playwright browser path"
    ),
    WEB_PLAYWRIGHT_DOWNLOAD_PROXY_ENABLED(
        "playwright.download.proxy.enabled",
        "false",
        "浏览器下载代理启用开关"
    ),
    WEB_PLAYWRIGHT_BROWSER_DOWNLOAD_HTTP_PROXY(
        "playwright.browser.download.http.proxy",
        "",
        "浏览器下载 HTTP 代理地址"
    ),
    WEB_PLAYWRIGHT_BROWSER_DOWNLOAD_HTTPS_PROXY(
        "playwright.browser.download.https.proxy",
        "",
        "浏览器下载 HTTPS 代理地址"
    ),
    WEB_PLAYWRIGHT_NO_LOGIN_SESSION_TIMEOUT(
        "playwright.no.login.session.timeout.minutes",
        "5",
        "No login session timeout (minutes)"
    ),
    WEB_PLAYWRIGHT_NO_LOGIN_SINGLE_FLIGHT_TIMEOUT_MS(
        "playwright.no.login.single.flight.timeout.ms",
        "60000",
        "No login single-flight wait timeout (ms)"
    ),
    WEB_PLAYWRIGHT_NO_LOGIN_SESSION_INCLUDE_INDEXED_DB(
        "playwright.no.login.session.include.indexed.db",
        "false",
        "是否在 storageState 快照中包含 IndexedDB（1.51+ 官方能力；仅当被测应用把登录态/token 存于 IndexedDB 时开启，默认 false 保持快照最小、零回归）"
    ),
    WEB_PLAYWRIGHT_BROWSER_CLOSE_AFTER_CONCURRENT_TASK(
        "playwright.browser.close.after.concurrent.task",
        "false",
        "方案 A（2026-10-10）：Browser 为 worker 级重对象默认跨任务复用（对齐 Playwright 官方模型），浏览器进程挂到套件收尾统一回收；true 时并发执行器（ConcurrentContextExecutor）模式下每个并发任务收口后立即关闭本线程浏览器（headed 多线程及时回收窗口，牺牲启动成本）"
    ),
    WEB_PLAYWRIGHT_BROWSER_MCP_ATTACH_ENABLED(
        "playwright.browser.mcp.attach.enabled",
        "false",
        "是否在 Browser 创建成功后通过 Browser.bind() 暴露 MCP 端点；默认关闭以保持零额外控制面。失败只告警降级，不影响测试主流程"
    ),
    WEB_PLAYWRIGHT_BROWSER_MCP_ATTACH_TITLE(
        "playwright.browser.mcp.attach.title",
        "",
        "Browser MCP attach 的显示名；留空时按线程与浏览器配置自动生成唯一名称，避免并行 worker 冲突"
    ),
    WEB_PLAYWRIGHT_BROWSER_MCP_ATTACH_HOST(
        "playwright.browser.mcp.attach.host",
        "",
        "Browser MCP attach 的监听 host；留空表示使用本机命名管道（推荐），仅在确需远程访问时设置"
    ),
    WEB_PLAYWRIGHT_BROWSER_MCP_ATTACH_PORT(
        "playwright.browser.mcp.attach.port",
        "",
        "Browser MCP attach 的监听端口；留空表示使用本机命名管道。并行执行时不建议固定端口，避免冲突"
    ),
    WEB_PLAYWRIGHT_BROWSER_MCP_ATTACH_WORKSPACE_DIR(
        "playwright.browser.mcp.attach.workspaceDir",
        "",
        "Browser MCP attach 的工作目录；留空表示由 Playwright 使用默认工作目录"
    ),
    WEB_PLAYWRIGHT_ELEMENT_WAIT_TIMEOUT(
        "playwright.element.wait.timeout",
        "15000",
        "元素等待/操作超时时间（毫秒，用于查询和操作的统一超时）"
    ),
    WEB_PLAYWRIGHT_POLLING_INTERVAL(
        "playwright.polling.interval",
        "500",
        "轮询间隔（毫秒）"
    ),
    WEB_AXE_SCAN_ENABLED(
        "axe.scan.enabled",
        "false",
        "是否启用 axe-core 扫描"
    ),
    WEB_AXE_SCAN_TAGS(
        "axe.scan.tags",
        "",
        "Axe-core WCAG 标签"
    ),
    WEB_AXE_SCAN_OUTPUT_DIR(
        "axe.scan.outputDir",
        "target/accessibility-axe",
        "Axe-core 报告输出目录"
    ),

    // ==================== playwright 元素操作 ====================
    WEB_PLAYWRIGHT_ELEMENT_ACTION_POST_DELAY(
        "playwright.element.action.post.delay",
        "200",
        "元素操作后等待时间（毫秒）"
    ),
    WEB_PLAYWRIGHT_ELEMENT_DIAGNOSTICS_DETAILED(
        "playwright.element.diagnostics.detailed",
        "true",
        "是否收集详细诊断信息"
    ),
    WEB_API_ASSERTION_WAIT_TIMEOUT(
        "api.assertion.wait.timeout.ms",
        "15000",
        "API 断言等待超时（毫秒）"
    ),
    WEB_PLAYWRIGHT_PROXY_HTTP(
        "playwright.proxy.http",
        "",
        "HTTP 代理地址（host:port）"
    ),
    WEB_PLAYWRIGHT_PROXY_HTTPS(
        "playwright.proxy.https",
        "",
        "HTTPS 代理地址（host:port）"
    ),
    WEB_PLAYWRIGHT_PROXY_HTTP_USERNAME(
        "playwright.proxy.http.username",
        "",
        "HTTP 代理用户名"
    ),
    WEB_PLAYWRIGHT_PROXY_HTTP_PASSWORD(
        "playwright.proxy.http.password",
        "",
        "HTTP 代理密码"
    ),
    WEB_PLAYWRIGHT_PROXY_HTTPS_USERNAME(
        "playwright.proxy.https.username",
        "",
        "HTTPS 代理用户名"
    ),
    WEB_PLAYWRIGHT_PROXY_HTTPS_PASSWORD(
        "playwright.proxy.https.password",
        "",
        "HTTPS 代理密码"
    ),
    WEB_PLAYWRIGHT_BROWSER_DOWNLOAD_TIMEOUT_MINUTES(
        "playwright.browser.download.timeout.minutes",
        "5",
        "浏览器下载超时时间（分钟）"
    ),
    WEB_PLAYWRIGHT_BROWSER_DOWNLOADS_PATH(
        "playwright.browser.downloadsPath",
        "target/downloads",
        "下载文件保存目录（用例结束按线程子目录清理）"
    ),
    WEB_PLAYWRIGHT_BROWSER_DOWNLOAD_ATTACH_TO_REPORT_ENABLED(
        "playwright.browser.download.attachToReport.enabled",
        "false",
        "下载文件自动挂载测试报告开关：waitForDownloadSaved 成功后自动上报，per-case 报告显示 Downloads Tab；默认 false（不挂载，报告无 Downloads 内容）"
    ),
    WEB_SENSITIVE_DATA_EXTRA_HEADER_KEYS(
        "sensitive.data.extra.header.keys",
        "",
        "附加敏感头名（逗号分隔），叠加在内置脱敏清单之上"
    ),
    WEB_SENSITIVE_DATA_EXTRA_BODY_KEYS(
        "sensitive.data.extra.body.keys",
        "",
        "附加敏感体字段名（逗号分隔），叠加在内置脱敏清单之上"
    ),
    WEB_SENSITIVE_DATA_EXTRA_QUERY_KEYS(
        "sensitive.data.extra.query.keys",
        "",
        "附加敏感 URL query 参数名（逗号分隔），叠加在内置脱敏清单之上"
    ),

    /**
     * 并发执行器硬上限（HARD CAP）：同时运行任务数的绝对上限。
     * <p>默认为<b>运行期自适应值</b>——CPU 核数 / 2，钳制于 [2, 32]（见 {@link #adaptiveConcurrentMaxValue()}），
     * 可经 {@code -Dframework.playwright.concurrent.max} / pw.conf 覆盖。
     */
    WEB_PLAYWRIGHT_CONCURRENT_MAX(
        "framework.playwright.concurrent.max",
        adaptiveConcurrentMaxValue(),
        "并发执行器硬上限（HARD CAP）：同时运行任务数的绝对上限，按 CPU 核数自适应，可经 -D / pw.conf 覆盖"
    ),

    /**
     * 崩溃型失败消息特征白名单（{@code |} 分隔，大小写不敏感）。
     * <p>仅列入明确的浏览器/进程崩溃信号，不含会被正常业务流程触发的内容，避免误判掩盖真实缺陷。
     */
    WEB_PLAYWRIGHT_CONCURRENT_CRASH_SIGNATURES(
        "framework.playwright.concurrent.crash.signatures",
        "target crashed|browser has been closed|browser is closed|target page, context or browser has been closed"
            + "|target closed|connection closed|connection prematurely closed|playwright has been closed|browser disconnected|browser crashed",
        "崩溃型失败消息特征白名单（| 分隔，大小写不敏感），用于崩溃识别"
    ),

    // ===================== API / HTTP（对应 ApiFrameworkConfig）=====================

    API_HTTP_CONNECTION_TIMEOUT(
        "http.connection.timeout",
        "30000",
        "HTTP 连接超时（毫秒）"
    ),
    API_HTTP_SOCKET_TIMEOUT_FALLBACK(
        "http.socket.timeout.fallback",
        "15000",
        "HTTP socket 超时回退值（毫秒）"
    ),
    API_HTTP_SOCKET_TIMEOUT(
        "http.socket.timeout",
        "30000",
        "HTTP socket 超时（毫秒）"
    ),
    API_HTTP_SSL_RELAX_VALIDATION(
        "http.ssl.relax-validation",
        "false",
        "是否放宽 SSL 校验（默认 false，安全优先）"
    ),
    API_JSON_FAIL_ON_UNKNOWN_PROPERTIES(
        "json.fail-on-unknown-properties",
        "false",
        "JSON 解析遇未知属性是否失败"
    ),
    API_JSON_ACCEPT_SINGLE_VALUE_AS_ARRAY(
        "json.accept-single-value-as-array",
        "true",
        "JSON 单值是否接受为数组"
    ),
    API_JSON_IGNORE_NULL_FOR_PRIMITIVES(
        "json.ignore-null-for-primitives",
        "true",
        "JSON 原始类型是否忽略 null"
    ),
    API_LOGGING_ROOT_LEVEL(
        "logging.root.level",
        "INFO",
        "根日志级别"
    ),
    API_API_BASE_URI_DEFAULT(
        "api.base.uri.default",
        "http://localhost",
        "API 默认 base URI"
    ),
    API_TEST_RETRY_COUNT(
        "test.retry.count",
        "3",
        "测试重试次数"
    ),
    API_TEST_RETRY_DELAY(
        "test.retry.delay",
        "1000",
        "测试重试延迟（毫秒）"
    ),
    API_API_REQUEST_RESPONSE_LOGS_ENABLED(
        "api.request.response.logging.enabled",
        "false",
        "API 请求/响应日志是否启用（默认关闭，避免明文泄露）"
    ),

    // ===================== API 迁移比对（设计见 docs/architecture/API迁移信息比对与报告设计方案.md） =====================

    /** 迁移采集总开关；关闭时采集路径零开销（不组装 DTO、不落盘）。 */
    API_MIGRATION_ENABLED(
        "api.migration.enabled",
        "false",
        "API 迁移比对采集总开关（默认关闭）"
    ),

    /** {@code COMPARE} 只出报告；{@code ENFORCE} 存在 ERROR 级差异时非零退出。 */
    API_MIGRATION_MODE(
        "api.migration.mode",
        "COMPARE",
        "API 迁移比对模式：COMPARE | ENFORCE"
    ),

    /** 为空时按 {@code yyyyMMdd-HHmmss}（JVM 启动时刻）生成；同 runId 的两份快照才允许配对。 */
    API_MIGRATION_RUN_ID(
        "api.migration.run-id",
        "",
        "API 迁移比对轮次标识（空 = 按启动时刻生成）"
    ),

    /** 仅用于产物目录命名与报告标注，不参与配对判定。 */
    API_MIGRATION_ROLE(
        "api.migration.role",
        "AUTO",
        "API 迁移比对角色：AUTO | BASELINE | CANDIDATE"
    ),

    /** false = 数组按多重集（排序后）比较，忽略元素顺序。 */
    API_MIGRATION_ARRAY_ORDER_SENSITIVE(
        "api.migration.array.order.sensitive",
        "true",
        "迁移比对是否对 JSON 数组保序（false = 多重集比较）"
    ),

    /** {@code SIDECAR} 正文落旁路文件；{@code INLINE} 正文写进快照 JSON（仅小响应排障用）。 */
    API_MIGRATION_BODY_MODE(
        "api.migration.body.mode",
        "SIDECAR",
        "迁移证据正文落盘方式：SIDECAR | INLINE"
    ),

    /** 0 = 不限制；>0 时超限不截断，而是把该 API 判 INCONCLUSIVE 并记 BODY_OVER_LIMIT。 */
    API_MIGRATION_BODY_MAX_BYTES(
        "api.migration.body.max.bytes",
        "0",
        "迁移证据单侧正文上限（字节，0 = 不限制）"
    ),

    /** 只影响报告展示，不参与比较判定。 */
    API_MIGRATION_PREVIEW_BYTES(
        "api.migration.preview.bytes",
        "256",
        "迁移报告正文预览长度（字节，仅展示）"
    ),

    /** 快照分片 flush 阈值；达到条数即落一个 part 文件，不逐条重写主 JSON。 */
    API_MIGRATION_FLUSH_RECORDS(
        "api.migration.flush.records",
        "200",
        "迁移快照分片 flush 记录条数阈值"
    ),

    /** 头部易变字段（逗号分隔）；命中记 WARN，不进 ERROR 计数。只允许追加内置项。 */
    API_MIGRATION_VOLATILE_FIELDS(
        "api.migration.volatile.fields",
        "date,server,x-request-id,x-trace-id,traceparent,host",
        "迁移比对易变响应头追加项（逗号分隔）"
    ),

    /** 正文易变字段 JSON path（逗号分隔）；只允许追加内置项。 */
    API_MIGRATION_VOLATILE_JSON_PATHS(
        "api.migration.volatile.json.paths",
        "$..timestamp,$..time,$..traceId,$..requestId,$..nonce,$..serverTime",
        "迁移比对易变正文 JSON path 追加项（逗号分隔）"
    ),

    /**
     * 完全不参与裁决的差异路径（逗号分隔，支持 {@code *} 通配）。
     *
     * <p>与易变字段的区别：易变字段仍然记录差异、只降为 WARN；忽略路径记 {@code IGNORE}，
     * 不出现在 blocking / warning 计数里，也不影响 verdict。用于"这个字段业务上就不比"，
     * 例如 {@code response.headers.content-length} 或 {@code response.body.data.pageToken}。</p>
     */
    API_MIGRATION_IGNORE_PATHS(
        "api.migration.ignore.paths",
        "",
        "迁移比对忽略路径（逗号分隔，支持 * 通配），命中即不计差异"
    ),

    /** Cookie 整值被 ScrubGate 掩码，故只能按属性名集合比较；NONE = 完全跳过。 */
    API_MIGRATION_COOKIE_COMPARE(
        "api.migration.cookie.compare",
        "STRUCTURE",
        "迁移比对 Cookie 策略：STRUCTURE（只比属性名） | NONE"
    ),

    /** 只在一轮出现的 API 是否记 ERROR。 */
    API_MIGRATION_FAILURE_ON_MISSING(
        "api.migration.failure.on.missing",
        "true",
        "迁移比对：API 仅在一轮出现是否记 ERROR"
    ),

    /** {@code CASE_STEP} 键含 caseId + occurrenceIndex；{@code API_ONLY} 按 API 级多重集比较。 */
    API_MIGRATION_KEY_MODE(
        "api.migration.key.mode",
        "CASE_STEP",
        "迁移比对稳定键模式：CASE_STEP | API_ONLY"
    ),

    /** 单次正文解析节点预算；超预算记 BODY_COMPARE_BUDGET_EXCEEDED 并降 INCONCLUSIVE。 */
    API_MIGRATION_COMPARE_NODE_BUDGET(
        "api.migration.compare.node.budget",
        "200000",
        "迁移比对单次正文解析节点预算"
    ),

    // ---- 迁移报告溯源元数据（评审 #91）：产物与构建/接口版本/环境/套件绑定，缺省留空不造假 ----

    /** 构建号；空时回退标准 CI 变量 {@code BUILD_NUMBER}，仍未配置则报告留空。 */
    API_MIGRATION_META_BUILD_NUMBER(
        "api.migration.meta.build-number",
        "",
        "迁移报告构建号（空 = 回退 BUILD_NUMBER，再空则留空）"
    ),

    /** 被测 API 版本；空时回退标准 CI 变量 {@code API_VERSION}。 */
    API_MIGRATION_META_API_VERSION(
        "api.migration.meta.api-version",
        "",
        "迁移报告被测 API 版本（空 = 回退 API_VERSION，再空则留空）"
    ),

    /** 运行环境标签；空时回退标准 CI 变量 {@code ENVIRONMENT}。 */
    API_MIGRATION_META_ENVIRONMENT(
        "api.migration.meta.environment",
        "",
        "迁移报告运行环境（空 = 回退 ENVIRONMENT，再空则留空）"
    ),

    /** 套件名；空时回退标准 CI 变量 {@code SUITE}。 */
    API_MIGRATION_META_SUITE(
        "api.migration.meta.suite",
        "",
        "迁移报告套件名（空 = 回退 SUITE，再空则留空）"
    ),

    /** 默认文件编码（原引用 API 模块 {@code Constants.UTF_EIGHT}，收敛后取其字面量值 {@code UTF-8}）。 */
    API_FILE_ENCODING_DEFAULT(
        "file.encoding.default",
        "UTF-8",
        "默认文件编码"
    ),

    /** payload 文件编码（原引用 API 模块 {@code Constants.UTF_EIGHT}，收敛后取其字面量值 {@code UTF-8}）。 */
    API_FILE_ENCODING_PAYLOAD(
        "file.encoding.payload",
        "UTF-8",
        "payload 文件编码"
    ),

    // ===================== Monitor / 持久化（对应 MonitorConfig）=====================

    /** API 捕获响应体最大体积（MB），超出即截断。 */
    API_CAPTURE_MAX_RESPONSE_SIZE_MB("api.capture.max.response.size.mb", "50", "API 捕获响应体最大体积（MB），超出即截断"),

    // ===================== Route 采集（对应 RouteConfig.DEFAULT_CAPTURE_*）=====================
    //  层序经 ConfigReader.ENV_FIRST_PRECEDENCE 声明：环境变量 → 系统属性 → 配置文件属性 → 下列默认值
    //  （框架其余键仍为系统属性优先 ⇒ 语义零变化）。默认值须与 RouteConfig.DEFAULT_CAPTURE_* 同值
    //  （由 RouteCapturePolicyTest 防漂移）。

    /**
     * 采集范围：{@code false}（默认）只采集 MONITOR；{@code true} 连 DELAY / MODIFY / MOCK 一并采集。
     *
     * <p>优先级：逐规则 {@code .capture(false)}（显式关闭）<b>优先于</b>本开关；
     * 逐规则显式 {@code .capture(true)} 与 {@code .monitor()} 的隐式采集独立于本开关。
     */
    ROUTE_CAPTURE_ALL_TYPE("route.capture.all.type", "false",
            "路由采集范围：false 只采 MONITOR；true 连 DELAY / MODIFY / MOCK 一并采（逐规则 .capture(false) 优先）",
            ConfigReader.ENV_FIRST_PRECEDENCE),

    /** Route 报告证据的进程级待写上限；满时拒绝新证据，不挤掉其它用例的数据。 */
    ROUTE_EVIDENCE_MAX_PENDING("route.evidence.max.pending", "500",
            "Route 报告证据的进程级待写上限；队列满时拒绝新证据并计数",
            ConfigReader.ENV_FIRST_PRECEDENCE),

    /** 单个 outcome 的 Route 报告证据待写上限；超限只淘汰该 outcome 最旧证据。 */
    ROUTE_EVIDENCE_MAX_PENDING_PER_OUTCOME("route.evidence.max.pending.per.outcome", "100",
            "单个 outcome 的 Route 报告证据待写上限；超限时只淘汰本 outcome 最旧证据",
            ConfigReader.ENV_FIRST_PRECEDENCE),

    /** 延迟/轮询调度器的在途加排队任务准入上限。 */
    ROUTE_DELAY_MAX_PENDING("route.delay.max.pending", "1024",
            "Route 延迟调度器的在途加排队任务准入上限"),

    /** 响应体内联阈值（字节）：不超过即原字节持内存。 */
    ROUTE_CAPTURE_INLINE_MAX_BYTES("route.capture.inline.max.bytes", "262144",
            "路由采集响应体内联阈值（字节）",
            ConfigReader.ENV_FIRST_PRECEDENCE),

    /** 响应体文本型 gzip 上限（字节）：不超过即 gzip 持内存，否则落盘临时文件。 */
    ROUTE_CAPTURE_GZIP_MAX_BYTES("route.capture.gzip.max.bytes", "8388608",
            "路由采集响应体文本型 gzip 上限（字节）",
            ConfigReader.ENV_FIRST_PRECEDENCE),

    /** MONITOR 响应体断言上限（字节，默认 2 MB）：超限自动降级为仅 status/headers 断言
     *  （记 inconclusive，不误判、不假绿）。与采集留存无关（capture 侧仍整存不截断）。 */
    ROUTE_MONITOR_ASSERT_BODY_MAX_BYTES("route.monitor.assert.body.max.bytes", "2097152",
            "路由 monitor 响应体断言上限（字节）；超限自动降级为仅 status/headers 断言",
            ConfigReader.ENV_FIRST_PRECEDENCE),

    /** Monitor API 响应是否持久化到数据库。 */
    MONITOR_DB_STORE_ENABLED("monitor.db.store.enabled", "false", "Monitor API 响应数据库持久化"),

    /** Monitor 数据库方言类型（如 MYSQL / H2）。 */
    MONITOR_DB_TYPE("monitor.db.type", "", "Monitor 数据库方言类型（MYSQL / H2 等）"),

    /** Monitor 数据库 JDBC URL。 */
    MONITOR_DB_URL("monitor.db.url", "", "Monitor 数据库 JDBC URL"),

    /** Monitor 数据库用户名。 */
    MONITOR_DB_USER("monitor.db.user", "", "Monitor 数据库用户名"),

    /** Monitor 数据库密码（支持 {@code ENC()} 透明解密）。 */
    MONITOR_DB_PASSWORD("monitor.db.password", "", "Monitor 数据库密码（支持 ENC() 透明解密）"),

    /** Monitor 数据库连接池最大连接数。 */
    MONITOR_DB_POOL_MAX_SIZE("monitor.db.pool.max.size", "5", "Monitor 数据库连接池最大连接数"),

    /** Monitor 记录关联的测试运行 ID。 */
    MONITOR_TEST_RUN_ID("monitor.test.run.id", "", "Monitor 记录关联的测试运行 ID"),

    /** Body 读取重试调度线程数（原为单线程且被所有 context 共享，并行下为串行瓶颈）。 */
    MONITOR_BODY_READ_SCHEDULER_THREADS(
            "monitor.body.read.scheduler.threads", "4", "Body 读取重试调度线程数（跨 context 共享）"),

    /** Body 读取并发上限：{@code res.body()} 是 CDP 协议往返（Network.getResponseBody）。 */
    MONITOR_BODY_READ_CONCURRENCY(
            "monitor.body.read.concurrency", "16", "Body 读取并发上限（CDP 往返并发，过小会成为致命瓶颈）"),

    /** 即时读体协调池线程数：承载「响应到达即读 body」的协调任务。 */
    MONITOR_BODY_CAPTURE_THREADS(
            "monitor.body.capture.threads", "16", "即时读体协调池线程数（响应到达即读 body）"),

    /** CT2-18：即时读体协调池<b>有界</b>队列容量（原无界 → 无背压、任务与 Response 引用无界堆积）。 */
    MONITOR_BODY_CAPTURE_QUEUE_CAPACITY(
            "monitor.body.capture.queue.capacity", "1024", "即时读体协调池有界队列容量（队列满即落降级快照）"),

    /** CT2-18：Body 读取池<b>有界</b>队列容量（原无界；队列满即回退调用线程读体）。 */
    MONITOR_BODY_READ_QUEUE_CAPACITY(
            "monitor.body.read.queue.capacity", "4096", "Body 读取池有界队列容量（队列满即回退调用线程读体）"),

    /** Body 读取基础尝试次数（不含按重试间隔推导的额外次数）。 */
    MONITOR_BODY_READ_BASE_ATTEMPTS("monitor.body.read.base.attempts", "3", "Body 读取基础尝试次数"),

    /** Body 读取重试间隔（毫秒）。 */
    MONITOR_BODY_READ_RETRY_INTERVAL_MS("monitor.body.read.retry.interval.ms", "50", "Body 读取重试间隔（毫秒）"),

    /** Body 读取等待预算上限（毫秒）；{@code <=0} 表示不设上限。 */
    MONITOR_BODY_READ_MAX_WAIT_MS(
            "monitor.body.read.max.wait.ms", "30000", "Body 读取等待预算上限（毫秒，<=0 表示不设上限）"),

    /** Monitor / Mock / Modify 超时上限（毫秒）：防御性 sanity cap。 */
    MONITOR_TIMEOUT_MAX_MS(
            "monitor.timeout.max.ms", "300000", "Monitor/Mock/Modify 超时上限（毫秒，防御性 sanity cap）"),

    /** MonitorHandler 观测执行器线程数。 */
    MONITOR_OBSERVE_THREADS("monitor.observe.threads", "8", "MonitorHandler 观测执行器线程数"),

    /** MonitorHandler 观测执行器有界队列容量；队列满即拒绝并放行请求（绝不反压事件线程）。 */
    MONITOR_OBSERVE_QUEUE_CAPACITY(
            "monitor.observe.queue.capacity", "4096", "MonitorHandler 观测执行器有界队列容量"),

    /** ModifyHandler 观测执行器线程数（F-08：把 waitForResponse 观测移出 Playwright 事件线程）。 */
    MODIFY_OBSERVE_THREADS("modify.observe.threads", "4", "ModifyHandler 观测执行器线程数"),

    /** ModifyHandler 观测执行器有界队列容量；队列满即拒绝并按「仅修改请求」放行（绝不反压事件线程）。 */
    MODIFY_OBSERVE_QUEUE_CAPACITY(
            "modify.observe.queue.capacity", "1024", "ModifyHandler 观测执行器有界队列容量"),

    /** MockHandler 真实响应拦截执行器线程数（CT2-04：把 route.fetch() 移出 Playwright 事件线程）。 */
    MOCK_INTERCEPT_THREADS("mock.intercept.threads", "4", "MockHandler 真实响应拦截执行器线程数"),

    /** MockHandler 真实响应拦截执行器有界队列容量；队列满即拒绝并放行原请求（绝不反压事件线程）。 */
    MOCK_INTERCEPT_QUEUE_CAPACITY(
            "mock.intercept.queue.capacity", "1024", "MockHandler 真实响应拦截执行器有界队列容量"),

    /** Monitor API 响应是否持久化到文件。 */
    MONITOR_FILE_STORE_ENABLED("monitor.file.store.enabled", "false", "Monitor API 响应文件持久化"),

    /** Monitor 文件存储目录。 */
    MONITOR_FILE_STORE_DIR("monitor.file.store.dir", "target/monitor-output", "Monitor 文件存储目录"),

    /** Monitor 文件存储是否美化输出（pretty-print JSON）。 */
    MONITOR_FILE_STORE_PRETTY("monitor.file.store.pretty", "true", "Monitor 文件存储是否美化输出"),

    /** 文件存储异步写盘队列容量；队列满即丢弃并计数告警，绝不阻塞事件线程。 */
    MONITOR_FILE_STORE_WRITE_QUEUE_CAPACITY(
            "monitor.file.store.write.queue.capacity", "4096", "文件存储异步写盘队列容量"),

    /** 文件存储是否按场景分组。 */
    MONITOR_FILE_STORE_GROUP_BY_SCENARIO(
            "monitor.file.store.group.by.scenario", "true", "文件存储是否按场景分组"),

    /**
     * 语义 Agent（零定位输入 / 按业务描述自主导航）的<b>按需启用开关</b>。
     *
     * <p>默认关闭：日常 Cucumber 用例不加载 agent SPI、不注册 agent 生命周期监听器；
     * 仅在使用 agent 按需求操作时显式开启。键与默认值由本注册表统一定义。</p>
     */
    AGENT_SEMANTIC_ENABLED(
            "pw.agent.semantic.enabled", "false", "语义 Agent 按需启用开关（默认关闭）");

    private final String key;
    private final String defaultValue;
    private final String description;
    /** 声明式解析层序（高 → 低，见 {@link ConfigReader}）。 */
    private final List<ConfigReader.Layer> precedence;

    /** 键名 → 条目 索引（类加载期构建；供 {@link ConfigReader#precedenceFor(String)} 查声明层序）。 */
    private static final java.util.Map<String, ConfigRegistry> BY_KEY = buildIndex();

    /** 既有 3 参构造：层序取框架默认（系统属性 → 环境变量 → 配置文件 → 默认值）⇒ 既有键语义零变化。 */
    ConfigRegistry(String key, String defaultValue, String description) {
        this(key, defaultValue, description, ConfigReader.DEFAULT_PRECEDENCE);
    }

    /** 4 参构造：显式声明层序（如 route 采集三键用 {@link ConfigReader#ENV_FIRST_PRECEDENCE}）。 */
    ConfigRegistry(String key, String defaultValue, String description,
               List<ConfigReader.Layer> precedence) {
        this.key = key;
        this.defaultValue = defaultValue;
        this.description = description;
        // 不可变快照：不接受调用方后续修改（声明式层序应为常量）
        this.precedence = List.copyOf(precedence);
    }

    /**
     * 按键名查注册条目；未登记键返回 {@code null}（未登记键走框架默认层序）。
     *
     * @param key 配置键
     * @return 对应条目或 {@code null}
     */
    public static ConfigRegistry of(String key) {
        return key == null ? null : BY_KEY.get(key);
    }

    /** 本键的声明式解析层序（高 → 低，含末位兜底层）。 */
    public List<ConfigReader.Layer> precedence() {
        return precedence;
    }

    private static java.util.Map<String, ConfigRegistry> buildIndex() {
        java.util.Map<String, ConfigRegistry> index = new java.util.HashMap<>();
        for (ConfigRegistry c : values()) {
            index.put(c.key, c);
        }
        return java.util.Map.copyOf(index);
    }

    public String key() {
        return key;
    }

    public String defaultValue() {
        return defaultValue;
    }

    public String description() {
        return description;
    }

    /**
     * 按本条目的声明层序<b>实时</b>解析布尔开关（不缓存，支持同一 JVM 内按需开关）。
     *
     * <p>与 {@code WebFrameworkConfig#getBooleanValue()} 同义：{@code true/yes/1}
     * （大小写不敏感）视为开启，其余一律 fail-closed 按关闭处理。core 侧不依赖 Web 门面，
     * 故布尔解析由注册表统一提供，避免各模块各写一份。</p>
     */
    public boolean booleanValue() {
        String raw = ConfigReader.resolve(key, defaultValue);
        if (raw == null) {
            return false;
        }
        String value = raw.trim();
        return "true".equalsIgnoreCase(value) || "yes".equalsIgnoreCase(value) || "1".equals(value);
    }

    /**
     * 按本条目的声明层序<b>实时</b>解析字符串（去首尾空白）。
     *
     * <p>配置源没有值或只有空白时返回 {@link #defaultValue()}，调用方不需要再判空。</p>
     */
    public String stringValue() {
        String raw = ConfigReader.resolve(key, defaultValue);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        return raw.trim();
    }

    /**
     * 按本条目的声明层序<b>实时</b>解析整数。
     *
     * <p>配置值不可解析为整数时回落到本条目默认值；默认值本身也不是整数时返回 {@code 0}。
     * 非正值语义（例如"0 = 不限"）由调用方决定，注册表不做业务裁剪。</p>
     */
    public int intValue() {
        String raw = ConfigReader.resolve(key, defaultValue);
        if (raw != null && !raw.isBlank()) {
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException ex) {
                return parseDefaultInt();
            }
        }
        return parseDefaultInt();
    }

    private int parseDefaultInt() {
        try {
            return Integer.parseInt(defaultValue == null ? "" : defaultValue.trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /**
     * 按本条目的声明层序<b>实时</b>解析逗号分隔列表。
     *
     * <p>逐项去空白、丢弃空元素；没有任何配置层提供值时按 {@link #defaultValue()} 切分，
     * 因此"内置默认项 + 配置追加项"的语义由调用方决定是否合并。</p>
     */
    public List<String> listValue() {
        String raw = ConfigReader.resolve(key, defaultValue);
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(item -> !item.isEmpty())
                .toList();
    }

    /**
     * 按本条目的声明层序<b>实时</b>解析枚举名。
     *
     * <p>大小写不敏感，连字符归一到下划线（{@code api-only} → {@code API_ONLY}）；
     * 非法值回落到 {@code fallback}，不抛异常——配置写错不应让采集/比对路径中断。</p>
     *
     * @param type     目标枚举类型
     * @param fallback 非法或缺省时的回落值
     * @param <E>      枚举类型
     */
    public <E extends Enum<E>> E enumValue(Class<E> type, E fallback) {
        String raw = ConfigReader.resolve(key, defaultValue);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, raw.trim().toUpperCase(java.util.Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }

    /**
     * 转为共享 {@link ConfigKey} 元数据三元组（key / 默认 / 描述）。
     * <p>供 API 侧门面（{@code ApiFrameworkConfig}）以 {@code ConfigKey} 形态复用本注册表定义。
     */
    public ConfigKey toConfigKey() {
        return new ConfigKey(key, defaultValue, description);
    }

    /** 全框架配置键清单（供审计/文档/重复校验）。 */
    public static List<ConfigRegistry> all() {
        List<ConfigRegistry> list = new ArrayList<>();
        for (ConfigRegistry c : values()) {
            list.add(c);
        }
        return list;
    }

    /**
     * 并发硬上限自适应默认值：CPU 核数 / 2，下限 2、上限 32。
     * <p>作为 {@link #WEB_PLAYWRIGHT_CONCURRENT_MAX} 的默认值，使「零配置」时按运行机核数自适应，
     * 同时保留经 -D / pw.conf 显式覆盖的能力。类加载时求值一次。
     */
    private static String adaptiveConcurrentMaxValue() {
        int cores = Runtime.getRuntime().availableProcessors();
        return String.valueOf(Math.max(2, Math.min(32, cores / 2)));
    }

    // ===================== 静态校验（C-6 / M-2 核心痛点：键名无静态校验）=====================
    // 类加载即校验全部键唯一，重复键立即 fail-fast，避免新增配置键时键名冲突被静默吞掉。
    static {
        validateUniqueKeys();
    }

    private static void validateUniqueKeys() {
        Set<String> seen = new java.util.HashSet<>();
        for (ConfigRegistry c : values()) {
            if (!seen.add(c.key)) {
                throw new IllegalStateException(
                        "ConfigRegistry 注册表存在重复配置键: '" + c.key + "'"
                                + " -- 新增配置键前请先查重，避免键名冲突（C-6 / M-2）");
            }
        }
    }
}
