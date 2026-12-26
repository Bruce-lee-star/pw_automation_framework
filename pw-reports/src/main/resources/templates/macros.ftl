<#--
  共享宏：环形图（与 docs/template-design/assets/report.js 的 donut 算法一致）。
  服务端直接输出 SVG：r=48 → 周长 C=2πr≈301.5929；每段长度 = value/total*C；
  段间留 3px 间隙（draw=len-3，最小 1），用 stroke-dasharray + 累积 stroke-dashoffset 实现，
  rotate(-90 60 60) 使起点回到 12 点方向。value<=0 的段不绘制（与 JS 版一致）。
-->
<#macro donut segments total centerMain centerSub>
  <#if total gt 0>
    <#local C = 301.5929>
    <#local acc = 0>
    <div class="donut-wrap">
      <svg viewBox="0 0 120 120" class="donut-svg">
        <#list segments as s>
          <#if s.value gt 0>
            <#local len = (s.value / total) * C>
            <#local draw = len - 3>
            <#if draw lt 1><#local draw = 1></#if>
            <circle cx="60" cy="60" r="48" fill="none" stroke="${s.color}" stroke-width="17"
                    stroke-linecap="round"
                    stroke-dasharray="${draw?string["0.##"]} ${(C - draw)?string["0.##"]}"
                    stroke-dashoffset="${(-acc)?string["0.##"]}"
                    transform="rotate(-90 60 60)"></circle>
            <#local acc = acc + len>
          </#if>
        </#list>
      </svg>
      <div class="donut-center"><b>${centerMain}</b><span>${centerSub}</span></div>
    </div>
  </#if>
</#macro>

<#--
  CI / 构建徽标：顶栏构建链接的内部内容（Jenkins / GitLab CI 通用）。
  ci: { ciName, job, number, commitShort, url }；有 url 时外层包 <a>，否则 <span>。
  number 存在时统一显示 Build number: #<n>；无 number 才回退 job 名。
-->
<#macro ciBadge ci>
  <span class="tb-ci">${ci.ciName?html}</span>
  <#if ci.number??>
    <span class="tb-job">Build number: #${ci.number?html}</span>
  <#elseif ci.job??>
    <span class="tb-job">${ci.job?html}</span>
  </#if>
  <#if ci.commitShort??><span class="tb-commit">${ci.commitShort?html}</span></#if>
  <#if ci.url??><span class="tb-ext" aria-hidden="true">↗</span></#if>
</#macro>

<#--
  已脱敏 HAR 下载入口（additive）：与 trace 下载按钮同组【追加】，不重排既有按钮。
  harPath 为空时不输出任何内容；baseHref 存在时锚定报告根，本地预览回退一级。
-->
<#macro harDownloadLink harPath baseHref="">
  <#if harPath?? && harPath?has_content>
    <#local harUrl = "">
    <#if baseHref?? && baseHref?has_content>
      <#local harUrl = baseHref + harPath>
    <#else>
      <#local harUrl = "../" + harPath>
    </#if>
    <a class="btn-trace ghost" href="${harUrl?html}" download="${harPath?keep_after_last("/")}">Download HAR</a>
  </#if>
</#macro>

<#--
  耗时分布直方图（index / feature 共用，2026-10-22 重绘：用户反馈“柱状图还是不好看”）。
  buckets: [{label, count, pct}]，total: 场景总数（轴脚注用）。

  重绘要点：
    · 柱高按「桶计数 / 最大桶计数」缩放（最高柱=100%），不再用占总场景比例导致次柱矮到看不见；
    · 左侧 y 轴刻度（最大值 / 中间值 / 0），与绘图区网格线对齐；
    · 数值标签贴在【柱顶上方】，不再固定在列顶——旧版次柱只有 5% 高时数字悬在柱顶上方一大截；
    · 零值桶只留 2px 灰桩、不显示数字；柱宽 46%（上限 40px）+ 圆角，桶间有呼吸感。
