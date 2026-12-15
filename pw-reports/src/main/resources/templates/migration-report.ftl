<#--
  API migration comparison report —— 与 index.ftl / feature.ftl 共用同一套模板栈与主题：
  链接 assets/report-v2.css（StaticAssets 拷到输出目录），复用 .topbar / .kpis / .card / .tbl / .badge 构件，
  页面级 <style> 只补「差异级配色」与「并排 JSON 面板」两处增量，不另起一套视觉。

  数据模型（见 MigrationHtmlRenderer.model）：
    title / schemaVersion / generatedAt / mode / keyMode / enabled / configFingerprint
    baselineRun / candidateRun：{runId, role, records, snapshotComplete}
    hosts：{baseline, candidate, changed}
    captureError / snapshotComplete / reasons[]
    summary：{totalApis, equal, withError, withWarnOnly, inconclusive, verdict}
    apis[]：{stableKey, caseId, entityName, method, basePath, endpoint, occurrenceIndex,
             verdict, diffCount, diffs[]{path,type,level,baseline,candidate},
             baselineJson, candidateJson, hasBaseline, hasCandidate}
-->
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8"/>
    <meta name="viewport" content="width=device-width, initial-scale=1"/>
    <title>${title?html}</title>
    <link rel="icon" type="image/svg+xml" href="assets/favicon.svg"/>
    <link rel="stylesheet" href="assets/report-v2.css"/>
    <style>
        /* 差异级配色：沿用主题变量，避免另立一套色板 */
        .v-EQUAL            { background:var(--success); }
        .v-PASS_WITH_WARN   { background:var(--pending); }
        .v-FAIL             { background:var(--failure); }
        .v-INCONCLUSIVE     { background:var(--compromised); }
        .lvl-ERROR { color:var(--failure); font-weight:600; }
        .lvl-WARN  { color:var(--pending); font-weight:600; }
        .api-row > td:first-child { font-family:ui-monospace,Consolas,monospace; font-size:11px;
                                    color:var(--text-2); overflow-wrap:anywhere; }
        .req-cell { font-family:ui-monospace,Consolas,monospace; font-size:12px; overflow-wrap:anywhere; }
        .req-cell .m { display:inline-block; min-width:52px; font-weight:600; color:var(--primary); }
        .api-row.is-open > td { background:#f8fafc; }
        /* 默认收起：无 JS 时也不会把整页拉成一堆明细，且避免首帧展开再收起 */
        .det-row { display:none; }
        .det-row > td { background:#fbfdff; padding:0; }
        .det-box { padding:14px 16px 18px; }
        .det-box h4 { font-size:12px; color:var(--text-2); text-transform:uppercase;
                      letter-spacing:.04em; margin:0 0 8px; }
        .cols { display:grid; grid-template-columns:1fr 1fr; gap:14px; margin-top:14px; }
        .cols pre { margin:0; padding:10px 12px; max-height:340px; overflow:auto;
                    background:#fff; border:1px solid var(--border); border-radius:8px;
                    font:11px/1.5 ui-monospace,Consolas,monospace; white-space:pre-wrap;
                    overflow-wrap:anywhere; }
        .cols .absent { color:var(--text-2); font-style:italic; padding:10px 12px;
                        border:1px dashed var(--border); border-radius:8px; font-size:12px; }
        @media (max-width:1020px) { .cols { grid-template-columns:1fr; } }
        .runs-tbl td, .runs-tbl th { font-size:12px; }
        .chips { margin-top:6px; }
    </style>
</head>
<body>

<div class="topbar">
  <div class="topbar-side">schema ${schemaVersion?html} · mode ${mode?html}</div>
  <div class="topbar-title">${title?html}</div>
  <div class="topbar-side is-right">
    <div class="topbar-stack">
      <span class="topbar-ver">Generated at ${generatedAt?html}</span>
      <span class="topbar-ver">baseline run ${baselineRun.runId?html}</span>
      <span class="topbar-ver">candidate run ${candidateRun.runId?html}</span>
    </div>
  </div>
</div>

<div class="wrap">

  <#-- 一眼结论：与 index 首屏同一套 .kpis/.kpi 构件 -->
  <div class="kpis">
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">APIs compared</div><div class="num">${summary.totalApis?c}</div>
      <div class="pct">stable key · ${keyMode?html}</div>
    </div>
    <div class="kpi" style="--c:var(--success)">
      <div class="label">Equal</div><div class="num" style="color:var(--success)">${summary.equal?c}</div>
      <div class="pct">no field difference</div>
    </div>
    <div class="kpi" style="--c:var(--failure)">
      <div class="label">Differences</div><div class="num" style="color:var(--failure)">${summary.withError?c}</div>
      <div class="pct">blocking</div>
    </div>
    <div class="kpi" style="--c:var(--pending)">
      <div class="label">Warnings</div><div class="num" style="color:var(--pending)">${summary.withWarnOnly?c}</div>
      <div class="pct">volatile only</div>
    </div>
    <div class="kpi" style="--c:var(--compromised)">
      <div class="label">Inconclusive</div><div class="num" style="color:var(--compromised)">${summary.inconclusive?c}</div>
      <div class="pct">evidence incomplete</div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Verdict</div><div class="num">${summary.verdict?html}</div>
      <div class="pct">capture errors ${captureError?c}</div>
    </div>
  </div>

  <div class="card">
    <h3><span class="icon"></span>Evidence<span class="aside">one snapshot per round · config ${configFingerprint?html}</span></h3>
    <table class="tbl runs-tbl">
      <thead>
        <tr><th>Side</th><th>Run id</th><th>Role</th><th class="num-cell">Records</th>
            <th>Snapshot complete</th><th>Host</th></tr>
      </thead>
      <tbody>
        <tr>
          <td>baseline</td><td>${baselineRun.runId?html}</td><td>${baselineRun.role?html}</td>
          <td class="num-cell">${baselineRun.records?c}</td>
          <td>${baselineRun.snapshotComplete?string('yes', 'no')}</td>
          <td>${hosts.baseline?html}</td>
        </tr>
        <tr>
          <td>candidate</td><td>${candidateRun.runId?html}</td><td>${candidateRun.role?html}</td>
          <td class="num-cell">${candidateRun.records?c}</td>
          <td>${candidateRun.snapshotComplete?string('yes', 'no')}</td>
          <td>${hosts.candidate?html}</td>
        </tr>
      </tbody>
    </table>
    <#if hosts.changed>
      <p style="margin:12px 0 0;font-size:12px;color:var(--text-2)">
        Host changed between rounds —— expected on a migration; request URLs are compared by path, not by host.
      </p>
    </#if>
    <#if reasons?has_content>
      <div class="chips">
        <#list reasons as r><span class="chip">${r?html}</span></#list>
      </div>
    </#if>
  </div>

  <div class="card">
    <h3><span class="icon"></span>API comparison<span class="aside">sorted by stable key · click a row for field-level diffs</span></h3>
    <table class="tbl" id="apiTbl">
      <thead>
        <tr>
          <th style="width:22%">Stable key</th><th style="width:16%">Case</th>
          <th>Request</th><th style="width:120px">Verdict</th>
          <th class="num-cell" style="width:80px">Diffs</th>
        </tr>
        <tr class="filter-row">
          <th colspan="3">
            <select id="fltVerdict" aria-label="Filter by verdict">
              <option value="all">All verdicts</option>
              <option value="FAIL">FAIL only</option>
              <option value="PASS_WITH_WARN">PASS_WITH_WARN</option>
              <option value="INCONCLUSIVE">INCONCLUSIVE</option>
              <option value="EQUAL">EQUAL</option>
            </select>
          </th>
          <th colspan="2">
            <div class="flt-actions">
              <span class="flt-count" id="fltCount">${summary.totalApis?c} / ${summary.totalApis?c}</span>
              <button type="button" class="flt-reset" id="fltReset">Reset</button>
            </div>
          </th>
        </tr>
      </thead>
      <tbody>
        <#list apis as api>
        <tr class="api-row" data-verdict="${api.verdict?html}" data-key="${api.stableKey?html}">
          <td>${api.stableKey?html}</td>
          <td>${api.caseId?html}<#if api.entityName?has_content><div style="color:var(--text-2);font-size:11px">${api.entityName?html}</div></#if></td>
          <td class="req-cell"><span class="m">${api.method?html}</span>${api.basePath?html}${api.endpoint?html}<#if (api.occurrenceIndex gt 0)><span style="color:var(--text-2)"> #${api.occurrenceIndex?c}</span></#if></td>
          <td><span class="badge v-${api.verdict?html}">${api.verdict?html}</span></td>
          <td class="num-cell">${api.diffCount?c}</td>
        </tr>
        <tr class="det-row" data-verdict="${api.verdict?html}" data-key="${api.stableKey?html}">
          <td colspan="5">
            <div class="det-box">
              <#if api.diffs?has_content>
                <h4>Field differences</h4>
                <table class="tbl">
                  <thead><tr><th style="width:26%">Path</th><th style="width:24%">Type</th>
                             <th class="num-cell" style="width:8%">Level</th>
                             <th>baseline</th><th>candidate</th></tr></thead>
                  <tbody>
                  <#list api.diffs as d>
                    <tr>
                      <td class="req-cell">${d.path?html}</td>
                      <td>${d.type?html}</td>
                      <td class="num-cell"><span class="lvl-${d.level?html}">${d.level?html}</span></td>
                      <td class="req-cell">${d.baseline?html}</td>
                      <td class="req-cell">${d.candidate?html}</td>
                    </tr>
                  </#list>
                  </tbody>
                </table>
              </#if>
              <div class="cols">
                <div>
                  <h4>baseline record</h4>
                  <#if api.hasBaseline><pre>${api.baselineJson?html}</pre><#else><div class="absent">not captured in the baseline round</div></#if>
                </div>
                <div>
                  <h4>candidate record</h4>
                  <#if api.hasCandidate><pre>${api.candidateJson?html}</pre><#else><div class="absent">not captured in the candidate round</div></#if>
                </div>
              </div>
            </div>
          </td>
        </tr>
        </#list>
      </tbody>
    </table>
  </div>

</div>

<script>
(function () {
  var apiRows = Array.prototype.slice.call(document.querySelectorAll('#apiTbl tr.api-row'));
  var detRows = Array.prototype.slice.call(document.querySelectorAll('#apiTbl tr.det-row'));
  var sel = document.getElementById('fltVerdict');
  var count = document.getElementById('fltCount');
  var reset = document.getElementById('fltReset');
  var total = apiRows.length;

  function apply() {
    var v = sel.value, shown = 0;
    apiRows.forEach(function (r, i) {
      var ok = (v === 'all' || r.getAttribute('data-verdict') === v);
      r.style.display = ok ? '' : 'none';
      var d = detRows[i];
      if (d) { d.style.display = (ok && d.classList.contains('is-open')) ? '' : 'none'; }
      if (ok) { shown++; }
    });
    count.textContent = shown + ' / ' + total;
  }

  function collapseAll() {
    apiRows.forEach(function (r) { r.classList.remove('is-open'); });
    detRows.forEach(function (d) { d.classList.remove('is-open'); d.style.display = 'none'; });
  }

  apiRows.forEach(function (r, i) {
    r.addEventListener('click', function (e) {
      if (e.target.closest('select, a, button')) { return; }
      var d = detRows[i];
      if (!d) { return; }
      var open = !d.classList.contains('is-open');
      d.classList.toggle('is-open', open);
      d.style.display = open ? '' : 'none';
      r.classList.toggle('is-open', open);
    });
  });

  sel.addEventListener('change', apply);
  reset.addEventListener('click', function () { sel.value = 'all'; collapseAll(); apply(); });
  collapseAll();
  apply();
})();
</script>
</body>
</html>