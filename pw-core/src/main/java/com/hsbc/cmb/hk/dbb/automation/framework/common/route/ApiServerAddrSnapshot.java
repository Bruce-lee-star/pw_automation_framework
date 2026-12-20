package com.hsbc.cmb.hk.dbb.automation.framework.common.route;

/**
 * 服务端连接地址的框架自有不可变快照。
 *
 * <p>对应驱动侧的连接目标（IP + 端口），不含 URL query / 凭据；
 * <b>不暴露 Playwright 的 {@code options.ServerAddr}</b>，可安全跨模块传递。
 *
 * <p>读取点固定在业务线程、响应句柄存活处（{@code CaptureSink.captureBodyNow}），
 * 失败按 fail-open 处理为 null，只记 debug，不影响采集。
 *
 * @param ipAddress 服务端 IP（null=驱动未提供）
 * @param port      服务端端口（驱动原始数值）
 */
public record ApiServerAddrSnapshot(String ipAddress, int port) {
}
