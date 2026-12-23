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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 跨进程审批存储：pending 不可消费，grant 必须签名且只能消费一次。 */
public class FileApprovalStoreTest {

    private static final String SECRET = "0123456789abcdef".repeat(4);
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
    public void multiUseGrantIsDecrementedAndResignedUntilExhausted() throws Exception {
        Path file = file();
        FileApprovalStore cli = store(file);
        ToolCallRequest request = request("perform_action", "marker-multi");
        cli.grant(new ApprovalGrant("approval-multi", "perform_action", request.fingerprint(),
                NOW + 10_000L, 2));

        FileApprovalStore bridge = store(file);
        assertTrue("第一次消费应成功", bridge.consume("approval-multi", request, NOW));
        assertEquals("扣一次后仍应保留 1 次使用额度", 1,
                bridge.find("approval-multi", NOW).orElseThrow().remainingUses());
        assertTrue("递减并重签后第二次仍可消费",
                bridge.consume("approval-multi", request, NOW));
        assertFalse("额度用尽后不得再消费", bridge.consume("approval-multi", request, NOW));
        assertTrue("用尽后文件里不再有活跃授权", bridge.list(NOW).isEmpty());
    }

    @Test
    public void unmatchedConsumeDoesNotCreateAnEmptyApprovalFile() throws Exception {
        Path file = file();
        FileApprovalStore store = store(file);
        assertFalse("伪造 ID 不得消费成功",
                store.consume("forged-id", request("perform_action", "forged"), NOW));
        assertFalse("无文件=无授权：未命中的消费不得创建空审批文件", Files.exists(file));
    }

    @Test
    public void unmatchedConsumeDoesNotRewriteExistingApprovalFile() throws Exception {
        Path file = file();
        FileApprovalStore store = store(file);
        ToolCallRequest request = request("perform_action", "keep");
        store.grant(new ApprovalGrant("keep-1", request.tool(), request.fingerprint(),
                NOW + 10_000L, 1));
        String before = Files.readString(file, StandardCharsets.UTF_8);

        assertFalse("伪造 ID 不得消费成功",
                store.consume("forged-id", request, NOW));
        assertEquals("未命中的 consume 不应产生全量读改写",
                before, Files.readString(file, StandardCharsets.UTF_8));
        assertTrue("真实授权仍保留", store.find("keep-1", NOW).isPresent());
    }

