<#--
  rerun.ftl —— Rerun 页（index / feature 的页面级 Rerun tab 共用，2026-11-29 三次重设计）。

  用户口径（2026-11-29 第三轮）：
    · 竖向堆叠柱换【横向柱状图】：一轮一行，条内绿=Passed / 红=Failed，行内直接给出
      通过率、耗时、该轮开始 → 结束时刻（"时间/通过率这些信息在柱状图体现"）；
    · 轮次切换用【tab】：点 R2 就直接到 R2，不再靠折叠区块一层层展开；
    · 明细照 index 的层级：先列本轮 feature，展开 feature 才是 case，点 case 进 rerun per-case 页。

  结构：
    1. 总览横条  每轮一行（含首跑 R1，标 first run）：条长按各轮最大 case 数归一 → 跨轮可比；
                 行内 = 通过/失败数 + 通过率 + 该轮执行耗时 + 开始→结束时刻；
                 非首跑行整行是链接，点它切到该轮 tab（无 JS 时退回锚点定位，不报错）；
    2. 轮次 tab  R2…Rn 一轮一个 pane（首跑不属于 rerun，故不进 tab）；
    3. 轮内明细  该轮指标带 + feature 列表；feature 行可展开，展开后是该 feature 的 case 表
                 （attempt 时间线 / 本轮结论 / 耗时 / 打开）。

  数据（ReportView）：
    rounds[]   = {round,label,featureCount,caseCount,passCount,failCount,passPct,failPct,
                  fixedCount,stillFailCount,regressedCount,
                  durationText,windowText,startText,endText,avgText,wallText,features[]}
    features[] = {featureKey,feature,link,cases[],passCount,failCount,caseCount,passPct,failPct}
    cases[]    = {name,resultKey,resultLabel,pass,link,durationMs,durationText,attempts,
                  history[],stateKey,stateLabel}
    history[]  = {round,label,resultKey,pass,current}
    overview[] = ReportView.attemptBuckets：{attempt,short,first,label,pass,fail,total,
                  passPct,failPct,ratePct,failRatePct,startText,endText,clockText,durationText,...}
                 —— 含首跑 R1，与 rounds 同源同口径。
-->

<#-- 横条的行内容。单独拆出来，是因为首跑行是 <div>（无 tab 可切）、重跑行是 <a>：
     两种外壳共用同一份格子，避免两处各写一遍导致列宽/字段漂移。 -->
<#macro rrBarBody o>
  <span class="rr-bar-label">
    <b>${o.short}</b>
    <#if o.first><em class="rr-tag">first run</em></#if>
  </span>
  <span class="rr-bar-track" aria-hidden="true">
    <i class="rr-bar-seg is-pass" style="width:${o.passPct}%"></i>
    <i class="rr-bar-seg is-fail" style="width:${o.failPct}%"></i>
  </span>
  <span class="rr-bar-nums" title="${o.failRatePct}% of this round failed"><b class="is-pass">${o.pass}</b><span class="sep">/</span><b class="is-fail">${o.fail}</b></span>
  <span class="rr-bar-rate"><span class="rr-rate-bar"><i style="width:${o.ratePct}%"></i></span><b>${o.ratePct}%</b></span>
  <span class="rr-bar-dur">${o.durationText?html}</span>
  <span class="rr-bar-window">${o.clockText?html}</span>
</#macro>

