package com.hsbc.cmb.hk.dbb.automation.framework.mcp.maven;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** 插件参数解析的最小契约；真正解析/安装由业务仓 E2E 与领域测试覆盖。 */
public class PwMcpMojoTest {

    @Test
    public void versionFallsBackToPluginVersion() {
        SetupMojo mojo = new SetupMojo();
        mojo.pluginVersion = "1.0.1";
        mojo.mcpVersion = " ";
        assertEquals("1.0.1", mojo.resolvedVersion());
    }

    @Test
    public void explicitVersionWins() {
        SetupMojo mojo = new SetupMojo();
        mojo.pluginVersion = "1.0.1";
        mojo.mcpVersion = "1.2.3";
        assertEquals("1.2.3", mojo.resolvedVersion());
    }
}
