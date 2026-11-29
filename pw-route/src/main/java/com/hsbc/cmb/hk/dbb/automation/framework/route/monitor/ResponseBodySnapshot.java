package com.hsbc.cmb.hk.dbb.automation.framework.route.monitor;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

import com.hsbc.cmb.hk.dbb.automation.framework.route.util.DriverErrors;
import com.microsoft.playwright.Response;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 一次 {@link Response} 响应体读取的不可变快照，供 CAPTURE 与 MONITOR 共享。
 *
 * <p>框架内同一 {@code Response} 可能同时被两个 sink 观测。原先每个 sink 各自调用
 * {@code Response.body()}：Playwright driver 虽会缓存浏览器侧 body Promise，但 Java 侧每次仍产生
 * 一次协议往返与 base64 解码。本快照把"一次读取的结果（含跳过/失败判定）"固化为值对象，
 * 由 {@code RouteRuntimeImpl} 在双 sink 命中时生成并同时喂给两者，避免重复读取。</p>
 *
 * <p>3xx 与 SSE 的短路判定也收敛在此，确保两条 sink 对同一响应得出一致的"不读体"结论；
 * 读失败只记录根因，不重试（与 {@link ResponseBodyReader} 的既有契约一致）。</p>
 */
// 本类刻意让两个 sink 共享同一份 bytes/失败对象，避免为每个消费者复制大响应体；
// 快照生成后只读，故对 EI_EXPOSE_REP 做局部抑制（与 RouteDsl 同款）。
@SuppressFBWarnings("EI_EXPOSE_REP")
public final class ResponseBodySnapshot {

    /** 一次读取的结论。 */
    public enum Outcome {
        /** 成功读到 bytes（可能为 null/空数组，但 {@code body()} 未抛错）。 */
        READ,
        /** 3xx 重定向：体不可用，刻意不调用 {@code body()}。 */
        REDIRECT,
        /** SSE/流式：体不会结束，刻意不调用 {@code body()}。 */
        STREAMING,
        /** {@code body()} 抛错：保留根因，绝不重试。 */
        FAILED
    }

    private final Outcome outcome;
    private final int status;
    private final Map<String, String> headers;
    private final String contentType;
    private final List<String> headerNames;
    private final byte[] bytes;
    private final Throwable failure;

    private ResponseBodySnapshot(Outcome outcome, int status, Map<String, String> headers,
                                 String contentType, List<String> headerNames,
                                 byte[] bytes, Throwable failure) {
        this.outcome = outcome;
        this.status = status;
        this.headers = headers;
        this.contentType = contentType;
        this.headerNames = headerNames;
        this.bytes = bytes;
        this.failure = failure;
    }

    /**
     * 在业务线程读取一次响应体并生成快照。3xx / SSE 不发 {@code body()} 协议调用；
     * 读失败只保留根因，绝不重试。
     */
    public static ResponseBodySnapshot read(Response response) {
        Map<String, String> headers = safeHeaders(response);
        String contentType = headers.get("content-type");
        int status = safeStatus(response);
        List<String> names = headerNames(headers);
        if (status >= 300 && status < 400) {
            return new ResponseBodySnapshot(Outcome.REDIRECT, status, headers, contentType, names, null, null);
        }
        if (isStreamingContentType(contentType)) {
            return new ResponseBodySnapshot(Outcome.STREAMING, status, headers, contentType, names, null, null);
        }
        ResponseBodyReader.Result result = new ResponseBodyReader().read(response);
        if (result.failed()) {
            return new ResponseBodySnapshot(Outcome.FAILED, status, headers, contentType, names, null, result.failure);
        }
        return new ResponseBodySnapshot(Outcome.READ, status, headers, contentType, names, result.bytes, null);
    }

    /** SSE/流式端点判断（与 sink 原有同口径）：这类端点读体会永久阻塞观测线程。 */
    public static boolean isStreamingContentType(String contentType) {
        return contentType != null
                && contentType.toLowerCase(Locale.ROOT).contains("text/event-stream");
    }

    public Outcome outcome() {
        return outcome;
    }

    public int status() {
        return status;
    }

    public Map<String, String> headers() {
        return headers;
    }

    public String contentType() {
        return contentType;
    }

    public List<String> headerNames() {
        return headerNames;
    }

    public byte[] bytes() {
        return bytes;
    }

    public Throwable failure() {
        return failure;
    }

    public boolean isHandleReclaimed() {
        return failure != null && DriverErrors.isHandleReclaimed(failure);
    }

    /** 读失败原因（区分句柄回收与协议错误），供 Monitor 的 inconclusive 文案使用。 */
    public String failureReason() {
        if (failure == null) {
            return null;
        }
        return (isHandleReclaimed() ? "handle-reclaimed: " : "body-read-protocol-error: ")
                + DriverErrors.shortMessage(failure);
    }

    /** 3xx 跳过读体的固定文案。 */
    public String redirectReason() {
        return "redirect response (status=" + status + "): body not available";
    }

    /** SSE 跳过读体的固定文案。 */
    public String streamingReason() {
        return "streaming response body not read (text/event-stream)";
    }

    private static Map<String, String> safeHeaders(Response response) {
        try {
            Map<String, String> source = response.headers();
            if (source == null || source.isEmpty()) {
                return Map.of();
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(source));
        } catch (Throwable ignored) {
            return Map.of();
        }
    }

    private static int safeStatus(Response response) {
        try {
            return response.status();
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static List<String> headerNames(Map<String, String> headers) {
        Set<String> names = new TreeSet<>();
        for (String name : headers.keySet()) {
            names.add(name.toLowerCase(Locale.ROOT));
        }
        return Collections.unmodifiableList(new ArrayList<>(names));
    }
}
