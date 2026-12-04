package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import javax.xml.parsers.DocumentBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * 各模块 jacoco 报告的汇总（只读 {@code target/site/jacoco/jacoco.xml}）。
 *
 * <p>取的是 {@code <report>} 的<b>直接子</b> {@code counter}：jacoco 在 class / method / package
 * 层也有同名节点，用 {@code getElementsByTagName} 会把子层重复累加，覆盖率看起来虚高。</p>
 *
 * <p>没有报告就是"没有数字"，不折算成 0%：0% 会被读成"代码一行没测"，而真实情况往往是
 * "报告没生成"。这两种状态必须能区分。</p>
 */
record CoverageReport(List<Module> modules) {

    record Module(String name, long lineCovered, long lineMissed,
                  long branchCovered, long branchMissed,
                  long methodCovered, long methodMissed) {

        double linePercent() {
            return percent(lineCovered, lineMissed);
        }

        double branchPercent() {
            return percent(branchCovered, branchMissed);
        }
    }

    CoverageReport {
        modules = List.copyOf(modules);
    }

    /** 扫描 {@code <root>/<module>/target/site/jacoco/jacoco.xml}；没有报告时返回空列表。 */
    static CoverageReport read(Path root) throws IOException {
        List<Path> moduleDirs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(root)) {
            stream.filter(Files::isDirectory).sorted().forEach(moduleDirs::add);
        }
        List<Module> modules = new ArrayList<>();
        for (Path moduleDir : moduleDirs) {
            Path xml = moduleDir.resolve("target").resolve("site").resolve("jacoco").resolve("jacoco.xml");
            if (Files.isRegularFile(xml)) {
                //  模块名取"相对根目录的路径"而不是 getFileName()：后者在文件系统根上可以是 null，
                //  而这里要的语义本来就是"这个模块在仓库里叫什么"，相对路径正是它。
                modules.add(parse(root.relativize(moduleDir).toString(), xml));
            }
        }
        modules.sort(Comparator.comparing(Module::name));
        return new CoverageReport(modules);
    }

    boolean isEmpty() {
        return modules.isEmpty();
    }

    long lineCovered() {
        return modules.stream().mapToLong(Module::lineCovered).sum();
    }

    long lineMissed() {
        return modules.stream().mapToLong(Module::lineMissed).sum();
    }

    long branchCovered() {
        return modules.stream().mapToLong(Module::branchCovered).sum();
    }

    long branchMissed() {
        return modules.stream().mapToLong(Module::branchMissed).sum();
    }

    double linePercent() {
        return percent(lineCovered(), lineMissed());
    }

    double branchPercent() {
        return percent(branchCovered(), branchMissed());
    }

    /** {@code -1} 表示没有可统计的行（不是 0%）。 */
    static double percent(long covered, long missed) {
        long total = covered + missed;
        return total == 0 ? -1 : covered * 100.0 / total;
    }

    static String formatPercent(double percent) {
        return percent < 0 ? "-" : String.format(Locale.ROOT, "%.1f%%", percent);
    }

    private static Module parse(String name, Path xml) throws IOException {
        DocumentBuilder builder = SafeXml.newBuilder();
        Document document;
        try {
            document = builder.parse(xml.toFile());
        } catch (SAXException e) {
            throw new IOException("jacoco 报告不是合法 XML：" + xml, e);
        }
        Element report = document.getDocumentElement();
        long lineCovered = 0;
        long lineMissed = 0;
        long branchCovered = 0;
        long branchMissed = 0;
        long methodCovered = 0;
        long methodMissed = 0;
        NodeList children = report.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE || !"counter".equals(node.getNodeName())) {
                continue;
            }
            Element counter = (Element) node;
            String type = counter.getAttribute("type");
            long missed = parseLong(counter.getAttribute("missed"));
            long covered = parseLong(counter.getAttribute("covered"));
            switch (type) {
                case "LINE" -> {
                    lineCovered = covered;
                    lineMissed = missed;
                }
                case "BRANCH" -> {
                    branchCovered = covered;
                    branchMissed = missed;
                }
                case "METHOD" -> {
                    methodCovered = covered;
                    methodMissed = missed;
                }
                default -> {
                    // INSTRUCTION / CLASS / COMPLEXITY 不参与门禁结论，忽略。
                }
            }
        }
        return new Module(name, lineCovered, lineMissed, branchCovered, branchMissed, methodCovered, methodMissed);
    }

    private static long parseLong(String raw) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
