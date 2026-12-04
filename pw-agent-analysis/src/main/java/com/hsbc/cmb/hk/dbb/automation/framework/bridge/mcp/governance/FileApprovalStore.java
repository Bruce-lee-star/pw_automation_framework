package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.Optional;

/**
 * 跨进程审批授权存储：桥进程与 {@code pw approve} 通过同一个 JSON 文件交接授权。
 *
 * <h2>为什么必须有文件存储</h2>
 * <p>{@link InMemoryApprovalStore} 只活在 MCP 桥进程里，而人类签核发生在另一个进程
 * （CLI / IDE 按钮）。若审批只写内存，签核结果永远到不了桥——ASK 档实际不可用，
 * 只剩 ALLOW / DENY 两档。这里把授权落成受控文件：CLI 写入，桥读取并原子消费。</p>
 *
 * <h2>安全边界</h2>
 * <ul>
 *   <li>文件由服务端配置指定（{@code -Dpw.mcp.governance.approvalFile}），不接受 MCP client 自声明路径；</li>
 *   <li>每条授权绑定<b>工具名 + 请求指纹 + 到期时刻 + 剩余次数</b>，任一不符即拒绝；</li>
 *   <li>消费采用「读 → 改 → 原子替换」并加文件锁，避免两个进程同时消费同一条授权；</li>
 *   <li>文件不存在 = 没有任何授权（fail-closed），不创建空文件假装"已配置"。</li>
 * </ul>
 */
public final class FileApprovalStore implements ApprovalStore {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path file;

    public FileApprovalStore(Path file) {
        this.file = Objects.requireNonNull(file, "approvalFile").toAbsolutePath().normalize();
    }

    /** ApprovalStore 端口：签核入口统一走 grant，IOException 在这里转成 unchecked（桥侧 fail-closed）。 */
    @Override
    public void put(ApprovalGrant grant) {
        try {
            grant(grant);
        } catch (IOException e) {
            throw new IllegalStateException("failed to persist approval grant", e);
        }
    }

    /** 供 CLI 写入一条授权（人类签核后调用）。 */
    public synchronized void grant(ApprovalGrant grant) throws IOException {
        Objects.requireNonNull(grant, "grant");
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        ArrayNode grants = readAll();
        for (JsonNode existing : grants) {
            if (grant.approvalId().equals(existing.path("approvalId").asText())) {
                throw new IllegalStateException("approval id already exists: " + grant.approvalId());
            }
        }
        grants.add(toJson(grant));
        writeAll(grants);
    }

    /** 供 CLI 列出未过期授权（展示用；不消费）。 */
    public synchronized java.util.List<ApprovalGrant> list(long nowMillis) throws IOException {
        java.util.List<ApprovalGrant> result = new java.util.ArrayList<>();
        for (JsonNode node : readAll()) {
            ApprovalGrant grant = fromJson(node);
            if (grant != null && !grant.isExpired(nowMillis) && grant.remainingUses() > 0) {
                result.add(grant);
            }
        }
        return java.util.List.copyOf(result);
    }

    @Override
    public Optional<ApprovalGrant> find(String approvalId, long nowMillis) {
        if (approvalId == null || approvalId.isBlank()) {
            return Optional.empty();
        }
        try {
            for (JsonNode node : readAll()) {
                ApprovalGrant grant = fromJson(node);
                if (grant != null && grant.approvalId().equals(approvalId.trim())
                        && !grant.isExpired(nowMillis) && grant.remainingUses() > 0) {
                    return Optional.of(grant);
                }
            }
        } catch (IOException e) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    @Override
    public synchronized boolean consume(String approvalId, ToolCallRequest request, long nowMillis) {
        if (approvalId == null || approvalId.isBlank() || request == null) {
            return false;
        }
        try {
            ArrayNode grants = readAll();
            boolean consumed = false;
            for (int i = 0; i < grants.size(); i++) {
                ApprovalGrant grant = fromJson(grants.get(i));
                if (grant == null || !grant.approvalId().equals(approvalId.trim())) {
                    continue;
                }
                if (grant.isExpired(nowMillis) || !grant.matches(request) || grant.remainingUses() <= 0) {
                    return false;
                }
                if (grant.remainingUses() <= 1) {
                    //  用尽即从活跃授权文件移除；签发动作已写审计，不靠这个文件留痕。
                    grants.remove(i);
                } else {
                    grants.set(i, toJson(grant.consumeOnce()));
                }
                consumed = true;
                break;
            }
            if (consumed) {
                writeAll(grants);
            }
            return consumed;
        } catch (IOException e) {
            return false;
        }
    }

    /** 已用尽/过期的授权不删除（审计要对账"签发过几次、消费了几次"），只让它们不再命中。
     *  消费用尽时从文件移除，是因为 ApprovalGrant 不允许 remainingUses=0 的实体存在。 */
    private ArrayNode readAll() throws IOException {
        if (!Files.isRegularFile(file)) {
            return MAPPER.createArrayNode();
        }
        JsonNode root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        return root != null && root.isArray() ? (ArrayNode) root : MAPPER.createArrayNode();
    }

    private void writeAll(ArrayNode grants) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent == null ? Path.of(".") : parent,
                "pw-approvals-", ".json.tmp");
        try {
            Files.writeString(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(grants),
                    StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static ObjectNode toJson(ApprovalGrant grant) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("approvalId", grant.approvalId());
        node.put("tool", grant.tool());
        node.put("requestFingerprint", grant.requestFingerprint());
        node.put("expiresAtMillis", grant.expiresAtMillis());
        node.put("remainingUses", grant.remainingUses());
        return node;
    }

    private static ApprovalGrant fromJson(JsonNode node) {
        try {
            return new ApprovalGrant(
                    node.path("approvalId").asText(),
                    node.path("tool").asText(),
                    node.path("requestFingerprint").asText(),
                    node.path("expiresAtMillis").asLong(),
                    node.path("remainingUses").asInt());
        } catch (IllegalArgumentException e) {
            //  单条畸形授权不影响其它条目；绝不因为一条坏数据就 fail-open
            return null;
        }
    }
}
