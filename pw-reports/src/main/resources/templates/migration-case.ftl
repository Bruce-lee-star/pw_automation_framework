<#--
  API 报告 · 用例页（对齐 Cucumber 的 <runId>/<runId>.html）：
  比对模式展示每个 endpoint 的 BASELINE / CANDIDATE 全量 API 信息表格与逐字段对比结果；
  单轮模式展示每个 endpoint 的单边 API 请求/响应与用例状态，不出现对比分类。
-->
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8"/>
    <meta name="viewport" content="width=device-width, initial-scale=1"/>
    <title>${title?html}</title>
    <link rel="icon" type="image/svg+xml" href="assets/favicon.svg"/>
    <link rel="stylesheet" href="assets/report-v2.css"/>
    <link rel="stylesheet" href="assets/migration-report.css"/>
</head>
<body class="api-detail-page api-case-page">

<#include "migration-endpoint-macros.ftl">

<div class="topbar">
  <div class="topbar-side"><a href="${classHref?html}">← back to test class</a></div>
  <div class="topbar-title"><#if compare>API Migration Report<#else>API Test Report</#if></div>
  <div class="topbar-side is-right">
    <div class="topbar-stack"><span class="topbar-ver">Generated at ${generatedAtShort?html}</span></div>
  </div>
</div>

<div class="wrap">

<div class="crumbs"><a href="${indexHref?html}">Overview</a><span class="sep">›</span><a href="${classHref?html}">${className?html}</a><span class="sep">›</span><b>${caseTitle?html}</b></div>

<div class="card hero-card" data-section="api-case-header">
  <div class="hero-top">
    <div class="hero-eyebrow">${className?html}<#if compare> · API migration comparison<#else> · Single-round API execution</#if></div>
    <h2 class="feature-title">${caseTitle?html}</h2>
    <#if compare>
    <span class="badge v-${worstVerdict?html} hero-badge">${worstVerdictLabel?html}</span>
    </#if>
  </div>
  <#if compare>
  <div class="kpis k7" data-section="test-result-axis">
    <div class="kpi" style="--c:var(--primary)" data-section="test-result">
      <div class="label">Test result</div><div class="num txt"><#if caseStatus?has_content>${caseStatus?html}<#else>—</#if></div>
      <div class="pct">from the test runner · independent of API comparison</div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">API calls</div><div class="num">${calls?size?c}</div>
      <div class="pct">in this test case · ${blockingApis?c} mismatched calls<#if (blockedApis!0) gt 0> · ${blockedApis?c} blocked</#if></div>
    </div>
    <div class="kpi" style="--c:var(--diff-mismatch)">
      <div class="label">Mismatch</div><div class="num" style="color:var(--diff-mismatch)">${mismatch?c}</div>
      <div class="pct">same path, different value</div>
    </div>
    <div class="kpi" style="--c:var(--diff-missing)">
      <div class="label">Missing field</div><div class="num" style="color:var(--diff-missing)">${missing?c}</div>
      <div class="pct">present in baseline, absent in candidate</div>
    </div>
    <div class="kpi" style="--c:var(--diff-extra)">
      <div class="label">Extra field</div><div class="num" style="color:var(--diff-extra)">${extra?c}</div>
      <div class="pct">absent in baseline, present in candidate</div>
    </div>
    <div class="kpi" style="--c:var(--diff-ignored)">
      <div class="label">Ignored fields</div><div class="num">${ignored?c}</div>
      <div class="pct">excluded from comparison by user policy</div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Comparison result</div><div class="num txt">${worstVerdictLabel?html}</div>
      <div class="pct">worst result across API calls</div>
    </div>
  </div>
  <#else>
  <div class="kpis k3" data-section="single-round-kpis">
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">API calls</div><div class="num">${calls?size?c}</div>
      <div class="pct">in this test case</div>
    </div>
    <div class="kpi" style="--c:var(--success)">
      <div class="label">Test result</div><div class="num txt"><#if caseStatus?has_content>${caseStatus?html}<#else>—</#if></div>
      <div class="pct">from the test runner</div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Endpoint coverage</div><div class="num txt">${calls?size?c}</div>
      <div class="pct">API call(s) captured</div>
    </div>
  </div>
  </#if>
</div>

