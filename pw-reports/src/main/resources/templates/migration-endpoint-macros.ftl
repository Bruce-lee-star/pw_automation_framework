<#macro fieldrows rows bothSides=false>
  <#list rows as r>
    <tr class="st-${r.state?html}">
      <td class="name">${r.name?html}<#if r.state == "IGNORED"><span class="igtag">ignored</span></#if></td>
      <td class="val"><#if r.base?has_content>${r.base?html}<#else><span class="nil">—</span></#if></td>
      <td class="val cand"><#if r.state != "SAME" || bothSides><#if r.cand?has_content>${r.cand?html}<#else><span class="nil">—</span></#if></#if></td>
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

<#-- 单轮 API 信息：Field / Value 两列，不出现 BASELINE / CANDIDATE 对照 -->
<#macro singleSection s>
  <#if s.kind == "json" || (s.kind == "body" && s.json)>
    <tr class="sec-row"><td colspan="2">${s.title}<#if (s.ignoredRows gt 0)><span class="cnt ig">${s.ignoredRows?c} ignored</span></#if></td></tr>
    <tr><td colspan="2"><@jsonpre lines=s.baseLines/></td></tr>
    <#if s.baseText?has_content>
      <tr><td colspan="2"><details class="raw"><summary>raw text</summary><pre>${s.baseText?html}</pre></details></td></tr>
    </#if>
  <#elseif s.kind == "body">
    <tr class="sec-row"><td colspan="2">${s.title}</td></tr>
    <tr><td colspan="2"><#if s.baseText?has_content><pre>${s.baseText?html}</pre><#else><span class="nil">empty</span></#if></td></tr>
  <#elseif s.rows?has_content>
    <tr class="sec-row"><td colspan="2">${s.title}<#if (s.ignoredRows gt 0)><span class="cnt ig">${s.ignoredRows?c} ignored</span></#if></td></tr>
    <#list s.rows as r>
      <tr class="st-${r.state?html}">
        <td class="name">${r.name?html}<#if r.state == "IGNORED"><span class="igtag">ignored</span></#if></td>
        <td class="val"><#if r.base?has_content>${r.base?html}<#else><span class="nil">—</span></#if></td>
      </tr>
    </#list>
  <#elseif s.always>
    <tr class="sec-row"><td colspan="2">${s.title}</td></tr>
  </#if>
</#macro>
