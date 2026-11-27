package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.nls;

import com.hsbc.cmb.hk.dbb.automation.framework.web.utils.NLSUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * NLS 反查：把可访问名反查成 {@code key}，使生成产物用 {@code @RoleElement(key = "...")} 而非硬编码文案。
 *
 * <p><b>必须提前通过 {@link NLSUtils#setLanguage(String)} 设置语言</b>：nls 文件是
 * {@code {语言Key: { key: value } }} 的<b>两级</b>结构（见 {@link NLSUtils} 约定），
 * 只有先被告知当前语言，才能取到正确的 key→value 表做反查。
 * 未设置即取值会抛 {@link IllegalStateException}（与 {@link NLSUtils#get} 的强制约定一致），
 * 避免"静默查不到 key、产物退化成一堆 name=" 这类难以定位的问题。
 *
 * <p><b>为何不能再自己用 Gson 扁平解析</b>：早期实现把 nls json 当 {@code {key: value}}
 * 单层结构读取，而实际文件首层是语言（"zh"/"en"），取到的 value 是对象而非字符串 ⇒ 索引恒为空、
 * NLS 反查从未命中。现统一经 {@link NLSUtils#rawTables(String)} 取「语言 → key → value」二维表，
 * 再按当前语言取扁平表，与框架其余地方的 NLS 语义完全一致。
 *
 * <p>匹配用的是 {@link NLSUtils#visibleText(String)} 归一化后的文案：nls 值里常内嵌 {@code <b>/<img>}
 * 标签与 {@code &nbsp;} 等实体，而拾取到的是浏览器<b>渲染后的可见文本</b>，直接用原始值必然匹配不上。
 *
 * <p>支持一个或多个 nls 文件（多文件按声明顺序，命中即止）。
 */
public final class NlsReverseLookup {

    private static final Logger log = LoggerFactory.getLogger(NlsReverseLookup.class);

    /** 可反查的可访问名最大长度；超过即视为容器聚合出的整页文案，不做子串回退（见 {@link #lookup(String)}）。 */
    private static final int MAX_REVERSE_NAME = 120;

    private final String[] nlsFiles;
    /** value→key 索引；整体替换而非原地 clear，避免读线程看到半建索引。 */
    private volatile Map<String, String> valueToKey = new LinkedHashMap<>();
    private volatile Map<String, String> lowerValueToKey = new LinkedHashMap<>();
    private volatile Map<String, String> exactLowerToKey = new LinkedHashMap<>();
    private volatile Set<String> knownKeys = new HashSet<>();
    private volatile Map<String, String> keyVisible = new LinkedHashMap<>();
    /** 同一语言内相同 name 的反查结果缓存；语言切换时随索引一起整体替换。 */
    private volatile Map<String, String> lookupCache = new LinkedHashMap<>();
    private volatile String loadedLang;
    /** 上一次加载中有多少文件失败（诊断用；失败文件只随语言切换重试，避免每次 lookup 重建索引）。 */
    private volatile int failedFiles;

    public NlsReverseLookup(String[] nlsFiles) {
        this.nlsFiles = (nlsFiles == null) ? new String[0] : nlsFiles.clone();
    }

    /**
     * 是否启用 NLS 反查（配置了 nls 文件即视为<b>多语言环境</b>）。
     *
     * <p>多语言环境下"匹配不到 key"意味着没有跨语言稳定的标识，此时必须禁用按文案定位
     * （{@code name}/{@code placeholder}/{@code alt}/{@code title}），改用 id/name/testid/class/结构/XPath。
     */
    public boolean enabled() {
        return nlsFiles.length > 0;
    }

    /**
     * 反查 name；无 nls 文件或未命中时返回 null（调用方回落为 name= 定位）。
     *
     * <p>所有读路径统一 synchronized（与 {@link #ensureLoaded()} 同一把锁）：否则语言切换时
     * 「旧语言索引 + 新语言空缓存」交错，会把旧结果写进新语言的 lookupCache（并发污染），
     * 或读到被整体替换前一刻的半快照。NLS 反查只在生成阶段逐字段调用，锁竞争可忽略。
     */
    public synchronized String lookup(String name) {
        if (name == null || name.isBlank() || nlsFiles.length == 0) return null;
        ensureLoaded();
        String cached = lookupCache.get(name);
        if (cached != null) return cached.isEmpty() ? null : cached;
        String hit = lookupUncached(name);
        lookupCache.put(name, hit == null ? "" : hit);
        return hit;
    }

    /** 真正执行反查；命中缓存的语言包索引，不重复做 O(N) 子串扫描。 */
    private String lookupUncached(String name) {
        String trimmed = name.trim();
        String hit = valueToKey.get(trimmed);
        if (hit == null) hit = valueToKey.get(NLSUtils.visibleText(trimmed));
        // 标点兼容：页面 AX name 与 NLS 值的中文/英文标点形态可能不同，归一后再查一次。
        if (hit == null) hit = valueToKey.get(NLSUtils.normalizePunctuation(trimmed));
        if (hit != null) return hit;
        // 退化兜底：NLS 值常内嵌 HTML（如 {@code <b>Hello</b> World}），其可见文本是元素的超集，
        // 元素拾取的可见名只是其中一段 ⇒ 精确查不到 key。用 containsString 反查：
        // 某 value（去标签后）包含该名、或该名包含某 value，都返回其 key（与断言阶段 containsString 一致）。
        // 多命中取文件中第一个（LinkedHashMap 保序）；单字符噪声不纳入，避免误命中。
        if (trimmed.length() < 2) return null;
        // 长度护栏：可访问名超过阈值几乎必然是容器元素（main/document/generic）聚合出的整页文案
        // （含 <style> CSS 块，动辄上千字符）。对这类名做子串反查只会误命中某个恰好是其子串的 NLS 值
        // （如 bank_logo），生成永远解析不到的 role 选择器 —— 直接判为「不可反查」，回落 CSS 更稳。
        if (trimmed.length() > MAX_REVERSE_NAME) return null;
        String lower = NLSUtils.normalizePunctuation(trimmed).toLowerCase(Locale.ROOT);
        // R7-05：绝大多数拾取文本就是完整词条，精确桶 O(1) 命中；只有子串场景才走 O(N) 回退。
        String exact = exactLowerToKey.get(lower);
        if (exact != null) return exact;
        for (Map.Entry<String, String> en : lowerValueToKey.entrySet()) {
            String v = en.getKey();
            if (v == null || v.isEmpty()) continue;
            // N-13：长度剪枝 + 等长时首字符剪枝，避免对每个 key 都做双向 contains。
            if (v.length() == lower.length()) {
                if (v.charAt(0) == lower.charAt(0) && v.equals(lower)) return en.getValue();
                continue;
            }
            if (v.length() > lower.length()) {
                if (v.indexOf(lower) >= 0) return en.getValue();
            } else if (lower.indexOf(v) >= 0) {
                return en.getValue();
            }
        }
        return null;
    }

    /**
     * 优先采纳元素自带的 key（如 {@code data-i18n} 字面就是 NLS key），消歧「同一可见文案命中多个 key」。
     *
     * <p><b>为什么这是"最精确"的 key</b>：{@link #lookup(String)} 只靠可见文案反查，当多个 key 的值相同
     * （如 {@code login.title} 与 {@code signin.title} 都是 "Log on"）时只能"文件顺序先到先得"，选到的 key
     * 未必是开发者给该元素的那个。而元素身上的 {@code data-i18n} 是开发显式绑定的 key，字面即 key，无歧义。
     *
     * <p>仅当 {@code explicitKey} 确实存在于当前语言包时才采纳；否则（属性缺失、或它其实是 value 而非 key）
     * 回落到 {@link #lookup(String)} 的文案反查，保持既有行为。无 nls 文件时直接返回 null。
     */
    public synchronized String lookup(String name, String explicitKey) {
        if (nlsFiles.length == 0) return null;
        ensureLoaded();
        if (explicitKey != null && !explicitKey.isBlank() && knownKeys.contains(explicitKey)) {
            return explicitKey;
        }
        return lookup(name);
    }

    /**
     * 采纳「目标<b>后代</b>节点上的 key」（如 {@code <button><span data-i18n="continue">Continue</span></button>}
     * 里的 {@code continue}），但必须自证是<b>本元素</b>的文案。
     *
     * <p><b>为什么需要</b>：拾取归一后交互控件（button/a/包裹式 label 的控件）成为拾取对象，而 HSBC 把
     * i18n 标在文案子节点上，控件自身没有 {@code data-i18n}。此时 {@link #lookup(String)} 只能按可见文案反查，
     * 而同一文案往往对应多个 key（{@code reset.json} 里 8 个 key 的值都是 "Continue"），只能"文件顺序先到先得"，
     * 拿到 {@code reset_password_5} 这类语义不对的 key。
     *
     * <p><b>为什么要校验</b>：后代里可能还有装饰性节点（图标 {@code aria-label} 旁配套的 {@code data-i18n}），
     * 它的 key 值与本元素可访问名无关。故只有当 key 对应可见文本与该名<b>互相包含</b>（大小写不敏感；模板值按
     * 正则整串匹配）时才采纳，否则退回 {@link #lookup(String)} 的文案反查。
     *
     * <p><b>本方法只产出候选</b>：「互相包含」仍可能是"图标 key=Close 顶替 Close tooltip"这类片段命中，
     * 用作 {@code @RoleElement(key=…)} 之前必须再经 {@link #locatorKey(String, String, String)} 做整串等价校验。
     */
    public synchronized String lookupByDescendantKey(String name, String descendantKey) {
        if (nlsFiles.length == 0) return null;
        ensureLoaded();
        if (descendantKey == null || descendantKey.isBlank() || !knownKeys.contains(descendantKey)) {
            return lookup(name);
        }
        String visible = keyVisible.get(descendantKey);
        if (name == null || name.isBlank() || visible == null || visible.isEmpty()) return lookup(name);
        // 模板词条的页面文案由变量填充，与词条原文永远"不互相包含"；必须按正则整串匹配，否则
        // 每个带 {{var}} 的后代 key 都会被当成装饰性子节点丢弃。与运行期 byNlsValue 同源。
        if (NLSUtils.isTemplate(visible)) {
            return NLSUtils.templatePattern(visible).matcher(name.trim()).matches()
                    ? descendantKey : lookup(name);
        }
        String nl = NLSUtils.normalizePunctuation(name.trim()).toLowerCase(Locale.ROOT);
        String vl = NLSUtils.normalizePunctuation(visible).toLowerCase(Locale.ROOT);
        if (nl.contains(vl) || vl.contains(nl)) return descendantKey;
        log.debug("[codegen][nls] descendant key '{}' (visible='{}') does not match name '{}', "
                + "falling back to text reverse lookup", descendantKey, visible, name);
        return lookup(name);
    }

    /**
     * 为 {@code @RoleElement(role = …, key = …)} 选取 NLS key：<b>key 解析出的文案必须就是该元素实测的可访问名</b>。
     *
     * <p><b>为什么不能直接用 {@link #lookup(String)}</b>：文案反查带双向子串兜底
     * （{@code "Welcome back"} ⇒ {@code welcome}），用于字段命名提示没问题，用作 role <b>定位键</b>却会静默换掉
     * 定位语义。典型现场：工具提示的关闭按钮是图标控件，可访问名来自 {@code aria-label="Close tooltip"}，
     * 子串反查命中通用词条 {@code button_close = "Close"}，产物于是写成
     * {@code @RoleElement(role = BUTTON, key = "button_close")}；运行期 {@code exact} 默认 true（整串匹配），
     * 该 key 只会命中页面里名字恰为 {@code "Close"} 的另一个控件（或 0 命中），而复核阶段比对的却是拾取名
     * {@code "Close tooltip"} —— 校验与产物不同源，错误被漏过。
     *
     * <p>规则：
     * <ol>
     *   <li>元素自身的 {@code data-i18n}（开发者显式绑定）直接采纳：它表达的就是"本元素用这个词条"；</li>
     *   <li>后代节点的 key 与纯文案反查结果，都必须通过 {@link #keyResolvesToName(String, String)}
     *       —— 值归一后与实测名<b>完全相等</b>（模板值按正则整串匹配）；</li>
     *   <li>没有等价词条 ⇒ 返回 {@code null}，由调用方回退 {@code name = …} 或 CSS，绝不猜一个"差不多"的词条。</li>
     * </ol>
     *
     * @param name          实测可访问名（AX 树的 name）
     * @param explicitKey   元素自身的 {@code data-i18n}，可为 {@code null}
     * @param descendantKey 后代节点上的 {@code data-i18n} 候选，可为 {@code null}
     * @return 可用作 role 定位键的 key；没有等价词条时 {@code null}
     */
    public synchronized String locatorKey(String name, String explicitKey, String descendantKey) {
        if (nlsFiles.length == 0 || name == null || name.isBlank()) return null;
        ensureLoaded();
        if (explicitKey != null && !explicitKey.isBlank() && knownKeys.contains(explicitKey)) {
            return explicitKey;
        }
        String byDescendant = lookupByDescendantKey(name, descendantKey);
        if (byDescendant != null && keyResolvesToName(byDescendant, name)) {
            return byDescendant;
        }
        String byText = lookup(name);
        return (byText != null && keyResolvesToName(byText, name)) ? byText : null;
    }

    /**
     * key 在当前语言下的可见文案是否<b>等价于</b>该可访问名（不是"包含"）。
     *
     * <p>运行时 {@code @RoleElement(key = …)} 默认 {@code exact = true}：binder 把词条文案编译成标点兼容正则
     * 并整串锚定。故这里也必须整串比较；只放宽大小写、空白与标点形态。模板值（{@code {{var}}}）在页面里
     * 被注入真实值，按 {@link NLSUtils#templatePattern(String)} 整串匹配。
     */
    private boolean keyResolvesToName(String key, String name) {
        String visible = keyVisible.get(key);
        if (visible == null || visible.isBlank()) return false;
        if (NLSUtils.isTemplate(visible)) {
            return NLSUtils.templatePattern(visible).matcher(name.trim()).matches();
        }
        return comparableText(visible).equals(comparableText(name));
    }

    /** 比较用归一：去标签/折叠空白（{@link NLSUtils#visibleText}）→ 标点统一 → 小写。 */
    private static String comparableText(String text) {
        return NLSUtils.normalizePunctuation(NLSUtils.visibleText(text))
                .replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    /** 当前语言。 */
    public String language() {
        return loadedLang;
    }

    /** 上次加载失败的文件数（诊断用；0 表示全部成功）。 */
    public int failedFiles() {
        return failedFiles;
    }

    /** 取 key 在当前语言下的可见文案；仅用于字段命名提示，未命中返回 null。 */
    public synchronized String visible(String key) {
        if (key == null || key.isBlank() || nlsFiles.length == 0) return null;
        ensureLoaded();
        return keyVisible.get(key);
    }

    /**
     * 按【当前语言】构建 value→key 索引；语言切换会重新构建（同一语言只构建一次）。
     *
     * @throws IllegalStateException 语言未设置 —— 强制调用方先用 {@link NLSUtils#setLanguage} 告知框架
     */
    private synchronized void ensureLoaded() {
        String lang = NLSUtils.getLanguage();
        if (lang == null || lang.isBlank()) {
            throw new IllegalStateException("[codegen][nls] current language is not set - "
                    + "call NLSUtils.setLanguage(\"zh\"/\"en\"/...) before starting the inspector, "
                    + "because NLS bundles are keyed by language: { lang: { key: value } }.");
        }
        if (lang.equals(loadedLang)) return;
        lookupCache = new LinkedHashMap<>();
        Map<String, String> values = new LinkedHashMap<>();
        Map<String, String> lowerValues = new LinkedHashMap<>();
        Map<String, String> exactValues = new LinkedHashMap<>();
        Set<String> keys = new HashSet<>();
        Map<String, String> visibleByKey = new LinkedHashMap<>();
        int failed = 0;
        for (String f : nlsFiles) {
            if (!load(f, lang, values, lowerValues, exactValues, keys, visibleByKey)) failed++;
        }
        // 整体替换：读线程不会看到 clear 之后、填充之前的半索引。
        valueToKey = values;
        lowerValueToKey = lowerValues;
        exactLowerToKey = exactValues;
        knownKeys = keys;
        keyVisible = visibleByKey;
        failedFiles = failed;
        // 部分文件失败仍按「本语言已加载」处理：失败的 static 资源重试通常永久失败，
        // 若把 loadedLang 置回 null，lookup 每次都会重建全部索引 + 清空缓存（O(文件数×词条数)）。
        // 失败文件留到下次语言切换再整体重试；已成功加载的文件继续可用。
        loadedLang = lang;
        if (failed > 0) {
            log.warn("[codegen][nls] {}/{} files failed for lang={} - using partial index "
                    + "(retry on next language switch)", failed, nlsFiles.length, lang);
        }
    }

    private boolean load(String file, String lang,
                         Map<String, String> values, Map<String, String> lowerValues,
                         Map<String, String> exactValues, Set<String> keys,
                         Map<String, String> visibleByKey) {
        try {
            Map<String, Map<String, String>> byLang = NLSUtils.rawTables(file);
            Map<String, String> table = byLang.get(lang);
            if (table == null) {
                log.warn("[codegen][nls] no table for lang='{}' in file {} (available: {})",
                        lang, file, byLang.keySet());
                return false;
            }
            int n = 0;
            for (Map.Entry<String, String> en : table.entrySet()) {
                String value = en.getValue();
                if (value == null) continue;
                keys.add(en.getKey());
                // 先登记"可见文本"（最可能被拾取到的形态），再登记原始值兜底。
                String visible = NLSUtils.visibleText(value);
                visibleByKey.putIfAbsent(en.getKey(), visible.isEmpty() ? value.trim() : visible);
                if (!visible.isEmpty() && values.putIfAbsent(visible, en.getKey()) == null) {
                    String lv = visible.toLowerCase(Locale.ROOT);
                    lowerValues.putIfAbsent(lv, en.getKey());
                    exactValues.putIfAbsent(lv, en.getKey());
                    n++;
                }
                if (!value.trim().isEmpty() && values.putIfAbsent(value.trim(), en.getKey()) == null) {
                    String lv = value.trim().toLowerCase(Locale.ROOT);
                    lowerValues.putIfAbsent(lv, en.getKey());
                    exactValues.putIfAbsent(lv, en.getKey());
                    n++;
                }
                // 标点兼容：登记归一形态（全角/半角标点收敛到同一键），使页面任一标点形态都能反查到 key。
                String canonical = NLSUtils.normalizePunctuation(visible.isEmpty() ? value.trim() : visible);
                if (!canonical.isEmpty()) {
                    values.putIfAbsent(canonical, en.getKey());
                    String lc = canonical.toLowerCase(Locale.ROOT);
                    lowerValues.putIfAbsent(lc, en.getKey());
                    exactValues.putIfAbsent(lc, en.getKey());
                }
            }
            log.info("[codegen][nls] indexed {} entries from {} (lang={})", n, file, lang);
            return true;
        } catch (Exception ex) {
            log.warn("[codegen][nls] failed to load {} for lang={}: {}", file, lang, ex.getMessage());
            return false;
        }
    }
}
