package com.hsbc.cmb.hk.dbb.automation.framework.web.listener;

import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridge;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridgeRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.microsoft.playwright.Page;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 失败时当前页面源码快照采集（报告 per-case 页 "Page source" Tab 的数据源）。
 *
 * <p>与失败截图并列采集，但走独立链路（{@link ReportingBridge#pageSourceTarget()} /
 * {@link ReportingBridge#attachPageSource(Path)}，同 trace/video 模式），不塞进文本附件：
 * 源码作为<b>独立 HTML 文件</b>用 iframe 渲染，才能保留页面自身样式、看到完整渲染后的页面。</p>
 *
 * <p><b>样式保真（企业级：离线可归档）</b>：先把外链 CSS 抓取内联为 {@code <style>}，并把 CSS 内
 * 相对 {@code url()}/{@code @import} 绝对化——报告离线、跨网络也能还原页面样式，不依赖源站可达性；
 * 抓取失败/超限时保留原 link，再由 {@code <head>} 里最前面注入的 {@code <base href="<page.url()>">}
 * 兜底（图片等未内联资源仍回源站解析）。源码本身完整保留（含 doctype/head/body），
 * 既能在 iframe 看渲染页，也能切到源码视图逐行排查。</p>
 *
 * <p>诊断证据不得影响测试：全程 try/catch 静默，任何失败只 debug 日志、不抛异常。</p>
 */
final class FailurePageSourceHandler {

    private static final Logger logger = LoggerFactory.getLogger(FailurePageSourceHandler.class);
    private static final Pattern HEAD_OPEN = Pattern.compile("(?i)<head[^>]*>");
    private static final Pattern HEAD_CLOSE = Pattern.compile("(?i)</head>");
    /** 匹配 <link rel="stylesheet" href="...">，rel/href 顺序与引号种类任意。 */
    private static final Pattern CSS_LINK = Pattern.compile(
            "(?is)<link\\b[^>]*\\brel\\s*=\\s*['\"]?stylesheet['\"]?[^>]*/?>");
    private static final Pattern HREF_ATTR = Pattern.compile("(?is)\\bhref\\s*=\\s*(['\"])(.*?)\\1");
    /** 匹配 CSS 中的 url(...) 与 @import，用于相对路径绝对化。 */
    private static final Pattern CSS_URL = Pattern.compile("(?i)\\burl\\(\\s*(['\"]?)([^'\")]+)\\1\\s*\\)");
    private static final Pattern CSS_IMPORT = Pattern.compile("(?i)@import\\s+(['\"])([^'\"]+)\\1");
    private static final int MAX_CSS_BYTES = 2 * 1024 * 1024;   // 单份 CSS 上限 2MB，超限放弃内联走 base 兜底
    private static final int MAX_TOTAL_CSS = 4 * 1024 * 1024;   // 所有 CSS 合计上限 4MB，防止超大页面撑爆报告
    private static final HttpClient CSS_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private FailurePageSourceHandler() {
    }

    /** 在失败回调处调用；非报告环境 / 无页面 / 采集失败均安全 no-op。 */
    static void capture() {
        try {
            ReportingBridge bridge = ReportingBridgeRegistry.get();
            if (!bridge.isReportingActive()) {
                return;
            }
            Path target = bridge.pageSourceTarget();
            if (target == null) {
                return;
            }
            Page page = PlaywrightManager.getPageThreadLocal();
            if (page == null || page.isClosed()) {
                return;
            }
            String html = page.content();
            if (html == null || html.isEmpty()) {
                return;
            }
            String pageUrl = safeUrl(page);
            // ① 把外链 CSS 抓下来内联（并把 CSS 内相对 url()/@import 绝对化），实现离线保真；
            //    抓取失败/超限的 link 原样保留。② 注入 base 作为兜底（图片/未内联资源仍回源站）。
            String inlined = inlineStylesheets(html, pageUrl);
            String withBase = injectBase(inlined, pageUrl);
            // getParent() 对无目录的单文件名返回 null（SpotBugs NP_NULL_ON_SOME_PATH_FROM_RETURN_VALUE）：
            // 报告侧给的落点是绝对路径必然有父目录；这里兜底 null 用当前目录，避免 NPE。
            Path parent = target.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(target, withBase, StandardCharsets.UTF_8);
            bridge.attachPageSource(target);
            logger.debug("Failure page source captured: {}", target.getFileName());
        } catch (Throwable t) {
            logger.debug("Failed to capture page source on failure", t);
        }
    }

    /**
     * 把外链 CSS 内联为 {@code <style>}，实现报告离线可看、不依赖源站网络/登录态。
     *
     * <p>每个 {@code <link rel=stylesheet>}：解析 href 绝对 URL → GET 抓取 → CSS 内相对
     * {@code url()}/{@code @import} 以该 CSS 的 URL 为基准绝对化 → 用 {@code <style>} 替换 link。
     * 任一环节失败（无 URL / 非 http / 超时 / 超体积 / 解析异常）则保留原 link，由后续 {@code <base>} 兜底，
     * 保证诊断证据采集永不因样式处理失败而丢失。总量与单份都设上限，避免畸形页面撑爆报告。</p>
     */
    static String inlineStylesheets(String html, String pageUrl) {
        if (html == null || html.isEmpty() || pageUrl == null || pageUrl.isBlank()) {
            return html;
        }
        Matcher linkMatcher = CSS_LINK.matcher(html);
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        int totalBytes = 0;
        int inlined = 0;
        while (linkMatcher.find()) {
            String linkTag = linkMatcher.group();
            String href = hrefOf(linkTag);
            String absUrl = resolve(href, pageUrl);
            String css = (absUrl != null && totalBytes < MAX_TOTAL_CSS) ? fetchCss(absUrl) : null;
            if (css == null) {
                continue; // 保留原 link（out 不追加，靠下方 cursor 区间原样输出）
            }
            byte[] cssBytes = css.getBytes(StandardCharsets.UTF_8);
            if (cssBytes.length > MAX_CSS_BYTES || totalBytes + cssBytes.length > MAX_TOTAL_CSS) {
                continue;
            }
            totalBytes += cssBytes.length;
            String inlinedCss = absolutizeCssUrls(css, absUrl);
            out.append(html, cursor, linkMatcher.start());
            out.append("<style>/* inlined: ").append(absUrl.replace("*/", "*/ ")).append(" */\n")
                    .append(inlinedCss).append("\n</style>");
            cursor = linkMatcher.end();
            inlined++;
        }
        if (inlined == 0) {
            return html;
        }
        out.append(html, cursor, html.length());
        logger.debug("Inlined {} stylesheet(s), {} bytes for failure page source", inlined, totalBytes);
        return out.toString();
    }

    /** 从 link 标签取 href 属性值；无 href 返回 null。 */
    private static String hrefOf(String linkTag) {
        Matcher m = HREF_ATTR.matcher(linkTag);
        return m.find() ? m.group(2) : null;
    }

    /** 把 href 相对 pageUrl 解析成绝对 http(s) URL；非 http(s) 或非法返回 null。 */
    private static String resolve(String href, String pageUrl) {
        if (href == null || href.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(pageUrl).resolve(href);
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    ? uri.toASCIIString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** GET 抓取 CSS 文本；失败/非 2xx/超限返回 null，绝不抛异常。 */
    private static String fetchCss(String absUrl) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(absUrl))
                    .timeout(Duration.ofSeconds(5))
                    .header("Accept", "text/css,*/*;q=0.1")
                    .GET().build();
            HttpResponse<String> resp = CSS_HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() / 100 != 2) {
                return null;
            }
            String body = resp.body();
            return body == null || body.isEmpty() ? null : body;
        } catch (Throwable t) {
            logger.debug("CSS inline skipped (fetch failed): {}", absUrl);
            return null;
        }
    }

    /**
     * 把 CSS 里的相对 {@code url(...)} / {@code @import} 以 cssUrl 为基准绝对化。
     * 内联后 {@code <style>} 的相对 URL 会相对文档解析而非原 CSS 文件，必须改写否则图片/字体 404。
     */
    static String absolutizeCssUrls(String css, String cssUrl) {
        if (css == null || css.isEmpty() || cssUrl == null) {
            return css;
        }
        Matcher urls = CSS_URL.matcher(css);
        StringBuffer out = new StringBuffer();
        while (urls.find()) {
            String abs = resolve(urls.group(2), cssUrl);
            String replacement = abs != null ? "url(" + urls.group(1) + abs + urls.group(1) + ")" : urls.group();
            urls.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        urls.appendTail(out);
        Matcher imports = CSS_IMPORT.matcher(out.toString());
        StringBuffer out2 = new StringBuffer();
        while (imports.find()) {
            String abs = resolve(imports.group(2), cssUrl);
            String replacement = abs != null ? "@import " + imports.group(1) + abs + imports.group(1) : imports.group();
            imports.appendReplacement(out2, Matcher.quoteReplacement(replacement));
        }
        imports.appendTail(out2);
        return out2.toString();
    }

    /**
     * 注入 {@code <base href>}：必须插在 {@code <head>} 内<b>最前面</b>（早于所有 CSS/JS link），
     * 否则浏览器解析前面的根相对/相对路径资源时还没读到 base，会按报告页自身 origin 解析而 404，
     * 表现为失败页 iframe "有内容但无样式"。无 head 时退化为置于文档开头。
     */
    static String injectBase(String html, String pageUrl) {
        if (pageUrl == null || pageUrl.isBlank()) {
            return html;
        }
        // base href 须以 / 结尾（代表"目录"）：否则页内纯相对路径（如 css/app.css）会被解析到
        // 上一级目录而 404；根相对路径（/static/...）不受影响，但统一补 / 更稳妥。
        String normalized = pageUrl.endsWith("/") ? pageUrl : pageUrl + "/";
        String escaped = normalized.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;");
        String baseTag = "<base href=\"" + escaped + "\">";
        java.util.regex.Matcher head = HEAD_OPEN.matcher(html);
        if (head.find()) {
            // 插在 <head ...> 之后，成为 head 第一个子元素，确保早于任何 link/script。
            return head.replaceFirst(java.util.regex.Matcher.quoteReplacement(head.group() + baseTag));
        }
        if (HEAD_CLOSE.matcher(html).find()) {
            return HEAD_CLOSE.matcher(html).replaceFirst(
                    java.util.regex.Matcher.quoteReplacement(baseTag + "</head>"));
        }
        return baseTag + "\n" + html;
    }

    private static String safeUrl(Page page) {
        try {
            return page.url();
        } catch (Throwable t) {
            return null;
        }
    }
}
