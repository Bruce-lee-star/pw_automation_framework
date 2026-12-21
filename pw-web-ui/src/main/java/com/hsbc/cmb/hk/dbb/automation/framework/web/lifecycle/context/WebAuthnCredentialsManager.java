package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ContextKey;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.TestContextHolder;

import java.util.ArrayList;
import java.util.List;

/**
 * WebAuthn 虚拟凭据的 per-thread 一次性规格持有者（公开签名不出现 {@code com.microsoft.playwright} 类型）。
 *
 * <p>业务通过 {@link #installGenerated(String)} / {@link #add(WebAuthnCredentialSpec)} 提交 spec，
 * 下次建 Context 时由 {@code PlaywrightContextManager.enableWebAuthn} 按 spec 调用驱动的
 * {@code credentials().create(...)} 并统一 {@code install()}。create 只是播种，install 才生效；
 * 本框架无整体卸载，故状态在一次建 Context 后由 {@link #drain()} / {@link #clearAllThreadLocals()} 消费/清理，
 * 防止跨用例泄漏。</p>
 */
public final class WebAuthnCredentialsManager {

    @SuppressWarnings("unchecked")
    private static final ContextKey<List<WebAuthnCredentialSpec>> SPECS_KEY =
            ContextKey.ofRaw("webAuthnCredentialsManager.specs", List.class);

    @SuppressWarnings("unchecked")
    private static final ContextKey<List<String>> DELETE_IDS_KEY =
            ContextKey.ofRaw("webAuthnCredentialsManager.deleteIds", List.class);

    private static final WebAuthnCredentialsManager INSTANCE = new WebAuthnCredentialsManager();

    private WebAuthnCredentialsManager() {
    }

    public static WebAuthnCredentialsManager getInstance() {
        return INSTANCE;
    }

    /** 提交一个「生成 P-256 discoverable credential」spec（只给 rpId）。 */
    public void installGenerated(String rpId) {
        add(WebAuthnCredentialSpec.generated(rpId));
    }

    /** 提交一个 spec（生成或导入）。 */
    public void add(WebAuthnCredentialSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("WebAuthnCredentialSpec must not be null");
        }
        List<WebAuthnCredentialSpec> current = TestContextHolder.get().get(SPECS_KEY);
        List<WebAuthnCredentialSpec> updated = current == null
                ? new ArrayList<>() : new ArrayList<>(current);
        updated.add(spec);
        TestContextHolder.get().set(SPECS_KEY, List.copyOf(updated));
    }

    /**
     * 标记删除指定 id 的凭据：先移除尚未播种的同 id spec，再登记驱动级 {@code credentials.delete(id)}。
     * 下次建 Context 时在 create/install 之后调用；本类不持有驱动对象。
     */
    public void delete(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("WebAuthn credential id must not be blank");
        }
        List<WebAuthnCredentialSpec> current = TestContextHolder.get().get(SPECS_KEY);
        if (current != null && current.stream().anyMatch(spec -> id.equals(spec.id()))) {
            TestContextHolder.get().set(SPECS_KEY,
                    current.stream().filter(spec -> !id.equals(spec.id())).toList());
        }
        List<String> deletes = TestContextHolder.get().get(DELETE_IDS_KEY);
        List<String> updated = deletes == null ? new ArrayList<>() : new ArrayList<>(deletes);
        if (!updated.contains(id)) {
            updated.add(id);
        }
        TestContextHolder.get().set(DELETE_IDS_KEY, List.copyOf(updated));
    }

    /** 当前线程待播种 spec 快照（不可变）。 */
    public List<WebAuthnCredentialSpec> get() {
        List<WebAuthnCredentialSpec> specs = TestContextHolder.get().get(SPECS_KEY);
        return specs == null ? List.of() : List.copyOf(specs);
    }

    /** 取走并清空待播种 spec（一次性语义）。 */
    public List<WebAuthnCredentialSpec> drain() {
        List<WebAuthnCredentialSpec> specs = get();
        clear();
        return specs;
    }

    /** 取走并清空待删除 id（一次性语义；公开签名仍是框架类型）。 */
    public List<String> drainDeletions() {
        List<String> ids = TestContextHolder.get().get(DELETE_IDS_KEY);
        TestContextHolder.get().remove(DELETE_IDS_KEY);
        return ids == null ? List.of() : List.copyOf(ids);
    }

    public boolean hasPending() {
        List<String> deletes = TestContextHolder.get().get(DELETE_IDS_KEY);
        return !get().isEmpty() || (deletes != null && !deletes.isEmpty());
    }

    /** 清空本线程全部 WebAuthn 状态（spec 与待删除 id）。 */
    public void clearAllThreadLocals() {
        clear();
    }

    private void clear() {
        TestContextHolder.get().remove(SPECS_KEY);
        TestContextHolder.get().remove(DELETE_IDS_KEY);
    }
}