<div class="card api-case-endpoints-head" data-section="api-case-endpoints">
  <#if compare>
  <h3><span class="icon"></span>Endpoint comparisons<span class="aside">endpoint → BASELINE vs CANDIDATE → comparison results</span></h3>
  <#list calls as c>
    <section class="endpoint-section" data-call-verdict="${c.verdict?html}" data-call-endpoint="${c.endpoint?html}">
      <header class="endpoint-hd">
        <span class="endpoint-kicker">Endpoint</span>
        <span class="path">${c.endpoint?html}</span>
        <#if (c.occurrenceIndex gt 0)><span class="occ">#${c.occurrenceIndex?c}</span></#if>
        <div class="endpoint-meta">
          <#if (c.expectedStatus!0) gt 0>
          <span class="status-expect<#if c.statusExpectationMismatch> bad</#if>" data-section="status-expectation">Expected ${c.expectedStatus?c}<#if c.statusExpectationMismatch> · Actual ${c.baseCode?c}<#if (c.candCode gt 0) && (c.candCode != c.baseCode)>/${c.candCode?c}</#if></#if></span>
          </#if>
          <span class="badge v-${c.verdict?html}">${c.verdictLabel?html}</span>
          <span class="nd"><#if (c.diffCount gt 0)><b>${c.diffCount?c}</b><#else>0</#if> diff</span>
          <span class="delta <#if c.delta?starts_with('+')>d-pos<#elseif c.delta?starts_with('-')>d-neg<#else>d-zero</#if>">${c.delta?html}</span>
        </div>
      </header>
      <#if (c.blocked!false)>
      <div class="blocked-banner" data-section="comparison-blocked">
        <b>${(c.blockedReason!'')?html}</b>
        <#if (c.failureStack!'')?has_content>
        <details class="failure-stack-box" data-section="failure-stack"><summary>Failure stack</summary><pre>${(c.failureStack!'')?html}</pre></details>
        </#if>
      </div>
      </#if>
      <div class="endpoint-api">
        <div class="endpoint-subhd">
          <span class="subhd-title">API information</span>
          <span class="aside">BASELINE vs CANDIDATE · request / response</span>
        </div>
        <table class="tbl field-tbl">
          <colgroup><col class="f-name"/><col/><col/></colgroup>
          <thead><tr><th>Field</th><th>BASELINE</th><th>CANDIDATE</th></tr></thead>
          <tbody>
            <#list c.requestSections as s><@section s=s bothSides=true/></#list>
            <#list c.responseSections as s><@section s=s bothSides=true/></#list>
          </tbody>
        </table>
      </div>
      <div class="endpoint-results">
        <div class="endpoint-subhd">
          <span class="subhd-title">Comparison results</span>
          <span class="aside">path / field · baseline → candidate</span>
        </div>
        <table class="tbl compact case-items">
          <colgroup>
            <col style="width:106px"/>
            <col style="width:246px"/>
            <col style="width:110px"/>
            <col/>
            <col/>
          </colgroup>
          <thead><tr><th>Status</th><th>Path</th><th>Field</th><th>BASELINE</th><th>CANDIDATE</th></tr></thead>
          <tbody>
            <#list c.comparedItems as it>
              <tr data-diff-status="${it.status?html}" data-diff-type="${it.type?html}"
                  data-diff-kind="${it.diffClass?html}" data-diff-policy="${it.policySource?html}"
                  data-diff-endpoint="${it.endpoint?html}" data-diff-path="${it.path?html}" data-diff-field="${it.field?html}">
                <td title="${it.type?html} · ${it.diffClass?html} · ${it.policySource?html}">
                  <span class="flag <#if it.status == 'IGNORED'>ig<#else>bad</#if>">${it.statusLabel?html}</span>
                </td>
                <td class="name"><#if it.path?has_content>${it.path?html}<#else><span class="nil">—</span></#if></td>
                <td class="name"><#if it.field?has_content>${it.field?html}<#else><span class="nil">—</span></#if></td>
                <td<#if it.baseline == 'absent'> class="absent"</#if>>${it.baseline?html}</td>
                <td<#if it.candidate == 'absent'> class="absent"</#if>>${it.candidate?html}</td>
              </tr>
            </#list>
          </tbody>
        </table>
      </div>
      <#if c.ignoredFields?has_content>
      <div class="ignored-fields" data-section="case-ignored-fields">
        <span class="k">Ignored fields</span>
        <#list c.ignoredFields as f><code>${f.path?html}<#if f.source?has_content> · ${f.source?html}</#if></code></#list>
      </div>
      </#if>
    </section>
  </#list>
  <#else>
  <h3><span class="icon"></span>API calls<span class="aside">single round · request / response captured by the test</span></h3>
  <#list calls as c>
    <section class="endpoint-section" data-call-endpoint="${c.endpoint?html}" data-section="single-round-call">
      <header class="endpoint-hd">
        <span class="endpoint-kicker">Endpoint</span>
        <span class="path">${c.endpoint?html}</span>
        <#if (c.occurrenceIndex gt 0)><span class="occ">#${c.occurrenceIndex?c}</span></#if>
        <div class="endpoint-meta">
          <span class="code"><#if c.singleCode?? && c.singleCode?has_content>${c.singleCode?c}<#else>—</#if></span>
          <span class="nd">${c.singleElapsed?html}</span>
          <span class="nd"><#if c.singleBytes?? && c.singleBytes?has_content>${c.singleBytes?c} B<#else>—</#if></span>
        </div>
      </header>
      <div class="endpoint-api">
        <div class="endpoint-subhd">
          <span class="subhd-title">API information</span>
          <span class="aside"><#if c.singleUrl?has_content>${c.singleUrl?html}<#else>this run</#if></span>
        </div>
        <table class="tbl field-tbl single-field-tbl">
          <colgroup><col class="f-name"/><col/></colgroup>
          <thead><tr><th>Field</th><th>Value</th></tr></thead>
          <tbody>
            <#list c.requestSections as s><@singleSection s=s/></#list>
            <#list c.responseSections as s><@singleSection s=s/></#list>
          </tbody>
        </table>
      </div>
    </section>
  </#list>
  </#if>
</div>

</div>

</body>
</html>
