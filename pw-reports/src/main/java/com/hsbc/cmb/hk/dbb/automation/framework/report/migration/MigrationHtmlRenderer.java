package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Iterator;
import java.util.Map;

/**
 * 报告 JSON → <b>单文件 HTML</b>（内联 CSS/JS，零外部资源）。
 *
 * <p>布局：顶部总览 → 中部 API 列表（按 stableKey 排序）→ 展开项并排展示 baseline / candidate
 * 的全部字段组，差异字段高亮；正文默认只显示 {@code preview} 与 {@code bytes}，{@code sidecar}
 * 存在时给出同目录相对链接（离线可打开）。</p>
 *
 * <p>安全：所有动态文本都过 {@link #esc(String)}；不输出覆盖来源、不输出未脱敏内容
 * （快照本身已在 sink 侧过 {@code ScrubGate}）。</p>
 */
public final class MigrationHtmlRenderer {

    private static final String CSS = """
            :root{--bg:#0f172a;--panel:#111c33;--fg:#e6edf7;--muted:#93a4bd;--err:#ef4444;
                  --warn:#f59e0b;--ok:#10b981;--inc:#8b5cf6;--line:#1f2d47}
            *{box-sizing:border-box}
            body{margin:0;padding:24px;background:var(--bg);color:var(--fg);
                 font:13px/1.55 -apple-system,Segoe UI,Roboto,"Helvetica Neue",Arial,sans-serif}
            h1{font-size:20px;margin:0 0 12px}
            .cards{display:flex;gap:12px;flex-wrap:wrap;margin-bottom:18px}
            .card{background:var(--panel);border:1px solid var(--line);border-radius:10px;
                  padding:12px 16px;min-width:120px}
            .card b{display:block;font-size:22px;margin-bottom:2px}
            .muted{color:var(--muted)}
            table{width:100%;border-collapse:collapse;background:var(--panel);
                  border:1px solid var(--line);border-radius:10px;overflow:hidden}
            th,td{padding:8px 10px;text-align:left;border-bottom:1px solid var(--line);
                  vertical-align:top;font-size:12px}
            th{background:#0c1526;color:var(--muted);font-weight:600;text-transform:uppercase;
               letter-spacing:.04em;font-size:11px}
            tr:last-child td{border-bottom:none}
            .v{display:inline-block;padding:1px 8px;border-radius:999px;font-size:11px;font-weight:600}
            .v-EQUAL{background:rgba(16,185,129,.15);color:var(--ok)}
            .v-PASS_WITH_WARN{background:rgba(245,158,11,.15);color:var(--warn)}
            .v-FAIL{background:rgba(239,68,68,.15);color:var(--err)}
            .v-INCONCLUSIVE{background:rgba(139,92,246,.18);color:var(--inc)}
            details{margin:6px 0}
            summary{cursor:pointer;padding:4px 0}
            pre{margin:0;white-space:pre-wrap;word-break:break-all;background:#0b1220;
                border:1px solid var(--line);border-radius:8px;padding:8px;max-height:320px;
                overflow:auto;font:12px/1.5 ui-monospace,SFMono-Regular,Consolas,monospace}
            .cols{display:grid;grid-template-columns:1fr 1fr;gap:10px}
            .grp{margin:6px 0 0}
            .grp>span{color:var(--muted);font-size:11px;text-transform:uppercase;letter-spacing:.05em}
            .diff td:nth-child(2),.diff td:nth-child(3){font-family:ui-monospace,Consolas,monospace}
            .hit{background:rgba(239,68,68,.12)}
            .filters{margin:10px 0 14px;display:flex;gap:8px;flex-wrap:wrap}
            .filters button{background:var(--panel);color:var(--fg);border:1px solid var(--line);
                            border-radius:999px;padding:4px 12px;cursor:pointer;font-size:12px}
            .filters button[aria-pressed=true]{border-color:#3b82f6;color:#93c5fd}
            a{color:#60a5fa}
            """;

    private static final String SCRIPT = """
            (function(){
              var btns=document.querySelectorAll('.filters button');
              btns.forEach(function(b){
                b.addEventListener('click',function(){
                  var f=b.getAttribute('data-filter');
                  var on=b.getAttribute('aria-pressed')==='true';
                  btns.forEach(function(x){x.setAttribute('aria-pressed','false');});
                  b.setAttribute('aria-pressed', on?'false':'true');
                  var active=on?null:f;
                  document.querySelectorAll('tbody tr.api').forEach(function(tr){
                    var v=tr.getAttribute('data-verdict');
                    tr.style.display=(!active||v===active)?'':'none';
                  });
                });
              });
            })();
            """;

