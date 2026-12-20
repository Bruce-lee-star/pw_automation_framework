package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * SPI 注册守卫：模块内每个 {@code META-INF/services} 声明的实现类都必须能加载。
 *
 * <p>历史问题：注册文件曾指向源码中不存在的 {@code SuiteTeardownListener}，JUnit5
 * {@code ServiceLoader} 加载时直接失败。此测试不绑定具体类名，任何 SPI 重命名漏同步都会变红。
 */
public class SpiRegistrationContractTest {

    @Test
    public void everyDeclaredSpiClassIsLoadable() throws IOException {
        Path dir = Paths.get("src", "main", "resources", "META-INF", "services");
        assertTrue("SPI directory must exist: " + dir, Files.isDirectory(dir));

        try (Stream<Path> files = Files.list(dir)) {
            List<Path> registrations = files.filter(Files::isRegularFile).sorted().toList();
            assertTrue("No SPI registration files found under " + dir, !registrations.isEmpty());

            for (Path file : registrations) {
                for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                    String className = raw.trim();
                    if (className.isEmpty() || className.startsWith("#")) {
                        continue;
                    }
                    try {
                        Class.forName(className, false, Thread.currentThread().getContextClassLoader());
                    } catch (Throwable t) {
                        fail("Dangling SPI registration in " + file.getFileName() + ": " + className
                                + " (" + t.getClass().getSimpleName() + ": " + t.getMessage() + ")");
                    }
                }
            }
        }
    }
}
