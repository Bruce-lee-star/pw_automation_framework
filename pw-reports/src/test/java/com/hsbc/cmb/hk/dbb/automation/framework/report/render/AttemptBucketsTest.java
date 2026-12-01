package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.hsbc.cmb.hk.dbb.automation.framework.report.model.AttemptRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 每轮成败分布与 rerun 轮次明细：精确历史优先 + 旧 JSON 回退口径。 */
class AttemptBucketsTest {

    @Test
    @DisplayName("精确历史：按 attemptHistory 逐轮统计成功/失败")
    void usesExactAttemptHistory() {
        TestOutcome a = outcome(2);
        a.setAttemptHistory(List.of(
                rec(1, TestResult.FAILURE),
                rec(2, TestResult.SUCCESS)));
        TestOutcome b = outcome(3);
        b.setAttemptHistory(List.of(
                rec(1, TestResult.FAILURE),
                rec(2, TestResult.FAILURE),
                rec(3, TestResult.SUCCESS)));
        TestOutcome c = outcome(1); // 首轮通过、未重跑
        c.setAttemptHistory(List.of(rec(1, TestResult.SUCCESS)));

        List<Map<String, Object>> buckets = ReportView.attemptBuckets(List.of(a, b, c));

        assertThat(buckets).hasSize(3);
        // Round1：a失败 b失败 c通过 => 1 pass / 2 fail
        assertThat(buckets.get(0)).containsEntry("attempt", 1).containsEntry("pass", 1).containsEntry("fail", 2);
        // Round2：a通过 b失败（c 未参与）=> 1 pass / 1 fail
        assertThat(buckets.get(1)).containsEntry("attempt", 2).containsEntry("pass", 1).containsEntry("fail", 1);
        // Round3：b通过 => 1 pass / 0 fail
        assertThat(buckets.get(2)).containsEntry("attempt", 3).containsEntry("pass", 1).containsEntry("fail", 0);
    }

    @Test
    @DisplayName("旧 JSON 无 attemptHistory：按 rerun 语义回退（前 N-1 轮失败，末轮当前结果）")
    void fallsBackForLegacyOutcomeWithoutHistory() {
        TestOutcome a = new TestOutcome();
        a.setAttempt(2);
        a.setResult(TestResult.SUCCESS); // 首轮失败 → 重跑通过

        List<Map<String, Object>> buckets = ReportView.attemptBuckets(List.of(a));

        assertThat(buckets).hasSize(2);
        assertThat(buckets.get(0)).containsEntry("pass", 0).containsEntry("fail", 1);
        assertThat(buckets.get(1)).containsEntry("pass", 1).containsEntry("fail", 0);
    }

    @Test
    @DisplayName("无重跑时只有一轮，条宽按 case 数横轴（最少 10）归一，不铺满")
    void singleRoundWhenNoRerun() {
        TestOutcome a = outcome(1);
        a.setAttemptHistory(List.of(rec(1, TestResult.SUCCESS)));
        TestOutcome b = outcome(1);
        b.setAttemptHistory(List.of(rec(1, TestResult.FAILURE)));

        List<Map<String, Object>> buckets = ReportView.attemptBuckets(List.of(a, b));

        assertThat(buckets).hasSize(1);
        assertThat(buckets.get(0))
                .containsEntry("pass", 1)
                .containsEntry("fail", 1)
                .containsEntry("total", 2)
                //  2 个 case 的轴仍是 0–10：条只画到 20%，与底部刻度同分母
                .containsEntry("passAxisPct", 10.0)
                .containsEntry("failAxisPct", 10.0)
                //  率的文案写在条下方（与邮件报告同口径），条内不再有百分比标签
                .containsEntry("ratePct", 50.0)
                .containsEntry("failRatePct", 50.0)
                .doesNotContainKey("pctOutside")
                .doesNotContainKey("fillPct");
    }