-->
<#macro histogram buckets total unit="scenario(s)">
  <#assign maxCount = 0>
  <#list buckets as b><#if (b.count > maxCount)><#assign maxCount = b.count></#if></#list>
  <div class="hist2">
    <div class="hist2-scale">
      <#if maxCount == 0>
        <span>0</span>
      <#else>
        <span>${maxCount}</span>
        <span>${(maxCount / 2)?round}</span>
        <span>0</span>
      </#if>
    </div>
    <div class="hist2-body">
      <div class="hist2-tracks">
        <#list buckets as b>
          <#local zero = (b.count == 0)>
          <#local h = (maxCount == 0)?then(0, (b.count * 100 / maxCount))>
          <#if (zero == false) && (h lt 6)><#local h = 6></#if>
          <div class="hist2-col" title="${b.label?html}: ${b.count} ${unit?html}">
            <div class="hist2-bar<#if zero> empty</#if>" style="height:${zero?then('2px', h?c + '%')}">
              <#if zero == false><span class="hist2-val">${b.count}</span></#if>
            </div>
          </div>
        </#list>
      </div>
      <div class="hist2-labels">
        <#list buckets as b><span>${b.label?html}</span></#list>
      </div>
    </div>
  </div>
  <div class="hist2-axis"><span>Execution time</span><span>${total} ${unit?html}</span></div>
</#macro>

<#--
  执行耗时汇总行（Total / Clock / Average / Max / Min），index / feature 共用。
  timings 由 Java 侧 SummaryHtmlRenderer.timings(...) 计算并格式化，模板只展示。
  2026-11-21：Average/Max/Min 明确加 "/ attempt" 后缀——它们统计的是单次执行，
  而 Rerun rounds 图右侧显示的是「该轮全部 attempt 之和」，两者口径不同但都正确。
-->
<#macro timingSummary timings>
  <div class="timing-row">
    <div class="timing-cell"><span class="k">Total</span><span class="v">${timings.total?html}</span></div>
    <div class="timing-cell"><span class="k">${timings.clockLabel!'Clock'}</span><span class="v">${timings.clock?html}</span></div>
    <div class="timing-cell"><span class="k">Average / attempt</span><span class="v">${timings.avg?html}</span></div>
    <div class="timing-cell"><span class="k">Max / attempt</span><span class="v">${timings.max?html}</span></div>
    <div class="timing-cell"><span class="k">Min / attempt</span><span class="v">${timings.min?html}</span></div>
  </div>
</#macro>

<#--
  KPI 卡（index 与 rerun 每轮共用）：一眼结论。
  scopeText 只改副标题，数字一律取传入 model，避免 rerun 再算一套。
-->
<#macro kpiCards model scopeText="in this run">
  <div class="kpis">
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Features</div><div class="num">${model.groups?size}</div>
      <div class="pct">executed ${scopeText}</div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Scenarios</div><div class="num">${model.count}</div>
      <div class="pct">across ${model.groups?size} features</div>
    </div>
    <div class="kpi" style="--c:var(--primary)">
      <div class="label">Automated</div><div class="num">${model.autoCount}</div>
      <div class="pct">${model.autoPct}%</div>
    </div>
    <div class="kpi" style="--c:var(--manual)">
      <div class="label">Manual</div><div class="num" style="color:var(--manual)">${model.manualCount}</div>
      <div class="pct">${model.manualPct}%</div>
    </div>
    <div class="kpi" style="--c:var(--success)">
      <div class="label">Pass rate</div><div class="num" style="color:var(--success)">${model.passPct}%</div>
      <div class="pct">${model.passCount} / ${model.count}</div>
    </div>
    <div class="kpi" style="--c:var(--failure)">
      <div class="label">Failed / Error</div><div class="num" style="color:var(--failure)">${model.failCount + model.errorCount}</div>
      <div class="pct">${model.failCount} failed · ${model.errorCount} error</div>
    </div>
  </div>
</#macro>

<#-- 运行环境横带（index / rerun 每轮共用；每轮环境相同，但保持与 index 一致的信息架构）。 -->
<#macro envBand env browsers=[]>
  <div class="env-band">
    <div class="env-items">
      <#list env as e>
        <div class="env-item">
          <span class="k">${e.k?html}</span>
          <span class="v"><#if e.v??>${e.v?html}<#else>—</#if></span>
        </div>
      </#list>
      <#if browsers?has_content>
        <div class="env-item env-item-browsers">
          <span class="k">Browsers</span>
          <span class="v">
            <#list browsers as b>${b.name?html}<#if b.version?has_content> ${b.version?html}</#if><#if b?has_next> · </#if></#list>
          </span>
          <#if (browsers?size > 1)>
            <div class="browser-bar">
              <#list browsers as b><i style="width:${100 / browsers?size}%;background:#3b82f6"></i></#list>
            </div>
          </#if>
        </div>
      </#if>
    </div>
  </div>
