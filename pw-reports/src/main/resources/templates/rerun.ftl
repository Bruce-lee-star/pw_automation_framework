<#--
  rerun.ftl —— Rerun 页（index / feature 的页面级 Rerun tab 共用，2026-11-29 五次重设计）。

  用户口径：Rerun 与 index 的 Overview 必须"同源"——不是长得像，而是用同一批构件：
    · 轮内 KPI 用 macros.ftl 的 .kpis/.kpi（Overview 首屏那一排）；
    · feature 列表直接用 macros.ftl#featureOverview（Overview 那张表，列/顺序/筛选完全一致）；
    · 分区用 .card + h3.icon + .aside（Statistics / Feature overview 同款）。

  页面结构（与 index.ftl 的 Overview 对应）：
    1. Card "Rounds"          跨轮横向柱：一轮一行，条下方按邮件报告口径写通过率/失败率，
                              行内带耗时与起止时刻（与页面顶部 Started/Ended 同一格式）；
                              条下方是 case 数横轴（刻度随最长条动态变化）；非首跑行点击 = 切到该轮 tab；
    2. 轮次 tab               R2…Rn（首跑不属于 rerun，只有总览条里有 R1 基线）；
    3. 轮内 KPI 卡            .kpis/.kpi，口径全部换成该轮（耗时放在 Feature overview 副标题，不单开卡）；
    4. Card "Feature overview" 与 Overview 同一张表：只列 feature 行（不再展开 case），
                              点 Open 进该轮的 feature 页看 case。

  数据（ReportView）：
    rounds[]   = {round,label,featureCount,caseCount,passCount,failCount,passPct,failPct,
                  fixedCount,stillFailCount,regressedCount,durationText,windowText,avgText,wallText,features[]}
                 —— 变化态计数字段仅为数据兼容保留，页面结果一律 Passed / Failed，不再渲染。
    features[] = {featureKey,feature,link,scenarioCount,autoCount,manualCount,passCount,failCount,
                  errorCount,pendingCount,issueCount,passRate,cases[]}
                 —— 字段名与 macros.ftl#featureOverview 对齐，模板不做除法。
    overview[] = ReportView.attemptBuckets：{attempt,short,first,label,pass,fail,total,
                  passAxisPct,failAxisPct,axisMax,ratePct,failRatePct,windowText,durationText,...}
                 —— 含首跑 R1，与 rounds 同源同口径；条宽与横轴共用 axisMax。
    ticks[]    = ReportView.rerunAxisTicks(rerunOverview)：{value,label,pct}，横轴刻度（0 … 上限，动态步长）。
-->

<#import "macros.ftl" as m/>

<#-- 横条的行内容。单独拆出来，是因为首跑行是 <div>（无 tab 可切）、重跑行是 <a>：
     两种外壳共用同一份格子，避免两处各写一遍导致列宽/字段漂移。
     条宽用 passAxisPct/failAxisPct（与底部横轴同分母）；通过率/失败率按邮件报告口径
     写在条下方（Pass rate 76.2% · 16 / 21 passed），不再压在条上——压在条上要么垫底色
     被读成一段条，要么和条的长度互相干扰（2026-11-29 用户两轮反馈）。 -->
<#macro rrBarBody o>
  <span class="rr-bar-label">
    <b>${o.short}</b>
    <#if o.first><em class="rr-tag" title="Initial run · not a rerun">Baseline</em></#if>
  </span>
  <span class="rr-bar-plot">
    <span class="rr-bar-track">
      <i class="rr-bar-seg is-pass" style="width:${o.passAxisPct}%" aria-hidden="true"></i>
      <i class="rr-bar-seg is-fail" style="width:${o.failAxisPct}%" aria-hidden="true"></i>
    </span>
    <span class="rr-bar-sub">
      <span class="rr-rate is-pass"><b>Pass rate ${o.ratePct}%</b> · ${o.pass} / ${o.total} passed</span>
      <span class="rr-rate is-fail"><b>Fail rate ${o.failRatePct}%</b> · ${o.fail} failed</span>
    </span>
  </span>
  <span class="rr-bar-dur">${o.durationText?html}</span>
  <span class="rr-bar-window">${o.windowText?html}</span>
</#macro>

<#-- 轮内 KPI：与 Overview 首屏同一套 .kpis/.kpi，只是数字换成该轮口径。
     只保留能二分的东西：Scenarios / Passed / Failed / Pass rate。Fixed / regressed /
     still failing 是「相对上一轮的变化」，不是本轮结果，混在结果 KPI 里会让人以为它们是
     第三种测试结果（2026-11-29 用户反馈）；需要看跨轮变化就看上方每轮的横向柱。
      Duration 也不单开卡：耗时写在下方 Feature overview 的副标题里。 -->
<#macro rrRoundKpis r>
<div class="kpis rr-kpis">
  <div class="kpi" style="--c:var(--primary)">
    <div class="label">Scenarios</div><div class="num">${r.caseCount}</div>
    <div class="pct">in ${r.label} · ${r.featureCount} feature<#if r.featureCount != 1>s</#if></div>
  </div>
  <div class="kpi" style="--c:var(--success)">
    <div class="label">Passed</div><div class="num" style="color:var(--success)">${r.passCount}</div>
    <div class="pct">${r.passPct}%</div>
  </div>
  <div class="kpi" style="--c:var(--failure)">
    <div class="label">Failed</div><div class="num" style="color:var(--failure)">${r.failCount}</div>
    <div class="pct">${r.failPct}%</div>
  </div>
  <div class="kpi" style="--c:var(--success)">
    <div class="label">Pass rate</div><div class="num" style="color:var(--success)">${r.passPct}%</div>
    <div class="pct">${r.passCount} / ${r.caseCount}</div>
  </div>
