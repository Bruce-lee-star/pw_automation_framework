package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

import com.hsbc.cmb.hk.dbb.automation.framework.core.context.TestContextHolder;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** {@link ClientCertificateManager} 的 per-thread 存储、重建标记与清理契约。 */
public class ClientCertificateManagerTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final ClientCertificateManager manager = ClientCertificateManager.getInstance();

    @Before
    public void cleanBefore() {
        manager.clearAllThreadLocals();
        CustomOptionsManager.removeAllThreadLocals();
    }

    @After
    public void cleanAfter() {
        manager.clearAllThreadLocals();
        CustomOptionsManager.removeAllThreadLocals();
    }

    private ClientCertificateSpec spec(String origin) throws Exception {
        Path cert = folder.newFile("cert-" + origin.hashCode() + ".pem").toPath();
        Path key = folder.newFile("key-" + origin.hashCode() + ".pem").toPath();
        return new ClientCertificateSpec(origin, cert, key, null, SecretValue.of("pw"));
    }

    @Test
    public void setReplacesSpecAndMarksCustomContextOptions() throws Exception {
        ClientCertificateSpec first = spec("https://one.example.com");
        ClientCertificateSpec second = spec("https://two.example.com");

        manager.set(first);
        manager.set(second);

        assertEquals(1, manager.get().size());
        assertEquals("https://two.example.com", manager.get().get(0).origin());
        assertTrue(manager.hasPending());
        assertEquals("set 必须与 CustomOptionsManager 一致置位重建标记",
                Boolean.TRUE, CustomOptionsManager.getInstance().isCustomContextOptionsFlag());
    }

    @Test
    public void addAppendsAndClearRemoves() throws Exception {
        manager.add(spec("https://one.example.com"));
        manager.add(spec("https://two.example.com"));

        List<ClientCertificateSpec> specs = manager.get();
        assertEquals(2, specs.size());
        assertEquals("https://one.example.com", specs.get(0).origin());
        try {
            specs.add(spec("https://three.example.com"));
            fail("get() 必须返回不可变快照");
        } catch (UnsupportedOperationException expected) {
            // 快照不可变，防止外部调用方绕过重建语义偷改状态
        }

        manager.clear();
        assertFalse(manager.hasPending());
        assertTrue(manager.get().isEmpty());
    }

    @Test
    public void nullSpecFailsFast() {
        try {
            manager.set(null);
            fail("null spec 必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            assertFalse(manager.hasPending());
        }
    }

    @Test
    public void stateIsIsolatedPerThread() throws Exception {
        ClientCertificateSpec mainSpec = spec("https://main.example.com");
        manager.set(mainSpec);

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                assertFalse("子线程不得继承主线程的证书 spec", manager.hasPending());
                assertTrue(manager.get().isEmpty());
                manager.set(spec("https://worker.example.com"));
                assertTrue(manager.hasPending());
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                TestContextHolder.resetForCurrentThread();
            }
        });
        worker.start();
        worker.join();

        assertNull("子线程断言失败", failure.get());
        assertEquals("子线程写入不得回灌主线程", "https://main.example.com", manager.get().get(0).origin());
        assertEquals(1, manager.get().size());
    }

    @Test
    public void diagnosticsDoNotLeakPassphrase() throws Exception {
        manager.set(spec("https://one.example.com"));
        assertFalse(manager.get().toString().contains("pw"));
    }
}
