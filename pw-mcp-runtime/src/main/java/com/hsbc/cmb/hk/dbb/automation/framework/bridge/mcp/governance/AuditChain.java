package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * JSONL 审计的 HMAC-SHA256 哈希链：检测删行、改行与重排。
 *
 * <p>密钥与审计文件同目录，但不在业务仓库里；写侧首次落盘时生成，读侧只读。
 * 每条记录把「序号 + 前驱 hash + 正文」一起签进 {@code chainHash}，因此单独改一行、
 * 删一行或调换两行都会让后续校验失败。轮转时新文件继承最后一行的 hash 与序号，
 * 汇总器按代从旧到新读取，链口径不因文件切分而中断。链位置还会单调写入审计目录之外的锚点，
 * 用于发现“整条链删回 legacy”或“回滚到旧有效链”——仅靠链本身无法识别整文件回滚。</p>
 *
 * <p><b>兼容边界</b>：没有链字段、也没有链密钥的文件是旧格式，按原样汇总；
 * 一旦文件里出现链字段或目录里出现密钥，缺字段/缺密钥/错序都按链损坏处理，
 * 不会静默退回“历史文件所以没事”。</p>
 */
final class AuditChain {

    static final String FIELD_SEQ = "seq";
    static final String FIELD_PREV = "prevHash";
    static final String FIELD_HASH = "chainHash";
    static final String FIELD_KEY_ID = "keyId";
    static final String KEY_FILE_NAME = McpGovernanceConfig.AUDIT_CHAIN_KEY_NAME;
    static final String GENESIS = "0".repeat(64);
    static final String MISSING_KEY = "<missing-chain-key>";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    private AuditChain() {
    }

    /** 从文件里读到的链位置；{@code seq=0} 表示没有可续的链。 */
    record Tail(long seq, String prevHash, String hash) {
        static Tail none() {
            return new Tail(0L, GENESIS, GENESIS);
        }

        boolean chained() {
            return seq > 0L && !GENESIS.equals(hash);
        }
    }

    /** 校验结果：{@code chained=false} 表示旧格式，由调用方决定是否接受。 */
    record Verification(boolean chained, boolean valid, long seq, String prevHash, String hash) {
        static Verification legacy() {
            return new Verification(false, true, 0L, GENESIS, GENESIS);
        }

        static Verification failed() {
            return new Verification(true, false, 0L, GENESIS, GENESIS);
        }

        static Verification valid(Tail tail) {
            return new Verification(true, true, tail.seq(), tail.prevHash(), tail.hash());
        }
    }

    /**
     * 审计目录之外的链锚点：记录某份审计文件曾达到的最大链位置。
     *
     * <p>锚点落后于审计文件是允许的（写完审计、更新锚点前崩溃），但审计文件不能比锚点短，
     * 也不能在锚点对应序号上给出不同 hash / keyId——那说明整链回滚或换密钥重算过。</p>
     */
    record Anchor(String auditId, String keyId, long seq, String hash,
                  long startSeq, String startHash) {
        static Anchor invalid(String auditId) {
            return new Anchor(auditId, "", -1L, "", 0L, "");
        }

        boolean valid() {
            return seq > 0L && keyId != null && keyId.matches("[0-9a-f]{32}")
                    && hash != null && hash.matches("[0-9a-f]{64}");
        }

        boolean hasStart() {
            return startSeq > 0L && startHash != null && startHash.matches("[0-9a-f]{64}");
        }

        boolean startMatches(Tail first) {
            return first != null && hasStart()
                    && first.seq() == startSeq && first.hash().equals(startHash);
        }
    }

