package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

/**
 * 靶场目标主机被沙箱护栏拒绝时抛出（R4/R8 运行期落点，fail-closed）。
 *
 * <p>受控重放/验证只能指向 {@code pw.agent.testbed.fixtureRoot} 下的本地 fixture，
 * 或 {@code pw.agent.testbed.allowedOrigins} 显式列出的完整 HTTP(S) origin；其余目标一律拒绝，
 * 确保隔离靶场不会被误指向生产环境。</p>
 */
public class TestBedTargetRejectedException extends RuntimeException {

    public TestBedTargetRejectedException(String host, String allowedOriginsKey) {
        super("RouteTestBed 拒绝非靶场目标 ["
                + (host == null ? "<null>" : host)
                + "]：file:// 必须位于配置键 [" + RedirectValidationPolicy.FILE_ROOT_KEY
                + "] 指定的 fixture 根目录内；网络目标必须匹配配置键 ["
                + allowedOriginsKey + "] 中显式批准的完整 origin（fail-closed）。");
    }
}
