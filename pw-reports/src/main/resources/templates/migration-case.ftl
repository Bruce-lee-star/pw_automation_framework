<#--
  API 迁移报告 · 用例页（对齐 Cucumber 的 <runId>/<runId>.html）：
  展示该用例下每个 endpoint 的 BASELINE / CANDIDATE 全量 API 信息表格，
  表格下方紧接该 endpoint 的逐字段对比结果。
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

<#include "migration-endpoint-macros.ftl">

<div class="topbar">
  <div class="topbar-side"><a href="${classHref?html}">← back to test class</a></div>
  <div class="topbar-title">API Migration Report</div>
  <div class="topbar-side is-right">
    <div class="topbar-stack"><span class="topbar-ver">Generated at ${generatedAtShort?html}</span></div>
  </div>
</div>

<div class="wrap">

<div class="crumbs"><a href="${indexHref?html}">Overview</a><span class="sep">›</span><a href="${classHref?html}">${className?html}</a><span class="sep">›</span><b>${caseTitle?html}</b></div>

<div class="card" data-section="api-case-header">
  <div class="cclass">${className?html}</div>
  <h2 class="feature-title">${caseTitle?html}</h2>
  <div class="kpis k4">
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">API calls</div><div class="num">${calls?size?c}</div>
      <div class="pct">in this test case</div>
    </div>
    <div class="kpi" style="--c:var(--failure)">
      <div class="label">Mismatches</div><div class="num" style="color:var(--failure)">${blocking?c}</div>
      <div class="pct">mismatched fields</div>
    </div>
    <div class="kpi" style="--c:var(--manual)">
      <div class="label">Ignored fields</div><div class="num">${ignored?c}</div>
      <div class="pct">excluded from comparison · ${equal?c} match</div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Result</div><div class="num" style="font-size:18px">${worstVerdictLabel?html}</div>
      <div class="pct">worst result across API calls</div>
    </div>
  </div>
</div>

<div class="card" data-section="api-case-endpoints">
  <h3><span class="icon"></span>Endpoint comparisons<span class="aside">endpoint → BASELINE vs CANDIDATE → comparison results</span></h3>
  <#list calls as c>
    <section class="endpoint-section" data-call-verdict="${c.verdict?html}" data-call-endpoint="${c.endpoint?html}">
      <header class="endpoint-hd">
        <span class="endpoint-kicker">Endpoint</span>
        <span class="path">${c.endpoint?html}</span>
        <#if (c.occurrenceIndex gt 0)><span class="occ">#${c.occurrenceIndex?c}</span></#if>
        <div class="endpoint-meta">
          <span class="badge v-${c.verdict?html}">${c.verdictLabel?html}</span>
          <span class="nd"><#if (c.diffCount gt 0)><b>${c.diffCount?c}</b><#else>0</#if> diff</span>
          <span class="delta <#if c.delta?starts_with('+')>d-pos<#elseif c.delta?starts_with('-')>d-neg<#else>d-zero</#if>">${c.delta?html}</span>
        </div>
      </header>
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
                  <span class="flag <#if it.status == 'BLOCKING' || it.status == 'MISSING' || it.status == 'EXTRA'>bad<#elseif it.status == 'IGNORED'>ig<#elseif it.status == 'VOLATILE' || it.status == 'INCONCLUSIVE'>warn</#if>">${it.statusLabel?html}</span>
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
</div>

</div>

</body>
</html>
