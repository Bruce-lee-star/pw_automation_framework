package com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 接口案例表解析器：把 Markdown 里的「字段值 → 期望结果」表格解析成结构化案例。
 *
 * <h2>表格长什么样</h2>
 * <pre>{@code
 * ## POST /api/login
 *
 * | username | password | status | code               |
 * |----------|----------|--------|---------------------|
 * | ""       | Secret#1 | 400    | USERNAME_REQUIRED   |
 * | alice    | 123456   | 400    | PASSWORD_TOO_SHORT  |
 * }</pre>
 *
 * <h2>列的语义</h2>
 * <ul>
 *   <li><b>status</b> 列 → 期望 HTTP 状态码（必须是整数）；</li>
 *   <li><b>code</b> 列 → 期望响应体 {@code $.code}；</li>
 *   <li>其余列 → 请求字段（字段值会被合并进需求正文的 UI 步骤）。</li>
 * </ul>
 *
 * <h2>为什么数字与字符串必须分清</h2>
 * <p>响应体的 {@code $.code} 可能是 JSON 数字（{@code 0}），也可能是 JSON 字符串（{@code "0"}）。
 * 框架的 JSONPath 比较是「两边都是 Number 才按数值比，否则按 equals」——数字期望配字符串实际
 * （或反过来）必然判不等，且这种失败与"接口真的错了"长得一样，排查时极难分辨。
 * 因此这里把类型判定钉在<b>单元格写法</b>上：裸数字按 JSON 数字断言，带引号按 JSON 字符串断言。
 * 解析期就把这个结论记进 {@link ApiCaseRow}，生成期据此选择步骤短语，
 * 运行期由框架自身的 JSONPath 断言器按同一口径比较。</p>
 *
 * <p>解析器零 IO、零 LLM：输入就是表格文本本身，便于 MCP 桥与 CLI 共用。</p>
 */
public final class ApiCaseTableParser {

