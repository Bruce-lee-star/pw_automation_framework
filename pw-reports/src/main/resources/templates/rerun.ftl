<#--
  rerun.ftl —— Rerun 轮次明细（index 的 Rerun tab 与 feature 页的 Rerun tab 共用）。

  数据：ReportView.rerunRounds(...) → 每轮一份 mini index 模型 + 轮次元信息：
    {round, label, featureCount, caseCount, passCount, failCount, durationText, windowText,
     count/autoCount/manualCount/.../mixSegments/resultSegments/durationBuckets/timings/
     env/browsers/groups[]}；
  每轮 groups[] 由「该轮 attempt 快照用例」聚合，指标只反映这一轮。

  口径：只含 attempt >= 2 的轮次（第 1 轮是首跑，不算 rerun）；旧 JSON 无 attemptHistory 时按
  「前 attempt-1 轮失败、末轮为当前结果」回退，与 attemptBuckets 完全一致。

  交互：每个 rerun 轮次一个 tab（R2…Rn），切到哪一轮就只显示该轮。轮内信息架构与 index.ftl 一致：
  KPI 卡 → Statistics（环境横带 + 四块统计）→ Feature overview；2026-11-28 用户要求。
  这里复用 macros.ftl 的同一批宏，避免 rerun 与 index 两处口径漂移。
-->
<#import "macros.ftl" as m/>
<#macro panel rounds scope="all">
<div class="rerun-tabs" data-tab-group>
  <div class="tab-bar" role="tablist" aria-label="Rerun round detail">
    <#list rounds as r>
      <button type="button" class="tab-btn<#if r?is_first> is-active</#if>" role="tab"
              data-tab="${r.round}" title="Round ${r.round}">${r.label}</button>
    </#list>
  </div>
  <#list rounds as r>
    <div class="tab-pane<#if r?is_first> is-active</#if>" data-tab="${r.round}" role="tabpanel">
      <div class="rerun-dashboard">
        <#if scope == "feature">
          <@m.kpiCards r "in this feature rerun round"/>
        <#else>
          <@m.kpiCards r "in this rerun round"/>
        </#if>

        <div class="card">
          <h3><span class="icon"></span>Statistics<span class="aside">${r.windowText?html}</span></h3>
          <@m.envBand r.env r.browsers/>
          <@m.statsBlocks r/>
        </div>

        <div class="card">
          <h3><span class="icon"></span>Feature overview<span class="aside">Feature → Scenario · click to open</span></h3>
          <@m.featureOverview r.groups "r${r.round}-"/>
        </div>
        <@m.featureOverviewScript "r${r.round}-"/>
      </div>
    </div>
  </#list>
</div>
</#macro>