</div>
</#macro>


<#macro panel rounds overview ticks scope attempts rerunCount>
<div class="rr-page" data-tab-group>

  <#-- 1. 跨轮总览（Card "Execution attempts"）。条与下面的重跑 pane 同属一个 tab 组：
       点条切 tab 靠 data-tab-target + closest('[data-tab-group]')，放到组外会命中外层组。 -->
  <div class="card">
    <h3><span class="icon"></span>Execution attempts<span class="aside"<#if rerunCountCapped> title="${rerunCountTotal} reruns recorded · the counter stops at ${rerunCount}; every round is still listed below"</#if>><#if scope == "feature">this feature · </#if>${rerunCount} rerun<#if rerunCount != 1>s</#if> · ${overview?size} attempt<#if overview?size != 1>s</#if> total</span></h3>
    <div class="rr-bars-head">
      <span class="rr-scale">Bar length = scenarios in that attempt, scaled to the busiest attempt · R1 is the baseline; rerun count starts at R2.<#if overview?size gt 10> · Scroll inside the chart to see every round.</#if></span>
      <span class="rr-legend"><i class="is-pass"></i>Passed<i class="is-fail"></i>Failed</span>
    </div>
    <#-- 条与横轴放进同一个滚动容器：两者始终共用同一条被滚动条收窄的可用宽度，
         条与刻度才不会因为多出一根 15px 滚动条而错位。横轴 sticky 贴底，滚动时仍可读。 -->
    <div class="rr-scroll">
      <div class="rr-bars">
        <#list overview as o>
          <#-- 每根条都可点：R1 虽不计入 rerun，但也有 Baseline Tab 可看该轮 case 成败。
               href 指向 pane 的 id，脚本被拦时退回锚点。 -->
          <a class="rr-bar<#if o.first> is-first</#if>" href="#rr-round-${o.attempt}" data-tab-target="rr-${o.attempt}"
             title="<#if o.first>Baseline · </#if>Round ${o.attempt} · ${o.total} case(s) · ${o.pass} passed · ${o.fail} failed · ${o.ratePct}% pass · ${o.failRatePct}% fail · ${o.windowText?html}"><@rrBarBody o/></a>
        </#list>
      </div>
      <#if ticks?has_content>
        <#-- 横轴：刻度是 case 数，上限 = 最长那条条代表的 case 数、末刻度就写这个上限；
             中间按动态步长等距（21 条 → 0/5/10/15/21，不是 0/10/21），步长由
             ReportView.attemptAxisTicks 按轴长算好，模板不做算术。
             位置用百分比落格，与上方条共用同一条网格列。 -->
        <div class="rr-axis" aria-hidden="true">
          <span class="rr-axis-scale">
            <#list ticks as t><i style="left:${t.pct}%">${t.label}</i></#list>
          </span>
        </div>
      </#if>
    </div>
  </div>

  <#-- 2. 执行轮次 tab（R1 Baseline + R2…Rn rerun）：R1 可看首跑 case 成败，
       但 rerun 计数仍只算 R2+。
       轮次多到一屏放不下时不再换行堆叠：tab 栏单行横向滚动，两侧箭头切换相邻轮次
       （溢出与否由 tabScript 实测宽度决定，不溢出时箭头隐藏）。 -->
  <div class="tab-bar-wrap rr-round-nav">
    <button type="button" class="tab-nav is-prev" data-tab-step="-1"
            aria-label="Previous attempt" title="Previous attempt">‹</button>
    <div class="tab-bar rr-round-bar" role="tablist" aria-label="Execution attempt detail">
      <#list attempts as r>
        <button type="button" class="tab-btn<#if r?is_first> is-active</#if><#if r.first> is-baseline</#if>" role="tab"
                data-tab="rr-${r.round}"<#if r?is_first> aria-selected="true"<#else> aria-selected="false"</#if>
                title="<#if r.first>Baseline · </#if>Round ${r.round} · ${r.caseCount} case(s) · ${r.passPct}% pass">${r.label}<#if r.first><span class="rr-baseline-tag">Baseline</span></#if></button>
      </#list>
    </div>
    <button type="button" class="tab-nav is-next" data-tab-step="1"
            aria-label="Next attempt" title="Next attempt">›</button>
  </div>

  <#-- 3 + 4. 轮内：KPI 卡 + Feature overview（直接复用 Overview 那张表） -->
  <#list attempts as r>
    <div class="tab-pane<#if r?is_first> is-active</#if>" data-tab="rr-${r.round}"
         id="rr-round-${r.round}" role="tabpanel">
      <@rrRoundKpis r/>
      <div class="card">
        <h3><span class="icon"></span>Feature overview<span class="aside">${r.caseCount} scenario<#if r.caseCount != 1>s</#if> · Duration ${r.durationText?html} · ${r.windowText?html}</span></h3>
        <#-- 与 index 的 Feature overview 同一宏、同一套列与筛选；只列 feature 行，
             不再展开 case（用户 2026-11-29 要求），case 走该轮的 feature 页。 -->
        <@m.featureOverview r.features "r${r.round}-"/>
      </div>
    </div>
  </#list>
</div>
<@m.featureOverviewScript/>
</#macro>
