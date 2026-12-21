package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ContextKey;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.TestContextHolder;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightRuntime;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * TLS 客户端证书的 per-thread 一次性规格持有者（公开签名不出现 {@code com.microsoft.playwright} 类型）。
 *
 * <p><b>为什么必须重建 Context</b>：Playwright 1.65 的 {@code clientCertificates} 只能在
 * {@code Browser.NewContextOptions} 建 Context 时设置，无法对已存在的 Context 追加。故 {@link #set} /
 * {@link #add} 与 {@link CustomOptionsManager} 的自定义选项保持同一语义：写入 TestContext 后置位
 * customContextOptionsFlag，并调用 {@code ContextRegistry.scheduleContextRebuild()} 关闭当前 Context，
 * 下次建 Context 时由 {@code PlaywrightContextManager.configureCustomContextOptions} 消费本类 spec
 * （优先于配置里的默认证书）。本类只标记/调度，不直接触碰驱动对象。</p>
 *
 * <p>用例边界由 {@code PlaywrightLifecycleBridge.cleanupThreadLocals} 调用
 * {@link #clearAllThreadLocals()} 清理，避免跨用例泄漏证书/口令引用。</p>
 */
public final class ClientCertificateManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(ClientCertificateManager.class);

    @SuppressWarnings("unchecked")
    private static final ContextKey<List<ClientCertificateSpec>> SPECS_KEY =
            ContextKey.ofRaw("clientCertificateManager.specs", List.class);

    private static final ClientCertificateManager INSTANCE = new ClientCertificateManager();

    private ClientCertificateManager() {
    }

    @SuppressFBWarnings(value = "MS_EXPOSE_REP",
            justification = "Stateless per-thread facade; all mutable state lives in TestContextHolder, not on the singleton")
    public static ClientCertificateManager getInstance() {
        return INSTANCE;
    }

    /** 替换为单个 spec（语义与 CustomOptionsManager 的 set 一致：置位 flag + 触发重建）。 */
    public void set(ClientCertificateSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("ClientCertificateSpec must not be null");
        }
        TestContextHolder.get().set(SPECS_KEY, List.of(spec));
        markAndRebuild();
        LOGGER.debug("Client certificate spec set (origin={})", spec.origin());
    }

    /** 追加一个 spec（多 origin 场景）；同样触发重建。 */
    public void add(ClientCertificateSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("ClientCertificateSpec must not be null");
        }
        List<ClientCertificateSpec> current = TestContextHolder.get().get(SPECS_KEY);
        List<ClientCertificateSpec> updated = current == null
                ? new ArrayList<>() : new ArrayList<>(current);
        updated.add(spec);
        TestContextHolder.get().set(SPECS_KEY, List.copyOf(updated));
        markAndRebuild();
        LOGGER.debug("Client certificate spec added (origin={})", spec.origin());
    }

    /** 清空本线程证书规格；不改动 CustomOptionsManager 的其它自定义选项。 */
    public void clear() {
        TestContextHolder.get().remove(SPECS_KEY);
    }

    /** 生命周期清理入口（与 CustomOptionsManager.removeAllThreadLocals 同级）。 */
    public void clearAllThreadLocals() {
        clear();
    }

    /** 当前线程证书规格快照（不可变；为空表示无自定义证书）。 */
    public List<ClientCertificateSpec> get() {
        List<ClientCertificateSpec> specs = TestContextHolder.get().get(SPECS_KEY);
        return specs == null ? List.of() : List.copyOf(specs);
    }

    public boolean hasPending() {
        return !get().isEmpty();
    }

    private static void markAndRebuild() {
        CustomOptionsManager.getInstance().enableCustomOptions();
        PlaywrightRuntime.instance().contextRegistry.scheduleContextRebuild();
    }
}
