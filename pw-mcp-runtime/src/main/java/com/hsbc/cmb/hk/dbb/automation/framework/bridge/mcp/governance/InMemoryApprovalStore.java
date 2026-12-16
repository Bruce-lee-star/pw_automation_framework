package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 并发安全的一次性审批授权存储；未持久化，进程重启即全部失效。 */
public final class InMemoryApprovalStore implements ApprovalStore {

    private final Map<String, ApprovalGrant> grants = new ConcurrentHashMap<>();
    private final Map<String, ApprovalPending> pendings = new ConcurrentHashMap<>();

    /** 桥侧禁止登记可消费授权；人类签核只走具体类的 {@link #grant}（不在 {@link ApprovalStore} 契约里）。 */
    @Override
    public void put(ApprovalGrant grant) {
        throw new UnsupportedOperationException("bridge must not issue consumable grants; use putPending");
    }

    /** 人侧签发入口：与 {@link FileApprovalStore#grant} 同口径，仅用于测试装配/无文件场景。 */
    public void grant(ApprovalGrant grant) {
        Objects.requireNonNull(grant, "grant");
        ApprovalPending pending = pendings.get(grant.approvalId());
        if (pending != null && (!pending.tool().equals(grant.tool())
                || !pending.requestFingerprint().equals(grant.requestFingerprint()))) {
            throw new IllegalStateException("pending id bound to a different request: "
                    + grant.approvalId());
        }
        if (grants.putIfAbsent(grant.approvalId(), grant) != null) {
            throw new IllegalStateException("approval id already exists: " + grant.approvalId());
        }
    }

    @Override
    public void putPending(ApprovalPending pending) {
        Objects.requireNonNull(pending, "pending");
        ApprovalGrant grant = grants.get(pending.approvalId());
        if (grant != null && (!grant.tool().equals(pending.tool())
                || !grant.requestFingerprint().equals(pending.requestFingerprint()))) {
            throw new IllegalStateException("pending id bound to a different request: "
                    + pending.approvalId());
        }
        ApprovalPending existing = pendings.get(pending.approvalId());
        if (existing != null && (!existing.tool().equals(pending.tool())
                || !existing.requestFingerprint().equals(pending.requestFingerprint()))) {
            throw new IllegalStateException("pending id bound to a different request: "
                    + pending.approvalId());
        }
        pendings.put(pending.approvalId(), pending);
    }

    @Override
    public Optional<ApprovalPending> findPending(String approvalId, long nowMillis) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        ApprovalPending pending = pendings.get(approvalId.trim());
        if (pending == null) {
            return Optional.empty();
        }
        if (pending.isExpired(nowMillis)) {
            pendings.remove(approvalId.trim(), pending);
            return Optional.empty();
        }
        return Optional.of(pending);
    }

    @Override
    public void removePending(String approvalId) {
        if (approvalId != null) {
            pendings.remove(approvalId.trim());
        }
    }

    @Override
    public Optional<ApprovalGrant> find(String approvalId, long nowMillis) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        ApprovalGrant grant = grants.get(approvalId.trim());
        if (grant == null) {
            return Optional.empty();
        }
        if (grant.isExpired(nowMillis)) {
            grants.remove(approvalId.trim(), grant);
            return Optional.empty();
        }
        return Optional.of(grant);
    }

    @Override
    public boolean consume(String approvalId, ToolCallRequest request, long nowMillis) {
        return consume(approvalId, request, null, nowMillis);
    }

    @Override
    public boolean consume(String approvalId, ToolCallRequest request, String expectedSigner,
                           long nowMillis) {
        if (approvalId == null || approvalId.isBlank() || request == null) {
            return false;
        }
        String key = approvalId.trim();
        ApprovalGrant[] consumed = new ApprovalGrant[1];
        grants.computeIfPresent(key, (id, grant) -> {
            if (grant.isExpired(nowMillis) || !signerMatches(grant, expectedSigner)) {
                return grant;
            }
            if (!grant.matches(request)) {
                return grant;
            }
            if (grant.remainingUses() <= 1) {
                consumed[0] = grant;
                pendings.remove(key);
                return null;
            }
            consumed[0] = grant.consumeOnce();
            return consumed[0];
        });
        return consumed[0] != null;
    }

    private static boolean signerMatches(ApprovalGrant grant, String expectedSigner) {
        return expectedSigner == null || expectedSigner.isBlank()
                || grant.signer().equals(expectedSigner.trim());
    }
}
