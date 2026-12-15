package com.hsbc.cmb.hk.dbb.automation.framework.api.domain.enums;

import com.hsbc.cmb.hk.dbb.automation.framework.api.config.ApiConfigPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.api.config.ConfigProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.api.utility.Constants;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader;

public enum APIResources {

    BASE_URI{
        @Override
        public String toString() {
            String baseUri = ConfigReader.getProperty(Constants.FULL_HOST_URL);
            if (baseUri == null || baseUri.isEmpty()) {
                baseUri = ConfigProvider.getConfig(ApiConfigPaths.API_BASE_URI).getString(ApiConfigPaths.DEFAULT);
            }
            return baseUri;
        }
    },

    BASE_PATH{
        @Override
        public String toString() {
            return ConfigProvider.getConfig(ApiConfigPaths.API_BASE_PATH).getString(ApiConfigPaths.DEFAULT);
        }
    }
}