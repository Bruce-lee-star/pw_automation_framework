<#--
  rerun.ftl —— Rerun 页（index / feature 的页面级 Rerun tab 共用，2026-11-29 四次重设计）。

  用户口径（2026-11-29 第四轮）：Rerun 与 index 的 Overview 视觉差距太大，要"同源"——
  不是长得像，而是用同一批构件：
    · 轮内 KPI 用 macros.ftl 的 .kpis/.kpi（Overview 首屏那一排）；
    · 分区用 .card + h3.icon + .aside（Statistics / Feature overview 同款）；
    · feature 列表用 .tbl + .bar-mini + .btn.sm（Feature overview 同款）。
  上一版自造了 8 格指标带、自定义 feature 网格和悬浮按钮，与 Overview 完全不同源，
  本次全部替换；信息结构（横向柱 / 轮次 tab / feature → case 下钻）保持不变。

  页面结构（与 index.ftl 的 Overview 对应）：
    1. Card "Rounds"          跨轮横向柱：一轮一行，条内 Passed/Failed + 通过率，行内带耗时/起止时刻；
                              条下方是 case 数横轴（刻度随最长条动态变化）；非首跑行点击 = 切到该轮 tab；
    2. 轮次 tab               R2…Rn（首跑不属于 rerun，只有总览条里有 R1 基线）；
    3. 轮内 KPI 卡            .kpis/.kpi，口径全部换成该轮（耗时放在 Feature overview 副标题，不单开卡）；
    4. Card "Feature overview" 与 Overview 同一张 .tbl：feature 行可展开，展开行里是该 feature 的
                              case 表（attempt 时间线 / 本轮结论 / 耗时 / 打开），case 落该轮 per-case 页。

  数据（ReportView）：
    rounds[]   = {round,label,featureCount,caseCount,passCount,failCount,passPct,failPct,
                  fixedCount,stillFailCount,regressedCount,durationText,windowText,
                  startText,endText,startClock,endClock,avgText,wallText,features[]}
    features[] = {featureKey,feature,link,cases[],passCount,failCount,caseCount,passPct,failPct}
    cases[]    = {name,resultKey,resultLabel,pass,link,durationMs,durationText,attempts,
                  history[],stateKey,stateLabel}
    history[]  = {round,label,resultKey,pass,current}
    overview[] = ReportView.attemptBuckets：{attempt,short,first,label,pass,fail,total,
                  passAxisPct,failAxisPct,axisMax,fillPct,pctOutside,ratePct,failRatePct,
                  startText,endText,clockText,durationText,...}
                 —— 含首跑 R1，与 rounds 同源同口径；条宽与横轴共用 axisMax。
    ticks[]    = ReportView.rerunAxisTicks(rerunOverview)：{value,label,pct}，横轴刻度（0/中点/上限）。
-->

<#-- 横条的行内容。单独拆出来，是因为首跑行是 <div>（无 tab 可切）、重跑行是 <a>：
     两种外壳共用同一份格子，避免两处各写一遍导致列宽/字段漂移。
     条宽用 passAxisPct/failAxisPct（与底部横轴同分母），通过率标签贴在条尾
     （用户 2026-11-29 要求"百分比显示在进度条上"）；条快铺满时 pctOutside=false，
     标签翻到条内右侧、只靠字色区分（不垫底色，否则会被读成一段条）。 -->
<#macro rrBarBody o>
  <span class="rr-bar-label">
    <b>${o.short}</b>
    <#if o.first><em class="rr-tag">first run</em></#if>
  </span>
  <span class="rr-bar-track">
    <i class="rr-bar-seg is-pass" style="width:${o.passAxisPct}%" aria-hidden="true"></i>
    <i class="rr-bar-seg is-fail" style="width:${o.failAxisPct}%" aria-hidden="true"></i>
    <b class="rr-bar-pct<#if !o.pctOutside> is-inside</#if>" style="--rr-fill:${o.fillPct}%">${o.ratePct}%</b>
  </span>
  <span class="rr-bar-nums" title="${o.failRatePct}% of this round failed"><b class="is-pass">${o.pass}</b><span class="sep">/</span><b class="is-fail">${o.fail}</b></span>
  <span class="rr-bar-dur">${o.durationText?html}</span>
  <span class="rr-bar-window">${o.clockText?html}</span>
</#macro>

<#-- 轮内 KPI：与 Overview 首屏同一套 .kpis/.kpi，只是数字换成该轮口径。
     不放 Duration：耗时是「这一轮何时跑、跑了多久」的上下文，写在下方 Feature overview
     的副标题里（跨轮总览条的行内也各带一份），单开一张 30px 的卡只占位置。 -->
