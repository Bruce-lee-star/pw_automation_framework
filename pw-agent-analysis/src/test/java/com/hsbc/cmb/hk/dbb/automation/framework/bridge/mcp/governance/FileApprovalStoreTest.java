package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 跨进程审批存储：签核写入后桥能读到、原子消费、过期/指纹不符一律拒绝。 */
public class FileApprovalStoreTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final long NOW = 1_700_000_000_000L;

    @Test
    public void signedGrantCanBeFoundAndConsumedExactlyOnce() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("approvals.json");
        FileApprovalStore cli = new FileApprovalStore(file);
        ToolCallRequest request = request("perform_action", "marker-a");
        String fp = request.fingerprint();
        cli.grant(new ApprovalGrant("approval-1", "perform_action", fp, NOW + 10_000L, 1));

        FileApprovalStore bridge = new FileApprovalStore(file);
        assertTrue("桥进程必须能读到另一个进程签发的授权",
                bridge.find("approval-1", NOW).isPresent());
        assertTrue(bridge.consume("approval-1", request, NOW));
        assertFalse("一次性授权不得被消费两次", bridge.consume("approval-1", request, NOW));
        assertTrue("消费后文件里不再有活跃授权", bridge.list(NOW).isEmpty());
    }

    @Test
    public void expiredOrMismatchedGrantIsRejected() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("approvals.json");
        FileApprovalStore store = new FileApprovalStore(file);
        ToolCallRequest matched = request("perform_action", "marker-a");
        ToolCallRequest other = request("perform_action", "marker-b");
        String fp = matched.fingerprint();
        store.grant(new ApprovalGrant("expired", "perform_action", fp, NOW - 1L, 1));
        store.grant(new ApprovalGrant("mismatch", "perform_action", fp, NOW + 10_000L, 1));
        store.grant(new ApprovalGrant("wrong-tool", "snapshot", fp, NOW + 10_000L, 1));

        assertFalse("过期授权不可消费", store.consume("expired", matched, NOW));
        assertFalse("指纹不符不可消费",
                store.consume("mismatch", other, NOW));
        assertFalse("工具不符不可消费", store.consume("wrong-tool", matched, NOW));
    }

    @Test
    public void missingFileMeansNoApprovals() {
        Path file = tmp.getRoot().toPath().resolve("does-not-exist.json");
        FileApprovalStore store = new FileApprovalStore(file);

        assertTrue(store.find("anything", NOW).isEmpty());
        assertFalse(store.consume("anything", request("perform_action", "fp"), NOW));
    }

    @Test
    public void duplicateApprovalIdIsRejected() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("approvals.json");
        FileApprovalStore store = new FileApprovalStore(file);
        String fp = request("perform_action", "marker-a").fingerprint();
        store.grant(new ApprovalGrant("dup", "perform_action", fp, NOW + 10_000L, 1));

        try {
            store.grant(new ApprovalGrant("dup", "snapshot", fp, NOW + 10_000L, 1));
            org.junit.Assert.fail("重复 approvalId 必须拒绝，不能覆盖已有授权");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("dup"));
        }
        assertEquals(List.of("dup"),
                store.list(NOW).stream().map(ApprovalGrant::approvalId).toList());
    }

    private static ToolCallRequest request(String tool, String marker) {
        return new ToolCallRequest(tool, "mcp", com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk.CRITICAL,
                "session", "user", Map.of("marker", marker), Map.of());
    }
}
