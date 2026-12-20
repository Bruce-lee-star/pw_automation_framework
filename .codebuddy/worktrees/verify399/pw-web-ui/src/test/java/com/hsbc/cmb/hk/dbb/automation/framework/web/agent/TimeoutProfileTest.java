package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.ActionTypePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** 超时 profile 只改注入该通道的解析结果，不改全局 ActionTypePolicy。 */
public class TimeoutProfileTest {

    @Test
    public void policyDefaultsMatchActionTypePolicy() {
        TimeoutProfile profile = TimeoutProfile.policyDefaults();
        for (Command.ActionType action : Command.ActionType.values()) {
            assertEquals(ActionTypePolicy.of(action).defaultTimeout().toMillis(),
                    profile.timeoutMillis(action));
        }
    }

    @Test
    public void webProfileSeparatesNavigationElementAndPopupTimeouts() {
        TimeoutProfile profile = TimeoutProfile.of(45_000, 15_000);

        assertEquals(45_000, profile.timeoutMillis(Command.ActionType.NAVIGATE));
        assertEquals(15_000, profile.timeoutMillis(Command.ActionType.CLICK));
        assertEquals(15_000, profile.timeoutMillis(Command.ActionType.WAIT));
        assertEquals(15_000, profile.timeoutMillis(Command.ActionType.ASSERT_TEXT));
        assertEquals(ActionTypePolicy.of(Command.ActionType.SWITCH_TO_POPUP)
                .defaultTimeout().toMillis(), profile.timeoutMillis(Command.ActionType.SWITCH_TO_POPUP));
    }

    @Test(expected = IllegalArgumentException.class)
    public void nonPositiveTimeoutsRejected() {
        TimeoutProfile.of(0, 15_000);
    }
}
