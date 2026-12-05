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

    @Override
    public void put(ApprovalGrant grant) {
        Objects.requireNonNull(grant, "grant");
        if (grants.putIfAbsent(grant.approvalId(), grant) != null) {
            throw new IllegalStateException("approval id already exists: " + grant.approvalId());
        }
    }

    @Override
    public void putPending(ApprovalPending pending) {
        Objects.requireNonNull(pending, "pending");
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
        if (approvalId == null || approvalId.isBlank() || request == null) {
            return false;
        }
        String key = approvalId.trim();
        ApprovalGrant[] consumed = new ApprovalGrant[1];
        grants.computeIfPresent(key, (id, grant) -> {
            if (grant.isExpired(nowMillis)) {
                return null;
            }
            if (!grant.matches(request)) {
                return grant;
            }
            if (grant.remainingUses() <= 1) {
                consumed[0] = grant;
                return null;
            }
            consumed[0] = grant.consumeOnce();
            return consumed[0];
        });
        return consumed[0] != null;
    }
}
