package com.hsbc.cmb.hk.dbb.automation.framework.api.domain.enums;

import com.hsbc.cmb.hk.dbb.automation.framework.api.config.ApiConfigPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.api.config.ConfigProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.api.host.ApiHostResolver;

public enum APIResources {

    BASE_URI{
        /**
         * 单一实现委托 {@link ApiHostResolver}：{@code FULL_HOST_URL} → {@code api.base.uri.default}。
         * 与 {@code Entity()} 无参构造共用同一条解析路径（修 C-1）。
         */
        @Override
        public String toString() {
            return ApiHostResolver.currentBaseUri();
        }
    },

    BASE_PATH{
        @Override
        public String toString() {
            return ConfigProvider.getConfig(ApiConfigPaths.API_BASE_PATH).getString(ApiConfigPaths.DEFAULT);
        }
    }
}