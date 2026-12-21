package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.hsbc.cmb.hk.dbb.automation.framework.report.model.DownloadRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestStep;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 把某个轮次的证据从共用目录归档到 {@code <outcomeId>/attempt-<n>/}，并改写快照里的引用。
 *
 * <p>两条调用路径共用这里：上一轮在新一轮开始时归档；最后一轮由报告收尾阶段归档。
 * 少了后者，轮次页指向的 attempt 目录就不存在，截图/录屏/页面源码全部裂开。</p>
 */
public final class AttemptArtifactArchiver {

    private static final Logger log = LoggerFactory.getLogger(AttemptArtifactArchiver.class);

    private AttemptArtifactArchiver() {
    }

    public static void archive(Path outputDir, TestOutcome snapshot, int attempt) {
        if (outputDir == null || snapshot == null || attempt < 1) {
            return;
        }
        String id = snapshot.getOutcomeId();
        if (id == null || id.isBlank()) {
            return;
        }
        String relPrefix = id + "/attempt-" + attempt + "/";
        Path caseDir = outputDir.resolve(id);
        Path attemptDir = caseDir.resolve("attempt-" + attempt);
        try {
            Files.createDirectories(attemptDir);
            copyScreenshots(snapshot, caseDir.resolve("screenshots"), attemptDir.resolve("screenshots"));

            String trace = copyArtifact(relPrefix,
                    outputDir.resolve(snapshot.getTracePath() == null ? "" : snapshot.getTracePath()),
                    attemptDir.resolve("trace.zip"));
            if (trace != null) {
                snapshot.setTracePath(trace);
            }

            String har = copyArtifact(relPrefix,
                    outputDir.resolve(snapshot.getHarPath() == null ? "" : snapshot.getHarPath()),
                    attemptDir.resolve("har.har"));
            if (har != null) {
                snapshot.setHarPath(har);
            }

            copyNamedArtifacts(snapshot.getVideoPath(), outputDir, attemptDir.resolve("records"),
                    relPrefix + "records/", snapshot::setVideoPath);

            String pageSource = copyArtifact(relPrefix,
                    outputDir.resolve(snapshot.getPageSourcePath() == null
                            ? "" : snapshot.getPageSourcePath()),
                    attemptDir.resolve("page-source.html"));
            if (pageSource != null) {
                snapshot.setPageSourcePath(pageSource);
            }

            archiveDownloads(outputDir, snapshot, relPrefix, attemptDir);
        } catch (Throwable t) {
            log.warn("archive attempt {} artifacts failed for {}", attempt, id, t);
        }
    }

    /** 只复制快照实际引用的截图，避免把同名覆盖后的其它轮次文件混进归档目录。 */
    private static void copyScreenshots(TestOutcome snapshot, Path sourceDir, Path targetDir) {
        List<String> names = new ArrayList<>();
        collectScreenshots(snapshot.getTestSteps(), names);
        for (String name : names) {
            String safe = Path.of(name).getFileName().toString();
            Path source = sourceDir.resolve(safe);
            if (Files.isRegularFile(source)) {
                copyFile(source, targetDir.resolve(safe));
            }
        }
    }

    private static void collectScreenshots(List<TestStep> steps, List<String> out) {
        if (steps == null) {
            return;
        }
        for (TestStep step : steps) {
            if (step == null) {
                continue;
            }
            if (step.getScreenshot() != null && !step.getScreenshot().isBlank()) {
                out.add(step.getScreenshot());
            }
            collectScreenshots(step.getChildren(), out);
        }
    }

    /** 归档 trace / pageSource 这类目标文件名固定的产物。 */
    private static String copyArtifact(String relPrefix, Path source, Path target) {
        if (source == null || !Files.isRegularFile(source)) {
            return null;
        }
        copyFile(source, target);
        return relPrefix + target.getFileName();
    }

    /** 归档录屏这类文件名由采集方决定的产物。 */
    private static void copyNamedArtifacts(String relativePath, Path root, Path targetDir,
                                           String relPrefix, Consumer<String> onCopied) {
        if (relativePath == null || relativePath.isBlank()) {
            return;
        }
        Path source = root.resolve(relativePath);
        if (!Files.isRegularFile(source)) {
            return;
        }
        String name = source.getFileName().toString();
        copyFile(source, targetDir.resolve(name));
        onCopied.accept(relPrefix + name);
    }

    /** 归档下载文件，并让快照的 relativePath 指向归档副本（fileName 保持不变，便于页面展示）。 */
    private static void archiveDownloads(Path outputDir, TestOutcome snapshot, String relPrefix, Path attemptDir) {
        List<DownloadRecord> downloads = snapshot.getDownloads();
        if (downloads == null || downloads.isEmpty()) {
            return;
        }
        List<DownloadRecord> archived = new ArrayList<>();
        for (DownloadRecord d : downloads) {
            String name = d.fileName() == null ? "" : Path.of(d.fileName()).getFileName().toString();
            Path source = d.relativePath() == null ? null : outputDir.resolve(d.relativePath());
            boolean copied = !name.isEmpty() && source != null && Files.isRegularFile(source);
            if (copied) {
                copyFile(source, attemptDir.resolve(name));
            }
            archived.add(new DownloadRecord(d.title(), d.fileName(),
                    copied ? relPrefix + name : d.relativePath(), d.timestamp()));
        }
        snapshot.setDownloads(archived);
    }

    private static void copyFile(Path source, Path target) {
        try {
            Files.createDirectories(target.getParent());
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable t) {
            log.warn("artifact copy {} -> {} failed", source, target, t);
        }
    }
}
