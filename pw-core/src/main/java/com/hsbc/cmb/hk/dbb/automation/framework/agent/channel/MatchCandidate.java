package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

import java.util.List;

/**
 * 一次命中候选的结构化摘要（浏览器无关）。
 *
 * <p>用于歧义诊断与结构探测：调用方拿到的是<b>可直接执行的定位符</b>与少量有界元数据，
 * 而不是 DOM 片段或页面注入脚本。AI 可以据此显式选择 {@code nth} 或改用 CSS / XPath 候选；
 * 框架本身不调用 LLM，也不自动替调用方选第一个。</p>
 *
 * <p><b>字段口径</b>：结构化候选的 {@code primaryLocator} 来自原始 {@link LocatorSpec} 加显式 nth，
 * 因此与后续动作共用同一条定位翻译路径；{@code role/name} 来自 ARIA 快照，只做展示；
 * {@code alternativeLocators} 是稳定属性派生的 CSS / XPath 兜底，且已由实现层验证唯一且指向当前命中。
 * 旧通道只能给出展示串时必须通过 {@link #fromLocator(String)} 构造，此时 {@code executable=false}，
 * 调用方不得把 {@code primaryLocator} 直接回传执行。</p>
 *
 * @param index               0 基命中序号，与 {@code ;nth=<index>} 对应
 * @param role                ARIA 角色；不可得时为 {@code null}
 * @param name                可访问名；不可得时为 {@code null}
 * @param primaryLocator      原定位符加显式 nth 的 canonical 串；不可执行时为展示串
 * @param alternativeLocators 有界、已验证唯一的 CSS / XPath 兜底定位符
 * @param executable          primaryLocator / alternatives 是否可直接交给动作通道执行
 */
public record MatchCandidate(
        int index,
        String role,
        String name,
        String primaryLocator,
        List<String> alternativeLocators,
        boolean executable) {

    /** 结构化候选构造器：定位符可执行。 */
    public MatchCandidate(int index, String role, String name, String primaryLocator,
                          List<String> alternativeLocators) {
        this(index, role, name, primaryLocator, alternativeLocators, true);
    }

    public MatchCandidate {
        alternativeLocators = alternativeLocators == null
                ? List.of() : List.copyOf(alternativeLocators);
    }

    /**
     * 兼容旧通道：只返回字符串摘要时，原样保留为 primaryLocator，不伪造 role/name，
     * 并把 {@code executable} 置为 {@code false}——展示串可能形如 {@code div.row "B"}，
     * 不是可执行定位符。
     *
     * @param locator 旧式候选摘要
     * @return 不可执行的结构化候选
     */
    public static MatchCandidate fromLocator(String locator) {
        return fromLocator(locator, 0);
    }

    /**
     * 兼容旧通道并保留命中序号。
     *
     * @param locator 旧式候选摘要
     * @param index   0 基命中序号
     * @return 不可执行的结构化候选
     */
    public static MatchCandidate fromLocator(String locator, int index) {
        return new MatchCandidate(index, null, null, locator == null ? "" : locator, List.of(), false);
    }

    /**
     * 面向日志与回执的短标签，不返回 DOM / HTML。
     *
     * @return role/name 短标签；都没有时退化为 primaryLocator
     */
    public String displayLabel() {
        if (name != null && !name.isBlank()) {
            return role == null || role.isBlank() ? name : role + " \"" + name + "\"";
        }
        return role == null || role.isBlank() ? primaryLocator : role;
    }
}
