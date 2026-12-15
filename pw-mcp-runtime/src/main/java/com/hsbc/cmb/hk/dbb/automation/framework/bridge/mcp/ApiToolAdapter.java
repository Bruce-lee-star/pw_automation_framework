package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.ToolResultSanitizer;
import com.hsbc.cmb.hk.dbb.automation.framework.common.api.ApiOperationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.common.api.ApiOperationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** MCP adapter for business-owned, explicitly allowlisted API operations. */
public final class ApiToolAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(ApiToolAdapter.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_REFERENCE_CHARS = 256;
    private static final int MAX_RESULT_CHARS = 16_384;
    /** 最多回报多少个被脱敏的字段名：足够定位，又不至于把回执撑成一份 schema 清单。 */
    private static final int MAX_REDACTED_NAMES = 50;
    /** 保留键名时的占位值，让调用方看到"这里被抹过"而不是"这里没有字段"。 */
    private static final String REDACTED_MARKER = "[redacted]";
    private static final Pattern ALIAS = Pattern.compile("[A-Za-z][A-Za-z0-9._-]{0,63}");
    private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}");
    private static final Pattern SENSITIVE_FIELD = Pattern.compile(
            ".*(password|passwd|secret|token|otp|authorization|cookie|credential|api.?key|access.?key).*",
            Pattern.CASE_INSENSITIVE);

    private final ApiOperationProvider provider;
    private final Set<String> allowedOperations;

    public ApiToolAdapter(ApiOperationProvider provider) {
        this(provider, provider == null ? Set.of() : provider.allowedOperations());
    }

    ApiToolAdapter(ApiOperationProvider provider, Set<String> allowedOperations) {
        this.provider = provider;
        this.allowedOperations = allowedOperations == null ? Set.of() : Set.copyOf(allowedOperations);
    }

    public static ApiToolAdapter unavailable() {
        return new ApiToolAdapter(null);
    }

    public boolean isAvailable() {
        return provider != null;
    }

    public Result call(JsonNode arguments) {
        if (provider == null) {
            return Result.failed("business API operation provider is not configured");
        }
        String operation = required(arguments, "operation");
        String reference = required(arguments, "reference");
        if (!ALIAS.matcher(operation).matches()) {
            throw new IllegalArgumentException("operation must be a registered business alias");
        }
        if (!allowedOperations.contains(operation)) {
            //  正则只约束形态，是否可调用由业务 provider 的显式注册表决定；
            //  未注册的别名不得进入 execute，避免把格式合法当作授权。
            throw new IllegalArgumentException("operation is not registered by the business provider");
        }
        if (reference.length() > MAX_REFERENCE_CHARS
                || !REFERENCE.matcher(reference).matches()) {
            throw new IllegalArgumentException("reference must be a non-sensitive business alias");
        }

        final ApiOperationResult operationResult;
        try {
            operationResult = provider.execute(operation, reference);
        } catch (RuntimeException e) {
            //  回执里不给细节是对的，但一句"details omitted"连日志都没有就成了不可运维：
            //  服务端必须留下可检索的失败痕迹（异常类型 + 脱敏后的消息），否则只能靠猜。
            LOG.warn("business API operation {} failed: {}", operation,
                    e.getClass().getName() + ": "
                            + ToolResultSanitizer.sanitizeText(String.valueOf(e.getMessage())));
            LOG.debug("business API operation {} failure stack", operation, e);
            return Result.failed("business API operation failed; details omitted (see server log)");
        }
        if (operationResult == null) {
            return Result.failed("business API operation returned no result");
        }

        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("success", operationResult.succeeded());
        payload.put("operation", operation);
        if (operationResult.sensitiveData()) {
            payload.put("dataSuppressed", true);
        } else if (operationResult.safeDataJson() != null
                && !operationResult.safeDataJson().isBlank()) {
            try {
                addSafeData(payload, operationResult.safeDataJson());
            } catch (IllegalArgumentException e) {
                return Result.failed("business API operation returned an invalid or oversized result");
            }
        }
        return new Result(payload.toString(), !operationResult.succeeded(), null);
    }

    private static void addSafeData(ObjectNode payload, String safeDataJson) {
        if (safeDataJson.length() > MAX_RESULT_CHARS) {
            throw new IllegalArgumentException("business API result exceeds the allowed size");
        }
        try {
            JsonNode data = MAPPER.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(safeDataJson);
            if (data == null || !data.isObject()) {
                throw new IllegalArgumentException("business API result must be a JSON object");
            }
            java.util.List<String> redacted = new java.util.ArrayList<>();
            payload.set("data", redactFields(data, redacted, ""));
            if (!redacted.isEmpty()) {
                //  直接把键删掉，调用方会以为接口压根没这个字段；保留键名 + 标记，
                //  既不泄露值，也不破坏它对齐响应结构的能力，并且明说是哪些字段。
                var names = MAPPER.createArrayNode();
                redacted.forEach(names::add);
                payload.set("redactedFields", names);
            }
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("business API result is not valid JSON", e);
        }
    }

    private static JsonNode redactFields(JsonNode input, java.util.List<String> redacted, String path) {
        if (input.isObject()) {
            ObjectNode output = MAPPER.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = input.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String key = field.getKey();
                if (SENSITIVE_FIELD.matcher(key).matches()) {
                    output.put(key, REDACTED_MARKER);
                    if (redacted.size() < MAX_REDACTED_NAMES) {
                        redacted.add(path + key);
                    }
                } else {
                    output.set(key, redactFields(field.getValue(), redacted, path + key + "."));
                }
            }
            return output;
        }
        if (input.isArray()) {
            var output = MAPPER.createArrayNode();
            for (int i = 0; i < input.size(); i++) {
                output.add(redactFields(input.get(i), redacted, path));
            }
            return output;
        }
        //  字段名白名单挡不住把凭据放进普通键名：叶子值复用出域文本脱敏与值级识别。
        if (input.isTextual()) {
            String original = input.textValue();
            String safe = ToolResultSanitizer.sanitizeText(original);
            if (SensitiveDataSanitizer.looksSensitiveByValue(original)
                    || SensitiveDataSanitizer.looksSensitiveByValue(safe)) {
                safe = SensitiveDataSanitizer.maskToken();
            }
            return TextNode.valueOf(safe);
        }
        return input.deepCopy();
    }

    private static String required(JsonNode arguments, String name) {
        JsonNode node = arguments == null ? null : arguments.get(name);
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return node.asText().trim();
    }

    public record Result(String text, boolean isError, String argumentError) {
        static Result failed(String message) {
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("success", false);
            payload.put("message", message);
            return new Result(payload.toString(), true, null);
        }
    }
}
