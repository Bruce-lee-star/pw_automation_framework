package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用例工程内的扁平配置（{@code pw.properties} / {@code pw.conf}）——只读布局相关的那几项。
 *
 * <h2>为什么不直接用 ConfigReader</h2>
 * <p>{@link ConfigReader} 的文件来源是按<b>当前工作目录</b>找配置（{@code user.dir}）。但产物的落点属于
 * <b>用例工程</b>：命令可能在框架仓库里执行、却要给另一个工程生成代码（{@code pw gen --module D:\biz}）。
 * 那时 ConfigReader 读到的是框架仓库的配置，写出去的文件会落在调用者脚下而不是目标工程里 ——
 * 「配置说在哪，文件就在哪」这条承诺就断了。</p>
 *
 * <h2>覆盖顺序</h2>
 * <pre>
 *   系统属性（-D…，显式覆盖，最强）
 *     &gt; 用例工程内的 pw.properties / pw.conf（工程自己说了算）
 *       &gt; 环境变量 / 进程内 ConfigReader 的文件来源
 *         &gt; 注册表默认值
 * </pre>
 *
 * <h2>只认扁平键</h2>
 * <p>只解析 {@code key = value} / {@code key: value} 这种扁平写法（值可带引号），<b>忽略块结构</b>。
 * 布局配置本就该是扁平的（一行一个路径），块结构会让「这个键最终是什么」变得取决于解析器实现，
 * 而这里要的是"打开配置文件就能看懂"的那份确定答案。块内的内容一律忽略。</p>
 */
final class ProjectConfig {

    private final Map<String, String> values = new LinkedHashMap<>();

    private ProjectConfig() {
    }

    /**
     * 读 {@code <projectRoot>} 下的 {@code pw.properties} 与 {@code pw.conf}（后者覆盖前者）。
     * 文件不存在不是错误：没有配置就用注册表默认值。
     */
    static ProjectConfig read(Path projectRoot) {
        ProjectConfig config = new ProjectConfig();
        for (String name : List.of("pw.properties", "pw.conf")) {
            Path file = projectRoot.resolve(name);
            if (!Files.isRegularFile(file)) {
                continue;
            }
            try {
                config.values.putAll(parse(Files.readString(file, StandardCharsets.UTF_8)));
            } catch (IOException e) {
                // 读不到配置不该让生成失败：配置是"可选输入"，缺了走默认值即可，错误在真正需要时暴露
                continue;
            }
        }
        return config;
    }

    /**
     * 取值：系统属性 &gt; 工程内配置 &gt; {@link ConfigReader}（环境变量 / 进程内文件来源）&gt; 默认值。
     */
    String get(ConfigRegistry key) {
        String override = System.getProperty(key.key());
        if (override != null && !override.trim().isEmpty()) {
            return override.trim();
        }
        String local = values.get(key.key());
        if (local != null && !local.trim().isEmpty()) {
            return local.trim();
        }
        return ConfigReader.resolve(key.key(), key.defaultValue()).trim();
    }

    /** 解析扁平键值；忽略注释、空行与块内内容。 */
    static Map<String, String> parse(String content) {
        Map<String, String> out = new LinkedHashMap<>();
        int depth = 0;
        for (String rawLine : content.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                continue;
            }
            int opens = count(line, '{');
            int closes = count(line, '}');
            boolean insideBlock = depth > 0;
            depth = Math.max(0, depth + opens - closes);
            if (insideBlock || opens > 0) {
                //  块结构一律忽略：布局配置是扁平的，块内键不参与解析
                continue;
            }
            int split = separatorIndex(line);
            if (split < 0) {
                continue;
            }
            String key = line.substring(0, split).trim();
            String value = unquote(line.substring(split + 1).trim());
            if (!key.isEmpty() && !value.isEmpty()) {
                out.put(key, value);
            }
        }
        return out;
    }

    /** 找第一个未被引号包裹的 {@code =} 或 {@code :}。 */
    private static int separatorIndex(String line) {
        boolean inQuotes = false;
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == quote) {
                    inQuotes = false;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                inQuotes = true;
                quote = c;
                continue;
            }
            if (c == '=' || c == ':') {
                return i;
            }
        }
        return -1;
    }

    private static String unquote(String raw) {
        String value = raw.trim();
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static int count(String line, char target) {
        int n = 0;
        for (int i = 0; i < line.length(); i++) {
            if (line.charAt(i) == target) {
                n++;
            }
        }
        return n;
    }
}
