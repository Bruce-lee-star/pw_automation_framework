package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 极简参数表：{@code --key value}、{@code --key=value}、裸 {@code --flag}（值为 {@code true}）。
 *
 * <p><b>为什么不做"宽容解析"</b>：拼错的选项若被静默忽略，用户会以为过滤/开关生效，而实际按默认跑完
 * ——例如 {@code --tag} 写成 {@code --tags} 时，报告显示"全部通过"却根本没筛。因此每个子命令都必须
 * 通过 {@link #requireOnly(String...)} 声明它认识的选项，多余键即报错（fail-closed）。</p>
 */
final class CliOptions {

    private final Map<String, String> values;
    private final List<String> positionals;

    private CliOptions(Map<String, String> values, List<String> positionals) {
        this.values = values;
        this.positionals = positionals;
    }

    /**
     * 从 {@code args[from]} 开始解析；{@code --} 之后的全部视为位置参数。
     *
     * @throws IllegalArgumentException 选项名非法（空名）或取值缺失形态明显错误
     */
    static CliOptions parse(String[] args, int from) {
        Map<String, String> values = new LinkedHashMap<>();
        List<String> positionals = new ArrayList<>();
        if (args == null) {
            return new CliOptions(values, positionals);
        }
        for (int i = from; i < args.length; i++) {
            String arg = args[i];
            if ("--".equals(arg)) {
                for (int j = i + 1; j < args.length; j++) {
                    positionals.add(args[j]);
                }
                break;
            }
            if (!arg.startsWith("--") || arg.length() == 2) {
                positionals.add(arg);
                continue;
            }
            int eq = arg.indexOf('=');
            if (eq > 2) {
                values.put(arg.substring(2, eq), arg.substring(eq + 1));
                continue;
            }
            String key = arg.substring(2);
            if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                values.put(key, args[++i]);
            } else {
                values.put(key, "true");
            }
        }
        return new CliOptions(values, positionals);
    }

    boolean has(String key) {
        return values.containsKey(key);
    }

    String get(String key) {
        return values.get(key);
    }

    /** 必填取值；裸 {@code --key}（被解析成 "true"）也视为缺值，避免「参数 = true」流入业务。 */
    String require(String key, String description) {
        String value = values.get(key);
        if (value == null || value.isBlank() || "true".equals(value)) {
            throw new IllegalArgumentException("缺少 --" + key + "：" + description);
        }
        return value.trim();
    }

    String getOr(String key, String fallback) {
        String value = values.get(key);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    Path path(String key, String description) {
        String raw = require(key, description);
        try {
            return Path.of(raw);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("--" + key + " 不是合法路径：" + raw);
        }
    }

    boolean flag(String key) {
        String value = values.get(key);
        if (value == null) {
            return false;
        }
        switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "", "true", "yes", "y", "1":
                return true;
            case "false", "no", "n", "0":
                return false;
            default:
                throw new IllegalArgumentException("--" + key + " 需要布尔值（true/false），实际：" + value);
        }
    }

    int intValue(String key, int fallback, int min, int max) {
        String value = values.get(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--" + key + " 需要整数，实际：" + value);
        }
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException("--" + key + " 取值范围 " + min + "–" + max + "，实际：" + parsed);
        }
        return parsed;
    }

    List<String> positionals() {
        return List.copyOf(positionals);
    }

    /** 已出现的选项名（含 flag），用于兼容性检查与诊断输出。 */
    Set<String> keys() {
        return Set.copyOf(values.keySet());
    }

    /** 只允许声明的选项存在；出现其它键即报错（拼写错误不得被静默忽略）。 */
    void requireOnly(String... allowed) {
        Set<String> declared = new LinkedHashSet<>(List.of(allowed));
        List<String> unknown = new ArrayList<>();
        for (String key : values.keySet()) {
            if (!declared.contains(key)) {
                unknown.add("--" + key);
            }
        }
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("未知选项：" + String.join(", ", unknown));
        }
    }
}