</#macro>

<#-- Statistics 的四块图（index 的 Overview pane 与 rerun 每轮共用；不含 env / 外层 Rerun tab）。 -->
<#macro statsBlocks model>
  <#assign apiSummary = model.apiSummary!{}>
  <#assign apiCompare = model.apiCompare!{}>
  <#assign apiDiffBreakdown = model.apiDiffBreakdown!{}>
  <div class="stats-grid no-composition<#if apiSummary.available!false> with-api-compare</#if>">
    <div class="stat-block result-block">
      <div class="stat-title">Result distribution</div>
      <div class="donut-box">
        <@donut model.resultSegments model.count "${model.passPct}%" "pass rate"/>
        <ul class="dist-list">
          <li><span class="dot" style="background:#16a34a"></span>Passed<span class="n">${model.passCount}</span><span class="pct2">${model.passPct}%</span></li>
          <li><span class="dot" style="background:#dc2626"></span>Failed<span class="n">${model.failCount}</span><span class="pct2">${model.failPct}%</span></li>
          <li><span class="dot" style="background:#ea580c"></span>Error<span class="n">${model.errorCount}</span><span class="pct2">${model.errorPct}%</span></li>
          <#if (model.warningCount!0) gt 0>
          <li><span class="dot" style="background:#0ea5e9"></span>Warning<span class="n">${model.warningCount}</span><span class="pct2">${model.warningPct}%</span></li>
          </#if>
          <#if (model.inconclusiveCount!0) gt 0>
          <li><span class="dot" style="background:#8b5cf6"></span>Incomplete<span class="n">${model.inconclusiveCount}</span><span class="pct2">${model.inconclusivePct}%</span></li>
          </#if>
          <li><span class="dot" style="background:#d97706"></span>Pending<span class="n">${model.pendingCount}</span><span class="pct2">${model.pendingPct}%</span></li>
          <li><span class="dot" style="background:#94a3b8"></span>Skipped<span class="n">${model.skippedCount}</span><span class="pct2">${model.skippedPct}%</span></li>
        </ul>
      </div>
      <div class="stack-bar">
        <#if model.count gt 0>
          <i style="width:${model.passPct}%;background:#16a34a"></i>
          <i style="width:${model.failPct}%;background:#dc2626"></i>
          <i style="width:${model.errorPct}%;background:#ea580c"></i>
          <#if (model.warningCount!0) gt 0><i style="width:${model.warningPct}%;background:#0ea5e9"></i></#if>
          <#if (model.inconclusiveCount!0) gt 0><i style="width:${model.inconclusivePct}%;background:#8b5cf6"></i></#if>
          <i style="width:${model.pendingPct}%;background:#d97706"></i>
          <i style="width:${model.skippedPct}%;background:#94a3b8"></i>
        </#if>
      </div>
    </div>
    <#-- API comparison 紧贴 Result distribution 与 Duration distribution 之间，同属 Statistics 卡 -->
    <#if apiSummary.available!false>
    <div class="stat-block api-compare-block" data-section="api-compare-card">
      <div class="stat-title">API comparison</div>
      <#if apiCompare.total?has_content && (apiCompare.total gt 0)>
        <div class="donut-box" data-section="api-compare-chart">
          <@donut apiCompare.segments apiCompare.total "${apiCompare.mismatchPct}%" "mismatch"/>
          <ul class="dist-list">
            <li><span class="dot" style="background:#16a34a"></span>Match<span class="n">${apiCompare.match}</span><span class="pct2">${apiCompare.matchPct}%</span></li>
            <li><span class="dot" style="background:#0ea5e9"></span>Match with warnings<span class="n">${apiCompare.matchWithWarnings}</span><span class="pct2">${apiCompare.matchWithWarningsPct}%</span></li>
            <li><span class="dot" style="background:#dc2626"></span>Mismatch<span class="n">${apiCompare.mismatch}</span><span class="pct2">${apiCompare.mismatchPct}%</span></li>
            <li><span class="dot" style="background:#8b5cf6"></span>Incomplete evidence<span class="n">${apiCompare.incomplete}</span><span class="pct2">${apiCompare.incompletePct}%</span></li>
          </ul>
        </div>
        <div class="stack-bar">
          <i style="width:${apiCompare.matchPct}%;background:#16a34a"></i>
          <i style="width:${apiCompare.matchWithWarningsPct}%;background:#0ea5e9"></i>
          <i style="width:${apiCompare.mismatchPct}%;background:#dc2626"></i>
          <i style="width:${apiCompare.incompletePct}%;background:#8b5cf6"></i>
        </div>
      </#if>
      <#if apiDiffBreakdown.rows?has_content>
        <table class="api-diff-tbl" data-section="api-diff-breakdown">
          <thead><tr><th>Category</th><th class="num">Count</th></tr></thead>
          <tbody>
            <#list apiDiffBreakdown.rows as r>
            <tr data-diff-category="${r.code?html}">
              <td><span class="dot" style="background:${r.color?html}"></span>${r.label?html}</td>
              <td class="num"><b>${r.count?c}</b> <span class="pct2">${r.pct?c}%</span></td>
            </tr>
            </#list>
          </tbody>
        </table>
      </#if>
      <#if apiDiffBreakdown.ignoredFields?has_content>
        <div class="ignored-fields" data-section="ignored-fields">
          <span class="k">Ignored fields</span>
          <#list apiDiffBreakdown.ignoredFields as f><code>${f.path?html}<#if f.source?has_content> · ${f.source?html}</#if></code></#list>
        </div>
      </#if>
    </div>
    </#if>
    <div class="stat-block duration-block">
      <div class="stat-title">Duration distribution</div>
      <@histogram model.durationBuckets model.durationTotal!model.count model.durationUnit!'scenario(s)'/>
    </div>
    <div class="stat-block timing-block">
      <div class="stat-title">Execution timing</div>
      <@timingSummary model.timings/>
    </div>
  </div>
  <#if apiSummary.available!false>
  <div class="api-compare-strip" data-section="api-statistics">
    <div class="api-stat"><span class="k">Result</span><span class="v"><#if model.migrationVerdictLabel?has_content>${model.migrationVerdictLabel?html}<#elseif model.migrationVerdict?has_content>${model.migrationVerdict?html}<#else>Comparison</#if></span></div>
    <#if model.migrationBaselineHost?has_content><div class="api-stat"><span class="k">Baseline</span><span class="v">${model.migrationBaselineHost?html}</span></div></#if>
    <#if model.migrationTargetHost?has_content><div class="api-stat"><span class="k">Target</span><span class="v">${model.migrationTargetHost?html}</span></div></#if>
  </div>
  </#if>