<#macro panel rounds overview scope="all">
<div class="card rr">
  <h3><span class="icon"></span>Rerun<span class="aside"><#if scope == "feature">this feature · </#if>${rounds?size} rerun round<#if rounds?size != 1>s</#if> · ${overview?size} round<#if overview?size != 1>s</#if> total</span></h3>

  <#-- 2 + 3. 轮次 tab（R2…Rn）+ 轮内明细。总览条也放在同一个 tab 组容器里：
       点条要切的是【这一层】的 pane，data-tab-target 靠 closest('[data-tab-group]') 解析所属组。
       若把条放到组外面，closest 会命中外层 Overview/Rerun 组，切 tab 就静默失效。 -->
  <div class="rr-round-tabs" data-tab-group>
    <#-- 1. 总览：一轮一条横向柱。条长按各轮最大 case 数归一，数字在行内，跨轮可直接比。 -->
    <div class="rr-bars-head">
      <div>
        <div class="rr-chart-title">Scenarios per round</div>
        <div class="rr-chart-sub"><#if scope == "feature">This feature's<#else>Every round of this run,</#if> scenarios split by outcome · R1 is the first run, not a rerun · bar length scales to the busiest round</div>
      </div>
      <div class="rr-legend">
        <span><i class="is-pass"></i>Passed</span>
        <span><i class="is-fail"></i>Failed</span>
      </div>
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

    <div class="tab-bar" role="tablist" aria-label="Rerun round detail">
      <#list rounds as r>
        <button type="button" class="tab-btn<#if r?is_first> is-active</#if>" role="tab"
                data-tab="rr-${r.round}"<#if r?is_first> aria-selected="true"<#else> aria-selected="false"</#if>
                title="Round ${r.round} · ${r.caseCount} case(s) · ${r.passPct}% pass">${r.label}</button>
      </#list>
    </div>

    <#list rounds as r>
      <div class="tab-pane<#if r?is_first> is-active</#if>" data-tab="rr-${r.round}"
           id="rr-round-${r.round}" role="tabpanel">
        <#-- 轮内指标带：与 index 的 KPI 同源视觉，但全部换成该轮口径。 -->
        <div class="rr-kpis">
          <div class="rr-kpi"><span class="k">Cases</span><span class="v">${r.caseCount}</span></div>
          <div class="rr-kpi is-pass"><span class="k">Passed</span><span class="v">${r.passCount}</span><span class="s">${r.passPct}%</span></div>
          <div class="rr-kpi is-fail"><span class="k">Failed</span><span class="v">${r.failCount}</span><span class="s">${r.failPct}%</span></div>
          <div class="rr-kpi"><span class="k">Pass rate</span><span class="v">${r.passPct}%</span></div>
          <div class="rr-kpi"><span class="k">Fail rate</span><span class="v">${r.failPct}%</span></div>
          <div class="rr-kpi"><span class="k">Started</span><span class="v is-sm">${r.startText?html}</span></div>
          <div class="rr-kpi"><span class="k">Ended</span><span class="v is-sm">${r.endText?html}</span></div>
          <div class="rr-kpi"><span class="k">Duration</span><span class="v is-sm">${r.durationText?html}</span></div>
        </div>

        <#-- feature → case 下钻：先给本轮 feature（列与 index 的 Feature overview 同构），
             展开才加载该 feature 的 case 表；case 链接落该轮独立 per-case 页。 -->
        <div class="rr-feats">
          <div class="rr-feats-head" aria-hidden="true">
            <span>Feature</span>
            <span class="rr-feat-nums">Scenarios</span>
            <span>Pass rate</span>
            <span></span>
          </div>
          <#list r.features as f>
            <details class="rr-feat"<#if f?is_first> open</#if>>
              <summary class="rr-feat-row">
                <span class="rr-feat-name">${f.feature?html}</span>
                <span class="rr-feat-nums">
                  <span>${f.caseCount} cases</span>
                  <span class="is-pass">${f.passCount} passed</span>
                  <span class="is-fail">${f.failCount} failed</span>
                </span>
                <span class="rr-feat-rate"><span class="rr-rate-bar"><i style="width:${f.passPct}%"></i></span><b>${f.passPct}%</b></span>
                <span class="rr-caret" aria-hidden="true"></span>
              </summary>
              <div class="rr-feat-body">
                <div class="rr-feat-bar">
                  <span>${f.caseCount} case<#if f.caseCount != 1>s</#if> of ${r.label} in ${f.feature?html}</span>
                  <a class="btn sm" href="${f.link?html}">Open feature →</a>
                </div>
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
            </details>
          </#list>
        </div>
      </div>
    </#list>
  </div>
</div>
</#macro>
