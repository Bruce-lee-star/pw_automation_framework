<#--
  feature 详情页 —— Overview → Feature → Scenario 两级下钻。
  统计区与总览页一致：构成 / 结果 / 耗时（均用本 feature 自己的数据：durationBuckets / timings），
  并拆成 Overview / Rerun 两个 tab：Rerun 只列本 feature 在各轮被重跑的 case 及成功/失败
  （数据由 FeatureHtmlRenderer 按本 feature 重算，模板复用 rerun.ftl）。
  场景表仍用 ×N 角标定位被重跑的用例。
-->
<#import "macros.ftl" as m/>
<#import "rerun.ftl" as rerun/>
<#-- 轮次独立页从 Rerun R<n> 下钻进来，返回也要回到那一轮（hash 由 tabScript 解析）。
     R1 是首跑、没有轮次 tab，仍按普通 feature 页回 Overview。 -->
<#assign backLink = "index.html">
<#assign backLabel = "overview">
<#assign crumbLabel = "Overview">
<#if round?? && round gt 1>
  <#assign backLink = "index.html#rerun-R" + round?c>
  <#assign backLabel = "rerun R" + round?c>
  <#assign crumbLabel = "Rerun R" + round?c>
</#if>
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8"/>
    <meta name="viewport" content="width=device-width, initial-scale=1"/>
    <#if baseHref?? && baseHref?has_content><base href="${baseHref}"></#if>
    <title>${featureName?html} · Feature</title>
    <link rel="icon" type="image/svg+xml" href="assets/favicon.svg"/>
    <link rel="stylesheet" href="assets/report-v2.css"/>
    <style>
        /* feature 页头部（KPI 条）——与 overview 的 .kpis 同源，仅列数改为 4 */
        .feature-title { font-size:20px; margin:12px 0 16px; }
        .kpis-4 { grid-template-columns:repeat(4,1fr); }
        @media (max-width:1020px) { .kpis-4 { grid-template-columns:repeat(2,1fr); } }
    </style>
</head>
<body>

<div class="topbar">
  <#-- 三栏与 per-case / overview 完全一致：左=返回、中=报告名、右=空占位（保持标题真正居中）。
       2026-10-22 用户要求：feature 顶部不要 "route_testbed_e2e · 18 scenarios" 与 "reportVersion 1"
       ——概要改由下方 KPI 条承载（与 overview 同款），版本只留页脚。 -->
  <div class="topbar-side"><a href="${backLink?html}">← back to ${backLabel?html}</a></div>
  <div class="topbar-title">${projectName?html}</div>
  <#-- 2026-10-22 用户要求"三个 report 都要在顶部显示生成/开始/结束时间"：
       左侧保留返回链接，时间信息放右侧（与 index 左右对称、不挤压标题）。 -->
  <div class="topbar-side is-right">
    <div class="topbar-stack">
      <span class="topbar-ver">Generated at ${run.generatedAt?html}</span>
      <#-- 与 index / per-case 同口径：Started = 本 feature 最早一轮开始，Ended = 最晚一轮结束。
           rerun 信息不再占顶栏（与 2026-11-20 index 决策一致），改由下方 Statistics 卡的 Rerun tab 承载。
           2026-11-28 与 index 同步：Started / Ended 分两行，单行过长会挤压中间的标题列。 -->
      <span class="topbar-ver">Started ${run.startedAt?html}</span>
      <span class="topbar-ver">First round ended ${run.endedAt?html}</span>
      <#-- CI / 构建链接：仅 Jenkins / GitLab CI 运行（存在 BUILD_URL 或 JOB_NAME+BUILD_NUMBER）时渲染。
           企业级状态条风格 pill；有构建 URL 才包 <a>（target=_blank + rel=noopener 防反向标签页劫持）。 -->
      <#if ci?? && ci.present>
        <#if ci.url??>
          <a class="topbar-build" href="${ci.url?html}" target="_blank" rel="noopener noreferrer"
             title="Open build in ${ci.ciName?html}"><@m.ciBadge ci/></a>
        <#else>
          <span class="topbar-build"><@m.ciBadge ci/></span>
        </#if>
      </#if>
    </div>
  </div>
