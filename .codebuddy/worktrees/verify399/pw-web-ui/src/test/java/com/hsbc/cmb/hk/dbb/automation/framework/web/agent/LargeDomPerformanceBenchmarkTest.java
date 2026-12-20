package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Snapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/**
 * Opt-in real-browser benchmark for large ARIA snapshots and bounded DOM observations.
 *
 * <p>Run with {@code mvn -pl pw-web-ui -am
 * '-Dtest=LargeDomPerformanceBenchmarkTest' '-Dsurefire.failIfNoSpecifiedTests=false'
 * '-Dpw.performance.largeDom=true' '-Dplaywright.browser.channel=chrome' test}
 * and a locally installed Chrome channel. It does not download a browser. The benchmark prints
 * timings but deliberately has no wall-clock threshold, which would be unstable across machines
 * and CI load.</p>
 */
public class LargeDomPerformanceBenchmarkTest {

    private static final String ENABLED_PROPERTY = "pw.performance.largeDom";
    private static final String FILE_ROOT_PROPERTY = RedirectValidationPolicy.FILE_ROOT_KEY;
    private static final int OBSERVATION_LIMIT = 20_000;
    private static final int WARMUP_ITERATIONS = 1;
    private static final int MEASURED_ITERATIONS = 3;
    private static final int[] DOM_SIZES = {1_000, 5_000, 10_000};

    @Test
    public void reportsLargeDomSnapshotAndOcclusionObservationTimings() throws Exception {
        assumeTrue("Set -D" + ENABLED_PROPERTY + "=true to run this opt-in benchmark",
                Boolean.getBoolean(ENABLED_PROPERTY));

        String oldFileRoot = System.getProperty(FILE_ROOT_PROPERTY);
        Path fixtureDirectory = Files.createTempDirectory("pw-large-dom-benchmark-");
        try {
            System.setProperty(FILE_ROOT_PROPERTY, fixtureDirectory.toString());
            for (int size : DOM_SIZES) {
                benchmarkSize(fixtureDirectory, size);
            }
        } finally {
            if (oldFileRoot == null) {
                System.clearProperty(FILE_ROOT_PROPERTY);
            } else {
                System.setProperty(FILE_ROOT_PROPERTY, oldFileRoot);
            }
            deleteTree(fixtureDirectory);
        }
    }

    private static void benchmarkSize(Path fixtureDirectory, int size) throws Exception {
        Path fixture = fixtureDirectory.resolve("large-dom-" + size + ".html");
        Files.writeString(fixture, fixtureHtml(size), StandardCharsets.UTF_8);

        RouteTestBedHarness harness = new RouteTestBedHarness();
        try {
            BrowserCommandChannel channel = harness.acquire(fixture.toUri().toString());
            PageObservationProvider provider = harness.observationProvider();
            List<Long> snapshotNanos = new ArrayList<>(MEASURED_ITERATIONS);
            List<Long> observationNanos = new ArrayList<>(MEASURED_ITERATIONS);
            int snapshotElements = 0;
            int observedElements = 0;
            long occludedElements = 0;

            for (int iteration = 0; iteration < WARMUP_ITERATIONS + MEASURED_ITERATIONS; iteration++) {
                long started = System.nanoTime();
                Snapshot snapshot = channel.snapshot();
                long snapshotElapsed = System.nanoTime() - started;

                started = System.nanoTime();
                PageObservation observation = provider.observe("large-dom-benchmark", OBSERVATION_LIMIT);
                long observationElapsed = System.nanoTime() - started;

                snapshotElements = snapshot.elements().size();
                observedElements = observation.elements().size();
                occludedElements = observation.elements().stream()
                        .filter(element -> Boolean.TRUE.equals(element.occluded()))
                        .count();
                if (iteration >= WARMUP_ITERATIONS) {
                    snapshotNanos.add(snapshotElapsed);
                    observationNanos.add(observationElapsed);
                }
            }

            assertTrue("ARIA snapshot should contain fixture controls", snapshotElements > 0);
            assertTrue("DOM observation should contain fixture controls", observedElements > 0);
            assertTrue("Observation must respect its element bound",
                    observedElements <= OBSERVATION_LIMIT);
            assertTrue("The overlay should cause at least one control to be detected as occluded",
                    occludedElements > 0);
            System.out.printf(
                    "[LARGE-DOM] controls=%d snapshotElements=%d observedElements=%d "
                            + "occluded=%d snapshotMs(median/max)=%d/%d observationMs(median/max)=%d/%d%n",
                    size, snapshotElements, observedElements, occludedElements,
                    millis(median(snapshotNanos)), millis(max(snapshotNanos)),
                    millis(median(observationNanos)), millis(max(observationNanos)));
        } finally {
            harness.closeAll();
            Files.deleteIfExists(fixture);
        }
    }

    private static String fixtureHtml(int controls) {
        StringBuilder html = new StringBuilder(controls * 90 + 512);
        html.append("<!doctype html><html><head><meta charset=\"utf-8\"><style>")
                .append("body{margin:0}button{display:inline-block;width:90px;height:24px}")
                .append("#overlay{position:fixed;inset:0;z-index:9999;background:rgba(0,0,0,.01)}")
                .append("</style></head><body><main><h1>Large DOM benchmark</h1>");
        for (int i = 0; i < controls; i++) {
            html.append("<button aria-label=\"Control ").append(i)
                    .append("\">Control ").append(i).append("</button>");
        }
        return html.append("</main><div id=\"overlay\"></div></body></html>").toString();
    }

    private static long median(List<Long> values) {
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.naturalOrder());
        return sorted.get(sorted.size() / 2);
    }

    private static long max(List<Long> values) {
        return values.stream().mapToLong(Long::longValue).max().orElseThrow();
    }

    private static long millis(long nanos) {
        return nanos / 1_000_000L;
    }

    private static void deleteTree(Path directory) throws Exception {
        if (Files.notExists(directory)) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