    @Test
    public void pendingCannotBeConsumedUntilHumanSigns() throws Exception {
        Path file = file();
        FileApprovalStore bridge = store(file);
        ToolCallRequest request = request("perform_action", "pending-only");
        bridge.putPending(new ApprovalPending("pending-1", request.tool(),
                request.fingerprint(), NOW + 10_000L, "", "alice"));

        assertFalse("桥自己写的 pending 不得被模型直接兑换",
                bridge.consume("pending-1", request, "alice", NOW));
        assertTrue("签核前应能查到 pending", bridge.findPending("pending-1", NOW).isPresent());

        ApprovalGrant grant = store(file).approvePending("pending-1", 10_000, NOW);
        assertEquals("pending-1", grant.approvalId());
        assertTrue("人类签核后一次性授权可消费", bridge.consume("pending-1", request, "alice", NOW));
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
                request.fingerprint(), NOW + 600_000L, "", "alice"));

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
            assertTrue("the failure must tell the operator what to do next",
                    expected.getMessage().contains("start a new call and approve the new pending entry"));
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
    public void pendingPrincipalBindsTheApproverIdentity() throws Exception {
        Path file = file();
        ToolCallRequest request = request("perform_action", "principal-bound");
        FileApprovalStore store = store(file);
        store.putPending(new ApprovalPending("pending-1", request.tool(),
                request.fingerprint(), NOW + 10_000L, "summary", "alice"));
        assertEquals("principal 要落盘，CLI 才能据此无参签核", "alice",
                store.findPendingAnyState("pending-1").orElseThrow().principal());

        ApprovalGrant grant = store.approvePending("pending-1", 5_000, NOW, "alice");

        assertEquals("签核人必须来自 pending 绑定的服务端 principal", "alice", grant.signer());

        store.putPending(new ApprovalPending("pending-2", request.tool(),
                request.fingerprint(), NOW + 10_000L, "summary", "alice"));
        try {
            store.approvePending("pending-2", 5_000, NOW, "mallory");
            fail("签核人与 principal 不一致必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("principal"));
        }
        assertTrue("拒绝后不得留下可消费授权", store.find("pending-2", NOW).isEmpty());
    }

    @Test
    public void pendingWithoutBoundPrincipalCannotBeSignedByAnyone() throws Exception {
        Path file = file();
        ToolCallRequest request = request("perform_action", "unbound-principal");
        FileApprovalStore store = store(file);
        store.putPending(new ApprovalPending("pending-unbound", request.tool(),
                request.fingerprint(), NOW + 10_000L, "", ""));

        try {
            store.approvePending("pending-unbound", 5_000, NOW, "mallory");
            fail("无服务端 principal 绑定的旧 pending 不得被任意签核人签发");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("principal"));
        }
        try {
            store.approvePending("pending-unbound", 5_000, NOW);
            fail("无 principal 绑定的 pending 也不得走缺省签核人路径");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("principal"));
        }
        assertTrue("拒绝后不得留下可消费授权", store.list(NOW).isEmpty());
        assertTrue("pending 仍保留供服务端重新发起",
                store.findPending("pending-unbound", NOW).isPresent());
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

    @Test
    public void lockWaitBudgetIsConfigurableAndClamped() {
        String previous = System.getProperty(FileApprovalStore.LOCK_WAIT_PROPERTY);
        try {
            System.clearProperty(FileApprovalStore.LOCK_WAIT_PROPERTY);
            assertEquals(FileApprovalStore.DEFAULT_LOCK_WAIT_MILLIS, FileApprovalStore.lockWaitMillis());

            System.setProperty(FileApprovalStore.LOCK_WAIT_PROPERTY, "5000");
            assertEquals(5000L, FileApprovalStore.lockWaitMillis());

            //  越界值一律夹到上下界：不能让运维把 worker 挂到工具 deadline 之外。
            System.setProperty(FileApprovalStore.LOCK_WAIT_PROPERTY, "999999");
            assertEquals(FileApprovalStore.MAX_LOCK_WAIT_MILLIS, FileApprovalStore.lockWaitMillis());
            System.setProperty(FileApprovalStore.LOCK_WAIT_PROPERTY, "1");
            assertEquals(FileApprovalStore.MIN_LOCK_WAIT_MILLIS, FileApprovalStore.lockWaitMillis());

            //  非数字（写错配置）回落到默认值，而不是让审批路径直接不可用。
            System.setProperty(FileApprovalStore.LOCK_WAIT_PROPERTY, "not-a-number");
            assertEquals(FileApprovalStore.DEFAULT_LOCK_WAIT_MILLIS, FileApprovalStore.lockWaitMillis());
        } finally {
            if (previous == null) {
                System.clearProperty(FileApprovalStore.LOCK_WAIT_PROPERTY);
            } else {
                System.setProperty(FileApprovalStore.LOCK_WAIT_PROPERTY, previous);
            }
        }
    }

    /** 写入走"临时文件 → force → 原子替换"，且不把临时文件留在审批目录里。 */
    @Test
    public void writeLeavesNoTemporaryFilesBehind() throws Exception {
        Path file = file();
        FileApprovalStore store = store(file);
        long live = System.currentTimeMillis() + 60_000L;
        store.putPending(new ApprovalPending("p-1", "perform_action",
                request("perform_action", "m-1").fingerprint(), live));
        store.grant(new ApprovalGrant("g-1", "perform_action",
                request("perform_action", "m-1").fingerprint(), live, 1));

        try (java.util.stream.Stream<Path> listing = Files.list(file.getParent())) {
            List<String> names = listing.map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".tmp"))
                    .toList();
            assertTrue("写入后不得残留临时文件: " + names, names.isEmpty());
        }
        JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        assertEquals(1, root.path("pending").size());
        assertEquals(1, root.path("grants").size());
    }

    /**
     * 读共享 + 写排他：并发读不阻塞、写不会被读到半截。
     *
     * <p>写入用“临时文件 + ATOMIC_MOVE”，读者只应看到旧版本或新版本；若读路径也走排他锁，
     * 这里会退化成一串串行等待（仍然正确但失去并发意义），所以断言只针对“不报错 + 最终一致”。</p>
     */
    @Test
    public void concurrentReadersAndWriterKeepDocumentConsistent() throws Exception {
        Path file = file();
        FileApprovalStore store = store(file);
        //  第二个实例：同一 JVM 里两个 Store 指向同一文件时，FileLock 会在第二次 tryLock 上抛
        //  OverlappingFileLockException，必须由进程内锁先串行化——这里就是这条路径的回归网。
        FileApprovalStore secondStore = store(file);
        int rounds = 40;
        //  过期时间必须用真实时钟：putPending 内部按 System.currentTimeMillis() 压实，
        //  用固定 NOW 会让 40 条 pending 在第一次写入后就被判过期清掉。
        long live = System.currentTimeMillis() + 60_000L;
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<?>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> {
                for (int i = 0; i < rounds; i++) {
                    //  交替使用两个实例：验证同 JVM 多实例不会撞上 OverlappingFileLockException。
                    FileApprovalStore writer = (i % 2 == 0) ? store : secondStore;
                    writer.putPending(new ApprovalPending("p-" + i, "perform_action",
                            request("perform_action", "m-" + i).fingerprint(), live));
                }
                return null;
            }));
            for (int reader = 0; reader < 2; reader++) {
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < rounds; i++) {
                        //  读取结果可能是“还没写”（empty）或“已写”，但不能抛错、也不能读到半截 JSON。
                        store.findPending("p-" + i, System.currentTimeMillis());
                        store.find("g-less", System.currentTimeMillis());
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertTrue(store.findPending("p-" + (rounds - 1), System.currentTimeMillis()).isPresent());
        JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        assertEquals("最终文档必须能被完整解析", rounds, root.path("pending").size());
    }

    @Test
    public void consumeRechecksExpectedSignerInsideTheStore() throws Exception {
        Path file = file();
        ToolCallRequest request = request("perform_action", "signer-toctou");
        store(file).grant(new ApprovalGrant("signer-check", request.tool(), request.fingerprint(),
                NOW + 10_000L, 1, "alice"));
        FileApprovalStore bridge = store(file);

        assertFalse("消费时必须重新核对签核人，不能只信决策时的快照",
                bridge.consume("signer-check", request, "mallory", NOW));
        assertTrue("错误签核人不得烧掉授权",
                bridge.find("signer-check", NOW).isPresent());
        assertTrue(bridge.consume("signer-check", request, "alice", NOW));
    }

    @Test
    public void compatibilityConsumeOnlySupportsUnsignedLegacyGrants() throws Exception {
        Path file = file();
        ToolCallRequest request = request("perform_action", "legacy-signer");
        long expiry = NOW + 10_000L;
        FileApprovalStore store = store(file);

        store.grant(new ApprovalGrant("legacy", request.tool(), request.fingerprint(), expiry, 1));
        assertTrue("未签核的旧授权仍可用三参消费", store.consume("legacy", request, NOW));

        store.grant(new ApprovalGrant("signed", request.tool(), request.fingerprint(), expiry, 1,
                "alice"));
        assertFalse("三参 consume 不得静默跳过签核人校验", store.consume("signed", request, NOW));
        assertTrue("被拒入口不得烧掉已签核授权", store.find("signed", NOW).isPresent());
        assertTrue("显式签核人的四参入口才可消费",
                store.consume("signed", request, "alice", NOW));
    }

    @Test
    public void symlinkAliasSharesTheCanonicalLockFile() throws Exception {
        Path real = file();
        Path alias = tmp.getRoot().toPath().resolve("alias-approvals.json");
        try {
            Files.createSymbolicLink(alias, real);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            org.junit.Assume.assumeTrue("symbolic links are unavailable: " + e, false);
            return;
        }

        FileApprovalStore viaAlias = store(alias);
        ToolCallRequest request = request("perform_action", "symlink-lock");
        viaAlias.putPending(new ApprovalPending("symlink-lock", request.tool(),
                request.fingerprint(), System.currentTimeMillis() + 60_000L));

        assertTrue("别名路径必须落到同一个锁文件",
                Files.exists(real.resolveSibling("approvals.json.lock")));
        assertFalse("不得为符号链接另建锁文件",
                Files.exists(alias.resolveSibling("alias-approvals.json.lock")));
        assertTrue(viaAlias.findPending("symlink-lock", System.currentTimeMillis()).isPresent());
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
