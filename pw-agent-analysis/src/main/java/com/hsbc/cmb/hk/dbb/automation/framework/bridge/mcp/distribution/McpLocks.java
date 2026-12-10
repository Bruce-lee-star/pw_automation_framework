package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;

/** 用户级安装状态的文件锁；install/use/IDE 合并共用，避免并行写撕裂。 */
final class McpLocks {

    private static final ThreadLocal<Map<Path, Integer>> DEPTH =
            ThreadLocal.withInitial(HashMap::new);

    @FunctionalInterface
    interface Action<T> {
        T run() throws IOException;
    }

    private McpLocks() {
    }

    /** 同一 JVM 内的嵌套调用按可重入处理；跨进程仍由 OS 文件锁互斥。 */
    static <T> T withLock(Path lockFile, Action<T> action) throws IOException {
        Path target = lockFile.toAbsolutePath().normalize();
        Map<Path, Integer> depths = DEPTH.get();
        int depth = depths.getOrDefault(target, 0);
        if (depth > 0) {
            depths.put(target, depth + 1);
            try {
                return action.run();
            } finally {
                depths.put(target, depth);
            }
        }
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE); FileLock ignored = channel.lock()) {
            depths.put(target, 1);
            try {
                return action.run();
            } finally {
                depths.put(target, 0);
                if (depths.values().stream().allMatch(value -> value == 0)) {
                    DEPTH.remove();
                }
            }
        }
    }
}
