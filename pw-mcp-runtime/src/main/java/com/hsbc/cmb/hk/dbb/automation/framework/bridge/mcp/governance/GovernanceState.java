package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Objects;

/**
 * 启动用的小型治理快照：只记录上次写出的配置快照、策略变更理由与最近的审计链位置。
 *
 * <p>桥启动只读这个文件（加一次 HMAC 校验），不再为了比较配置而全量重放审计链；
 * 离线报告 {@code pw audit} 仍由 {@link AuditSummary#read(Path)} 做完整链校验。
 * 快照与审计文件同目录，但用用户级链密钥签名：能改审计目录的人无法凭空伪造一份"配置没变"。</p>
 */
public final class GovernanceState {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FIELD_AUDIT_ID = "auditId";
    private static final String FIELD_CONFIG_SNAPSHOT = "configSnapshot";
    private static final String FIELD_POLICY_CHANGE = "policyChange";
    private static final String FIELD_AUDIT_SEQ = "auditSeq";
    private static final String FIELD_MAC = "mac";

    private GovernanceState() {
    }

    /** 快照状态；{@code configSnapshot=null} 表示从未写过治理快照。 */
    public record State(String configSnapshot, String policyChange, long auditSeq) {
        public State {
            policyChange = policyChange == null ? "" : policyChange;
        }
    }

    /** 单个审计文件对应的治理快照文件。 */
    public static Path stateFile(Path auditFile) {
        Path file = Objects.requireNonNull(auditFile, "audit file")
                .toAbsolutePath().normalize();
        Path name = file.getFileName();
        if (name == null) {
            throw new IllegalArgumentException("audit file has no file name: " + auditFile);
        }
        return file.resolveSibling(name + ".governance-state.json");
    }

    /**
     * 把读不出的快照改名留证，交给 {@link #read(Path)} 下次按"从未写过"重建。
     *
     * <p>只在人工显式放行（{@code -Dpw.mcp.governance.acceptNewState=true}）时调用：删除会销毁
     * "谁改坏过它"的证据，改名保留现场又让服务能起来。</p>
     *
     * @return 备份文件路径
     */
    public static Path moveAside(Path auditFile) throws IOException {
        Path file = stateFile(auditFile);
        if (!Files.isRegularFile(file)) {
            return file;
        }
        Path backup = file.resolveSibling(file.getFileName() + ".corrupt-"
                + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now()));
        try {
            return Files.move(file, backup, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new IOException("cannot move unreadable governance state aside: " + file, e);
        }
    }

    /**
     * 读取并校验治理快照；文件不存在返回 {@code null}，存在但验签失败时按 fail-closed 抛错。
     */
    public static State read(Path auditFile) throws IOException {
        Path file = stateFile(auditFile);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        String key = AuditChain.key(auditFile, false);
        if (AuditChain.MISSING_KEY.equals(key)) {
            throw new IOException("governance state exists but audit chain key is missing: " + file);
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        } catch (JsonProcessingException e) {
            throw new IOException("governance state is not valid JSON: " + file, e);
        }
        if (!(node instanceof ObjectNode object)) {
            throw new IOException("governance state is not an object: " + file);
        }
        String auditId = object.path(FIELD_AUDIT_ID).asText("");
        if (!McpGovernanceConfig.auditFileId(auditFile).equals(auditId)) {
            throw new IOException("governance state belongs to another audit file: " + file);
        }
        JsonNode snapshotNode = object.get(FIELD_CONFIG_SNAPSHOT);
        String configSnapshot = snapshotNode == null || snapshotNode.isNull()
                ? null : snapshotNode.asText();
        String policyChange = object.path(FIELD_POLICY_CHANGE).asText("");
        long auditSeq = object.path(FIELD_AUDIT_SEQ).asLong(0L);
        String expected = mac(key, auditId, configSnapshot, policyChange, auditSeq);
        String actual = object.path(FIELD_MAC).asText("");
        if (actual.isEmpty() || !MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8))) {
            throw new IOException("governance state HMAC mismatch: " + file);
        }
        return new State(configSnapshot, policyChange, auditSeq);
    }

    /**
     * 原子写治理快照；审计链位置取当前锚点（按批推进，可能略滞后于最后一条事件）。
     */
    public static void write(Path auditFile, String configSnapshot, String policyChange)
            throws IOException {
        policyChange = policyChange == null ? "" : policyChange;
        String key = AuditChain.key(auditFile, true);
        long auditSeq = 0L;
        AuditChain.Anchor anchor = AuditChain.readAnchor(auditFile);
        if (anchor != null && !anchor.valid()) {
            throw new IOException("audit chain anchor is invalid; refusing to write governance state");
        }
        if (anchor != null) {
            auditSeq = anchor.seq();
        }
        String auditId = McpGovernanceConfig.auditFileId(auditFile);
        ObjectNode node = MAPPER.createObjectNode();
        node.put(FIELD_AUDIT_ID, auditId);
        if (configSnapshot == null) {
            node.putNull(FIELD_CONFIG_SNAPSHOT);
        } else {
            node.put(FIELD_CONFIG_SNAPSHOT, configSnapshot);
        }
        node.put(FIELD_POLICY_CHANGE, policyChange);
        node.put(FIELD_AUDIT_SEQ, auditSeq);
        node.put(FIELD_MAC, mac(key, auditId, configSnapshot, policyChange, auditSeq));
        String text = MAPPER.writeValueAsString(node);

        Path file = stateFile(auditFile);
        Path parent = file.toAbsolutePath().normalize().getParent();
        Path temp = Files.createTempFile(parent == null ? Path.of(".") : parent,
                "governance-state-", ".tmp");
        try {
            Files.writeString(temp, text, StandardCharsets.UTF_8);
            AuditChain.tightenPermissions(temp);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static String mac(String key, String auditId, String configSnapshot,
                              String policyChange, long auditSeq) throws IOException {
        StringBuilder payload = new StringBuilder();
        appendField(payload, auditId);
        appendField(payload, configSnapshot);
        appendField(payload, policyChange);
        payload.append("seq=").append(auditSeq).append('|');
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(hmac.doFinal(
                    payload.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IOException("cannot compute governance state HMAC", e);
        }
    }

    private static void appendField(StringBuilder payload, String value) {
        if (value == null) {
            payload.append("-1|");
            return;
        }
        payload.append(value.length()).append(':').append(value).append('|');
    }
}
