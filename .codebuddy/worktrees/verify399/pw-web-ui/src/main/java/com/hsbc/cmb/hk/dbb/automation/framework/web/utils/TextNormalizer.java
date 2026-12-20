package com.hsbc.cmb.hk.dbb.automation.framework.web.utils;

import java.text.Normalizer;
import java.util.regex.Pattern;

/**
 * 文本标准化工具类——统一的 Unicode 文本标准化管道。
 *
 * <p>管道步骤（按顺序）：
 * <ol>
 *   <li>NFKC 规范化 — 全角 ASCII→半角（{@code ，→, ＞→>}）、NBSP→空格；弯引号、CJK 括号
 *       与破折号不在 NFKC 覆盖范围内，由 {@link NLSUtils#normalizeText(String)} 在比较层统一；</li>
 *   <li>零宽字符 — {@code U+200B}（零宽空格）与 {@code U+FEFF}（BOM/零宽不换行空格）本身是
 *       <b>可断行</b>语义，按空格处理，避免 {@code "Security\u200BPrivacy"} 粘成一个词；
 *       其余格式控制字符（{@code \p{Cf}}，如软连字符 {@code U+00AD}、{@code ZWNJ/ZWJ}）是
 *       <b>词内连接点</b>，直接删除，避免把 {@code "co\u00ADoperate"} 拆成两个词；</li>
 *   <li>合并所有空白（空格/换行/制表）为单个空格；</li>
 *   <li>符号两侧去空 — DOM 分节点拼接（{@code <span>「更多」</span><span>›</span>…}）与
 *       标签剥离都会在标点、引号、括号、路径分隔符两侧插入空格：左侧去掉（{@code "「更多」 > 「設定」"}、
 *       {@code "text ,"}；英文排版中 {@code "word (note)"} 的开括号除外），右侧只去开符号与分隔符
 *       之后（{@code "( 3"}、{@code "> 設定"}）——句号后的空格是断句语义，保留；</li>
 *   <li>首尾去空。</li>
 * </ol>
 *
 * <p>使用场景：{@code PageElement.getText()}、{@code BasePage.normalize}，以及
 * {@link NLSUtils#normalizeText(String)} 的公共部分——页面文本与 NLS 文本共用同一套规则，
 * 避免两处各写一份而逐渐漂移。
 *
 * @since 1.0.0-FINANCIAL-GRADE
 */
public final class TextNormalizer {

    /** 可断行的零宽字符：按空格处理（粘词会破坏「可见文本 + 空白 + 隐藏说明」的判据）。 */
    private static final Pattern BREAKABLE_ZERO_WIDTH = Pattern.compile("[\u200B\uFEFF]");

    /** 其余格式控制字符（软连字符、ZWNJ/ZWJ 等）：词内连接点，直接删除。 */
    private static final Pattern FORMAT_CHARS = Pattern.compile("\\p{Cf}");

    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");

    /**
     * 符号左侧的空白：DOM 拼接、剥标签都会产生 {@code "「更多」 > 「設定」"}、{@code "text ,"} 这种形态。
     *
     * <p>不含 ASCII 开括号 {@code ( [ {} 与引号：英文排版本就写成 {@code "word (note)"}、
     * {@code "say \"hi\""}，且 {@code "句末。 (備註)"} 里的空格是断句语义，不能一并吞掉；
     * CJK 引号/括号前通常不写空格，故 {@code 「}、{@code 【} 这类照去。
     *
     * <p>类里的 {@code \\} 是正则中字面反斜杠的两层转义（Java 字面量 + 正则），对应路径分隔符
     * {@code "C: \ Users"} 这种节点拆分形态。
     */
    private static final Pattern SPACE_BEFORE_SYMBOL = Pattern.compile(
            "\\s+([,.;:!?%)\\]}>|/\\\\。，、；：！？）】」』》〉「『【《〈«‹»›])");

    /**
     * 开符号 / 路径分隔符右侧的空白（`"( 3"`、`"> 設定"`）；句号与引号后的空格是断句/断词语义，不在此列。
     */
    private static final Pattern SPACE_AFTER_SYMBOL = Pattern.compile(
            "([(\\[{<|/>\\\\（【「『《〈«‹»›])\\s+");

    private TextNormalizer() {
        // 工具类，禁止实例化
    }

    /**
     * 标准化文本。
     *
     * @param raw 原始文本，可为 null
     * @return 标准化后的文本，null 输入返回空字符串
     */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        // 1. NFKC 规范化
        String normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC);
        // 2. 零宽字符：可断行者按空格，其余删除
        normalized = BREAKABLE_ZERO_WIDTH.matcher(normalized).replaceAll(" ");
        normalized = FORMAT_CHARS.matcher(normalized).replaceAll("");
        // 3. 合并空白
        normalized = MULTI_SPACE.matcher(normalized).replaceAll(" ");
        // 4. 符号两侧去空
        normalized = SPACE_BEFORE_SYMBOL.matcher(normalized).replaceAll("$1");
        normalized = SPACE_AFTER_SYMBOL.matcher(normalized).replaceAll("$1");
        // 5. trim
        return normalized.trim();
    }
}