    /** 渲染完整 HTML 文档。 */
    public String render(JsonNode report) {
        StringBuilder html = new StringBuilder(16_384);
        html.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
                .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
                .append("<title>API 迁移比对报告</title><style>").append(CSS).append("</style></head><body>");
        html.append("<h1>API 迁移比对报告</h1>");
        html.append("<p class=\"muted\">runId ").append(esc(text(report, "runId")))
                .append(" · 生成于 ").append(esc(text(report, "generatedAt")))
                .append(" · 模式 ").append(esc(text(report, "mode")))
                .append(" · schema ").append(esc(text(report, "schemaVersion")))
                .append("</p>");

        JsonNode summary = report.path("summary");
        html.append("<div class=\"cards\">");
        card(html, "总 API", summary.path("totalApis").asText("0"));
        card(html, "相等", summary.path("equal").asText("0"));
        card(html, "有差异", summary.path("withError").asText("0"));
        card(html, "仅告警", summary.path("withWarnOnly").asText("0"));
        card(html, "不可比", summary.path("inconclusive").asText("0"));
        html.append("<div class=\"card\"><span class=\"muted\">结论</span><b class=\"v v-")
                .append(esc(summary.path("verdict").asText("INCONCLUSIVE"))).append("\">")
                .append(esc(summary.path("verdict").asText("INCONCLUSIVE"))).append("</b></div>");
        html.append("</div>");

        JsonNode evidence = report.path("evidence");
        if (evidence.path("inconclusiveReasons").size() > 0) {
            html.append("<p class=\"muted\">不可比原因：")
                    .append(esc(join(evidence.path("inconclusiveReasons")))).append("</p>");
        }
        html.append("<p class=\"muted\">configFingerprint ").append(esc(text(report, "configFingerprint")))
                .append(" · captureError ").append(evidence.path("captureError").asText("0")).append("</p>");

        html.append("<div class=\"filters\">");
        for (String f : new String[]{"FAIL", "PASS_WITH_WARN", "EQUAL", "INCONCLUSIVE"}) {
            html.append("<button type=\"button\" data-filter=\"").append(f)
                    .append("\" aria-pressed=\"false\">").append(f).append("</button>");
        }
        html.append("</div>");

        html.append("<table><thead><tr><th>结论</th><th>API</th><th>方法</th><th>用例</th>")
                .append("<th>差异</th></tr></thead><tbody>");
        JsonNode apis = report.path("apis");
        for (JsonNode api : apis) {
            appendApiRow(html, api);
        }
        html.append("</tbody></table>");
        html.append("<script>").append(SCRIPT).append("</script></body></html>");
        return html.toString();
    }

    private void appendApiRow(StringBuilder html, JsonNode api) {
        String verdict = api.path("verdict").asText("INCONCLUSIVE");
        int diffCount = api.path("diffs").size();
        html.append("<tr class=\"api\" data-verdict=\"").append(esc(verdict)).append("\">")
                .append("<td><span class=\"v v-").append(esc(verdict)).append("\">")
                .append(esc(verdict)).append("</span></td>")
                .append("<td>").append(esc(api.path("entityName").asText("")))
                .append("<div class=\"muted\">").append(esc(api.path("basePath").asText("")))
                .append(esc(api.path("endpoint").asText(""))).append("</div></td>")
                .append("<td>").append(esc(api.path("method").asText(""))).append("</td>")
                .append("<td>").append(esc(api.path("caseId").asText(""))).append("</td>")
                .append("<td>").append(diffCount).append("</td></tr>");
        html.append("<tr class=\"api\" data-verdict=\"").append(esc(verdict)).append("\">")
                .append("<td colspan=\"5\">");
        html.append("<details><summary>展开 baseline / candidate 全字段与差异</summary>");
        appendDiffs(html, api.path("diffs"));
        html.append("<div class=\"cols\"><div>");
        appendSide(html, "baseline", api.path("baseline"), api.path("diffs"));
        html.append("</div><div>");
        appendSide(html, "candidate", api.path("candidate"), api.path("diffs"));
        html.append("</div></div>");
        html.append("</details></td></tr>");
    }

    private void appendDiffs(StringBuilder html, JsonNode diffs) {
        if (diffs.size() == 0) {
            html.append("<p class=\"muted\">无差异</p>");
            return;
        }
        html.append("<table><thead><tr><th>等级</th><th>路径</th><th>类型</th>")
                .append("<th>baseline</th><th>candidate</th></tr></thead><tbody>");
        for (JsonNode diff : diffs) {
            String level = diff.path("level").asText("");
            html.append("<tr").append("ERROR".equals(level) ? " class=\"hit\"" : "").append(">")
                    .append("<td>").append(esc(level)).append("</td>")
                    .append("<td>").append(esc(diff.path("path").asText(""))).append("</td>")
                    .append("<td>").append(esc(diff.path("type").asText(""))).append("</td>")
                    .append("<td>").append(esc(shorten(diff.path("baseline").asText("")))).append("</td>")
                    .append("<td>").append(esc(shorten(diff.path("candidate").asText("")))).append("</td>")
                    .append("</tr>");
        }
        html.append("</tbody></table>");
    }

