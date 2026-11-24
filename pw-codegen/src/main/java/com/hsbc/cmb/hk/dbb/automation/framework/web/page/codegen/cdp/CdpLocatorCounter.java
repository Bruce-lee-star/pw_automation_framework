package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.cdp;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.locator.AriaRoles;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.model.TriState;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.score.LocatorCounter;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.options.AriaRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 生产用 {@link LocatorCounter}：CSS 计数走 CDP（元素所属 frame + shadow 作用域、可批量），
 * role 计数仍走 Playwright 引擎。
 *
 * <h2>为什么 CSS 计数不用 {@code page.locator(css).count()}</h2>
 * <ul>
 *   <li><b>作用域错</b>：页级定位器只搜索主 frame，iframe 内元素恒 0 命中，而 {@code 0} 被
 *       {@code CodegenScorer} 当成"唯一"⇒ 唯一性等于从未校验。这里改为在元素所属 frame（+ 其 shadow
 *       宿主链）内计数，口径与最终生成的 {@code frame=… :: <css>} / {@code host >>> <css>} 定位器一致。</li>
 *   <li><b>往返多</b>：Playwright 每次 {@code count()} 都是独立往返（2k 元素页面约 3.6ms、4k 约 6.2ms），
 *       候选链通常 5~20 个。这里由 {@link #prefetch} 合并成<b>一次</b> {@code Runtime.evaluate}。</li>
 * </ul>
 *
 * <p><b>语义差异（有意为之，已写入文档）</b>：Playwright 的 CSS 引擎会穿透整页所有 open shadow root，
 * 因此旧实现会把"别的 shadow root 里的同名元素"也算成重复；本实现以元素自身的 scoping root 为准，
 * 更贴近生成物（生成物带 shadow 前缀，本就只在自身链路内解析）。
 *
 * <p><b>fail-soft</b>：CDP 批量计数不可判定（导航中 / 上下文销毁 / 选择器非法）时回退到 Playwright 页级计数；
 * 仍失败则返回 {@code -1}（<b>不可判定</b>）——调用方（{@link com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.score.CodegenScorer}）
 * 只把 {@code == 1} 当作唯一，故「查不到」既不会被误当成唯一，也不会让整次拾取失败。
 *
 * <p><b>缓存生命周期</b>：缓存属于 {@link #forFrame} 返回的实例，即"一次拾取"范围；页面变化后不会读到陈旧计数。
 * 线程安全：由拾取执行器（单线程）使用，内部不加锁。
 */
public final class CdpLocatorCounter implements LocatorCounter {

    private static final Logger log = LoggerFactory.getLogger(CdpLocatorCounter.class);

    private final Page page;
    private final CodegenCdpSession session;
    /** 元素所属 frameId；{@code null} 表示未知（此时 CDP 计数不启用，全部回退 Playwright）。 */
    private final String frameId;
    /** 元素所在的 open shadow 宿主链（outermost-first）。 */
    private final List<String> shadowHosts;
    /** 本次拾取内的计数缓存（选择器 → 命中数），按作用域各自独立，避免跨 frame 串味。 */
    private final Map<String, Integer> cache = new HashMap<>();
    /** 作用域视图缓存（R5-18：同一 frame + shadow 链重复 forFrame 不再新建、丢掉已预热结果）。 */
    private final Map<String, LocatorCounter> scopeViews;

    public CdpLocatorCounter(Page page, CodegenCdpSession session) {
        this(page, session, null, List.of(), new HashMap<>());
    }

    private CdpLocatorCounter(Page page, CodegenCdpSession session, String frameId, List<String> shadowHosts,
                              Map<String, LocatorCounter> scopeViews) {
        this.page = Objects.requireNonNull(page, "page");
        this.session = Objects.requireNonNull(session, "session");
        this.frameId = frameId;
        this.shadowHosts = shadowHosts == null ? List.of() : List.copyOf(shadowHosts);
        this.scopeViews = scopeViews;
    }

    /**
     * 绑定到元素自身的作用域，返回该作用域的<b>复用视图</b>。
     *
     * <p>R5-18：旧实现每次 forFrame 都 new 一个实例、丢掉此前 prefetch 的计数；uniqueCss 的六个阶段
     * 因此反复发 CDP 批次。现在同一 frame + shadow 链共用同一视图（各自仍有独立 cache，跨作用域不串味）。
     * {@code frameId} 为空时保持未绑定状态：所有计数回退 Playwright 页级语义。
     */
    /** R5-18：docId 变化时由拾取线程调用，整页计数缓存与作用域视图一起失效。 */
    @Override
    public void clearCache() {
        cache.clear();
        // 只清每个视图自己的计数缓存，不能调用视图的 clearCache()（会递归清 scopeViews 本身）。
        // 否则已被引擎持有的 scopeView 仍会读到 docId 切换前的旧命中数。
        for (LocatorCounter view : new ArrayList<>(scopeViews.values())) {
            if (view instanceof CdpLocatorCounter) ((CdpLocatorCounter) view).cache.clear();
        }
        scopeViews.clear();
    }

    @Override
    public LocatorCounter forFrame(String frameId, List<String> shadowHosts) {
        String scopeKey = String.valueOf(frameId) + "\u0000"
                + (shadowHosts == null ? "" : String.join("\u0001", shadowHosts));
        return scopeViews.computeIfAbsent(scopeKey,
                k -> new CdpLocatorCounter(page, session, frameId, shadowHosts, scopeViews));
    }

    /**
     * 把一批候选选择器合并成一次协议往返（结果进缓存，后续 {@link #count} 直接命中）。
     *
     * <p>只预热确实要用的候选；不可判定的选择器不会入缓存，仍会在 {@link #count} 时按需回退。
     */
    @Override
    public void prefetch(Collection<String> selectors) {
        if (selectors == null || selectors.isEmpty() || frameId == null) return;
        List<String> missing = new ArrayList<>();
        for (String s : selectors) {
            if (s == null || s.isEmpty() || cache.containsKey(s) || missing.contains(s)) continue;
            missing.add(s);
        }
        if (missing.isEmpty()) return;
        Map<String, Integer> counts = session.countSelectorsInFrame(frameId, shadowHosts, missing);
        cache.putAll(counts);
        if (counts.size() < missing.size()) {
            log.debug("[codegen][cdp] batch count resolved {}/{} selector(s) in frame {} "
                            + "(remainder falls back to Playwright page-level counting)", counts.size(), missing.size(), frameId);
        }
    }

    @Override
    public int count(String cssSelector) {
        // 空选择器是「不可判定」而不是「0 命中」：写缓存会让 scorer 把无效候选当真实无命中。
        if (cssSelector == null || cssSelector.isEmpty()) return -1;
        Integer cached = cache.get(cssSelector);
        if (cached != null) return cached;
        int n = frameId == null ? pageCount(cssSelector) : frameCount(cssSelector);
        cache.put(cssSelector, n);
        return n;
    }

    /** 元素作用域计数：失败/不可判定才回退页级，绝不把"查不到"当成"唯一"。 */
    private int frameCount(String cssSelector) {
        Map<String, Integer> counts =
                session.countSelectorsInFrame(frameId, shadowHosts, List.of(cssSelector));
        Integer n = counts.get(cssSelector);
        if (n != null) return n;
        log.debug("[codegen][cdp] frame-scoped count unavailable for '{}' (frame={}) - falling back to page-level",
                cssSelector, frameId);
        return pageCount(cssSelector);
    }

    /**
     * 页级兜底计数（Playwright 语义；只在 CDP 不可用时使用）。
     *
     * <p>异常返回 {@code -1}（<b>不可判定</b>）：选择器非法 / 求值失败时，「查不到」不等于「唯一」。
     * 调用方只信 {@code == 1}，故该候选会被跳过而不是被误选——历史实现的 {@code return 1}
     * 会让一个根本求值失败的选择器直接胜出。
     */
    private int pageCount(String cssSelector) {
        try {
            return page.locator(cssSelector).count();
        } catch (PlaywrightException e) {
            log.debug("[codegen] uniqueness count unavailable for '{}': {}", cssSelector, e.getMessage());
            return -1;
        } catch (Exception | LinkageError e) {
            log.warn("[codegen] uniqueness count failed unexpectedly for '{}': {}", cssSelector, e.toString(), e);
            return -1;
        }
    }

    /**
     * 该 CSS 当前是否命中一个<b>可见</b>元素（Playwright 语义：有布局盒 + 非 {@code visibility:hidden}）。
     *
     * <p>只用于判断「页面还停在拾取时那一步吗」，不参与产物生成；异常/空选择器一律
     * {@link TriState#UNKNOWN}（不可判定），调用方不得把不可判定当成「不可见」。
     */
    @Override
    public TriState isVisible(String cssSelector) {
        if (cssSelector == null || cssSelector.isBlank()) return TriState.UNKNOWN;
        try {
            return TriState.of(page.locator(cssSelector).first().isVisible());
        } catch (PlaywrightException e) {
            log.debug("[codegen] visibility check unavailable for '{}': {}", cssSelector, e.toString());
            return TriState.UNKNOWN;
        } catch (Exception | LinkageError e) {
            log.warn("[codegen] visibility check failed unexpectedly for '{}': {}", cssSelector, e.toString(), e);
            return TriState.UNKNOWN;
        }
    }

    /**
     * role 复核：由 <b>Playwright 真实引擎</b>计数（{@code @RoleElement} 运行期走的就是它）。
     *
     * <p>只对主 frame 元素调用（子 frame 元素在抽取阶段已跳过复核：页级 {@code getByRole} 对它们恒 0 命中）。
     *
     * <p><b>匹配口径必须与运行期一致：{@code name} 用 Playwright 默认的「子串、忽略大小写」</b>
     * （{@code @RoleElement(role=…, name/key=…)} 生成时<b>不</b>带 {@code exact}，见
     * {@code CodegenFieldPlanner}）。历史实现在这里加了 {@code setExact(true)}：
     * 按钮里常有一个 {@code aria-live} 播报 {@code <span>}（HSBC 的 {@code "Loading, please wait."}），
     * 它属于可访问名，实际名字是 {@code "Loading, please wait. Continue"} ⇒ 精确匹配 {@code "Continue"}
     * 恒 0 命中，复核误判"role 不可用"并把定位器改写成脆弱长结构链；反过来运行期子串匹配会多命中
     * （strict violation）时精确匹配又报唯一（假阳性）。
     *
     * <p>异常/不可判定返回 {@code -1}，与本类其余方法（{@link #count}）语义统一：
     * 调用方（{@code RoleVerificationPolicy#keepRole}）只把 {@code <0} 当"不可判定 ⇒ 放行"、
     * 把 {@code ==1} 当"确认唯一"。历史实现异常返回 {@code 1} 把不确定伪装成确定。
     */
    @Override
    public int countByRole(String role, String name) {
        String constant = AriaRoles.ariaConstant(role);
        if (constant == null) return 0;   // 引擎侧不存在该角色 ⇒ 明确不可用
        try {
            // 不设 exact：与 @RoleElement 运行期的 getByRole 默认（子串匹配）严格同源。
            // 隐式可见性过滤也在这一层生效——display:none 的隐藏页/弹窗里的同名按钮不在 AX 树内，不参与计数。
            return page.getByRole(AriaRole.valueOf(constant),
                    new Page.GetByRoleOptions().setName(name)).count();
        } catch (PlaywrightException e) {
            log.debug("[codegen] role count unavailable for role={} name='{}': {}", role, name, e.toString());
            return -1;
        } catch (Exception | LinkageError e) {
            // LinkageError 也接：极简 classpath 下 AriaRole/Playwright 缺席是 Error 而非 Exception，
            // 让它逃出去会让整次拾取静默失败。复核属「尽力而为」，不可判定 ⇒ -1。
            log.warn("[codegen] role count failed unexpectedly for role={} name='{}': {}",
                    role, name, e.toString(), e);
            return -1;
        }
    }
}
