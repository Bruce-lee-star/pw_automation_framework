package com.hsbc.cmb.hk.dbb.automation.framework.common.route;

/**
 * TLS 连接安全详情的框架自有不可变快照。
 *
 * <p>只保留驱动返回的证书/协议元数据，不含请求头、Cookie、Token 等敏感数据；
 * <b>不暴露 Playwright 的 {@code options.SecurityDetails}</b>，可安全跨模块传递。
 *
 * <p>读取点固定在业务线程、响应句柄存活处（{@code CaptureSink.captureBodyNow}），
 * 失败按 fail-open 处理为 null，只记 debug，不影响采集。
 *
 * @param issuer      证书颁发者
 * @param protocol    TLS 协议名（如 TLSv1.3）
 * @param subjectName 证书主题名
 * @param validFrom   证书生效时间（驱动原始数值；null=未提供）
 * @param validTo     证书失效时间（驱动原始数值；null=未提供）
 */
public record ApiSecurityDetailsSnapshot(String issuer, String protocol, String subjectName,
                                         Double validFrom, Double validTo) {
}
