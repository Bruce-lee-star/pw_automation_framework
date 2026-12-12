package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.api.ApiOperationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.common.api.ApiOperationResult;

import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;

/** MCP adapter for business-owned, explicitly allowlisted API operations. */
public final class ApiToolAdapter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_REFERENCE_CHARS = 256;
    private static final int MAX_RESULT_CHARS = 16_384;
    private static final Pattern ALIAS = Pattern.compile("[A-Za-z][A-Za-z0-9._-]{0,63}");
    private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}");
    private static final Pattern SENSITIVE_FIELD = Pattern.compile(
            ".*(password|passwd|secret|token|otp|authorization|cookie|credential|api.?key|access.?key).*",
            Pattern.CASE_INSENSITIVE);

    private final ApiOperationProvider provider;

    public ApiToolAdapter(ApiOperationProvider provider) {
        this.provider = provider;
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
        if (reference.length() > MAX_REFERENCE_CHARS
                || !REFERENCE.matcher(reference).matches()) {
            throw new IllegalArgumentException("reference must be a non-sensitive business alias");
        }

        final ApiOperationResult operationResult;
        try {
            operationResult = provider.execute(operation, reference);
        } catch (RuntimeException e) {
            return Result.failed("business API operation failed; details omitted");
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
            payload.set("data", redactFields(data));
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("business API result is not valid JSON", e);
        }
    }

    private static JsonNode redactFields(JsonNode input) {
        if (input.isObject()) {
            ObjectNode output = MAPPER.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = input.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (!SENSITIVE_FIELD.matcher(field.getKey()).matches()) {
                    output.set(field.getKey(), redactFields(field.getValue()));
                }
            }
            return output;
        }
        if (input.isArray()) {
            var output = MAPPER.createArrayNode();
            input.forEach(value -> output.add(redactFields(value)));
            return output;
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
