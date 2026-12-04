package com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 接口案例表解析：列语义、数字/字符串之分、以及"写错了要当场报错"。
 *
 * <p>这些是生成的<b>输入</b>：解析错了，后面生成的每一条 Scenario 都是错的，而且要到跑用例时
 * 才暴露——所以解析期该报错的地方必须报错，不该猜的地方不许猜。</p>
 */
public class ApiCaseTableParserTest {

    private static final String TABLE = """
            ## POST /api/login

            | username | password | status | code               |
            |----------|----------|--------|---------------------|
            | ""       | Secret#1 | 400    | USERNAME_REQUIRED   |
            | alice    | 123456   | 400    | PASSWORD_TOO_SHORT  |
            | alice    | Secret#1 | 200    | OK                  |
            """;

    @Test
    public void parsesEndpointFieldsAndExpectations() {
        ApiCaseTable table = ApiCaseTableParser.parse(TABLE, "login-submit.md");

        assertEquals(1, table.endpoints().size());
        ApiCaseEndpoint endpoint = table.endpoints().get(0);
        assertEquals("POST", endpoint.httpMethod());
        assertEquals("/api/login", endpoint.path());
        assertEquals("POST /api/login", endpoint.endpoint());
        assertEquals(List.of("username", "password"), endpoint.fieldNames());
        assertEquals(3, endpoint.rows().size());
        assertEquals(3, table.caseCount());

        ApiCaseRow first = endpoint.rows().get(0);
        assertEquals("", first.fieldValues().get("username"));
        assertEquals("Secret#1", first.fieldValues().get("password"));
        assertEquals(Integer.valueOf(400), first.expectedStatus());
        assertEquals("USERNAME_REQUIRED", first.expectedCode());
        assertFalse("非数字业务码按 JSON 字符串断言", first.expectedCodeNumber());
    }

    @Test
    public void bareNumberCodeIsComparedAsJsonNumber() {
        ApiCaseTable table = ApiCaseTableParser.parse("""
                ## GET /api/ping

                | status | code |
                |--------|------|
                | 200    | 0    |
                """, "ping.md");

        ApiCaseRow row = table.endpoints().get(0).rows().get(0);
        assertEquals("0", row.expectedCode());
        assertTrue("裸数字业务码按 JSON 数字断言（否则与字符串 '0' 永远不等）", row.expectedCodeNumber());
    }

    @Test
    public void quotedNumberCodeStaysText() {
        ApiCaseTable table = ApiCaseTableParser.parse("""
                ## GET /api/ping

                | status | code |
                |--------|------|
                | 200    | "0"  |
                """, "ping.md");

        ApiCaseRow row = table.endpoints().get(0).rows().get(0);
        assertEquals("0", row.expectedCode());
        assertFalse("带引号的数字是 JSON 字符串，不能按数字断言", row.expectedCodeNumber());
    }

    @Test
    public void supportsSeveralEndpointsInOneFile() {
        ApiCaseTable table = ApiCaseTableParser.parse("""
                ## POST /api/login

                | status | code |
                |--------|------|
                | 400    | BAD  |

                ## GET /api/profile

                | status | code |
                |--------|------|
                | 200    | OK   |
                """, "mixed.md");

        assertEquals(2, table.endpoints().size());
        assertEquals("/api/login", table.endpoints().get(0).path());
        assertEquals("/api/profile", table.endpoints().get(1).path());
        assertEquals(2, table.caseCount());
    }

    @Test
    public void statusOnlyTableIsAllowed() {
        ApiCaseTable table = ApiCaseTableParser.parse("""
                ## DELETE /api/order/1

                | status |
                |--------|
                | 204    |
                """, "order.md");

        ApiCaseRow row = table.endpoints().get(0).rows().get(0);
        assertEquals(Integer.valueOf(204), row.expectedStatus());
        assertNull(row.expectedCode());
        assertFalse(row.hasExpectedCode());
    }

    @Test
    public void tableWithoutAssertionColumnIsRejected() {
        expectFailure("""
                ## POST /api/login

                | username | password |
                |----------|----------|
                | alice    | 123456   |
                """, "必须有断言列");
    }

    @Test
    public void nonIntegerStatusIsRejected() {
        expectFailure("""
                ## POST /api/login

                | status | code |
                |--------|------|
                | 4xx    | BAD  |
                """, "status 必须是整数");
    }

    @Test
    public void tableWithoutHeadingIsRejected() {
        expectFailure("""
                | status | code |
                |--------|------|
                | 200    | OK   |
                """, "没有接口标题");
    }

    @Test
    public void unknownMethodIsRejected() {
        expectFailure("""
                ## FETCH /api/login

                | status | code |
                |--------|------|
                | 200    | OK   |
                """, "未知的 HTTP 方法");
    }

    @Test
    public void rowWithWrongCellCountIsRejected() {
        expectFailure("""
                ## POST /api/login

                | username | status | code |
                |----------|--------|------|
                | alice    | 200    | OK   |
                | bob      | 200    |
                """, "个单元格");
    }

    @Test
    public void tableWithoutDataRowIsRejected() {
        expectFailure("""
                ## POST /api/login

                | status | code |
                |--------|------|
                """, "没有数据行");
    }

    /**
     * 案例表文件里通常还有别的标题（文档标题、章节小标题）。它们不是接口段，
     * 若按接口标题解析，第一行就会报错——报错指向的是使用者写对了的东西。
     */
    @Test
    public void documentAndSectionHeadingsAreSkipped() {
        ApiCaseTable table = ApiCaseTableParser.parse("""
                # 登录的接口案例

                说明：下面的表格是登录提交的输入组合。

                ## POST /api/login

                | status | code |
                |--------|------|
                | 200    | OK   |
                """, "login-submit.md");

        assertEquals("只有接口标题算接口段", 1, table.endpoints().size());
        assertEquals("POST /api/login", table.endpoints().get(0).endpoint());
        assertEquals(1, table.caseCount());
    }

    /**
     * 章节标题下的表格没有接口归属：必须报错，不能静默算到上一个接口头上
     * （期望值张冠李戴，比直接报错更难发现）。
     */
    @Test
    public void tableUnderPlainHeadingHasNoEndpointAndIsRejected() {
        expectFailure("""
                ## POST /api/login

                | status | code |
                |--------|------|
                | 200    | OK   |

                ## 正常流程

                | status | code |
                |--------|------|
                | 200    | OK   |
                """, "表格前面没有接口标题");
    }

    /** 方法与路径连写（漏空格）是最常见的手误：报错要说清怎么改。 */
    @Test
    public void methodAndPathWithoutSpaceIsRejected() {
        expectFailure("""
                ## POST/api/login

                | status | code |
                |--------|------|
                | 200    | OK   |
                """, "要有一个空格");
    }

    private static void expectFailure(String markdown, String expectedMessage) {
        try {
            ApiCaseTableParser.parse(markdown, "broken.md");
            fail("应当报错：" + expectedMessage);
        } catch (IllegalArgumentException e) {
            assertTrue("报错要说清原因，实际：" + e.getMessage(), e.getMessage().contains(expectedMessage));
        }
    }
}
