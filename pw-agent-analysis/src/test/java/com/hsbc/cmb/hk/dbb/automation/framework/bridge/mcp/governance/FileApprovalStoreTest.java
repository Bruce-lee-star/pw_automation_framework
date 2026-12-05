package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 跨进程审批存储：pending 不可消费，grant 必须签名且只能消费一次。 */
public class FileApprovalStoreTest {

    private static final String SECRET = "test-signing-key";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long NOW = 1_700_000_000_000L;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void signedGrantCanBeFoundAndConsumedExactlyOnce() throws Exception {
        Path file = file();
        FileApprovalStore cli = store(file);
        ToolCallRequest request = request("perform_action", "marker-a");
        cli.grant(new ApprovalGrant("approval-1", "perform_action", request.fingerprint(),
                NOW + 10_000L, 1));

        FileApprovalStore bridge = store(file);
        assertTrue("桥进程必须能读到另一个进程签发的授权",
                bridge.find("approval-1", NOW).isPresent());
        assertTrue(bridge.consume("approval-1", request, NOW));
        assertFalse("一次性授权不得被消费两次", bridge.consume("approval-1", request, NOW));
        assertTrue("消费后文件里不再有活跃授权", bridge.list(NOW).isEmpty());
    }

    @Test
    public void pendingCannotBeConsumedUntilHumanSigns() throws Exception {
        Path file = file();
        FileApprovalStore bridge = store(file);
        ToolCallRequest request = request("perform_action", "pending-only");
        bridge.putPending(new ApprovalPending("pending-1", request.tool(),
                request.fingerprint(), NOW + 10_000L));

        assertFalse("桥自己写的 pending 不得被模型直接兑换",
                bridge.consume("pending-1", request, NOW));
        assertTrue("签核前应能查到 pending", bridge.findPending("pending-1", NOW).isPresent());

        ApprovalGrant grant = store(file).approvePending("pending-1", 10_000, NOW);
        assertEquals("pending-1", grant.approvalId());
        assertTrue("人类签核后一次性授权可消费", bridge.consume("pending-1", request, NOW));
        assertTrue("签核后 pending 必须移除", bridge.findPending("pending-1", NOW).isEmpty());
    }

    /**
     * 请求的授权有效期超过 pending 剩余窗口时必须报错，而不是悄悄截短。
     *
     * <p>静默截短会让审批人以为"批了 5 分钟"，实际只剩几秒：到期后模型重试失败，
     * 而人已经批过了——事后看是授权问题，实际是有效期被悄悄改过。</p>
     */
    @Test
    public void requestedTtlBeyondPendingWindowIsRejectedWithTheRemainingBudget() throws Exception {
        Path file = file();
        FileApprovalStore store = store(file);
        ToolCallRequest request = request("perform_action", "ttl-overflow");
        store.putPending(new ApprovalPending("pending-1", request.tool(),
                request.fingerprint(), NOW + 10_000L));

        try {
            store.approvePending("pending-1", 60_000, NOW);
            fail("请求的授权有效期超过 pending 剩余窗口时必须报错，不得静默截短");
        } catch (FileApprovalStore.TtlExceedsPendingWindowException expected) {
            assertEquals(60_000, expected.requestedTtlMillis());
            assertEquals(10_000L, expected.remainingMillis());
        }
        assertTrue("报错后 pending 必须还在，人可以改小 --ttl 再签",
                store.findPending("pending-1", NOW).isPresent());
        assertTrue("报错不得留下任何可消费授权", store.list(NOW).isEmpty());
    }

    /** 签核后授权必须活满请求的 TTL：到期时刻就是「签核时刻 + 请求 TTL」。 */
    @Test
    public void signedGrantLivesForTheFullRequestedTtl() throws Exception {
        Path file = file();
        FileApprovalStore store = store(file);
        ToolCallRequest request = request("perform_action", "full-ttl");
        store.putPending(new ApprovalPending("pending-1", request.tool(),
                request.fingerprint(), NOW + 600_000L));

        ApprovalGrant grant = store.approvePending("pending-1", 300_000, NOW);

        assertEquals("授权到期时刻必须是签核时刻 + 请求 TTL，而不是被 pending 到期时刻压短",
                NOW + 300_000L, grant.expiresAtMillis());
    }

