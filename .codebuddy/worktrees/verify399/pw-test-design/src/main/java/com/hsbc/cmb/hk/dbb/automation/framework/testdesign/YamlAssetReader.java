package com.hsbc.cmb.hk.dbb.automation.framework.testdesign;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

final class YamlAssetReader {

    static final long MAX_FILE_BYTES = 5L * 1024 * 1024;
    private static final int MAX_CODE_POINTS = 2_000_000;

    private YamlAssetReader() {
    }

    static Map<String, Object> read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("Required YAML asset does not exist: " + file.getFileName());
        }
        long size = Files.size(file);
        if (size > MAX_FILE_BYTES) {
            throw new IOException("YAML asset exceeds " + MAX_FILE_BYTES
                    + " bytes: " + file.getFileName());
        }

        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(20);
        options.setCodePointLimit(MAX_CODE_POINTS);
        Yaml yaml = new Yaml(new SafeConstructor(options));
        try (InputStream input = Files.newInputStream(file)) {
            Object value = yaml.load(input);
            if (!(value instanceof Map<?, ?> map)) {
                throw new IOException("YAML root must be a mapping: " + file.getFileName());
            }
            return stringKeyMap(map, file);
        } catch (RuntimeException e) {
            throw new IOException("Cannot parse YAML asset " + file.getFileName()
                    + ": " + e.getMessage(), e);
        }
    }

    private static Map<String, Object> stringKeyMap(Map<?, ?> raw, Path file) throws IOException {
        java.util.LinkedHashMap<String, Object> result = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IOException("YAML mapping keys must be strings: " + file.getFileName());
            }
            result.put(key, entry.getValue());
        }
        return result;
    }
}
