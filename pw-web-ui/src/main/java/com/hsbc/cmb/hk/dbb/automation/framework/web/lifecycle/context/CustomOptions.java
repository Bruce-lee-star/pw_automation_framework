package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context.CustomOptionsManager;

import com.microsoft.playwright.options.ColorScheme;
import com.microsoft.playwright.options.Geolocation;

import java.nio.file.Path;
import java.util.List;

/**
 * 自定义 Context 选项 —— <b>门面契约接口</b>。
 *
 * <p>由 {@link PlaywrightManager#customOptions()} 返回，是业务与框架代码操作「per-thread 自定义 Context 选项」
 * 的<b>唯一抽象</b>。具体实现为 {@link CustomOptionsManager}（单例）。
 * 返回此接口而非具体类，使调用方依赖抽象（面向接口编程），并隔离具体类内部的生命周期控制
 * （如 {@code removeAllThreadLocals()}，包级私有，不对业务暴露）。</p>
 *
 * <p><b>语义约束（与实现一致）</b>：所有 setter 写入本线程 {@code TestContextHolder} 中的自定义选项，
 * 并触发延迟 Context 重建（下次 {@link PlaywrightManager#getContext()} 生效），不会污染其它线程；
 * 典型用法为会话恢复（{@code setStorageState/Path}）与场景级设备仿真（{@code setLocale/setViewportSize}）。
 * 请在导航前设置。</p>
 */
public interface CustomOptions {

    // ========== 获取方法 ==========

    Path getStorageStatePath();

    String getStorageState();

    String getLocale();

    String getTimezoneId();

    String getUserAgent();

    @SuppressWarnings("unchecked")
    List<String> getPermissions();

    Geolocation getGeolocation();

    Integer getDeviceScaleFactor();

    Boolean getIsMobile();

    Boolean getHasTouch();

    ColorScheme getColorScheme();

    /**
     * 强制颜色模式（{@code active} / {@code none}，大小写不敏感）。
     *
     * <p>框架以字符串承载，避免公开签名依赖 {@code com.microsoft.playwright.options}；
     * 实际解析为 Playwright 枚举发生在 Context 创建时。{@code null} / 空白表示不覆盖配置。</p>
     */
    String getForcedColors();

    /**
     * 对比度模式（{@code no-preference} / {@code more}，大小写不敏感）。
     *
     * <p>语义同 {@link #getForcedColors()}：公开签名只暴露字符串，解析在 Context 创建时完成。</p>
     */
    String getContrast();

    Integer getViewportWidth();

    Integer getViewportHeight();

    Boolean isCustomContextOptionsFlag();

    Boolean getProxyEnabled();

    // ========== 设置方法（落 per-thread TestContext，触发延迟 Context 重建）==========

    CustomOptions setStorageStatePath(Path storageStatePath);

    CustomOptions setStorageState(String storageState);

    /**
     * 仅写入 storageState（<b>不</b>触发重建、<b>不</b>置 flag）。
     * 供「就地换会话」在已有 Context 上经 {@code BrowserContext.setStorageState} 直接应用后，
     * 同步 customOptions 与当前 Context 一致，避免后续因其它自定义配置触发重建时丢失本次会话。
     */
    CustomOptions setStorageStateWithoutRebuild(String storageState);

    /**
     * 同 {@link #setStorageStateWithoutRebuild(String)}，接受 storageState 文件路径。
     */
    CustomOptions setStorageStatePathWithoutRebuild(Path storageStatePath);

    CustomOptions setLocale(String locale);

    CustomOptions setTimezone(String timezoneId);

    CustomOptions setUserAgent(String userAgent);

    CustomOptions setPermissions(List<String> permissions);

    CustomOptions setGeolocation(double latitude, double longitude);

    CustomOptions setDeviceScaleFactor(double deviceScaleFactor);

    CustomOptions setIsMobile(boolean isMobile);

    CustomOptions setHasTouch(boolean hasTouch);

    CustomOptions setColorScheme(ColorScheme colorScheme);

    /**
     * 设置强制颜色模式（{@code active} / {@code none}；null 或空白表示清除覆盖）。
     * 非法值在下次 Context 创建解析时 fail-fast，不静默降级。
     */
    CustomOptions setForcedColors(String forcedColors);

    /**
     * 设置对比度模式（{@code no-preference} / {@code more}；null 或空白表示清除覆盖）。
     * 非法值在下次 Context 创建解析时 fail-fast，不静默降级。
     */
    CustomOptions setContrast(String contrast);

    CustomOptions setViewportSize(int width, int height);

    CustomOptions setProxyEnabled(Boolean enabled);

    /**
     * 停止应用自定义选项（仅置标志位为 false，不清除已设置的 per-thread 值）。
     * 要彻底释放请依赖 Scenario 结束的框架自动清理。
     *
     * @return this，支持链式调用
     */
    CustomOptions disableCustomOptions();

    /**
     * 清空自定义选项（与 master 分支同名方法的调用形态保持一致）。
     *
     * <p>语义说明：master 的 {@code clearAll()} 只把 {@code customContextOptionsFlag} 置回 false
     * （<b>不</b>清 storageState 等其它 per-thread 值），本默认实现委托 {@link #disableCustomOptions()}，
     * 语义完全等同；确需彻底复位请用 {@code CustomOptionsManager.removeAllThreadLocals()}。
     */
    default CustomOptions clearAll() {
        return disableCustomOptions();
    }
}