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
        .wrap { max-width:1160px; margin:20px auto 40px; padding:0 20px; }
        .card { padding:16px 18px; margin-bottom:14px; border-radius:10px;
                box-shadow:0 1px 2px rgba(15,23,42,.05); }
        .card h3 { font-size:13px; margin-bottom:12px; letter-spacing:.01em; }
        .card h3 .aside { font-size:11px; }
        .caliber { display:flex; flex-wrap:wrap; align-items:center; gap:6px; margin:-4px 0 10px;
                   padding:6px 9px; background:#f8fafd; border:1px solid #e8eef7; border-radius:8px; }
        .caliber-k { font-size:9.5px; letter-spacing:.07em; text-transform:uppercase; color:#94a3b8; }
        .caliber code { font:10.5px ui-monospace,Consolas,monospace; color:#475569; background:#fff;
                        border:1px solid #e3ecf9; border-radius:5px; padding:0 5px; }
        .caliber-n { margin-left:auto; font-size:10.5px; color:#a8b4c6; }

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
        /* 用例执行状态：只是这一轮测试跑没跑过，与比对 verdict 是两回事，单独配色、单独措辞 */
        .case-head .cstatus { font-size:10.5px; color:#8b9aad; display:inline-flex; align-items:center; gap:4px; }
        .case-head .cstatus b { font-weight:700; }
        .case-head .cstatus b.s-PASSED { color:#1c7a4a; }
        .case-head .cstatus b.s-FAILED, .case-head .cstatus b.s-BROKEN { color:#a01c1c; }
        .case-head .cstatus b.s-SKIPPED, .case-head .cstatus b.s-UNKNOWN { color:#5c6b80; }
        .verdict-note { margin:0 0 10px; font-size:11px; color:#66768c; }
        .verdict-note .cstatus-demo { font-family:inherit; color:#8b9aad; }

        .code { font:10.5px ui-monospace,Consolas,monospace; font-weight:700; padding:1px 6px;
                border-radius:999px; background:#eef2f7; color:#334155; }
        .code.c-1, .code.c-3 { background:#eef3fb; color:#1d4ed8; }
        .code.c-2 { background:#e8f7ee; color:#0f7b3f; }
        /* 4xx / 5xx 只当"观测值"看：迁移场景里 401 / 500 往往就是用例的期望结果，
           不按失败染色，避免整页红色噪音。真回归由 code 字段的 CHANGED 行与 verdict 表达。 */
        .code.c-4, .code.c-5 { background:#eef2f7; color:#334155; }
                .mono { font-family:ui-monospace,Consolas,monospace; }
        .dim  { color:var(--text-2); }

        /* ── 比对表 ─────────────────────────────────────────────────────────── */
        .cmp-tbl { width:100%; border-collapse:collapse; }
        .cmp-tbl th { position:sticky; top:0; z-index:1; background:#fff; font-size:10.5px;
                      letter-spacing:0; color:#94a3b8;
                      padding:7px 10px; border-bottom:1px solid var(--border); white-space:nowrap; }
        .cmp-tbl td { font-size:12px; padding:8px 10px; border-bottom:1px solid #eef2f7; vertical-align:top; }
        .cmp-tbl tr.mig-row { cursor:pointer; }
        .cmp-tbl tr.mig-row:hover td { background:#f4f8ff; }
        .cmp-tbl tr.mig-row.is-open td { background:#eef5ff; border-bottom-color:#dbe6f7; }
        .cmp-tbl td.rowmain { min-width:0; }
        .r1 { display:flex; align-items:baseline; gap:8px; flex-wrap:wrap; }
        .r1 .path { font-family:ui-monospace,Consolas,monospace; font-size:11.5px; font-weight:600;
                    color:#0f172a; overflow-wrap:anywhere; }
        .r2 { display:flex; align-items:center; gap:6px; flex-wrap:wrap; margin-top:4px;
              font-size:11px; color:#64748b; font-variant-numeric:tabular-nums; }
        .r2 .tag { font-size:10px; letter-spacing:0; color:#94a3b8; }
        .r2 .arw { color:#c3ccd8; }
        .cmp-tbl .mth { display:inline-block; min-width:40px; font:10.5px ui-monospace,Consolas,monospace;
                        font-weight:700; color:var(--primary); }
        .cmp-tbl td.verdict { width:172px; text-align:right; }
        /* case 组头：比对区第一维度是"哪条用例"，组头比接口行淡、但比分区间隔明显 */
        .cmp-tbl tr.mig-case td { padding:7px 10px 6px; background:#fafbfd; border-bottom:1px solid #e3e8ef;
                                  border-top:1px solid #e3e8ef; }
        .cmp-tbl tr.mig-case:first-child td { border-top:0; }
        .cmp-tbl tr.mig-case .cname { font-size:12px; font-weight:700; color:#1f2d3d; }
        .cmp-tbl tr.mig-case .cmeta { margin-left:8px; font-size:10.5px; color:#94a3b8;
                                      font-variant-numeric:tabular-nums; }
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

        /* ── 明细：直接复用 per-case 报告的 .api-card / .api-row 观感 ────────────
           卡片头部 = 方法徽标 + 路径 + 两侧状态/耗时 + Δ；正文 = 「标签 | 值」两列，
           值只在两侧不同时写成「baseline → candidate」，其余只写一次，避免整页灰字。 */
        .cmp-tbl tr.mig-det > td { padding:0; background:#fff; border-bottom:1px solid var(--border); }
        .det-box { padding:10px 12px 12px; }
        .det-box > .mig-card.api-card { margin:0; background:#fff;
                                       border:1px solid #dbe3ec; box-shadow:0 1px 2px rgba(15,23,42,.04); }
        .mig-card { min-width:0; }
        /* 卡片头：白底，只留一条下边框，避免整块发灰 */
        .mig-card > .api-card-head { background:#fff; border-bottom:1px solid #dbe3ec; padding:8px 10px; }
        .mig-arw { flex:none; font:11px/1.5 ui-monospace,SFMono-Regular,Consolas,monospace;
                   color:#94a3b8; }
        .mig-delta { flex:none; font:700 11px/1.5 ui-monospace,SFMono-Regular,Consolas,monospace;
                     color:#b45309; }
        .mig-rid { flex:none; margin-left:auto; font:10px/1.5 ui-monospace,SFMono-Regular,Consolas,monospace;
                   color:#94a3b8; }
        /* 列头：标清左右两侧分别是哪一轮 */
        .api-row.mig-cols { display:grid; grid-template-columns:minmax(112px,150px) minmax(0,1fr) minmax(0,1fr);
                            gap:0; padding:0; background:#eef2f6; border-bottom:1px solid #dbe3ec; }
        .mig-cols > span { padding:5px 10px; font-size:10.5px; font-weight:700; color:#5c6b80; }
        .mig-cols > span.cand { border-left:1px solid #d3dbe6; }
        /* 分区行：与字段行同栅格；标签格灰底加粗，值格白底 */
        .api-row.mig-sec { display:grid; grid-template-columns:minmax(112px,150px) minmax(0,1fr) minmax(0,1fr);
                           gap:0; background:#fff; border-top:1px solid #e3e8ef; padding:0; font-size:11px; }
        .mig-card > .api-row.mig-sec:first-child { border-top:0; }
        .mig-sec .api-label { background:#f2f5f9; border-right:1px solid #cbd5e2; padding:6px 10px;
                              color:#1f2d3d; font-weight:700; letter-spacing:0; }
        .mig-sec .api-value { background:#fbfcfe; padding:6px 10px; }
        .mig-sec .api-value.cand { background:#fff; border-left:1px solid #cbd5e2; }
        .mig-sec .cnt { color:#8494a8; font-weight:400; }
        .mig-sec.is-empty .cnt { font-style:italic; }
        .mig-sec .flag { margin-left:6px; font-size:9.5px; font-weight:700; letter-spacing:0;
                         padding:0 6px; border-radius:999px; vertical-align:1px; }
        .mig-sec.is-plain .api-label { color:#5c6b80; font-weight:600; padding:4px 10px; }
        .mig-sec.is-plain .api-value { padding:0; }
        .mig-json .flag { margin-left:6px; }
        .flag.warn { background:#fde8b4; color:#7a4a00; }
        .flag.bad  { background:#fbd5d5; color:#8a1c1c; }
        .flag.ig   { background:#e3e9f1; color:#4b5c72; }
        /* 字段行：标签格灰底加粗 | 基线值白底 | 候选值白底 */
        .api-row.mig-f { display:grid; grid-template-columns:minmax(112px,150px) minmax(0,1fr) minmax(0,1fr);
                         gap:0; align-items:stretch; padding:0; border-top:1px solid #eef2f7; }
        .mig-f > * { min-width:0; }
        .mig-f .api-label { background:#f2f5f9; border-right:1px solid #cbd5e2; padding:6px 10px;
                            font-family:ui-monospace,SFMono-Regular,Consolas,monospace;
                            font-size:11.5px; font-weight:700; color:#1f2d3d;
                            overflow-wrap:anywhere; }
        .mig-f .api-value { background:#fff; padding:6px 10px; color:#0f172a; }
        .mig-f .api-value.cand { border-left:1px solid #cbd5e2; }
        .mig-f .api-value.same { grid-column:2 / 4; }
        .mig-f:hover .api-label { background:#e9eef6; }
        .mig-f:hover .api-value { background:#fbfdff; }
        .mv.b { color:#5b6b80; }
        .mv.c { color:#a8480a; font-weight:700; }
        .nil { color:#94a3b8; }
        .mig-f.st-IGNORED .api-value, .mig-f.st-INFO .api-value { color:#6b7c94; }
        .mig-f.st-CHANGED .api-label { background:#fbeed4; }
        .mig-f.st-CHANGED .api-value { background:#fff8ec; }
        .mig-f.st-CHANGED .api-value.cand { background:#fff1d6; box-shadow:inset 2px 0 0 #e8a33d; }
        .mig-f.st-MISSING .api-value, .mig-f.st-EXTRA .api-value { background:#fff5f5; }
        .mig-f.st-MISSING .api-label, .mig-f.st-EXTRA .api-label { background:#fdeeee; }
        .igtag { margin-left:5px; font-family:inherit; font-size:9.5px; font-weight:600;
                 color:#66768c; white-space:nowrap;
                 border:1px solid #dbe2ec; border-radius:4px; padding:0 4px; }
        .empty { font-size:11.5px; color:#66768c; font-style:italic; padding:6px 10px; }
        .absent { font-size:11.5px; color:#a01c1c; background:#fdeeee; border:1px solid #f6d8d8;
                  border-radius:7px; padding:5px 9px; margin-bottom:8px; }

        /* 头分区：整块按 JSON 对象左右对看，不再一个头一行 */
        .api-row.mig-json { display:grid; grid-template-columns:minmax(112px,150px) minmax(0,1fr) minmax(0,1fr);
                            gap:0; padding:0; border-top:1px solid #eef2f7; align-items:stretch; }
        .mig-json > * { min-width:0; }
        .mig-json .api-label { background:#f2f5f9; border-right:1px solid #cbd5e2; padding:5px 10px;
                               font-size:11px; font-weight:700; color:#1f2d3d; }
        .mig-json .api-label .slabel { display:block; }
        .mig-json .api-label .sub { display:flex; align-items:center; gap:5px; margin-top:3px; white-space:nowrap; }
        .mig-json .api-label .cnt { font-size:10px; font-weight:700; color:#a8480a; letter-spacing:.1px; }
        .mig-json .api-label .cnt.ig { color:#5c6b80; font-weight:600; }
        .mig-json .api-value { background:#fff; padding:0; }
        .mig-json .api-value.cand { border-left:1px solid #cbd5e2; }
        .mig-json pre { margin:0; padding:5px 0; max-height:340px; overflow:auto;
                        font:10.5px/1.6 ui-monospace,SFMono-Regular,Consolas,monospace; color:#0f172a; }
        .mig-json .jl { padding:0 10px; white-space:pre-wrap; overflow-wrap:anywhere; text-indent:-8px; padding-left:18px; }
        .mig-json .jl.c { background:#fff1d6; box-shadow:inset 2px 0 0 #e8a33d; }
        .mig-json .jl.d { background:#fdeeee; box-shadow:inset 2px 0 0 #d98b8b; }
        .mig-json .jl.i { color:#6b7c94; }

        details.raw { border-top:1px dashed #e4e9f1; }
        details.raw > summary { cursor:pointer; font-size:11px; color:#66768c; padding:6px 10px; }
        details.raw > summary:hover { color:var(--primary); }
        details.raw[open] > summary { border-bottom:1px solid #eef2f7; }
        .raw-cols { display:grid; grid-template-columns:1fr 1fr; gap:10px; padding:8px 10px 10px; }
        .raw-h { font-size:9.5px; color:#9aa7b8; margin-bottom:3px; }
        .raw-cols pre { margin:0; padding:8px 10px; max-height:220px; overflow:auto; background:#f8fafc;
                        border:1px solid var(--border); border-radius:6px;
                        font:11px/1.6 ui-monospace,SFMono-Regular,Consolas,monospace;
                        white-space:pre-wrap; overflow-wrap:anywhere; }

        @media (max-width:1100px) {
            .kpis { grid-template-columns:repeat(3,minmax(0,1fr)); }
            .kpi:nth-child(4) { border-left:0; }
            .kpi:nth-child(n+4) { border-top:1px solid var(--border); }
            .rounds, .raw-cols { grid-template-columns:1fr; }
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

<#-- 一行一个字段：标签格灰底 | 基线值 | 候选值；两列数据之间始终有竖线 -->
<#macro fieldrows rows>
  <#list rows as r>
    <div class="api-row mig-f st-${r.state?html}">
      <span class="api-label">${r.name?html}<#if r.state == "IGNORED"><span class="igtag">ignored</span></#if></span>
      <span class="api-value"><#if r.base?has_content>${r.base?html}<#else><span class="nil">—</span></#if></span>
      <span class="api-value cand"><#if r.state != "SAME"><#if r.cand?has_content>${r.cand?html}<#else><span class="nil">—</span></#if></#if></span>
    </div>
  </#list>
</#macro>

<#macro jsonpre lines>
    <pre><#list lines as ln><div class="jl ${ln.cls}">${ln.text?html}</div></#list></pre>
  </#macro>

<#macro sechead s>
    <span class="api-label"><span class="slabel">${s.title}</span><#if (s.changedRows gt 0) || (s.ignoredRows gt 0) || s.changed><span class="sub"><#if (s.changedRows gt 0)><span class="cnt">${s.changedRows?c}</span></#if><#if (s.ignoredRows gt 0)><span class="cnt ig">${s.ignoredRows?c}ig</span></#if><#if s.changed><span class="flag warn">diff</span></#if></span></#if></span>
  </#macro>

<#macro section s>
  <#if s.kind == "body" && s.json>
    <#-- JSON 正文与头一样整块左右对看：标签格放分区名与变更计数，两列各一份 JSON -->
    <div class="api-row mig-json${s.changed?then(' is-changed','')}">
      <@sechead s=s/>
      <span class="api-value"><@jsonpre lines=s.baseLines/></span>
      <span class="api-value cand"><@jsonpre lines=s.candLines/></span>
    </div>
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
  <#elseif s.kind == "body">
      <div class="api-row mig-sec${(!s.changed && (s.ignoredRows == 0))?then(' is-plain','')}"><span class="api-label">${s.title}</span><span class="api-value"><#if (s.changedRows gt 0)><span class="cnt">${s.changedRows?c} changed</span></#if><#if s.changed><span class="flag bad">diff</span></#if></span><span class="api-value cand"></span></div>
      <div class="empty">non-JSON payload — value compared as raw text</div>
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
  <#elseif s.kind == "json">
    <#-- 头整块按 JSON 对象左右对看：名字长短不一，拆成逐行两列根本对不齐 -->
    <div class="api-row mig-json${s.changed?then(' is-changed','')}">
      <@sechead s=s/>
      <span class="api-value"><@jsonpre lines=s.baseLines/></span>
      <span class="api-value cand"><@jsonpre lines=s.candLines/></span>
    </div>
  <#elseif s.rows?has_content>
    <div class="api-row mig-sec"><span class="api-label">${s.title}</span><span class="api-value"><#if (s.changedRows gt 0)><span class="cnt">${s.changedRows?c}</span><#elseif (s.ignoredRows gt 0)><span class="cnt">${s.ignoredRows?c}ig</span></#if><#if s.changed><span class="flag warn">diff</span></#if></span><span class="api-value cand"></span></div>
    <@fieldrows rows=s.rows/>
  <#elseif s.always>
    <div class="api-row mig-sec is-empty"><span class="api-label">${s.title}</span><span class="api-value"><span class="cnt">${s.emptyText?html}</span></span><span class="api-value cand"></span></div>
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
                <span class="name">Uncased API calls</span>
                <span class="id">no scenario / test case bound to this round</span>
              <#else>
                <span class="name">${c.caseName?html}</span>
                <#if c.showCaseId>
                  <span class="id">${c.caseId?html}<#if c.feature?has_content> · ${c.feature?html}</#if></span>
                <#elseif c.feature?has_content>
                  <span class="id">${c.feature?html}</span>
                </#if>
                <#-- 用例自身的执行状态：与比对区的 verdict 无关，明确标成 test 以免混读 -->
                <#if c.status?has_content><span class="cstatus">test · <b class="s-${c.status?html}">${c.status?html}</b></span></#if>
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
      <span class="aside">click a row for the field-by-field breakdown · each field: baseline (left) | candidate (right)</span></h3>
    <div class="verdict-note">verdict compares the two rounds only — whether the test case itself passed is shown as <span class="cstatus-demo">test · PASSED / FAILED</span> in the run details above. The two are independent.</div>
    <#if ignoredPaths?has_content>
      <div class="caliber">
        <span class="caliber-k">ignored paths</span>
        <#list ignoredPaths as p><code>${p?html}</code></#list>
        <span class="caliber-n">${summary.ignoredFields?c} field difference(s) excluded from the verdict</span>
      </div>
    </#if>
    <div class="tbl-scroll">
    <table class="cmp-tbl" id="apiTbl">
      <thead>
        <tr>
          <th>request · baseline → candidate</th>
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
        <#list apiGroups as g>
        <tr class="mig-case" data-case="${g.caseId?html}">
          <td colspan="2">
            <span class="cname">${g.caseName?html}</span>
            <span class="cmeta">${g.count?c} API${(g.count == 1)?then('','s')}</span>
          </td>
        </tr>
        <#list g.apis as api>
        <tr class="mig-row" data-verdict="${api.verdict?html}" data-key="${api.stableKey?html}">
          <td class="rowmain" title="${api.stableKey?html}">
            <div class="r1">
              <span class="mth">${api.method?html}</span>
              <span class="path">${api.basePath?html}${api.endpoint?html}</span>
              <#if (api.occurrenceIndex gt 0)><span class="dim" style="font-size:10.5px">#${api.occurrenceIndex?c}</span></#if>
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
              <span class="vmeta"><span class="<#if api.delta?starts_with('+')>d-pos<#elseif api.delta?starts_with('-')>d-neg<#else>d-zero</#if>">${api.delta?html}</span> · ${api.diffCount?c} diff${(api.diffCount == 1)?then('','s')}<#if (api.ignoredCount gt 0)> · ${api.ignoredCount?c} ignored</#if></span>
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
              <div class="mig-card api-card">
              <div class="api-row mig-cols">
                <span>field</span>
                <span>baseline · ${detail.baseline.runId?html}</span>
                <span class="cand">candidate · ${detail.candidate.runId?html}</span>
              </div>
              <#list api.requestSections as s><@section s=s/></#list>
              <#list api.responseSections as s><@section s=s/></#list>
            </div>

            <#if api.diffs?has_content>
                <details class="raw" style="margin-top:8px;border:1px solid var(--border);border-radius:8px;background:var(--surface)">
                  <summary>all field differences (${api.diffCount?c}<#if (api.ignoredCount gt 0)>, ${api.ignoredCount?c} ignored</#if>)</summary>
                  <div class="tbl-scroll">
                  <table class="facts-tbl" style="margin-top:6px;min-width:640px">
                    <thead><tr><th>Path</th><th>Type</th><th style="width:64px">Level</th><th>baseline</th><th>candidate</th></tr></thead>
                    <tbody>
                    <#list api.diffs as d>
                      <tr>
                        <td class="mono" style="font-size:11px">${d.path?html}</td>
                        <td class="dim">${d.type?html}</td>
                        <td><span class="flag <#if d.level == 'ERROR'>bad<#elseif d.level == 'IGNORE'>ig<#else>warn</#if>">${d.level?html}</span></td>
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
  var caseRows = Array.prototype.slice.call(document.querySelectorAll('#apiTbl tr.mig-case'));
  var sel = document.getElementById('fltVerdict');
  var count = document.getElementById('fltCount');
  var reset = document.getElementById('fltReset');
  var total = apiRows.length;

  // 每个 case 组头管到下一个组头之前的所有行：过滤后组内一行不剩就先把组头藏掉，
  // 否则筛选后会出现"空的 case 标题带"。
  function caseBlocks() {
    var blocks = caseRows.map(function (h) { return { head: h, rows: [] }; });
    caseRows.forEach(function (h) {
      h.style.display = '';
    });
    var cursor = -1;
    // 只用「直接子行」：明细里还嵌着 facts 表（th/td/tr），后代选择器会把它们的行也算进来。
    Array.prototype.slice.call(document.querySelectorAll('#apiTbl > tbody > tr')).forEach(function (tr) {
      if (tr === caseRows[cursor + 1]) { cursor++; return; }
      if (cursor >= 0 && blocks[cursor]) { blocks[cursor].rows.push(tr); }
    });
    return blocks;
  }

  function hideEmptyCases() {
    caseBlocks().forEach(function (b) {
      if (!b.rows.length) { return; }
      var anyShown = b.rows.some(function (tr) { return tr.style.display !== 'none'; });
      b.head.style.display = anyShown ? '' : 'none';
    });
  }

  function apply() {
    var v = sel.value, shown = 0;
    apiRows.forEach(function (r, i) {
      var ok = (v === 'all' || r.getAttribute('data-verdict') === v);
      r.style.display = ok ? '' : 'none';
      var d = detRows[i];
      if (d) { d.style.display = (ok && d.classList.contains('is-open')) ? '' : 'none'; }
      if (ok) { shown++; }
    });
    hideEmptyCases();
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