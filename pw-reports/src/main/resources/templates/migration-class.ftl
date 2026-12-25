<#--
  API 迁移报告 · 测试类页（对齐 Cucumber 的 feature-<name>.html）：
  index.html 的 Test class overview → 本页列出该测试类下的全部用例 → 每个用例链到 case-<slug>.html。
  共用 assets/report-v2.css + assets/migration-report.css，不另起色板。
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
<body>

<div class="topbar">
  <div class="topbar-side"><a href="${indexHref?html}">← back to overview</a></div>
  <div class="topbar-title">API Migration Report</div>
  <div class="topbar-side is-right">
    <div class="topbar-stack"><span class="topbar-ver">Generated at ${generatedAtShort?html}</span></div>
  </div>
</div>

<div class="wrap">

<div class="crumbs"><a href="${indexHref?html}">Overview</a><span class="sep">›</span><b>${className?html}</b></div>

<div class="card" data-section="api-class-header">
  <h2 class="feature-title">${className?html}</h2>
  <div class="kpis k4">
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Test cases</div><div class="num">${cases?size?c}</div>
      <div class="pct">in this test class</div>
    </div>
    <div class="kpi" style="--c:var(--failure)">
      <div class="label">Blocking</div><div class="num" style="color:var(--failure)">${blocking?c}</div>
      <div class="pct">field / endpoint mismatches</div>
    </div>
    <div class="kpi" style="--c:var(--manual)">
      <div class="label">Volatile</div><div class="num">${volatile?c}</div>
      <div class="pct">${ignored?c} ignored · ${equal?c} equal</div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Verdict</div><div class="num" style="font-size:18px">${worstVerdictLabel?html}</div>
      <div class="pct">${occurrences?c} API calls</div>
    </div>
  </div>
</div>

<div class="card" data-section="api-class-cases">
  <h3><span class="icon"></span>Test cases<span class="aside">Test class → Test case · click a row to open</span></h3>
  <table class="tbl fo-tbl">
    <thead>
      <tr>
        <th>Test case</th><th class="num-cell">API calls</th><th>Endpoints</th>
        <th class="num-cell">Blocking</th><th class="num-cell">Volatile</th><th>Verdict</th>
        <th class="num-cell" style="width:130px"></th>
      </tr>
    </thead>
    <tbody>
      <#list cases as c>
        <tr class="fo-row clickable" data-case="${c.method?html}" data-verdict="${c.verdict?html}">
          <td class="link-cell"><a class="row-link" href="${c.caseHref?html}"><span class="link">${c.method?html}</span><span class="link-arrow">→</span></a></td>
          <td class="num-cell">${c.occurrences?c}</td>
          <td class="name">${c.endpointNames?html}</td>
          <td class="num-cell">${c.blocking?c}</td>
          <td class="num-cell">${c.volatile?c}</td>
          <td><span class="badge v-${c.verdict?html}">${c.verdictLabel?html}</span></td>
          <td><a class="btn sm" href="${c.caseHref?html}">Open →</a></td>
        </tr>
      </#list>
    </tbody>
  </table>
  <p class="note"><a href="${reportHref?html}">Full migration comparison report →</a></p>
</div>

</div>

</body>
</html>
