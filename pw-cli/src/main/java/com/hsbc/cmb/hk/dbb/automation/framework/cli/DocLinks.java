package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 文档相对链接检查：{@code docs} 下的 Markdown 与仓库根的几个入口 Markdown。
 *
 * <p>为什么值得单独做：文档索引最容易腐烂——文件删了、改名了，链接还指着原处。
 * 一个死链不会让构建失败，却会让"照文档做"的人卡住，而这类问题只能靠机械检查发现。</p>
 *
 * <p><b>只查相对路径</b>：http(s)、mailto、页内锚点与以 {@code /} 开头的绝对路径不在本仓库范围内，
 * 查了只会产生噪音。代码块（``` 围栏）内的内容不当作链接。</p>
 *
 * <p>已知边界：只验证"文件在不在"，不验证 HTML 里的 {@code #anchor} 是否真的存在——
 * 那需要解析 HTML，收益远低于成本。</p>
 */
record DocLinks(int files, int links, List<Dead> dead) {

    record Dead(String file, String target) {
    }

    private static final Pattern LINK = Pattern.compile("\\]\\(([^)]+)\\)");

    private static final List<String> ROOT_DOCS = List.of(
            "README.md", "CHANGELOG.md", "CONTRIBUTING.md", "SECURITY.md");

    DocLinks {
        dead = List.copyOf(dead);
    }

    static DocLinks scan(Path root) throws IOException {
        List<Path> files = new ArrayList<>();
        for (String name : ROOT_DOCS) {
            Path candidate = root.resolve(name);
            if (Files.isRegularFile(candidate)) {
                files.add(candidate);
            }
        }
        Path docs = root.resolve("docs");
        if (Files.isDirectory(docs)) {
            try (Stream<Path> stream = Files.walk(docs)) {
                stream.filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().endsWith(".md"))
                        .sorted()
                        .forEach(files::add);
            }
        }

        int links = 0;
        Map<String, Dead> dead = new LinkedHashMap<>();
        for (Path file : files) {
            boolean inFence = false;
            String relative = root.relativize(file).toString().replace('\\', '/');
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.trim().startsWith("```")) {
                    inFence = !inFence;
                    continue;
                }
                if (inFence) {
                    continue;
                }
                Matcher matcher = LINK.matcher(line);
                while (matcher.find()) {
                    String target = normalize(matcher.group(1));
                    if (target == null) {
                        continue;
                    }
                    links++;
                    //  链接相对"所在文件的目录"解析；这里集合里的文件都来自上面的枚举（根文档或 docs 下走查），
                    //  必然有父目录——把它写成显式前提，缺了就该报出文件路径，而不是抛一个没有上下文的 NPE。
                    Path base = Objects.requireNonNull(file.getParent(), "文档文件必须位于目录下：" + file);
                    Path resolved = base.resolve(target).normalize();
                    if (!Files.exists(resolved)) {
                        String key = relative + " -> " + target;
                        dead.putIfAbsent(key, new Dead(relative, target));
                    }
                }
            }
        }
        return new DocLinks(files.size(), links, List.copyOf(dead.values()));
    }

    /** @return 需要校验的相对路径；返回 {@code null} 表示这条链接不在校验范围内 */
    private static String normalize(String raw) {
        String value = raw.trim();
        if (value.startsWith("<") && value.endsWith(">")) {
            value = value.substring(1, value.length() - 1).trim();
        }
        int space = value.indexOf(' ');
        if (space >= 0) {
            value = value.substring(0, space);
        }
        int hash = value.indexOf('#');
        if (hash >= 0) {
            value = value.substring(0, hash);
        }
        if (value.isEmpty() || value.startsWith("/")) {
            return null;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")
                || lower.startsWith("mailto:") || lower.startsWith("tel:")) {
            return null;
        }
        return value;
    }
}
