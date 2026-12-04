package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 「外部内容绝不被取回」这条契约的共享件：哨兵 + 泄漏判定。
 *
 * <h2>哨兵为什么含字母</h2>
 * <p>哨兵若是纯数字（如 {@code "777"}），就会与 JUnit 随机生成的临时目录名
 * （{@code junit<随机数字>}）碰撞：失败消息里带着文件路径，路径里偶然出现同样的数字就把它
 * 误判成"外部文件被读进来了"——实测约 1/60 概率假红，且与被测行为无关。含字母的串不会
 * 出现在随机数字里，判定因此稳定。</p>
 *
 * <h2>为什么判定要遍历整条异常链</h2>
 * <p>解析失败往往被包装过一层（{@code IOException("…不是合法 XML：" + 路径, cause)}），
 * 而真正可能带出外部内容的是被包装的那一层。只看最外层消息等于没查。</p>
 */
final class ExternalContentGuard {

    /** 外部内容的哨兵：唯一标识"外部文件里有什么"。 */
    static final String CANARY = "CANARY-EXTERNAL-CONTENT";

    private ExternalContentGuard() {
    }

    /** 哨兵值。 */
    static String canary() {
        return CANARY;
    }

    /** 写一个内容为哨兵的文件——它就是"若被取回就会泄漏"的那份内容。 */
    static Path writeSecret(Path dir, String fileName) throws IOException {
        Path secret = dir.resolve(fileName);
        Files.writeString(secret, CANARY, StandardCharsets.UTF_8);
        return secret;
    }

    /**
     * 整条异常链的消息里是否出现了哨兵。
     *
     * @param error 失败异常（可带 cause 链）
     */
    static boolean mentions(Throwable error, String needle) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null && message.contains(needle)) {
                return true;
            }
        }
        return false;
    }
}
