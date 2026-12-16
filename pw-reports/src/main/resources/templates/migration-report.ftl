<#--
  API migration comparison report —— 与 index.ftl / feature.ftl 共用同一套模板栈：
  链接 assets/report-v2.css（StaticAssets 拷到输出目录），复用 .topbar / .card / .badge 与主题变量，
  页面级 <style> 只做迁移报告自己的排版（密度、对照栅格、状态配色），不另起色板。

  排版三条硬约束：
    1) 数字右对齐 + tabular-nums，表头 10.5px 大写字距，行高压到 30px 左右——数据表要能一眼扫完；
    2) 明细按「请求 | 响应」两栏对照，键值用 3 列栅格（name / baseline / candidate），不用 4 列表格，
       窄视口也不会把 candidate 挤到看不见；
    3) 颜色只表达状态：变更=琥珀、缺失/新增=红、正常=灰，不拿颜色做装饰。

  数据模型（见 MigrationHtmlRenderer.model，报告 schema 3.0）：
    summary：{totalApis, equal, withError, withWarnOnly, inconclusive, verdict}
    detail.{baseline,candidate}.run：{runId, role, host, startedAt, finishedAt, duration, records,
        caseCount, caseSource, apiCount, apiWall, slowestMs}
        .cases[]：{caseId, feature, scenario, status, startedAt, duration, apiCount,
                  apis[]{order, method, basePath, endpoint, url, startedAt, elapsedMs,
                         responseCode, responseBytes}}
    apis[]：{stableKey, caseId, method, basePath, endpoint, verdict, diffCount, baseCode, candCode,
             baseElapsed, candElapsed, delta, baseBytes, candBytes, hasBaseline, hasCandidate,
             requestSections[], responseSections[], diffs[]}
    section：{key, title, kind, group, rows[], changedRows, changed, always, emptyText,
              baseText, candText, json, empty, baseMethod, candMethod, basePath, candPath,
              baseUrl, candUrl, baseCode, candCode}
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
        /* ── 页面骨架：比总览页窄一档，数据密集页 1680 会把眼睛拉成扫视 ───────── */
        .wrap { max-width:1240px; margin:20px auto 40px; padding:0 20px; }
        .card { padding:16px 18px; margin-bottom:14px; border-radius:10px;
                box-shadow:0 1px 2px rgba(15,23,42,.05); }
        .card h3 { font-size:13px; margin-bottom:12px; letter-spacing:.01em; }
        .card h3 .aside { font-size:11px; }

        /* ── 顶栏：一行读完，时间只到秒 ─────────────────────────────────────── */
        .topbar { padding:12px 20px; }
        .topbar-side { font-size:11.5px; opacity:.9; }
        .topbar-title { font-size:16px; }
        .topbar-ver { font-size:11.5px; line-height:1.5; }

        /* ── KPI 条：6 格一条，格间发丝线，不再是一堆大方块 ─────────────────── */
        .kpis { display:grid; grid-template-columns:repeat(6,minmax(0,1fr)); gap:0;
                background:var(--surface); border:1px solid var(--border); border-radius:10px;
                box-shadow:0 1px 2px rgba(15,23,42,.05); overflow:hidden; margin-bottom:14px; }
        .kpi { border:0; border-left:1px solid var(--border); border-radius:0; padding:11px 14px;
               box-shadow:none; background:transparent; }
        .kpi:first-child { border-left:0; }
        .kpi::before { display:none; }
        .kpi .label { font-size:10px; letter-spacing:.07em; text-transform:uppercase; color:#94a3b8; }
        .kpi .num { font-size:21px; font-weight:700; line-height:1.35; font-variant-numeric:tabular-nums; }
        .kpi .pct { font-size:10.5px; color:#94a3b8; }
        .kpi.v-card .num { font-size:15px; letter-spacing:.02em; }

        /* ── 两轮概览：并排两块，键值横排 ───────────────────────────────────── */
        .rounds { display:grid; grid-template-columns:1fr 1fr; gap:12px; }
        .round { border:1px solid var(--border); border-radius:9px; padding:10px 12px; background:#fcfdff; }
        .round-top { display:flex; flex-wrap:wrap; align-items:center; gap:8px; margin-bottom:8px; }
        .round-top .rid { font:12px ui-monospace,Consolas,monospace; font-weight:600; }
        .round-top .host { font:11px ui-monospace,Consolas,monospace; color:var(--text-2);
                           background:#f1f5f9; border-radius:5px; padding:1px 6px; }
        .kv { display:grid; grid-template-columns:auto 1fr; gap:3px 12px; font-size:11.5px; margin:0; }
        .kv dt { color:#94a3b8; white-space:nowrap; }
        .kv dd { margin:0; font-weight:500; overflow-wrap:anywhere; }
        .kv dd.mono { font-family:ui-monospace,Consolas,monospace; font-size:11px; color:var(--text-2); }
        .note { margin:8px 0 0; font-size:11.5px; color:var(--text-2); }

        .badge { font-size:10.5px; padding:2px 8px; letter-spacing:.03em; }
        .badge.role-baseline  { background:#eef2ff; color:#3730a3; }
        .badge.role-candidate { background:#ecfdf5; color:#065f46; }
        .badge.s-INFO         { background:#f1f5f9; color:var(--text-2); }
        .v-EQUAL { background:var(--success); } .v-PASS_WITH_WARN { background:var(--pending); }
        .v-FAIL { background:var(--failure); }  .v-INCONCLUSIVE { background:var(--compromised); }

        /* ── 执行事实表：sticky 表头 + 密排行 ───────────────────────────────── */
        .tbl-scroll { overflow-x:auto; }
        .facts-tbl { width:100%; min-width:720px; border-collapse:collapse; }
        .facts-tbl th { position:sticky; top:0; z-index:1; background:#fff; }
        .facts-tbl th, .facts-tbl td { font-size:11.5px; padding:5px 8px; white-space:nowrap;
                                       border-bottom:1px solid #eef2f7; }
        .facts-tbl tbody tr:nth-child(even) td { background:#fbfcfe; }
        .facts-tbl tbody tr:hover td { background:#f4f8ff; }
        .facts-tbl td.num { text-align:right; font-variant-numeric:tabular-nums; }
        .facts-tbl td.dim { color:#94a3b8; }
        .case-block { border:1px solid var(--border); border-radius:9px; margin-bottom:10px; overflow:hidden; }
        .case-head { display:flex; flex-wrap:wrap; gap:8px; align-items:center;
                     padding:7px 10px; background:#f8fafc; border-bottom:1px solid var(--border); }
        .case-head .name { font-size:12px; font-weight:600; }
        .case-head .id { font:10.5px ui-monospace,Consolas,monospace; color:var(--text-2); }
        .case-head .meta { margin-left:auto; font-size:10.5px; color:var(--text-2); }

        .code { font:10.5px ui-monospace,Consolas,monospace; font-weight:700; padding:1px 6px;
                border-radius:999px; background:#eef2f7; color:#334155; }
        .code.c-1, .code.c-3 { background:#eef3fb; color:#1d4ed8; }
        .code.c-2 { background:#e8f7ee; color:#0f7b3f; }
        .code.c-4, .code.c-5 { background:#fdeaea; color:#b42318; }
        .mono { font-family:ui-monospace,Consolas,monospace; }
        .dim  { color:var(--text-2); }

        /* ── 比对表 ─────────────────────────────────────────────────────────── */
        .cmp-tbl { width:100%; border-collapse:collapse; }
        .cmp-tbl th { position:sticky; top:0; z-index:1; background:#fff; font-size:10.5px;
                      letter-spacing:.06em; text-transform:uppercase; color:#94a3b8;
                      padding:7px 10px; border-bottom:1px solid var(--border); white-space:nowrap; }
        .cmp-tbl td { font-size:12px; padding:8px 10px; border-bottom:1px solid #eef2f7; vertical-align:top; }
        .cmp-tbl tr.mig-row { cursor:pointer; }
        .cmp-tbl tr.mig-row:hover td { background:#f4f8ff; }
        .cmp-tbl tr.mig-row.is-open td { background:#eef5ff; border-bottom-color:#dbe6f7; }
        .cmp-tbl td.rowmain { min-width:0; }
        .r1 { display:flex; align-items:baseline; gap:8px; flex-wrap:wrap; }
        .r1 .path { font-family:ui-monospace,Consolas,monospace; font-size:11.5px; font-weight:600;
                    color:#0f172a; overflow-wrap:anywhere; }
        .r1 .r1case { margin-left:auto; font-size:9.5px; letter-spacing:.06em; text-transform:uppercase;
                      color:#b6c2d2; }
        .r2 { display:flex; align-items:center; gap:6px; flex-wrap:wrap; margin-top:4px;
              font-size:11px; color:#64748b; font-variant-numeric:tabular-nums; }
        .r2 .tag { font-size:9.5px; letter-spacing:.06em; text-transform:uppercase; color:#94a3b8; }
        .r2 .arw { color:#c3ccd8; }
        .cmp-tbl .mth { display:inline-block; min-width:40px; font:10.5px ui-monospace,Consolas,monospace;
                        font-weight:700; color:var(--primary); }
        .cmp-tbl td.verdict { width:172px; text-align:right; }
        .vblock { display:flex; flex-direction:column; align-items:flex-end; gap:3px; }
        .cmp-tbl td.verdict .badge { min-width:104px; justify-content:center; }
        .vmeta { font-size:10.5px; color:#94a3b8; font-variant-numeric:tabular-nums; white-space:nowrap; }
        .d-pos { color:#b45309; } .d-neg { color:#0f7b3f; } .d-zero { color:#94a3b8; }
        .cmp-tbl tr.filter-row th { padding:5px 10px; background:#fbfdff; border-bottom:1px solid var(--border); }
        .cmp-tbl tr.filter-row select { padding:4px 8px; font-size:11px; border:1px solid var(--border);
                                        border-radius:6px; font-family:inherit; background:#fff; }
        .flt-actions { display:flex; align-items:center; justify-content:flex-end; gap:8px; }
        .flt-count { font-size:10.5px; color:var(--text-2); font-variant-numeric:tabular-nums; }
        .flt-reset { padding:4px 10px; font-size:10.5px; font-weight:600; font-family:inherit;
                     color:var(--text-2); background:#fff; border:1px solid var(--border);
                     border-radius:6px; cursor:pointer; }
        .flt-reset:hover { color:var(--primary); border-color:var(--primary); background:#eff6ff; }

        /* ── 明细：请求 | 响应 两栏 ─────────────────────────────────────────── */
        .cmp-tbl tr.mig-det > td { padding:0; background:#f8fbff; border-bottom:1px solid #e3ecf9; }
        .det-box { padding:14px 16px 16px; }
        .det-grid { display:grid; grid-template-columns:1fr 1fr; gap:14px; align-items:start; }
        .det-col { background:#fff; border:1px solid #e3ecf9; border-radius:9px; padding:10px 12px 12px;
                   min-width:0; }
        .det-grid > * { min-width:0; }
        .det-col-title { font-size:10px; font-weight:700; letter-spacing:.12em; text-transform:uppercase;
                         color:#94a3b8; margin-bottom:2px; }
        .kv-head, .kv-row { display:grid; grid-template-columns:minmax(96px,26%) 1fr 1fr;
                            gap:8px; align-items:baseline; }
        .kv-head { padding:6px 8px 4px; border-bottom:1px solid #eef2f7; min-width:0; }
        .kv-head span { font-size:9.5px; letter-spacing:.07em; text-transform:uppercase; color:#b6c2d4; }
        .kv-row { padding:4px 8px; border-bottom:1px solid #f4f7fb; min-width:0; }
        .kv-row:last-child { border-bottom:0; }
        .kv-row .k, .kv-row .v { min-width:0; }
        .kv-row .k { font:11px ui-monospace,Consolas,monospace; color:#475569; overflow-wrap:anywhere; }
        .kv-row .v { font:11px ui-monospace,Consolas,monospace; color:#0f172a; white-space:pre-wrap;
                     overflow-wrap:anywhere; }
        .kv-row .nil { color:#cbd5e1; }
        .kv-row.st-CHANGED { background:#fffdf2; box-shadow:inset 3px 0 0 var(--pending); }
        .kv-row.st-MISSING, .kv-row.st-EXTRA { background:#fff8f8; box-shadow:inset 3px 0 0 var(--failure); }
        .sec { margin-top:12px; }
        .det-col > .sec:first-of-type { margin-top:8px; }
        .sec h4 { display:flex; align-items:center; gap:8px; margin:0 0 4px;
                  font-size:10px; font-weight:700; letter-spacing:.09em; text-transform:uppercase;
                  color:#64748b; }
        .sec h4 .cnt { font-weight:500; letter-spacing:0; text-transform:none; color:#a8b4c6; }
        .sec h4 .flag { margin-left:auto; font-size:9.5px; font-weight:700; letter-spacing:.06em;
                        text-transform:uppercase; padding:1px 6px; border-radius:999px; }
        .flag.warn { background:#fef3c7; color:#92400e; }
        .flag.bad  { background:#fee2e2; color:#991b1b; }
        .req-line { display:flex; flex-wrap:wrap; align-items:center; gap:8px; }
        .req-line .mth { font:10.5px ui-monospace,Consolas,monospace; font-weight:700; color:var(--primary);
                         background:#eef3fb; border-radius:5px; padding:1px 6px; }
        .req-line .mth.alt { color:#0f7b3f; background:#e8f7ee; }
        .req-line code { font:11.5px ui-monospace,Consolas,monospace; background:#f6f8fb;
                         border:1px solid #e8eef7; border-radius:5px; padding:1px 6px; }
        .arrow { color:#cbd5e1; }
        .url-pair { margin-top:5px; display:grid; gap:2px; }
        .url-pair div { display:flex; gap:6px; font:10.5px ui-monospace,Consolas,monospace;
                        color:var(--text-2); overflow-wrap:anywhere; }
        .url-pair .tag { flex:none; color:#b6c2d4; text-transform:uppercase; letter-spacing:.06em; font-size:9.5px; }
        .status-line { display:flex; align-items:center; gap:8px; }
        .status-line .same { font-size:10.5px; color:#94a3b8; }
        .empty { font-size:11px; color:#a8b4c6; font-style:italic; padding:2px 0; }
        .absent { font-size:11px; color:#b42318; background:#fef2f2; border:1px solid #fde2e2;
                  border-radius:7px; padding:5px 9px; margin-bottom:8px; }

        details.raw { margin-top:6px; }
        details.raw > summary { cursor:pointer; font-size:10.5px; color:#94a3b8; }
        details.raw > summary:hover { color:var(--primary); }
        .raw-cols { display:grid; grid-template-columns:1fr 1fr; gap:10px; margin-top:6px; }
        .raw-h { font-size:9.5px; letter-spacing:.07em; text-transform:uppercase; color:#b6c2d4; margin-bottom:3px; }
        .raw-cols pre { margin:0; padding:8px 10px; max-height:220px; overflow:auto; background:#fbfcfe;
                        border:1px solid #e8eef7; border-radius:7px; font:10.5px/1.55 ui-monospace,Consolas,monospace;
                        white-space:pre-wrap; overflow-wrap:anywhere; }

        @media (max-width:1100px) {
            .kpis { grid-template-columns:repeat(3,minmax(0,1fr)); }
            .kpi:nth-child(4) { border-left:0; }
            .kpi:nth-child(n+4) { border-top:1px solid var(--border); }
            .rounds, .det-grid, .raw-cols { grid-template-columns:1fr; }
        }
        @media (max-width:640px) {
            .kpis { grid-template-columns:repeat(2,minmax(0,1fr)); }
            .kpi:nth-child(odd) { border-left:0; }
            .kpi:nth-child(n+3) { border-top:1px solid var(--border); }
            .wrap { padding:0 12px; }
        }
    </style>
</head>
<body>

<div class="topbar">
  <div class="topbar-side">schema ${schemaVersion?html} · ${mode?html}</div>
  <div class="topbar-title">${title?html}</div>
  <div class="topbar-side is-right">
    <div class="topbar-stack">
      <span class="topbar-ver">Generated ${generatedAtShort?html}</span>
      <span class="topbar-ver">${detail.baseline.runId?html} → ${detail.candidate.runId?html}</span>
    </div>
  </div>
</div>

<#-- 明细里反复出现的一组键值行；compact=true 时只保留有变化的行（正文用） -->
<#macro kvrows rows compact>
  <#list rows as r>
    <#if !compact || r.state != "SAME">
      <div class="kv-row st-${r.state?html}">
        <span class="k">${r.name?html}</span>
        <span class="v"><#if r.base?has_content>${r.base?html}<#else><span class="nil">—</span></#if></span>
        <span class="v"><#if r.cand?has_content>${r.cand?html}<#else><span class="nil">—</span></#if></span>
      </div>
    </#if>
  </#list>
</#macro>

<#macro section s>
  <#if s.kind == "line">
    <div class="sec">
      <h4>${s.title}<#if s.changed><span class="flag warn">changed</span></#if></h4>
      <div class="req-line">
        <span class="mth">${s.baseMethod?html}</span><code>${s.basePath?html}</code>
        <span class="arrow">→</span>
        <span class="mth alt">${s.candMethod?html}</span><code>${s.candPath?html}</code>
      </div>
      <div class="url-pair">
        <div><span class="tag">base</span>${s.baseUrl?html}</div>
        <div><span class="tag">cand</span>${s.candUrl?html}</div>
      </div>
    </div>
  <#elseif s.kind == "status">
    <div class="sec">
      <h4>${s.title}<#if s.changed><span class="flag bad">changed</span></#if></h4>
      <div class="status-line">
        <span class="code c-${((s.baseCode / 100)?int)?c}">${s.baseCode?c}</span>
        <span class="arrow">→</span>
        <span class="code c-${((s.candCode / 100)?int)?c}">${s.candCode?c}</span>
        <#if !s.changed><span class="same">unchanged</span></#if>
      </div>
    </div>
  <#elseif s.kind == "map">
    <#if s.rows?has_content || s.always>
      <div class="sec">
        <h4>${s.title}<span class="cnt">${s.rows?size} · ${s.changedRows?c} changed</span>
          <#if s.changed><span class="flag warn">diff</span></#if></h4>
        <#if s.rows?has_content>
          <div class="kv-head"><span>name</span><span>baseline</span><span>candidate</span></div>
          <@kvrows rows=s.rows compact=false/>
        <#else>
          <div class="empty">${s.emptyText?html}</div>
        </#if>
      </div>
    </#if>
  <#else>
    <div class="sec">
      <h4>${s.title}<span class="cnt">${s.changedRows?c} changed</span>
        <#if s.changed><span class="flag${s.json?then(' warn',' bad')}">diff</span></#if></h4>
      <#if s.empty>
        <div class="empty">no body captured on either side</div>
      <#elseif s.json>
        <#if (s.changedRows > 0)>
          <@kvrows rows=s.rows compact=true/>
        <#else>
          <div class="empty">field-by-field identical</div>
        </#if>
      <#else>
        <div class="empty">non-JSON payload — compared as raw text (<#if s.changed>differs<#else>identical</#if>)</div>
      </#if>
      <#if s.baseText?has_content || s.candText?has_content>
        <details class="raw">
          <summary>raw text</summary>
          <div class="raw-cols">
            <div>
              <div class="raw-h">baseline</div>
              <#if s.baseText?has_content><pre>${s.baseText?html}</pre><#else><div class="empty">empty</div></#if>
            </div>
            <div>
              <div class="raw-h">candidate</div>
              <#if s.candText?has_content><pre>${s.candText?html}</pre><#else><div class="empty">empty</div></#if>
            </div>
          </div>
        </details>
      </#if>
    </div>
  </#if>
</#macro>

<div class="wrap">

  <#-- 一眼结论 -->
  <div class="kpis">
    <div class="kpi v-card" style="--c:var(--primary)">
      <div class="label">Verdict</div>
      <div class="num">${summary.verdict?html}</div>
      <div class="pct">capture errors ${captureError?c}</div>
    </div>
    <div class="kpi">
      <div class="label">APIs compared</div><div class="num">${summary.totalApis?c}</div>
      <div class="pct">${keyMode?html}</div>
    </div>
    <div class="kpi">
      <div class="label">Blocking</div>
      <div class="num" style="color:var(--failure)">${summary.withError?c}</div>
      <div class="pct">field / status / shape</div>
    </div>
    <div class="kpi">
      <div class="label">Warnings</div>
      <div class="num" style="color:var(--pending)">${summary.withWarnOnly?c}</div>
      <div class="pct">volatile only</div>
    </div>
    <div class="kpi">
      <div class="label">Equal</div>
      <div class="num" style="color:var(--success)">${summary.equal?c}</div>
      <div class="pct">no field difference</div>
    </div>
    <div class="kpi">
      <div class="label">Inconclusive</div>
      <div class="num" style="color:var(--compromised)">${summary.inconclusive?c}</div>
      <div class="pct">evidence incomplete</div>
    </div>
  </div>

  <#-- 两轮并排：这一轮跑在哪、什么时候、跑了多少 -->
  <div class="card">
    <h3><span class="icon"></span>Round overview
      <span class="aside">two independent processes · strict serial</span></h3>
    <div class="rounds">
      <#list ['baseline', 'candidate'] as side>
        <#assign r = detail[side]>
        <div class="round">
          <div class="round-top">
            <span class="badge role-${side}">${side?upper_case}</span>
            <span class="rid">${r.runId?html}</span>
            <span class="host">${r.host?html}</span>
          </div>
          <dl class="kv">
            <dt>Role</dt><dd>${r.role?html}</dd>
            <dt>Duration</dt><dd>${r.duration?html}</dd>
            <dt>Records / cases</dt><dd>${r.records?c} / ${r.caseCount?c}</dd>
            <dt>Case source</dt><dd>${r.caseSource?html}</dd>
            <dt>Window (UTC)</dt><dd class="mono">${r.startedAt?html} → ${r.finishedAt?html}</dd>
          </dl>
        </div>
      </#list>
    </div>
    <#if hosts.changed>
      <p class="note">Host changed between rounds — expected on a migration; request URLs are compared by path, not by host.</p>
    </#if>
    <#if reasons?has_content>
      <p class="note">Inconclusive reasons: <#list reasons as r><span class="mono">${r?html}</span><#if r?has_next> · </#if></#list></p>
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
            <table class="facts-tbl">
              <thead>
                <tr>
                  <th class="num" style="width:38px">#</th>
                  <th>Request</th>
                  <th class="num" style="width:52px">Code</th>
                  <th class="num" style="width:66px">Time</th>
                  <th class="num" style="width:56px">Bytes</th>
                  <th class="num" style="width:70px">Started</th>
                  <th>URL</th>
                </tr>
              </thead>
              <tbody>
                <#list c.apis as a>
                  <tr>
                    <td class="num dim">${a.order?c}</td>
                    <td><span class="mth" style="font:10.5px ui-monospace,Consolas,monospace;font-weight:700;color:var(--primary);display:inline-block;min-width:38px">${a.method?html}</span><span class="mono" style="font-size:11.5px">${a.basePath?html}${a.endpoint?html}</span></td>
                    <td class="num"><span class="code c-${(a.responseCode / 100)?floor?c}">${a.responseCode?c}</span></td>
                    <td class="num">${a.elapsedMs?c} ms</td>
                    <td class="num">${a.responseBytes?c}</td>
                    <td class="num dim mono" title="${a.startedAt?html}"><#if (a.startedAt?length > 19)>${a.startedAt[11..18]}<#else>${a.startedAt?html}</#if></td>
                    <td class="mono dim" style="font-size:10.5px;max-width:320px;overflow:hidden;text-overflow:ellipsis" title="${a.url?html}">${a.url?html}</td>
                  </tr>
                </#list>
              </tbody>
            </table>
            </div>
          </div>
        </#list>
      <#else>
        <p class="note">No records captured in this round.</p>
      </#if>
    </div>
  </#list>

  <#-- 比对结果 -->
  <div class="card">
    <h3><span class="icon"></span>API comparison
      <span class="aside">click a row for the request/response breakdown</span></h3>
    <div class="tbl-scroll">
    <table class="cmp-tbl" id="apiTbl">
      <thead>
        <tr>
          <th>Request · baseline → candidate</th>
          <th style="width:172px;text-align:right">Verdict</th>
        </tr>
        <tr class="filter-row">
          <th>
            <select id="fltVerdict" aria-label="Filter by verdict">
              <option value="all">All verdicts</option>
              <option value="FAIL">FAIL only</option>
              <option value="PASS_WITH_WARN">PASS_WITH_WARN</option>
              <option value="INCONCLUSIVE">INCONCLUSIVE</option>
              <option value="EQUAL">EQUAL</option>
            </select>
          </th>
          <th>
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
          <td class="rowmain" title="${api.stableKey?html}">
            <div class="r1">
              <span class="mth">${api.method?html}</span>
              <span class="path">${api.basePath?html}${api.endpoint?html}</span>
              <#if (api.occurrenceIndex gt 0)><span class="dim" style="font-size:10.5px">#${api.occurrenceIndex?c}</span></#if>
              <#if api.caseId == '-'><span class="r1case">no case</span><#else><span class="r1case">case ${api.caseId?html}</span></#if>
            </div>
            <div class="r2">
              <span class="tag">base</span>
              <span class="code c-${(api.baseCode / 100)?floor?c}">${api.baseCode?c}</span>
              <span>${api.baseElapsed?html} · ${api.baseBytes?c} B</span>
              <span class="arw">→</span>
              <span class="tag">cand</span>
              <span class="code c-${(api.candCode / 100)?floor?c}">${api.candCode?c}</span>
              <span>${api.candElapsed?html} · ${api.candBytes?c} B</span>
            </div>
          </td>
          <td class="verdict">
            <div class="vblock">
              <span class="badge v-${api.verdict?html}">${api.verdict?html}</span>
              <span class="vmeta"><span class="<#if api.delta?starts_with('+')>d-pos<#elseif api.delta?starts_with('-')>d-neg<#else>d-zero</#if>">${api.delta?html}</span> · ${api.diffCount?c} diff${(api.diffCount == 1)?then('','s')}</span>
            </div>
          </td>
        </tr>
        <tr class="mig-det" data-verdict="${api.verdict?html}" data-key="${api.stableKey?html}">
          <td colspan="2">
            <div class="det-box">
              <#if !api.hasBaseline>
                <div class="absent">not captured in the baseline round</div>
              </#if>
              <#if !api.hasCandidate>
                <div class="absent">not captured in the candidate round</div>
              </#if>
              <div class="det-grid">
                <div class="det-col">
                  <div class="det-col-title">Request</div>
                  <#list api.requestSections as s><@section s=s/></#list>
                </div>
                <div class="det-col">
                  <div class="det-col-title">Response</div>
                  <#list api.responseSections as s><@section s=s/></#list>
                </div>
              </div>

              <#if api.diffs?has_content>
                <details class="raw">
                  <summary>all field differences (${api.diffCount?c})</summary>
                  <div class="tbl-scroll">
                  <table class="facts-tbl" style="margin-top:6px;min-width:640px">
                    <thead><tr><th>Path</th><th>Type</th><th style="width:64px">Level</th><th>baseline</th><th>candidate</th></tr></thead>
                    <tbody>
                    <#list api.diffs as d>
                      <tr>
                        <td class="mono" style="font-size:11px">${d.path?html}</td>
                        <td class="dim">${d.type?html}</td>
                        <td><span class="flag <#if d.level == 'ERROR'>bad<#else>warn</#if>">${d.level?html}</span></td>
                        <td class="mono" style="font-size:11px">${d.baseline?html}</td>
                        <td class="mono" style="font-size:11px">${d.candidate?html}</td>
                      </tr>
                    </#list>
                    </tbody>
                  </table>
                  </div>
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