<#macro rrRoundKpis r>
<div class="kpis rr-kpis">
  <div class="kpi" style="--c:var(--primary)">
    <div class="label">Scenarios</div><div class="num">${r.caseCount}</div>
    <div class="pct">in ${r.label} · ${r.featureCount} feature<#if r.featureCount != 1>s</#if></div>
  </div>
  <div class="kpi" style="--c:var(--success)">
    <div class="label">Passed</div><div class="num" style="color:var(--success)">${r.passCount}</div>
    <div class="pct">${r.passPct}%</div>
  </div>
  <div class="kpi" style="--c:var(--failure)">
    <div class="label">Failed</div><div class="num" style="color:var(--failure)">${r.failCount}</div>
    <div class="pct">${r.failPct}% · ${r.stillFailCount} still failing</div>
  </div>
  <div class="kpi" style="--c:var(--manual)">
    <div class="label">Fixed</div><div class="num" style="color:var(--manual)">${r.fixedCount}</div>
    <div class="pct">${r.regressedCount} regressed</div>
  </div>
  <div class="kpi" style="--c:var(--success)">
    <div class="label">Pass rate</div><div class="num" style="color:var(--success)">${r.passPct}%</div>
    <div class="pct">${r.passCount} / ${r.caseCount}</div>
  </div>
</div>
</#macro>

<#-- 轮内 feature 表：列与 Overview 的 Feature overview 一致（去掉本运行无关的自动化构成）。
     feature 行可展开 → 紧跟的一行是折叠容器，里面才是该 feature 的 case 表。 -->
<#macro rrFeatureTable r>
<table class="tbl rr-feat-tbl">
  <thead>
    <tr>
      <th>Feature</th>
      <th class="num-cell">Scenarios</th>
      <th class="num-cell">Passed</th>
      <th class="num-cell">Failed</th>
      <th>Pass rate</th>
      <th class="num-cell" style="width:130px"></th>
    </tr>
  </thead>
  <tbody>
    <#list r.features as f>
      <#local key = "${r.round}-${f?index}">
      <tr class="clickable rr-feat-row<#if f?is_first> is-open</#if>">
        <td class="link-cell">
          <button type="button" class="rr-expand" data-rr-feat="${key}"
                  title="Show this feature's cases"
                  aria-expanded="<#if f?is_first>true<#else>false</#if>">
            <span class="rr-caret" aria-hidden="true"></span>${f.feature?html}
          </button>
        </td>
        <td class="num-cell">${f.caseCount}</td>
        <td class="num-cell" style="color:var(--success)">${f.passCount}</td>
        <td class="num-cell" style="color:var(--failure)">${f.failCount}</td>
        <td>
          <div class="bar-mini">
            <i style="width:${f.passPct}%;background:var(--success)"></i><i style="width:${f.failPct}%;background:var(--failure)"></i>
          </div>${f.passPct}%
        </td>
        <td class="rr-open"><a class="btn sm" href="${f.link?html}">Open →</a></td>
      </tr>
      <tr class="rr-cases<#if !f?is_first> is-collapsed</#if>" data-rr-cases="${key}">
        <td colspan="6">
          <#-- 滚动容器：块级 overflow 的 min-content 为 0，内层表格再宽也不会把外层表/整页顶宽。 -->
          <div class="rr-cases-scroll">
          <table class="tbl rr-table">
            <thead>
              <tr>
                <th>Scenario</th>
                <th class="rr-hist-head">Attempts<span class="rr-hint">outlined = this round</span></th>
                <th>Outcome</th>
                <th class="num-cell">Duration</th>
                <th class="rr-open-head"></th>
              </tr>
            </thead>
            <tbody>
              <#list f.cases as c>
                <tr class="rr-row<#if !c.pass> is-fail</#if>">
                  <td class="rr-case-cell">
                    <a class="rr-case-name" href="${c.link?html}">${c.name?html}</a>
                  </td>
                  <td>
                    <div class="rr-track">
                      <#list c.history as h>
                        <span class="rr-chip<#if h.pass> is-pass<#else> is-fail</#if><#if h.current> is-current</#if>"
                              title="${h.label} · ${h.pass?then('Passed', 'Failed')}">${h.round}</span>
                      </#list>
                    </div>
                  </td>
                  <td><span class="rr-state is-${c.stateKey}">${c.stateLabel}</span></td>
                  <td class="num-cell rr-dur"><#if c.durationMs gt 0>${c.durationText?html}<#else>—</#if></td>
                  <td class="rr-open"><a class="btn sm" href="${c.link?html}">Open →</a></td>
                </tr>
              </#list>
            </tbody>
          </table>
          </div>
        </td>
      </tr>
    </#list>
  </tbody>
