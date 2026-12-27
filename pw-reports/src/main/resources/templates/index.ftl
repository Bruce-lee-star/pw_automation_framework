<#--
  index / dashboard —— 对齐 docs/template-design/index.html 的新设计（英文文案）。
  服务端渲染：所有行、环形图、进度条均直接输出最终 HTML（离线 file:// 打开也有完整内容），
  筛选器只做行的显隐，不重新渲染。

  信息架构（2026-11-29 二次重设计）：
    · 页面级 tab：Overview / Rerun（Rerun 单独一页，不再嵌在 Statistics 卡里）；
    · Overview：顶部 KPI 一眼结论 + Statistics 卡（Environment 横带 + 构成 / 结果 / 耗时 / 执行耗时）
      + Feature overview（Feature → Scenario 下钻）；
    · Rerun：横向柱总览卡（一轮一行，行内带通过率 / 耗时 / 起止时刻）+ R2…Rn 轮次 tab
      + 轮内 KPI 卡与 Feature overview 表（与 Overview 同一套 .kpis/.card/.tbl 构件），
      模板见 rerun.ftl。
    · 无重跑时不出 tab 栏，Overview 直接铺开。

  数据模型（见 AggregateBuilder.indexModel）：
    count/passCount/failCount/errorCount/pendingCount/skippedCount、
    autoCount/manualCount/autoPct/manualPct/passPct/failPct/errorPct/pendingPct/skippedPct/issuePct、
    mixSegments/resultSegments（环形图分段：key/color/value）、
    durationBuckets（耗时直方图：label/count/pct）、
    rerunRounds（rerun 轮次明细：round/label/featureCount/caseCount/passCount/failCount/passPct/
                 fixedCount/stillFailCount/regressedCount/durationText/windowText + features[]，
                 features[].cases[] 含 history[] attempt 时间线；变化态仅内部统计，页面只写 Passed/Failed）、
    rerunOverview（跨轮总览 = ReportView.attemptBuckets：含首跑 R1、起止时刻、通过率/失败率，
                 供 Rerun 页横向柱使用）、
    env（运行环境行 k/v，空值渲染为 —）、browsers（可为空）、
    groups（feature 分组：featureKey=storyName 稳定键、feature=含 .feature 的展示名，
            含 scenarioCount/autoCount/manualCount/passCount/
            failCount/errorCount/pendingCount/issueCount/passRate/link 与 scenarios）、
    totalDurationText、tags、projectName、reportVersion。
-->
<#import "macros.ftl" as m/>
<#import "rerun.ftl" as rerun/>
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8"/>
    <meta name="viewport" content="width=device-width, initial-scale=1"/>
    <#if baseHref?? && baseHref?has_content><base href="${baseHref}"></#if>
    <title>${projectName?html} · Test Report</title>
    <link rel="icon" type="image/svg+xml" href="assets/favicon.svg"/>
    <link rel="stylesheet" href="assets/report-v2.css"/>
</head>
<body>

<div class="topbar">
  <#-- 三栏与 per-case / feature 完全一致：左=概要、中=报告名（project.report.name）、右=版本
       （2026-10-22 用户要求：overview/feature 的 report name 与 per case html 对齐）。 -->
  <#-- 2026-10-22 用户要求：时间信息（生成/开始/结束）放顶栏【最右边】；
       左侧留空占位以维持三栏 flex、保证报告名真正居中。 -->
  <div class="topbar-side"></div>
  <div class="topbar-title">${projectName?html}</div>
  <div class="topbar-side is-right">
    <div class="topbar-stack">
      <span class="topbar-ver">Generated at ${run.generatedAt?html}</span>
      <#-- Started 取「首次开始」（rerun 后仍是首轮）。轮次信息不再放顶栏（占空间），
           改由下方 Statistics 卡的 Rerun tab 承载（2026-11-20 起不再占顶栏，2026-11-28 收进独立 tab）。
           Started / Ended 分两行：单行时间过长会挤压右侧顶栏（2026-11-28 用户要求）。 -->
      <span class="topbar-ver">Started ${run.startedAt?html}</span>
      <span class="topbar-ver">Ended ${run.endedAt?html}</span>
      <#-- CI / 构建链接：仅 Jenkins / GitLab CI 运行（存在 BUILD_URL 或 JOB_NAME+BUILD_NUMBER）时渲染。
           企业级状态条风格 pill；有构建 URL 才包 <a>（target=_blank + rel=noopener 防反向标签页劫持）。 -->
      <#if ci?? && ci.present>
        <#if ci.url??>
          <a class="topbar-build" href="${ci.url?html}" target="_blank" rel="noopener noreferrer"
             title="Open build in ${ci.ciName?html}"><@m.ciBadge ci/></a>
        <#else>
          <span class="topbar-build"><@m.ciBadge ci/></span>
        </#if>
      </#if>
    </div>
  </div>
</div>

<div class="wrap">

<#-- 页面级 Tab（2026-11-29 二次重设计，用户口径）：Rerun 单独一页，与 Overview 同级；
     不再嵌在 Statistics 卡里做第二个 tab，页面上也不会出现"tab 里套一排一样的 tab"。
     无重跑时不出 tab 栏，Overview 直接铺开（不留只有一个 tab 的空壳）。 -->
