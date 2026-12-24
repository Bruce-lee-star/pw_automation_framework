package com.hsbc.cmb.hk.dbb.automation.framework.api.client.rest;

import com.hsbc.cmb.hk.dbb.automation.framework.api.client.rest.impl.RestPostJob;
import com.hsbc.cmb.hk.dbb.automation.framework.api.core.entity.Entity;
import com.hsbc.cmb.hk.dbb.automation.framework.api.migration.ApiEvidenceEmitter;
import com.hsbc.cmb.hk.dbb.automation.framework.api.migration.ApiEvidenceOccurrenceResolver;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiCallEvidence;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiOperationRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridge;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridgeRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ScenarioContext;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@link AbstractRestJob} 的结构化上报门禁：DTO 覆盖 Entity 明细，失败态语义正确。 */
public class AbstractRestJobStructuredReportTest {

    private CapturingBridge bridge;

    @Before
    public void installBridge() {
        ApiEvidenceEmitter.resetOccurrences();
        bridge = new CapturingBridge();
        ReportingBridgeRegistry.install(bridge);
    }

    @After
    public void resetBridge() {
        ReportingBridgeRegistry.install(null);
        ApiEvidenceEmitter.resetOccurrences();
    }

    @Test
    public void successReportsStructuredRecordWithEntityDetails() {
        Entity entity = entity();
        ValidatableResponse response = stubResponse(201);
        AbstractRestJob job = job();

        job.execute(entity, spec -> response, false);

        assertThat(bridge.lines).isEmpty(); //  不再生成 REST|... 管道字符串
        assertThat(bridge.records).hasSize(1);
        ApiOperationRecord record = bridge.records.get(0);
        assertThat(record.getKind()).isEqualTo("REST");
        assertThat(record.getMethod()).isEqualTo("POST");
        assertThat(record.getStatus()).isEqualTo("201");
        assertThat(record.getResponseCode()).isEqualTo(201);
        assertThat(record.getElapsedMs()).isGreaterThanOrEqualTo(0L);
        assertThat(record.getEntityName()).isEqualTo("orders");
        assertThat(record.getBaseUri()).isEqualTo("https://api.example.test");
        assertThat(record.getBasePath()).isEqualTo("/gateway");
        assertThat(record.getEndpoint()).isEqualTo("/orders");
        assertThat(record.getUrl()).startsWith("https://api.example.test/gateway/orders")
                .contains("page=2");
        assertThat(record.getPathParams()).containsEntry("id", "42");
        assertThat(record.getFormParams()).containsEntry("channel", "web");
        assertThat(record.getCookies()).containsEntry("session", "raw-cookie");
        assertThat(record.getQueryParams()).containsEntry("page", "2");
        assertThat(record.getRequestHeaders())
                .containsEntry("Authorization", "Bearer raw-header-token")
                .containsEntry("Accept", "application/json"); //  headers 带值，不再只取 key
        assertThat(record.getProxyHost()).isEqualTo("proxy.internal");
        assertThat(record.getProxySchema()).isEqualTo("http");
        assertThat(record.getProxyPort()).isEqualTo(3128);
        assertThat(record.getRequestBody()).contains("\"payload\"").contains("1");
        assertThat(record.getResponseBody()).contains("\"ok\"");
        assertThat(record.getError()).isNull();
    }

    @Test
    public void failureReportsFailedStatusAndKeepsCurrentResponseCode() {
        Entity entity = entity();
        entity.setResponseCode(503); //  失败时保留 Entity 当前值（如重试后的最后一次状态）
        AbstractRestJob job = job();

        assertThatThrownBy(() -> job.execute(entity, spec -> {
            throw new IllegalStateException("boom");
        }, false)).isInstanceOf(IllegalStateException.class).hasMessage("boom");

        assertThat(bridge.lines).isEmpty();
        assertThat(bridge.records).hasSize(1);
        ApiOperationRecord record = bridge.records.get(0);
        assertThat(record.getStatus()).isEqualTo("FAILED");
        assertThat(record.getError()).contains("IllegalStateException").contains("boom");
        assertThat(record.getResponseCode()).isEqualTo(503);
        assertThat(record.getResponseBody()).isNull();
    }

