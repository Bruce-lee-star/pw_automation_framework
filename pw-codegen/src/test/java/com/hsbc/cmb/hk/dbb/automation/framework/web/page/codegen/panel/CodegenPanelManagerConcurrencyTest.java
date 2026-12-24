package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.panel;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 面板进程回收与会话句柄绑定的并发边界回归（无需真实 Playwright 进程）：
 * 状态、进程与 {@code activeHandle} 必须在同一把 {@code lifecycleLock} 下迁移，
 * 且关窗/flush 回收不得误伤另一个进程上的新会话。
 */
public class CodegenPanelManagerConcurrencyTest {

    private static final String IDLE_PROP = "codegen.panel.idle.timeout.minutes";
    private String previousIdle;

    @After
    public void restore() {
        if (previousIdle == null) {
            System.clearProperty(IDLE_PROP);
        } else {
            System.setProperty(IDLE_PROP, previousIdle);
        }
    }

    /** 旧进程迟到的 onClose 事件不得释放新进程刚绑定的会话句柄。 */
    @Test
    public void stalePageCloseDoesNotReleaseNewSession() throws Exception {
        CodegenPanelManager manager = newManager();
        Page oldPage = fakePage();
        Page newPage = fakePage();
        CodegenPanelManager.PanelProcess oldProcess = newPanelProcess(manager, oldPage);
        CodegenPanelManager.PanelProcess newProcess = newPanelProcess(manager, newPage);
        CodegenPanelHandle newHandle = new CodegenPanelHandle(manager, newPage);
        AtomicBoolean callbackRan = new AtomicBoolean(false);
        newHandle.onClose(() -> callbackRan.set(true));

        setField(manager, "state", CodegenPanelManager.State.READY);
        setField(manager, "process", newProcess);
        setField(manager, "activeHandle", newHandle);

        manager.onPageClosed(oldProcess);

        assertSame("新会话句柄必须保持绑定", newHandle, getField(manager, "activeHandle"));
        assertFalse("旧进程关闭事件不得标记新句柄已释放", newHandle.isReleased());
        assertFalse("旧进程关闭事件不得触发新会话回调", callbackRan.get());
        assertSame("新进程仍应为当前进程", newProcess, getField(manager, "process"));
        assertEquals(CodegenPanelManager.State.READY, getField(manager, "state"));
    }

    /** 强制回收进程时必须同步标记活跃句柄已释放，避免异步推送继续访问已关闭页面。 */
    @Test
    public void shutdownProcessMarksActiveHandleReleased() throws Exception {
        CodegenPanelManager manager = newManager();
        Page page = fakePage();
        CodegenPanelManager.PanelProcess process = newPanelProcess(manager, page);
        CodegenPanelHandle handle = new CodegenPanelHandle(manager, page);
        setField(manager, "state", CodegenPanelManager.State.READY);
        setField(manager, "process", process);
        setField(manager, "activeHandle", handle);

        manager.shutdownProcess();

        assertTrue("被强制回收的会话句柄必须置为 released", handle.isReleased());
        assertNull(getField(manager, "activeHandle"));
        assertNull(getField(manager, "process"));
        assertEquals(CodegenPanelManager.State.IDLE, getField(manager, "state"));
    }

    /** open 绑定句柄必须持有 lifecycleLock，不能与 idle/强制回收的 activeHandle 迁移交错。 */
    @Test
    public void openBindsActiveHandleUnderLifecycleLock() throws Exception {
        previousIdle = System.getProperty(IDLE_PROP);
        System.setProperty(IDLE_PROP, "0");   // 不启动 watchdog 线程
        CodegenPanelManager manager = newManager();
        Page page = fakePage();
        CodegenPanelManager.PanelProcess process = newPanelProcess(manager, page);
        setField(manager, "state", CodegenPanelManager.State.READY);
        setField(manager, "process", process);
        Object lifecycleLock = getField(manager, "lifecycleLock");

        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<CodegenPanelHandle> bound = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread opener = new Thread(() -> {
            started.countDown();
            try {
                bound.set(manager.open(Path.of("panel.html").toAbsolutePath(), null, null, "chromium"));
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "test-panel-open");

        synchronized (lifecycleLock) {
            opener.start();
            assertTrue(started.await(2, TimeUnit.SECONDS));
            opener.join(200);
            assertTrue("持 lifecycleLock 期间 open 不得完成句柄绑定", opener.isAlive());
            assertNull("持 lifecycleLock 期间 activeHandle 不得被写入", getField(manager, "activeHandle"));
        }
        opener.join(3_000);
        assertFalse("open 线程应已结束", opener.isAlive());
        assertNull("open 不应异常退出", failure.get());
        assertNotNull("open 应返回会话句柄", bound.get());
        assertSame("绑定完成后 activeHandle 应为新句柄", bound.get(), getField(manager, "activeHandle"));
        manager.release(bound.get());
    }

    private static CodegenPanelManager newManager() throws Exception {
        Constructor<CodegenPanelManager> ctor = CodegenPanelManager.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    private static CodegenPanelManager.PanelProcess newPanelProcess(CodegenPanelManager manager, Page page)
            throws Exception {
        Constructor<CodegenPanelManager.PanelProcess> ctor =
                CodegenPanelManager.PanelProcess.class.getDeclaredConstructor(
                        CodegenPanelManager.class, Playwright.class, BrowserContext.class, Page.class,
                        HttpServer.class, Path.class, ScheduledExecutorService.class);
        ctor.setAccessible(true);
        return ctor.newInstance(manager, null, null, page, null, null, null);
    }

    private static Page fakePage() {
        return (Page) Proxy.newProxyInstance(
                CodegenPanelManagerConcurrencyTest.class.getClassLoader(),
                new Class<?>[]{Page.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "isClosed":
                            return false;
                        case "url":
                            return "http://127.0.0.1/panel.html";
                        case "toString":
                            return "FakePanelPage";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0d;
        if (type == float.class) return 0f;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return '\0';
        return null;
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}