</#macro>

<#--
  Feature overview 表（index / rerun 每轮共用）。idPrefix 用来避免同页多个实例的元素 id 冲突：
  index 传空串 => fo-name；rerun 传 "r2-" => r2-fo-name。
-->
<#macro featureOverview groups idPrefix="">
  <table class="tbl fo-tbl">
    <thead>
      <tr>
        <th>Feature</th><th class="num-cell">Scenarios</th><th>Automated / Manual</th>
        <th class="num-cell">Passed</th><th class="num-cell">Issues</th><th>Pass rate</th>
        <th class="num-cell" style="width:130px"></th>
      </tr>
      <tr class="filter-row">
        <th>
          <select id="${idPrefix}fo-name" aria-label="Filter by feature">
            <option value="all">All features</option>
            <#list groups as g><option value="${g.featureKey?html}">${g.feature?html}</option></#list>
          </select>
        </th>
        <th></th>
        <th>
          <select id="${idPrefix}fo-type" aria-label="Filter by type">
            <option value="all">All types</option>
            <option value="manual">Has manual</option>
            <option value="auto">Fully automated</option>
          </select>
        </th>
        <th></th>
        <th>
          <select id="${idPrefix}fo-issues" aria-label="Filter by issues">
            <option value="all">Any issues</option>
            <option value="has">With issues</option>
            <option value="none">All passed</option>
          </select>
        </th>
        <th>
          <select id="${idPrefix}fo-rate" aria-label="Filter by pass rate">
            <option value="all">Any rate</option>
            <option value="lt100">&lt; 100%</option>
            <option value="lt50">&lt; 50%</option>
            <option value="full">100%</option>
          </select>
        </th>
        <th>
          <div class="flt-actions">
            <span class="sub flt-count" id="${idPrefix}fo-shown"></span>
            <button type="button" class="flt-reset" id="${idPrefix}fo-reset">Reset</button>
          </div>
        </th>
      </tr>
    </thead>
    <tbody id="${idPrefix}fo-body">
      <#list groups as g>
        <tr class="fo-row clickable" data-name="${g.featureKey?html}" data-issues="${g.issueCount}"
            data-manual="${g.manualCount}" data-auto="${g.autoCount}" data-rate="${g.passRate}">
          <td class="link-cell"><a class="row-link" href="${g.link}"><span class="link">${g.feature?html}</span><span class="link-arrow">→</span></a></td>
          <td class="num-cell">${g.scenarioCount}</td>
          <td><span class="badge b-auto">${g.autoCount} automated</span> <span class="badge b-manual">${g.manualCount} manual</span></td>
          <td class="num-cell">${g.passCount}</td>
          <td class="num-cell">
            <#if g.issueCount gt 0>
              <#if g.failCount gt 0><span style="color:var(--failure)">${g.failCount} failed</span>
              <#elseif g.errorCount gt 0><span style="color:var(--error)">${g.errorCount} error</span>
              <#else><span style="color:var(--pending)">${g.pendingCount} pending</span></#if>
            <#else>0</#if>
          </td>
          <td>
            <div class="bar-mini">
              <i style="width:${g.passRate}%;background:var(--success)"></i><i style="width:${100 - g.passRate}%;background:var(--failure)"></i>
            </div>${g.passRate}%
          </td>
          <td><a class="btn sm" href="${g.link}">Open →</a></td>
        </tr>
      </#list>
    </tbody>
  </table>