</div>

<div class="wrap">

<#-- 面包屑放在 tab 之外：切到 Rerun 页时也要知道当前是哪个 feature
     （feature 名与 KPI 磁贴属 Overview 内容，留在 pane 内）。 -->
<div class="crumbs"><a href="${backLink?html}">${crumbLabel?html}</a><span class="sep">›</span><b>${featureName?html}</b><#if roundLabel?? && roundLabel?has_content> <span class="badge b-rerun">${roundLabel?html}</span></#if></div>

<#-- 页面级 Tab（2026-11-29 与 index 同步）：Overview | Rerun；无重跑时不出 tab 栏。 -->
<div class="page-tabs" data-tab-group>
  <#if rerunRounds?has_content>
    <div class="tab-bar" role="tablist" aria-label="Report sections">
      <button type="button" class="tab-btn is-active" role="tab" data-tab="stats" aria-selected="true">Overview</button>
      <button type="button" class="tab-btn" role="tab" data-tab="rerun" aria-selected="false">Rerun<span class="tab-count"<#if rerunCountCapped> title="${rerunCountTotal} rerun rounds"</#if>>${rerunCount}</span></button>
    </div>
  </#if>
  <div class="tab-pane is-active" data-tab="stats">

  <#-- 头部改为 KPI 条（2026-10-22 用户反馈"上方不好看、且与下方统计挤在一起"）：
       原方案是「左标题 + 右一个 24px 大号通过率」，大号数字悬在卡片右侧既空又压不住版面，
       还和下面的 Statistics 卡贴在一起看不出分层。改用与 overview 完全同款的 KPI 磁贴，
       概要一眼可读，且与 Statistics 之间有明确的卡片分隔。 -->
  <div class="card">
    <h2 class="feature-title">${featureName?html}<#if roundLabel?? && roundLabel?has_content> <span class="badge b-rerun">${roundLabel?html}</span></#if></h2>
    <div class="kpis kpis-4">
      <div class="kpi" style="--c:var(--primary)">
        <div class="label">Scenarios</div><div class="num">${scenarioCount}</div>
        <div class="pct">in this feature</div>
      </div>
      <div class="kpi" style="--c:var(--success)">
        <div class="label">Passed</div><div class="num" style="color:var(--success)">${passCount}</div>
        <div class="pct">${passPct}% of scenarios</div>
      </div>
      <div class="kpi" style="--c:var(--failure)">
        <div class="label">Issues</div><div class="num" style="color:var(--failure)">${issueCount}</div>
        <div class="pct">${failCount} failed · ${errorCount} error · ${pendingCount} pending</div>
      </div>
      <div class="kpi" style="--c:var(--success)">
        <div class="label">Pass rate</div><div class="num" style="color:var(--success)">${passRate}%</div>
        <div class="pct">${passCount} / ${scenarioCount}</div>
      </div>
    </div>
  </div>

  <!-- 统计信息：构成 / 结果 / 耗时，合并为一个模块；rerun 明细收进单独 tab -->
  <div class="card">
    <#-- 2026-11-28 与 index 同步：删除标题右上的 "composition · results · execution time"，
         与下方三块图表标题重复，且卡片首行不是这三块。 -->
    <h3><span class="icon"></span>Statistics</h3>
    <#-- 2026-11-29 与 index 同步：Rerun 提升为页面级 tab（单独一页），这里只剩运行级统计，
         不再有内层 tab，页面上也不会出现两层外观相同的 tab 栏。 -->
        <div class="stats-grid">
          <div class="stat-block composition-block">
            <div class="stat-title">Automated vs Manual</div>
            <#-- 与右侧 Result distribution 用同一套排版（dist-list 行 + stack-bar 进度条），
                 两块才能行对齐、都有进度条（2026-10-22 用户要求）。 -->
            <div class="donut-box">
              <@m.donut mixSegments scenarioCount "${autoPct}%" "automated"/>
              <ul class="dist-list">
                <li><span class="dot" style="background:#3b82f6"></span>Automated<span class="n">${autoCount}</span><span class="pct2">${autoPct}%</span></li>
                <li><span class="dot" style="background:#0d9488"></span>Manual<span class="n">${manualCount}</span><span class="pct2">${manualPct}%</span></li>
              </ul>
            </div>
            <div class="stack-bar">
              <#if scenarioCount gt 0>
                <i style="width:${autoPct}%;background:#3b82f6"></i>
                <i style="width:${manualPct}%;background:#0d9488"></i>
              </#if>
            </div>
          </div>
          <div class="stat-block result-block">
            <div class="stat-title">Result distribution</div>
            <div class="donut-box">
              <@m.donut resultSegments scenarioCount "${passRate}%" "pass rate"/>
              <ul class="dist-list">
                <li><span class="dot" style="background:#16a34a"></span>Passed<span class="n">${passCount}</span><span class="pct2">${passPct}%</span></li>
                <li><span class="dot" style="background:#dc2626"></span>Failed<span class="n">${failCount}</span><span class="pct2">${failPct}%</span></li>
                <li><span class="dot" style="background:#ea580c"></span>Error<span class="n">${errorCount}</span><span class="pct2">${errorPct}%</span></li>
                <li><span class="dot" style="background:#d97706"></span>Pending<span class="n">${pendingCount}</span><span class="pct2">${pendingPct}%</span></li>
              </ul>
            </div>
            <div class="stack-bar">
              <#if scenarioCount gt 0>
                <i style="width:${passPct}%;background:#16a34a"></i>
                <i style="width:${failPct}%;background:#dc2626"></i>
                <i style="width:${errorPct}%;background:#ea580c"></i>
                <i style="width:${pendingPct}%;background:#d97706"></i>
              </#if>
            </div>
          </div>
          <div class="stat-block duration-block">
            <div class="stat-title">Duration distribution</div>
            <@m.histogram durationBuckets scenarioCount/>
          </div>
          <div class="stat-block timing-block">
            <div class="stat-title">Execution timing</div>
            <@m.timingSummary timings/>
          </div>
        </div>
  </div>

  <div class="card">
    <h3><span class="icon"></span>Scenarios (${scenarioCount})<span class="aside">click a row to open its detail page</span></h3>
    <table class="tbl">
      <thead>
        <tr>
          <th style="width:128px">Result</th><th>Scenario</th>
          <#-- 2026-11-29 用户要求：per feature 直接给出每轮成败（轮次 chip），不用切到
               Statistics → Rerun 再去猜。Outcome 与 Result 重复，已删。 -->
          <#if showAttempts>
            <th style="width:190px">Attempts <span class="sub">· outlined = this round</span></th>
          </#if>
          <th style="width:110px">Type</th>
          <#-- Duration 可排序：点击在升/降序间切换 -->
          <#-- 宽度 80 → 130：表头筛选行在该列放「命中数 + Reset」两个控件（2026-10-22） -->
          <th class="num-cell sortable" id="sort-duration" style="width:130px;cursor:pointer" title="Sort by duration">Duration &#8597;</th>
        </tr>
        <#-- 表头筛选（2026-10-22 用户要求）：Result / Scenario / Type 直接在列头筛选，
             去掉原先与表格脱节、且缺少 Scenario 维度的上方工具栏。
             同日晚些调整：Scenario 与 index 的 Feature 一致改为「列出全部名字、选一个」，
             并在最右列提供 Reset（一键清空所有条件）。 -->
        <tr class="filter-row">
          <th>
            <select id="flt-result" aria-label="Filter by result">
              <option value="all">All results</option>
              <option value="bad">Issues only</option>
              <option value="pass">Passed only</option>
            </select>
          </th>
          <th>
            <select id="flt-scenario" aria-label="Filter by scenario">
              <option value="all">All scenarios</option>
              <#list scenarios as s><option value="${s.name?html}">${s.name?html}</option></#list>
            </select>
          </th>
          <#if showAttempts>
            <th>
              <select id="flt-attempts" aria-label="Filter by attempts">
                <option value="all">Any attempts</option>
                <#list attemptCounts as n><option value="${n?c}">${n?c} attempt<#if n gt 1>s</#if></option></#list>
              </select>
            </th>
          </#if>
          <th>
            <select id="flt-type" aria-label="Filter by type">
              <option value="all">All types</option>
              <option value="auto">Automated</option>
              <option value="manual">Manual</option>
            </select>
          </th>
          <th class="num-cell">
            <div class="flt-actions">
              <span class="sub flt-count" id="shown"></span>
              <button type="button" class="flt-reset" id="flt-reset">Reset</button>
            </div>
          </th>
        </tr>
      </thead>
      <tbody id="sc-body">
      <#list scenarios as s>
        <tr class="sc-row clickable" data-result="${s.resultKey}" data-auto="<#if s.auto>1<#else>0</#if>" data-name="${s.name?html}" data-duration="${s.durationMs?c}"<#if showAttempts> data-attempts="${s.attemptCount}"</#if>>
          <td><span class="result-mark"><span class="badge b-${s.resultKey}">${s.resultLabel}</span><#if s.rerun><span class="att-total" title="${s.attempt} executions including reruns">×${s.attempt}</span></#if></span></td>
          <#-- 用真实锚点承载整行跳转：内联 onclick 会被 Jenkins 的 CSP/sandbox 拦掉，
               点击整行毫无反应（2026-10-23 用户反馈）。锚点不依赖 JS、可键盘聚焦。 -->
          <td class="link-cell"><a class="row-link" href="${s.link}"><span class="link">${s.name?html}</span><span class="link-arrow">→</span><#if s.isOutline> <span class="sub">(${s.exampleCount} examples)</span></#if></a></td>
          <#if showAttempts>
            <#-- 只画「当前轮前后各 5 轮」：轮次很多时全量 chip 会把行撑爆且看不出当前轮在哪。
                 被省掉的区间用虚线省略 chip 标注（R1–R3），总轮次仍在 data-attempts 与 tooltip 里。
                 窗口化时两侧加箭头：在同一个 ±5 窗口上前后翻页（全量历史压缩在 data-att-history），
                 与 Rerun 页轮次 tab 的箭头是同一套手感；筛选只看 data-attempts，翻页不改变筛选结果。 -->
            <td class="att-cell"><span class="att-track"<#if s.attemptWindowed> data-att-track data-att-history="${s.attemptsCode}" data-att-anchor="${s.attemptAnchor?c}" data-att-radius="${s.attemptWindowRadius?c}" data-att-total="${s.attemptCount?c}"</#if>><#if s.attemptWindowed><button type="button" class="att-nav is-prev" data-att-step="-1" aria-label="Earlier attempts" title="Earlier attempts"<#if s.attemptsOmittedBefore == 0> disabled</#if>>‹</button></#if><span class="att-chips"<#if s.attemptWindowed> data-att-chips</#if>><#if s.attemptsOmittedBefore gt 0><span class="att-chip is-gap" title="${s.attemptsOmittedBeforeLabel} omitted · ${s.attemptCount} attempts total">…</span><i class="att-link" aria-hidden="true"></i></#if><#list s.attempts as a><span class="att-chip<#if a.pass> is-pass<#else> is-fail</#if><#if a.current> is-current</#if>" title="${a.label}: ${a.resultKey}">${a.round}</span><#if a?has_next><i class="att-link" aria-hidden="true"></i></#if></#list><#if s.attemptsOmittedAfter gt 0><i class="att-link" aria-hidden="true"></i><span class="att-chip is-gap" title="${s.attemptsOmittedAfterLabel} omitted · ${s.attemptCount} attempts total">…</span></#if></span><#if s.attemptWindowed><button type="button" class="att-nav is-next" data-att-step="1" aria-label="Later attempts" title="Later attempts"<#if s.attemptsOmittedAfter == 0> disabled</#if>>›</button></#if></span></td>
          </#if>
          <td><#if s.auto><span class="badge b-auto">automated</span><#else><span class="badge b-manual">manual</span></#if></td>
          <td class="num-cell sub"><#if s.durationSec?has_content>${s.durationSec}s<#else>—</#if></td>
        </tr>
      </#list>
      </tbody>
    </table>
  </div>

  </div><#-- /Overview pane -->

  <#if rerunRounds?has_content>
    <div class="tab-pane" data-tab="rerun">
      <@rerun.panel rerunRounds rerunOverview rerunAxisTicks "feature" attemptRounds rerunCount/>
    </div>
  </#if>
