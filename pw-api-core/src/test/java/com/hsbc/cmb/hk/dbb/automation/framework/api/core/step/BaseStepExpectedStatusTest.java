package com.hsbc.cmb.hk.dbb.automation.framework.api.core.step;

import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 期望状态码必须在请求前声明，才能随迁移证据落盘并作为比对前置门禁。 */
public class BaseStepExpectedStatusTest {

    @Test
    public void expectStatusIsRecordedBeforeRequestAndSurvivesAssertionFailure() {
        BaseStep step = new BaseStep(null);

        assertThat(step.expectStatus(200)).isSameAs(step);
        assertThat(step.getEntity().getExpectedStatusCode()).isEqualTo(200);

        step.getEntity().setResponseCode(201);
        assertThatThrownBy(() -> step.verifyResponseStatusCode(200))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Response status code mismatch");
        assertThat(step.getEntity().getExpectedStatusCode()).isEqualTo(200);
    }
}
