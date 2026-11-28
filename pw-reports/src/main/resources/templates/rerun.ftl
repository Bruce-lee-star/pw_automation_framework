<#--
  rerun.ftl —— Rerun 轮次明细（index 的 Rerun tab 与 feature 页的 Rerun tab 共用）。

  数据：ReportView.rerunRounds(...) → 每轮
    {round, label, featureCount, caseCount, passCount, failCount, durationText, windowText,
     features[]}；
  features[] → {featureKey, feature, link, caseCount, passCount, failCount, cases[]}；
  cases[]    → {name, resultKey, resultLabel, pass, link, durationMs, durationText}。

  口径：只含 attempt >= 2 的轮次（第 1 轮是首跑，不算 rerun）；旧 JSON 无 attemptHistory 时按
  「前 attempt-1 轮失败、末轮为当前结果」回退，与 attemptBuckets 完全一致。

  交互：每个 rerun 轮次一个 tab（R2…Rn），切到哪一轮就只显示该轮；轮内 feature 是同级卡片，
  卡片里列出该 feature 在这一轮被重跑的 case 及成功/失败（2026-11-28 用户要求）。
  feature 页传入的 rounds 只含本 feature，故卡片自然只有一张，文案改用 scope="feature"。
-->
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
      <div class="rerun-round-head">
        <span class="rerun-round-title">Round ${r.round}</span>
        <span class="rerun-round-meta">
          <#if scope == "feature">
            ${r.caseCount} case(s) rerun · ${r.passCount} passed · ${r.failCount} failed
          <#else>
            ${r.featureCount} feature(s) · ${r.caseCount} case(s) rerun · ${r.passCount} passed · ${r.failCount} failed
          </#if>
        </span>
        <span class="rerun-round-side"><b>${r.durationText?html}</b><small>${r.windowText?html}</small></span>
      </div>
      <div class="rerun-cards">
        <#list r.features as f>
          <div class="rerun-card">
            <div class="rerun-card-head">
              <a class="rerun-card-title" href="${f.link}">${f.feature?html}</a>
              <span class="rerun-card-count">${f.caseCount} case(s)</span>
              <#if f.passCount gt 0><span class="badge b-PASS">${f.passCount} passed</span></#if>
              <#if f.failCount gt 0><span class="badge b-FAILURE">${f.failCount} failed</span></#if>
            </div>
            <ul class="rerun-cases">
              <#list f.cases as c>
                <li class="rerun-case<#if c.pass> is-pass<#else> is-fail</#if>">
                  <span class="badge b-${c.resultKey}">${c.resultLabel}</span>
                  <a class="rerun-case-name" href="${c.link}">${c.name?html}</a>
                  <#if c.durationMs gt 0><span class="rerun-case-dur">${c.durationText?html}</span></#if>
                </li>
              </#list>
            </ul>
          </div>
        </#list>
      </div>
    </div>
  </#list>
</div>
</#macro>