    /** 已过期的 pending 签核时必须报错，并给出「重新发起」的指引。 */
    @Test
    public void expiredPendingCannotBeSignedAndSaysHowToRecover() throws Exception {
        Path file = file();
        FileApprovalStore store = store(file);
        ToolCallRequest request = request("perform_action", "expired-pending");
        store.putPending(new ApprovalPending("pending-1", request.tool(),
                request.fingerprint(), NOW - 1L));

        try {
            store.approvePending("pending-1", 60_000, NOW);
            fail("已过期的 pending 不得签核");
        } catch (IllegalStateException expected) {
            assertTrue("失败提示要告诉人下一步做什么",
                    expected.getMessage().contains("重新发起"));
        }
        assertTrue("过期 pending 不得留下可消费授权", store.list(NOW).isEmpty());
    }

    @Test
    public void signerIsPersistedAndCoveredByTheSignature() throws Exception {
        Path file = file();
        ToolCallRequest request = request("perform_action", "signer-bound");
        store(file).grant(new ApprovalGrant("approval-1", request.tool(), request.fingerprint(),
                NOW + 10_000L, 1, "alice"));

        assertEquals("签核人要随 grant 落盘，审计才能回答“谁批的”", "alice",
                store(file).find("approval-1", NOW).orElseThrow().signer());

        JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        ((ObjectNode) root.path("grants").get(0)).put("signer", "mallory");
        Files.writeString(file, MAPPER.writeValueAsString(root), StandardCharsets.UTF_8);

        assertFalse("改签核人等于改授权内容，验签必须失败",
                store(file).consume("approval-1", request, NOW));
    }

    @Test
    public void repeatedPendingForSameRequestRefreshesInsteadOfDuplicating() throws Exception {
        long base = System.currentTimeMillis();
        Path file = file();
        ToolCallRequest request = request("perform_action", "retry");
        FileApprovalStore store = store(file);
        store.putPending(new ApprovalPending("pending-1", request.tool(),
                request.fingerprint(), base + 1_000L));
        store.putPending(new ApprovalPending("pending-1", request.tool(),
                request.fingerprint(), base + 9_000L));

        List<ApprovalPending> pendings = store.listPending(base);
        assertEquals("模型重试只刷新同一条，不堆待签项", 1, pendings.size());
        assertEquals(base + 9_000L, pendings.get(0).expiresAtMillis());
    }

