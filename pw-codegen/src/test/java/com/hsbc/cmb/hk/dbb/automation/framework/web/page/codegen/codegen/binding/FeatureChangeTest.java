package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * "行为变更 / 功能变化"的判定口径：新增照常追加、重复不再追加、变了就停下等人确认。
 *
 * <p>三条断言盯的都是"错的那一侧"：把变了的需求当成没变（测试还绿）不可以；
 * 把没变的场景重写一遍（冲掉人工修正）不可以；把重复场景再追加一份（两份都绿、都不跑）不可以。</p>
 */
public class FeatureChangeTest {

    private static final String EXISTING = """
            @logon @v1
            Feature: logon

              @smoke
              Scenario: logon happy path
                Given I navigate to "https://portal/logon"
                When I fill "role=textbox;name=User" with "alice"
                When I click "role=button;name=Submit"
                Then I expect "role=heading;name=Home" to be visible

              Scenario: logon wrong password
                Given I navigate to "https://portal/logon"
                When I fill "role=textbox;name=Password" with "wrong"
                Then I expect "role=alert;name=Invalid" to be visible
            """;

    private static final String SAME = """
            @logon @v1
            Feature: logon

              Scenario: logon happy path
                Given I navigate to "https://portal/logon"
                When I fill "role=textbox;name=User" with "alice"
                When I click "role=button;name=Submit"
                Then I expect "role=heading;name=Home" to be visible
            """;

    @Test
    public void unchanged_block_is_untouched_and_the_unmentioned_one_is_tagged_stale() {
        FeatureChangeAnalyzer.Outcome outcome = FeatureChangeAnalyzer.apply(EXISTING, SAME, false);

        assertTrue("命中的场景一字不动",
                outcome.content().contains("  @smoke\n  Scenario: logon happy path"));
        assertFalse("命中的场景不能被标成失效", outcome.content().contains("@smoke @stale"));
        assertTrue("需求不再描述的场景打 @stale（不删）",
                outcome.content().contains("  @stale\n  Scenario: logon wrong password"));
        assertTrue(outcome.analysis().clean());
        assertEquals(1, outcome.analysis().of(FeatureChangeAnalyzer.Kind.UNCHANGED).size());
        assertEquals("仓里还有一条本次没提到的场景：报告但不阻断",
                List.of("logon wrong password"), outcome.analysis().stale());
        assertEquals("预检口径下仓里落后 1 条", 1, outcome.analysis().outOfSync());
    }

    @Test
    public void new_scenario_is_appended_after_the_existing_ones() {
        String desired = SAME + "\n  Scenario: logon locked account\n"
                + "    Given I navigate to \"https://portal/logon\"\n"
                + "    When I click \"role=button;name=Unlock\"\n"
                + "    Then I expect \"role=alert;name=Unlocked\" to be visible\n";

        FeatureChangeAnalyzer.Outcome outcome = FeatureChangeAnalyzer.apply(EXISTING, desired, false);

        assertTrue(outcome.analysis().clean());
        assertEquals(1, outcome.analysis().of(FeatureChangeAnalyzer.Kind.APPENDED).size());
        assertTrue("新场景要真的写进去", outcome.content().contains("Scenario: logon locked account"));
        assertTrue("已有场景保持原样", outcome.content().contains("Scenario: logon wrong password"));
        assertTrue("追加不是重写：原有标签还在", outcome.content().startsWith("@logon @v1"));
    }