    /** 并排展示一侧的全部字段组。 */
    private void appendSide(StringBuilder html, String label, JsonNode side, JsonNode diffs) {
        html.append("<h3>").append(esc(label)).append("</h3>");
        if (side == null || side.isNull() || side.isMissingNode()) {
            html.append("<p class=\"muted\">该侧无记录</p>");
            return;
        }
        html.append("<div class=\"grp\"><span>标识 / Host</span><pre>")
                .append(esc("url: " + side.path("url").asText("") + "\n"
                        + "baseUri: " + side.path("baseUri").asText("") + "\n"
                        + "stable occurrence: " + side.path("occurrenceIndex").asText("")))
                .append("</pre></div>");
        appendGroup(html, "request.headers", side.path("request").path("headers"), diffs);
        appendGroup(html, "request.pathParams", side.path("request").path("pathParams"), diffs);
        appendGroup(html, "request.queryParams", side.path("request").path("queryParams"), diffs);
        appendGroup(html, "request.formParams", side.path("request").path("formParams"), diffs);
        appendGroup(html, "request.cookies", side.path("request").path("cookies"), diffs);
        appendBody(html, "request.body", side.path("request").path("body"));
        html.append("<div class=\"grp\"><span>response</span><pre>")
                .append(esc("responseCode: " + side.path("response").path("responseCode").asText("")
                        + "\nstatus: " + side.path("response").path("status").asText("")
                        + "\nerror: " + side.path("response").path("error").asText("")
                        + "\nelapsedMs: " + side.path("elapsedMs").asText("")))
                .append("</pre></div>");
        appendGroup(html, "response.headers", side.path("response").path("headers"), diffs);
        appendGroup(html, "response.cookies", side.path("response").path("cookies"), diffs);
        appendGroup(html, "cookieAttributes", side.path("cookieAttributes"), diffs);
        appendBody(html, "response.body", side.path("response").path("body"));
    }

    private void appendGroup(StringBuilder html, String path, JsonNode group, JsonNode diffs) {
        if (group == null || group.isNull()) {
            return;
        }
        html.append("<div class=\"grp\"><span>").append(esc(path)).append("</span><pre>")
                .append(esc(pretty(group))).append("</pre></div>");
    }

    private void appendBody(StringBuilder html, String path, JsonNode body) {
        if (body == null || body.isNull()) {
            return;
        }
        html.append("<div class=\"grp\"><span>").append(esc(path)).append("</span><pre>")
                .append(esc("sha256: " + body.path("sha256").asText("") + "\n"
                        + "bytes: " + body.path("bytes").asText("0") + "\n"
                        + "preview: " + body.path("preview").asText("")))
                .append("</pre>");
        String sidecar = body.path("sidecar").asText("");
        if (!sidecar.isEmpty()) {
            html.append("<a href=\"").append(esc(sidecar)).append("\" target=\"_blank\" rel=\"noopener\">")
                    .append("查看完整正文</a>");
        }
        String inline = body.path("text").asText("");
        if (!inline.isEmpty()) {
            html.append("<details><summary>内联正文</summary><pre>").append(esc(inline))
                    .append("</pre></details>");
        }
        html.append("</div>");
    }

    private static void card(StringBuilder html, String label, String value) {
        html.append("<div class=\"card\"><span class=\"muted\">").append(esc(label)).append("</span><b>")
                .append(esc(value)).append("</b></div>");
    }

    private static String pretty(JsonNode node) {
        StringBuilder out = new StringBuilder();
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                out.append(e.getKey()).append(": ").append(e.getValue().asText("")).append('\n');
            }
        } else {
            out.append(node.asText(""));
        }
        return out.toString().stripTrailing();
    }

    private static String join(JsonNode array) {
        StringBuilder out = new StringBuilder();
        for (JsonNode node : array) {
            if (out.length() > 0) {
                out.append(", ");
            }
            out.append(node.asText(""));
        }
        return out.toString();
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText("");
    }

    /** 单行/单值展示长度上限：只影响 HTML 表格观感，不参与比较。 */
    private static String shorten(String value) {
        if (value == null) {
            return "";
        }
        String flat = value.replace('\n', ' ');
        return flat.length() <= 240 ? flat : flat.substring(0, 240) + "…";
    }

    /** HTML 转义（含引号，避免属性注入）。 */
    private static String esc(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}