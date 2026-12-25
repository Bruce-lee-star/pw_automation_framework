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

  <!-- KPI：与 rerun 每轮共用同一宏，避免两处口径漂移。 -->
  <@m.kpiCards .data_model "in this run"/>

  <!-- 统计信息：Environment 横带 + 构成 / 结果 / 耗时 / 执行耗时 -->
  <div class="card">
    <#-- 2026-11-28 用户反馈：标题右上的 "composition · results · execution time" 与下方三块
         （Result distribution / Duration distribution / Execution timing）重复，且卡片首行是环境信息，
         旁注挂在整卡标题上会误导；已删除。 -->
    <h3><span class="icon"></span>Statistics</h3>
    <#-- 2026-11-22：Environment 移到 Statistics 卡第一行（图表之前），环境信息一眼可见。 -->
    <@m.envBand env browsers/>
    <#-- 2026-11-29：Rerun 已提升为页面级 tab，这里只剩运行级统计，不再有内层 tab。 -->
    <@m.statsBlocks .data_model/>
  </div>

  <!-- Feature 总览 -->
  <div class="card">
    <#-- 2026-10-22 用户要求：移除信息密度低的「All scenarios」明细表（case 多时非常难看），
         Feature overview 成为唯一入口，因此在这里补齐筛选。
         同日再调整：Feature 不再用输入框（用户要「列出所有 feature 名字，选一个看」），
         且筛选全部下沉到表头列内（与 per-feature 页同一套视觉），末尾提供 Reset。 -->
    <h3><span class="icon"></span>Feature overview<span class="aside">Feature → Scenario · click to open</span></h3>

    <@m.featureOverview groups ""/>
  </div>

  <#-- API 测试类总览：与 Feature overview 并列的第二维度，下钻到 class-*.html → case-*.html -->
  <#if apiClassLinks?has_content>
  <div class="card" data-section="api-class-overview">
    <h3><span class="icon"></span>Test class overview<span class="aside">Test class → Test case · click to open</span></h3>
    <table class="tbl fo-tbl">
      <thead>
        <tr>
          <th>Test class</th><th class="num-cell">Cases</th><th class="num-cell">API calls</th>
          <th class="num-cell">Blocking</th><th class="num-cell">Volatile</th><th>Verdict</th>
          <th class="num-cell" style="width:130px"></th>
        </tr>
      </thead>
      <tbody>
        <#list apiClassLinks as c>
          <tr class="fo-row clickable" data-class="${c.className?html}" data-verdict="${c.worstVerdict!''?html}">
            <td class="link-cell"><a class="row-link" href="${c.pageHref?html}"><span class="link">${c.className?html}</span><span class="link-arrow">→</span></a></td>
            <td class="num-cell">${c.cases!'0'?html}</td>
            <td class="num-cell">${c.occurrences!'0'?html}</td>
            <td class="num-cell">${c.blocking!'0'?html}</td>
            <td class="num-cell">${c.volatile!'0'?html}</td>
            <td><span class="badge v-${c.worstVerdict!''?html}">${c.worstVerdictLabel!''?html}</span></td>
            <td><a class="btn sm" href="${c.pageHref?html}">Open →</a></td>
          </tr>
        </#list>
      </tbody>
    </table>
  </div>
  </#if>

  <#-- 迁移入口：优先 api-compare/latest.json 指针，旧流程探测根目录 migration-report 产物；无产物时零渲染。 -->
  <#if migrationLink?has_content>
  <div class="card" data-section="migration-entry">
    <h3><span class="icon"></span>API Migration<span class="aside">Baseline vs Target · 双快照比对结论 · click to open</span></h3>
    <p><a href="${migrationLink?html}" data-migration-link>View migration report<#if migrationSummary?has_content> · ${migrationSummary?html}</#if></a></p>
    <#if migrationDetailedSummary?has_content>
    <p class="aside">${migrationDetailedSummary?html}<#if migrationBaselineHost?has_content> · baseline ${migrationBaselineHost?html}</#if><#if migrationTargetHost?has_content> · target ${migrationTargetHost?html}</#if><#if (migrationBaselineRerunCases!0) gt 0 || (migrationTargetRerunCases!0) gt 0> · rerun ${(migrationBaselineRerunCases!0)?c}/${(migrationTargetRerunCases!0)?c}</#if></p>
    </#if>
  </div>
  </#if>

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
