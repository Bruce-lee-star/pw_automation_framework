package com.hsbc.cmb.hk.dbb.automation.framework.common.cleanstate;

import com.hsbc.cmb.hk.dbb.automation.framework.common.context.LanguageState;

/**
 * 语言状态的用例边界复位器（core 内置，经 SPI 自动发现）。
 *
 * <p>语言在用例执行期间允许被业务步骤设置，因此 {@link #isDirty()} 恒为 false：
 * 残留由 {@link #reset()} 在 begin/finish 无条件清除来防止，而不是把正常设置的语言误报为脏状态。
 */
public final class LanguageStateResolver implements StateResolver {

    @Override
    public String name() {
        return "framework.language";
    }

    @Override
    public void reset() {
        LanguageState.reset();
    }
}
