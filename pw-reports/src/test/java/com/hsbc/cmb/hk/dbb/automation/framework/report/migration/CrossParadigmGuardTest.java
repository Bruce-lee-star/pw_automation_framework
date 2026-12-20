package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 业务只会选一种范式；意外混比必须显式降级，不能伪造可比性。 */
class CrossParadigmGuardTest {

    @TempDir
    Path root;

    @Test
    void mixedBddAndTddSnapshotsAreInconclusiveWithoutFakeFailures() throws Exception {
        Path base = roleDir("baseline");
        Path cand = roleDir("candidate");
        Path out = Files.createDirectories(root.resolve("report"));
        snapshot(base, List.of(record(base, "BDD|login.feature|12|valid login", "http://baseline.example")));
        snapshot(cand, List.of(record(cand, "TDD|com.x.LoginTest|validLogin|", "http://candidate.example")));

        JsonNode report = new MigrationComparator().compare(base, cand, out).report();

        assertThat(report.path("summary").path("verdict").asText()).isEqualTo("INCONCLUSIVE");
        assertThat(report.path("evidence").path("inconclusiveReasons"))
                .extracting(JsonNode::asText).contains("CROSS_PARADIGM_UNSUPPORTED");
        assertThat(report.path("summary").path("withError").asInt()).isZero();
        long errorDiffs = 0;
        for (JsonNode api : report.path("apis")) {
            for (JsonNode diff : api.path("diffs")) {
                if ("ERROR".equals(diff.path("level").asText(""))) {
                    errorDiffs++;
                }
            }
        }
        assertThat(errorDiffs).isZero();
    }

    private Path roleDir(String name) throws IOException {
        Path dir = Files.createDirectories(root.resolve(name));
        Files.writeString(dir.resolve("meta.json"),
                "{\"schemaVersion\":\"2.0\",\"runId\":\"run-1\",\"captureError\":0}",
                StandardCharsets.UTF_8);
        return dir;
    }

    private ObjectNode record(Path dir, String logicalKey, String host) {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode r = mapper.createObjectNode();
        r.put("caseId", logicalKey.startsWith("BDD") ? "base-case" : "cand-case");
        r.put("logicalCaseKey", logicalKey);
        r.put("entityName", "payment");
        r.put("method", "POST");
        r.put("basePath", "/api");
        r.put("endpoint", "/orders/1001");
        r.put("occurrenceIndex", 0);
        r.put("url", host + "/api/orders/1001");
        r.put("kind", "REST");
        r.put("baseUri", host);
        r.putObject("request").putObject("headers").put("content-type", "application/json");
        ObjectNode response = r.putObject("response");
        response.put("responseCode", 200);
        response.put("status", "OK");
        response.putNull("error");
        response.putObject("headers").put("content-type", "application/json");
        response.putObject("cookies");
        BodySidecarStore store = new BodySidecarStore(dir, 64);
        BodySidecarStore.BodyRef ref = store.write("resp", "{\"ok\":true}");
        ObjectNode body = mapper.createObjectNode();
        body.put("sha256", ref.getSha256());
        body.put("bytes", ref.getBytes());
        body.put("preview", ref.getPreview());
        body.put("sidecar", ref.getSidecar());
        response.set("body", body);
        r.putObject("cookieAttributes");
        r.put("elapsedMs", 12);
        r.put("bodyOverLimit", false);
        r.putNull("captureError");
        return r;
    }

    private void snapshot(Path dir, List<ObjectNode> records) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        ArrayNode array = mapper.createArrayNode();
        records.forEach(array::add);
        Files.writeString(dir.resolve("snapshot.json"), mapper.writeValueAsString(array),
                StandardCharsets.UTF_8);
    }
}