    @Test
    public void occurrenceResetsAtCaseBoundary() {
        emitEvidence();
        emitEvidence();
        assertThat(bridge.evidence).extracting(ApiCallEvidence::getOccurrenceIndex)
                .containsExactly(0, 1);

        new ApiEvidenceOccurrenceResolver().reset();
        emitEvidence();
        assertThat(bridge.evidence).extracting(ApiCallEvidence::getOccurrenceIndex)
                .containsExactly(0, 1, 0);
        assertThat(new ApiEvidenceOccurrenceResolver().name()).isEqualTo("api.evidenceOccurrence");
    }

    @Test
    public void occurrenceRestartsWhenCaseIdChangesWithoutLifecycleReset() {
        ScenarioContext.begin("case-a");
        try {
            emitEvidence();
            emitEvidence();
        } finally {
            ScenarioContext.end("case-a");
        }
        ScenarioContext.begin("case-b");
        try {
            emitEvidence();
        } finally {
            ScenarioContext.end("case-b");
        }

        assertThat(bridge.evidence).extracting(ApiCallEvidence::getOccurrenceIndex)
                .containsExactly(0, 1, 0);
    }

    @Test
    public void migrationEvidenceSurvivesStructuredReportFailure() {
        System.setProperty("api.compare.target.base-uri", "https://target.example");
        ReportingBridgeRegistry.install(new ReportingBridge() {
            @Override
            public void recordApiOperation(ApiOperationRecord record) {
                throw new IllegalStateException("report bridge down");
            }

            @Override
            public void recordApiEvidence(ApiCallEvidence item) {
                bridge.evidence.add(item);
            }
        });
        try {
            job().execute(entity(), spec -> stubResponse(200), false);

            assertThat(bridge.evidence).hasSize(1);
        } finally {
            System.clearProperty("api.compare.target.base-uri");
        }
    }

    private static void emitEvidence() {
        ApiEvidenceEmitter.emit(entity(), "POST", "https://api.example.test/gateway/orders",
                0L, "200", null);
    }

    private static Entity entity() {
        Entity entity = new Entity();
        entity.setEntityName("Orders");
        entity.setBaseUri("https://api.example.test");
        entity.setBasePath("/gateway");
        entity.setEndpoint("/orders");
        entity.setApiRequestResponseLogsEnabled(false);
        entity.addQueryParam("page", "2");
        entity.setPathParams(Map.of("id", "42"));
        entity.setFormParams(Map.of("channel", "web"));
        entity.setCookies(Map.of("session", "raw-cookie"));
        entity.setRequestHeaders(Map.of(
                "Authorization", "Bearer raw-header-token",
                "Accept", "application/json"));
        entity.setRequestPayload("{\"payload\":1}");
        entity.setProxyHost("proxy.internal");
        entity.setProxyPort(3128);
        entity.setProxySchema("http");
        return entity;
    }

    private static AbstractRestJob job() {
        return new RestPostJob() {
            @Override
            protected RequestSpecification buildRequestSpecification(Entity entity) {
                return mock(RequestSpecification.class);
            }
        };
    }

    private static ValidatableResponse stubResponse(int statusCode) {
        ValidatableResponse response = mock(ValidatableResponse.class, RETURNS_DEEP_STUBS);
        when(response.extract().statusCode()).thenReturn(statusCode);
        when(response.extract().response().body().asString()).thenReturn("{\"ok\":true}");
        return response;
    }

    private static final class CapturingBridge implements ReportingBridge {
        private final List<ApiOperationRecord> records = new ArrayList<>();
        private final List<String> lines = new ArrayList<>();
        private final List<ApiCallEvidence> evidence = new ArrayList<>();

        @Override
        public void recordApiEvidence(ApiCallEvidence item) {
            evidence.add(item);
        }

        @Override
        public void recordApiOperation(ApiOperationRecord record) {
            records.add(record);
        }

        @Override
        public void recordApiOperation(String line) {
            lines.add(line);
        }
    }
}