</#macro>

<#-- Feature / Test class 同级总览：同一张表混排 Cucumber feature 与 API 测试类，共用筛选器与视觉 -->
<#macro unifiedOverview groups apiClassLinks=[]>
  <table class="tbl fo-tbl" data-section="feature-class-overview">
    <thead>
      <tr>
        <th>Feature / Test class</th><th>Type</th><th class="num-cell">Cases</th>
        <th class="num-cell">Passed</th><th class="num-cell">Issues</th><th>Pass rate</th>
        <th class="num-cell" style="width:130px"></th>
      </tr>
      <tr class="filter-row">
        <th>
          <select id="fo-name" aria-label="Filter by feature">
            <option value="all">All features / classes</option>
            <#list groups as g><option value="${g.featureKey?html}">${g.feature?html}</option></#list>
            <#list apiClassLinks as c><option value="${c.className?html}">${c.className?html}</option></#list>
          </select>
        </th>
        <th>
          <select id="fo-type" aria-label="Filter by type">
            <option value="all">All types</option>
            <option value="feature-class">Feature / Test class</option>
            <option value="manual">Has manual</option>
            <option value="auto">Fully automated</option>
          </select>
        </th>
        <th></th>
        <th></th>
        <th>
          <select id="fo-issues" aria-label="Filter by issues">
            <option value="all">Any issues</option>
            <option value="has">With issues</option>
            <option value="none">All passed</option>
          </select>
        </th>
        <th>
          <select id="fo-rate" aria-label="Filter by pass rate">
            <option value="all">Any rate</option>
            <option value="lt100">&lt; 100%</option>
            <option value="lt50">&lt; 50%</option>
            <option value="full">100%</option>
          </select>
        </th>
        <th>
          <div class="flt-actions">
            <span class="sub flt-count" id="fo-shown"></span>
            <button type="button" class="flt-reset" id="fo-reset">Reset</button>
          </div>
        </th>
      </tr>
    </thead>
    <tbody id="fo-body">
      <#list groups as g>
        <tr class="fo-row clickable" data-kind="feature" data-name="${g.featureKey?html}"
            data-issues="${g.issueCount}" data-manual="${g.manualCount}" data-auto="${g.autoCount}"
            data-rate="${g.passRate}">
          <td class="link-cell"><a class="row-link" href="${g.link}"><span class="link">${g.feature?html}</span><span class="link-arrow">→</span></a></td>
          <td><span class="badge b-auto">Feature</span></td>
          <td class="num-cell">${g.scenarioCount}</td>
          <td class="num-cell">${g.passCount}</td>
          <td class="num-cell">
            <#if g.issueCount gt 0>
              <#if g.failCount gt 0><span style="color:var(--failure)">${g.failCount} failed</span>
              <#elseif g.errorCount gt 0><span style="color:var(--error)">${g.errorCount} error</span>
              <#else><span style="color:var(--pending)">${g.pendingCount} pending</span></#if>
            <#else>0</#if>
          </td>
          <td>
            <div class="bar-mini">
              <i style="width:${g.passRate}%;background:var(--success)"></i><i style="width:${100 - g.passRate}%;background:var(--failure)"></i>
            </div>${g.passRate}%
          </td>
          <td><a class="btn sm" href="${g.link}">Open →</a></td>
        </tr>
      </#list>
      <#list apiClassLinks as c>
        <#assign cRate = (c.passPct!'0')?number>
        <tr class="fo-row clickable" data-kind="class" data-name="${c.className?html}"
            data-issues="${c.blocking!'0'?html}" data-manual="0" data-auto="1" data-rate="${cRate?c}">
          <td class="link-cell"><a class="row-link" href="${c.pageHref?html}"><span class="link">${c.className?html}</span><span class="link-arrow">→</span></a></td>
          <td><span class="badge b-manual">Test class</span></td>
          <td class="num-cell">${c.cases!'0'?html}</td>
          <td class="num-cell">${c.passedCases!'0'?html}</td>
          <td class="num-cell"><#if ((c.blocking!'0')?number) gt 0><span style="color:var(--failure)">${c.blocking} mismatches</span><#else>0</#if><#if (c.worstVerdictLabel!'')?has_content> <span class="badge v-${c.worstVerdict!''?html}">${c.worstVerdictLabel?html}</span></#if></td>
          <td>
            <div class="bar-mini">
              <i style="width:${cRate?c}%;background:var(--success)"></i><i style="width:${100 - cRate}%;background:var(--failure)"></i>
            </div>${cRate?c}%
          </td>
          <td><a class="btn sm" href="${c.pageHref?html}">Open →</a></td>
        </tr>
      </#list>
    </tbody>
  </table>