    @Test
    public void changed_steps_are_rewritten_by_default_and_the_old_block_is_reported() {
        String desired = """
                Feature: logon

                  Scenario: logon happy path
                    Given I navigate to "https://portal/logon"
                    When I fill "role=textbox;name=User" with "alice"
                    When I click "role=button;name=Next"
                    When I fill "role=textbox;name=Password" with "secret"
                    When I click "role=button;name=Logon"
                    Then I expect "role=heading;name=Home" to be visible
                """;

        FeatureChangeAnalyzer.Outcome outcome = FeatureChangeAnalyzer.apply(EXISTING, desired, true);

        assertTrue("默认口径是收敛：需求变了就把仓里那条改过来", outcome.analysis().clean());
        assertTrue(outcome.content().contains("role=button;name=Logon"));
        assertFalse("旧步骤被替换掉", outcome.content().contains("role=button;name=Submit"));
        assertTrue("别的场景不动", outcome.content().contains("Scenario: logon wrong password"));
        assertFalse("改写不能制造多余空行", outcome.content().contains("\n\n\n"));

        FeatureChangeAnalyzer.Change change =
                outcome.analysis().of(FeatureChangeAnalyzer.Kind.BEHAVIOR_CHANGED).get(0);
        assertTrue(change.applied());
        assertTrue("旧块要能拿回来归档", change.previous().contains("name=Submit"));
        assertTrue("要指出删了哪一行", change.removed().contains("When I click \"role=button;name=Submit\""));
        assertTrue("要指出加了哪一行", change.added().contains("When I click \"role=button;name=Logon\""));
    }

    @Test
    public void changed_steps_are_kept_when_rewrite_is_off() {
        String desired = """
                Feature: logon

                  Scenario: logon happy path
                    Given I navigate to "https://portal/logon"
                    When I click "role=button;name=Logon"
                    Then I expect "role=heading;name=Home" to be visible
                """;

        FeatureChangeAnalyzer.Outcome outcome = FeatureChangeAnalyzer.apply(EXISTING, desired, false);

        assertFalse("预检口径：变了就红，等人看", outcome.analysis().clean());
        assertEquals(1, outcome.analysis().blocking());
        assertTrue("不确认就不改那一条", outcome.content().contains("role=button;name=Submit"));
        assertFalse(outcome.analysis().of(FeatureChangeAnalyzer.Kind.BEHAVIOR_CHANGED).get(0).applied());
    }

    @Test
    public void rewriting_one_scenario_keeps_a_single_blank_line_between_scenarios() {
        String desired = """
                Feature: logon

                  Scenario: logon happy path
                    Given I navigate to "https://portal/logon"
                    When I click "role=button;name=Next"
                    Then I expect "role=heading;name=Home" to be visible
                """;

        FeatureChangeAnalyzer.Outcome outcome = FeatureChangeAnalyzer.apply(EXISTING, desired, true);

        assertFalse("场景之间不能出现两个空行", outcome.content().contains("\n\n\n"));
        assertTrue("仓里那条的 @smoke 不能在改写时被洗掉",
                outcome.content().contains("  @smoke\n  Scenario: logon happy path"));
    }

    @Test
    public void same_steps_under_a_different_title_is_not_appended_twice() {
        String desired = """
                Feature: logon

                  Scenario: logon happy path again
                    Given I navigate to "https://portal/logon"
                    When I fill "role=textbox;name=User" with "alice"
                    When I click "role=button;name=Submit"
                    Then I expect "role=heading;name=Home" to be visible
                """;

        FeatureChangeAnalyzer.Outcome outcome = FeatureChangeAnalyzer.apply(EXISTING, desired, false);

        assertEquals("步骤序列相同就不追加第二份",
                List.of("logon wrong password"), outcome.analysis().stale());
        assertFalse("被判定为重复的那条仍在需求里，不能被标成失效",
                outcome.content().contains("@smoke @stale"));
        assertTrue("没被需求描述的那条才打 @stale",
                outcome.content().contains("  @stale\n  Scenario: logon wrong password"));
        FeatureChangeAnalyzer.Change duplicate =
                outcome.analysis().of(FeatureChangeAnalyzer.Kind.DUPLICATE).get(0);
        assertEquals("logon happy path", duplicate.otherTitle());
        assertTrue(outcome.analysis().clean());
    }

