package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.DefaultRouteBinder;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallImpl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.RouteBinder;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.RouteBinderRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallRegistry;
import org.junit.After;
import org.junit.Test;

import java.util.ServiceLoader;

import static org.junit.Assert.assertTrue;

/**
 * META-INF/services 注册与当前包名一致：防止包名去 V2 后遗留旧服务文件名，
 * 导致 SPI 静默回退到内置默认实现。
 */
public class RouteSpiRegistrationTest {

    @After
    public void resetRegistries() {
        RouteRuntimeFactoryRegistry.reset();
        RouteBinderRegistry.reset();
        GuardedDriverCallRegistry.reset();
    }

    private static <T> T firstProvider(Class<T> spi) {
        for (T provider : ServiceLoader.load(spi)) {
            return provider;
        }
        return null;
    }

    @Test
    public void runtimeFactoryIsRegisteredOnClasspath() {
        RouteRuntimeFactory factory = firstProvider(RouteRuntimeFactory.class);
        assertTrue("RouteRuntimeFactory SPI 必须解析到 DefaultRouteRuntimeFactory",
                DefaultRouteRuntimeFactory.class.isInstance(factory));
        assertTrue("registry 必须解析到 SPI 默认实现",
                DefaultRouteRuntimeFactory.class.isInstance(RouteRuntimeFactoryRegistry.instance()));
    }

    @Test
    public void routeBinderIsRegisteredOnClasspath() {
        RouteBinder binder = firstProvider(RouteBinder.class);
        assertTrue("RouteBinder SPI 必须解析到 DefaultRouteBinder",
                DefaultRouteBinder.class.isInstance(binder));
        assertTrue("registry 必须解析到 SPI 默认实现",
                DefaultRouteBinder.class.isInstance(RouteBinderRegistry.instance()));
    }

    @Test
    public void guardedDriverCallIsRegisteredOnClasspath() {
        GuardedDriverCall guard = firstProvider(GuardedDriverCall.class);
        assertTrue("GuardedDriverCall SPI 必须解析到 GuardedDriverCallImpl",
                GuardedDriverCallImpl.class.isInstance(guard));
        assertTrue("registry 必须解析到 SPI 默认实现",
                GuardedDriverCallImpl.class.isInstance(GuardedDriverCallRegistry.instance()));
    }
}