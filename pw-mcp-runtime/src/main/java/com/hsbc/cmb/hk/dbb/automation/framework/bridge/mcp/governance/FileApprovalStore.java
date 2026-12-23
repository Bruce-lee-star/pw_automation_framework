package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 跨进程审批存储：桥写 pending，人类签核写 grant，桥只验签并消费 grant。
 *
 * <h2>安全边界</h2>
 * <ul>
 *   <li>pending 与 grant 分节保存；{@link #put} 不接受可消费授权，桥不能自签 grant；</li>
 *   <li>grant 必须带 HMAC-SHA256 签名，签名密钥只来自服务端配置；桥进程只验签；</li>
 *   <li>每条 grant 绑定工具名、请求指纹、到期时刻与签核人（签核人来自 pending 携带的服务端 principal），且只能消费一次；</li>
 *   <li>读改写由独立锁文件加 {@link FileLock}，跨进程消费同一 ID 只有一个成功；</li>
 *   <li>文件不存在 = 没有任何授权（fail-closed），不创建空文件假装已配置。</li>
 * </ul>
 */
public final class FileApprovalStore implements ApprovalStore {

    public static final String SIGNING_SECRET_PROPERTY = "pw.mcp.governance.approvalSigningKey";
    public static final String SIGNING_SECRET_ENV = "PW_MCP_GOVERNANCE_APPROVAL_SIGNING_KEY";
    /** 密钥文件：{@code pw setup} 生成、桥与 CLI 共读；比把密钥写进命令行更不容易外泄。 */
    public static final String SIGNING_KEY_FILE_PROPERTY = "pw.mcp.governance.approvalSigningKeyFile";
    public static final String SIGNING_KEY_FILE_ENV = "PW_MCP_GOVERNANCE_APPROVAL_SIGNING_KEY_FILE";

    private static final String PENDING_KEY = "pending";
    private static final String GRANTS_KEY = "grants";
    private static final String SIGNATURE_KEY = "signature";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger LOG = LoggerFactory.getLogger(FileApprovalStore.class);
    /** JVM 内按审批文件串行：FileLock 是进程级的，同 JVM 双实例再取锁会抛 OverlappingFileLockException。 */
    private static final Map<Path, ReentrantReadWriteLock> JVM_LOCKS = new ConcurrentHashMap<>();

    /** 锁等待上限的运维开关：`-Dpw.mcp.approval.lockWaitMillis=...`，用于慢盘/CI 上放宽（有上下界）。 */
    static final String LOCK_WAIT_PROPERTY = "pw.mcp.approval.lockWaitMillis";
    static final long DEFAULT_LOCK_WAIT_MILLIS = 2_000L;

    /** 原子换名的重试次数与退避基数：Windows 上"目标被瞬时占用"是常态，不是故障。 */
    private static final int MOVE_ATTEMPTS = 8;
    private static final long MOVE_BACKOFF_MILLIS = 25L;
    static final long MIN_LOCK_WAIT_MILLIS = 100L;
    static final long MAX_LOCK_WAIT_MILLIS = 30_000L;

    private final Path file;
    private final String signingSecret;

    public FileApprovalStore(Path file, String signingSecret) {
        Path configured = Objects.requireNonNull(file, "approvalFile");
        this.file = canonicalize(configured);
        this.signingSecret = requireSecret(signingSecret);
    }

    /**
     * 服务端配置读取签名密钥：直配密钥 &gt; 密钥文件 &gt; 本机默认密钥文件（{@code ~/.pw/approval.key}）。
     * 都没有即 fail-closed——绝不允许无签名 grant。
     */
    public static String configuredSigningSecret() {
        String raw = System.getProperty(SIGNING_SECRET_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(SIGNING_SECRET_ENV);
        }
        if (raw != null && !raw.isBlank()) {
            return requireSecret(raw);
        }
        String keyFile = System.getProperty(SIGNING_KEY_FILE_PROPERTY);
        if (keyFile == null || keyFile.isBlank()) {
            keyFile = System.getenv(SIGNING_KEY_FILE_ENV);
        }
        Path path = keyFile == null || keyFile.isBlank()
                ? McpGovernanceConfig.defaultSigningKeyFile()
                : McpGovernanceConfig.resolveGovernancePath(keyFile);
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("approval signing key is required: -D"
                    + SIGNING_SECRET_PROPERTY + " / " + SIGNING_SECRET_ENV + ", or -D"
                    + SIGNING_KEY_FILE_PROPERTY + " / " + SIGNING_KEY_FILE_ENV
                    + " pointing at a key file (pw setup creates " + path + ")");
        }
        try {
            McpApprovalKeys.tightenPermissions(path);
            return requireSecret(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalArgumentException("approval signing key file is unusable: " + path, e);
        }
    }

    public static String requireSecret(String secret) {
        if (!McpApprovalKeys.isUsable(secret)) {
            throw new IllegalArgumentException("approval signing key must be a strong 64-character"
                    + " hex value: -D" + SIGNING_SECRET_PROPERTY + " / " + SIGNING_SECRET_ENV
                    + " or a key file created by pw setup");
        }
        return secret.trim();
    }

    /** 桥侧禁止登记可消费授权；ASK 只能写 pending。 */
    @Override
    public void put(ApprovalGrant grant) {
        throw new UnsupportedOperationException("bridge must not issue consumable grants; use putPending");
    }

    @Override
    public void putPending(ApprovalPending pending) {
        Objects.requireNonNull(pending, "pending");
        try {
            //  压实与写入合并到同一次加锁：分两次会让"过期条目清理"与"新增"之间插入别的进程写入，
            //  也让每次 ASK 多付一遍全量读改写。
            mutate(document -> {
                pruneExpired(document, System.currentTimeMillis());
                for (JsonNode node : document.grants()) {
                    ApprovalGrant grant = verifiedGrant(node);
                    if (grant != null && grant.approvalId().equals(pending.approvalId())
                            && (!grant.tool().equals(pending.tool())
                            || !grant.requestFingerprint().equals(pending.requestFingerprint()))) {
                        throw new IllegalStateException("pending id bound to a different request: "
                                + pending.approvalId());
                    }
                }
                for (int i = 0; i < document.pending().size(); i++) {
                    ApprovalPending existing = fromPending(document.pending().get(i));
                    if (existing == null || !pending.approvalId().equals(existing.approvalId())) {
                        continue;
                    }
                    if (!existing.tool().equals(pending.tool())
                            || !existing.requestFingerprint().equals(pending.requestFingerprint())) {
                        throw new IllegalStateException("pending id bound to a different request: "
                                + pending.approvalId());
                    }
                    //  同一请求重试：只刷新到期时间，不新增一条待签项（否则模型重试 N 次就堆 N 条）。
                    document.pending().set(i, toJson(pending));
                    return MutationResult.changed(null);
                }
                document.pending().add(toJson(pending));
                return MutationResult.changed(null);
            });
        } catch (IOException e) {
            throw new ApprovalStore.UnavailableException("failed to persist approval pending", e);
        }
    }

    @Override
    public Optional<ApprovalPending> findPending(String approvalId, long nowMillis) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        try {
            return read(document -> {
                for (JsonNode node : document.pending()) {
                    ApprovalPending pending = fromPending(node);
                    if (pending != null && pending.approvalId().equals(approvalId.trim())
                            && !pending.isExpired(nowMillis)) {
                        return Optional.of(pending);
                    }
                }
                return Optional.empty();
            });
        } catch (IOException e) {
            throw new ApprovalStore.UnavailableException("failed to read approval pending " + approvalId
                    + "; treat storage as unavailable, not as 'not found'", e);
        }
    }

    /**
     * 签核前读取 pending 的绑定信息（含 principal），不过滤到期。
     *
     * <p>CLI 要区分“没这条”与“这条已过期”，后者由 {@link #approvePending} 给出明确过期提示；
     * 用带 now 的 {@link #findPending} 预查会把过期项误报成“不存在”。</p>
     */
    public Optional<ApprovalPending> findPendingAnyState(String approvalId) throws IOException {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        return read(document -> {
            for (JsonNode node : document.pending()) {
                ApprovalPending pending = fromPending(node);
                if (pending != null && pending.approvalId().equals(approvalId.trim())) {
                    return Optional.of(pending);
                }
            }
            return Optional.empty();
        });
    }

    @Override
    public void removePending(String approvalId) {
        if (approvalId == null || approvalId.isBlank()) {
            return;
        }
        try {
            mutate(document -> {
                boolean removed = removePending(document, approvalId.trim());
                return removed ? MutationResult.changed(null) : MutationResult.unchanged(null);
            });
        } catch (IOException e) {
            throw new ApprovalStore.UnavailableException("failed to remove approval pending", e);
        }
    }

    /**
     * 请求的授权有效期超过 pending 剩余窗口。
     *
     * <p>单独成一个类型而不是笼统的 {@link IllegalStateException}：CLI 要能据此给出
     * 「改小 --ttl 或让模型重新发起」的下一步，而不是只说"授权冲突"。</p>
     */
    public static final class TtlExceedsPendingWindowException extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        private final int requestedTtlMillis;
        private final long remainingMillis;

        TtlExceedsPendingWindowException(String message, int requestedTtlMillis, long remainingMillis) {
            super(message);
            this.requestedTtlMillis = requestedTtlMillis;
            this.remainingMillis = remainingMillis;
        }

        /** 人请求的授权有效期（毫秒）。 */
        public int requestedTtlMillis() {
            return requestedTtlMillis;
        }

        /** pending 剩余有效期（毫秒）；授权不得活过这个时刻。 */
        public long remainingMillis() {
            return remainingMillis;
        }
    }

    /** CLI 在人类确认后签发一条带签名的 grant；重复 ID 必须拒绝。 */
    public void grant(ApprovalGrant grant) throws IOException {
        Objects.requireNonNull(grant, "grant");
        mutate(document -> {
            for (JsonNode node : document.pending()) {
                ApprovalPending pending = fromPending(node);
                if (pending != null && pending.approvalId().equals(grant.approvalId())
                        && (!pending.tool().equals(grant.tool())
                        || !pending.requestFingerprint().equals(grant.requestFingerprint()))) {
                    throw new IllegalStateException("pending id bound to a different request: "
                            + grant.approvalId());
                }
            }
            if (hasGrant(document, grant.approvalId())) {
                throw new IllegalStateException("approval id already exists: " + grant.approvalId());
            }
            document.grants().add(toJson(grant, sign(grant)));
            return MutationResult.changed(null);
        });
    }

    /** 审计链写入失败时撤销刚签发的 grant，避免“命令报失败但授权仍可用”。 */
    public void removeGrant(String approvalId) throws IOException {
        if (approvalId == null || approvalId.isBlank()) {
            return;
        }
        mutate(document -> {
            boolean changed = false;
            for (int i = document.grants().size() - 1; i >= 0; i--) {
                if (approvalId.equals(document.grants().get(i).path("approvalId").asText())) {
                    document.grants().remove(i);
                    changed = true;
                }
            }
            return changed ? MutationResult.changed(null) : MutationResult.unchanged(null);
        });
    }

    /** CLI 从 pending 读取绑定信息并签发一次性 grant；pending 随即失效，不能重复签核。 */
    public ApprovalGrant approvePending(String approvalId, int ttlMillis, long nowMillis) throws IOException {
        String signer = findPendingAnyState(approvalId)
                .map(ApprovalPending::principal)
                .filter(value -> value != null && !value.isBlank())
                .orElse("");
        return approvePending(approvalId, ttlMillis, nowMillis, signer);
    }

    /**
     * 人类签核：从 pending 读取工具名、指纹与参数摘要，写入带签名的 grant。
     *
     * <p><b>有效期不再静默截断</b>：请求的 TTL 超过 pending 剩余窗口时报错，并把剩余毫秒数
     * 一并给出。截断会让审批人以为批了 5 分钟，实际可能只剩 3 秒——到期后模型重试失败，
     * 而人已经"批过了"。</p>
     *
     * <p><b>grant 活满请求的 TTL</b>：签核成功时到期时刻就是 {@code now + ttl}，不被 pending
     * 到期时刻压短（超窗直接报错，而不是给一个更短的授权）。pending 窗口管的是"人还来不来得及
     * 签核"，grant TTL 管的是"签完之后授权能用多久"，两者由不同的一方配置。</p>
     *
     * @param signer 签核人标识（会进 HMAC 口径与审计，改名即验签失败）
     */
    public ApprovalGrant approvePending(String approvalId, int ttlMillis, long nowMillis,
                                        String signer) throws IOException {
        if (approvalId == null || approvalId.isBlank()) {
            throw new IllegalStateException("pending approval id is required");
        }
        if (ttlMillis <= 0) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        return mutate(document -> {
            for (int i = 0; i < document.pending().size(); i++) {
                ApprovalPending pending = fromPending(document.pending().get(i));
                if (pending == null || !pending.approvalId().equals(approvalId.trim())) {
                    continue;
                }
                if (pending.isExpired(nowMillis)) {
                    document.pending().remove(i);
                    throw new IllegalStateException("approval pending has expired: " + approvalId
                            + " (start a new call and approve the new pending entry)");
                }
                if (hasGrant(document, pending.approvalId())) {
                    throw new IllegalStateException("approval id already exists: " + pending.approvalId());
                }
                long expiry = nowMillis + ttlMillis;
                long remaining = pending.expiresAtMillis() - nowMillis;
                if (expiry > pending.expiresAtMillis()) {
                    throw new TtlExceedsPendingWindowException(
                            "requested ttl " + ttlMillis
                            + " ms exceeds the remaining pending window (" + remaining
                            + " ms left until " + pending.expiresAtMillis() + ");"
                            + " sign with a smaller --ttl, or ask for a new call",
                            ttlMillis, remaining);
                }
                if (pending.principal().isEmpty()) {
                    throw new IllegalStateException("approval pending has no bound governance"
                            + " principal; legacy pending cannot be signed by an arbitrary caller."
                            + " Ask for a new call under the configured principal");
                }
                if (!pending.principal().equals(signer)) {
                    throw new IllegalArgumentException("signer '" + signer
                            + "' does not match the governance principal '"
                            + pending.principal() + "' bound to this pending; re-run pw approve"
                            + " without --signer, or ask for a new call under the intended principal");
                }
                ApprovalGrant grant = new ApprovalGrant(pending.approvalId(), pending.tool(),
                        pending.requestFingerprint(), expiry, 1, signer);
                document.grants().add(toJson(grant, sign(grant)));
                document.pending().remove(i);
                return MutationResult.changed(grant);
            }
            throw new IllegalStateException("approval pending not found: " + approvalId);
        });
    }

    /** 供 CLI 列出未过期且签名有效的授权（展示用；不消费）。 */
    public List<ApprovalGrant> list(long nowMillis) throws IOException {
        return read(document -> {
            List<ApprovalGrant> result = new ArrayList<>();
            for (JsonNode node : document.grants()) {
                ApprovalGrant grant = verifiedGrant(node);
                if (grant != null && !grant.isExpired(nowMillis) && grant.remainingUses() > 0) {
                    result.add(grant);
                }
            }
            return List.copyOf(result);
        });
    }

    /** 供 CLI 列出待签核事项（展示用；不消费）。人据摘要判断"要不要批"，不必依赖模型转述 ID。 */
    public List<ApprovalPending> listPending(long nowMillis) throws IOException {
        return read(document -> {
            List<ApprovalPending> result = new ArrayList<>();
            for (JsonNode node : document.pending()) {
                ApprovalPending pending = fromPending(node);
                if (pending != null && !pending.isExpired(nowMillis)) {
                    result.add(pending);
                }
            }
            return List.copyOf(result);
        });
    }

    @Override
    public Optional<ApprovalGrant> find(String approvalId, long nowMillis) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        try {
            return read(document -> {
                for (JsonNode node : document.grants()) {
                    ApprovalGrant grant = verifiedGrant(node);
                    if (grant != null && grant.approvalId().equals(approvalId.trim())
                            && !grant.isExpired(nowMillis) && grant.remainingUses() > 0) {
                        return Optional.of(grant);
                    }
                }
                return Optional.empty();
            });
        } catch (IOException e) {
            throw new ApprovalStore.UnavailableException("failed to read approval grant " + approvalId
                    + "; treat storage as unavailable, not as 'not found'", e);
        }
    }

    @Override
    public boolean consume(String approvalId, ToolCallRequest request, String expectedSigner,
                           long nowMillis) {
        if (approvalId == null || approvalId.isBlank() || request == null) {
            return false;
        }
        try {
            return mutate(document -> {
                for (int i = 0; i < document.grants().size(); i++) {
                    JsonNode node = document.grants().get(i);
                    ApprovalGrant grant = verifiedGrant(node);
                    if (grant == null || !grant.approvalId().equals(approvalId.trim())) {
                        continue;
                    }
                    if (grant.isExpired(nowMillis) || grant.remainingUses() <= 0
                            || !grant.matches(request) || !grant.signerMatches(expectedSigner)) {
                        return MutationResult.unchanged(false);
                    }
                    if (grant.remainingUses() > 1) {
                        //  多次授权与 InMemoryApprovalStore 同口径：扣一次并保留，
                        //  remainingUses 参与签名，必须重签后再写回，否则下次验证会失败。
                        ApprovalGrant remaining = grant.consumeOnce();
                        document.grants().set(i, toJson(remaining, sign(remaining)));
                    } else {
                        document.grants().remove(i);
                        removePending(document, approvalId.trim());
                    }
                    return MutationResult.changed(true);
                }
                return MutationResult.unchanged(false);
            });
        } catch (IOException e) {
            throw new ApprovalStore.UnavailableException("failed to consume approval grant "
                    + approvalId + "; treat storage as unavailable, not as 'invalid grant'", e);
        }
    }

    /** 清理过期或签名无效的 pending/grant，避免文件随 ASK 次数无限增长。 */
    public void compact(long nowMillis) throws IOException {
        mutate(document -> {
            boolean changed = pruneExpired(document, nowMillis);
            return changed ? MutationResult.changed(null) : MutationResult.unchanged(null);
        });
    }

    /** 压实过期条目并自报是否真的改动，调用方据此决定是否写盘。 */
    private boolean pruneExpired(Document document, long nowMillis) {
        boolean changed = false;
        for (int i = document.pending().size() - 1; i >= 0; i--) {
            ApprovalPending pending = fromPending(document.pending().get(i));
            if (pending == null || pending.isExpired(nowMillis)) {
                document.pending().remove(i);
                changed = true;
            }
        }
        for (int i = document.grants().size() - 1; i >= 0; i--) {
            ApprovalGrant grant = verifiedGrant(document.grants().get(i));
            if (grant == null || grant.isExpired(nowMillis) || grant.remainingUses() <= 0) {
                document.grants().remove(i);
                changed = true;
            }
        }
        return changed;
    }

    private ApprovalGrant verifiedGrant(JsonNode node) {
        ApprovalGrant grant = fromGrant(node);
        if (grant == null) {
            return null;
        }
        String signature = node.path(SIGNATURE_KEY).asText(null);
        return verify(grant, signature) ? grant : null;
    }

    private String sign(ApprovalGrant grant) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(canonical(grant).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 is required by the approval boundary", e);
        }
    }

    private boolean verify(ApprovalGrant grant, String signature) {
        if (signature == null || signature.isBlank()) {
            return false;
        }
        byte[] expected;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            expected = mac.doFinal(canonical(grant).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 is required by the approval boundary", e);
        }
        byte[] actual;
        try {
            actual = HexFormat.of().parseHex(signature);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(expected, actual);
    }

    private static String canonical(ApprovalGrant grant) {
        StringBuilder value = new StringBuilder();
        append(value, "approvalId", grant.approvalId());
        append(value, "tool", grant.tool());
        append(value, "requestFingerprint", grant.requestFingerprint());
        append(value, "expiresAtMillis", Long.toString(grant.expiresAtMillis()));
        append(value, "remainingUses", Integer.toString(grant.remainingUses()));
        append(value, "signer", grant.signer());
        return value.toString();
    }

    private static void append(StringBuilder target, String key, String value) {
        target.append(key).append('=').append(value.length()).append(':').append(value).append('|');
    }

    private boolean hasGrant(Document document, String approvalId) {
        for (JsonNode node : document.grants()) {
            if (!approvalId.equals(node.path("approvalId").asText())) {
                continue;
            }
            //  旧格式/未签名的条目不算已签发，否则同一 id 的 pending 永远无法签核。
            if (verifiedGrant(node) != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean removePending(Document document, String approvalId) {
        boolean changed = false;
        for (int i = document.pending().size() - 1; i >= 0; i--) {
            if (approvalId.equals(document.pending().get(i).path("approvalId").asText())) {
                document.pending().remove(i);
                changed = true;
            }
        }
        return changed;
    }

    private Document readDocument() throws IOException {
        if (!Files.isRegularFile(file)) {
            return new Document(MAPPER.createArrayNode(), MAPPER.createArrayNode());
        }
        JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        if (root == null || root.isNull()) {
            return new Document(MAPPER.createArrayNode(), MAPPER.createArrayNode());
        }
        if (root.isArray()) {
            // 旧格式只有 grant 数组；没有签名的条目一律不可消费。
            return new Document(MAPPER.createArrayNode(), (ArrayNode) root);
        }
        ArrayNode pending = root.path(PENDING_KEY).isArray()
                ? (ArrayNode) root.path(PENDING_KEY) : MAPPER.createArrayNode();
        ArrayNode grants = root.path(GRANTS_KEY).isArray()
                ? (ArrayNode) root.path(GRANTS_KEY) : MAPPER.createArrayNode();
        return new Document(pending, grants);
    }

    private void writeDocument(Document document) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        ObjectNode root = MAPPER.createObjectNode();
        root.set(PENDING_KEY, document.pending());
        root.set(GRANTS_KEY, document.grants());
        byte[] payload = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(root);
        Path dir = parent == null ? Path.of(".") : parent;
        Path tmp = Files.createTempFile(dir, "pw-approvals-", ".json.tmp");
        try {
            //  先刷数据再换名。只做 ATOMIC_MOVE 而不 fsync，掉电后可能"改名已落盘、内容还没落盘"，
            //  审批记录会静默回退成旧版本甚至空文件——对授权这类控制面数据不能接受。
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(payload);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            moveIntoPlace(tmp, file);
            forceDirectory(dir);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * 原子换名 + 退避重试。
     *
     * <p>Windows 上"目标正被别的东西打开"是常态（杀毒、索引、另一个读者），而
     * {@code ATOMIC_MOVE + REPLACE_EXISTING} 一撞上就抛 {@code AccessDeniedException}。
     * 旧实现没有重试，于是这类瞬时占用会直接变成 {@code fail-closed}——一个本来只是"晚 20ms"的
     * 写入被当成控制面故障，审批流停在原地。这里按 25ms 起退避，最多 8 次（合计约 0.9s）。</p>
     *
     * <p>刻意<b>不</b>退化成非原子替换：读者依赖"永远看到某个完整版本"这个不变量，删了再写会开一个
     * 读到半截 JSON 的窗口。做不到就明确报错，交给上层按 fail-closed 处理。</p>
     */
    private static void moveIntoPlace(Path tmp, Path target) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= MOVE_ATTEMPTS; attempt++) {
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (AtomicMoveNotSupportedException e) {
                //  该文件系统不支持原子换名：此时本就没有原子性可选，直接普通替换。
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException e) {
                last = e;
                if (attempt == MOVE_ATTEMPTS) {
                    break;
                }
                try {
                    TimeUnit.MILLISECONDS.sleep(MOVE_BACKOFF_MILLIS * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw new IOException("cannot replace approval file after " + MOVE_ATTEMPTS
                + " attempts (target busy?): " + target, last);
    }

    /**
     * 目录项也要落盘：rename 的持久化在部分文件系统上需要单独 fsync 父目录。
     *
     * <p>Windows 不允许把目录当文件打开，因此这一步失败只当"该系统不支持"处理——它是加固，
     * 不是正确性前提（数据本身已经在 move 之前 force 过）。</p>
     */
    private static void forceDirectory(Path dir) {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException ignored) {
            LOG.debug("directory fsync unavailable at {}; data file was already forced", dir, ignored);
        }
    }

    /**
     * 进程内 + 跨进程的写串行；读只做进程内共享、不参与跨进程互斥。
     *
     * <p><b>为什么写要两把锁</b>：{@link FileLock} 是<b>JVM 级</b>的——同一个 JVM 里两次
     * {@code tryLock} 命中同一区域会直接抛 {@code OverlappingFileLockException}（RuntimeException，
     * 不会被 IOException 兜住），即便两次都声明 shared。因此同 JVM 内必须先按文件路径互斥，
     * 保证“同一时刻本进程只有一个线程持有该文件的 OS 锁”。</p>
     *
     * <p><b>为什么读不需要 OS 锁</b>：{@link #writeDocument} 是“临时文件 + {@code ATOMIC_MOVE}”
     * 原子替换，读者永远看到某个完整版本（旧或新），不存在读到半截 JSON 的窗口；而写者之间
     * 的互斥已经由 OS 锁保证。给读也加 OS 锁只会把并发读变成串行，且在同一 JVM 内必然撞上
     * {@code OverlappingFileLockException}——既没换来一致性，又把并发打回原点。</p>
     *
     * <p>进程内仍用 {@link ReentrantReadWriteLock}：写者与读者之间需要有内存可见性/顺序保证，
     * 读读之间则不该互相等待。</p>
     */
    private <T> T withAccess(LockedAction<T> action, boolean shared) throws IOException {
        ReentrantReadWriteLock jvmLock = JVM_LOCKS.computeIfAbsent(file,
                key -> new ReentrantReadWriteLock());
        Lock guard = shared ? jvmLock.readLock() : jvmLock.writeLock();
        long budgetMillis = lockWaitMillis();
        boolean held;
        try {
            held = guard.tryLock(budgetMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for the approval store lock: " + file);
        }
        if (!held) {
            throw new IOException("approval store is busy in this process (waited "
                    + budgetMillis + "ms): " + file);
        }
        try {
            if (shared) {
                //  只读快照：原子替换保证完整性，不需要跨进程锁。
                return action.run();
            }
            Path lockFile = lockFile();
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE,
                    StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                //  不用无参 lock()：另一个进程（pw approve）卡住时它会无限阻塞，
                //  worker 被拖死 => inFlight 永不释放 => 之后每次工具调用都被拒绝。
                FileLock lock = tryLockWithDeadline(channel, budgetMillis);
                if (lock == null) {
                    throw new IOException("approval store is locked by another process (waited "
                            + budgetMillis + "ms): " + file);
                }
                try {
                    return action.run();
                } finally {
                    lock.release();
                }
            }
        } finally {
            guard.unlock();
        }
    }

    /**
     * 锁等待上限：审批文件是“几十条记录的小 JSON”，无争用时是微秒级操作；
     * 等上几秒只说明对端进程卡住或自身被调度饿死，再等下去只会把 worker 拖过工具 deadline。
     * 因此默认 2s 且可运维调参，默认值不做“越长越安全”的假设。
     */
    static long lockWaitMillis() {
        String raw = System.getProperty(LOCK_WAIT_PROPERTY);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_LOCK_WAIT_MILLIS;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return Math.max(MIN_LOCK_WAIT_MILLIS, Math.min(MAX_LOCK_WAIT_MILLIS, parsed));
        } catch (NumberFormatException e) {
            return DEFAULT_LOCK_WAIT_MILLIS;
        }
    }

    /**
     * 带截止时间的文件锁获取：{@link FileChannel#tryLock()} 返回 {@code null} 即“别的进程占着”。
     *
     * <p>{@code FileChannel} 没有带超时的 {@code tryLock}，只能短睡轮询；返回 {@code null}
     * 由调用方转成可解释的失败（fail-closed），而不是把 worker 线程挂死在锁上。</p>
     */
    private static FileLock tryLockWithDeadline(FileChannel channel, long budgetMillis)
            throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis);
        long pauseMillis = 5L;
        while (true) {
            FileLock lock = channel.tryLock();
            if (lock != null) {
                return lock;
            }
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMillis <= 0L) {
                return null;
            }
            //  指数退避：低争用时少醒，高争用时也不会一路 50Hz 空转到底。
            try {
                Thread.sleep(Math.min(pauseMillis, remainingMillis));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            pauseMillis = Math.min(200L, pauseMillis * 2L);
        }
    }

    private <T> T read(DocumentReader<T> reader) throws IOException {
        //  读走共享锁：只有“读到一致快照”的需求，没有排他的需求（写入是原子替换）。
        return withAccess(() -> reader.apply(readDocument()), true);
    }

    private <T> T mutate(Mutation<T> mutation) throws IOException {
        return withAccess(() -> {
            Document document = readDocument();
            MutationResult<T> result = mutation.apply(document);
            //  变更由 mutation 自报：伪造/过期 ID 的 consume 不写盘，文件不存在时也不创建空文件。
            //  这样 no-op 从两次全量序列化降到零，变更路径只保留 writeDocument 的一次序列化。
            if (result.changed()) {
                writeDocument(document);
            }
            return result.value();
        }, false);
    }

    private Path lockFile() {
        Path parent = file.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new IllegalStateException("failed to create approval file directory", e);
            }
        }
        String fileName = Objects.requireNonNull(file.getFileName(), "approval file name").toString();
        return file.resolveSibling(fileName + ".lock");
    }

    private static Path canonicalize(Path input) {
        Path path = input.toAbsolutePath().normalize();
        try {
            return path.toRealPath();
        } catch (NoSuchFileException missing) {
            if (Files.isSymbolicLink(path)) {
                try {
                    Path target = Files.readSymbolicLink(path);
                    Path parent = path.getParent();
                    if (parent == null) {
                        throw new IllegalArgumentException(
                                "approval file symlink has no parent: " + input);
                    }
                    Path resolved = target.isAbsolute() ? target : parent.resolve(target);
                    return canonicalize(resolved);
                } catch (IOException e) {
                    throw new IllegalArgumentException("approval file symlink cannot be resolved: "
                            + input, e);
                }
            }
            Path parent = path.getParent();
            Path fileName = path.getFileName();
            if (parent == null || fileName == null) {
                return path;
            }
            try {
                return canonicalize(parent).resolve(fileName);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("approval file path cannot be resolved: "
                        + input, e);
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("approval file path cannot be resolved: " + input, e);
        }
    }

    private static ObjectNode toJson(ApprovalPending pending) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("approvalId", pending.approvalId());
        node.put("tool", pending.tool());
        node.put("requestFingerprint", pending.requestFingerprint());
        node.put("expiresAtMillis", pending.expiresAtMillis());
        node.put("summary", pending.summary());
        node.put("principal", pending.principal());
        return node;
    }

    private static ObjectNode toJson(ApprovalGrant grant, String signature) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("approvalId", grant.approvalId());
        node.put("tool", grant.tool());
        node.put("requestFingerprint", grant.requestFingerprint());
        node.put("expiresAtMillis", grant.expiresAtMillis());
        node.put("remainingUses", grant.remainingUses());
        node.put("signer", grant.signer());
        node.put(SIGNATURE_KEY, signature);
        return node;
    }

    private static ApprovalPending fromPending(JsonNode node) {
        try {
            return new ApprovalPending(
                    node.path("approvalId").asText(),
                    node.path("tool").asText(),
                    node.path("requestFingerprint").asText(),
                    node.path("expiresAtMillis").asLong(),
                    node.path("summary").asText(""),
                    node.path("principal").asText(""));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static ApprovalGrant fromGrant(JsonNode node) {
        try {
            return new ApprovalGrant(
                    node.path("approvalId").asText(),
                    node.path("tool").asText(),
                    node.path("requestFingerprint").asText(),
                    node.path("expiresAtMillis").asLong(),
                    node.path("remainingUses").asInt(),
                    node.path("signer").asText(""));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private record Document(ArrayNode pending, ArrayNode grants) {
    }

    @FunctionalInterface
    private interface DocumentReader<T> {
        T apply(Document document) throws IOException;
    }

    private record MutationResult<T>(T value, boolean changed) {
        static <T> MutationResult<T> unchanged(T value) {
            return new MutationResult<>(value, false);
        }

        static <T> MutationResult<T> changed(T value) {
            return new MutationResult<>(value, true);
        }
    }

    @FunctionalInterface
    private interface Mutation<T> {
        MutationResult<T> apply(Document document) throws IOException;
    }

    /** 持锁期间执行的动作（可能读改写文件）。 */
    @FunctionalInterface
    private interface LockedAction<T> {
        T run() throws IOException;
    }
}
