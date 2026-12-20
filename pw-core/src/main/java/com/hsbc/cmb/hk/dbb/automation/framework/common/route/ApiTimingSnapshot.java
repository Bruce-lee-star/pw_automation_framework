package com.hsbc.cmb.hk.dbb.automation.framework.common.route;

/**
 * API 请求时序的框架自有不可变快照。
 *
 * <p>字段语义与 Playwright {@code Request.timing()} 一致（驱动本地数值，不代表协议往返），
 * 但本类型<b>不持有任何 Playwright 类型</b>，可安全跨模块传递（pw-core → pw-web-ui）。
 *
 * <p>采集点固定在 {@code CaptureSink.onResponseForSpec}：只读 {@code request.timing()} 的本地字段，
 * 零协议调用；线程铁律见 {@code CaptureSink} 类注释。
 *
 * @param startTime            导航开始时间
 * @param domainLookupStart    DNS 查询开始
 * @param domainLookupEnd      DNS 查询结束
 * @param connectStart         连接开始
 * @param secureConnectionStart TLS 握手开始
 * @param connectEnd           连接结束
 * @param requestStart         请求发出
 * @param responseStart        响应头开始到达
 * @param responseEnd          响应体结束
 */
public record ApiTimingSnapshot(double startTime, double domainLookupStart, double domainLookupEnd,
                                double connectStart, double secureConnectionStart, double connectEnd,
                                double requestStart, double responseStart, double responseEnd) {
}
