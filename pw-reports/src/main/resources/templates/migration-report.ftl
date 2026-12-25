<#--
  API migration report —— 与 index.ftl / feature.ftl 同一套视觉体系：
  共用 assets/report-v2.css（.topbar / .kpis / .card / .tbl / .badge / .btn），
  页面级 <style> 只补迁移报告自己的排版（更紧的表、对照栅格），不另起色板、不改主题变量。

  两种形态，同一份模板：
    ① 两轮比对（compare=true）：KPI 六格 + Two rounds + Cases 表（Case / Test / Blocking /
       Volatile / Verdict / Open），点开是 base↔cand 逐字段对照。
    ② 单轮执行（compare=false，只有一轮采到）：没有"差异"可言，报告退化成执行结果清单——
       KPI 四格 + One round + Cases 表（Case / APIs / Test / Open），点开只有一列采集事实。

  两种状态的表达必须分开（这是本页最容易读错的地方）：
    test PASSED / FAILED  —— 用例本身跑成什么样，方形小签（.chip-test），带 test 字样；
                             证据兜底推断值另带 inferred 小签，不与真实用例状态混淆；
    EQUAL / PASS_WITH_WARN / FAIL / INCONCLUSIVE —— 两轮比对结论，圆角胶囊（.badge.v-*）。

  数据模型（MigrationHtmlRenderer.model，报告 schema 3.2）：
    compare, onlySide(baseline|candidate|""), onlySideLabel, failedCases,
    metadata:{buildNumber,apiVersion,environment,suite,present} —— 溯源元数据，四项全空时 present=false 整段隐藏,
    caseResults:{baseline:{pass,fail,skip,error,unknown,total}, candidate:{...},
                 diffs:{match,mismatch,added,missing,duplicate,incompleteEvidence}},
    caseResultDiffs[]:{caseKey, baseline, candidate, category, categoryLabel,
                       baselineOccurrences, candidateOccurrences},
    summary:{totalApis, equal, withError, withWarnOnly, inconclusive, verdict},
    classGroups[]:{className, cases[->caseComparisons], worstVerdict, worstVerdictLabel,
                   blocking, volatile, ignored, equal, inconclusive, occurrences},
    caseComparisons[]:{key, className, caseTitle, caseName, worstVerdict, worstVerdictLabel,
        blocking, volatile, ignored, equal, inconclusive, occurrences, endpointNames,
        calls[]{endpoint, occurrenceIndex, verdict, verdictLabel, diffCount, delta,
                hasBaseline, hasCandidate, baseCode, candCode, baseElapsed, candElapsed, baseBytes, candBytes,
                requestSections[], responseSections[],
                items[]{status, statusLabel, endpoint, path, field, type, diffClass, policySource, baseline, candidate}},
        items[]{status, statusLabel, endpoint, path, field, type, diffClass, policySource, baseline, candidate}},
    apiGroups[]:{caseId, caseName, count, blocking, warn,
        baseFound, baseStatus, baseStatusInferred, baseDuration, baseHost, baseRunId,
        candFound, candStatus, candStatusInferred, candDuration, candHost, candRunId,
        apis[]{method, basePath, endpoint, occurrenceIndex, verdict, diffCount, ignoredCount,
               baseCode, candCode, baseElapsed, candElapsed, baseBytes, candBytes, delta,
               singleCode, singleElapsed, singleBytes, singleUrl, singleStartedAt,
               baseUrl, candUrl, baseStartedAt, candStartedAt, hasBaseline, hasCandidate,
               requestSections[], responseSections[], diffs[]}}
    section:{key, title, kind, rows[], changedRows, ignoredRows, changed, always,
             baseText, candText, json, baseLines[], candLines[]}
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
        /* ── 页面容器：报告常在 700px 宽的侧栏里看，不留 1680 那种超宽行 ────────── */
        .wrap { max-width:1180px; margin:20px auto 40px; padding:0 20px; }
        .kpis { gap:12px; margin-bottom:16px; }
        .kpis.k4 { grid-template-columns:repeat(4,minmax(0,1fr)); }
        .kpi { padding:14px 16px 12px; }
        .kpi .label { font-size:11.5px; letter-spacing:.02em; }
        .kpi .num { font-size:28px; }
        .kpi .pct { font-size:11.5px; }
        /* verdict 是词不是数字：字号降一档，靠色条与颜色表达结论 */
        .kpi .num.txt { font-size:18px; letter-spacing:.02em; }
        .kpi.kv-EQUAL { --c:var(--success); }
        .kpi.kv-PASS_WITH_WARN { --c:var(--pending); }
        .kpi.kv-FAIL { --c:var(--failure); }
        .kpi.kv-INCONCLUSIVE { --c:var(--compromised); }
        .card { padding:16px 18px; margin-bottom:14px; }
        .card h3 { margin-bottom:12px; }

        /* ── 轮次事实：左侧轮次标识，右侧一组 k/v；窄了整体上下叠 ───────────────── */
        .round { display:grid; grid-template-columns:200px minmax(0,1fr); gap:10px 18px;
                 align-items:start; padding:10px 0; }
        .round + .round { border-top:1px solid var(--border); }
        .round:first-of-type { padding-top:0; }
        .round:last-of-type { padding-bottom:0; }
        .round-hd { display:flex; align-items:center; gap:8px; min-width:0; }
        .round-hd .rid { font-family:ui-monospace,Consolas,monospace; font-size:12px; font-weight:600;
                         color:var(--text); overflow-wrap:anywhere; }
        .round-facts { display:grid; grid-template-columns:repeat(auto-fit,minmax(132px,1fr));
                       gap:8px 16px; }
        .rf { min-width:0; }
        .rf .k { display:block; font-size:9.5px; font-weight:700; letter-spacing:.05em;
                 text-transform:uppercase; color:#94a3b8; }
        .rf .v { display:block; margin-top:1px; font-size:12.5px; font-weight:600; color:var(--text);
                 font-variant-numeric:tabular-nums; overflow-wrap:anywhere; }
        /* host 串比其它三个值长：单独占一行，避免 "http://...:889 / 9" 这种断行 */
        .rf.host { grid-column:1 / -1; }
        .host-chip { display:inline-block; padding:1px 8px; border-radius:6px;
                     background:#f1f5f9; color:#475569; font-family:ui-monospace,Consolas,monospace;
                     font-size:11px; font-weight:600; white-space:nowrap; }
        .note { margin:8px 0 0; font-size:12px; color:var(--text-2); }
        .migration-meta [data-meta] { display:inline-block; margin-right:14px;
            font-family:ui-monospace,Consolas,monospace; font-size:11.5px; }
        .reason { font-family:ui-monospace,Consolas,monospace; font-size:11.5px; color:#64748b; }
        .role-tag { font-size:9.5px; font-weight:700; letter-spacing:.05em; padding:1px 7px;
                    border-radius:999px; }
        .role-tag.base { background:#eef2ff; color:#3730a3; }
        .role-tag.cand { background:#ecfdf5; color:#065f46; }

        /* ── 用例自身的 test 状态：方形小签，与圆角 verdict 胶囊刻意不同形 ─────── */
        .chip-test { display:inline-block; padding:0 6px; border-radius:4px; border:1px solid #cbd5e1;
                     background:#fff; font-size:9.5px; font-weight:700; letter-spacing:.06em;
                     line-height:16px; color:#475569; white-space:nowrap; }
        .chip-test.t-PASSED { border-color:#b6e0c4; color:#15803d; background:#f4fbf6; }
        .chip-test.t-FAILED, .chip-test.t-BROKEN { border-color:#f0c4c4; color:#b91c1c; background:#fef6f6; }
        .chip-test.t-SKIPPED, .chip-test.t-UNKNOWN { border-color:#d8dfe9; color:#64748b; background:#f8fafc; }
        .chip-inferred { display:inline-block; margin-left:4px; padding:0 5px; border-radius:4px;
                         border:1px dashed #cbd5e1; color:#64748b; background:#f8fafc;
                         font-size:9px; font-weight:600; letter-spacing:.04em; line-height:15px; }

        /* ── Cases 表 ─────────────────────────────────────────────────────────── */
        .tbl.compact th, .tbl.compact td { padding:8px 9px; }
        .tbl.compact th { font-size:11.5px; }
        .tbl.compact td { font-size:12.5px; }
        /* 定宽：列宽由 col 声明决定，case 名才不会被其余列挤到折行 */
        .case-tbl { table-layout:fixed; }
        .tbl.compact th.num-cell, .tbl.compact td.num-cell { text-align:right; width:58px; white-space:nowrap; }
        .tbl.compact .col-test { width:62px; white-space:nowrap; }
        .tbl.compact .col-open { width:72px; text-align:right; padding-right:8px; }
        .tbl.compact .col-ver { width:100px; }
        .case-tbl .col-ver .badge { font-size:10.5px; padding:1px 6px; }
        /* 两行的 case 单元格下有一行 `N APIs`，其余列统一顶对齐，才和控制项在同一视觉行 */
        .case-tbl > tbody > tr.case-row > td { vertical-align:top; padding-top:9px; }
        .case-tbl .col-open .btn.sm { padding:4px 8px; white-space:nowrap; }
        .cname { font-family:ui-monospace,Consolas,monospace; font-size:11px; font-weight:600;
                 color:var(--text); overflow-wrap:anywhere; }
        .csub { display:block; margin-top:2px; font-size:11px; color:var(--text-2);
                font-variant-numeric:tabular-nums; }
        tr.case-row { cursor:pointer; }
        tr.case-row.is-open td { background:#f2f7ff; }
        tr.case-row.has-bad td:first-child { box-shadow:inset 3px 0 0 var(--failure); }
        tr.case-row.has-warn td:first-child { box-shadow:inset 3px 0 0 #e7c07a; }
        .zero { color:#94a3b8; }
        .hot { color:var(--failure); font-weight:700; }
        .warm { color:#b45309; font-weight:700; }
        /* 筛选条整行铺开：两个 select 各自贴合文字宽度，计数与 Reset 靠右 */
        .case-tbl .flt-bar { display:flex; align-items:center; gap:8px; flex-wrap:wrap; }
        .case-tbl tr.filter-row .flt-bar select { width:auto; flex:0 0 auto; padding-right:22px;
                                                 text-overflow:ellipsis; }
        .case-tbl .flt-bar .flt-actions { margin-left:auto; }

        /* 徽标（只表达两轮比对结论）：一屏十几枚，用淡底 + 细描边，不铺实色 */
        .badge.v-EQUAL { background:#eaf7ef; color:#15803d; box-shadow:inset 0 0 0 1px #c2e6d1; }
        .badge.v-PASS_WITH_WARN { background:#fff5e6; color:#a8480a; box-shadow:inset 0 0 0 1px #f0d6a8; }
        .badge.v-FAIL { background:#fdeeee; color:#a01c1c; box-shadow:inset 0 0 0 1px #f0c9c9; }
        .badge.v-INCONCLUSIVE { background:#fdf6e3; color:#8a6d1f; box-shadow:inset 0 0 0 1px #ecdcb0; }

        /* 行内展开区：浅底，与表格行区分开，但不抢视觉 */
        tr.det-row > td { padding:0; background:#fbfdff; border-bottom:1px solid var(--border); }
        .panel { padding:12px 14px 14px; }
        .panel-runs { display:flex; flex-wrap:wrap; gap:4px 18px; margin-bottom:10px;
                      font-size:11.5px; color:var(--text-2); font-variant-numeric:tabular-nums; }
        .panel-runs > span { display:inline-flex; align-items:center; gap:7px; flex-wrap:wrap; }

        /* 接口块：第一行 方法+路径，第二行 base / → / cand 三列定宽对齐，
           窄屏会自然收成两行；单轮模式只留一列事实，右侧不再挂 verdict 列。 */
        .api { display:grid; grid-template-columns:minmax(0,1fr) 146px; gap:2px 12px;
               padding:8px 10px; border-radius:8px; cursor:pointer; }
        .api + .api { margin-top:2px; }
        .api:hover { background:#f1f7ff; }
        .api.is-open { background:#eef5ff; }
        .api.r-FAIL { box-shadow:inset 3px 0 0 var(--failure); }
        .api.r-INCONCLUSIVE { box-shadow:inset 3px 0 0 var(--compromised); }
        .api.r-PASS_WITH_WARN { box-shadow:inset 3px 0 0 #e7c07a; }
        .api .l1 { display:flex; align-items:baseline; gap:8px; min-width:0; }
        .api .mth { flex:none; font-family:ui-monospace,Consolas,monospace; font-size:11px;
                    font-weight:700; color:var(--primary); min-width:34px; }
        .api .path { font-family:ui-monospace,Consolas,monospace; font-size:12.5px; font-weight:600;
                     color:#0f172a; overflow-wrap:anywhere; }
        .api .occ { flex:none; font-size:10.5px; color:#94a3b8; }
        .api .l2 { grid-column:1; display:grid; grid-template-columns:minmax(0,1fr) 14px minmax(0,1fr) auto;
                   gap:0 8px; align-items:baseline; font-size:11px; color:var(--text-2);
                   font-variant-numeric:tabular-nums; }
        .api .side { min-width:0; overflow-wrap:anywhere; }
        .api .t { font-size:9.5px; letter-spacing:.05em; text-transform:uppercase; color:#9aa7b8;
                  margin-right:5px; }
        .api .arw, .api .sep { color:#c3ccd8; }
        .api .v { grid-column:2; grid-row:1 / span 2; align-self:center; display:flex;
                  flex-direction:column; align-items:flex-end; gap:3px; justify-self:end; }
        .api .v .badge { min-width:104px; justify-content:center; }
        .api .nd { font-size:10.5px; color:#94a3b8; font-variant-numeric:tabular-nums; white-space:nowrap; }
        .api .nd b { color:#a8480a; }
        /* 单轮：没有左右两列可对，只给一串事实 */
        .api.single { grid-template-columns:minmax(0,1fr); }
        .api.single .l2 { display:flex; flex-wrap:wrap; align-items:baseline; gap:0 6px; }
        /* 4xx / 5xx 是观测值：中性灰胶囊，不按失败染色 */
        .code { font-family:ui-monospace,Consolas,monospace; font-size:10.5px; font-weight:700;
                padding:1px 7px; border-radius:999px; background:#eef2f7; color:#334155; }
        .delta { font-weight:700; }
        .d-pos { color:#b45309; } .d-neg { color:#15803d; } .d-zero { color:#94a3b8; }

        /* 字段对照：直接用 .tbl，三列 180 / 1fr / 1fr（单轮 180 / 1fr） */
        .field-tbl { table-layout:fixed; margin-top:8px; }
        .field-tbl th, .field-tbl td { padding:6px 10px; font-size:11.5px; vertical-align:top; }
        .field-tbl col.f-name { width:180px; }
        .field-tbl thead th { border-bottom:1px solid var(--border); font-size:10px;
                              letter-spacing:.06em; text-transform:uppercase; }
        .field-tbl tbody td { border-bottom:1px solid #eef2f7; }
        .field-tbl tbody tr:hover td { background:#f8fbff; }
        .field-tbl td.name { font-family:ui-monospace,Consolas,monospace; font-weight:600;
                             color:#1f2d3d; overflow-wrap:anywhere; background:#f7f9fc; }
        .field-tbl td.val { font-family:ui-monospace,Consolas,monospace; color:#0f172a;
                            overflow-wrap:anywhere; }
        .field-tbl td.cand { border-left:1px solid #e6ebf2; }
        .field-tbl tr.st-CHANGED td.name { background:#fbeed4; }
        .field-tbl tr.st-CHANGED td.val { background:#fffaf0; }
        .field-tbl tr.st-CHANGED td.val.cand { background:#fff4e0; box-shadow:inset 2px 0 0 #e8a33d; }
        .field-tbl tr.st-MISSING td.val, .field-tbl tr.st-EXTRA td.val { background:#fff5f5; }
        .field-tbl tr.st-MISSING td.name, .field-tbl tr.st-EXTRA td.name { background:#fdeeee; }
        .field-tbl tr.st-IGNORED td.val { color:#63758c; }
        .field-tbl tr.sec-row td { background:#eef2f7; font-size:10px; font-weight:700;
                                   letter-spacing:.06em; text-transform:uppercase; color:#475569; }
        .field-tbl tr.sec-row td .cnt { margin-left:8px; font-size:10.5px; color:#a8480a;
                                        letter-spacing:0; text-transform:none; }
        .field-tbl tr.sec-row td .cnt.ig { color:#5c6b80; }
        .flag { display:inline-block; margin-left:6px; font-size:9.5px; font-weight:700;
                padding:0 6px; border-radius:999px; letter-spacing:0; text-transform:none; }
        .flag.warn { background:#fbe6bb; color:#7a4a00; }
        .flag.bad { background:#fbd5d5; color:#8a1c1c; }
        .flag.ig { background:#e3e9f1; color:#4b5c72; }
        .igtag { margin-left:5px; font-size:9.5px; font-weight:600; color:#66768c;
                 border:1px solid #dbe2ec; border-radius:4px; padding:0 4px; }
        .nil { color:#94a3b8; }
        .field-tbl pre { margin:0; padding:4px 0; max-height:320px; overflow:auto;
                         font-family:ui-monospace,Consolas,monospace; font-size:11px; line-height:1.62; }
        /* JSON 整块对看：跨三列，内部左右两栏，变更行在各自栏内染色 */
        .field-tbl td.jsoncell { padding:0; background:#fff; }
        .jsonpair { display:grid; grid-template-columns:1fr 1fr; }
        .jsonpair > .jp { min-width:0; padding:6px 10px 8px; }
        .jsonpair > .jp + .jp { border-left:1px solid #e6ebf2; }
        .jp-h { font-size:9px; font-weight:700; letter-spacing:.06em; text-transform:uppercase;
                color:#9aa7b8; margin-bottom:2px; }
        /* 两栏各自带滚动条会互相打架：整块交给页面滚，正文一次看全 */
        .jsonpair pre { max-height:none; overflow:visible; }
        .jsoncell pre { max-height:none; }
        .field-tbl .jl { padding:0 8px 0 16px; white-space:pre-wrap; overflow-wrap:anywhere;
                         text-indent:-8px; }
        .field-tbl .jl.c { background:#fff4e0; box-shadow:inset 2px 0 0 #e8a33d; }
        .field-tbl .jl.d { background:#fdeeee; box-shadow:inset 2px 0 0 #d98b8b; }
        .field-tbl .jl.i { color:#6b7c94; }
        .absent { margin-bottom:8px; padding:5px 9px; font-size:11.5px; color:#8a1c1c;
                  background:#fdeeee; border:1px solid #f0cccc; border-radius:7px; }
        .facts { display:grid; grid-template-columns:76px minmax(0,1fr) minmax(0,1fr);
                 margin-top:8px; border:1px solid var(--border); border-radius:8px;
                 overflow:hidden; background:#fcfdff; }
        .facts.one { grid-template-columns:76px minmax(0,1fr); }
        .facts > div { padding:6px 10px; font-size:11px; color:var(--text-2); min-width:0;
                       overflow-wrap:anywhere; }
        .facts > div + div { border-left:1px solid var(--border); }
        .facts > div.k { color:#94a3b8; font-weight:700; font-size:9.5px; letter-spacing:.06em;
                         text-transform:uppercase; border-left:0; }
        .facts .url { font-family:ui-monospace,Consolas,monospace; color:#475569; }
        details.raw, details.diffs { margin-top:8px; border:1px solid var(--border); border-radius:8px;
                                     background:#fff; }
        details.raw > summary, details.diffs > summary { cursor:pointer; padding:6px 10px;
                                                         font-size:11.5px; color:var(--text-2); }
        details.raw > summary:hover, details.diffs > summary:hover { color:var(--primary); }
        .raw-cols { display:grid; grid-template-columns:1fr 1fr; gap:10px; padding:8px 10px 10px; }
        .raw-cols.one { grid-template-columns:1fr; }
        .raw-h { font-size:9.5px; color:#9aa7b8; margin-bottom:3px; text-transform:uppercase;
                 letter-spacing:.05em; }
        .raw-cols pre { margin:0; padding:8px 10px; max-height:200px; overflow:auto;
                        background:#f8fafc; border:1px solid var(--border); border-radius:6px;
                        font-family:ui-monospace,Consolas,monospace; font-size:11px; line-height:1.6;
                        white-space:pre-wrap; overflow-wrap:anywhere; }
        details.diffs table { width:100%; border-collapse:collapse; table-layout:fixed; }
        details.diffs th { padding:5px 10px; font-size:9.5px; letter-spacing:.06em;
                           text-transform:uppercase; color:#94a3b8; text-align:left;
                           border-bottom:1px solid #eef2f7; }
        details.diffs th:first-child, details.diffs td:first-child { width:32%; }
        details.diffs th:nth-child(2), details.diffs td:nth-child(2) { width:18%; }
        details.diffs th:nth-child(3), details.diffs td:nth-child(3) { width:11%; }
        details.diffs th:nth-child(4), details.diffs td:nth-child(4),
        details.diffs th:nth-child(5), details.diffs td:nth-child(5) { width:19.5%; }
        details.diffs td { padding:5px 10px; font-size:10.5px; border-bottom:1px solid #f4f7fb;
                           font-family:ui-monospace,Consolas,monospace; overflow-wrap:anywhere; }
        details.diffs td.t { font-family:inherit; color:#8b9aad; white-space:nowrap; }

        /* 忽略路径说明条 */
        .caliber { display:flex; flex-wrap:wrap; align-items:center; gap:6px; margin:0 0 10px; }
        .caliber .k { font-size:9.5px; letter-spacing:.06em; text-transform:uppercase; color:#94a3b8; }
        .caliber code { font-family:ui-monospace,Consolas,monospace; font-size:10.5px; color:#475569;
                        background:#f1f5f9; border-radius:5px; padding:0 5px; }
        .caliber .n { margin-left:auto; font-size:10.5px; color:#a8b4c6; }

        footer { margin:18px 0 0; font-size:11.5px; color:var(--text-2); text-align:center; }

        @media (max-width:980px) {
            .kpis { grid-template-columns:repeat(3,minmax(0,1fr)); }
            .kpis.k4 { grid-template-columns:repeat(2,minmax(0,1fr)); }
            .round { grid-template-columns:1fr; gap:6px; }
            /* 单列后 host 独占一行，剩下三个事实正好平分，不留空轨 */
            .round-facts { grid-template-columns:repeat(3,minmax(0,1fr)); }
        }
        @media (max-width:780px) {
            .api { grid-template-columns:minmax(0,1fr); }
            .api .v { grid-column:1; grid-row:3; flex-direction:row; align-items:center;
                      justify-self:start; gap:8px; }
            .api .l2 { grid-template-columns:minmax(0,1fr) 14px minmax(0,1fr) auto; }
        }
        @media (max-width:640px) {
            .wrap { padding:0 12px; }
            .kpis { grid-template-columns:repeat(2,minmax(0,1fr)); }
            .tbl.compact th.col-vol, .tbl.compact td.col-vol { display:none; }
            .raw-cols { grid-template-columns:1fr; }
            .facts { grid-template-columns:1fr; }
            .facts > div + div { border-left:0; border-top:1px solid var(--border); }
            .field-tbl col.f-name { width:110px; }
        }
        @media (max-width:560px) {
            .round-facts { grid-template-columns:repeat(2,minmax(0,1fr)); }
        }
        /* ── 主视图层级：类名（一级）→ 方法名（二级）→ endpoint → BASELINE/CANDIDATE 表 + 对比结果 ── */
        .class-block { border:1px solid var(--border); border-radius:8px; margin:12px 0; overflow:hidden; }
        .class-card > summary.class-hd { display:flex; align-items:center; flex-wrap:wrap; gap:8px;
                 padding:10px 12px; cursor:pointer; background:#eef2f7; list-style:none; }
        .class-card > summary.class-hd::-webkit-details-marker { display:none; }
        .class-card > summary.class-hd::before { content:'▾'; color:#64748b; font-size:12px; }
        .class-card:not([open]) > summary.class-hd::before { content:'▸'; }
        .class-hd .cclass { font-weight:700; color:var(--primary); font-size:13px; }
        .class-hd .status-counts { margin-left:auto; display:flex; gap:6px; flex-wrap:wrap; }
        .class-body { padding:0 10px 10px; }
        .case-block { border:1px solid var(--border); border-radius:6px; margin:8px 0 0; overflow:hidden; }
        .case-card > summary.case-hd { display:flex; align-items:center; flex-wrap:wrap; gap:8px;
                 padding:8px 12px; cursor:pointer; background:#f8fafc; list-style:none; }
        .case-card > summary.case-hd::-webkit-details-marker { display:none; }
        .case-card > summary.case-hd::before { content:'▾'; color:#64748b; font-size:12px; }
        .case-card:not([open]) > summary.case-hd::before { content:'▸'; }
        .case-hd .cname { font-weight:600; color:var(--primary); }
        .case-hd .status-counts { margin-left:auto; display:flex; gap:6px; flex-wrap:wrap; }
        .case-half { padding:10px 12px; border-top:1px solid var(--border); }
        .case-call { margin-bottom:14px; padding-bottom:12px; border-bottom:1px dashed var(--border); }
        .case-call:last-child { margin-bottom:0; padding-bottom:0; border-bottom:0; }
        .case-call-hd { display:flex; align-items:center; flex-wrap:wrap; gap:8px; margin-bottom:6px; font-size:12px; }
        .case-call .field-tbl td.val:nth-child(2) { background:#f8fbff; }
        .case-call .field-tbl td.val.cand { background:#fffdf8; }
        .case-call-results { margin-top:10px; }
        .case-call-results h5 { margin:0 0 6px; font-size:11.5px; display:flex; align-items:center; gap:8px; }
        /* 固定列宽 + 完整网格线：表头与行分隔线逐列对齐，长值换行不撑破版心 */
        .case-items { table-layout:fixed; border-collapse:collapse; }
        .case-items th, .case-items td {
            border:1px solid var(--border); padding:7px 8px; vertical-align:top;
            overflow-wrap:anywhere; word-break:break-word; white-space:normal;
        }
        .case-items th { background:#f8fafc; font-size:11px; font-weight:600; }
        .case-items td.name { font-family:ui-monospace,Consolas,monospace; font-weight:600; font-size:11.5px; }
        .case-items .flag { margin-left:0; white-space:nowrap; }
        .case-items td.absent { color:#94a3b8; font-style:italic; }
    </style>
</head>
<body>

<#-- 明细宏：先定义再使用，避免依赖 FreeMarker 的顶层宏收集顺序 -->
<#macro fieldrows rows bothSides=false>
  <#list rows as r>
    <tr class="st-${r.state?html}">
      <td class="name">${r.name?html}<#if r.state == "IGNORED"><span class="igtag">ignored</span></#if></td>
      <td class="val"><#if r.base?has_content>${r.base?html}<#else><span class="nil">—</span></#if></td>
      <td class="val cand"><#if r.state != "SAME" || bothSides><#if r.cand?has_content>${r.cand?html}<#else><span class="nil">—</span></#if></#if></td>
    </tr>
  </#list>
</#macro>

<#-- 单轮：没有左右两列，只给采集到的那一侧 -->
<#macro fieldrows1 rows>
  <#list rows as r>
    <tr class="st-${r.state?html}">
      <td class="name">${r.name?html}</td>
      <td class="val"><#if onlySide == "baseline"><#if r.base?has_content>${r.base?html}<#else><span class="nil">—</span></#if><#else><#if r.cand?has_content>${r.cand?html}<#else><span class="nil">—</span></#if></#if></td>
    </tr>
  </#list>
</#macro>

<#macro jsonpre lines>
  <pre><#list lines as ln><div class="jl ${ln.cls}">${ln.text?html}</div></#list></pre>
</#macro>

<#-- JSON 整块对看：标签列留白太浪费，直接跨三列、内部再分左右两栏 -->
<#macro jsonpair b c>
  <tr>
    <td colspan="3" class="jsoncell">
      <div class="jsonpair">
        <div class="jp"><div class="jp-h">baseline</div><@jsonpre lines=b/></div>
        <div class="jp"><div class="jp-h">candidate</div><@jsonpre lines=c/></div>
      </div>
    </td>
  </tr>
</#macro>

<#macro seccell s>
  <td colspan="3">${s.title}<#if (s.changedRows gt 0)><span class="cnt">${s.changedRows?c}</span></#if><#if (s.ignoredRows gt 0)><span class="cnt ig">${s.ignoredRows?c} ignored</span></#if><#if s.changed><span class="flag warn">diff</span></#if></td>
</#macro>

<#macro section s bothSides=false>
  <#if s.kind == "json">
    <#-- 头整块按 JSON 对象左右对看：头名长短不一，拆成逐行两列根本对不齐 -->
    <tr class="sec-row"><@seccell s=s/></tr>
    <@jsonpair b=s.baseLines c=s.candLines/>
  <#elseif s.kind == "body" && s.json>
    <tr class="sec-row"><@seccell s=s/></tr>
    <@jsonpair b=s.baseLines c=s.candLines/>
    <#if s.baseText?has_content || s.candText?has_content>
      <tr>
        <td colspan="3">
          <details class="raw">
            <summary>raw text</summary>
            <div class="raw-cols">
              <div>
                <div class="raw-h">baseline</div>
                <#if s.baseText?has_content><pre>${s.baseText?html}</pre><#else><div class="nil">empty</div></#if>
              </div>
              <div>
                <div class="raw-h">candidate</div>
                <#if s.candText?has_content><pre>${s.candText?html}</pre><#else><div class="nil">empty</div></#if>
              </div>
            </div>
          </details>
        </td>
      </tr>
    </#if>
  <#elseif s.kind == "body">
    <tr class="sec-row"><@seccell s=s/></tr>
    <tr>
      <td colspan="3"><span class="nil">non-JSON payload — compared as raw text</span>
        <#if s.baseText?has_content || s.candText?has_content>
          <details class="raw">
            <summary>raw text</summary>
            <div class="raw-cols">
              <div>
                <div class="raw-h">baseline</div>
                <#if s.baseText?has_content><pre>${s.baseText?html}</pre><#else><div class="nil">empty</div></#if>
              </div>
              <div>
                <div class="raw-h">candidate</div>
                <#if s.candText?has_content><pre>${s.candText?html}</pre><#else><div class="nil">empty</div></#if>
              </div>
            </div>
          </details>
        </#if>
      </td>
    </tr>
  <#elseif s.rows?has_content>
    <tr class="sec-row"><@seccell s=s/></tr>
    <@fieldrows rows=s.rows bothSides=bothSides/>
  <#elseif s.always>
    <tr class="sec-row"><@seccell s=s/></tr>
  </#if>
</#macro>

<#-- 单轮版分区：标签 + 单个值，不摆第二列空壳 -->
<#macro section1 s>
  <#if s.kind == "json" || (s.kind == "body" && s.json)>
    <tr class="sec-row"><td colspan="2">${s.title}</td></tr>
    <tr>
      <td colspan="2" class="jsoncell">
        <div class="jp"><#if onlySide == "baseline"><@jsonpre lines=s.baseLines/><#else><@jsonpre lines=s.candLines/></#if></div>
      </td>
    </tr>
    <#if s.kind == "body">
      <#if s.baseText?has_content || s.candText?has_content>
        <tr>
          <td colspan="2">
            <details class="raw">
              <summary>raw text</summary>
              <div class="raw-cols one">
                <div>
                  <#if s.baseText?has_content || s.candText?has_content><pre><#if onlySide == "baseline">${s.baseText?html}<#else>${s.candText?html}</#if></pre></#if>
                </div>
              </div>
            </details>
          </td>
        </tr>
      </#if>
    </#if>
  <#elseif s.kind == "body">
    <tr class="sec-row"><td colspan="2">${s.title}</td></tr>
    <tr>
      <td colspan="2"><span class="nil">non-JSON payload — captured as raw text</span>
        <details class="raw">
          <summary>raw text</summary>
          <div class="raw-cols one">
            <div><pre><#if onlySide == "baseline">${s.baseText?html}<#else>${s.candText?html}</#if></pre></div>
          </div>
        </details>
      </td>
    </tr>
  <#elseif s.rows?has_content>
    <tr class="sec-row"><td colspan="2">${s.title}</td></tr>
    <@fieldrows1 rows=s.rows/>
  <#elseif s.always>
    <tr class="sec-row"><td colspan="2">${s.title}</td></tr>
  </#if>
</#macro>

<#-- 用例 test 状态：方形小签，与圆角 verdict 胶囊刻意不同形；证据推断值显式标注 -->
<#macro testchip status inferred=false>
  <#if status?has_content>
    <span class="chip-test t-${status}">${status}</span><#if inferred><span class="chip-inferred" data-status-inferred>inferred</span></#if>
  <#else><span class="nil">—</span></#if>
</#macro>

<div class="topbar">
  <div class="topbar-side"><a href="${(indexHref!'index.html')?html}" data-back-to-index>&larr; Test Report</a><span class="topbar-ver">schema ${schemaVersion?html} · <#if compare>${mode?html}<#else>single round</#if></span></div>
  <div class="topbar-title">${title?html}</div>
  <div class="topbar-side is-right">
    <div class="topbar-stack">
      <span class="topbar-ver">Generated ${generatedAtShort?html}</span>
      <#if compare>
        <span class="topbar-ver">${detail.baseline.runId?html} → ${detail.candidate.runId?html}</span>
      <#else>
        <span class="topbar-ver"><#if onlySide?has_content>${onlySideLabel?html} · ${detail[onlySide].runId?html}<#else>no runs captured</#if></span>
      </#if>
    </div>
  </div>
</div>

<div class="wrap">

  <#if compare>
    <#-- KPI：一眼结论。verdict 用词，其余四项是计数 -->
    <div class="kpis" data-section="conclusion" data-verdict="${summary.verdict?html}" data-failed-cases="${failedCases?c}">
      <div class="kpi kv-${summary.verdict?html}">
        <div class="label">Overall</div>
        <div class="num txt">${summary.verdictLabel?html}</div>
        <div class="pct">${keyMode?html} · capture errors ${captureError?c}</div>
      </div>
      <div class="kpi" style="--c:var(--primary)">
        <div class="label">APIs compared</div>
        <div class="num">${summary.totalApis?c}</div>
        <div class="pct">in ${apiGroups?size} case${(apiGroups?size == 1)?then('','s')}</div>
      </div>
      <div class="kpi" style="--c:var(--failure)">
        <div class="label">Blocking</div>
        <div class="num" style="color:<#if (summary.withError gt 0)>var(--failure)<#else>var(--skipped)</#if>">${summary.withError?c}</div>
        <div class="pct">field / status / shape</div>
      </div>
      <div class="kpi" style="--c:var(--pending)">
        <div class="label">Volatile</div>
        <div class="num" style="color:<#if (summary.withWarnOnly gt 0)>var(--pending)<#else>var(--skipped)</#if>">${summary.withWarnOnly?c}</div>
        <div class="pct">environment fields moved</div>
      </div>
      <div class="kpi" style="--c:var(--success)">
        <div class="label">No drift</div>
        <div class="num" style="color:var(--success)">${summary.equal?c}</div>
        <div class="pct">no field difference</div>
      </div>
      <div class="kpi" style="--c:var(--compromised)">
        <div class="label">Not comparable</div>
        <div class="num" style="color:<#if (summary.inconclusive gt 0)>var(--compromised)<#else>var(--skipped)</#if>">${summary.inconclusive?c}</div>
        <div class="pct">evidence incomplete</div>
      </div>
    </div>
  <#else>
    <#-- 单轮：没有比对结论，只交代这轮采到什么 -->
    <div class="kpis k4" data-section="conclusion-single" data-failed-cases="${failedCases?c}">
      <div class="kpi" style="--c:var(--primary)">
        <div class="label">APIs captured</div>
        <div class="num">${summary.totalApis?c}</div>
        <div class="pct">in ${apiGroups?size} case${(apiGroups?size == 1)?then('','s')}</div>
      </div>
      <div class="kpi" style="--c:var(--failure)">
        <div class="label">Cases failed</div>
        <div class="num" style="color:<#if (failedCases gt 0)>var(--failure)<#else>var(--success)</#if>">${failedCases?c}</div>
        <div class="pct">of ${apiGroups?size} case${(apiGroups?size == 1)?then('','s')} · case status / transport error</div>
      </div>
      <div class="kpi" style="--c:var(--success)">
        <div class="label">Records</div>
        <div class="num"><#if onlySide?has_content>${detail[onlySide].records?c}<#else>0</#if></div>
        <div class="pct">captured this round</div>
      </div>
      <div class="kpi" style="--c:var(--pending)">
        <div class="label">Capture errors</div>
        <div class="num" style="color:<#if (captureError gt 0)>var(--pending)<#else>var(--skipped)</#if>">${captureError?c}</div>
        <div class="pct"><#if (captureError gt 0)>some records may be incomplete<#else>no records lost in transit</#if></div>
      </div>
    </div>
  </#if>

  <div class="note conclusion-detail" data-section="conclusion-detail">
    <span>mode ${mode?html}</span>
    <span>config ${configFingerprint?html}</span>
    <span><#if snapshotComplete>snapshot complete<#else>snapshot incomplete</#if></span>
    <#if reasons?has_content>
      <ul class="reasons">
        <#list reasons as reason><li data-reason="${reason?html}">${reason?html}</li></#list>
      </ul>
    </#if>
  </div>

  <#-- 溯源元数据（评审 #91）：与 config 指纹同页；四项全空时（本地 IDE / 未接 CI）整段不渲染。
       每项前端可单独断言，data-meta 便于自动化读取。 -->
  <#if metadata.present>
    <div class="note migration-meta" data-section="migration-meta">
      <#if metadata.buildNumber?has_content><span data-meta="buildNumber">build ${metadata.buildNumber?html}</span></#if>
      <#if metadata.apiVersion?has_content><span data-meta="apiVersion">api ${metadata.apiVersion?html}</span></#if>
      <#if metadata.environment?has_content><span data-meta="environment">env ${metadata.environment?html}</span></#if>
      <#if metadata.suite?has_content><span data-meta="suite">suite ${metadata.suite?html}</span></#if>
    </div>
  </#if>

  <#-- 轮次事实：这一轮跑在哪、跑多久、采了多少 -->
  <div class="card" data-section="round-results">
    <#if compare>
      <h3><span class="icon"></span>Two rounds<span class="aside">baseline → candidate · same account, sequential</span></h3>
      <#list ['baseline', 'candidate'] as side>
        <#assign r = detail[side]>
        <div class="round">
          <div class="round-hd">
            <span class="role-tag ${(side == 'baseline')?then('base','cand')}">${side?upper_case}</span>
            <span class="rid">${r.runId?html}</span>
          </div>
          <div class="round-facts">
            <div class="rf host">
              <span class="k">Host</span>
              <span class="v"><span class="host-chip">${r.host?html}</span></span>
            </div>
            <div class="rf">
              <span class="k">Wall</span>
              <span class="v">${r.duration?html}</span>
            </div>
            <div class="rf">
              <span class="k">Records</span>
              <span class="v">${r.records?c} · ${r.caseCount?c} case${(r.caseCount == 1)?then('','s')}</span>
            </div>
            <div class="rf">
              <span class="k">Window (UTC)</span>
              <span class="v"><#if (r.startedAt?length > 18)>${r.startedAt[11..18]}<#else>${r.startedAt?html}</#if><#if (r.finishedAt?length > 18)> → ${r.finishedAt[11..18]}<#else> → ${r.finishedAt?html}</#if></span>
            </div>
          </div>
        </div>
      </#list>
      <#if hosts.changed>
        <p class="note">Host changed between rounds — expected on a migration; requests are compared by path, not by host.</p>
      </#if>
      <#if reasons?has_content>
        <p class="note">Inconclusive reasons: <#list reasons as x><span class="reason">${x?html}</span><#if x?has_next> · </#if></#list></p>
      </#if>
    <#else>
      <h3><span class="icon"></span>Capture<span class="aside">single round · nothing to compare</span></h3>
      <#if onlySide?has_content>
      <#assign r = detail[onlySide]>
      <div class="round">
        <div class="round-hd">
          <span class="role-tag ${(onlySide == 'baseline')?then('base','cand')}">${onlySideLabel?html}</span>
          <span class="rid">${r.runId?html}</span>
        </div>
        <div class="round-facts">
          <div class="rf host">
            <span class="k">Host</span>
            <span class="v"><span class="host-chip">${r.host?html}</span></span>
          </div>
          <div class="rf">
            <span class="k">Wall</span>
            <span class="v">${r.duration?html}</span>
          </div>
          <div class="rf">
            <span class="k">Records</span>
            <span class="v">${r.records?c} · ${r.caseCount?c} case${(r.caseCount == 1)?then('','s')}</span>
          </div>
          <div class="rf">
            <span class="k">Window (UTC)</span>
            <span class="v"><#if (r.startedAt?length > 18)>${r.startedAt[11..18]}<#else>${r.startedAt?html}</#if><#if (r.finishedAt?length > 18)> → ${r.finishedAt[11..18]}<#else> → ${r.finishedAt?html}</#if></span>
          </div>
        </div>
      </div>
      <p class="note">Only the ${onlySide?html} round was captured, so there is no comparison: this page lists what the test actually called, with its status code, duration and size.</p>
      <#if captureError gt 0>
        <p class="note">Capture errors: ${captureError?c} — some records may be missing fields.</p>
      </#if>
      <#else>
        <p class="note">Neither round captured any API record — check the run directories.</p>
      </#if>
    </#if>
  </div>

  <#-- 主视图：一级类名 → 二级方法名 → 该用例使用的 endpoint → BASELINE/CANDIDATE 全量表格 → 该 endpoint 的对比结果 -->
  <#if compare && classGroups?has_content>
  <div class="card" data-section="case-comparisons">
    <h3><span class="icon"></span>Case comparisons<span class="aside">class → method → endpoint → BASELINE vs CANDIDATE + comparison results</span></h3>
    <#list classGroups as cg>
      <section class="class-block" data-class-name="${cg.className?html}" data-verdict="${cg.worstVerdict?html}">
        <details class="class-card" open>
          <summary class="class-hd">
            <span class="cclass"><#if cg.className?has_content>${cg.className?html}<#else>Uncategorized</#if></span>
            <span class="badge v-${cg.worstVerdict?html}">${cg.worstVerdictLabel?html}</span>
            <span class="csub">${cg.cases?size?c} case<#if (cg.cases?size != 1)>s</#if> · ${cg.occurrences?c} API call<#if (cg.occurrences != 1)>s</#if></span>
            <span class="status-counts">
              <span class="flag bad">${cg.blocking?c} blocking</span>
              <span class="flag warn">${cg.volatile?c} volatile</span>
              <span class="flag ig">${cg.ignored?c} ignored</span>
              <span class="flag">${cg.equal?c} equal</span>
              <#if (cg.inconclusive gt 0)><span class="flag warn">${cg.inconclusive?c} incomplete</span></#if>
            </span>
          </summary>
          <div class="class-body">
            <#list cg.cases as cp>
              <section class="case-block" data-case="${cp.key?html}" data-verdict="${cp.worstVerdict?html}">
                <details class="case-card" open>
                  <summary class="case-hd">
                    <span class="cname"><#if cp.caseTitle?has_content>${cp.caseTitle?html}<#else>${cp.caseName?html}</#if></span>
                    <span class="badge v-${cp.worstVerdict?html}">${cp.worstVerdictLabel?html}</span>
                    <span class="csub">${cp.occurrences?c} API call<#if (cp.occurrences != 1)>s</#if><#if cp.endpointNames?has_content> · ${cp.endpointNames?html}</#if></span>
                    <span class="status-counts">
                      <span class="flag bad">${cp.blocking?c} blocking</span>
                      <span class="flag warn">${cp.volatile?c} volatile</span>
                      <span class="flag ig">${cp.ignored?c} ignored</span>
                      <span class="flag">${cp.equal?c} equal</span>
                      <#if (cp.inconclusive gt 0)><span class="flag warn">${cp.inconclusive?c} incomplete</span></#if>
                    </span>
                  </summary>

                  <div class="case-half">
            <#list cp.calls as c>
              <div class="case-call" data-call-verdict="${c.verdict?html}" data-call-endpoint="${c.endpoint?html}">
                <div class="case-call-hd">
                  <span class="path">${c.endpoint?html}</span>
                  <#if (c.occurrenceIndex gt 0)><span class="occ">#${c.occurrenceIndex?c}</span></#if>
                  <span class="badge v-${c.verdict?html}">${c.verdictLabel?html}</span>
                  <span class="nd"><#if (c.diffCount gt 0)><b>${c.diffCount?c}</b><#else>0</#if> diff</span>
                  <span class="delta <#if c.delta?starts_with('+')>d-pos<#elseif c.delta?starts_with('-')>d-neg<#else>d-zero</#if>">${c.delta?html}</span>
                </div>
                <table class="tbl field-tbl">
                  <colgroup><col class="f-name"/><col/><col/></colgroup>
                  <thead>
                    <tr><th>Field</th><th>BASELINE</th><th>CANDIDATE</th></tr>
                  </thead>
                  <tbody>
                  <#list c.requestSections as s><@section s=s bothSides=true/></#list>
                  <#list c.responseSections as s><@section s=s bothSides=true/></#list>
                  </tbody>
                </table>
                <div class="case-call-results">
                  <h5><span class="icon"></span>Comparison results <span class="aside">path / field · baseline → candidate</span></h5>
                  <table class="tbl compact case-items">
                    <colgroup>
                      <col style="width:106px"/>
                      <col style="width:246px"/>
                      <col style="width:110px"/>
                      <col/>
                      <col/>
                    </colgroup>
                    <thead>
                      <tr><th>Status</th><th>Path</th><th>Field</th><th>BASELINE</th><th>CANDIDATE</th></tr>
                    </thead>
                    <tbody>
                      <#list c.items as it>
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
              </div>
            </#list>
                  </div>
                </details>
              </section>
            </#list>
          </div>
        </details>
      </section>
    </#list>
  </div>
  </#if>

  <#-- 用例：一条用例一行，点开才是接口；接口再点开才是逐字段 -->
  <div class="card">
    <h3><span class="icon"></span>Cases<span class="aside"><#if compare>Case → API · click a row to open<#else>what the test called, one row per case</#if></span></h3>

    <#if compare && ignoredPaths?has_content>
      <div class="caliber">
        <span class="k">ignored paths</span>
        <#list ignoredPaths as p><code>${p?html}</code></#list>
        <span class="n">${summary.ignoredFields?c} field difference(s) excluded from the verdict</span>
      </div>
    </#if>

    <#if compare>
      <table class="tbl compact case-tbl">
        <thead>
          <tr>
            <th>Case</th>
            <th class="col-test">Test</th>
            <th class="num-cell">Blocking</th>
            <th class="num-cell col-vol">Volatile</th>
            <th class="col-ver">Comparison</th>
            <th class="col-open"></th>
          </tr>
          <tr class="filter-row">
            <th colspan="6">
              <div class="flt-bar">
                <select aria-label="Filter by verdict">
                  <option value="all">All results</option>
                  <option value="FAIL">Blocking drift</option>
                  <option value="PASS_WITH_WARN">Minor drift</option>
                  <option value="INCONCLUSIVE">Not comparable</option>
                  <option value="EQUAL">No drift</option>
                </select>
                <select aria-label="Filter by differences">
                  <option value="all">Any differences</option>
                  <option value="blocking">With blocking</option>
                  <option value="volatile">Volatile only</option>
                  <option value="clean">No difference</option>
                </select>
                <div class="flt-actions">
                  <span class="sub flt-count"></span>
                  <button type="button" class="flt-reset" disabled>Reset</button>
                </div>
              </div>
            </th>
          </tr>
        </thead>
        <tbody>
        <#list apiGroups as g>
          <tr class="case-row<#if (g.blocking gt 0)> has-bad<#elseif (g.warn gt 0)> has-warn</#if>"
              data-case="${g.caseId?html}" data-verdict="${g.caseVerdict?html}"
              data-blocking="${g.blocking?c}" data-warn="${g.warn?c}" data-count="${g.count?c}">
            <td>
              <span class="cname">${g.caseName?html}</span>
              <span class="csub">${g.count?c} API${(g.count == 1)?then('','s')}</span>
            </td>
            <td class="col-test">
              <#if g.baseFound && g.candFound>
                <#if g.baseStatus == g.candStatus>
                  <@testchip status=g.baseStatus inferred=g.baseStatusInferred!false/>
                <#else>
                  <@testchip status=g.baseStatus inferred=g.baseStatusInferred!false/><span class="arw"> → </span><@testchip status=g.candStatus inferred=g.candStatusInferred!false/>
                </#if>
              <#elseif g.baseFound>
                <@testchip status=g.baseStatus inferred=g.baseStatusInferred!false/>
              <#elseif g.candFound>
                <@testchip status=g.candStatus inferred=g.candStatusInferred!false/>
              <#else>
                <span class="nil">—</span>
              </#if>
            </td>
            <td class="num-cell"><#if (g.blocking gt 0)><span class="hot">${g.blocking?c}</span><#else><span class="zero">0</span></#if></td>
            <td class="num-cell col-vol"><#if (g.warn gt 0)><span class="warm">${g.warn?c}</span><#else><span class="zero">0</span></#if></td>
            <td class="col-ver"><span class="badge v-${g.caseVerdict?html}">${g.caseVerdictLabel?html}</span></td>
            <td class="col-open"><button type="button" class="btn sm js-open">Open →</button></td>
          </tr>
          <tr class="det-row" hidden>
            <td colspan="6">
              <div class="panel">
                <div class="panel-runs">
                  <span>
                    <span class="role-tag base">BASE</span>
                    <span class="cname">${g.baseRunId?html}</span>
                    <#if g.baseFound>
                      <span>test <@testchip status=g.baseStatus inferred=g.baseStatusInferred!false/></span>
                      <span>${g.baseDuration?html}</span>
                      <span class="host-chip">${g.baseHost?html}</span>
                    <#else>
                      <span class="nil">not captured in this round</span>
                    </#if>
                  </span>
                  <span>
                    <span class="role-tag cand">CAND</span>
                    <span class="cname">${g.candRunId?html}</span>
                    <#if g.candFound>
                      <span>test <@testchip status=g.candStatus inferred=g.candStatusInferred!false/></span>
                      <span>${g.candDuration?html}</span>
                      <span class="host-chip">${g.candHost?html}</span>
                    <#else>
                      <span class="nil">not captured in this round</span>
                    </#if>
                  </span>
                </div>

                <#list g.apis as api>
                  <div class="api r-${api.verdict?html}" data-verdict="${api.verdict?html}">
                    <div class="l1">
                      <span class="mth">${api.method?html}</span>
                      <span class="path">${api.basePath?html}${api.endpoint?html}</span>
                      <#if (api.occurrenceIndex gt 0)><span class="occ">#${api.occurrenceIndex?c}</span></#if>
                      <#if api.logicalCaseKey?has_content><span class="occ logical-key" title="stable logical case key">${api.logicalCaseKey?html}</span></#if>
                    </div>
                    <div class="l2">
                      <span class="side">
                        <span class="t">base</span>
                        <#if api.hasBaseline>
                          <span class="code">${api.baseCode?c}</span><span class="sep"> · </span>${api.baseElapsed?html}<span class="sep"> · </span>${api.baseBytes?c} B
                        <#else>
                          <span class="nil">—</span>
                        </#if>
                      </span>
                      <span class="arw">→</span>
                      <span class="side">
                        <span class="t">cand</span>
                        <#if api.hasCandidate>
                          <span class="code">${api.candCode?c}</span><span class="sep"> · </span>${api.candElapsed?html}<span class="sep"> · </span>${api.candBytes?c} B
                        <#else>
                          <span class="nil">—</span>
                        </#if>
                      </span>
                      <span class="delta <#if api.delta?starts_with('+')>d-pos<#elseif api.delta?starts_with('-')>d-neg<#else>d-zero</#if>">${api.delta?html}</span>
                    </div>
                    <div class="v">
                      <span class="badge v-${api.verdict?html}">${api.verdictLabel?html}</span>
                      <span class="nd"><#if (api.diffCount gt 0)><b>${api.diffCount?c}</b><#else>0</#if> diff${(api.diffCount == 1)?then('','s')}<#if (api.ignoredCount gt 0)> · ${api.ignoredCount?c} ig</#if></span>
                    </div>
                  </div>

                  <#-- FAIL / INCONCLUSIVE 的逐字段差异默认可见；其余保持折叠，避免好用例刷屏（D5）。 -->
                  <div class="api-fields"<#if !(api.verdict == 'FAIL' || api.verdict == 'INCONCLUSIVE')> hidden</#if>>
                    <#if !api.hasBaseline><div class="absent">not captured in the baseline round</div></#if>
                    <#if !api.hasCandidate><div class="absent">not captured in the candidate round</div></#if>
                    <table class="tbl field-tbl">
                      <colgroup><col class="f-name"/><col/><col/></colgroup>
                      <thead>
                        <tr>
                          <th>Field</th>
                          <th>baseline · ${detail.baseline.runId?html}</th>
                          <th>candidate · ${detail.candidate.runId?html}</th>
                        </tr>
                      </thead>
                      <tbody>
                        <#list api.requestSections as s><@section s=s/></#list>
                        <#list api.responseSections as s><@section s=s/></#list>
                      </tbody>
                    </table>

                    <#-- 执行事实只在展开时给：接口行只留"变了没有"与"快慢" -->
                    <div class="facts">
                      <div class="k">Facts</div>
                      <div>
                        <span class="url">${api.baseUrl?html}</span><br/>
                        started <#if api.baseStartedAt?has_content>${api.baseStartedAt?html}<#else>—</#if>
                      </div>
                      <div>
                        <span class="url">${api.candUrl?html}</span><br/>
                        started <#if api.candStartedAt?has_content>${api.candStartedAt?html}<#else>—</#if>
                      </div>
                    </div>

                    <#if api.diffs?has_content>
                      <details class="diffs" data-diff-open="<#if api.verdict == 'FAIL' || api.verdict == 'INCONCLUSIVE'>true<#else>false</#if>"<#if api.verdict == 'FAIL' || api.verdict == 'INCONCLUSIVE'> open</#if>>
                        <summary>all field differences (${api.diffCount?c}<#if (api.ignoredCount gt 0)>, ${api.ignoredCount?c} ignored</#if>)</summary>
                        <table>
                          <thead><tr><th>Path</th><th>Type</th><th>Level</th><th>Class</th><th>Source</th><th>baseline</th><th>candidate</th></tr></thead>
                          <tbody>
                          <#list api.diffs as d>
                            <tr>
                              <td>${d.path?html}</td>
                              <td class="t">${d.type?html}</td>
                              <td><span class="flag <#if d.level == 'ERROR'>bad<#elseif d.level == 'IGNORE'>ig<#else>warn</#if>">${d.level?html}</span></td>
                              <td>${d.diffClass?html}</td>
                              <td>${d.policySource?html}</td>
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
            </td>
          </tr>
        </#list>
        </tbody>
      </table>
    <#else>
      <#-- 单轮：只有测试结果，没有比对列 -->
      <table class="tbl compact case-tbl single">
        <thead>
          <tr>
            <th>Case</th>
            <th class="num-cell">APIs</th>
            <th class="col-test">Test</th>
            <th class="col-open"></th>
          </tr>
        </thead>
        <tbody>
        <#list apiGroups as g>
          <tr class="case-row" data-case="${g.caseId?html}" data-count="${g.count?c}">
            <td>
              <span class="cname">${g.caseName?html}</span>
              <span class="csub"><#if g.baseFound>${g.baseDuration?html}<#else>${g.candDuration?html}</#if> · <span class="host-chip"><#if g.baseFound>${g.baseHost?html}<#else>${g.candHost?html}</#if></span></span>
            </td>
            <td class="num-cell">${g.count?c}</td>
            <td class="col-test">
              <#if g.baseFound><@testchip status=g.baseStatus inferred=g.baseStatusInferred!false/><#else><@testchip status=g.candStatus inferred=g.candStatusInferred!false/></#if>
            </td>
            <td class="col-open"><button type="button" class="btn sm js-open">Open →</button></td>
          </tr>
          <tr class="det-row" hidden>
            <td colspan="4">
              <div class="panel">
                <div class="panel-runs">
                  <span>
                    <span class="role-tag ${(onlySide == 'baseline')?then('base','cand')}">${onlySideLabel?html}</span>
                    <span class="cname">${detail[onlySide].runId?html}</span>
                    <span>test <@testchip status=(g.baseFound)?then(g.baseStatus,g.candStatus) inferred=(g.baseFound)?then(g.baseStatusInferred!false,g.candStatusInferred!false)/></span>
                    <span><#if g.baseFound>${g.baseDuration?html}<#else>${g.candDuration?html}</#if></span>
                    <span class="host-chip">${g.baseHost?html}</span>
                  </span>
                </div>

                <#list g.apis as api>
                  <div class="api single">
                    <div class="l1">
                      <span class="mth">${api.method?html}</span>
                      <span class="path">${api.basePath?html}${api.endpoint?html}</span>
                      <#if (api.occurrenceIndex gt 0)><span class="occ">#${api.occurrenceIndex?c}</span></#if>
                      <#if api.logicalCaseKey?has_content><span class="occ logical-key" title="stable logical case key">${api.logicalCaseKey?html}</span></#if>
                    </div>
                    <div class="l2">
                      <#if api.singleFound>
                        <span class="code">${api.singleCode?c}</span><span class="sep"> · </span>${api.singleElapsed?html}<span class="sep"> · </span>${api.singleBytes?c} B
                      <#else>
                        <span class="nil">not captured</span>
                      </#if>
                    </div>
                  </div>

                  <div class="api-fields"<#if !(api.verdict == 'FAIL' || api.verdict == 'INCONCLUSIVE')> hidden</#if>>
                    <table class="tbl field-tbl single">
                      <colgroup><col class="f-name"/><col/></colgroup>
                      <thead>
                        <tr>
                          <th>Field</th>
                          <th>value · ${detail[onlySide].runId?html}</th>
                        </tr>
                      </thead>
                      <tbody>
                        <#list api.requestSections as s><@section1 s=s/></#list>
                        <#list api.responseSections as s><@section1 s=s/></#list>
                      </tbody>
                    </table>

                    <div class="facts one">
                      <div class="k">Facts</div>
                      <div>
                        <span class="url">${api.singleUrl?html}</span><br/>
                        started <#if api.singleStartedAt?has_content>${api.singleStartedAt?html}<#else>—</#if>
                      </div>
                    </div>
                  </div>
                </#list>
              </div>
            </td>
          </tr>
        </#list>
        </tbody>
      </table>
    </#if>

    <#if !apiGroups?has_content>
      <p class="note">No API records were captured — check the run directory.</p>
    </#if>
  </div>

  <#if compare>
    <div class="card" data-section="diff-inventory">
      <h3>Field classification<span class="aside">three lists derived from diffClass · source tells why</span></h3>
      <#list diffLists as list>
        <section class="diff-list" data-diff-class="${list.diffClass?html}">
          <h4>${list.title?html} <span class="cnt">${list.count?c}</span></h4>
          <#if list.items?has_content>
            <table class="tbl">
              <thead><tr><th>Case</th><th>API</th><th>Path</th><th>Type</th><th>Source</th><th>baseline</th><th>candidate</th></tr></thead>
              <tbody>
              <#list list.items as item>
                <tr class="diff-item" data-diff-class="${list.diffClass?html}" data-policy-source="${item.policySource?html}">
                  <td>${item.caseName?html}</td>
                  <td>${item.method?html} ${item.endpoint?html}</td>
                  <td>${item.path?html}</td>
                  <td>${item.type?html}</td>
                  <td>${item.policySource?html}</td>
                  <td>${item.baseline?html}</td>
                  <td>${item.candidate?html}</td>
                </tr>
              </#list>
              </tbody>
            </table>
          <#else>
            <p class="note">None recorded.</p>
          </#if>
        </section>
      </#list>
    </div>
  </#if>

  <#-- 用例结果分层：与 API 契约差异完全独立的四态汇总 + 跨轮结果 diff（评审 #89）。
       data-case-result-layer / data-result-class 是契约锚点，供报告测试直接断言。 -->
  <div class="card" data-section="case-results"
       data-case-result-layer="<#if caseResults.outcomeAvailable>independent<#else>unavailable</#if>">
    <h3>Case results <span class="aside">test outcome layer · independent from API contract diffs</span></h3>
    <#if !caseResults.outcomeAvailable>
      <p class="note" data-case-result-unavailable>No runner outcome captured (${caseResults.inferredCases?c} evidence-only case<#if (caseResults.inferredCases != 1)>s</#if> excluded); case-result comparison not applicable.</p>
    <#else>
    <table class="tbl">
      <thead><tr><th>Result</th><th>Baseline</th><th>Candidate</th></tr></thead>
      <tbody>
        <#list ['pass','fail','skip','error','unknown'] as r>
          <tr data-case-result="${r}">
            <td>${r?cap_first}</td>
            <td>${caseResults.baseline[r]?c}</td>
            <td>${caseResults.candidate[r]?c}</td>
          </tr>
        </#list>
        <tr data-case-result="total">
          <th>Total</th><td>${caseResults.baseline.total?c}</td><td>${caseResults.candidate.total?c}</td>
        </tr>
      </tbody>
    </table>
    </#if>
    <#if compare && caseResults.outcomeAvailable>
      <h4>Case result changes <span class="aside">aligned by stable case key</span></h4>
      <#if caseResultDiffs?has_content>
        <table class="tbl">
          <thead><tr><th>Case</th><th>Baseline</th><th>Candidate</th><th>Classification</th></tr></thead>
          <tbody>
            <#list caseResultDiffs as d>
              <tr data-result-class="${d.category?html}">
                <td>${d.caseKey?html}</td>
                <td>${d.baseline?html}</td>
                <td>${d.candidate?html}</td>
                <td>${d.categoryLabel?html}</td>
              </tr>
            </#list>
          </tbody>
        </table>
      <#else>
        <p class="note">No case result differences recorded.</p>
      </#if>
    <#elseif caseResults.outcomeAvailable>
      <p class="note">Single round: no cross-round case result comparison.</p>
    </#if>
  </div>

  <footer>API migration report · schema ${schemaVersion?html} · offline capable (no server required)</footer>
</div>

<script>
(function () {
  var table = document.querySelector('table.case-tbl');
  if (!table) { return; }
  var body = table.querySelector('tbody');
  var verdictSel = table.querySelector('select[aria-label="Filter by verdict"]');
  var diffSel = table.querySelector('select[aria-label="Filter by differences"]');
  var resetBtn = table.querySelector('.flt-reset');
  var countEl = table.querySelector('.flt-count');
  var rows = [].slice.call(body.querySelectorAll('tr.case-row'));
  var total = rows.length;

  function closeRow(tr) {
    tr.classList.remove('is-open');
    var btn = tr.querySelector('.js-open');
    if (btn) { btn.textContent = 'Open →'; }
    var det = tr.nextElementSibling;
    if (det && det.classList.contains('det-row')) { det.hidden = true; }
  }

  function openRow(tr) {
    tr.classList.add('is-open');
    var btn = tr.querySelector('.js-open');
    if (btn) { btn.textContent = 'Close'; }
    var det = tr.nextElementSibling;
    if (det && det.classList.contains('det-row')) { det.hidden = false; }
  }

  function applyFilter() {
    var v = verdictSel ? verdictSel.value : 'all';
    var d = diffSel ? diffSel.value : 'all';
    var shown = 0;
    rows.forEach(function (tr) {
      var ok = true;
      if (v !== 'all' && tr.getAttribute('data-verdict') !== v) { ok = false; }
      var blocking = Number(tr.getAttribute('data-blocking') || 0);
      var warn = Number(tr.getAttribute('data-warn') || 0);
      if (d === 'blocking' && blocking <= 0) { ok = false; }
      if (d === 'volatile' && !(blocking === 0 && warn > 0)) { ok = false; }
      if (d === 'clean' && (blocking > 0 || warn > 0)) { ok = false; }
      tr.hidden = !ok;
      if (!ok) { closeRow(tr); }
      if (ok) { shown++; }
    });
    if (countEl) { countEl.textContent = shown + ' / ' + total; }
    if (resetBtn) { resetBtn.disabled = (v === 'all' && d === 'all'); }
  }

  rows.forEach(function (tr) {
    tr.addEventListener('click', function (e) {
      if (e.target.closest('a')) { return; }
      if (tr.classList.contains('is-open')) { closeRow(tr); } else { openRow(tr); }
    });
  });

  // 接口块：点一次展开该接口的逐字段对照（不再冒泡去关掉整张 case 面板）
  [].slice.call(body.querySelectorAll('.api')).forEach(function (api) {
    api.addEventListener('click', function (e) {
      if (e.target.closest('a, button, summary')) { return; }
      e.stopPropagation();
      var fields = api.nextElementSibling;
      if (!fields || !fields.classList.contains('api-fields')) { return; }
      var open = fields.hidden;
      fields.hidden = !open;
      api.classList.toggle('is-open', open);
    });
  });

  if (verdictSel) { verdictSel.addEventListener('change', applyFilter); }
  if (diffSel) { diffSel.addEventListener('change', applyFilter); }
  if (resetBtn) {
    resetBtn.addEventListener('click', function () {
      if (verdictSel) { verdictSel.value = 'all'; }
      if (diffSel) { diffSel.value = 'all'; }
      applyFilter();
    });
  }
  applyFilter();
})();
</script>
</body>
</html>