</div>

  <footer>Feature page · reportVersion ${reportVersion}</footer>
</div>

<script>
/* 表头筛选：Result / Scenario / Attempts / Type + Reset。
   Attempts 只在发生过重跑时出现；无重跑时元素不存在，走 all 分支即可。
   与 index.html 的 Feature overview 同一套交互与视觉（列内筛选、末尾 Reset）。 */
(function () {
    var r = document.getElementById('flt-result');
    var q = document.getElementById('flt-scenario');
    var t = document.getElementById('flt-type');
    var a = document.getElementById('flt-attempts');
    var resetEl = document.getElementById('flt-reset');
    var rows = [].slice.call(document.querySelectorAll('#sc-body tr.sc-row'));
    var shownEl = document.getElementById('shown');
    var selects = [r, q, t, a];
    function apply() {
        var rv = r ? r.value : 'all';
        var qv = q ? q.value : 'all';
        var tv = t ? t.value : 'all';
        var av = a ? a.value : 'all';
        var shown = 0;
        rows.forEach(function (tr) {
            var res = tr.getAttribute('data-result');
            var auto = tr.getAttribute('data-auto');
            var ok = true;
            if (rv === 'bad' && ['PASS', 'SKIPPED', 'IGNORED'].indexOf(res) >= 0) { ok = false; }
            if (rv === 'pass' && res !== 'PASS') { ok = false; }
            if (tv === 'auto' && auto !== '1') { ok = false; }
            if (tv === 'manual' && auto !== '0') { ok = false; }
            if (qv !== 'all' && tr.getAttribute('data-name') !== qv) { ok = false; }
            if (av !== 'all' && tr.getAttribute('data-attempts') !== av) { ok = false; }
            tr.style.display = ok ? '' : 'none';
            if (ok) { shown++; }
        });
        if (shownEl) { shownEl.textContent = shown + ' / ' + rows.length; }
        if (resetEl) {
            resetEl.disabled = rv === 'all' && qv === 'all' && tv === 'all' && av === 'all';
        }
    }
    selects.forEach(function (el) {
        if (!el) { return; }
        el.addEventListener('change', apply);
    });
    if (resetEl) {
        resetEl.addEventListener('click', function () {
            selects.forEach(function (el) { if (el) { el.value = 'all'; } });
            apply();
        });
    }
    apply();
})();
/* Duration 列排序：升/降序切换、按 data-duration 数值比较。 */
(function () {
    var th = document.getElementById('sort-duration');
    var body = document.getElementById('sc-body');
    if (!th || !body) { return; }
    var asc = null;
    th.addEventListener('click', function () {
        asc = (asc === null) ? true : !asc;
        var rows = [].slice.call(body.querySelectorAll('tr.sc-row'));
        rows.sort(function (a, b) {
            var x = Number(a.getAttribute('data-duration') || 0);
            var y = Number(b.getAttribute('data-duration') || 0);
            return asc ? x - y : y - x;
        });
        rows.forEach(function (row) { body.appendChild(row); });
        th.innerHTML = 'Duration ' + (asc ? '&#8593;' : '&#8595;');
    });
})();
/* Attempts 时间线翻页：服务端只画当前轮 ±5 轮，两侧箭头在同一个窗口上前后移动。
   全量历史压缩在 [data-att-history]（"1:F|2:P"），所以翻页不需要重新请求、也不把
   几十个 chip 全塞进行里。筛选（Result / Scenario / Attempts / Type）读的是
   data-attempts = 真实总轮次，翻页不会改变筛选口径，被筛掉的行也不会被画出来。 */