    @Test
    @DisplayName("每轮累加该轮所有用例的 duration，输出人读运行时间")
    void sumsDurationPerRound() {
        AttemptRecord r1 = new AttemptRecord();
        r1.setAttempt(1);
        r1.setResult(TestResult.FAILURE.name());
        r1.setDuration(5_000);
        AttemptRecord r2 = new AttemptRecord();
        r2.setAttempt(2);
        r2.setResult(TestResult.SUCCESS.name());
        r2.setDuration(12_000);
        TestOutcome a = outcome(2);
        a.setAttemptHistory(List.of(r1, r2));

        AttemptRecord r1b = new AttemptRecord();
        r1b.setAttempt(1);
        r1b.setResult(TestResult.FAILURE.name());
        r1b.setDuration(3_000);
        TestOutcome b = outcome(1);
        b.setAttemptHistory(List.of(r1b));

        List<Map<String, Object>> buckets = ReportView.attemptBuckets(List.of(a, b));

        // Round1: 5s + 3s = 8s（2 cases → avg 4s）；Round2: 12s（1 case → avg 12s）
        assertThat(buckets.get(0)).containsEntry("durationMs", 8000L)
                .containsEntry("durationText", "8s")
                .containsEntry("avgMs", 4000L).containsEntry("avgText", "4s");
        assertThat(buckets.get(1)).containsEntry("durationMs", 12000L)
                .containsEntry("durationText", "12s")
                .containsEntry("avgMs", 12000L).containsEntry("avgText", "12s");
    }