</table>
</#macro>

<#macro panel rounds overview ticks scope="all">
<div class="rr-page" data-tab-group>

  <#-- 1. 跨轮总览（Card "Rounds"）。条与下面的轮次 pane 同属一个 tab 组：
       点条切 tab 靠 data-tab-target + closest('[data-tab-group]')，放到组外会命中外层组。 -->
  <div class="card">
    <h3><span class="icon"></span>Rounds<span class="aside"><#if scope == "feature">this feature · </#if>${rounds?size} rerun round<#if rounds?size != 1>s</#if> · ${overview?size} round<#if overview?size != 1>s</#if> total</span></h3>
    <div class="rr-bars-head">
      <span class="rr-scale">Bar length = scenarios in that round, scaled to the busiest round · R1 is the first run, not a rerun</span>
      <span class="rr-legend"><i class="is-pass"></i>Passed<i class="is-fail"></i>Failed</span>
    </div>
    <div class="rr-bars">
      <#list overview as o>
        <#if o.first>
          <#-- 首跑不是 rerun，没有对应 tab，整行只读。 -->
          <div class="rr-bar is-first"><@rrBarBody o/></div>
        <#else>
          <#-- 点条 = 切到该轮 tab；href 指向 pane 的 id，脚本被拦时退回锚点。 -->
          <a class="rr-bar" href="#rr-round-${o.attempt}" data-tab-target="rr-${o.attempt}"
             title="Round ${o.attempt} · ${o.total} case(s) · ${o.pass} passed · ${o.fail} failed · ${o.ratePct}% pass · ${o.failRatePct}% fail · ${o.windowText?html}"><@rrBarBody o/></a>
        </#if>
      </#list>
    </div>
    <#if ticks?has_content>
      <#-- 横轴：刻度是 case 数（0 / 中点 / 上限），上限 = 最长那条条代表的 case 数，
           随数据变化；位置用百分比落格，与上方条共用同一条网格列。 -->
      <div class="rr-axis" aria-hidden="true">
        <span class="rr-axis-scale">
          <#list ticks as t><i style="left:${t.pct}%">${t.label}</i></#list>
        </span>
      </div>
    </#if>
  </div>

  <#-- 2. 轮次 tab（R2…Rn） -->
  <div class="tab-bar rr-round-bar" role="tablist" aria-label="Rerun round detail">
    <#list rounds as r>
      <button type="button" class="tab-btn<#if r?is_first> is-active</#if>" role="tab"
              data-tab="rr-${r.round}"<#if r?is_first> aria-selected="true"<#else> aria-selected="false"</#if>
              title="Round ${r.round} · ${r.caseCount} case(s) · ${r.passPct}% pass">${r.label}</button>
    </#list>
  </div>

  <#-- 3 + 4. 轮内：KPI 卡 + Feature overview 表（与 Overview 同一套构件） -->
  <#list rounds as r>
    <div class="tab-pane<#if r?is_first> is-active</#if>" data-tab="rr-${r.round}"
         id="rr-round-${r.round}" role="tabpanel">
      <@rrRoundKpis r/>
      <div class="card">
        <h3><span class="icon"></span>Feature overview<span class="aside">${r.caseCount} scenario<#if r.caseCount != 1>s</#if> · Duration ${r.durationText?html} · ${r.startClock?html} → ${r.endClock?html}</span></h3>
        <@rrFeatureTable r/>
      </div>
    </div>
  </#list>
</div>
<script>
/* feature 行展开/收起。用页面内 <script> + addEventListener 而非内联 onclick：
   Jenkins 归档页会拦内联事件属性（与 tabScript 同一原因）。
   默认第一条 feature 展开——脚本被拦时页面仍能看到 case 表。 */
(function () {
    [].slice.call(document.querySelectorAll('table.rr-feat-tbl')).forEach(function (table) {
        [].slice.call(table.querySelectorAll('button.rr-expand')).forEach(function (btn) {
            var key = btn.getAttribute('data-rr-feat');
            var body = table.querySelector('tr[data-rr-cases="' + key + '"]');
            var row = btn.closest('tr');
            if (!body) { return; }
            function toggle() {
                var open = body.classList.toggle('is-collapsed') === false;
                btn.setAttribute('aria-expanded', open ? 'true' : 'false');
                if (row) { row.classList.toggle('is-open', open); }
            }
            btn.addEventListener('click', function (ev) {
                ev.stopPropagation();
                toggle();
            });
            // 整行也可点；行内的链接/按钮保持各自行为。
            if (row) {
                row.addEventListener('click', function (ev) {
                    if (ev.target.closest('a,button')) { return; }
                    toggle();
                });
            }
        });
    });
})();
</script>
</#macro>