    @Test
    public void pendingIdCannotBeReusedForADifferentRequest() throws Exception {
        long base = System.currentTimeMillis();
        Path file = file();
        FileApprovalStore store = store(file);
        ToolCallRequest first = request("perform_action", "one");
        ToolCallRequest second = request("perform_action", "two");
        store.putPending(new ApprovalPending("pending-1", first.tool(),
                first.fingerprint(), base + 10_000L));

        try {
            store.putPending(new ApprovalPending("pending-1", second.tool(),
                    second.fingerprint(), base + 10_000L));
            fail("同一 ID 绑定不同请求必须拒绝，否则签核会批到另一件事");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("pending-1"));
        }
        assertEquals(1, store.listPending(base).size());
    }

    @Test
    public void pendingSummaryIsPersistedAndTruncated() throws Exception {
        long base = System.currentTimeMillis();
        Path file = file();
        ToolCallRequest request = request("perform_action", "summary");
        String longSummary = "a".repeat(ApprovalPending.MAX_SUMMARY_CHARS + 50);
        store(file).putPending(new ApprovalPending("pending-1", request.tool(),
                request.fingerprint(), base + 10_000L, longSummary));

        String stored = store(file).findPending("pending-1", base).orElseThrow().summary();
        assertEquals("摘要超长要截断，终端要一眼看完", ApprovalPending.MAX_SUMMARY_CHARS,
                stored.length());
        assertTrue(longSummary.startsWith(stored));
    }

    @Test
    public void forgedGrantWithoutSignatureIsRejected() throws Exception {
        Path file = file();
        writeGrants(file, grantNode("forged", "perform_action",
                request("perform_action", "marker-a").fingerprint(), NOW + 10_000L, null));

        assertFalse("没有 HMAC 签名的 grant 不得消费",
                store(file).consume("forged", request("perform_action", "marker-a"), NOW));
    }

    @Test
    public void forgedGrantWithWrongSignatureIsRejected() throws Exception {
        Path file = file();
        writeGrants(file, grantNode("forged", "perform_action",
                request("perform_action", "marker-a").fingerprint(), NOW + 10_000L, "deadbeef"));

        assertFalse("签名不匹配的 grant 不得消费",
                store(file).consume("forged", request("perform_action", "marker-a"), NOW));
    }

    @Test
    public void expiredOrMismatchedGrantIsRejected() throws Exception {
        Path file = file();
        FileApprovalStore store = store(file);
        ToolCallRequest matched = request("perform_action", "marker-a");
        ToolCallRequest other = request("perform_action", "marker-b");
        String fp = matched.fingerprint();
        store.grant(new ApprovalGrant("expired", "perform_action", fp, NOW - 1L, 1));
        store.grant(new ApprovalGrant("mismatch", "perform_action", fp, NOW + 10_000L, 1));
        store.grant(new ApprovalGrant("wrong-tool", "snapshot", fp, NOW + 10_000L, 1));

        assertFalse("过期授权不可消费", store.consume("expired", matched, NOW));
        assertFalse("指纹不符不可消费", store.consume("mismatch", other, NOW));
        assertFalse("工具不符不可消费", store.consume("wrong-tool", matched, NOW));
    }

    @Test
    public void missingFileMeansNoApprovals() {
        FileApprovalStore store = store(file());

        assertTrue(store.find("anything", NOW).isEmpty());
        assertFalse(store.consume("anything", request("perform_action", "fp"), NOW));
    }

    @Test
    public void duplicateApprovalIdIsRejected() throws Exception {
        Path file = file();
        FileApprovalStore store = store(file);
        String fp = request("perform_action", "marker-a").fingerprint();
        store.grant(new ApprovalGrant("dup", "perform_action", fp, NOW + 10_000L, 1));

        try {
            store.grant(new ApprovalGrant("dup", "snapshot", fp, NOW + 10_000L, 1));
            fail("重复 approvalId 必须拒绝，不能覆盖已有授权");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("dup"));
        }
        assertEquals(List.of("dup"),
                store.list(NOW).stream().map(ApprovalGrant::approvalId).toList());
    }

    @Test
    public void compactRemovesExpiredPendingAndGrant() throws Exception {
        Path file = file();
        FileApprovalStore store = store(file);
        ToolCallRequest request = request("perform_action", "compact");
        store.putPending(new ApprovalPending("expired-pending", request.tool(),
                request.fingerprint(), NOW - 1L));
        store.grant(new ApprovalGrant("expired-grant", request.tool(), request.fingerprint(),
                NOW - 1L, 1));

        store.compact(NOW);

        assertTrue(store.findPending("expired-pending", NOW).isEmpty());
        assertTrue(store.find("expired-grant", NOW).isEmpty());
    }

    @Test(expected = UnsupportedOperationException.class)
    public void bridgeCannotIssueConsumableGrantThroughApprovalStorePut() {
        store(file()).put(new ApprovalGrant("self-signed", "perform_action",
                request("perform_action", "self").fingerprint(), NOW + 10_000L, 1));
    }

    private Path file() {
        return tmp.getRoot().toPath().resolve("approvals.json");
    }

    private static FileApprovalStore store(Path file) {
        return new FileApprovalStore(file, SECRET);
    }

    private static void writeGrants(Path file, ObjectNode grant) throws Exception {
        ArrayNode grants = MAPPER.createArrayNode();
        grants.add(grant);
        Files.writeString(file, MAPPER.writeValueAsString(grants), StandardCharsets.UTF_8);
    }

    private static ObjectNode grantNode(String id, String tool, String fingerprint,
                                        long expiry, String signature) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("approvalId", id);
        node.put("tool", tool);
        node.put("requestFingerprint", fingerprint);
        node.put("expiresAtMillis", expiry);
        node.put("remainingUses", 1);
        if (signature != null) {
            node.put("signature", signature);
        }
        return node;
    }

    private static ToolCallRequest request(String tool, String marker) {
        return new ToolCallRequest(tool, "mcp", ToolRisk.CRITICAL,
                "session", "user", Map.of("marker", marker), Map.of());
    }
}