<div class="page-tabs" data-tab-group>
  <#if rerunRounds?has_content>
    <div class="tab-bar" role="tablist" aria-label="Report sections">
      <button type="button" class="tab-btn is-active" role="tab" data-tab="stats" aria-selected="true">Overview</button>
      <button type="button" class="tab-btn" role="tab" data-tab="rerun" aria-selected="false">Rerun<span class="tab-count">${rerunCount}</span></button>
    </div>
  </#if>

  <div class="tab-pane is-active" data-tab="stats">

  <!-- KPI 单行：compare-only 用 API 实测数据填充，避免与 UI KPI 叠成两排 12 张重复卡片；
       UI 统计图与 API 统计在下方 Statistics 卡内并列保留。 -->
  <#if apiSummary?? && apiSummary.present && (apiSummary.singleRound!false)>
  <div class="kpis" data-section="api-kpis" data-api-mode="single-round">
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Test classes</div><div class="num">${apiSummary.classes}</div>
      <div class="pct">single-round API execution</div>
    </div>
    <div class="kpi" style="--c:var(--success)">
      <div class="label">Test cases</div><div class="num">${apiSummary.cases}</div>
      <div class="pct"><#if (apiSummary.outcomeAvailable!true)>${apiSummary.passedCases} passed · ${apiSummary.failedCases} failed<#elseif (apiSummary.outcomePartial!false)>runner outcome partially recorded<#else>runner outcome not recorded</#if></div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">API calls</div><div class="num">${apiSummary.apiCalls}</div>
      <div class="pct">captured in this run</div>
    </div>
    <div class="kpi" style="--c:var(--success)">
      <div class="label">Pass rate</div><div class="num" style="color:var(--success)">${apiSummary.passPct}%</div>
      <div class="pct">from the test runner</div>
    </div>
    <div class="kpi" style="--c:var(--failure)">
      <div class="label">Failed cases</div><div class="num" style="color:var(--failure)">${apiSummary.failedCases}</div>
      <div class="pct">no baseline comparison</div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Run mode</div><div class="num" style="font-size:18px">Single round</div>
      <div class="pct">API requests / responses only</div>
    </div>
  </div>
  <#elseif apiSummary?? && apiSummary.present>
  <div class="kpi-axis" data-section="test-result-axis">Test result <span>from the test runner · status and assertion expectations</span></div>
  <div class="kpis kpis-axis-test" data-section="api-kpis" data-api-mode="compare">
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Test classes</div><div class="num">${apiSummary.classes}</div>
      <div class="pct">${apiSummary.cases} test cases · ${apiSummary.apiCalls} API calls</div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Test cases</div><div class="num">${apiSummary.cases}</div>
      <div class="pct"><#if (apiSummary.outcomeAvailable!false)>${apiSummary.passedCases} passed · ${apiSummary.failedCases} failed<#elseif (apiSummary.outcomePartial!false)>runner outcome partially recorded<#else>runner outcome not recorded in this comparison</#if></div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">API calls</div><div class="num">${apiSummary.apiCalls}</div>
      <div class="pct">baseline vs candidate pairs</div>
    </div>
  </div>
  <div class="kpi-axis" data-section="comparison-result-axis">Comparison result <span>baseline vs candidate · independent of test pass rate</span></div>
  <div class="kpis kpis-axis-compare" data-section="api-comparison-kpis">
    <div class="kpi" style="--c:var(--diff-mismatch)">
      <div class="label">Mismatch</div><div class="num" style="color:var(--diff-mismatch)">${apiSummary.mismatch}</div>
      <div class="pct">same path, different value · ${apiSummary.blockingApis} mismatched calls</div>
    </div>
    <div class="kpi" style="--c:var(--diff-missing)">
      <div class="label">Missing field</div><div class="num" style="color:var(--diff-missing)">${apiSummary.missing}</div>
      <div class="pct">present in baseline, absent in candidate</div>
    </div>
    <div class="kpi" style="--c:var(--diff-extra)">
      <div class="label">Extra field</div><div class="num" style="color:var(--diff-extra)">${apiSummary.extra}</div>
      <div class="pct">absent in baseline, present in candidate</div>
    </div>
    <div class="kpi" style="--c:var(--diff-ignored)">
      <div class="label">Ignored fields</div><div class="num">${apiSummary.ignored}</div>
      <div class="pct">excluded from comparison by user policy</div>
    </div>
  </div>
  <#else>
  <@m.kpiCards .data_model "in this run"/>
  </#if>

  <#assign blockedApiCount = ((apiSummary!{}).blockedApis!0)>
  <#if blockedApiCount gt 0>
  <div class="blocked-banner" data-section="comparison-blocked">
    <b>${blockedApiCount?c} API call(s) blocked — status expectation check failed; API comparison skipped. See the affected endpoint for the exact expected/actual status and failure stack.</b>
  </div>
  </#if>

  <!-- 统计信息：Environment 横带 + Result / API comparison / Duration 三列 + Execution timing 独占一行 -->
  <div class="card">
    <h3><span class="icon"></span>Statistics</h3>
    <@m.envBand env browsers/>
    <@m.statsBlocks .data_model/>
  </div>

  <!-- Feature / Test class 同级总览：Feature → Scenario 与 Test class → Test case 共用一张表 -->
  <div class="card">
    <h3><span class="icon"></span>Feature / Test class overview<span class="aside">Feature → Scenario · Test class → Test case · click to open</span></h3>
    <@m.unifiedOverview groups apiClassLinks/>
  </div>

  </div><#-- /Overview pane -->

  <#if rerunRounds?has_content>
    <div class="tab-pane" data-tab="rerun">
      <@rerun.panel rerunRounds rerunOverview rerunAxisTicks "all" attemptRounds rerunCount/>
    </div>
  </#if>
</div>

  <footer>Test report · reportVersion ${reportVersion} · offline capable (no server required)</footer>
</div>

<@m.featureOverviewScript/>
<@m.tabScript/>
</body>
</html>