    @Test
    public void same_given_and_then_with_another_when_is_appended_but_flagged() {
        String desired = """
                Feature: logon

                  Scenario: logon happy path via SSO
                    Given I navigate to "https://portal/logon"
                    When I click "role=button;name=SSO"
                    Then I expect "role=heading;name=Home" to be visible
                """;

        FeatureChangeAnalyzer.Outcome outcome = FeatureChangeAnalyzer.apply(EXISTING, desired, false);

        assertEquals(1, outcome.analysis().of(FeatureChangeAnalyzer.Kind.OVERLAP).size());
        assertTrue("前提与期望相同的变体照常追加，只是点名提示",
                outcome.content().contains("Scenario: logon happy path via SSO"));
    }

    @Test
    public void report_is_deterministic_and_lists_the_diff() {
        String desired = """
                Feature: logon

                  Scenario: logon happy path
                    Given I navigate to "https://portal/logon"
                    When I click "role=button;name=Logon"
                    Then I expect "role=heading;name=Home" to be visible
                """;

        FeatureChangeAnalyzer.Analysis analysis =
                FeatureChangeAnalyzer.apply(EXISTING, desired, false).analysis();
        String first = FeatureChangeAnalyzer.report("logon", "tests/logon/logon.v1.feature", analysis, "");
        String second = FeatureChangeAnalyzer.report("logon", "tests/logon/logon.v1.feature", analysis, "");

        assertEquals("报告不能带时间戳，否则每天都是新文件", first, second);
        assertTrue(first.contains("## behavior changed"));
        assertTrue(first.contains("- removed: When I fill \"role=textbox;name=User\" with \"alice\""));
        assertTrue(first.contains("+ added: When I click \"role=button;name=Logon\""));
        assertTrue(first.contains("## stale scenarios"));
    }

    @Test
    public void reordered_steps_are_reported_even_though_the_diff_is_empty() {
        String desired = """
                Feature: logon

                  Scenario: logon happy path
                    Given I navigate to "https://portal/logon"
                    When I click "role=button;name=Submit"
                    When I fill "role=textbox;name=User" with "alice"
                    Then I expect "role=heading;name=Home" to be visible
                """;

        FeatureChangeAnalyzer.Analysis analysis =
                FeatureChangeAnalyzer.apply(EXISTING, desired, true).analysis();
        String report = FeatureChangeAnalyzer.report("logon", "f.feature", analysis, "");

        assertEquals(1, analysis.of(FeatureChangeAnalyzer.Kind.BEHAVIOR_CHANGED).size());
        assertTrue("顺序变了但差集为空时，报告不能看起来什么都没变",
                report.contains("steps reordered"));
    }

    @Test
    public void crlf_file_matches_by_title_and_keeps_its_line_endings() {
        String crlf = EXISTING.replace("\n", "\r\n");
        String desired = """
                Feature: logon

                  Scenario: logon happy path
                    Given I navigate to "https://portal/logon"
                    When I click "role=button;name=Next"
                    Then I expect "role=heading;name=Home" to be visible
                """;

        FeatureChangeAnalyzer.Outcome outcome = FeatureChangeAnalyzer.apply(crlf, desired, true);

        assertEquals("CRLF 文件也要按标题命中，不是当成新场景再追加一份",
                1, outcome.analysis().of(FeatureChangeAnalyzer.Kind.BEHAVIOR_CHANGED).size());
        assertTrue("写回仍是 CRLF", outcome.content().contains("\r\n"));
        assertFalse("不能出现混合换行", outcome.content().matches("(?s).*[^\\r]\\n.*"));
    }

    @Test
    public void tags_above_a_scenario_belong_to_it_and_survive_a_rewrite() {
        String desired = """
                Feature: logon

                  @smoke @v2
                  Scenario: logon happy path
                    Given I navigate to "https://portal/logon"
                    When I click "role=button;name=Logon"
                    Then I expect "role=heading;name=Home" to be visible
                """;

        FeatureChangeAnalyzer.Outcome outcome = FeatureChangeAnalyzer.apply(EXISTING, desired, true);

        assertTrue("改写要带上场景自己的标签，不能把 @smoke 丢掉", outcome.content().contains("@smoke @v2"));
        assertTrue(outcome.content().contains("role=button;name=Logon"));
    }
}