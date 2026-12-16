<#--
  API migration comparison report —— 与 index.ftl / feature.ftl 共用同一套模板栈：
  链接 assets/report-v2.css（StaticAssets 拷到输出目录），复用 .topbar / .kpis / .card / .tbl / .badge，
  页面级 <style> 只补「跑批事实 / case 分组 / 差异级配色 / 并排正文」这四处增量，不另起一套视觉。

  数据模型（见 MigrationHtmlRenderer.model，报告 schema 3.0）：
    summary：{totalApis, equal, withError, withWarnOnly, inconclusive, verdict}
    detail.baseline / detail.candidate：
        run：{runId, role, host, startedAt, finishedAt, duration, records, captureError, caseSource}
        cases[]：{caseId, feature, scenario, status, startedAt, finishedAt, duration, apiCount,
                  apis[]{order, method, basePath, endpoint, url, startedAt, finishedAt,
                         elapsedMs, responseCode, status, responseBytes, requestBytes, captureError}}
    apis[]（比对结果）：{stableKey, caseId, method, basePath, endpoint, verdict, diffCount,
                       baseCode, candCode, baseElapsed, candElapsed, delta, baseBytes, candBytes,
                       diffs[]{path,type,level,baseline,candidate}, baselineJson, candidateJson}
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
        /* ── 差异级配色：沿用主题变量，避免另立色板 ───────────────────────── */
        .v-EQUAL            { background:var(--success); }
        .v-PASS_WITH_WARN   { background:var(--pending); }
        .v-FAIL             { background:var(--failure); }
        .v-INCONCLUSIVE     { background:var(--compromised); }
        .lvl-ERROR { color:var(--failure); font-weight:600; }
        .lvl-WARN  { color:var(--pending); font-weight:600; }
        /* 角色徽标是"这一轮是什么"，不跟 verdict 走，避免把 FAIL 贴到 BASELINE 上 */
        .badge.role-baseline  { background:#eef2ff; color:#3730a3; }
        .badge.role-candidate { background:#ecfdf5; color:#065f46; }
        .badge.s-INFO         { background:#f1f5f9; color:var(--text-2); }

        /* ── 跑批事实条：一行读完这一轮何时开跑、跑在哪、跑了多少 ─────────── */
        .round-head { display:flex; flex-wrap:wrap; gap:10px; align-items:baseline; margin-bottom:12px; }
        .round-head .who { font-size:15px; font-weight:600; }
        .round-head .host { font:12px ui-monospace,Consolas,monospace; color:var(--text-2);
                            background:#f1f5f9; border:1px solid var(--border); border-radius:6px;
                            padding:2px 7px; }
        .facts { display:grid; grid-template-columns:repeat(auto-fit,minmax(150px,1fr));
                 gap:1px; background:var(--border); border:1px solid var(--border);
                 border-radius:8px; overflow:hidden; margin:0 0 16px; }
        .fact { background:#fff; padding:10px 12px; }
        .fact .k { display:block; font-size:10px; letter-spacing:.06em; text-transform:uppercase;
                   color:var(--text-2); margin-bottom:3px; }
        .fact .v { font-size:13px; font-weight:600; }
        .fact .v.mono { font:12px ui-monospace,Consolas,monospace; font-weight:500; }

        /* ── case 分组：每个 case 一张小卡，内含自己的 API 执行表 ───────────── */
        .case-block { border:1px solid var(--border); border-radius:10px; margin:0 0 14px; overflow:hidden; }
        .case-head { display:flex; flex-wrap:wrap; gap:8px; align-items:center;
                     padding:9px 12px; background:#f8fafc; border-bottom:1px solid var(--border); }
        .case-head .name { font-weight:600; font-size:13px; }
        .case-head .id { font:11px ui-monospace,Consolas,monospace; color:var(--text-2); }
        .case-head .meta { margin-left:auto; font-size:11px; color:var(--text-2); }
        /* 窄视口下 API 表改横向滚动：不要靠压字符换行，否则端点被拆成 /api/a ccount s */
        .tbl-scroll { overflow-x:auto; }
        .api-facts { min-width:760px; }
        .api-facts th, .api-facts td { white-space:nowrap; padding:7px 8px; }
        .api-facts .req-cell { white-space:nowrap; }
        .api-facts .req-cell .m { display:inline-block; min-width:34px; }
        .api-facts td.url { max-width:260px; overflow:hidden; text-overflow:ellipsis; }
        /* 比对表同理：Stable key 只做定位提示，超长就省略，靠 title 看全 */
        .cmp-tbl { min-width:920px; }
        .cmp-tbl th, .cmp-tbl td { white-space:nowrap; }
        .cmp-tbl td.k { max-width:118px; overflow:hidden; text-overflow:ellipsis; }
        .s-PASSED  { background:var(--success); }
        .s-FAILED  { background:var(--failure); }
        .s-RUNNING { background:var(--pending); }
        .s-UNKNOWN { background:#94a3b8; }
        .api-facts td, .api-facts th { font-size:12px; padding:6px 10px; }
        .api-facts thead th { background:#fff; }
        .code { font:11px ui-monospace,Consolas,monospace; font-weight:600; padding:1px 6px;
                border-radius:999px; background:#eef2f7; color:#334155; }
        .code.c-2 { background:#e8f7ee; color:#0f7b3f; }
        .code.c-3 { background:#eef3fb; color:#1d4ed8; }
        .code.c-4, .code.c-5 { background:#fdeaea; color:#b42318; }
        .mono { font-family:ui-monospace,Consolas,monospace; }
        .dim  { color:var(--text-2); }
        .url  { max-width:340px; overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }

        /* ── 比对表 ─────────────────────────────────────────────────────── */
        .req-cell { font-family:ui-monospace,Consolas,monospace; font-size:12px; overflow-wrap:anywhere; }
        .req-cell .m { display:inline-block; min-width:46px; font-weight:600; color:var(--primary); }
        .api-row.is-open > td { background:#f8fafc; }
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
        .chips { margin-top:6px; }

        /* ── API 语义分区：请求与响应分开，行级标 SAME / CHANGED / MISSING ───── */
        .sec { margin:0 0 18px; }
        .sec:last-child { margin-bottom:0; }
        .sec h4 { display:flex; flex-wrap:wrap; gap:8px; align-items:baseline; }
        .sec h4 .cnt { font-weight:500; letter-spacing:0; text-transform:none; }
        .sec h4 .flag { margin-left:auto; font-size:10px; font-weight:700; letter-spacing:.06em; }
        .mig-line { display:flex; flex-wrap:wrap; gap:8px; align-items:center;
                    font-size:12px; margin:0 0 4px; }
        .mig-line code { font:12px ui-monospace,Consolas,monospace; background:#f1f5f9;
                         border:1px solid var(--border); border-radius:5px; padding:2px 7px; }
        .mig-endpoint { display:grid; gap:2px; font:11px ui-monospace,Consolas,monospace;
                        color:var(--text-2); overflow-wrap:anywhere; }
        .mig-kv { width:100%; min-width:0; table-layout:fixed; }
        .mig-kv th, .mig-kv td { font-size:12px; padding:6px 9px; white-space:pre-wrap;
                                 overflow-wrap:anywhere; vertical-align:top; }
        .mig-kv thead th { background:#fff; }
        .mig-kv td.name { width:24%; font-family:ui-monospace,Consolas,monospace; }
        .mig-kv td.st { width:90px; white-space:nowrap; font-size:10px; font-weight:700;
                        letter-spacing:.04em; color:var(--text-2); }
        .mig-kv tr.st-CHANGED > td { background:#fffbeb; }
        .mig-kv tr.st-MISSING > td, .mig-kv tr.st-EXTRA > td { background:#fef4f4; }
        details.mig-raw { margin-top:8px; }
        details.mig-raw > summary { cursor:pointer; font-size:11px; color:var(--text-2); }
        details.mig-raw > summary:hover { color:var(--primary); }
        .cols.tight { margin-top:8px; }
        .cols.tight pre { max-height:240px; }
    </style>
</head>
<body>

<div class="topbar">
  <div class="topbar-side">schema ${schemaVersion?html} · mode ${mode?html}</div>
  <div class="topbar-title">${title?html}</div>
  <div class="topbar-side is-right">
    <div class="topbar-stack">
      <span class="topbar-ver">Generated at ${generatedAt?html}</span>
      <span class="topbar-ver">baseline ${detail.baseline.runId?html}</span>
      <span class="topbar-ver">candidate ${detail.candidate.runId?html}</span>
    </div>
  </div>
</div>

<div class="wrap">

  <#-- 一眼结论 -->
  <div class="kpis">
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Verdict</div>
      <div class="num" style="font-size:18px">${summary.verdict?html}</div>
      <div class="pct">capture errors ${captureError?c}</div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">APIs compared</div><div class="num">${summary.totalApis?c}</div>
      <div class="pct">stable key · ${keyMode?html}</div>
    </div>
    <div class="kpi" style="--c:var(--failure)">
      <div class="label">Blocking diffs</div>
      <div class="num" style="color:var(--failure)">${summary.withError?c}</div>
      <div class="pct">field / status / shape</div>
    </div>
    <div class="kpi" style="--c:var(--pending)">
      <div class="label">Warnings</div>
      <div class="num" style="color:var(--pending)">${summary.withWarnOnly?c}</div>
      <div class="pct">volatile only</div>
    </div>
    <div class="kpi" style="--c:var(--success)">
      <div class="label">Equal</div>
      <div class="num" style="color:var(--success)">${summary.equal?c}</div>
      <div class="pct">no field difference</div>
    </div>
    <div class="kpi" style="--c:var(--compromised)">
      <div class="label">Inconclusive</div>
      <div class="num" style="color:var(--compromised)">${summary.inconclusive?c}</div>
      <div class="pct">evidence incomplete</div>
    </div>
  </div>

  <#-- 两轮并排：这一轮跑在哪、什么时候、跑了多少 -->
  <div class="card">
    <h3><span class="icon"></span>Round overview
      <span class="aside">two independent processes · strict serial</span></h3>
    <div style="display:grid;grid-template-columns:1fr 1fr;gap:16px">
      <#list ['baseline', 'candidate'] as side>
        <#assign r = detail[side]>
        <div>
          <div class="round-head">
            <span class="badge role-${side}">${side?upper_case}</span>
            <span class="who">${r.runId?html}</span>
            <span class="host">${r.host?html}</span>
          </div>
          <div class="facts">
            <div class="fact"><span class="k">Role</span><span class="v">${r.role?html}</span></div>
            <div class="fact"><span class="k">Duration</span><span class="v">${r.duration?html}</span></div>
            <div class="fact"><span class="k">Records / cases</span>
              <span class="v">${r.records?c} / ${r.caseCount?c}</span></div>
            <div class="fact"><span class="k">Case source</span><span class="v">${r.caseSource?html}</span></div>
            <div class="fact" style="grid-column:1/-1"><span class="k">Window (UTC)</span>
              <span class="v mono">${r.startedAt?html} → ${r.finishedAt?html}</span></div>
          </div>
        </div>
      </#list>
    </div>
    <#if hosts.changed>
      <p style="margin:2px 0 0;font-size:12px;color:var(--text-2)">
        Host changed between rounds —— expected on a migration; request URLs are compared by path, not by host.
      </p>
    </#if>
    <#if reasons?has_content>
      <div class="chips"><#list reasons as r><span class="chip">${r?html}</span></#list></div>
    </#if>
  </div>

  <#-- 每轮明细：case → 该 case 的每个 API 执行事实 -->
  <#list ['baseline', 'candidate'] as side>
    <#assign r = detail[side]>
    <div class="card">
      <h3><span class="icon"></span>${side?cap_first} run detail
        <span class="aside">${r.apiCount?c} APIs · ${r.caseCount?c} cases · wall ${r.apiWall?html} · slowest ${r.slowestMs?c} ms</span></h3>
      <#if r.cases?has_content>
        <#list r.cases as c>
          <div class="case-block">
            <div class="case-head">
              <#if c.caseId == '-'>
                <span class="badge s-INFO">NO CASE</span>
                <span class="name">Uncased API calls</span>
                <span class="id">no Cucumber scenario bound to this round</span>
              <#else>
                <span class="badge s-${c.status?html}">${c.status?html}</span>
                <span class="name"><#if c.scenario?has_content>${c.scenario?html}<#else>${c.caseId?html}</#if></span>
                <span class="id">${c.caseId?html}<#if c.feature?has_content> · ${c.feature?html}</#if></span>
              </#if>
              <span class="meta">${c.apiCount?c} APIs · ${c.duration?html}<#if c.startedAt?has_content> · ${c.startedAt?html}</#if></span>
            </div>
            <div class="tbl-scroll">
            <table class="tbl api-facts">
              <thead>
                <tr>
                  <th class="num-cell" style="width:44px">#</th>
                  <th>Request</th>
                  <th class="num-cell" style="width:56px">Code</th>
                  <th class="num-cell" style="width:74px">Time</th>
                  <th class="num-cell" style="width:62px">Bytes</th>
                  <th class="num-cell" style="width:76px">Started</th>
                  <th style="width:240px">URL</th>
                </tr>
              </thead>
              <tbody>
                <#list c.apis as a>
                  <tr>
                    <td class="num-cell dim">${a.order?c}</td>
                    <td class="req-cell"><span class="m">${a.method?html}</span>${a.basePath?html}${a.endpoint?html}</td>
                    <td class="num-cell"><span class="code c-${(a.responseCode / 100)?floor?c}">${a.responseCode?c}</span></td>
                    <td class="num-cell">${a.elapsedMs?c} ms</td>
                    <td class="num-cell">${a.responseBytes?c}</td>
                    <td class="num-cell mono dim" title="${a.startedAt?html}"><#if (a.startedAt?length > 19)>${a.startedAt[11..18]}<#else>${a.startedAt?html}</#if></td>
                    <td class="mono dim url" title="${a.url?html}">${a.url?html}</td>
                  </tr>
                </#list>
              </tbody>
            </table>
            </div>
          </div>
        </#list>
      <#else>
        <p style="font-size:12px;color:var(--text-2)">No records captured in this round.</p>
      </#if>
    </div>
  </#list>

  <#-- 比对结果 -->
  <div class="card">
    <h3><span class="icon"></span>API comparison
      <span class="aside">sorted by stable key · click a row for request line, headers, parameters and payloads per side</span></h3>
    <div class="tbl-scroll">
    <table class="tbl cmp-tbl" id="apiTbl">
      <thead>
        <tr>
          <th>Request</th>
          <th style="width:56px">Case</th>
          <th class="num-cell" style="width:112px">baseline</th>
          <th class="num-cell" style="width:112px">candidate</th>
          <th class="num-cell" style="width:72px">Δ time</th>
          <th style="width:132px">Verdict</th>
          <th class="num-cell" style="width:56px">Diffs</th>
        </tr>
        <tr class="filter-row">
          <th colspan="2">
            <select id="fltVerdict" aria-label="Filter by verdict">
              <option value="all">All verdicts</option>
              <option value="FAIL">FAIL only</option>
              <option value="PASS_WITH_WARN">PASS_WITH_WARN</option>
              <option value="INCONCLUSIVE">INCONCLUSIVE</option>
              <option value="EQUAL">EQUAL</option>
            </select>
          </th>
          <th colspan="5">
            <div class="flt-actions">
              <span class="flt-count" id="fltCount">${summary.totalApis?c} / ${summary.totalApis?c}</span>
              <button type="button" class="flt-reset" id="fltReset">Reset</button>
            </div>
          </th>
        </tr>
      </thead>
      <tbody>
        <#list apis as api>
        <tr class="mig-row" data-verdict="${api.verdict?html}" data-key="${api.stableKey?html}">
          <td class="req-cell" title="${api.stableKey?html}"><span class="m">${api.method?html}</span>${api.basePath?html}${api.endpoint?html}<#if (api.occurrenceIndex gt 0)><span class="dim"> #${api.occurrenceIndex?c}</span></#if></td>
          <td class="dim"><#if api.caseId == '-'>—<#else>${api.caseId?html}</#if></td>
          <td class="num-cell"><span class="code c-${(api.baseCode / 100)?floor?c}">${api.baseCode?c}</span>
            <div class="dim" style="font-size:11px">${api.baseElapsed?html} · ${api.baseBytes?c} B</div></td>
          <td class="num-cell"><span class="code c-${(api.candCode / 100)?floor?c}">${api.candCode?c}</span>
            <div class="dim" style="font-size:11px">${api.candElapsed?html} · ${api.candBytes?c} B</div></td>
          <td class="num-cell dim">${api.delta?html}</td>
          <td><span class="badge v-${api.verdict?html}">${api.verdict?html}</span></td>
          <td class="num-cell">${api.diffCount?c}</td>
        </tr>
        <tr class="mig-det" data-verdict="${api.verdict?html}" data-key="${api.stableKey?html}">
          <td colspan="7">
            <div class="det-box">
              <#if !api.hasBaseline>
                <div class="absent">not captured in the baseline round</div>
              </#if>
              <#if !api.hasCandidate>
                <div class="absent">not captured in the candidate round</div>
              </#if>
              <#list api.sections as s>
                <#if (s.hasBaseline || s.hasCandidate)>
                  <#if s.kind == "line">
                    <div class="sec">
                      <h4>${s.title}<#if s.changed><span class="flag lvl-ERROR">CHANGED</span></#if></h4>
                      <div class="mig-line">
                        <span class="code">${s.baseMethod?html}</span>
                        <code>${s.basePath?html}</code>
                        <span class="dim">→</span>
                        <span class="code c-2">${s.candMethod?html}</span>
                        <code>${s.candPath?html}</code>
                      </div>
                      <div class="mig-endpoint">
                        <span>baseline&nbsp;&nbsp;${s.baseUrl?html}</span>
                        <span>candidate&nbsp;${s.candUrl?html}</span>
                      </div>
                    </div>
                  <#elseif s.kind == "status">
                    <div class="sec">
                      <h4>${s.title}<#if s.changed><span class="flag lvl-ERROR">CHANGED</span></#if></h4>
                      <div class="mig-line">
                        <span>baseline</span><span class="code c-${((s.baseCode / 100)?int)?c}">${s.baseCode?c}</span>
                        <span class="dim">→</span>
                        <span>candidate</span><span class="code c-${((s.candCode / 100)?int)?c}">${s.candCode?c}</span>
                      </div>
                    </div>
                  <#elseif s.kind == "map">
                    <#if s.rows?has_content || s.always>
                      <div class="sec">
                        <h4>${s.title}<span class="cnt">${s.rows?size} item(s) · ${s.changedRows?c} changed</span>
                          <#if s.changed><span class="flag lvl-WARN">DIFF</span></#if></h4>
                        <#if s.rows?has_content>
                        <table class="tbl mig-kv">
                          <thead><tr><th>Name</th><th>baseline</th><th>candidate</th><th>State</th></tr></thead>
                          <tbody>
                          <#list s.rows as r>
                            <tr class="st-${r.state?html}">
                              <td class="name">${r.name?html}</td>
                              <td><#if r.base?has_content>${r.base?html}<#else><span class="dim">—</span></#if></td>
                              <td><#if r.cand?has_content>${r.cand?html}<#else><span class="dim">—</span></#if></td>
                              <td class="st"><#if r.level?has_content><span class="lvl-${r.level?html}">${r.state?html}</span><#else>${r.state?html}</#if></td>
                            </tr>
                          </#list>
                          </tbody>
                        </table>
                        <#else>
                          <div class="dim" style="font-size:12px">${s.emptyText?html}</div>
                        </#if>
                      </div>
                    </#if>
                  <#else>
                    <div class="sec">
                      <h4>${s.title}<span class="cnt">${s.changedRows?c} changed</span>
                        <#if s.changed><span class="flag lvl-ERROR">DIFF</span></#if></h4>
                      <#if s.empty>
                        <div class="dim" style="font-size:12px">no body captured on either side</div>
                      <#elseif s.json>
                        <#if (s.changedRows > 0)>
                          <table class="tbl mig-kv">
                            <thead><tr><th>Field</th><th>baseline</th><th>candidate</th><th>State</th></tr></thead>
                            <tbody>
                            <#list s.rows as r>
                              <#if r.state != "SAME">
                                <tr class="st-${r.state?html}">
                                  <td class="name">${r.name?html}</td>
                                  <td><#if r.base?has_content>${r.base?html}<#else><span class="dim">—</span></#if></td>
                                  <td><#if r.cand?has_content>${r.cand?html}<#else><span class="dim">—</span></#if></td>
                                  <td class="st"><#if r.level?has_content><span class="lvl-${r.level?html}">${r.state?html}</span><#else>${r.state?html}</#if></td>
                                </tr>
                              </#if>
                            </#list>
                            </tbody>
                          </table>
                        <#else>
                          <div class="dim" style="font-size:12px">field-by-field identical</div>
                        </#if>
                      <#else>
                        <div class="dim" style="font-size:12px">non-JSON payload — compared as raw text (<#if s.changed>differs<#else>identical</#if>)</div>
                      </#if>
                      <#if s.baseText?has_content || s.candText?has_content>
                        <details class="mig-raw">
                          <summary>payload text</summary>
                          <div class="cols tight">
                            <div>
                              <h4>baseline payload</h4>
                              <#if s.baseText?has_content><pre>${s.baseText?html}</pre><#else><div class="absent">empty</div></#if>
                            </div>
                            <div>
                              <h4>candidate payload</h4>
                              <#if s.candText?has_content><pre>${s.candText?html}</pre><#else><div class="absent">empty</div></#if>
                            </div>
                          </div>
                        </details>
                      </#if>
                    </div>
                  </#if>
                </#if>
              </#list>

              <#if api.diffs?has_content>
                <details class="mig-raw">
                  <summary>all field differences (${api.diffCount?c})</summary>
                  <table class="tbl mig-kv" style="margin-top:8px">
                    <thead><tr><th>Path</th><th>Type</th><th>Level</th><th>baseline</th><th>candidate</th></tr></thead>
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
                </details>
              </#if>
            </div>
          </td>
        </tr>
        </#list>
      </tbody>
    </table>
    </div>
  </div>

</div>

<script>
(function () {
  var apiRows = Array.prototype.slice.call(document.querySelectorAll('#apiTbl tr.mig-row'));
  var detRows = Array.prototype.slice.call(document.querySelectorAll('#apiTbl tr.mig-det'));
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