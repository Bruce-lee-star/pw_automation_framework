package com.hsbc.cmb.hk.dbb.automation.framework.agent.browser;

/**
 * 逐请求出站裁决端口。
 *
 * <p>入口校验只能管住"桥被要求打开哪个地址"，管不住页面自己发起的二次请求：
 * 子资源、302 跳转、页面内 {@code fetch} 都不经过 {@code open}。宿主在把每个请求交给网络
 * 之前问一次本端口，桥侧就能把自己的出站策略落到网络层，而不必把 Playwright 类型搬进 pw-core。</p>
 *
 * <p>返回非空字符串表示拒绝（内容为可直接写进审计/日志的原因），返回 {@code null} 表示放行。
 * 实现方必须<b>无副作用、可并发调用</b>：它跑在浏览器的网络回调线程上。</p>
 */
@FunctionalInterface
public interface OutboundRequestGuard {

    /** 允许该请求返回 {@code null}；拒绝时返回原因。 */
    String rejection(String url);
}