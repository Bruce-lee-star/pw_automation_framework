package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

/**
 * 源码文本预处理：<b>把注释剥掉再扫注解</b>。
 *
 * <p>步骤注解经常被抄在 Javadoc 的用法示例里（{@code * @Given("logon DBB {string} ...")}）。
 * 直接按正则扫全文，会把"文档里的例子"当成"已注册的步骤"：轻则 {@code --brief} 的句式表里混进
 * 不存在的句子，重则把同一句的注释与实现报成"重复注册"。所以先做一遍词法级剥离，
 * 只留下真正的代码行，再交给调用方正则匹配。字符串与字符字面量要保住，否则 {@code "a//b"} 会被腰斩。</p>
 */
final class JavaSource {

    private JavaSource() {}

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