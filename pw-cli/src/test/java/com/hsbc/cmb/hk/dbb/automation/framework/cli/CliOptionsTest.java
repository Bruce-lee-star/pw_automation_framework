package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 参数表契约：三种取值形态、必填校验、未知选项一律拒绝。 */
public class CliOptionsTest {

    @Test
    public void supportsThreeValueForms() {
        CliOptions options = CliOptions.parse(new String[]{
                "cmd", "--text=hello", "--top", "5", "--json"}, 1);

        assertEquals("hello", options.get("text"));
        assertEquals("5", options.get("top"));
        assertTrue("裸 flag 视为 true", options.flag("json"));
        assertTrue(options.positionals().isEmpty());
    }

    @Test
    public void doubleDashCollectsPositionals() {
        CliOptions options = CliOptions.parse(new String[]{"cmd", "--json", "--", "a", "--b"}, 1);

        assertTrue(options.flag("json"));
        assertEquals(List.of("a", "--b"), options.positionals());
    }

    @Test
    public void requiredValueRejectsBlankAndBareFlag() {
        CliOptions blank = CliOptions.parse(new String[]{"cmd", "--text", "   "}, 1);
        assertThrows(IllegalArgumentException.class, () -> blank.require("text", "需求文本"));

        CliOptions bare = CliOptions.parse(new String[]{"cmd", "--text"}, 1);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> bare.require("text", "需求文本"));
        assertTrue("裸 --text 必须报缺值，而不是把 \"true\" 当取值",
                failure.getMessage().contains("缺少 --text"));
    }

    @Test
    public void unknownOptionsAreRejected() {
        CliOptions options = CliOptions.parse(new String[]{"cmd", "--tags", "@smoke", "--tag", "@x"}, 1);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> options.requireOnly("tags"));
        assertTrue("拼错的 --tag 必须被发现", failure.getMessage().contains("--tag"));
        assertFalse("已声明的 --tags 不应被报未知", failure.getMessage().contains("--tags"));
    }

    @Test
    public void integerRangeIsEnforced() {
        CliOptions options = CliOptions.parse(new String[]{"cmd", "--top", "500"}, 1);

        assertThrows(IllegalArgumentException.class, () -> options.intValue("top", 10, 1, 100));
        assertEquals("缺省时用兜底值", 10,
                CliOptions.parse(new String[]{"cmd"}, 1).intValue("top", 10, 1, 100));
    }

    @Test
    public void booleanFlagRejectsGarbage() {
        CliOptions options = CliOptions.parse(new String[]{"cmd", "--json=maybe"}, 1);

        assertThrows(IllegalArgumentException.class, () -> options.flag("json"));
    }
}