    /**
     * 读取/创建链密钥：默认在用户级目录，不再与审计文件同目录；读取侧不存在时返回哨兵。
     *
     * <p>复用的密钥也要收紧权限——旧版本可能创建了权限过宽的密钥，只修新建路径等于没修。</p>
     */
    static String key(Path auditFile, boolean create) throws IOException {
        Path keyFile = McpGovernanceConfig.auditChainKeyFile(auditFile);
        String existing = readKey(keyFile);
        if (existing != null) {
            tightenPermissions(keyFile);
            return existing;
        }
        if (!create) {
            return MISSING_KEY;
        }
        Path parent = keyFile.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String key = HexFormat.of().formatHex(raw);
        try {
            //  CREATE_NEW：两个进程同时首次写审计时不能各自生成一把密钥，
            //  否则后写的那个进程会让先写进程的记录全部验签失败。
            Files.writeString(keyFile, key, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            tightenPermissions(keyFile);
            return key;
        } catch (FileAlreadyExistsException e) {
            String winner = readKey(keyFile);
            if (winner == null) {
                throw new IOException("audit chain key exists but is empty: " + keyFile, e);
            }
            tightenPermissions(keyFile);
            return winner;
        }
    }

    /** 读取锚点：缺失返回 null，损坏返回无效标记（读侧按链损坏处理）。 */
    static Anchor readAnchor(Path auditFile) {
        String auditId = McpGovernanceConfig.auditFileId(auditFile);
        Path anchorFile = McpGovernanceConfig.auditChainAnchorFile(auditFile);
        if (!Files.isRegularFile(anchorFile)) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(Files.readString(anchorFile, StandardCharsets.UTF_8));
            if (!(node instanceof ObjectNode object)
                    || !auditId.equals(object.path("auditId").asText(""))) {
                return Anchor.invalid(auditId);
            }
            return new Anchor(auditId, object.path("keyId").asText(""),
                    object.path("seq").asLong(0L), object.path("hash").asText(""),
                    object.path("startSeq").asLong(0L), object.path("startHash").asText(""));
        } catch (IOException | RuntimeException e) {
            return Anchor.invalid(auditId);
        }
    }

    /**
     * 写入前的锚点一致性快检：锚点损坏或换了链密钥必须立刻 fail-closed，
     * 不能等到按批推进锚点时才暴露。
     */
    static void assertAnchorConsistent(Path auditFile, String key) throws IOException {
        Anchor existing = readAnchor(auditFile);
        if (existing == null) {
            return;
        }
        if (!existing.valid()) {
            throw new IOException("audit chain anchor is invalid: "
                    + McpGovernanceConfig.auditChainAnchorFile(auditFile));
        }
        if (!keyId(key).equals(existing.keyId())) {
            throw new IOException("audit chain key changed since anchor was written: "
                    + McpGovernanceConfig.auditChainAnchorFile(auditFile));
        }
    }

    /**
     * 单调推进锚点：只能在写审计成功且拿到文件锁后调用。
     *
     * <p>锚点 seq 只能前进；同 seq 要求 hash 一致。检测到旧锚点来自另一把密钥时直接失败，
     * 不允许“换个 key 重算整条链”把历史证据洗掉。</p>
     */
    static void updateAnchor(Path auditFile, String key, long seq, String hash) throws IOException {
        updateAnchor(auditFile, key, seq, hash, 0L, "");
    }

