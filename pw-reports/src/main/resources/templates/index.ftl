<#--
  index / dashboard —— 对齐 docs/template-design/index.html 的新设计（英文文案）。
  服务端渲染：所有行、环形图、进度条均直接输出最终 HTML（离线 file:// 打开也有完整内容），
  筛选器只做行的显隐，不重新渲染。

  信息架构（本次调整）：
    · 顶部 KPI：一眼结论；
    · Statistics 卡：Environment 横带 + Overview / Rerun 两个 tab
      （Overview = 自动化构成 / 结果分布 / 耗时分布 + 执行耗时汇总；
       Rerun = 按轮次切换的 feature→case 重跑明细，模板见 rerun.ftl，2026-11-28 用户要求）；
    · Feature overview：Feature → Scenario 下钻；
    · All scenarios：可筛选/排序的明细表。

  数据模型（见 AggregateBuilder.indexModel）：
    count/passCount/failCount/errorCount/pendingCount/skippedCount、
    autoCount/manualCount/autoPct/manualPct/passPct/failPct/errorPct/pendingPct/skippedPct/issuePct、
    mixSegments/resultSegments（环形图分段：key/color/value）、
    durationBuckets（耗时直方图：label/count/pct）、
    rerunRounds（rerun 轮次明细：round/label/featureCount/caseCount/passCount/failCount/
                 durationText/windowText + features[]，features[] 内含 cases[]）、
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

  <!-- KPI：与 rerun 每轮共用同一宏，避免两处口径漂移。 -->
  <@m.kpiCards .data_model "in this run"/>

  <!-- 统计信息：Environment 横带 + Overview / Rerun 两个 tab -->
  <div class="card">
    <#-- 2026-11-28 用户反馈：标题右上的 "composition · results · execution time" 与下方三块
         （Result distribution / Duration distribution / Execution timing）重复，且卡片首行是环境信息，
         旁注挂在整卡标题上会误导；已删除。 -->
    <h3><span class="icon"></span>Statistics</h3>
    <#-- 2026-11-22：Environment 移到 Statistics 卡第一行（图表之前），环境信息一眼可见。 -->
    <@m.envBand env browsers/>
    <#-- 2026-11-28 用户要求：Rerun 不再挤在 Statistics 里，单独一个 tab，内容由 rerun.ftl 承载。
         无重跑时不显示 tab 栏，统计区仍是原来的单块布局（不出现只有一个 tab 的空壳）。
         外层 tab 与 rerun.ftl 的 R2…Rn 是嵌套关系，共用 macros.ftl#tabScript 的切换逻辑。 -->
    <div class="report-tabs" data-tab-group>
      <#if rerunRounds?has_content>
        <div class="tab-bar" role="tablist" aria-label="Statistics sections">
          <button type="button" class="tab-btn is-active" role="tab" data-tab="stats" aria-selected="true">Overview</button>
          <button type="button" class="tab-btn" role="tab" data-tab="rerun" aria-selected="false">Rerun</button>
        </div>
      </#if>
      <div class="tab-pane is-active" data-tab="stats">
        <@m.statsBlocks .data_model/>
      </div>
      <#if rerunRounds?has_content>
        <div class="tab-pane" data-tab="rerun">
          <@rerun.panel rerunRounds/>
        </div>
      </#if>
    </div>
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

  <footer>Test report · reportVersion ${reportVersion} · offline capable (no server required)</footer>
</div>

<@m.featureOverviewScript ""/>
<@m.tabScript/>
</body>
</html>
