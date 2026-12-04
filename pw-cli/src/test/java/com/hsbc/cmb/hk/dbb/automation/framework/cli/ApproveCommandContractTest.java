package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.FileApprovalStore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** {@code pw approve} 契约：签核必须绑定工具与指纹，无文件时 fail-closed。 */
public class ApproveCommandContractTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void signsGrantIntoApprovalFile() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("approvals.json");

        Result result = run("approve", "--file", file.toString(),
                "--id", "approval-1", "--tool", "perform_action", "--fingerprint", "abc123");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue(result.out.contains("已签核"));
        assertTrue("工具名必须展示，签核人要看清批准了什么", result.out.contains("perform_action"));
        FileApprovalStore store = new FileApprovalStore(file);
        assertEquals(1, store.list(System.currentTimeMillis()).size());
    }

    @Test
    public void missingBindingArgumentsIsUsageError() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("approvals.json");

        Result result = run("approve", "--file", file.toString(), "--id", "approval-1");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--tool"));
    }

    @Test
    public void missingApprovalFileFailsClosed() throws Exception {
        Result result = run("approve", "--id", "approval-1", "--tool", "perform_action",
                "--fingerprint", "abc123");

        assertEquals("未配置审批文件时拒绝签核，不写到桥不读的地方",
                PwCli.EXIT_INPUT, result.exit);
        assertTrue(result.err.contains("未指定审批文件"));
    }

    @Test
    public void listShowsActiveGrantsWithoutConsuming() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("approvals.json");
        FileApprovalStore store = new FileApprovalStore(file);
        store.grant(new ApprovalGrant("g1", "perform_action", "fp",
                System.currentTimeMillis() + 60_000L, 1));

        Result result = run("approve", "--file", file.toString(), "--list");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue(result.out.contains("g1"));
        assertTrue(result.out.contains("perform_action"));
        assertFalse("列示不得消费授权", store.list(System.currentTimeMillis()).isEmpty());
    }

    private static Result run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            exit = PwCli.run(args, outStream, errStream);
        }
        return new Result(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private record Result(int exit, String out, String err) {
    }
}
