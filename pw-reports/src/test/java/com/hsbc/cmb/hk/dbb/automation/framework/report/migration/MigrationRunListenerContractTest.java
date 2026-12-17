package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.CaseStartedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 运行级监听器必须把 L2 的 kind/engine 带到迁移快照，旧事件保持未知而不臆造。 */
class MigrationRunListenerContractTest {

    @Test
    @DisplayName("CaseStartedEvent 的 kind/engine 写入 CaseMeta")
    void caseMetaCarriesL2Identity() {
        MigrationRunListener listener = new MigrationRunListener();
        listener.onRunStarted();

        listener.accept(new CaseStartedEvent("case-1", "login", "TDD case", CaseKind.TDD, "JUNIT5"));
        listener.accept(new CaseStartedEvent("legacy-case", "login", "BDD case"));

        MigrationRunListener.CaseMeta l2 = listener.cases().get("case-1");
        assertThat(l2).isNotNull();
        assertThat(l2.caseKind()).isEqualTo("TDD");
        assertThat(l2.caseEngine()).isEqualTo("JUNIT5");

        MigrationRunListener.CaseMeta legacy = listener.cases().get("legacy-case");
        assertThat(legacy).isNotNull();
        assertThat(legacy.caseKind()).isEmpty();
        assertThat(legacy.caseEngine()).isEmpty();
    }
}