(function () {
    function parseHistory(raw) {
        if (!raw) { return []; }
        return raw.split('|').map(function (pair) {
            var parts = pair.split(':');
            return { round: Number(parts[0]), pass: parts[1] === 'P' };
        });
    }
    function node(tag, cls, text) {
        var el = document.createElement(tag);
        if (cls) { el.className = cls; }
        if (text !== undefined) { el.textContent = text; }
        return el;
    }
    function separator() {
        var el = node('i', 'att-link');
        el.setAttribute('aria-hidden', 'true');
        return el;
    }
    function gapChip(from, to, total) {
        var label = from === to ? 'R' + from : 'R' + from + '–R' + to;
        var el = node('span', 'att-chip is-gap', '…');
        el.title = label + ' omitted · ' + total + ' attempts total';
        return el;
    }
    function render(track) {
        var box = track.querySelector('[data-att-chips]');
        if (!box) { return; }
        var history = track.attHistory;
        var radius = Number(track.getAttribute('data-att-radius')) || 5;
        var total = Number(track.getAttribute('data-att-total')) || history.length;
        var from = track.attCenter - radius;
        var to = track.attCenter + radius;
        var visible = history.filter(function (h) { return h.round >= from && h.round <= to; });
        var before = history.filter(function (h) { return h.round < from; });
        var after = history.filter(function (h) { return h.round > to; });
        while (box.firstChild) { box.removeChild(box.firstChild); }
        if (before.length) {
            box.appendChild(gapChip(before[0].round, before[before.length - 1].round, total));
            box.appendChild(separator());
        }
        visible.forEach(function (h, i) {
            // 描边只认「真正查看的这一轮」，翻页后不跟着窗口中心跑，否则会被读成本轮结果。
            var chip = node('span', 'att-chip ' + (h.pass ? 'is-pass' : 'is-fail')
                    + (h.round === track.attCurrent ? ' is-current' : ''), h.round);
            chip.title = 'R' + h.round + ': ' + (h.pass ? 'PASS' : 'FAILURE');
            box.appendChild(chip);
            if (i < visible.length - 1) { box.appendChild(separator()); }
        });
        if (after.length) {
            box.appendChild(separator());
            box.appendChild(gapChip(after[0].round, after[after.length - 1].round, total));
        }
        var prev = track.querySelector('.att-nav.is-prev');
        var next = track.querySelector('.att-nav.is-next');
        if (prev) { prev.disabled = before.length === 0; }
        if (next) { next.disabled = after.length === 0; }
    }
    [].slice.call(document.querySelectorAll('[data-att-track]')).forEach(function (track) {
        track.attHistory = parseHistory(track.getAttribute('data-att-history'));
        track.attCurrent = Number(track.getAttribute('data-att-anchor')) || 0;
        track.attCenter = track.attCurrent;
        if (!track.attHistory.length) { return; }
        var radius = Number(track.getAttribute('data-att-radius')) || 5;
        var first = track.attHistory[0].round;
        var last = track.attHistory[track.attHistory.length - 1].round;
        [].slice.call(track.querySelectorAll('.att-nav')).forEach(function (btn) {
            btn.addEventListener('click', function () {
                var step = Number(btn.getAttribute('data-att-step')) || 1;
                // 只有窗口中心跟着箭头走，停在历史首/末轮，避免翻出空窗口。
                track.attCenter = Math.min(Math.max(track.attCenter + step * radius, first), last);
                render(track);
            });
        });
        render(track);
    });
})();
</script>
<@m.tabScript/>
</body>
</html>
