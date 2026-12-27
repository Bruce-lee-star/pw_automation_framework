<#--
  API migration report —— 与 index.ftl / feature.ftl 同一套视觉体系：
  共用 assets/report-v2.css（.topbar / .kpis / .card / .tbl / .badge / .btn），
  迁移报告专属排版抽到 assets/migration-report.css，与 class/case 分页共享，不另起色板、不改主题变量。

  两种形态，同一份模板：
    ① 两轮比对（compare=true）：KPI 六格 + Two rounds + Cases 表（Case / Test / Mismatches /
       Ignored / Result / Open），点开是 base↔cand 逐字段对照。
    ② 单轮执行（compare=false，只有一轮采到）：没有"差异"可言，报告退化成执行结果清单——
       KPI 四格 + One round + Cases 表（Case / APIs / Test / Open），点开只有一列采集事实。

  两种状态的表达必须分开（这是本页最容易读错的地方）：
    test PASSED / FAILED  —— 用例本身跑成什么样，方形小签（.chip-test），带 test 字样；
                             证据兜底推断值另带 inferred 小签，不与真实用例状态混淆；
    EQUAL / FAIL —— 两轮比对结论，圆角胶囊（.badge.v-*）。

  数据模型（MigrationHtmlRenderer.model，报告 schema 3.2）：
    compare, onlySide(baseline|candidate|""), onlySideLabel, failedCases, failedCasesInferred,
    metadata:{buildNumber,apiVersion,environment,suite,present} —— 溯源元数据，四项全空时 present=false 整段隐藏,
    caseResults:{baseline:{pass,fail,skip,error,unknown,total}, candidate:{...},
                 diffs:{match,mismatch,added,missing,duplicate,incompleteEvidence}},
    caseResultDiffs[]:{caseKey, baseline, candidate, category, categoryLabel,
                       baselineOccurrences, candidateOccurrences},
    summary:{totalApis, equal, withError, verdict},
    classGroups[]:{className, cases[->caseComparisons], worstVerdict, worstVerdictLabel,
                   blocking, ignored, equal, occurrences},
    caseComparisons[]:{key, className, caseTitle, caseName, worstVerdict, worstVerdictLabel,
        blocking, ignored, equal, occurrences, endpointNames,
        calls[]{endpoint, occurrenceIndex, verdict, verdictLabel, diffCount, delta,
                hasBaseline, hasCandidate, baseCode, candCode, baseElapsed, candElapsed, baseBytes, candBytes,
                requestSections[], responseSections[],
                items[]{status, statusLabel, endpoint, path, field, type, diffClass, policySource, baseline, candidate}},
        items[]{status, statusLabel, endpoint, path, field, type, diffClass, policySource, baseline, candidate}},
    apiGroups[]:{caseId, caseName, count, blocking, ignored,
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
    <link rel="stylesheet" href="assets/migration-report.css"/>
</head>
<body>

<#-- 明细宏：先定义再使用，避免依赖 FreeMarker 的顶层宏收集顺序 -->
<#include "migration-endpoint-macros.ftl">

<#-- 单轮：没有左右两列，只给采集到的那一侧 -->
<#macro fieldrows1 rows>
  <#list rows as r>
    <tr class="st-${r.state?html}">
      <td class="name">${r.name?html}</td>
      <td class="val"><#if onlySide == "baseline"><#if r.base?has_content>${r.base?html}<#else><span class="nil">—</span></#if><#else><#if r.cand?has_content>${r.cand?html}<#else><span class="nil">—</span></#if></#if></td>
    </tr>
  </#list>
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
    <#-- KPI：一眼结论。verdict + 四类字段分类计数，不展示 Match -->
    <div class="kpis k6" data-section="conclusion" data-verdict="${summary.verdict?html}" data-failed-cases="${failedCases?c}">
      <div class="kpi kv-${summary.verdict?html}">
        <div class="label">Overall</div>
        <div class="num txt">${summary.verdictLabel?html}</div>
        <div class="pct">${keyMode?html} · capture errors ${captureError?c}</div>
      </div>
      <div class="kpi" style="--c:var(--primary)">
        <div class="label">APIs compared</div>
        <div class="num">${summary.totalApis?c}</div>
        <div class="pct">in ${apiGroups?size} case${(apiGroups?size == 1)?then('','s')} · ${summary.withError?c} mismatched calls<#if (summary.blockedApis!0) gt 0> · ${summary.blockedApis?c} blocked</#if></div>
      </div>
      <div class="kpi" style="--c:var(--diff-mismatch)">
        <div class="label">Mismatch</div>
        <div class="num" style="color:<#if (summary.mismatch gt 0)>var(--diff-mismatch)<#else>var(--skipped)</#if>">${summary.mismatch?c}</div>
        <div class="pct">same path, different value</div>
      </div>
      <div class="kpi" style="--c:var(--diff-missing)">
        <div class="label">Missing field</div>
        <div class="num" style="color:<#if (summary.missing gt 0)>var(--diff-missing)<#else>var(--skipped)</#if>">${summary.missing?c}</div>
        <div class="pct">present in baseline, absent in candidate</div>
      </div>
      <div class="kpi" style="--c:var(--diff-extra)">
        <div class="label">Extra field</div>
        <div class="num" style="color:<#if (summary.extra gt 0)>var(--diff-extra)<#else>var(--skipped)</#if>">${summary.extra?c}</div>
        <div class="pct">absent in baseline, present in candidate</div>
      </div>
      <div class="kpi" style="--c:var(--diff-ignored)">
        <div class="label">Ignored fields</div>
        <div class="num" style="color:<#if (summary.ignoredFields gt 0)>var(--diff-ignored)<#else>var(--skipped)</#if>">${summary.ignoredFields?c}</div>
        <div class="pct">excluded from comparison by user policy</div>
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
        <div class="label"><#if (failedCasesInferred!false)>Evidence failures (inferred)<#else>Cases failed</#if></div>
        <div class="num" style="color:<#if (failedCases gt 0)>var(--failure)<#else>var(--success)</#if>">${failedCases?c}</div>
        <div class="pct"><#if (failedCasesInferred!false)>inferred from transport errors · runner outcome not recorded<#else>of ${apiGroups?size} case${(apiGroups?size == 1)?then('','s')} · case status / transport error</#if></div>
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
        <p class="note">Failure reasons: <#list reasons as x><span class="reason">${x?html}</span><#if x?has_next> · </#if></#list></p>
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
              <span class="flag bad">${cg.blocking?c} mismatches</span>
              <#if ((cg.blocked!0) gt 0)><span class="flag bad">${cg.blocked?c} blocked</span></#if>
              <span class="flag ig">${cg.ignored?c} ignored</span>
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
                      <span class="flag bad">${cp.blocking?c} mismatches</span>
                      <#if ((cp.blocked!0) gt 0)><span class="flag bad">${cp.blocked?c} blocked</span></#if>
                      <span class="flag ig">${cp.ignored?c} ignored</span>
                    </span>
                  </summary>

                  <div class="case-half">
            <#list cp.calls as c>
              <div class="case-call" data-call-verdict="${c.verdict?html}" data-call-endpoint="${c.endpoint?html}">
                <div class="case-call-hd">
                  <span class="path">${c.endpoint?html}</span>
                  <#if (c.occurrenceIndex gt 0)><span class="occ">#${c.occurrenceIndex?c}</span></#if>
                  <#if (c.expectedStatus!0) gt 0>
                  <span class="status-expect<#if c.statusExpectationMismatch> bad</#if>" data-section="status-expectation">Expected ${c.expectedStatus?c}<#if c.statusExpectationMismatch> · Actual ${c.baseCode?c}<#if (c.candCode gt 0) && (c.candCode != c.baseCode)>/${c.candCode?c}</#if></#if></span>
                  </#if>
                  <span class="badge v-${c.verdict?html}">${c.verdictLabel?html}</span>
                  <span class="nd"><#if (c.diffCount gt 0)><b>${c.diffCount?c}</b><#else>0</#if> diff</span>
                  <span class="delta <#if c.delta?starts_with('+')>d-pos<#elseif c.delta?starts_with('-')>d-neg<#else>d-zero</#if>">${c.delta?html}</span>
                </div>
                <#if (c.blocked!false)>
                <div class="blocked-banner" data-section="comparison-blocked">
                  <b>${(c.blockedReason!'')?html}</b>
                  <#if (c.failureStack!'')?has_content>
                  <details class="failure-stack-box" data-section="failure-stack"><summary>Failure stack</summary><pre>${(c.failureStack!'')?html}</pre></details>
                  </#if>
                </div>
                </#if>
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
                      <#list c.comparedItems as it>
                        <tr data-diff-status="${it.status?html}" data-diff-type="${it.type?html}"
                            data-diff-kind="${it.diffClass?html}" data-diff-policy="${it.policySource?html}"
                            data-diff-endpoint="${it.endpoint?html}" data-diff-path="${it.path?html}" data-diff-field="${it.field?html}">
                          <td title="${it.type?html} · ${it.diffClass?html} · ${it.policySource?html}">
                            <span class="flag <#if it.status == 'IGNORED'>ig<#else>bad</#if>">${it.statusLabel?html}</span>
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
                <#if c.ignoredFields?has_content>
                <div class="ignored-fields" data-section="case-ignored-fields">
                  <span class="k">Ignored fields</span>
                  <#list c.ignoredFields as f><code>${f.path?html}<#if f.source?has_content> · ${f.source?html}</#if></code></#list>
                </div>
                </#if>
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
        <span class="n">${summary.ignoredFields?c} field difference(s) excluded from the result</span>
      </div>
    </#if>

    <#if compare>
      <table class="tbl compact case-tbl">
        <thead>
          <tr>
            <th>Case</th>
            <th class="col-test">Test</th>
            <th class="num-cell">Mismatch</th>
            <th class="num-cell">Missing field</th>
            <th class="num-cell">Extra field</th>
            <th class="num-cell">Ignored fields</th>
            <th class="col-ver">Result</th>
            <th class="col-open"></th>
          </tr>
          <tr class="filter-row">
            <th colspan="8">
              <div class="flt-bar">
                <select aria-label="Filter by result">
                  <option value="all">All results</option>
                  <option value="FAIL">Mismatch</option>
                </select>
                <select aria-label="Filter by differences">
                  <option value="all">Any differences</option>
                  <option value="blocking">With mismatches</option>
                  <option value="ignored">Ignored only</option>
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
          <tr class="case-row<#if ((g.mismatch + g.missing + g.extra) gt 0)> has-bad<#elseif (g.ignored gt 0)> has-ignored</#if>"
              data-case="${g.caseId?html}" data-verdict="${g.caseVerdict?html}"
              data-mismatch="${g.mismatch?c}" data-missing="${g.missing?c}" data-extra="${g.extra?c}"
              data-ignored="${g.ignored?c}" data-count="${g.count?c}">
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
            <td class="num-cell"><#if (g.mismatch gt 0)><span class="hot">${g.mismatch?c}</span><#else><span class="zero">0</span></#if></td>
            <td class="num-cell"><#if (g.missing gt 0)><span class="hot">${g.missing?c}</span><#else><span class="zero">0</span></#if></td>
            <td class="num-cell"><#if (g.extra gt 0)><span class="hot">${g.extra?c}</span><#else><span class="zero">0</span></#if></td>
            <td class="num-cell"><#if (g.ignored gt 0)><span class="warm">${g.ignored?c}</span><#else><span class="zero">0</span></#if></td>
            <td class="col-ver"><span class="badge v-${g.caseVerdict?html}">${g.caseVerdictLabel?html}</span></td>
            <td class="col-open"><button type="button" class="btn sm js-open">Open →</button></td>
          </tr>
          <tr class="det-row" hidden>
            <td colspan="8">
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

                  <#-- FAIL 的逐字段差异默认可见；其余保持折叠，避免好用例刷屏（D5）。 -->
                  <div class="api-fields"<#if api.verdict != 'FAIL'> hidden</#if>>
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
                      <details class="diffs" data-diff-open="<#if api.verdict == 'FAIL'>true<#else>false</#if>"<#if api.verdict == 'FAIL'> open</#if>>
                        <summary>all field differences (${api.diffCount?c}<#if (api.ignoredCount gt 0)>, ${api.ignoredCount?c} ignored</#if>)</summary>
                        <table>
                          <thead><tr><th>Path</th><th>Type</th><th>Level</th><th>Class</th><th>Source</th><th>baseline</th><th>candidate</th></tr></thead>
                          <tbody>
                          <#list api.diffs as d>
                            <tr>
                              <td>${d.path?html}</td>
                              <td class="t">${d.type?html}</td>
                              <td><span class="flag <#if d.level == 'IGNORE'>ig<#else>bad</#if>">${d.level?html}</span></td>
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

                  <div class="api-fields"<#if api.verdict != 'FAIL'> hidden</#if>>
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
      <h3>Field classification<span class="aside">Mismatch / Missing field / Extra field / Ignored fields</span></h3>
      <#list diffLists as list>
        <section class="diff-list" data-diff-class="${list.diffClass?html}">
          <h4>${list.title?html} <span class="cnt">${list.count?c}</span></h4>
          <#if list.items?has_content>
            <#if list.diffClass == "IGNORED">
              <#-- 用户策略排除的字段不参与对比，只列字段名与来源，不展示值差异 -->
              <table class="tbl">
                <thead><tr><th>Case</th><th>API</th><th>Path</th><th>Source</th></tr></thead>
                <tbody>
                <#list list.items as item>
                  <tr class="diff-item" data-diff-class="${item.diffClass?html}" data-policy-source="${item.policySource?html}">
                    <td>${item.caseName?html}</td>
                    <td>${item.method?html} ${item.endpoint?html}</td>
                    <td>${item.path?html}</td>
                    <td>${item.policySource?html}</td>
                  </tr>
                </#list>
                </tbody>
              </table>
            <#else>
              <table class="tbl">
                <thead><tr><th>Case</th><th>API</th><th>Path</th><th>Type</th><th>Source</th><th>baseline</th><th>candidate</th></tr></thead>
                <tbody>
                <#list list.items as item>
                  <tr class="diff-item" data-diff-class="${item.diffClass?html}" data-policy-source="${item.policySource?html}">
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
            </#if>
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
  var verdictSel = table.querySelector('select[aria-label="Filter by result"]');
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
      var differences = Number(tr.getAttribute('data-mismatch') || 0)
          + Number(tr.getAttribute('data-missing') || 0)
          + Number(tr.getAttribute('data-extra') || 0);
      var ignored = Number(tr.getAttribute('data-ignored') || 0);
      if (d === 'blocking' && differences <= 0) { ok = false; }
      if (d === 'ignored' && !(differences === 0 && ignored > 0)) { ok = false; }
      if (d === 'clean' && (differences > 0 || ignored > 0)) { ok = false; }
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
