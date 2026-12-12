package com.hsbc.cmb.hk.dbb.automation.framework.mcp.maven;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDoctor;
import org.apache.maven.plugin.MojoFailureException;

/** {@code pw-mcp:doctor}：在业务仓校验 MCP 接入是否可启动。 */
public final class DoctorMojo extends AbstractMcpMojo {

    @Override
    public void execute() throws MojoFailureException {
        McpDoctor.Report report = McpDoctor.check(projectRoot());
        for (McpDoctor.Check check : report.checks()) {
            String message = check.name() + " — " + check.message();
            switch (check.level()) {
                case OK -> getLog().info(message);
                case WARN -> getLog().warn(message);
                case ERROR -> getLog().error(message);
            }
        }
        if (report.hasError()) {
            throw new MojoFailureException("MCP doctor found blocking issues; fix the ERROR checks above");
        }
        getLog().info("MCP doctor passed");
    }
}