    static void updateAnchor(Path auditFile, String key, long seq, String hash,
                             long startSeq, String startHash) throws IOException {
        String auditId = McpGovernanceConfig.auditFileId(auditFile);
        Path anchorFile = McpGovernanceConfig.auditChainAnchorFile(auditFile);
        String keyId = keyId(key);
        Anchor existing = readAnchor(auditFile);
        if (existing != null && !existing.valid()) {
            throw new IOException("audit chain anchor is invalid: " + anchorFile);
        }
        long resolvedStartSeq = startSeq;
        String resolvedStartHash = startHash == null ? "" : startHash;
        if (existing != null && existing.hasStart()) {
            if (resolvedStartSeq <= 0L) {
                resolvedStartSeq = existing.startSeq();
                resolvedStartHash = existing.startHash();
            } else if (existing.startSeq() != resolvedStartSeq
                    || !existing.startHash().equals(resolvedStartHash)) {
                throw new IOException("audit chain start changed since anchor was written: " + anchorFile);
            }
        }
        if (existing != null) {
            if (!keyId.equals(existing.keyId())) {
                throw new IOException("audit chain key changed since anchor was written: " + anchorFile);
            }
            if (existing.seq() > seq) {
                throw new IOException("audit chain anchor is ahead of the writer: " + anchorFile);
            }
            if (existing.seq() == seq) {
                if (!existing.hash().equals(hash)) {
                    throw new IOException("audit chain anchor hash mismatch: " + anchorFile);
                }
                if (existing.hasStart() || resolvedStartSeq <= 0L) {
                    return;
                }
            }
        }
        ObjectNode node = MAPPER.createObjectNode();
        node.put("auditId", auditId);
        node.put("keyId", keyId);
        node.put("seq", seq);
        node.put("hash", hash);
        if (resolvedStartSeq > 0L && resolvedStartHash.matches("[0-9a-f]{64}")) {
            node.put("startSeq", resolvedStartSeq);
            node.put("startHash", resolvedStartHash);
        }
        String text = MAPPER.writeValueAsString(node);
        Path parent = anchorFile.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent == null ? Path.of(".") : parent, "anchor-", ".tmp");
        try {
            Files.writeString(temp, text, StandardCharsets.UTF_8);
            tightenPermissions(temp);
            try {
                Files.move(temp, anchorFile, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, anchorFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** 密钥短 ID：写进每条链记录并参与 HMAC，防止“换一把密钥重算整条链”不被发现。 */
    static String keyId(String key) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the audit chain", e);
        }
    }

    /** 给一条原始事件加序号、前驱与 HMAC。 */
    static String decorate(String baseLine, String key, long seq, String previousHash)
            throws IOException {
        try {
            ObjectNode node = (ObjectNode) MAPPER.readTree(baseLine);
            node.put(FIELD_SEQ, seq);
            node.put(FIELD_PREV, previousHash);
            node.put(FIELD_KEY_ID, keyId(key));
            String hash = hmac(key, seq, previousHash, MAPPER.writeValueAsString(node));
            node.put(FIELD_HASH, hash);
            return MAPPER.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IOException("cannot decorate audit line", e);
        }
    }

    /** 读取已写入链的 hash，避免写入侧再解析一次 JSON。 */
    static String hashOf(String line) {
        return tail(line).hash();
    }

    /** 从一行里取链位置；无链字段返回 {@link Tail#none()}。 */
    static Tail tail(String line) {
        if (line == null || line.isBlank()) {
            return Tail.none();
        }
        try {
            JsonNode node = MAPPER.readTree(line);
            if (!(node instanceof ObjectNode object)
                    || !object.has(FIELD_SEQ) || !object.has(FIELD_HASH)) {
                return Tail.none();
            }
            long seq = object.path(FIELD_SEQ).asLong(0L);
            if (seq <= 0L) {
                return Tail.none();
            }
            return new Tail(seq, object.path(FIELD_PREV).asText(GENESIS),
                    object.path(FIELD_HASH).asText(GENESIS));
        } catch (JsonProcessingException e) {
            return Tail.none();
        }
    }

    /** 从文件尾恢复链位置：重开桥或轮转后必须接着上一条继续，而不是重新从 1 开始。 */
    static Tail tail(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return Tail.none();
        }
        Tail last = Tail.none();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                Tail current = tail(line);
                if (current.chained()) {
                    last = current;
                }
            }
        }
        return last;
    }

    /**
     * 跨轮转恢复链尾：按「最旧一代 → 最新一代 → 当前文件」取最后一条链记录。
     * 只扫当前文件会在轮转后把空文件当成新链起点，导致另一个进程续写时断链。
     */
    static Tail tailAcrossRotations(Path file) throws IOException {
        if (file == null) {
            return Tail.none();
        }
        Path fileName = file.getFileName();
        if (fileName == null) {
            return Tail.none();
        }
        String name = fileName.toString();
        Tail last = Tail.none();
        for (int generation = JsonlAuditSink.MAX_GENERATIONS; generation >= 1; generation--) {
            Tail candidate = tail(file.resolveSibling(name + "." + generation));
            if (candidate.chained()) {
                last = candidate;
            }
        }
        Tail current = tail(file);
        return current.chained() ? current : last;
    }

    /** 从单个文件头恢复链起点；用于旧锚点升级时确定第一份可信证据。 */
    static Tail first(Path file) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return Tail.none();
        }
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                Tail current = tail(line);
                if (current.chained()) {
                    return current;
                }
            }
        }
        return Tail.none();
    }

    /** 跨轮转恢复链起点：按「最旧一代 → 最新一代 → 当前文件」取第一条链记录。 */
    static Tail firstAcrossRotations(Path file) throws IOException {
        if (file == null) {
            return Tail.none();
        }
        Path fileName = file.getFileName();
        if (fileName == null) {
            return Tail.none();
        }
        String name = fileName.toString();
        for (int generation = JsonlAuditSink.MAX_GENERATIONS; generation >= 0; generation--) {
            Path candidate = generation == 0 ? file : file.resolveSibling(name + "." + generation);
            Tail first = first(candidate);
            if (first.chained()) {
                return first;
            }
        }
        return Tail.none();
    }

    /**
     * 校验一条链记录。{@code strictLegacy=true} 时，无链字段的行也算链损坏；
     * 传入的是调用方读到的<b>迁移边界</b>（是否已出现第一条链记录），不是“密钥是否存在”。
     */
    static Verification verify(String key, boolean strictLegacy, String line,
                               long expectedSeq, String expectedPrev) {
        Tail tail = tail(line);
        if (!tail.chained()) {
            return strictLegacy ? Verification.failed() : Verification.legacy();
        }
        JsonNode parsed;
        try {
            parsed = MAPPER.readTree(line);
        } catch (JsonProcessingException e) {
            return Verification.failed();
        }
        if (!(parsed instanceof ObjectNode node) || !node.has(FIELD_PREV)
                || !node.has(FIELD_HASH) || MISSING_KEY.equals(key)
                || !keyId(key).equals(node.path(FIELD_KEY_ID).asText())
                || tail.seq() != expectedSeq || !expectedPrev.equals(tail.prevHash())) {
            return Verification.failed();
        }
        ObjectNode withoutHash = node.deepCopy();
        withoutHash.remove(FIELD_HASH);
        try {
            byte[] expected = hmacBytes(key, tail.seq(), tail.prevHash(),
                    MAPPER.writeValueAsString(withoutHash));
            byte[] actual = HexFormat.of().parseHex(tail.hash());
            return MessageDigest.isEqual(expected, actual)
                    ? Verification.valid(tail) : Verification.failed();
        } catch (IOException | IllegalArgumentException e) {
            return Verification.failed();
        }
    }

    private static String readKey(Path keyFile) throws IOException {
        if (!Files.isRegularFile(keyFile)) {
            return null;
        }
        String value = Files.readString(keyFile, StandardCharsets.UTF_8).trim();
        return value.isEmpty() ? null : value;
    }

    static void tightenPermissions(Path keyFile) {
        try {
            Files.setPosixFilePermissions(keyFile,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException e) {
            // Windows / 受限文件系统没有 POSIX 权限；依赖文件系统 ACL，不让审计写入因此失败。
            return;
        }
    }

    private static String hmac(String key, long seq, String previousHash, String baseLine)
            throws IOException {
        return HexFormat.of().formatHex(hmacBytes(key, seq, previousHash, baseLine));
    }

    private static byte[] hmacBytes(String key, long seq, String previousHash, String baseLine)
            throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String payload = seq + "\n" + previousHash + "\n" + baseLine;
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IOException("cannot compute audit chain hash", e);
        }
    }
}
