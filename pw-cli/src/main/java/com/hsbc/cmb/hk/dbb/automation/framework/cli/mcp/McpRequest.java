package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDoctor;

import java.nio.file.Path;

/** CLI 解析后的不可变请求；领域层不接触 CLI 参数表的解析细节。 */
public record McpRequest(String operation,
                         Path repoRoot,
                         String version,
                         Path from,
                         String expectedSha256,
                         String checksum,
                         boolean force,
                         boolean setCurrent,
                         boolean localOnly,
                         boolean portable,
                         String ide,
                         Path config,
                         String origin,
                         int timeoutMs,
                         McpDoctor.TimeoutSource timeoutSource,
                         String format) {
    public McpRequest {
        timeoutSource = timeoutSource == null ? McpDoctor.TimeoutSource.DEFAULT : timeoutSource;
    }
}