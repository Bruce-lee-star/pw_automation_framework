package com.hsbc.cmb.hk.dbb.automation.framework.api.host;

import com.hsbc.cmb.hk.dbb.automation.framework.api.config.ApiConfigPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.api.config.ApiFrameworkConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.api.config.ConfigProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.api.utility.Constants;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * base URI 的<b>唯一解析器</b>。
 *
 * <p>背景（评审 C-1）：{@code Entity()} 无参构造原先直接读 {@code api.base.uri.default}，
 * 绕开了 {@code APIResources.BASE_URI} 里的 {@code FULL_HOST_URL} 覆盖入口。两者在正常配置下同叶
 * 等价，但任何裸 {@code new Entity()} 的代码（第三方扩展、测试夹具）都会静默丢掉 Host 覆盖。
 * 现将两条构造路径统一到本类，覆盖入口只剩 {@code FULL_HOST_URL} 一个（不变量 I3）。</p>
 *
 * <p><b>空白串口径</b>：{@code FULL_HOST_URL="  "} 原先会被当成 Host 使用（上游只判 null/empty），
 * 属既有隐患。本类把它按未设置处理并 WARN，避免把空白 Host 带进请求。</p>
 */
public final class ApiHostResolver {

    private static final Logger LOGGER = LoggerFactory.getLogger(ApiHostResolver.class);

    private ApiHostResolver() {
    }

    /**
     * 当前生效的 base URI。
     *
     * <p>优先级：{@code FULL_HOST_URL}（系统属性 → 环境变量 → 配置文件）→ {@code api.base.uri.default}。
     * 非空覆盖值经 {@code trim} 返回，避免尾随空格进入 URL。</p>
     *
     * @return 生效的 base URI，可能是空串（配置缺失时与既有行为一致）
     */
    public static String currentBaseUri() {
        String override = ConfigReader.getProperty(Constants.FULL_HOST_URL);
        if (override != null) {
            String trimmed = override.trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
            if (!override.isEmpty()) {
                LOGGER.warn("[ApiHostResolver] FULL_HOST_URL is blank -> treated as unset; "
                        + "falling back to api.base.uri.default");
            }
        }
        try {
            String resolved = ConfigProvider.getConfig(ApiConfigPaths.API_BASE_URI)
                    .getString(ApiConfigPaths.DEFAULT);
            return resolved == null ? "" : resolved.trim();
        } catch (RuntimeException ex) {
            // 类型写错（如把 api.base.uri 写成字符串）时 Typesafe 抛的是难读的 ConfigException；
            // 这里给出可读报错并回落到既有默认值口径，不向上冒 Typesafe 异常。
            LOGGER.warn("[ApiHostResolver] failed to resolve api.base.uri.default ({}); "
                    + "falling back to ApiFrameworkConfig default", ex.toString());
            return ApiFrameworkConfig.getDefaultBaseUri();
        }
    }

    /** {@code FULL_HOST_URL} 是否给出了<b>有效</b>（非 null、非空白）覆盖值。 */
    public static boolean overridePresent() {
        String override = ConfigReader.getProperty(Constants.FULL_HOST_URL);
        return override != null && !override.trim().isEmpty();
    }
}