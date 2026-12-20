package com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine;

import com.microsoft.playwright.Page;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 浏览器 Web Storage（localStorage / sessionStorage）的逐键操作门面。
 *
 * <p>公开签名只使用框架类型 / JDK 类型，不暴露 Playwright 原生对象；底层统一走
 * {@code page.evaluate(script, List.of(area, key, value))} 的参数绑定，
 * 键和值从不拼进 JS 源码，避免引号/反斜杠造成的注入与解析错误。
 *
 * <p><b>显式业务操作，不自动清理</b>：本类只做"调用即生效"的业务读写，框架不会在用例收尾时
 * 自动清理这些键。尤其注意：{@code context.storageState()} 快照包含 origins[].localStorage，
 * 本类写入的 localStorage 会进入会话快照并在后续用例恢复 session storageState 时被重新注入；
 * 若写入了登录态 / 令牌等会话键，调用方需自行保证会话键安全（用完显式 {@code removeLocalStorageItem}
 * 或由业务自己的会话策略管理），框架不替业务判断哪些键属于会话。
 *
 * <p>安全降级：JS 内部一律 try/catch。跨域 / SecurityError / 隐私模式下读取返回空
 * （{@code null} / 空列表 / {@code false}），写入与删除退化为 no-op，不把浏览器安全策略问题
 * 升级成用例失败。
 */
public final class BrowserStorage {

    private static final String LOCAL = "local";
    private static final String SESSION = "session";

    /** 参数三元组固定为 [area, key, value]；无 value 的操作占位传空串，保持 List.of 非 null。 */
    private static final String GET = """
            ([area, key, value]) => {
              try {
                const store = area === 'local' ? window.localStorage : window.sessionStorage;
                const found = store.getItem(key);
                return found === null ? null : String(found);
              } catch (e) { return null; }
            }
            """;

    private static final String SET = """
            ([area, key, value]) => {
              try {
                const store = area === 'local' ? window.localStorage : window.sessionStorage;
                store.setItem(key, value);
                return true;
              } catch (e) { return false; }
            }
            """;

    private static final String REMOVE = """
            ([area, key, value]) => {
              try {
                const store = area === 'local' ? window.localStorage : window.sessionStorage;
                store.removeItem(key);
                return true;
              } catch (e) { return false; }
            }
            """;

    private static final String CLEAR = """
            ([area, key, value]) => {
              try {
                const store = area === 'local' ? window.localStorage : window.sessionStorage;
                store.clear();
                return true;
              } catch (e) { return false; }
            }
            """;

    private static final String KEYS = """
            ([area, key, value]) => {
              try {
                const store = area === 'local' ? window.localStorage : window.sessionStorage;
                const result = [];
                for (let i = 0; i < store.length; i++) {
                  const k = store.key(i);
                  if (k !== null) result.push(k);
                }
                return result;
              } catch (e) { return []; }
            }
            """;

    private static final String CONTAINS = """
            ([area, key, value]) => {
              try {
                const store = area === 'local' ? window.localStorage : window.sessionStorage;
                return store.getItem(key) !== null;
              } catch (e) { return false; }
            }
            """;

    private BrowserStorage() {
    }

    private static String key(String key) {
        return Objects.requireNonNull(key, "storage key must not be null");
    }

    private static Object evaluate(BasePage bp, String script, String area, String key, String value) {
        if (bp == null) {
            throw new IllegalArgumentException("BasePage must not be null when accessing browser storage");
        }
        Page page = bp.getPage();
        // 禁止把 key/value 拼进脚本：三个槽位一律参数绑定，调用形态固定为 List.of(area, key, value)。
        return page.evaluate(script, List.of(area, key, value));
    }

    private static String stringValue(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }

    private static List<String> stringList(Object raw) {
        if (!(raw instanceof List<?> values)) {
            return List.of();
        }
        List<String> result = new ArrayList<>(values.size());
        for (Object value : values) {
            if (value != null) {
                result.add(String.valueOf(value));
            }
        }
        return result;
    }

    // ==================== localStorage ====================

    public static String getLocalStorageItem(BasePage bp, String key) {
        return stringValue(evaluate(bp, GET, LOCAL, key(key), ""));
    }

    public static void setLocalStorageItem(BasePage bp, String key, String value) {
        evaluate(bp, SET, LOCAL, key(key), Objects.requireNonNull(value, "storage value must not be null"));
    }

    public static void removeLocalStorageItem(BasePage bp, String key) {
        evaluate(bp, REMOVE, LOCAL, key(key), "");
    }

    public static void clearLocalStorage(BasePage bp) {
        evaluate(bp, CLEAR, LOCAL, "", "");
    }

    public static List<String> localStorageKeys(BasePage bp) {
        return stringList(evaluate(bp, KEYS, LOCAL, "", ""));
    }

    public static boolean containsLocalStorageItem(BasePage bp, String key) {
        return Boolean.TRUE.equals(evaluate(bp, CONTAINS, LOCAL, key(key), ""));
    }

    // ==================== sessionStorage ====================

    public static String getSessionStorageItem(BasePage bp, String key) {
        return stringValue(evaluate(bp, GET, SESSION, key(key), ""));
    }

    public static void setSessionStorageItem(BasePage bp, String key, String value) {
        evaluate(bp, SET, SESSION, key(key), Objects.requireNonNull(value, "storage value must not be null"));
    }

    public static void removeSessionStorageItem(BasePage bp, String key) {
        evaluate(bp, REMOVE, SESSION, key(key), "");
    }

    public static void clearSessionStorage(BasePage bp) {
        evaluate(bp, CLEAR, SESSION, "", "");
    }

    public static List<String> sessionStorageKeys(BasePage bp) {
        return stringList(evaluate(bp, KEYS, SESSION, "", ""));
    }

    public static boolean containsSessionStorageItem(BasePage bp, String key) {
        return Boolean.TRUE.equals(evaluate(bp, CONTAINS, SESSION, key(key), ""));
    }
}
