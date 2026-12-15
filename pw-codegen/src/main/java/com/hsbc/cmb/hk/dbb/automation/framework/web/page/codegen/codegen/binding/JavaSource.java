package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import java.util.regex.Pattern;

/**
 * 源码文本预处理：<b>把注释剥掉再扫注解</b>。
 *
 * <p>步骤注解经常被抄在 Javadoc 的用法示例里（{@code * @Given("logon DBB {string} ...")}）。
 * 直接按正则扫全文，会把"文档里的例子"当成"已注册的步骤"：轻则 {@code --brief} 的句式表里混进
 * 不存在的句子，重则把同一句的注释与实现报成"重复注册"。所以先做一遍词法级剥离，
 * 只留下真正的代码行，再交给调用方正则匹配。字符串与字符字面量要保住，否则 {@code "a//b"} 会被腰斩。</p>
 */
final class JavaSource {

    /**
     * 真正的步骤注解：必须独占行首。
     *
     * <p>判定端与删除端共用同一份正则。若判定端认 inline 写法（{@code public @Then("x") void f(){}}）
     * 而删除端只认行首，就会判出 DELETE 却永远删不掉——skip 抬失败后变成每次都红。</p>
     */
    static final Pattern STEP_ANNOTATION = Pattern.compile(
            "(?m)^\\s*@(?:Given|When|Then|And|But)\\s*\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private JavaSource() {}

    /**
     * 把注释、字符串与字符字面量整体遮成空格，保留换行且与原文字数一致。
     *
     * <p>按裸字符数花括号时，注解里的 {@code {string}}、方法体里的 {@code "{"} 都会被当成
     * 代码块边界，导致方法只删掉注解行或一路吃到文件末尾。遮罩后只剩语法结构，
     * 行号仍与原文一一对应，调用方可以据此安全地整块摘除。</p>
     */
    static String maskNonCode(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean block = false;
        boolean line = false;
        boolean string = false;
        boolean character = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            char next = i + 1 < text.length() ? text.charAt(i + 1) : '\0';
            if (line) {
                out.append(c == '\n' ? c : ' ');
                if (c == '\n') {
                    line = false;
                }
                continue;
            }
            if (block) {
                if (c == '*' && next == '/') {
                    out.append("  ");
                    i++;
                    block = false;
                } else {
                    out.append(c == '\n' ? c : ' ');
                }
                continue;
            }
            if (string || character) {
                //  字面量里的 \r 也必须是等长的一位，否则按行切片后行号与原文错位
                out.append(c == '\n' || c == '\r' ? c : ' ');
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
            if (c == '"') {
                string = true;
                out.append(' ');
            } else if (c == '\'') {
                character = true;
                out.append(' ');
            } else if (c == '/' && next == '/') {
                line = true;
                out.append("  ");
                i++;
            } else if (c == '/' && next == '*') {
                block = true;
                out.append("  ");
                i++;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** 去掉行注释与块注释，保留换行（行号仍然对得上）。 */
    static String stripComments(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean block = false;
        boolean line = false;
        boolean string = false;
        boolean character = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            char next = i + 1 < text.length() ? text.charAt(i + 1) : '\0';
            if (line) {
                if (c == '\n') {
                    line = false;
                    out.append(c);
                }
                continue;
            }
            if (block) {
                if (c == '*' && next == '/') {
                    block = false;
                    i++;
                } else if (c == '\n') {
                    out.append(c);
                }
                continue;
            }
            if (string || character) {
                out.append(c);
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
            if (c == '"') {
                string = true;
                out.append(c);
            } else if (c == '\'') {
                character = true;
                out.append(c);
            } else if (c == '/' && next == '/') {
                line = true;
                i++;
            } else if (c == '/' && next == '*') {
                block = true;
                i++;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}