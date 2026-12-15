package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import java.util.regex.Pattern;

/**
 * 源码文本预处理：<b>把注释剥掉再扫注解</b>。
 *
 * <p>步骤注解经常被抄在 Javadoc 的用法示例里（{@code * @Given("logon DBB {string} ...")}）。
 * 直接按正则扫全文，会把"文档里的例子"当成"已注册的步骤"：轻则 {@code --brief} 的句式表里混进
 * 不存在的句子，重则把同一句的注释与实现报成"重复注册"。所以先做一遍词法级剥离，
 * 只留下真正的代码行，再交给调用方正则匹配。字符串与字符字面量要保住，否则 {@code "a//b"} 会被腰斩。</p>
 *
 * <p>遮罩与剥离共用同一台状态机，只差"字面量/注释是否保留原字符"。两台手写状态机容易各自漂移，
 * 文本块、转义这类语法一旦只补一边，判定端与删除端就会对同一文件给出相反结论。</p>
 */
final class JavaSource {

    /**
     * 步骤注解：行首或修饰符之后都算（{@code @Then("x")} 与 {@code public @Then("x")} 等价）。
     *
     * <p>判定端、注册端与删除端共用同一份正则。任何一端单独收紧或放宽，都会对同一文件给出
     * 相反结论：一端说"已实现"，另一端说"要补代码"；或一端判删、另一端永远删不掉。</p>
     */
    static final Pattern STEP_ANNOTATION = Pattern.compile(
            "@(?:Given|When|Then|And|But)\\s*\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private JavaSource() {}

    /** 把注释、字符串、字符与文本块整体遮成空格，保留换行且与原文字数一致。 */
    static String maskNonCode(String text) {
        return scan(text, true, true);
    }

    /** 去掉行注释与块注释，保留字符串/字符/文本块原文与换行。 */
    static String stripComments(String text) {
        return scan(text, false, false);
    }

    /**
     * 词法扫描。{@code maskLiterals} 决定字面量是否遮成空格，{@code maskComments} 决定注释是否遮成空格
     * （false 时连注释带分隔符一起丢掉，只保留其中的换行以维持行号）。
     */
    private static String scan(String text, boolean maskLiterals, boolean maskComments) {
        StringBuilder out = new StringBuilder(text.length());
        boolean block = false;
        boolean line = false;
        boolean string = false;
        boolean character = false;
        boolean textBlock = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            char next = i + 1 < text.length() ? text.charAt(i + 1) : '\0';
            char next2 = i + 2 < text.length() ? text.charAt(i + 2) : '\0';
            if (line) {
                if (c == '\n') {
                    line = false;
                    out.append(c);
                } else if (maskComments) {
                    out.append(' ');
                }
                continue;
            }
            if (block) {
                if (c == '*' && next == '/') {
                    i++;
                    block = false;
                    if (maskComments) {
                        out.append("  ");
                    }
                } else if (c == '\n') {
                    out.append(c);
                } else if (maskComments) {
                    out.append(' ');
                }
                continue;
            }
            if (textBlock) {
                if (c == '\n' || c == '\r') {
                    escaped = false;
                    out.append(c);
                } else if (escaped) {
                    escaped = false;
                    out.append(maskLiterals ? ' ' : c);
                } else if (c == '\\') {
                    escaped = true;
                    out.append(maskLiterals ? ' ' : c);
                } else if (c == '"' && next == '"' && next2 == '"') {
                    textBlock = false;
                    out.append(maskLiterals ? "   " : "\"\"\"");
                    i += 2;
                } else {
                    //  文本块内的单个 "、//、/* 都只是内容，不得翻转字符串或开启注释
                    out.append(maskLiterals ? ' ' : c);
                }
                continue;
            }
            if (string || character) {
                //  字面量里的 \r 也必须是等长的一位，否则按行切片后行号与原文错位
                out.append(maskLiterals && c != '\n' && c != '\r' ? ' ' : c);
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (string && c == '"') {
                    string = false;
                } else if (character && c == '\'') {
                    character = false;
                }
                continue;
            }
            if (c == '"' && next == '"' && next2 == '"') {
                textBlock = true;
                out.append(maskLiterals ? "   " : "\"\"\"");
                i += 2;
            } else if (c == '"') {
                string = true;
                out.append(maskLiterals ? ' ' : c);
            } else if (c == '\'') {
                character = true;
                out.append(maskLiterals ? ' ' : c);
            } else if (c == '/' && next == '/') {
                line = true;
                if (maskComments) {
                    out.append("  ");
                }
                i++;
            } else if (c == '/' && next == '*') {
                block = true;
                if (maskComments) {
                    out.append("  ");
                }
                i++;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
