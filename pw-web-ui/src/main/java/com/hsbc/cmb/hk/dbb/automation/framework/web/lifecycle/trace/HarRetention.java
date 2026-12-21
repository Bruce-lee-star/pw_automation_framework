package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.trace;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * HAR 目录磁盘治理（仿 {@code TraceRetention} 语义）：按 <b>天数 + 文件数</b>清理旧产物。
 *
 * <p><b>安全边界</b>：只删 {@code mtime < JVM 启动时刻} 的旧文件；本次 run 刚生成的 HAR
 * 一律保留，避免"证据凭空消失"。任一异常静默降级，绝不影响 context 关闭 / 用例结果。
 *
 * <p>治理目录固定为 {@link HarRecordingConfig#directory()}（报告指导落点时原始 HAR 在
 * per-case 目录，由 {@code attachHar} 直接移入最终挂点，不产生第二份；此目录只在无报告
 * 句柄时承载兜底产物）。
 */
public final class HarRetention {

    private static final Logger logger = LoggerFactory.getLogger(HarRetention.class);
    private static final long DAY_MS = 24L * 60L * 60L * 1000L;

    /** 本次 run 起点（JVM 启动时刻）：早于任何 scenario，避免类加载滞后误删本轮产物。 */
    private static final long RUN_START_MS = FrameworkClock.processStartTimeMillis();

    private HarRetention() {
    }

    /** 在 HAR 脱敏挂载后调用：超阈值则按 mtime 从旧到新删，直到回到上限内。 */
    public static void pruneIfDue() {
        pruneIfDue((Path[]) null);
    }

    /**
     * 同 {@link #pruneIfDue()}，但显式保留本轮产物路径（脱敏后的 HAR）。
     * null / 不存在路径自动忽略。
     */
    public static void pruneIfDue(Path... keepPaths) {
        if (!HarRecordingConfig.isEnabled()) {
            return;
        }
        Set<Path> keep = new HashSet<>();
        if (keepPaths != null) {
            for (Path p : keepPaths) {
                if (p != null) {
                    keep.add(p.toAbsolutePath().normalize());
                }
            }
        }
        int days = HarRecordingConfig.retentionDays();
        int maxFiles = HarRecordingConfig.retentionMaxFiles();
        if (days <= 0 && maxFiles <= 0) {
            return;
        }
        Path dir = Paths.get(HarRecordingConfig.directory());
        if (!Files.isDirectory(dir)) {
            return;
        }

        List<Path> stale = new ArrayList<>();
        int allCount = 0;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                if (keep.contains(p.toAbsolutePath().normalize())) {
                    continue;
                }
                allCount++;
                try {
                    BasicFileAttributes attr = Files.readAttributes(p, BasicFileAttributes.class);
                    if (attr.lastModifiedTime().toMillis() < RUN_START_MS) {
                        stale.add(p);
                    }
                } catch (IOException ignore) {
                    logger.debug("[har-retention] stat failed for {}; skipped", p, ignore);
                }
            }
        } catch (IOException e) {
            logger.debug("[har-retention] list {} failed: {}", dir, e.getMessage());
            return;
        }
        if (stale.isEmpty()) {
            return;
        }

        // 最旧的先删（与 TraceRetention 同口径）
        stale.sort(Comparator.comparingLong(p -> {
            try {
                return Files.getLastModifiedTime(p).toMillis();
            } catch (IOException e) {
                return Long.MAX_VALUE;
            }
        }));

        long cutoff = days > 0 ? FrameworkClock.currentTimeMillis() - days * DAY_MS : Long.MAX_VALUE;
        int overflow = maxFiles > 0 ? Math.max(0, allCount - maxFiles) : 0;
        int deleted = 0;
        for (Path p : stale) {
            long mtime;
            try {
                mtime = Files.getLastModifiedTime(p).toMillis();
            } catch (IOException e) {
                continue;
            }
            boolean expired = days > 0 && mtime < cutoff;
            if (!expired && overflow <= 0) {
                continue;
            }
            try {
                Files.deleteIfExists(p);
                deleted++;
                if (!expired) {
                    overflow--;
                }
            } catch (IOException e) {
                logger.debug("[har-retention] delete {} failed: {}", p, e.getMessage());
            }
        }
        if (deleted > 0) {
            logger.info("[har-retention] pruned {} old HAR file(s) from {}", deleted, dir);
        }
    }
}