</#macro>

<#-- Feature overview 表头筛选脚本：按表绑定，一页有多少张 Feature overview 就初始化多少张
     （index 一张；rerun 每个轮次 pane 一张，一次调用全部接上）。
     不靠 id 找元素——轮次表必须带 id 前缀避免 id 重复，脚本就无法用固定 id；
     改为在表内按 aria-label / class 取控件，表自身即作用域。 -->
<#macro featureOverviewScript>
<script>
(function () {
    [].slice.call(document.querySelectorAll('table.fo-tbl')).forEach(function (table) {
        // 同一个页面可能由多个组件（Overview 卡 / Rerun 每轮）各自触发一次脚本，只初始化一次。
        if (table.getAttribute('data-fo-ready')) { return; }
        table.setAttribute('data-fo-ready', '1');
        var body = table.querySelector('tbody');
        if (!body) { return; }
        function sel(label) { return table.querySelector('select[aria-label="' + label + '"]'); }
        var nameEl = sel('Filter by feature');
        var typeEl = sel('Filter by type');
        var issuesEl = sel('Filter by issues');
        var rateEl = sel('Filter by pass rate');
        var resetEl = table.querySelector('.flt-reset');
        var shownEl = table.querySelector('.flt-count');
        var rows = [].slice.call(body.querySelectorAll('tr.fo-row'));
        var selects = [nameEl, typeEl, issuesEl, rateEl];

        function apply() {
            var fv = nameEl ? nameEl.value : 'all';
            var tv = typeEl ? typeEl.value : 'all';
            var iv = issuesEl ? issuesEl.value : 'all';
            var rv = rateEl ? rateEl.value : 'all';
            var shown = 0;
            rows.forEach(function (tr) {
                var ok = true;
                if (fv !== 'all' && tr.getAttribute('data-name') !== fv) { ok = false; }
                var issues = Number(tr.getAttribute('data-issues') || 0);
                if (iv === 'has' && issues <= 0) { ok = false; }
                if (iv === 'none' && issues > 0) { ok = false; }
                var manual = Number(tr.getAttribute('data-manual') || 0);
                var auto = Number(tr.getAttribute('data-auto') || 0);
                // Feature 与 Test class 合并为同一筛选项，不再按 kind 拆开过滤
                if (tv === 'manual' && manual <= 0) { ok = false; }
                if (tv === 'auto' && !(manual === 0 && auto > 0)) { ok = false; }
                var rate = Number(tr.getAttribute('data-rate') || 0);
                if (rv === 'lt100' && rate >= 100) { ok = false; }
                if (rv === 'lt50' && rate >= 50) { ok = false; }
                if (rv === 'full' && rate < 100) { ok = false; }
                tr.style.display = ok ? '' : 'none';
                if (ok) { shown++; }
            });
            if (shownEl) { shownEl.textContent = shown + ' / ' + rows.length; }
            if (resetEl) { resetEl.disabled = fv === 'all' && tv === 'all' && iv === 'all' && rv === 'all'; }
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
    });
})();
</script>
</#macro>

<#--
  通用 Tab 切换（index / feature 的页面级 Overview/Rerun、rerun 的 R2…Rn 共用）。

  只在带 data-tab-group 的容器内找「直接子元素」的 .tab-bar / .tab-pane，
  因此嵌套 tab（外层 Overview/Rerun、内层 R2…Rn）互不干扰；组内任意带
  data-tab-target 的元素（如 rerun 的横向柱）也等同于点了对应的 tab。
  用页面内 <script> 而非内联 onclick：Jenkins 归档页会拦内联事件属性（2026-10-23 用户反馈），
  但页面脚本本身可执行（per-case 底部 tab 同款做法）。
-->
<#macro tabScript>
<script>
(function () {
    function directChildren(el, sel) {
        var out = [];
        for (var i = 0; i < el.children.length; i++) {
            if (el.children[i].matches(sel)) { out.push(el.children[i]); }
        }
        return out;
    }
    //  tab 栏既可以直接是 [data-tab-group] 的子元素，也可以包一层 .tab-bar-wrap
    //  （轮次很多时两侧要放箭头）。两种结构都算同一个 tab 栏，页面级 tab 不受影响。
    function barsOf(group) {
        var out = directChildren(group, '.tab-bar');
        directChildren(group, '.tab-bar-wrap').forEach(function (wrap) {
            out = out.concat(directChildren(wrap, '.tab-bar'));
        });
        return out;
    }
    function activeButton(bar) {
        var found = null;
        directChildren(bar, '.tab-btn').forEach(function (btn) {
            if (btn.classList.contains('is-active')) { found = btn; }
        });
        return found;
    }
    //  被选中的 tab 可能落在横向滚动区之外：切完把它滚进可视区，否则点了也看不到结果。
    function revealTab(bar, btn) {
        if (!btn || bar.scrollWidth <= bar.clientWidth + 1) { return; }
        var box = bar.getBoundingClientRect();
        var tab = btn.getBoundingClientRect();
        if (tab.left < box.left) {
            bar.scrollLeft -= (box.left - tab.left) + 12;
        } else if (tab.right > box.right) {
            bar.scrollLeft += (tab.right - box.right) + 12;
        }
    }
    //  只有真正溢出时才显示两侧箭头；首/尾轮次把对应箭头置灰（保位，避免整行跳动）。
    function syncNav(bar) {
        var wrap = bar.parentNode;
        if (!wrap || !wrap.classList || !wrap.classList.contains('tab-bar-wrap')) { return; }
        var buttons = directChildren(bar, '.tab-btn');
        var idx = buttons.indexOf(activeButton(bar));
        var overflow = bar.scrollWidth > bar.clientWidth + 1;
        wrap.classList.toggle('is-static', !overflow);
        var prev = directChildren(wrap, '.tab-nav.is-prev')[0];
        var next = directChildren(wrap, '.tab-nav.is-next')[0];
        if (prev) { prev.disabled = !overflow || idx <= 0; }
        if (next) { next.disabled = !overflow || idx < 0 || idx >= buttons.length - 1; }
    }
    function activate(group, key) {
        barsOf(group).forEach(function (bar) {
            var target = null;
            directChildren(bar, '.tab-btn').forEach(function (btn) {
                var on = btn.getAttribute('data-tab') === key;
                btn.classList.toggle('is-active', on);
                btn.setAttribute('aria-selected', on ? 'true' : 'false');
                if (on) { target = btn; }
            });
            revealTab(bar, target);
            syncNav(bar);
        });
        directChildren(group, '.tab-pane').forEach(function (pane) {
            pane.classList.toggle('is-active', pane.getAttribute('data-tab') === key);
        });
        //  刚显示的 pane 之前是 display:none，宽度量不到；下一次绘制后再量一遍箭头状态。
        window.requestAnimationFrame(syncAll);
    }
    [].slice.call(document.querySelectorAll('[data-tab-group]')).forEach(function (group) {
        var bar = barsOf(group)[0];
        if (!bar) { return; }
        var buttons = directChildren(bar, '.tab-btn');
        buttons.forEach(function (btn) {
            btn.setAttribute('aria-selected', btn.classList.contains('is-active') ? 'true' : 'false');
            btn.addEventListener('click', function () {
                activate(group, btn.getAttribute('data-tab'));
            });
        });
    });

    //  页面里任意元素都可以带 data-tab-target="<key>" 切到所属 tab 组的目标 pane
    //  （rerun 横向柱：点一根条就跳到该轮 tab）。所属组在点击时用 closest 解析，
    //  所以嵌套 tab 组里写的目标只会激活最近的那一层，不会把外层组一起清空。
    [].slice.call(document.querySelectorAll('[data-tab-target]')).forEach(function (el) {
        el.addEventListener('click', function (ev) {
            var group = el.closest('[data-tab-group]');
            var key = el.getAttribute('data-tab-target');
            if (!group || !key) { return; }
            var pane = directChildren(group, '.tab-pane').filter(function (p) {
                return p.getAttribute('data-tab') === key;
            })[0];
            if (!pane) { return; }
            ev.preventDefault();
            activate(group, key);
            //  轮次很多时被点的条可能在 tab 栏视口之外，切完了得让用户看见切换结果。
            var bar = barsOf(group)[0];
            var box = bar && bar.getBoundingClientRect();
            if (box && (box.top < 0 || box.top > window.innerHeight - 60)) {
                bar.scrollIntoView({ block: 'start' });
            }
        });
    });

    //  轮次 tab 溢出时两侧箭头切换相邻轮次（2026-12-01 用户要求"可以切换 tab"）：
    //  走的是同一套 activate，不另开一套状态，点箭头 = 点那个 tab。
    [].slice.call(document.querySelectorAll('.tab-bar-wrap > .tab-nav')).forEach(function (btn) {
        btn.addEventListener('click', function () {
            var bar = directChildren(btn.parentNode, '.tab-bar')[0];
            if (!bar) { return; }
            var buttons = directChildren(bar, '.tab-btn');
            var idx = buttons.indexOf(activeButton(bar));
            var step = Number(btn.getAttribute('data-tab-step')) || 1;
            var target = idx < 0 ? 0 : idx + step;
            if (target < 0 || target >= buttons.length) { return; }
            buttons[target].click();
        });
    });
    //  隐藏 pane 里量不到宽度：切 tab、改窗口、以及首屏 hash 定位之后都要重新量一次。
    function syncAll() {
        [].slice.call(document.querySelectorAll('.tab-bar-wrap > .tab-bar')).forEach(function (bar) {
            syncNav(bar);
        });
    }
    window.addEventListener('resize', syncAll);

    //  从 rerun 下钻出来的 per-feature / per-case 页用 index.html#rerun-R<n> 返回：
    //  先打开外层 Rerun tab，再定位到该轮 pane。首跑 R1 没有轮次 tab，只打开 Rerun 总览。
    //  static report 没有服务端，hash 是唯一能跨文件带状态的载体（2026-11-29 用户反馈）。
    function openFromHash() {
        var raw = decodeURIComponent(location.hash || '').replace(/^#/, '');
        var match = /^rerun(?:-R(\d+))?$/.exec(raw);
        if (!match) { return; }
        var top = [].slice.call(document.querySelectorAll('[data-tab-group]')).filter(function (g) {
            return directChildren(g, '.tab-pane').some(function (p) {
                return p.getAttribute('data-tab') === 'rerun';
            });
        })[0];
        if (!top) { return; }
        activate(top, 'rerun');
        if (!match[1]) { return; }
        var rerunPane = directChildren(top, '.tab-pane').filter(function (p) {
            return p.getAttribute('data-tab') === 'rerun';
        })[0];
        var roundGroup = rerunPane && directChildren(rerunPane, '[data-tab-group]')[0];
        if (roundGroup) {
            activate(roundGroup, 'rr-' + Number(match[1]));
        }
    }
    window.addEventListener('hashchange', openFromHash);
    openFromHash();
    syncAll();
})();
</script>
</#macro>