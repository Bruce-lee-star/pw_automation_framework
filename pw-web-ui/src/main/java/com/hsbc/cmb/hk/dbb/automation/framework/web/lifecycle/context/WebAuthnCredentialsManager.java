package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context;

import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ContextKey;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.TestContextHolder;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightRuntime;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Credentials;
import com.microsoft.playwright.options.VirtualCredential;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * WebAuthn 虚拟凭据的 per-thread 一次性规格持有者（公开签名不出现 {@code com.microsoft.playwright} 类型）。
 *
 * <p>业务通过 {@link #installGenerated(String)} / {@link #add(WebAuthnCredentialSpec)} 提交 spec，
 * 本类立即调度 Context 重建；下次建 Context 时由 {@code PlaywrightContextManager.enableWebAuthn}
 * 按 spec 调用驱动的 {@code credentials().create(...)} 并统一 {@code install()}。create 只是播种，
 * install 才生效；建 Context 成功后由 {@link #drain()} / {@link #drainDeletions()} 消费，
 * 失败路径不清空，避免业务重试时静默丢失凭据。</p>
 *
 * <p>{@link #capture(String)} 把页面已注册的凭据读回为框架 DTO（私钥封装在 {@link SecretValue}），
 * {@link #addCaptured(WebAuthnCredentialView)} 可在后续 Context 重新播种。storage state 导出统一
 * 走 {@link #exportStorageState(Path)}，显式包含凭据，不在日志中回显路径或密钥。</p>
 */
public final class WebAuthnCredentialsManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(WebAuthnCredentialsManager.class);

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

    /** 提交一个 spec（生成或导入），并调度 Context 重建使其立即生效。 */
    public void add(WebAuthnCredentialSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("WebAuthnCredentialSpec must not be null");
        }
        List<WebAuthnCredentialSpec> current = TestContextHolder.get().get(SPECS_KEY);
        List<WebAuthnCredentialSpec> updated = current == null
                ? new ArrayList<>() : new ArrayList<>(current);
        updated.add(spec);
        TestContextHolder.get().set(SPECS_KEY, List.copyOf(updated));
        markAndRebuild();
        LOGGER.debug("WebAuthn credential spec added (rpId={}, mode={})",
                spec.rpId(), spec.isGenerated() ? "GENERATED" : "IMPORTED");
    }

    /**
     * 标记删除指定 id 的凭据：先移除尚未播种的同 id spec，再登记驱动级 {@code credentials.delete(id)}。
     * 同样调度 Context 重建，确保删除对下一条用例立即生效。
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
        markAndRebuild();
    }

    /** 当前线程待播种 spec 快照（不可变）。 */
    public List<WebAuthnCredentialSpec> get() {
        List<WebAuthnCredentialSpec> specs = TestContextHolder.get().get(SPECS_KEY);
        return specs == null ? List.of() : List.copyOf(specs);
    }

    /** 当前线程待删除 id 快照（不可变）。 */
    public List<String> getDeletions() {
        List<String> ids = TestContextHolder.get().get(DELETE_IDS_KEY);
        return ids == null ? List.of() : List.copyOf(ids);
    }

    /** 取走并清空待播种 spec（一次性语义）。 */
    public List<WebAuthnCredentialSpec> drain() {
        List<WebAuthnCredentialSpec> specs = get();
        TestContextHolder.get().remove(SPECS_KEY);
        return specs;
    }

    /** 取走并清空待删除 id（一次性语义；公开签名仍是框架类型）。 */
    public List<String> drainDeletions() {
        List<String> ids = getDeletions();
        TestContextHolder.get().remove(DELETE_IDS_KEY);
        return ids;
    }

    /**
     * 从当前 Context 的虚拟认证器读回凭据。业务只看到框架 DTO，不接触 Playwright 类型。
     *
     * @param rpId 可选，仅读取指定 relying party；null/空白表示全部
     */
    public List<WebAuthnCredentialView> capture(String rpId) {
        BrowserContext context = currentContext();
        if (context == null) {
            throw new IllegalStateException("No active BrowserContext to capture WebAuthn credentials");
        }
        Credentials.GetOptions options = new Credentials.GetOptions();
        if (rpId != null && !rpId.isBlank()) {
            options.setRpId(rpId.trim());
        }
        List<VirtualCredential> captured = context.credentials().get(options);
        List<WebAuthnCredentialView> views = new ArrayList<>();
        if (captured != null) {
            for (VirtualCredential credential : captured) {
                views.add(new WebAuthnCredentialView(
                        credential.rpId, credential.id, credential.userHandle,
                        SecretValue.of(credential.privateKey), credential.publicKey,
                        credential.signCount));
            }
        }
        LOGGER.debug("WebAuthn credentials captured (count={}, rpId={})", views.size(),
                rpId == null || rpId.isBlank() ? "ALL" : rpId);
        return List.copyOf(views);
    }

    /** 把捕获到的凭据转为可重新播种的 spec；私钥继续由 SecretValue 承载。 */
    public void addCaptured(WebAuthnCredentialView view) {
        if (view == null) {
            throw new IllegalArgumentException("WebAuthnCredentialView must not be null");
        }
        add(new WebAuthnCredentialSpec(view.rpId(), view.id(), view.userHandle(),
                view.privateKey(), view.publicKey(), view.signCount()));
    }

    /**
     * 导出当前 Context 的 storage state，并显式包含 WebAuthn 凭据（含私钥/签名计数器）。
     * 文件本身是敏感产物，框架只记录是否成功，不回显路径或内容。
     */
    public void exportStorageState(Path path) {
        if (path == null) {
            throw new IllegalArgumentException("storage state path must not be null");
        }
        BrowserContext context = currentContext();
        if (context == null) {
            throw new IllegalStateException("No active BrowserContext to export WebAuthn storage state");
        }
        try {
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            context.storageState(new BrowserContext.StorageStateOptions()
                    .setCredentials(true)
                    .setPath(path));
            LOGGER.debug("WebAuthn storage state exported (credentials=included)");
        } catch (IOException e) {
            throw new IllegalStateException("Failed to prepare WebAuthn storage state path", e);
        }
    }

    public boolean hasPending() {
        return !get().isEmpty() || !getDeletions().isEmpty();
    }

    /** 生命周期清理入口（仅场景边界调用；建 Context 失败路径不得调用）。 */
    public void clearAllThreadLocals() {
        TestContextHolder.get().remove(SPECS_KEY);
        TestContextHolder.get().remove(DELETE_IDS_KEY);
    }

    private static void markAndRebuild() {
        // 已有 Context 才需要重建；建 Context 前提交 spec 时，下次 getContext 自然消费。
        if (TestContextHolder.get().get(PlaywrightManager.CONTEXT_KEY) != null) {
            PlaywrightRuntime.instance().contextRegistry.scheduleContextRebuild();
        }
    }

    private static BrowserContext currentContext() {
        // 优先复用已绑定的 Context：避免捕获/导出时触发懒初始化启动真实浏览器。
        BrowserContext bound = TestContextHolder.get().get(PlaywrightManager.CONTEXT_KEY);
        if (bound != null) {
            return bound;
        }
        try {
            return PlaywrightManager.getContext();
        } catch (RuntimeException e) {
            LOGGER.debug("WebAuthn current context unavailable: {}", e.getMessage());
            return null;
        }
    }
}
