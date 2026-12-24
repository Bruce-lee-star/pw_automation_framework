package com.hsbc.cmb.hk.dbb.automation.framework.maven;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigResolver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal file-layer config resolver for the Maven extension realm.
 *
 * <p>In a normal test JVM the file layer is provided by pw-web-ui through the {@link ConfigResolver}
 * SPI. The Maven Reactor JVM does not have pw-web-ui on its classpath, so the extension supplies a
 * small reader for the conventional project configuration files. System property and environment
 * variable layers still keep their higher precedence through {@code ConfigReader}.</p>
 */
public final class ReactorFileConfigResolver implements ConfigResolver {

    private final Map<String, String> values;

    public ReactorFileConfigResolver() {
        this.values = load();
    }

    @Override
    public String resolve(String key) {
        return values.get(key);
    }

    private static Map<String, String> load() {
        Map<String, String> merged = new LinkedHashMap<>();
        Path base = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        for (String relative : List.of(
                "pw.conf",
                "pw.properties",
                "src/test/resources/pw.conf",
                "src/test/resources/pw.properties",
                "config/application.conf",
                "src/test/resources/config/application.conf")) {
            readFile(base.resolve(relative), merged);
        }
        // Explicit -Dpw.config.file is the highest-priority file layer (same contract as pw-web-ui).
        String explicit = System.getProperty("pw.config.file");
        if (explicit != null && !explicit.isBlank()) {
            readFile(Path.of(explicit), merged);
        }
        return Map.copyOf(merged);
    }

    private static void readFile(Path file, Map<String, String> target) {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (file.getFileName().toString().endsWith(".properties")) {
                parseProperties(lines, target);
            } else {
                parseFlatOrHocon(lines, target);
            }
        } catch (IOException ignored) {
            // Best-effort file layer; environment/system properties remain authoritative.
        }
    }

    private static void parseProperties(List<String> lines, Map<String, String> target) {
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) {
                continue;
            }
            int eq = line.indexOf('=');
            int colon = line.indexOf(':');
            int split = eq < 0 ? colon : (colon < 0 ? eq : Math.min(eq, colon));
            if (split <= 0) {
                continue;
            }
            String key = line.substring(0, split).trim();
            String value = stripQuotes(line.substring(split + 1).trim());
            if (!key.isEmpty()) {
                target.put(key, value);
            }
        }
    }

    private static void parseFlatOrHocon(List<String> lines, Map<String, String> target) {
        Deque<String> prefixes = new ArrayDeque<>();
        for (String raw : lines) {
            String line = stripComment(raw).trim();
            if (line.isEmpty()) {
                continue;
            }
            int open = line.indexOf('{');
            if (open >= 0) {
                String head = line.substring(0, open).trim();
                if (!head.isEmpty()) {
                    prefixes.addLast(unquote(head));
                }
                continue;
            }
            if (line.startsWith("}")) {
                int closeCount = 0;
                while (closeCount < line.length() && line.charAt(closeCount) == '}') {
                    closeCount++;
                }
                for (int i = 0; i < closeCount && !prefixes.isEmpty(); i++) {
                    prefixes.removeLast();
                }
                continue;
            }
            String normalized = line.endsWith(",") ? line.substring(0, line.length() - 1).trim() : line;
            int eq = normalized.indexOf('=');
            int colon = normalized.indexOf(':');
            int split = eq < 0 ? colon : (colon < 0 ? eq : Math.min(eq, colon));
            if (split <= 0) {
                continue;
            }
            String localKey = unquote(normalized.substring(0, split).trim());
            String value = stripQuotes(normalized.substring(split + 1).trim());
            StringBuilder key = new StringBuilder();
            for (String prefix : prefixes) {
                key.append(prefix).append('.');
            }
            key.append(localKey);
            target.put(key.toString(), value);
        }
    }

    private static String stripComment(String line) {
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                quoted = !quoted;
            } else if (!quoted && c == '#') {
                return line.substring(0, i);
            } else if (!quoted && c == '/' && i + 1 < line.length() && line.charAt(i + 1) == '/'
                    && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                // 仅行首或空白后的 // 是注释；URL 里的 http:// 不能被截断。
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static String unquote(String text) {
        String s = text.trim();
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\""))
                || (s.startsWith("'") && s.endsWith("'")))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static String stripQuotes(String text) {
        return unquote(text);
    }
}