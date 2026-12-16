<#--
  API migration comparison report —— 与 index.ftl / feature.ftl 共用同一套模板栈：
  链接 assets/report-v2.css（StaticAssets 拷到输出目录），复用 .topbar / .card / .badge 与主题变量，
  页面级 <style> 只做迁移报告自己的排版（密度、对照栅格、状态配色），不另起色板。

  页面只讲一条主线（此前同一批接口在 run detail 与比对表里各画一遍，读三遍才拼得上）：

    结论（verdict + 4 个计数）
      → 两轮事实（一条横带：runId / host / 时长 / 记录 / 时间窗）
        → case 卡片（一条用例一张：case 名、两轮 test 状态、组内接口逐条对照）
          → 点开一条 = 逐字段左右对照（JSON 整块左右对看、变更行染色）

  排版硬约束：
    1) 单条接口是两行文本块，不是五列表格——报告常在 700px 宽的侧栏里看，固定列宽必然挤成乱码；
    2) 明细按「标签 | baseline | candidate」3 列栅格，窄视口也不会把 candidate 挤丢；
    3) 颜色只表达状态：变更=琥珀、缺失/新增=红、正常=灰，不拿颜色做装饰；verdict 与用例自身的
       test 状态各用各的措辞，绝不共用一枚徽标；
    4) 同一事实只出现一次：URL / 起跑时刻收进明细，接口块只留"变了没有"和"快慢"。

  数据模型（见 MigrationHtmlRenderer.model，报告 schema 3.0）：
    summary：{totalApis, equal, withError, withWarnOnly, inconclusive, verdict}
    detail.{baseline,candidate}：{runId, role, host, startedAt, finishedAt, duration, records,
        caseCount, caseSource, apiCount, apiWall, slowestMs}
    apiGroups[]：{caseId, caseName, count, blocking, warn,
        baseFound, baseStatus, baseDuration, baseStartedAt, baseHost, baseRunId,
        candFound, candStatus, candDuration, candStartedAt, candHost, candRunId,
        apis[]{stableKey, method, basePath, endpoint, occurrenceIndex, verdict, diffCount,
               ignoredCount, baseCode, candCode, baseElapsed, candElapsed, baseBytes, candBytes,
               delta, baseUrl, candUrl, baseStartedAt, candStartedAt, hasBaseline, hasCandidate,
               requestSections[], responseSections[], diffs[]}}
    section：{key, title, kind, group, rows[], changedRows, changed, always, emptyText,
              baseText, candText, json, empty, baseLines[], candLines[]}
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
        /* ── 骨架：1160 上限；侧栏里缩到 700 也不会换行换到读不下去 ─────────────── */
        .wrap { max-width:1160px; margin:0 auto 48px; padding:0 20px; }
        .card { padding:14px 16px; margin-bottom:12px; border-radius:10px;
                box-shadow:0 1px 2px rgba(15,23,42,.05); }

        /* ── 顶栏 ─────────────────────────────────────────────────────────────── */
        .topbar { padding:12px 20px; }
        .topbar-side { font-size:11.5px; opacity:.9; }
        .topbar-title { font-size:16px; letter-spacing:.01em; }
        .topbar-ver { font-size:11.5px; line-height:1.5; font-variant-numeric:tabular-nums; }

        /* ── 结论：一条横带。verdict 只着色在文字与左侧细条上，不做大色块 ─────── */
        .hero { display:flex; flex-wrap:wrap; align-items:stretch; background:var(--surface);
                border:1px solid var(--border); border-radius:10px; overflow:hidden;
                box-shadow:0 1px 2px rgba(15,23,42,.05); margin-bottom:12px; }
        .hero-v { flex:0 1 236px; padding:12px 16px; border-right:1px solid var(--border);
                  box-shadow:inset 3px 0 0 #cbd5e2; }
        .hero-v.hv-EQUAL { box-shadow:inset 3px 0 0 var(--success); }
        .hero-v.hv-PASS_WITH_WARN { box-shadow:inset 3px 0 0 var(--pending); }
        .hero-v.hv-FAIL { box-shadow:inset 3px 0 0 var(--failure); }
        .hero-v.hv-INCONCLUSIVE { box-shadow:inset 3px 0 0 var(--compromised); }
        .hero-v .label { font-size:9.5px; letter-spacing:.08em; text-transform:uppercase; color:#94a3b8; }
        .hero-v .val { margin-top:2px; font-size:18px; font-weight:700; letter-spacing:.01em; }
        .hero-v.hv-EQUAL .val { color:#0f7b3f; }
        .hero-v.hv-PASS_WITH_WARN .val { color:#b45309; }
        .hero-v.hv-FAIL .val { color:#a01c1c; }
        .hero-v.hv-INCONCLUSIVE .val { color:#8a6d1f; }
        .hero-v .sub { margin-top:3px; font-size:10.5px; color:#94a3b8; font-variant-numeric:tabular-nums; }
        .hero-stats { flex:1 1 420px; display:flex; flex-wrap:wrap; }
        .hstat { flex:1 1 104px; padding:10px 14px; border-left:1px solid var(--border); }
        .hstat .label { font-size:9.5px; letter-spacing:.07em; text-transform:uppercase; color:#94a3b8; }
        .hstat .num { font-size:17px; font-weight:700; line-height:1.45; font-variant-numeric:tabular-nums; }
        .hstat .pct { font-size:10px; color:#94a3b8; line-height:1.4; }
        .n-bad { color:var(--failure); } .n-warn { color:#b45309; }
        .n-good { color:var(--success); } .n-idle { color:#94a3b8; }

        /* ── 两轮事实：每条 run 一行文字，窄了就上下叠 ─────────────────────────── */
        .runs { display:flex; flex-wrap:wrap; background:var(--surface); border:1px solid var(--border);
                border-radius:10px; box-shadow:0 1px 2px rgba(15,23,42,.05); margin-bottom:16px; }
        .run { flex:1 1 320px; padding:9px 14px; display:flex; align-items:center;
               gap:8px; flex-wrap:wrap; min-width:0; }
        .run + .run { border-left:1px solid var(--border); }
        .run .badge { font-size:9.5px; padding:2px 7px; letter-spacing:.05em; }
        .run .rid { font:11.5px ui-monospace,Consolas,monospace; font-weight:600; color:#0f172a; }
        .run .facts { font-size:10.5px; color:#64748b; font-variant-numeric:tabular-nums; }
        .run .host { font:10.5px ui-monospace,Consolas,monospace; color:#64748b; background:#f1f5f9;
                     border-radius:5px; padding:1px 6px; max-width:100%; overflow:hidden;
                     text-overflow:ellipsis; white-space:nowrap; }
        .badge.role-baseline  { background:#eef2ff; color:#3730a3; }
        .badge.role-candidate { background:#ecfdf5; color:#065f46; }
        .note { margin:6px 0 14px; font-size:11px; color:var(--text-2); }

        /* ── 措辞与配色：verdict 是比对结论，test status 是用例跑没跑过 ─────────── */
        .badge { font-size:9.5px; padding:2px 8px; letter-spacing:.03em; }
        /* 列表里一屏十几枚 verdict，实心胶囊太吵：改成淡底 + 细描边 + 深字 */
        .v-EQUAL { background:#eaf7ef; color:#0f7b3f; box-shadow:inset 0 0 0 1px #c2e6d1; }
        .v-PASS_WITH_WARN { background:#fff5e6; color:#a8480a; box-shadow:inset 0 0 0 1px #f0d6a8; }
        .v-FAIL { background:#fdeeee; color:#a01c1c; box-shadow:inset 0 0 0 1px #f0c9c9; }
        .v-INCONCLUSIVE { background:#fdf6e3; color:#8a6d1f; box-shadow:inset 0 0 0 1px #ecdcb0; }
        .cstatus { font-size:10.5px; color:#8b9aad; white-space:nowrap; }
        .cstatus b { font-weight:700; }
        .cstatus b.s-PASSED { color:#1c7a4a; }
        .cstatus b.s-FAILED, .cstatus b.s-BROKEN { color:#a01c1c; }
        .cstatus b.s-SKIPPED, .cstatus b.s-UNKNOWN { color:#5c6b80; }
        .sig { font:10.5px ui-monospace,Consolas,monospace; color:#94a3b8; }

        /* ── 工具条：分区名 + 过滤，一行；窄了自动换行 ─────────────────────────── */
        .sec { display:flex; align-items:center; gap:8px; flex-wrap:wrap; margin:0 0 10px; }
        .sec h2 { font-size:13px; font-weight:700; color:#0f172a; margin:0; }
        .sec .aside { font-size:11px; color:#94a3b8; }
        .sec .spacer { margin-left:auto; }
        .sec select { padding:4px 8px; font-size:11px; border:1px solid var(--border);
                      border-radius:6px; font-family:inherit; background:#fff; color:#334155; }
        .flt-count { font-size:10.5px; color:var(--text-2); font-variant-numeric:tabular-nums; }
        .flt-reset { padding:4px 10px; font-size:10.5px; font-weight:600; font-family:inherit;
                     color:var(--text-2); background:#fff; border:1px solid var(--border);
                     border-radius:6px; cursor:pointer; }
        .flt-reset:hover { color:var(--primary); border-color:var(--primary); background:#eff6ff; }
        .caliber { display:flex; flex-wrap:wrap; align-items:center; gap:6px; margin:0 0 10px;
                   padding:6px 9px; background:#f8fafd; border:1px solid #e8eef7; border-radius:8px; }
        .caliber-k { font-size:9.5px; letter-spacing:.07em; text-transform:uppercase; color:#94a3b8; }
        .caliber code { font:10.5px ui-monospace,Consolas,monospace; color:#475569; background:#fff;
                        border:1px solid #e3ecf9; border-radius:5px; padding:0 5px; }
        .caliber-n { margin-left:auto; font-size:10.5px; color:#a8b4c6; }

        /* ── case 卡：一条用例一张；有阻塞差异时整卡描边变暖红，别无他用 ───────── */
        .case { background:var(--surface); border:1px solid #e3e8ef; border-radius:10px;
                margin-bottom:12px; overflow:hidden; box-shadow:0 1px 2px rgba(15,23,42,.04); }
        .case.has-bad { border-color:#eccfcf; }
        .case-hd { display:flex; align-items:baseline; gap:8px; flex-wrap:wrap;
                   padding:9px 14px 8px; border-bottom:1px solid #e9edf4; background:#fcfdfe; }
        .case-hd .cname { font-size:12.5px; font-weight:700; color:#0f172a; overflow-wrap:anywhere; }
        .case-hd .cmeta { font-size:10.5px; color:#94a3b8; font-variant-numeric:tabular-nums; }
        .case-hd .cstats { margin-left:auto; display:flex; align-items:center; gap:10px;
                           font-size:10.5px; color:#94a3b8; font-variant-numeric:tabular-nums; }
        .cstats .st-bad { color:#a01c1c; font-weight:700; }
        .cstats .st-warn { color:#a8480a; font-weight:700; }
        .case-runs { display:flex; flex-wrap:wrap; gap:4px 18px; padding:6px 14px;
                     background:#fbfcfe; border-bottom:1px solid #eef2f7;
                     font-size:10.5px; color:#64748b; font-variant-numeric:tabular-nums; }
        .case-runs > span { display:inline-flex; align-items:center; gap:6px; }
        .case-runs .rid { font:10.5px ui-monospace,Consolas,monospace; color:#8b9aad; }
        .case-runs .host { font:10.5px ui-monospace,Consolas,monospace; color:#94a3b8;
                           overflow-wrap:anywhere; }

        /* ── 接口块：第一行 方法+路径+verdict，第二行 两轮事实 + Δ，块本身不换列 ─── */
        .api { display:grid; grid-template-columns:minmax(0,1fr) auto; gap:2px 12px;
               padding:8px 14px; border-bottom:1px solid #f1f5f9; cursor:pointer; }
        .api:hover { background:#f6faff; }
        .api.is-open { background:#f2f7ff; border-bottom-color:#e3e8ef; }
        .api.r-FAIL { box-shadow:inset 3px 0 0 var(--failure); }
        .api.r-INCONCLUSIVE { box-shadow:inset 3px 0 0 var(--compromised); }
        .api.r-PASS_WITH_WARN { box-shadow:inset 3px 0 0 #eccb92; }
        .api .l1 { display:flex; align-items:baseline; gap:8px; min-width:0; }
        .api .mth { flex:none; font:10.5px ui-monospace,Consolas,monospace; font-weight:700;
                    color:var(--primary); min-width:36px; }
        .api .path { font:11.5px ui-monospace,Consolas,monospace; font-weight:600; color:#0f172a;
                     overflow-wrap:anywhere; }
        .api .occ { flex:none; font-size:10px; color:#94a3b8; }
        .api .l2 { grid-column:1; display:flex; align-items:center; gap:6px; flex-wrap:wrap;
                   font-size:10.5px; color:#64748b; font-variant-numeric:tabular-nums; }
        .api .tag { font-size:9.5px; letter-spacing:.04em; text-transform:uppercase; color:#9aa7b8; }
        .api .arw { color:#c3ccd8; }
        .api .sep { color:#cbd5e2; }
        .api .v { grid-column:2; grid-row:1 / span 2; align-self:center;
                  display:flex; flex-direction:column; align-items:flex-end; gap:3px; }
        .api .v .badge { min-width:94px; text-align:center; }
        .api .v .diffs { font-size:10px; color:#94a3b8; font-variant-numeric:tabular-nums;
                         white-space:nowrap; }
        .api .v .diffs b { color:#a8480a; font-weight:700; }
        .delta { font-weight:700; }
        .d-pos { color:#b45309; } .d-neg { color:#0f7b3f; } .d-zero { color:#94a3b8; }
        /* 4xx / 5xx 只当"观测值"：迁移场景里 401 / 500 往往就是用例的期望结果，不按失败染色 */
        .code { font:10px ui-monospace,Consolas,monospace; font-weight:700; padding:1px 6px;
                border-radius:999px; background:#eef2f7; color:#334155; }

        /* ── 明细：标签 | baseline | candidate 三列栅格，列线贯通到底 ───────────── */
        .det { display:none; padding:12px 14px 14px; background:#fff; border-bottom:1px solid #e3e8ef; }
        .det.is-open { display:block; }
        .mig-card { border:1px solid #e0e7f0; border-radius:9px; overflow:hidden; }
        .api-row { display:grid; grid-template-columns:minmax(112px,152px) minmax(0,1fr) minmax(0,1fr);
                   gap:0; }
        .mig-cols { background:#eef2f6; border-bottom:1px solid #dbe3ec; }
        .mig-cols > span { padding:5px 10px; font-size:9.5px; font-weight:700; letter-spacing:.06em;
                           text-transform:uppercase; color:#5c6b80; }
        .mig-cols > span.cand { border-left:1px solid #d3dbe6; }
        .mig-f { border-top:1px solid #eef2f7; align-items:stretch; }
        .mig-f > * { min-width:0; }
        .mig-f .api-label { background:#f2f5f9; border-right:1px solid #cbd5e2; padding:6px 10px;
                            font:11.5px ui-monospace,Consolas,monospace; font-weight:700; color:#1f2d3d;
                            overflow-wrap:anywhere; }
        .mig-f .api-value { background:#fff; padding:6px 10px; color:#0f172a;
                            font:11.5px/1.55 ui-monospace,Consolas,monospace; overflow-wrap:anywhere; }
        .mig-f .api-value.cand { border-left:1px solid #cbd5e2; }
        .mig-f .api-value.same { grid-column:2 / 4; }
        .api-row > .api-value.same { grid-column:2 / 4; }
        .mig-f:hover .api-label { background:#e9eef6; }
        .mig-f:hover .api-value { background:#fbfdff; }
        .mig-f.st-CHANGED .api-label { background:#fbeed4; }
        .mig-f.st-CHANGED .api-value { background:#fffaf0; }
        .mig-f.st-CHANGED .api-value.cand { background:#fff4e0; box-shadow:inset 2px 0 0 #e8a33d; }
        .mig-f.st-MISSING .api-value, .mig-f.st-EXTRA .api-value { background:#fff5f5; }
        .mig-f.st-MISSING .api-label, .mig-f.st-EXTRA .api-label { background:#fdeeee; }
        .mig-f.st-IGNORED .api-value, .mig-f.st-INFO .api-value { color:#6b7c94; }
        .mv.b { color:#5b6b80; } .mv.c { color:#a8480a; font-weight:700; }
        .nil { color:#94a3b8; }
        .igtag { margin-left:5px; font-family:inherit; font-size:9.5px; font-weight:600; color:#66768c;
                 white-space:nowrap; border:1px solid #dbe2ec; border-radius:4px; padding:0 4px; }
        /* 分区行 / JSON 块：标签格写分区名与变更计数，两值格整块左右对看 */
        .mig-sec { background:#fff; border-top:1px solid #e3e8ef; font-size:11px; }
        .mig-band .api-label { grid-column:1 / 4; border-right:0;
                               font-family:inherit; font-size:10px; letter-spacing:.05em;
                               text-transform:uppercase; color:#5c6b80; }
        .mig-sec.is-plain .api-label { color:#5c6b80; font-weight:600; }
        .mig-sec .api-label, .mig-json .api-label { background:#f2f5f9; border-right:1px solid #cbd5e2;
                            padding:6px 10px; color:#1f2d3d; font-weight:700; }
        .mig-sec .api-value, .mig-json .api-value { background:#fbfcfe; padding:6px 10px; }
        .mig-sec .api-value.cand, .mig-json .api-value.cand { background:#fff;
                            border-left:1px solid #cbd5e2; }
        .mig-json .api-value { padding:0; }
        .mig-json .api-label .slabel { display:block; }
        .mig-json .api-label .sub { display:flex; align-items:center; gap:5px; margin-top:3px; white-space:nowrap; }
        .cnt { font-size:10px; font-weight:700; color:#a8480a; }
        .cnt.ig { color:#5c6b80; font-weight:600; }
        .flag { font-size:9.5px; font-weight:700; letter-spacing:0; padding:0 6px; border-radius:999px; }
        .flag.warn { background:#fbe6bb; color:#7a4a00; }
        .flag.bad  { background:#fbd5d5; color:#8a1c1c; }
        .flag.ig   { background:#e3e9f1; color:#4b5c72; }
        .mig-json pre { margin:0; padding:5px 0; max-height:340px; overflow:auto;
                        font:10.5px/1.62 ui-monospace,Consolas,monospace; color:#0f172a; }
        .mig-json .jl { padding:0 10px 0 18px; white-space:pre-wrap; overflow-wrap:anywhere;
                        text-indent:-8px; }
        .mig-json .jl.c { background:#fff4e0; box-shadow:inset 2px 0 0 #e8a33d; }
        .mig-json .jl.d { background:#fdeeee; box-shadow:inset 2px 0 0 #d98b8b; }
        .mig-json .jl.i { color:#6b7c94; }
        .empty { font-size:11.5px; color:#66768c; font-style:italic; padding:6px 10px; }
        .absent { font-size:11.5px; color:#8a1c1c; background:#fdeeee; border:1px solid #f0cccc;
                  border-radius:7px; padding:5px 9px; margin-bottom:8px; }

        /* 明细里的执行事实：URL 与起跑时刻只有展开时才看得到 */
        .det-facts { display:grid; grid-template-columns:86px minmax(0,1fr) minmax(0,1fr);
                     margin-top:8px; border:1px solid #e8eef7; border-radius:8px; overflow:hidden;
                     background:#fcfdff; }
        .det-facts > div { padding:6px 10px; font-size:10.5px; color:#64748b; min-width:0;
                           overflow-wrap:anywhere; }
        .det-facts > div + div { border-left:1px solid #eef2f7; }
        .det-facts > div.k { color:#94a3b8; font-weight:700; letter-spacing:.05em;
                             text-transform:uppercase; font-size:9.5px; border-left:0; }
        .det-facts .url { font:10.5px ui-monospace,Consolas,monospace; color:#475569; }

        details.raw { border-top:1px dashed #e4e9f1; }
        details.raw > summary { cursor:pointer; font-size:11px; color:#66768c; padding:6px 10px; }
        details.raw > summary:hover { color:var(--primary); }
        details.raw[open] > summary { border-bottom:1px solid #eef2f7; }
        .raw-cols { display:grid; grid-template-columns:1fr 1fr; gap:10px; padding:8px 10px 10px; }
        .raw-h { font-size:9.5px; color:#9aa7b8; margin-bottom:3px; }
        .raw-cols pre { margin:0; padding:8px 10px; max-height:220px; overflow:auto; background:#f8fafc;
                        border:1px solid var(--border); border-radius:6px;
                        font:11px/1.6 ui-monospace,Consolas,monospace; white-space:pre-wrap;
                        overflow-wrap:anywhere; }
        details.diffs { margin-top:8px; border:1px solid #e8eef7; border-radius:8px; background:#fcfdff; }
        details.diffs > summary { cursor:pointer; font-size:11px; color:#66768c; padding:6px 10px; }
        details.diffs table { width:100%; border-collapse:collapse; table-layout:fixed; }
        details.diffs th:first-child, details.diffs td:first-child { width:32%; }
        details.diffs th:nth-child(2), details.diffs td:nth-child(2) { width:18%; }
        details.diffs th:nth-child(3), details.diffs td:nth-child(3) { width:11%; }
        details.diffs th:nth-child(4), details.diffs td:nth-child(4),
        details.diffs th:nth-child(5), details.diffs td:nth-child(5) { width:19.5%; }
        details.diffs th { font-size:9.5px; letter-spacing:.06em; text-transform:uppercase;
                           color:#94a3b8; text-align:left; padding:5px 10px;
                           border-bottom:1px solid #eef2f7; white-space:nowrap; }
        details.diffs td { font-size:10.5px; padding:5px 10px; border-bottom:1px solid #f4f7fb;
                           font-family:ui-monospace,Consolas,monospace; overflow-wrap:anywhere; }
        details.diffs td.t { font-family:inherit; color:#8b9aad; white-space:nowrap; }

        @media (max-width:720px) {
            .wrap { padding:0 12px; }
            .hero-v { flex:1 1 100%; border-right:0; border-bottom:1px solid var(--border); }
            .run + .run { border-left:0; border-top:1px solid var(--border); }
            .raw-cols { grid-template-columns:1fr; }
        }
        @media (max-width:560px) {
            .det-facts { grid-template-columns:1fr; }
            .det-facts > div + div { border-left:0; border-top:1px solid #eef2f7; }
        }
    </style>
</head>
<body>

<#-- 明细宏：定义放在使用处之前，避免依赖 FreeMarker 的顶层宏收集顺序 -->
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
    <div class="api-row mig-sec${(!s.changed && (s.ignoredRows == 0))?then(' is-plain','')}">
      <span class="api-label">${s.title}</span>
      <span class="api-value same"><#if (s.changedRows gt 0)><span class="cnt">${s.changedRows?c}</span></#if><#if s.changed><span class="flag warn">diff</span></#if><span class="empty" style="padding:0">non-JSON payload — compared as raw text</span></span>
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
  <#elseif s.kind == "json">
    <#-- 头整块按 JSON 对象左右对看：名字长短不一，拆成逐行两列根本对不齐 -->
    <div class="api-row mig-json${s.changed?then(' is-changed','')}">
      <@sechead s=s/>
      <span class="api-value"><@jsonpre lines=s.baseLines/></span>
      <span class="api-value cand"><@jsonpre lines=s.candLines/></span>
    </div>
  <#elseif s.rows?has_content>
    <#if (s.changedRows == 0) && (s.ignoredRows == 0) && !s.changed>
      <#-- 没有差异的分区只当分组带：把名字铺满整行，不留两格空白 -->
      <div class="api-row mig-band">
        <span class="api-label">${s.title}</span>
      </div>
    <#else>
      <div class="api-row mig-sec">
        <span class="api-label">${s.title}</span>
        <span class="api-value"><#if (s.changedRows gt 0)><span class="cnt">${s.changedRows?c}</span><#elseif (s.ignoredRows gt 0)><span class="cnt ig">${s.ignoredRows?c}ig</span></#if><#if s.changed><span class="flag warn">diff</span></#if></span>
        <span class="api-value cand"></span>
      </div>
    </#if>
    <@fieldrows rows=s.rows/>
  <#elseif s.always>
    <div class="api-row mig-sec is-empty">
      <span class="api-label">${s.title}</span>
      <span class="api-value"><span class="cnt">${s.emptyText?html}</span></span>
      <span class="api-value cand"></span>
    </div>
  </#if>
</#macro>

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

<div class="wrap">

  <#-- 结论：verdict 只在此处出现一次，右侧四个计数用发丝线隔开 -->
  <div class="hero">
    <div class="hero-v hv-${summary.verdict?html}">
      <div class="label">Verdict</div>
      <div class="val">${summary.verdict?html}</div>
      <div class="sub">${summary.totalApis?c} APIs · capture errors ${captureError?c} · ${keyMode?html}</div>
    </div>
    <div class="hero-stats">
      <div class="hstat">
        <div class="label">Blocking</div>
        <div class="num <#if (summary.withError gt 0)>n-bad<#else>n-idle</#if>">${summary.withError?c}</div>
        <div class="pct">field / status / shape</div>
      </div>
      <div class="hstat">
        <div class="label">Volatile</div>
        <div class="num <#if (summary.withWarnOnly gt 0)>n-warn<#else>n-idle</#if>">${summary.withWarnOnly?c}</div>
        <div class="pct">environment fields moved</div>
      </div>
      <div class="hstat">
        <div class="label">Equal</div>
        <div class="num n-good">${summary.equal?c}</div>
        <div class="pct">no field difference</div>
      </div>
      <div class="hstat">
        <div class="label">Inconclusive</div>
        <div class="num <#if (summary.inconclusive gt 0)>n-warn<#else>n-idle</#if>">${summary.inconclusive?c}</div>
        <div class="pct">evidence incomplete</div>
      </div>
    </div>
  </div>

  <#-- 两轮事实：这一轮跑在哪、跑多久、采了多少 -->
  <div class="runs">
    <#list ['baseline', 'candidate'] as side>
      <#assign r = detail[side]>
      <div class="run">
        <span class="badge role-${side}">${side?upper_case}</span>
        <span class="rid">${r.runId?html}</span>
        <span class="host" title="${r.host?html}">${r.host?html}</span>
        <span class="facts">${r.duration?html} · ${r.records?c} records · ${r.caseCount?c} case${(r.caseCount == 1)?then('','s')} · <#if (r.startedAt?length > 19)>${r.startedAt[11..18]}<#else>${r.startedAt?html}</#if> UTC</span>
      </div>
    </#list>
  </div>
  <#if hosts.changed>
    <p class="note">Host changed between rounds — expected on a migration; requests are compared by path, not by host.</p>
  </#if>
  <#if reasons?has_content>
    <p class="note">Inconclusive reasons: <#list reasons as r><span class="sig">${r?html}</span><#if r?has_next> · </#if></#list></p>
  </#if>

  <#-- 用例区：第一维度永远是"哪条用例"，组内才是接口 -->
  <div class="sec">
    <h2>Cases</h2>
    <span class="aside">grouped by case name · click an API for the field-by-field breakdown</span>
    <span class="spacer"></span>
    <select id="fltVerdict" aria-label="Filter by verdict">
      <option value="all">All verdicts</option>
      <option value="FAIL">FAIL only</option>
      <option value="PASS_WITH_WARN">PASS_WITH_WARN</option>
      <option value="INCONCLUSIVE">INCONCLUSIVE</option>
      <option value="EQUAL">EQUAL</option>
    </select>
    <span class="flt-count" id="fltCount">${summary.totalApis?c} / ${summary.totalApis?c}</span>
    <button type="button" class="flt-reset" id="fltReset">Reset</button>
  </div>

  <#if ignoredPaths?has_content>
    <div class="caliber">
      <span class="caliber-k">ignored paths</span>
      <#list ignoredPaths as p><code>${p?html}</code></#list>
      <span class="caliber-n">${summary.ignoredFields?c} field difference(s) excluded from the verdict</span>
    </div>
  </#if>

  <#list apiGroups as g>
    <div class="case<#if (g.blocking gt 0)> has-bad</#if>" data-case="${g.caseId?html}">
      <div class="case-hd">
        <span class="cname">${g.caseName?html}</span>
        <span class="cmeta">${g.count?c} API${(g.count == 1)?then('','s')}</span>
        <span class="cstats">
          <#if (g.blocking gt 0)><span class="st-bad">${g.blocking?c} blocking</span></#if>
          <#if (g.warn gt 0)><span class="st-warn">${g.warn?c} volatile</span></#if>
          <#if (g.blocking == 0) && (g.warn == 0)><span>no difference</span></#if>
        </span>
      </div>

      <#-- 这条用例在两轮里各自跑成什么样：状态是"测试跑没跑过"，与 verdict 分开写 -->
      <div class="case-runs">
        <span>
          <span class="badge role-baseline">BASE</span>
          <span class="rid">${g.baseRunId?html}</span>
          <#if g.baseFound>
            <span class="cstatus">test <b class="s-${g.baseStatus?html}">${g.baseStatus?html}</b></span>
            <span>${g.baseDuration?html}</span>
            <span class="host" title="${g.baseHost?html}">${g.baseHost?html}</span>
          <#else>
            <span class="cstatus">not captured in this round</span>
          </#if>
        </span>
        <span>
          <span class="badge role-candidate">CAND</span>
          <span class="rid">${g.candRunId?html}</span>
          <#if g.candFound>
            <span class="cstatus">test <b class="s-${g.candStatus?html}">${g.candStatus?html}</b></span>
            <span>${g.candDuration?html}</span>
            <span class="host" title="${g.candHost?html}">${g.candHost?html}</span>
          <#else>
            <span class="cstatus">not captured in this round</span>
          </#if>
        </span>
      </div>

      <#list g.apis as api>
        <div class="api r-${api.verdict?html}" data-verdict="${api.verdict?html}" data-key="${api.stableKey?html}">
          <div class="l1">
            <span class="mth">${api.method?html}</span>
            <span class="path">${api.basePath?html}${api.endpoint?html}</span>
            <#if (api.occurrenceIndex gt 0)><span class="occ">#${api.occurrenceIndex?c}</span></#if>
          </div>
          <div class="l2">
            <span class="tag">base</span>
            <#if api.hasBaseline>
              <span class="code">${api.baseCode?c}</span><span class="sep">·</span>${api.baseElapsed?html}<span class="sep">·</span>${api.baseBytes?c} B
            <#else>
              <span class="nil">—</span>
            </#if>
            <span class="arw">→</span>
            <span class="tag">cand</span>
            <#if api.hasCandidate>
              <span class="code">${api.candCode?c}</span><span class="sep">·</span>${api.candElapsed?html}<span class="sep">·</span>${api.candBytes?c} B
            <#else>
              <span class="nil">—</span>
            </#if>
            <span class="delta <#if api.delta?starts_with('+')>d-pos<#elseif api.delta?starts_with('-')>d-neg<#else>d-zero</#if>">${api.delta?html}</span>
          </div>
          <div class="v">
            <span class="badge v-${api.verdict?html}">${api.verdict?html}</span>
            <span class="diffs"><#if (api.diffCount gt 0)><b>${api.diffCount?c}</b><#else>0</#if> diff${(api.diffCount == 1)?then('','s')}<#if (api.ignoredCount gt 0)> · ${api.ignoredCount?c} ig</#if></span>
          </div>
        </div>

        <div class="det">
          <#if !api.hasBaseline><div class="absent">not captured in the baseline round</div></#if>
          <#if !api.hasCandidate><div class="absent">not captured in the candidate round</div></#if>
          <div class="mig-card">
            <div class="api-row mig-cols">
              <span>field</span>
              <span>baseline · ${detail.baseline.runId?html}</span>
              <span class="cand">candidate · ${detail.candidate.runId?html}</span>
            </div>
            <#list api.requestSections as s><@section s=s/></#list>
            <#list api.responseSections as s><@section s=s/></#list>
          </div>

          <#-- 执行事实只在展开时给：接口块只留"变了没有"与"快慢" -->
          <div class="det-facts">
            <div class="k">run facts</div>
            <div>
              <span class="url">${api.baseUrl?html}</span><br/>
              <span>started <#if api.baseStartedAt?has_content>${api.baseStartedAt?html}<#else>—</#if></span>
            </div>
            <div>
              <span class="url">${api.candUrl?html}</span><br/>
              <span>started <#if api.candStartedAt?has_content>${api.candStartedAt?html}<#else>—</#if></span>
            </div>
          </div>

          <#if api.diffs?has_content>
            <details class="diffs">
              <summary>all field differences (${api.diffCount?c}<#if (api.ignoredCount gt 0)>, ${api.ignoredCount?c} ignored</#if>)</summary>
              <table>
                <thead><tr><th>Path</th><th>Type</th><th>Level</th><th>baseline</th><th>candidate</th></tr></thead>
                <tbody>
                <#list api.diffs as d>
                  <tr>
                    <td>${d.path?html}</td>
                    <td class="t">${d.type?html}</td>
                    <td><span class="flag <#if d.level == 'ERROR'>bad<#elseif d.level == 'IGNORE'>ig<#else>warn</#if>">${d.level?html}</span></td>
                    <td>${d.baseline?html}</td>
                    <td>${d.candidate?html}</td>
                  </tr>
                </#list>
                </tbody>
              </table>
            </details>
          </#if>
        </div>
      </#list>
    </div>
  </#list>

  <#if !apiGroups?has_content>
    <div class="card"><p class="note" style="margin:0">No API records were compared — check both rounds' snapshots.</p></div>
  </#if>

</div>

<script>
(function () {
  var sel = document.getElementById('fltVerdict');
  var reset = document.getElementById('fltReset');
  var count = document.getElementById('fltCount');
  var cases = Array.prototype.slice.call(document.querySelectorAll('.case'));
  var total = 0;
  cases.forEach(function (c) { total += c.querySelectorAll('.api').length; });

  // 过滤只作用于接口块：一块被藏掉，它下面那块明细也一起藏；整张 case 卡一条不剩就把卡藏掉。
  function apply() {
    var v = sel.value, shown = 0;
    cases.forEach(function (card) {
      var any = false;
      Array.prototype.slice.call(card.querySelectorAll('.api')).forEach(function (api) {
        var ok = (v === 'all' || api.getAttribute('data-verdict') === v);
        api.style.display = ok ? '' : 'none';
        var det = api.nextElementSibling;
        if (det && det.classList.contains('det')) {
          det.style.display = (ok && det.classList.contains('is-open')) ? 'block' : 'none';
        }
        if (ok) { any = true; shown++; }
      });
      card.style.display = any ? '' : 'none';
    });
    count.textContent = shown + ' / ' + total;
  }

  function collapseAll() {
    Array.prototype.slice.call(document.querySelectorAll('.det')).forEach(function (d) {
      d.classList.remove('is-open');
      d.style.display = 'none';
    });
    Array.prototype.slice.call(document.querySelectorAll('.api')).forEach(function (a) {
      a.classList.remove('is-open');
    });
  }

  Array.prototype.slice.call(document.querySelectorAll('.api')).forEach(function (api) {
    api.addEventListener('click', function (e) {
      if (e.target.closest('a, button, summary')) { return; }
      var det = api.nextElementSibling;
      if (!det || !det.classList.contains('det')) { return; }
      var open = !det.classList.contains('is-open');
      det.classList.toggle('is-open', open);
      det.style.display = open ? 'block' : 'none';
      api.classList.toggle('is-open', open);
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