    /** 接口标题：{@code ## POST /api/login}。 */
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.+)$");

    /** 表格单元格的竖线分隔（markdown 里 {@code \|} 是转义的竖线，不算分隔符）。 */
    private static final Pattern CELL_SEPARATOR = Pattern.compile("(?<!\\\\)\\|");

    /** 分隔行：只由 {@code -} / {@code :} / 空格组成。 */
    private static final Pattern SEPARATOR_CELL = Pattern.compile("^[-: ]+$");

    /** 裸整数（JSON 数字业务码）。 */
    private static final Pattern INTEGER = Pattern.compile("-?\\d+");

    /** 方法形状的词：字母开头，可能带路径（"POST" / "POST/api/login"），用于把「接口标题」与「普通标题」分开。 */
    private static final Pattern METHOD_TOKEN = Pattern.compile("^([A-Za-z]+)(/.*)?$");

    /** 允许的 HTTP 方法。 */
    private static final Set<String> HTTP_METHODS = Set.of(
            "GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS");

    /** 断言列名（小写比较）。 */
    private static final String STATUS_COLUMN = "status";
    private static final String CODE_COLUMN = "code";

    private ApiCaseTableParser() {
    }

    /**
     * 解析一份接口案例表。
     *
     * @param markdown   表格文本（整个 md 文件内容）
     * @param sourceName 来源名（文件名；报错时用它定位）
     * @throws IllegalArgumentException 表格结构不合法（缺接口标题、缺断言列、状态码非整数…）
     */
    public static ApiCaseTable parse(String markdown, String sourceName) {
        if (markdown == null || markdown.isBlank()) {
            throw new IllegalArgumentException("接口案例表为空：" + sourceName);
        }
        List<ApiCaseEndpoint> endpoints = new ArrayList<>();
        String currentMethod = null;
        String currentPath = null;
        List<String[]> pendingTable = new ArrayList<>();

        String[] lines = markdown.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher heading = HEADING.matcher(line);
            if (heading.matches()) {
                String title = heading.group(1).trim();
                //  上一段表格若已读完，先结算它：新标题意味着换接口了
                if (!pendingTable.isEmpty()) {
                    endpoints.add(toEndpoint(currentMethod, currentPath, pendingTable, sourceName));
                    pendingTable = new ArrayList<>();
                }
                if (!isEndpointHeading(title)) {
                    //  普通标题（文档标题、章节说明）：不是接口段。
                    //  但它<b>结束</b>当前接口的作用域——否则它下面的表格会被静默算到上一个接口头上，
                    //  期望值张冠李戴，比直接报错更难发现。
                    currentMethod = null;
                    currentPath = null;
                    continue;
                }
                String[] methodAndPath = splitMethodAndPath(title, sourceName, i + 1);
                currentMethod = methodAndPath[0];
                currentPath = methodAndPath[1];
                continue;
            }
            if (isTableRow(line)) {
                pendingTable.add(splitCells(line));
                continue;
            }
            //  普通散文：忽略（案例表允许写说明文字）
        }
        if (!pendingTable.isEmpty()) {
            endpoints.add(toEndpoint(currentMethod, currentPath, pendingTable, sourceName));
        }
        if (endpoints.isEmpty()) {
            throw new IllegalArgumentException("接口案例表里没有可解析的接口段（需要 '## METHOD /path' 标题 + 表格）："
                    + sourceName);
        }
        return new ApiCaseTable(sourceName, endpoints);
    }

    /**
     * 这个标题是不是「接口标题」。
     *
     * <p>案例表文件里通常还有别的标题：文档标题（{@code # 登录的接口案例}）、
     * 章节小标题（{@code ## 正常流程}）。它们<b>不是</b>接口段，若按接口标题解析，
     * 第一行就会报"标题必须写成 METHOD /path"——报错指向的是使用者写对了的东西。</p>
     *
     * <p>判定按<b>形状</b>而不是标题层级：首个词是 HTTP 方法，且其后紧跟 {@code /path}
     * （{@code ## POST /api/login}）或与路径连写（{@code ## POST/api/login}）时才算接口标题。
     * 这样 {@code # 登录的接口案例}、{@code ## 正常流程}、{@code ## GET 数据说明} 都被放过，
     * 而漏空格的写法会得到一条可执行的报错（而不是"整个文件都看不懂"）。</p>
     */
    private static boolean isEndpointHeading(String title) {
        String[] parts = title.split("\\s+", 2);
        Matcher method = METHOD_TOKEN.matcher(parts[0]);
        if (!method.matches()) {
            return false;
        }
        if (method.group(2) != null) {
            //  方法与路径连写（"POST/api/login"）：是接口标题，交给 splitMethodAndPath 报错
            return true;
        }
        if (!HTTP_METHODS.contains(method.group(1).toUpperCase(Locale.ROOT))) {
            //  未知方法：只有后跟 "/path" 时才当接口标题（好报错），否则当普通标题放过
            return parts.length == 2 && parts[1].startsWith("/");
        }
        //  已知方法：必须后跟 "/path" 才是接口标题（"GET 数据说明" 是章节，不是接口）
        return parts.length == 2 && parts[1].startsWith("/");
    }

    /** {@code POST /api/login} → {@code ["POST", "/api/login"]}。 */
    private static String[] splitMethodAndPath(String heading, String sourceName, int lineNo) {
        String[] parts = heading.split("\\s+", 2);
        Matcher method = METHOD_TOKEN.matcher(parts[0]);
        if (!method.matches()) {
            throw new IllegalArgumentException("接口标题必须写成 'METHOD /path'（如 '## POST /api/login'）："
                    + sourceName + " 第 " + lineNo + " 行");
        }
        if (method.group(2) != null) {
            //  常见手误：方法与路径连写（"POST/api/login"）。这里点名说清，少一次猜测。
            throw new IllegalArgumentException("接口标题里方法与路径之间要有一个空格"
                    + "（如 '## " + method.group(1).toUpperCase(Locale.ROOT) + " /api/login'，当前是 '"
                    + heading + "'）：" + sourceName + " 第 " + lineNo + " 行");
        }
        if (parts.length < 2) {
            throw new IllegalArgumentException("接口标题必须写成 'METHOD /path'（如 '## POST /api/login'）："
                    + sourceName + " 第 " + lineNo + " 行");
        }
        String httpMethod = method.group(1).toUpperCase(Locale.ROOT);
        if (!HTTP_METHODS.contains(httpMethod)) {
            throw new IllegalArgumentException("未知的 HTTP 方法 [" + parts[0] + "]：" + sourceName
                    + " 第 " + lineNo + " 行（可用：" + String.join("/", HTTP_METHODS.stream().sorted().toList()) + "）");
        }
        String path = parts[1].trim();
        if (path.isEmpty()) {
            throw new IllegalArgumentException("接口标题缺少路径：" + sourceName + " 第 " + lineNo + " 行");
        }
        return new String[]{httpMethod, path};
    }

    /** 表格行 → 单元格（去首尾竖线后按竖线切）。 */
    private static String[] splitCells(String line) {
        String body = line;
        if (body.startsWith("|")) {
            body = body.substring(1);
        }
        if (body.endsWith("|")) {
            body = body.substring(0, body.length() - 1);
        }
        String[] raw = CELL_SEPARATOR.split(body, -1);
        String[] cells = new String[raw.length];
        for (int i = 0; i < raw.length; i++) {
            cells[i] = raw[i].replace("\\|", "|").trim();
        }
        return cells;
    }

    private static boolean isTableRow(String line) {
        return line.startsWith("|");
    }

    /** 表格 → 一个接口的端点。 */
    private static ApiCaseEndpoint toEndpoint(String method, String path,
                                              List<String[]> table, String sourceName) {
        if (method == null || path == null) {
            throw new IllegalArgumentException("表格前面没有接口标题（需要 '## METHOD /path'）：" + sourceName
                    + "（若这段表格属于某个接口，请在该表格上方补一个接口标题）");
        }
        String[] header = table.get(0);
        if (table.size() < 2) {
            throw new IllegalArgumentException("接口 " + method + " " + path
                    + " 的表格缺少分隔行（形如 '|---|---|'）：" + sourceName);
        }
        if (!isSeparatorRow(table.get(1))) {
            throw new IllegalArgumentException("接口 " + method + " " + path
                    + " 的表格第二行必须是分隔行（形如 '|---|---|'）：" + sourceName);
        }
        List<String> fieldNames = new ArrayList<>();
        int statusColumn = -1;
        int codeColumn = -1;
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < header.length; i++) {
            String name = header[i];
            if (name.isEmpty()) {
                throw new IllegalArgumentException("接口 " + method + " " + path
                        + " 的表格有空列名：" + sourceName);
            }
            if (!seen.add(name.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("接口 " + method + " " + path
                        + " 的表格有重复列名 [" + name + "]：" + sourceName);
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (STATUS_COLUMN.equals(lower)) {
                statusColumn = i;
            } else if (CODE_COLUMN.equals(lower)) {
                codeColumn = i;
            } else {
                fieldNames.add(name);
            }
        }
        if (statusColumn < 0 && codeColumn < 0) {
            throw new IllegalArgumentException("接口 " + method + " " + path
                    + " 的表格必须有断言列（status 或 code）：" + sourceName);
        }
        List<ApiCaseRow> rows = new ArrayList<>();
        for (int r = 2; r < table.size(); r++) {
            String[] cells = table.get(r);
            if (cells.length != header.length) {
                throw new IllegalArgumentException("接口 " + method + " " + path + " 的表格第 " + (r + 1)
                        + " 行有 " + cells.length + " 个单元格，表头是 " + header.length + " 个：" + sourceName);
            }
            rows.add(toRow(method, path, fieldNames, header.length, cells, statusColumn, codeColumn,
                    sourceName, r + 1));
        }
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("接口 " + method + " " + path + " 的表格没有数据行：" + sourceName);
        }
        return new ApiCaseEndpoint(method, path, fieldNames, rows);
    }

    /** 数据行 → 一个案例。 */
    private static ApiCaseRow toRow(String method, String path, List<String> fieldNames, int headerSize,
                                    String[] cells, int statusColumn, int codeColumn,
                                    String sourceName, int lineNo) {
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 0; i < fieldNames.size(); i++) {
            int cellIndex = indexOfColumn(headerSize, i, statusColumn, codeColumn);
            values.put(fieldNames.get(i), unquote(cells[cellIndex]));
        }
        Integer expectedStatus = null;
        if (statusColumn >= 0) {
            String raw = cells[statusColumn];
            if (!raw.isEmpty()) {
                try {
                    expectedStatus = Integer.valueOf(raw);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("接口 " + method + " " + path + " 的 status 必须是整数，实际 ["
                            + raw + "]：" + sourceName + " 第 " + lineNo + " 行");
                }
            }
        }
        String expectedCode = null;
        boolean codeIsNumber = false;
        if (codeColumn >= 0) {
            String raw = cells[codeColumn];
            if (!raw.isEmpty()) {
                if (isQuoted(raw)) {
                    expectedCode = unquote(raw);
                } else if (INTEGER.matcher(raw).matches()) {
                    expectedCode = raw;
                    codeIsNumber = true;
                } else {
                    expectedCode = raw;
                }
            }
        }
        if (expectedStatus == null && expectedCode == null) {
            throw new IllegalArgumentException("接口 " + method + " " + path + " 的表格第 " + lineNo
                    + " 行既没有 status 也没有 code，取值不会被断言：" + sourceName);
        }
        return new ApiCaseRow(values, expectedStatus, expectedCode, codeIsNumber);
    }

    /** 请求字段列在原表格里的下标（断言列被剔除过，这里按顺序映射回去）。 */
    private static int indexOfColumn(int headerSize, int fieldIndex, int statusColumn, int codeColumn) {
        int seen = 0;
        for (int cell = 0; cell < headerSize; cell++) {
            if (cell == statusColumn || cell == codeColumn) {
                continue;
            }
            if (seen == fieldIndex) {
                return cell;
            }
            seen++;
        }
        throw new IllegalStateException("字段列下标越界：" + fieldIndex + "/" + headerSize);
    }

    private static boolean isSeparatorRow(String[] cells) {
        if (cells.length == 0) {
            return false;
        }
        for (String cell : cells) {
            if (!SEPARATOR_CELL.matcher(cell).matches() || !cell.contains("-")) {
                return false;
            }
        }
        return true;
    }

    private static boolean isQuoted(String cell) {
        return cell.length() >= 2 && cell.startsWith("\"") && cell.endsWith("\"");
    }

    /** 去掉成对的双引号（表格里 {@code ""} 表示空串）。 */
    private static String unquote(String cell) {
        return isQuoted(cell) ? cell.substring(1, cell.length() - 1) : cell;
    }
}
