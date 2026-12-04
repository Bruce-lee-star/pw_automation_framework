package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * surefire 报告的汇总（只读 {@code TEST-*.xml}）。
 *
 * <p><b>为什么读 XML 而不是抓控制台</b>：Maven 输出受语言、插件版本、并行度影响，"Tests run: ..." 的
 * 位置和措辞会变；XML 是 surefire 的稳定契约。另外控制台里一个用例失败会打印多条摘要行，
 * 按行累加会重复计数。</p>
 *
 * <p>解析失败不降级成 0：把"报告读不了"当成"没有失败"，正是 CI 假绿的成因。</p>
 */
record SurefireSummary(int suites, int tests, int failures, int errors, int skipped) {

    /** @return 汇总；{@code reportsDir} 不存在或没有报告文件时返回 {@code null}（表示"没跑到测试阶段"） */
    static SurefireSummary read(Path reportsDir) throws IOException {
        if (!Files.isDirectory(reportsDir)) {
            return null;
        }
        List<Path> reports = new ArrayList<>();
        try (Stream<Path> stream = Files.list(reportsDir)) {
            stream.filter(path -> path.getFileName().toString().startsWith("TEST-"))
                    .filter(path -> path.getFileName().toString().endsWith(".xml"))
                    .sorted()
                    .forEach(reports::add);
        }
        if (reports.isEmpty()) {
            return null;
        }

        DocumentBuilder builder = builder();
        int suites = 0;
        int tests = 0;
        int failures = 0;
        int errors = 0;
        int skipped = 0;
        for (Path report : reports) {
            Document document;
            try {
                document = builder.parse(report.toFile());
            } catch (SAXException e) {
                throw new IOException("surefire 报告不是合法 XML：" + report, e);
            }
            NodeList nodes = document.getElementsByTagName("testsuite");
            for (int i = 0; i < nodes.getLength(); i++) {
                Element suite = (Element) nodes.item(i);
                suites++;
                tests += intAttribute(suite, "tests");
                failures += intAttribute(suite, "failures");
                errors += intAttribute(suite, "errors");
                skipped += intAttribute(suite, "skipped");
            }
        }
        return new SurefireSummary(suites, tests, failures, errors, skipped);
    }

    /** 失败用例数（{@code failures + errors}）：errors 同样是"没通过"，分开统计只会让人漏看。 */
    int failed() {
        return failures + errors;
    }

    private static DocumentBuilder builder() throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            // 报告来自构建产物，不解析 DTD / 外部实体：不让"读报告"变成新的攻击面。
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            // 默认处理器会把解析错误直接打到 stderr，看起来像本命令崩了；统一改成抛异常。
            builder.setErrorHandler(new ErrorHandler() {
                @Override
                public void warning(SAXParseException exception) {
                    // 警告不改变结论：surefire 报告没有"可继续"的告警语义。
                }

                @Override
                public void error(SAXParseException exception) throws SAXException {
                    throw exception;
                }

                @Override
                public void fatalError(SAXParseException exception) throws SAXException {
                    throw exception;
                }
            });
            return builder;
        } catch (ParserConfigurationException e) {
            throw new IOException("无法初始化 XML 解析器", e);
        }
    }

    private static int intAttribute(Element element, String name) {
        String value = element.getAttribute(name);
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