    @Test
    @DisplayName("每轮桶带窗口：该轮最早 start → 最晚 end（无时间戳显示占位）")
    void bucketsCarryRoundWindow() {
        TestOutcome a = outcome(2);
        a.setAttemptHistory(List.of(
                timedRec(1, "2026-11-21T10:00:00+08:00", "2026-11-21T10:05:00+08:00"),
                timedRec(2, "2026-11-21T10:20:00+08:00", "2026-11-21T10:31:00+08:00")));
        TestOutcome b = outcome(2);
        b.setAttemptHistory(List.of(
                timedRec(1, "2026-11-21T10:01:00+08:00", "2026-11-21T10:04:00+08:00"),
                timedRec(2, "2026-11-21T10:25:00+08:00", "2026-11-21T10:30:00+08:00")));

        List<Map<String, Object>> buckets = ReportView.attemptBuckets(List.of(a, b));

        // 窗口只有 windowText 一个字段，格式与页面顶部 Started/Ended 完全一致：
        // 起点写全日期时刻 → 终点（同一天）只到时分秒，末尾一个时区后缀。
        assertThat(buckets.get(0))
                .doesNotContainKey("startText")
                .doesNotContainKey("startClock")
                .doesNotContainKey("clockText");
        assertThat(buckets.get(0).get("windowText").toString())
                .matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} → \\d{2}:\\d{2}:\\d{2} \\(UTC[^)]*\\)");
        assertThat(buckets.get(1).get("windowText").toString())
                .matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} → \\d{2}:\\d{2}:\\d{2} \\(UTC[^)]*\\)");
        // 右列取窗口墙钟：R1=10:00→10:05=5m；R2=10:20→10:31=11m（不是 case duration 平均值）
        assertThat(buckets.get(0)).containsEntry("wallMs", 300000L).containsEntry("wallText", "5m 0s");
        assertThat(buckets.get(1)).containsEntry("wallMs", 660000L).containsEntry("wallText", "11m 0s");
        // 旧测试数据无时间戳时仍可渲染，不抛异常
        assertThat(ReportView.attemptBuckets(List.of(outcome(1))).get(0).get("windowText")).isEqualTo("—");
    }

    @Test
    @DisplayName("跨天窗口两段都写全日期：只写一次会把第二段误读成同一天")
    void crossDayWindowWritesBothDates() {
        TestOutcome before = outcome(1);
        before.setAttemptHistory(List.of(
                timedRec(1, "2026-11-21T23:50:00+08:00", "2026-11-21T23:58:00+08:00")));
        TestOutcome after = outcome(1);
        after.setAttemptHistory(List.of(
                timedRec(1, "2026-11-22T00:05:00+08:00", "2026-11-22T00:09:00+08:00")));

        String window = ReportView.attemptBuckets(List.of(before, after)).get(0)
                .get("windowText").toString();

        assertThat(window).matches(
                "\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} → \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} \\(UTC[^)]*\\)");
    }

    @Test
    @DisplayName("耗时分布自适应秒级分桶：21 个 <1m 的 case 不再全挤在一根柱子里")
    void durationBucketsAdaptToSubMinuteData() {
        TestOutcome a = outcome(1);
        a.setDuration(3_000L);
        TestOutcome b = outcome(1);
        b.setDuration(12_000L);
        TestOutcome c = outcome(1);
        c.setDuration(35_000L);

        List<Map<String, Object>> buckets = ReportView.durationBuckets(List.of(a, b, c));

        assertThat(buckets.get(0)).containsEntry("label", "<5s").containsEntry("count", 1);
        assertThat(buckets.get(2)).containsEntry("label", "10-20s").containsEntry("count", 1);
        assertThat(buckets.get(3)).containsEntry("label", "20-40s").containsEntry("count", 1);
    }

    @Test
    @DisplayName("Rerun 横轴最少铺到 10：3 个 case 也按 0–10 画，刻度 0/5/10")
    void attemptAxisDefaultsToTen() {
        assertThat(ReportView.attemptAxisMax(3)).isEqualTo(10);
        assertThat(ReportView.attemptAxisTicks(3)).extracting("label")
                .containsExactly("0", "5", "10");
        // 刻度位置用百分比落格，直接喂给 CSS left
        assertThat(ReportView.attemptAxisTicks(3)).extracting("pct")
                .containsExactly(0.0, 50.0, 100.0);
    }

    @Test
    @DisplayName("Rerun 横轴上限跟着最长条走，刻度按动态步长铺满：0 / 5 / … / 实际上限")
    void attemptAxisScalesToBusiestRound() {
        //  11 条：步长仍是下限 5，10 离上限不足半格 → 0 / 5 / 11
        assertThat(ReportView.attemptAxisMax(11)).isEqualTo(11);
        assertThat(ReportView.attemptAxisTicks(11)).extracting("label")
                .containsExactly("0", "5", "11");
        //  51 条：步长 10，最后一格离上限不足半格所以丢掉（51 直接落在末端刻度上）
        assertThat(ReportView.attemptAxisMax(51)).isEqualTo(51);
        assertThat(ReportView.attemptAxisTicks(51)).extracting("label")
                .containsExactly("0", "10", "20", "30", "40", "51");

        assertThat(ReportView.attemptAxisMax(120)).isEqualTo(120);
        assertThat(ReportView.attemptAxisTicks(120)).extracting("label")
                .containsExactly("0", "25", "50", "75", "100", "120");
    }

    @Test
    @DisplayName("21 条 case 的横轴不再按 10 一跳：0 / 5 / 10 / 15 / 21")
    void axisTicksDensifyInsteadOfHalving() {
        assertThat(ReportView.attemptAxisTicks(21)).extracting("label")
                .containsExactly("0", "5", "10", "15", "21");
        //  刻度位置仍是 value/上限 的百分比，末刻度必然落在 100%
        assertThat(ReportView.attemptAxisTicks(21)).extracting("pct")
                .containsExactly(0.0, 23.8, 47.6, 71.4, 100.0);
        //  轴长越大步长越粗，但始终控制在 4~6 个刻度，不会排成一排
        assertThat(ReportView.attemptAxisTicks(1000)).hasSize(6);
        assertThat(ReportView.attemptAxisTicks(1000)).last()
                .satisfies(t -> assertThat(t).containsEntry("label", "1000"));
    }

    @Test
    @DisplayName("横轴刻度只认 overview 桶的 axisMax：index / feature 两个入口不会各算一套")
    void axisTicksFollowBucketAxis() {
        List<TestOutcome> outcomes = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            outcomes.add(outcome(1));
        }

        List<Map<String, Object>> buckets = ReportView.attemptBuckets(outcomes);

        assertThat(ReportView.rerunAxisTicks(buckets)).extracting("label")
                .containsExactly("0", "5", "10", "15", "21");
        // 没有轮次时不画轴（模板靠 ticks?has_content 判断）
        assertThat(ReportView.rerunAxisTicks(List.of())).isEmpty();
    }

    @Test
    @DisplayName("条宽严格按 case 数横轴缩放，而不是按本轮总量铺满")
    void bucketWidthsFollowCaseAxis() {
        TestOutcome pass = outcome(1);
        pass.setResult(TestResult.SUCCESS);
        List<Map<String, Object>> buckets = ReportView.attemptBuckets(
                List.of(pass, outcome(1))); // 2 cases：1 pass / 1 fail，轴 0..10

        assertThat(buckets.get(0))
                .containsEntry("total", 2)
                .containsEntry("axisMax", 10)
                .containsEntry("passAxisPct", 10.0)
                .containsEntry("failAxisPct", 10.0);
    }

    @Test
    @DisplayName("21 cases 的 highest round 条尾落在刻度 21：18 pass + 3 fail = 100%")
    void highestRoundEndsAtRealMaxTick() {
        List<TestOutcome> outcomes = new ArrayList<>();
        for (int i = 0; i < 18; i++) {
            TestOutcome o = outcome(1);
            o.setResult(TestResult.SUCCESS);
            outcomes.add(o);
        }
        for (int i = 0; i < 3; i++) {
            outcomes.add(outcome(1));
        }

        List<Map<String, Object>> buckets = ReportView.attemptBuckets(outcomes);

        assertThat(buckets.get(0))
                .containsEntry("total", 21)
                .containsEntry("axisMax", 21)
                .containsEntry("passAxisPct", 85.7)
                .containsEntry("failAxisPct", 14.3)
                //  通过率/失败率写在条下方，相对本轮 total（不是横轴）；条内不再有百分比标签
                .containsEntry("ratePct", 85.7)
                .containsEntry("failRatePct", 14.3)
                .doesNotContainKey("fillPct")
                .doesNotContainKey("pctOutside");
        assertThat(ReportView.attemptAxisTicks(21)).extracting("label")
                .containsExactly("0", "5", "10", "15", "21");
    }

    @Test
    @DisplayName("rerun 明细：只含 attempt>=2 的轮次，按轮次 → feature → case 聚合")
    void rerunRoundsGroupFeaturesAndCases() {
        TestOutcome login = featuredOutcome("auth-1", "Login", "Authentication", 2);
        login.setAttemptHistory(List.of(rec(1, TestResult.FAILURE), rec(2, TestResult.SUCCESS)));
        TestOutcome logout = featuredOutcome("auth-2", "Logout", "Authentication", 2);
        logout.setAttemptHistory(List.of(rec(1, TestResult.FAILURE), rec(2, TestResult.FAILURE)));
        TestOutcome pay = featuredOutcome("pay-1", "Pay", "Payment", 3);
        pay.setAttemptHistory(List.of(
                rec(1, TestResult.FAILURE), rec(2, TestResult.FAILURE), rec(3, TestResult.SUCCESS)));

        List<Map<String, Object>> rounds = ReportView.rerunRounds(List.of(login, logout, pay));

        // R1 是首跑，不算 rerun
        assertThat(rounds).hasSize(2);
        Map<String, Object> r2 = rounds.get(0);
        assertThat(r2).containsEntry("round", 2).containsEntry("label", "R2")
                .containsEntry("featureCount", 2)
                .containsEntry("caseCount", 3)
                .containsEntry("passCount", 1)
                .containsEntry("failCount", 2)
                //  本轮相对上一轮的变化：1 条修好、2 条仍失败
                .containsEntry("passPct", 33.3)
                .containsEntry("fixedCount", 1)
                .containsEntry("stillFailCount", 2)
                .containsEntry("regressedCount", 0);
        // 同一 feature 的两个 case 聚在同一张卡片里
        List<Map<String, Object>> r2Features = cast(r2.get("features"));
        assertThat(r2Features).extracting(f -> f.get("feature"))
                .containsExactly("Authentication.feature", "Payment.feature");
        Map<String, Object> auth = r2Features.get(0);
        assertThat(auth).containsEntry("caseCount", 2)
                .containsEntry("passCount", 1)
                .containsEntry("failCount", 1)
                .containsEntry("link", "feature-authentication-r2.html");
        List<Map<String, Object>> authCases = cast(auth.get("cases"));
        assertThat(authCases).extracting(c -> c.get("name")).containsExactly("Login", "Logout");
        assertThat(authCases.get(0)).containsEntry("resultKey", "PASS")
                .containsEntry("resultLabel", "Passed")
                .containsEntry("pass", true)
                .containsEntry("link", "auth-1/auth-1-r2.html")
                //  R1 失败 → R2 通过：stateKey 仍是 fixed（KPI 要按变化类型统计），显示文案为 Passed
                .containsEntry("attempts", 2)
                .containsEntry("stateKey", "fixed")
                .containsEntry("stateLabel", "Passed");
        List<Map<String, Object>> loginHistory = cast(authCases.get(0).get("history"));
        assertThat(loginHistory).hasSize(2);
        assertThat(loginHistory.get(0)).containsEntry("round", 1)
                .containsEntry("label", "R1")
                .containsEntry("pass", false)
                .containsEntry("current", false);
        assertThat(loginHistory.get(1)).containsEntry("round", 2)
                .containsEntry("pass", true)
                .containsEntry("current", true);
        assertThat(authCases.get(1)).containsEntry("resultKey", "FAILURE")
                .containsEntry("pass", false)
                .containsEntry("stateKey", "still-failing")
                .containsEntry("stateLabel", "Failed");

        // R3 只有 Payment（前两轮失败的用例重跑到成功）
        Map<String, Object> r3 = rounds.get(1);
        assertThat(r3).containsEntry("round", 3)
                .containsEntry("featureCount", 1)
                .containsEntry("caseCount", 1)
                .containsEntry("passCount", 1)
                .containsEntry("failCount", 0)
                .containsEntry("passPct", 100.0)
                .containsEntry("fixedCount", 1);
        assertThat(cast(cast(r3.get("features")).get(0).get("cases")))
                .singleElement()
                .satisfies(c -> assertThat(c).containsEntry("name", "Pay")
                        .containsEntry("resultKey", "PASS")
                        .containsEntry("stateKey", "fixed")
                        .containsEntry("attempts", 3));
    }

    @Test
    @DisplayName("per feature 的 Attempts / Outcome：全轮次 chip、当前轮描边，结果只写 Passed / Failed")
    void scenarioAttemptStateDrivesFeatureColumns() {
        TestOutcome o = featuredOutcome("rerun-1", "Retryable", "Authentication", 3);
        o.setAttemptHistory(List.of(rec(1, TestResult.FAILURE),
                rec(2, TestResult.FAILURE), rec(3, TestResult.SUCCESS)));

        Map<String, Object> atR2 = ReportView.scenarioAttemptState(o, 2);
        List<Map<String, Object>> chips = cast(atR2.get("attempts"));
        assertThat(chips).extracting(c -> c.get("round")).containsExactly(1, 2, 3);
        assertThat(chips).extracting(c -> c.get("current"))
                .containsExactly(false, true, false);
        assertThat(atR2)
                .containsEntry("attemptCount", 3)
                .containsEntry("outcomeKey", "failed")
                .containsEntry("outcomeLabel", "Failed")
                //  短历史不出箭头：没有省略轮次就不带翻页数据，行内保持干净
                .containsEntry("attemptWindowed", false)
                .containsEntry("attemptsCode", "");
        assertThat(ReportView.scenarioAttemptState(o, 3))
                .containsEntry("outcomeKey", "passed")
                .containsEntry("outcomeLabel", "Passed");

        //  轮次页的行 link 已带 -rN 后缀，覆盖时必须还原成 outcomeId 才能找到原始用例
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("link", "rerun-1/rerun-1-r2.html");
        Map<String, Object> group = new java.util.LinkedHashMap<>();
        group.put("scenarios", List.of(row));
        Map<String, Object> model = new java.util.LinkedHashMap<>();
        model.put("groups", List.of(group));
        ReportView.applyRoundScenarioStates(model, Map.of("rerun-1", o), 2);
        assertThat(row).containsEntry("attemptCount", 3)
                .containsEntry("outcomeKey", "failed");
        assertThat(cast(row.get("attempts"))).extracting(c -> c.get("current"))
                .containsExactly(false, true, false);
    }

    @Test
    @DisplayName("rerun 明细：无重跑（或只有首跑记录）时为空，模板据此不出 Rerun tab")
    void rerunRoundsEmptyWithoutRerun() {
        TestOutcome o = outcome(1);
        o.setAttemptHistory(List.of(rec(1, TestResult.SUCCESS)));

        assertThat(ReportView.rerunRounds(List.of(o))).isEmpty();
        assertThat(ReportView.rerunRounds(List.of())).isEmpty();
    }

    @Test
    @DisplayName("rerun 明细旧 JSON 回退：attempt=2 且无历史 → 只有 R2，末轮结果即当前结果")
    void rerunRoundsLegacyFallback() {
        TestOutcome o = featuredOutcome("legacy-1", "Legacy", "Authentication", 2);
        o.setResult(TestResult.SUCCESS);

        List<Map<String, Object>> rounds = ReportView.rerunRounds(List.of(o));

        assertThat(rounds).singleElement().satisfies(r -> {
            assertThat(r).containsEntry("round", 2)
                    .containsEntry("caseCount", 1)
                    .containsEntry("passCount", 1)
                    .containsEntry("failCount", 0);
            assertThat(cast(cast(r.get("features")).get(0).get("cases")))
                    .singleElement()
                    .satisfies(c -> assertThat(c).containsEntry("resultKey", "PASS"));
        });
    }

    @Test
    @DisplayName("Attempts 只给当前轮前后各 5 轮，被省略区间用范围标签表达，总轮次仍记在 attemptCount")
    void scenarioAttemptsWindowAroundCurrentRound() {
        TestOutcome o = featuredOutcome("rerun-window", "Windowed", "Authentication", 20);
        List<AttemptRecord> history = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            history.add(rec(i, i <= 10 ? TestResult.FAILURE : TestResult.SUCCESS));
        }
        o.setAttemptHistory(history);

        Map<String, Object> atR10 = ReportView.scenarioAttemptState(o, 10);
        assertThat(cast(atR10.get("attempts"))).extracting(c -> c.get("round"))
                .containsExactly(5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15);
        assertThat(atR10)
                .containsEntry("attemptCount", 20)
                .containsEntry("attemptsOmittedBefore", 4)
                .containsEntry("attemptsOmittedAfter", 5)
                .containsEntry("attemptsOmittedBeforeLabel", "R1–R4")
                .containsEntry("attemptsOmittedAfterLabel", "R16–R20")
                .containsEntry("outcomeKey", "failed")
                //  翻页数据：窗口中心 + 全量历史的紧凑编码（行内箭头据此前后移动）
                .containsEntry("attemptWindowed", true)
                .containsEntry("attemptAnchor", 10)
                .containsEntry("attemptWindowRadius", ReportView.ATTEMPT_WINDOW_RADIUS);
        assertThat((String) atR10.get("attemptsCode")).startsWith("1:F|2:F|")
                .endsWith("19:P|20:P");
        // 当前轮仍在窗口里且只描边一次：窗口截断不能把当前轮切掉
        assertThat(cast(atR10.get("attempts"))).extracting(c -> c.get("current"))
                .containsOnlyOnce(true);

        // 末轮：窗口只剩前 5 轮 + 自己，没有"后面省略"
        Map<String, Object> atR20 = ReportView.scenarioAttemptState(o, 20);
        assertThat(cast(atR20.get("attempts"))).extracting(c -> c.get("round"))
                .containsExactly(15, 16, 17, 18, 19, 20);
        assertThat(atR20)
                .containsEntry("attemptsOmittedBefore", 14)
                .containsEntry("attemptsOmittedAfter", 0)
                .containsEntry("attemptsOmittedAfterLabel", "")
                .containsEntry("outcomeKey", "passed");
    }

    @Test
    @DisplayName("rerun 计数封顶 50：页面数字最多 50，明细轮次一条不少")
    void rerunCountCapsAtFifty() {
        assertThat(ReportView.RERUN_COUNT_CAP).isEqualTo(50);
        assertThat(ReportView.rerunCount(0)).isZero();
        assertThat(ReportView.rerunCount(7)).isEqualTo(7);
        assertThat(ReportView.rerunCount(ReportView.RERUN_COUNT_CAP)).isEqualTo(50);
        assertThat(ReportView.rerunCount(51)).isEqualTo(50);

        // 61 轮 = R1 baseline + 60 rerun：计数封顶 50，但明细仍是 60 条
        TestOutcome o = featuredOutcome("rerun-61", "Many", "Authentication", 61);
        List<AttemptRecord> history = new ArrayList<>();
        for (int i = 1; i <= 61; i++) {
            history.add(rec(i, TestResult.FAILURE));
        }
        o.setAttemptHistory(history);
        List<Map<String, Object>> rounds = ReportView.rerunRounds(List.of(o));
        assertThat(rounds).hasSize(60);
        assertThat(ReportView.rerunCount(rounds.size())).isEqualTo(50);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> cast(Object raw) {
        return (List<Map<String, Object>>) raw;
    }

    private static TestOutcome featuredOutcome(String id, String name, String story, int attempt) {
        TestOutcome o = outcome(attempt);
        o.setOutcomeId(id);
        o.setName(name);
        o.setUserStory(new com.hsbc.cmb.hk.dbb.automation.framework.report.model.UserStory(
                story, story + ".feature", "features/" + story + ".feature"));
        return o;
    }

    private static AttemptRecord timedRec(int attempt, String start, String end) {
        AttemptRecord r = rec(attempt, TestResult.FAILURE);
        r.setStartTime(start);
        r.setEndTime(end);
        return r;
    }

    private static TestOutcome outcome(int attempt) {
        TestOutcome o = new TestOutcome();
        o.setAttempt(attempt);
        return o;
    }

    private static AttemptRecord rec(int attempt, TestResult result) {
        AttemptRecord r = new AttemptRecord();
        r.setAttempt(attempt);
        r.setResult(result.name());
        return r;
    }
}
