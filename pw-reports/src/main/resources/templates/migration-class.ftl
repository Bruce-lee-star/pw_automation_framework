<#--
  API 报告 · 测试类页（对齐 Cucumber 的 feature-<name>.html）：
  index.html 的 Test class overview → 本页列出该测试类下的全部用例 → 每个用例链到 case-<slug>.html。
  比对模式显示四类字段分类（Mismatch / Missing field / Extra field / Ignored fields）与 Result，不展示 Match；
  单轮模式只显示用例状态与 API calls，不出现对比分类。
  统计区与 index 同口径：Result distribution / API comparison / Duration distribution / Execution timing。
  共用 assets/report-v2.css + assets/migration-report.css，不另起色板。
-->
<#import "macros.ftl" as m/>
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
<body class="api-detail-page api-class-page">

<div class="topbar">
  <div class="topbar-side"><a href="${indexHref?html}">← back to overview</a></div>
  <div class="topbar-title"><#if compare>API Migration Report<#else>API Test Report</#if></div>
  <div class="topbar-side is-right">
    <div class="topbar-stack"><span class="topbar-ver">Generated at ${generatedAtShort?html}</span></div>
  </div>
</div>

<div class="wrap">

<div class="crumbs"><a href="${indexHref?html}">Overview</a><span class="sep">›</span><b>${className?html}</b></div>

<div class="card hero-card" data-section="api-class-header">
  <div class="hero-top">
    <div class="hero-eyebrow">Test class<#if compare> · API migration comparison<#else> · Single-round API execution</#if></div>
    <h2 class="feature-title">${className?html}</h2>
    <#if compare>
    <span class="badge v-${worstVerdict?html} hero-badge">${worstVerdictLabel?html}</span>
    </#if>
  </div>
  <#if compare>
  <div class="kpis k7" data-section="test-result-axis">
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Test cases</div><div class="num">${cases?size?c}</div>
      <div class="pct">${occurrences?c} API calls in this class<#if (blockedApis!0) gt 0> · ${blockedApis?c} blocked by status expectation check</#if></div>
    </div>
    <div class="kpi" style="--c:var(--primary)" data-section="test-result">
      <div class="label">Test result</div><div class="num txt"><#if (outcomeAvailable!false)>${passedCases?c} passed / ${failedCases?c} failed<#else>—</#if></div>
      <div class="pct">from the test runner · independent of API comparison</div>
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
      <div class="pct">${blockingApis?c} mismatched calls</div>
    </div>
  </div>
  <#else>
  <div class="kpis k3" data-section="single-round-kpis">
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Test cases</div><div class="num">${cases?size?c}</div>
      <div class="pct">in this test class</div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">API calls</div><div class="num">${occurrences?c}</div>
      <div class="pct">captured in this run</div>
    </div>
    <div class="kpi" style="--c:var(--success)">
      <div class="label">Passed</div><div class="num">${(passedCases!0)?c}</div>
      <div class="pct">${cases?size?c} cases executed</div>
    </div>
  </div>
  </#if>
</div>

<div class="card" data-section="api-class-stats">
  <h3><span class="icon"></span>Statistics<span class="aside">test cases · field classification · execution time</span></h3>
  <@m.statsBlocks .data_model/>
</div>

<div class="card" data-section="api-class-cases">
  <h3><span class="icon"></span>Test cases<span class="aside">Test class → Test case · click a row to open</span></h3>
  <#if compare>
  <div class="table-shell">
  <table class="tbl fo-tbl modern-tbl">
    <thead>
      <tr>
        <th>Test case</th><th class="num-cell">API calls</th>
        <th class="num-cell">Mismatch</th><th class="num-cell">Missing field</th>
        <th class="num-cell">Extra field</th><th class="num-cell">Ignored fields</th>
        <th>Test result</th><th>Comparison result</th>
        <th class="num-cell" style="width:130px"></th>
      </tr>
    </thead>
    <tbody>
      <#list cases as c>
        <tr class="fo-row clickable" data-case="${c.method?html}" data-verdict="${c.verdict?html}">
          <td class="link-cell"><a class="row-link" href="${c.caseHref?html}"><span class="link">${c.method?html}</span><span class="link-arrow">→</span></a></td>
          <td class="num-cell">${c.occurrences?c}</td>
          <td class="num-cell"><#if (c.mismatch gt 0)><span class="cell-count hot">${c.mismatch?c}</span><#else><span class="zero">0</span></#if></td>
          <td class="num-cell"><#if (c.missing gt 0)><span class="cell-count warm">${c.missing?c}</span><#else><span class="zero">0</span></#if></td>
          <td class="num-cell"><#if (c.extra gt 0)><span class="cell-count warm">${c.extra?c}</span><#else><span class="zero">0</span></#if></td>
          <td class="num-cell"><#if (c.ignored gt 0)>${c.ignored?c}<#else><span class="zero">0</span></#if></td>
          <td><#if c.caseStatus?has_content>${c.caseStatus?html}<#else>—</#if></td>
          <td><span class="badge v-${c.verdict?html}">${c.verdictLabel?html}</span></td>
          <td><a class="btn sm" href="${c.caseHref?html}">Open →</a></td>
        </tr>
      </#list>
    </tbody>
  </table>
  </div>
  <#else>
  <div class="table-shell">
  <table class="tbl fo-tbl modern-tbl" data-section="single-round-cases">
    <thead>
      <tr>
        <th>Test case</th><th class="num-cell">API calls</th><th>Result</th>
        <th class="num-cell" style="width:130px"></th>
      </tr>
    </thead>
    <tbody>
      <#list cases as c>
        <tr class="fo-row clickable" data-case="${c.method?html}">
          <td class="link-cell"><a class="row-link" href="${c.caseHref?html}"><span class="link">${c.method?html}</span><span class="link-arrow">→</span></a></td>
          <td class="num-cell">${c.occurrences?c}</td>
          <td><#if c.caseStatus?has_content>${c.caseStatus?html}<#else>—</#if></td>
          <td><a class="btn sm" href="${c.caseHref?html}">Open →</a></td>
        </tr>
      </#list>
    </tbody>
  </table>
  </div>
  </#if>
</div>

</div>

</body>
</html>
