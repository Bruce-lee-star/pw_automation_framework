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
    private volatile String loadedLang;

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

    /** 反查 name；无 nls 文件或未命中时返回 null（调用方回落为 name= 定位）。 */
    public String lookup(String name) {
        if (name == null || name.isBlank() || nlsFiles.length == 0) return null;
        ensureLoaded();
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
    public String lookup(String name, String explicitKey) {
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
     * 它的 key 值与本元素可访问名无关。故只有当 key 对应可见文本与该名<b>互相包含</b>（大小写不敏感）时才采纳，
     * 否则退回 {@link #lookup(String)} 的文案反查——绝不冒险产出一个运行期解析不到文案的 key。
     */
    public String lookupByDescendantKey(String name, String descendantKey) {
        if (nlsFiles.length == 0) return null;
        ensureLoaded();
        if (descendantKey == null || descendantKey.isBlank() || !knownKeys.contains(descendantKey)) {
            return lookup(name);
        }
        String visible = keyVisible.get(descendantKey);
        if (name == null || name.isBlank() || visible == null || visible.isEmpty()) return lookup(name);
        String nl = NLSUtils.normalizePunctuation(name.trim()).toLowerCase(Locale.ROOT);
        String vl = NLSUtils.normalizePunctuation(visible).toLowerCase(Locale.ROOT);
        if (nl.contains(vl) || vl.contains(nl)) return descendantKey;
        log.debug("[codegen][nls] descendant key '{}' (visible='{}') does not match name '{}', "
                + "falling back to text reverse lookup", descendantKey, visible, name);
        return lookup(name);
    }

    /** 当前语言。 */
    public String language() {
        return loadedLang;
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
        Map<String, String> values = new LinkedHashMap<>();
        Map<String, String> lowerValues = new LinkedHashMap<>();
        Map<String, String> exactValues = new LinkedHashMap<>();
        Set<String> keys = new HashSet<>();
        Map<String, String> visibleByKey = new LinkedHashMap<>();
        boolean allLoaded = true;
        for (String f : nlsFiles) {
            allLoaded &= load(f, lang, values, lowerValues, exactValues, keys, visibleByKey);
        }
        // 整体替换：读线程不会看到 clear 之后、填充之前的半索引。
        valueToKey = values;
        lowerValueToKey = lowerValues;
        exactLowerToKey = exactValues;
        knownKeys = keys;
        keyVisible = visibleByKey;
        loadedLang = allLoaded ? lang : null;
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
