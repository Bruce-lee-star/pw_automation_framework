(function () {
    'use strict';

    // 命令桥：面板自己把命令推入 outbox；有 __codegenCmdWake 时主动唤醒 Java 立即取走（R5-19）。
    // binding 只作为唤醒提示、不承载命令数据；注入失败时 Java 侧低频兜底轮询仍可工作。
    window.__codegenOutbox = [];
    var OUTBOX_MAX = 256;   // 面板关闭/Java 侧暂停取命令时不允许无界堆积
    window.__codegenCmd = function () {
        window.__codegenOutbox.push(Array.prototype.slice.call(arguments));
        if (window.__codegenOutbox.length > OUTBOX_MAX) window.__codegenOutbox.shift();
        if (typeof window.__codegenCmdWake === 'function') {
            try { window.__codegenCmdWake(); } catch (e) { /* 唤醒失败交给兜底轮询 */ }
        }
    };

    var entries = {};            // pickId -> entry（不能用 sigKey：不同容器里同 role+name 的元素 sigKey 相同）

    // 三栏并排（Page / Step / Assert），每栏独立编辑器：窗口最大化时三栏同步变宽。
    var EDITED_TABS = ['page', 'step', 'assert'];
    var editors = {};            // tab -> monaco editor
    var editorFallbacks = {};    // tab -> <pre> 降级容器
    var monacoOk = false;

    // R5-19：本地优先——若 panel.html 同目录放了 Monaco 的 vs/ 目录，则完全离线可用；
    // 没有本地资源才走 CDN；两者都不可达时降级只读 <pre>（功能不受影响）。
    var MONACO_LOCAL = './vs';
    var MONACO_CDN = 'https://cdn.jsdelivr.net/npm/monaco-editor@0.45.0/min/vs';

    function initMonaco(base) {
        if (typeof require === 'undefined' || !require.config) { fallback(); return; }
        require.config({ paths: { vs: base } });
        require(['vs/editor/editor.main'], function () {
            try {
                EDITED_TABS.forEach(function (tab) {
                    editors[tab] = monaco.editor.create(document.getElementById('editor-' + tab), {
                        language: 'java', theme: 'vs-dark', readOnly: true, automaticLayout: true
                    });
                });
                monacoOk = true;
                EDITED_TABS.forEach(renderCodeArea);
            } catch (e) { fallback(); }
        }, function () { fallback(); });
    }

    /** 动态注入 Monaco loader：本地 vs/ → CDN → 降级，全程不阻塞 load。 */
    function bootMonaco() {
        var bases = [MONACO_LOCAL, MONACO_CDN];
        function tryNext(i) {
            if (i >= bases.length) { fallback(); return; }
            var s = document.createElement('script');
            s.src = bases[i] + '/loader.js';
            s.onload = function () { initMonaco(bases[i]); };
            s.onerror = function () { tryNext(i + 1); };
            document.head.appendChild(s);
        }
        tryNext(0);
    }

    /** Monaco 不可用（公司网常见）时的降级：三栏都退回只读 <pre>，功能不受影响。 */
    function fallback() {
        EDITED_TABS.forEach(function (tab) {
            var ed = document.getElementById('editor-' + tab);
            if (ed) ed.style.display = 'none';
            var pre = document.getElementById('editor-fallback-' + tab);
            if (pre) pre.style.display = 'block';
            editorFallbacks[tab] = pre;
        });
        EDITED_TABS.forEach(renderCodeArea);
    }

    // 每栏各自缓存一份代码：Java 会连续推送 page/step/assert 三份，各栏互不覆盖。
    // 多页面场景下 Page 栏按页面拆成若干块（blocks），由该栏的页内切换器（subswitcher）切换。
    var codeByTab = {};   // tab -> { blocks: [{label, code}], current: <int> }

    /**
     * N-16：Monaco 走 executeEdits 差量更新，只替换公共前后缀之间的区间，
     * 不再每次 regen 都 setValue 触发全量 tokenize。
     */
    function setEditorCode(editor, code) {
        var model = editor.getModel();
        if (!model) return;
        var current = model.getValue();
        if (current === code) return;
        var prefix = 0;
        while (prefix < current.length && prefix < code.length
                && current.charAt(prefix) === code.charAt(prefix)) prefix++;
        var suffix = 0;
        while (suffix < current.length - prefix && suffix < code.length - prefix
                && current.charAt(current.length - 1 - suffix) === code.charAt(code.length - 1 - suffix)) suffix++;
        // R7-01：getPositionAt 的 offset 是 0-based，不能再 +1，否则替换区间右移一位残留旧首字符。
        var start = model.getPositionAt(prefix);
        var end = model.getPositionAt(current.length - suffix);
        editor.pushUndoStop();
        try {
            editor.executeEdits('codegen-regen', [{
                range: new monaco.Range(start.lineNumber, start.column, end.lineNumber, end.column),
                text: code.substring(prefix, code.length - suffix),
                forceMoveMarkers: false
            }]);
            // 只读编辑器上 executeEdits 可能被静默忽略：校验最终值，必要时回落 setValue 保证面板一定能显示。
            if (model.getValue() !== code) editor.setValue(code);
        } catch (e) {
            editor.setValue(code);
        }
        editor.pushUndoStop();
    }

    /** 渲染某一栏的编辑器内容 + 该栏的页内切换器（三栏同时可见、互不影响）。 */
    function renderCodeArea(tab) {
        var data = codeByTab[tab];
        var block = (data && data.blocks && data.blocks[data.current]) ? data.blocks[data.current] : null;
        var code = block ? (block.code || '') : '';
        if (monacoOk && editors[tab]) {
            setEditorCode(editors[tab], code);
        } else {
            var pre = editorFallbacks[tab] || document.getElementById('editor-fallback-' + tab);
            if (pre) pre.textContent = code;
        }
        renderSubSwitcher(tab);
    }

    /**
     * 某栏的页内切换器：仅当该栏块数 > 1 时显示（单页场景隐藏，避免空切换器）。
     * 点击某块即把该栏编辑器切到该块；当前选中态高亮。
     */
    function renderSubSwitcher(tab) {
        var data = codeByTab[tab];
        var container = document.getElementById('subswitcher-' + tab);
        if (!container) return;
        while (container.firstChild) container.removeChild(container.firstChild);
        if (!data || !data.blocks || data.blocks.length <= 1) {
            container.style.display = 'none';
            return;
        }
        container.style.display = 'flex';
        data.blocks.forEach(function (b, idx) {
            var btn = document.createElement('button');
            btn.className = 'subtab' + (idx === data.current ? ' active' : '');
            btn.textContent = b.label || ('#' + (idx + 1));
            btn.title = b.label || '';
            btn.onclick = function () {
                data.current = idx;
                renderCodeArea(tab);
            };
            container.appendChild(btn);
        });
    }

    // ---- 代码区页签（Page / Step / Assert 同一时刻只显示一个） ----
    var activeTab = 'page';

    /** 切换代码区页签：更新按钮与面板显隐，并渲染目标页签内容。 */
    function activateTab(tab) {
        if (!tab) return;
        activeTab = tab;
        var tabs = document.querySelectorAll('.code-tab');
        for (var i = 0; i < tabs.length; i++) {
            if (tabs[i].dataset.tab === tab) tabs[i].classList.add('active');
            else tabs[i].classList.remove('active');
        }
        EDITED_TABS.forEach(function (t) {
            var pane = document.getElementById('pane-' + t);
            if (pane) pane.classList.toggle('active', t === tab);
        });
        renderCodeArea(tab);
        // Monaco 在 display:none 的容器里创建时尺寸为 0，切回可见后必须手动 layout 才能正确排版。
        if (monacoOk && editors[tab]) { try { editors[tab].layout(); } catch (e) { } }
    }

    function initTabs() {
        var tabs = document.querySelectorAll('.code-tab');
        Array.prototype.forEach.call(tabs, function (btn) {
            btn.onclick = function () { activateTab(btn.dataset.tab); };
        });
    }

    // ---- 状态语义 ----
    // Java 推送的状态分两类：
    // ① 生命周期状态（page-loading/ready/inspecting/paused/stopped/ended）：决定「页面能否操作」、Start 按钮文案、提示条；
    // ② 瞬时消息（starting / grouped N / start failed: ... / bridge 相关）：只更新徽标文字，
    //    不得改动生命周期状态——否则点一次「标记为一组」就会把 paused 冲成非 paused，
    //    连 Start 按钮文案都退回 Start，用户会以为拾取态丢了。
    // page-loading 是会话启动后的初态：被测页 load 未完成前 Start 按钮必须禁用；Java 等状态里只有 ready
    // 会将其重新放行，命令层也有同源门禁，避免 UI 抢跑。
    // ended 也属生命周期状态：点「结束会话」后面板进程常驻但本轮已收尾，Start 按钮须复位为「开始拾取」，
    // 且提示条/录制指示要跟随（否则按钮会卡在结束前的「暂停拾取」文案）。
    var LIFECYCLE_STATES = { 'page-loading': true, ready: true, inspecting: true, paused: true, stopped: true, ended: true };

    // 状态原值 → 徽标文案。Java 侧可能推送未登记的状态/错误文本，此时原样显示。
    var STATUS_LABELS = {
        'page-loading': '页面加载中',
        'ready': '就绪',
        'starting': '启动中',
        'inspecting': '拾取中',
        'paused': '已暂停',
        'stopped': '已停止',
        'ended': '已结束',
        'waiting for bridge': '等待通道',
        'bridge not ready (queued)': '通道未就绪（已排队）'
    };

    /** 工具栏下方的一行说明：直接回答用户最关心的问题「现在页面能不能操作」。 */
    var STATE_HINTS = {
        'page-loading': '页面加载中 · 加载完成后才能开始拾取，请等待页面就绪。',
        'ready': '就绪：点「开始拾取」后，页面照常操作，点到的元素会自动加入 Elements 并录制动作。',
        'inspecting': '拾取中：页面可正常操作。每次点击/输入都会录制，且点到的元素自动加入 Elements。',
        'paused': '已暂停拾取：页面可正常操作，动作仍会录制；点「开始拾取」可继续收集元素。',
        'stopped': '已停止：本轮录制定稿，右侧为最终代码；可再点「开始拾取」继续补充，或点「结束会话」收尾。',
        'ended': '已结束：本轮会话收尾完成，面板窗口保留，下次拾取会话可立即复用。'
    };

    var lastStatus = '';       // 最近一次「生命周期状态」原值（用于判断是否进入新一轮拾取）
    var lastRawStatus = '';    // 最近一次任意状态的原始值（含瞬时消息，仅用于通道就绪后的复位判断）
    /** 是否正处于拾取（inspect）态：决定 Start 按钮是「开始拾取」还是「暂停拾取」。 */
    var inspectActive = false;

    function setBadge(text, cls) {
        var el = document.getElementById('status');
        if (!el) return;
        el.textContent = text;
        el.className = 'status' + (cls ? ' ' + cls : '');
    }

    /** 步骤列表标题旁的录制指示：拾取态与暂停态都在录制，区别只在于是否顺带收集元素。 */
    function renderStepsHint(s) {
        var el = document.getElementById('steps-hint');
        if (!el) return;
        if (s === 'paused') {
            el.textContent = '● 录制中（不拾取）';
            el.className = 'steps-hint recording';
            el.hidden = false;
        } else if (s === 'inspecting') {
            el.textContent = '● 拾取 + 录制中';
            el.className = 'steps-hint recording';
            el.hidden = false;
        } else {
            el.textContent = '';
            el.hidden = true;
        }
    }

    // ---- Java → 面板 回调 ----
    window.__setStatus = function (raw) {
        var s = String(raw == null ? '' : raw);
        lastRawStatus = s;
        var lifecycle = LIFECYCLE_STATES[s] === true;

        // 徽标：生命周期状态沿用语义配色，瞬时消息原样显示（失败类给红色）。
        var badgeCls = lifecycle ? s : (s.indexOf('fail') >= 0 ? 'error' : '');
        setBadge(STATUS_LABELS[s] || s, badgeCls);

        // 瞬时消息到此为止：不触碰状态机、按钮文案与提示条（理由见上方 LIFECYCLE_STATES 注释）。
        if (!lifecycle) return;

        var hint = document.getElementById('state-hint');
        if (hint) {
            var hintText = STATE_HINTS[s] || '';
            hint.textContent = hintText;
            hint.className = 'state-hint'
                + (s === 'inspecting' ? ' inspecting' : (s === 'paused' ? ' paused' : ''));
            hint.hidden = !hintText;
        }
        inspectActive = (s === 'inspecting');
        var btn = document.getElementById('btn-start');
        if (btn) {
            if (s === 'ended') {
                // 本轮已结束：面板进程常驻，但当前 launcher 会话已拆毁（引擎/生成线程已 shutdown，无法原地续拾）。
                // 点「开始拾取」只会撞死引擎报 "start failed"。故禁用按钮 + 改文案，避免误导；
                // 复用由下次代码级 inspect() 触发（届时 Java 会先推送 ready，按钮随之恢复可用）。
                btn.textContent = '本轮已结束';
                btn.disabled = true;
                btn.classList.add('ended');
            } else if (s === 'page-loading') {
                // 页面 load 未完成：按钮保持禁用，文案自解释为什么点不动；Java 推 ready 后才放行。
                btn.textContent = '页面加载中';
                btn.disabled = true;
                btn.title = '页面加载完成后才能开始拾取';
                btn.classList.remove('ended');
            } else {
                btn.textContent = inspectActive ? '暂停拾取' : '开始拾取';
                btn.disabled = false;
                btn.title = '';
                btn.classList.remove('ended');
            }
        }
        renderStepsHint(s);
        // 只在「进入新一轮拾取」时清空步骤：从 paused 恢复拾取属于同一轮，不能清掉已录动作。
        if (s === 'inspecting' && lastStatus !== 'paused') {
            // R7-04：新一轮拾取同时清空 Elements / Steps 与两侧序号，避免从 501 起编号、entries 泄漏。
            var sl = document.getElementById('steps-list');
            if (sl) sl.innerHTML = '';
            var tb = document.querySelector('#elements-table tbody');
            if (tb) tb.innerHTML = '';
            entries = {};
            window.__codegenStepsSeq = 0;
            window.__codegenElementsSeq = 0;
            updateStepsCount();
            updateElementsCount();
        }
        lastStatus = s;
    };

    function fillPickedRow(tr, row, idx) {
        tr.children[1].textContent = idx;
        tr.children[2].textContent = row.name || '(no name)';
        tr.children[3].textContent = row.role;
        tr.children[4].textContent = row.selector;
        tr.children[5].textContent = row.score;
        if (row.revisionReason) markRevised(tr, row.revisionReason);
    }

    window.__onPicked = function (e) {
        var id = String(e.pickId);
        // 修订可能先于行渲染到达（拾取线程推行、生成线程复核）：以已记录的修订版为准，
        // 否则面板会一直显示被复核推翻的 role 策略，与代码 Tab 里的产物不一致。
        var row = entries[id] || e;
        entries[id] = row;
        var tbody = document.querySelector('#elements-table tbody');
        if (!tbody) return;
        // 同一 pickId 可能因为回放/重复推送再次到达：就地刷新，绝不建重复行、也不重复递增序号。
        var existing = tbody.querySelector('tr[data-pick-id="' + id + '"]');
        if (existing) {
            fillPickedRow(existing, row, existing.children[1].textContent);
            return;
        }
        var tr = document.createElement('tr');
        tr.dataset.pickId = id;
        var idx = (window.__codegenElementsSeq = (window.__codegenElementsSeq || 0) + 1);
        tr.innerHTML = '<td><input type="checkbox" class="pick-check" /></td>'
            + '<td></td><td></td><td></td><td></td><td></td>';
        fillPickedRow(tr, row, idx);
        tr.onclick = function (ev) {
            // 勾选框自身不触发「高亮」，否则勾选操作会被当成选择该行
            if (ev && ev.target && ev.target.classList && ev.target.classList.contains('pick-check')) return;
            selectRow(tr, id);
        };
        tbody.appendChild(tr);
        // N-16/R7-04：列表只保留最近 500 行；同步回收 entries，避免 DOM 裁剪后 map 仍无限增长。
        while (tbody.children.length > 500) {
            var removed = tbody.removeChild(tbody.firstChild);
            if (removed && removed.dataset && removed.dataset.pickId) delete entries[removed.dataset.pickId];
        }
        updateElementsCount();
    };

    /** 刷新 Elements 标题右侧的条目计数。 */
    function updateElementsCount() {
        var el = document.getElementById('elements-count');
        if (!el) return;
        var total = window.__codegenElementsSeq || 0;
        el.textContent = total + ' 项' + (total > 500 ? '（显示最近 500）' : '');
    }

    /** 就地修订的可见标记：琥珀色左边框 + Locator 列的"复核后"角标（悬停给出原因）。 */
    function markRevised(tr, reason) {
        tr.classList.add('revised');
        tr.title = 'role 经 Playwright 引擎复核未通过（' + reason + '），已就地回退为 CSS 定位';
    }

    /**
     * Java 回执：该条目已被修订（role 引擎复核不通过 ⇒ 策略回退 CSS）。
     *
     * 就地更新同一行（按 pickId 定位），绝不新增行：用户看到的是"这一条的选择器变了"，
     * 而不是"又多了一条同名元素"。行尚未渲染时只记 entries（`__onPicked` 渲染时取修订版）。
     */
    window.__onPickedRevised = function (e) {
        var id = String(e.pickId);
        entries[id] = e;
        var tr = document.querySelector('#elements-table tbody tr[data-pick-id="' + id + '"]');
        if (!tr) return;
        fillPickedRow(tr, e, tr.children[1].textContent);
        markRevised(tr, e.revisionReason || '引擎复核不唯一');
    };

    /** Java 回执：这些行已被标记为「一组元素」→ 生成一个 PageElementList。 */
    window.__onGrouped = function (ids) {
        var set = {};
        for (var i = 0; i < ids.length; i++) set[String(ids[i])] = true;
        var rows = document.querySelectorAll('#elements-table tbody tr');
        for (var j = 0; j < rows.length; j++) {
            var tr = rows[j];
            if (!set[tr.dataset.pickId]) continue;
            tr.classList.add('grouped');
            var cb = tr.querySelector('.pick-check');
            if (cb) cb.checked = false;
            var roleCell = tr.children[3];
            if (roleCell && roleCell.textContent.indexOf('[组]') < 0) {
                roleCell.textContent = '[组] ' + roleCell.textContent;
            }
        }
    };

    var stepsScrollRaf = 0;
    /** 一帧内多条动作只做一次 scrollHeight 读取 + scrollTop 写入，避免逐条触发布局。 */
    function scheduleStepsScroll() {
        if (stepsScrollRaf) return;
        var run = function () {
            stepsScrollRaf = 0;
            var body = document.getElementById('steps-body');
            if (body) body.scrollTop = body.scrollHeight;
        };
        if (window.requestAnimationFrame) stepsScrollRaf = window.requestAnimationFrame(run);
        else { stepsScrollRaf = 1; setTimeout(run, 16); }
    }

    window.__onAction = function (a) {
        var list = document.getElementById('steps-list');
        if (!list) return;
        var li = document.createElement('li');
        // 动作类型由 Java 决定：click / fill / pick（拾取）。不再把未知类型硬映射成 click，
        // 否则「拾取」会显示成「点击」，与用户实际做的操作不符。
        var type = a.type || 'click';
        li.className = 'step-' + type;
        var label = a.label || '(element)';
        var text = (a.seq != null ? a.seq + '. ' : '') + '[' + type + '] ' + label;
        if (a.value) text += ' = "' + String(a.value).replace(/"/g, '\\"') + '"';
        li.textContent = text;
        if (a.seq != null) {
            window.__codegenStepsSeq = Math.max(window.__codegenStepsSeq || 0, Number(a.seq) || 0);
        } else {
            window.__codegenStepsSeq = (window.__codegenStepsSeq || 0) + 1;
        }
        // N-16：Steps 同样只保留最近 500 行，seq 来自 Java，显示真实总步数。
        list.appendChild(li);
        while (list.children.length > 500) list.removeChild(list.firstChild);
        updateStepsCount();
        // 步骤实时跟随：一帧内多条动作合并为一次滚动，始终显示最新一条。
        scheduleStepsScroll();
    };

    /** 刷新 Recorded Steps 计数（标题右侧「N 步 · 自动跟随」）。 */
    function updateStepsCount() {
        var el = document.getElementById('steps-count');
        if (!el) return;
        var total = window.__codegenStepsSeq || 0;
        el.textContent = total + ' 步 · 自动跟随' + (total > 500 ? '（显示最近 500）' : '');
    }

    /**
     * O4：把推送拆成「缓存」与「渲染」两步。
     * 后台 tab 只更新 codeByTab，不 setValue / 不 tokenize；切回该 tab 时 activateTab 会补渲染。
     */
    function applyCodeBlocks(tab, blocks) {
        if (!tab || !blocks) return;
        // 实时增量生成会反复推送：按「页面标签」恢复选中块。页面顺序变化后索引会漂移到另一页，
        // label 才是稳定身份；仅在旧块没有 label（单页历史推送）时才退回索引。
        var prev = codeByTab[tab];
        var current = 0;
        if (prev && prev.blocks && prev.current != null) {
            var old = prev.blocks[prev.current];
            var previousLabel = old && old.label;
            if (previousLabel) {
                for (var i = 0; i < blocks.length; i++) {
                    if (blocks[i].label === previousLabel) { current = i; break; }
                }
            } else if (prev.current < blocks.length) {
                current = prev.current;
            }
        }
        codeByTab[tab] = { blocks: blocks, current: current };
        if (tab === activeTab) renderCodeArea(tab);
    }

    /** Java 推送某个 Tab 的产物：缓存起来，仅当它正是当前 Tab 时才立即渲染（不抢焦点）。 */
    window.__onCode = function (p) {
        // 多页面场景：直接收到按页拆好的 blocks；旧单页推送（仅 code 字段）退化为单块。
        var blocks;
        if (p.blocks && p.blocks.length) {
            blocks = p.blocks.map(function (b) { return { label: b.label || '', code: b.code || '' }; });
        } else {
            blocks = [{ label: '', code: p.code || '' }];
        }
        applyCodeBlocks(p.tab, blocks);
    };

    /** O4：一轮 regen 的三栏产物一次推送，Java 侧从 3 次 evaluate 降到 1 次。 */
    window.__onCodeBatch = function (p) {
        EDITED_TABS.forEach(function (tab) {
            if (!p[tab]) return;
            var blocks = p[tab].map(function (b) { return { label: b.label || '', code: b.code || '' }; });
            applyCodeBlocks(tab, blocks);
        });
    };

    /**
     * 面板内容跟随：Java 端在拾取/切页时调用，把三栏代码区切到对应页面块。
     *
     * <p>对齐键 = 页面类名（与产物分块 label 同源）：Page 栏块 label 即页面类名；
     * Step / Assert 栏为页面类名去掉 {@code Page} 后缀后加 {@code Steps} / {@code Assertions}
     * —— 两端同构于 {@code CodegenTarget} 派生规则。找不到目标块（该页产物尚未生成，
     * 或碰撞去重后类名不同）时静默忽略：保持当前选中页不变，下一次 {@code __onCode}
     * 仍按用户选中页保持。
     */
    window.__codegenFocusPage = function (pageClassName) {
        if (!pageClassName) return;
        var base = (pageClassName.length > 4 && pageClassName.slice(-4) === 'Page')
                ? pageClassName.slice(0, -4) : pageClassName;
        EDITED_TABS.forEach(function (tab) {
            var data = codeByTab[tab];
            if (!data || !data.blocks || !data.blocks.length) return;
            var want = pageClassName;
            if (tab === 'step') want = base + 'Steps';
            else if (tab === 'assert') want = base + 'Assertions';
            for (var i = 0; i < data.blocks.length; i++) {
                if (data.blocks[i].label === want) {
                    data.current = i;
                    // O4：后台 tab 只改选中块，真正渲染留到 activateTab，避免一次 focus 连续刷三栏。
                    if (tab === activeTab) renderCodeArea(tab);
                    return;
                }
            }
        });
    };

    // ---- 交互：点击列表项 → 通知 Java 高亮被测页元素（类 page.pause） ----
    function selectRow(tr, pickId) {
        var rows = document.querySelectorAll('#elements-table tbody tr');
        for (var i = 0; i < rows.length; i++) rows[i].classList.remove('selected');
        tr.classList.add('selected');
        try { window.__codegenCmd('highlight', pickId); } catch (e) { /* binding 未就绪时忽略 */ }
    }

    /** 收集勾选的行 id（≥2 才允许成组）。 */
    function checkedIds() {
        var ids = [];
        var rows = document.querySelectorAll('#elements-table tbody tr');
        for (var i = 0; i < rows.length; i++) {
            var cb = rows[i].querySelector('.pick-check');
            if (cb && cb.checked) ids.push(rows[i].dataset.pickId);
        }
        return ids;
    }

    // ---- 面板 → Java 命令 ----
    /**
     * 统一出口：桥未就绪时把原因显示到状态徽标（而不是抛 TypeError 静默无反应），
     * 便于「点了没反应」时一眼看出是通道问题还是业务问题。
     */
    function send() {
        // N-22：__codegenCmd 在本 IIFE 顶部即定义，"桥未就绪排队"分支不可达；
        // 真有注入失败时由 Java 侧状态推送显示，不再给每条命令起一个 200ms 轮询器。
        try {
            window.__codegenCmd.apply(null, Array.prototype.slice.call(arguments));
        } catch (e) {
            if (typeof window.__setStatus === 'function') window.__setStatus('command failed: ' + (e && e.message));
        }
    }

    // 拾取开关：页面交互始终可用（拾取不再拦截鼠标事件），按钮只控制「是否把点到的元素加入 Elements」。
    // 拾取态点它 = 暂停拾取（动作仍录制）；非拾取态点它 = 开始拾取（每次开始 = 产物里的一步）。
    document.getElementById('btn-start').onclick = function () {
        send(inspectActive ? 'pause' : 'start');
    };
    // v2.20：面板移除「停止」按钮 —— 定稿语义由「结束会话」承载（未定稿会先定稿），
    // 避免两个按钮功能重叠；Java "stop" 命令保留（被测页控制条仍使用），此处不再绑定面板按钮。
    document.getElementById('btn-end-session').onclick = function () { send('endSession'); };
    // 产物出口：Java 侧把最近一次定稿的三栏写成 .java 文件，并把绝对路径回显到状态条。
    document.getElementById('btn-export').onclick = function () { send('export'); };
    // P2-04：按弹窗类型分别录制动作，一条用例可同时覆盖 confirm 取消 / alert 确认。
    // beforeunload 由 Java 侧恒定 accept（放行导航），不在 UI 暴露。
    function sendDialogPolicies() {
        send('dialogPolicy', ['alert', 'confirm', 'prompt'].map(function (type) {
            return type + '=' + document.getElementById('sel-dialog-' + type).value;
        }).join(','));
    }
    ['alert', 'confirm', 'prompt'].forEach(function (type) {
        document.getElementById('sel-dialog-' + type).onchange = sendDialogPolicies;
    });
    sendDialogPolicies();   // 初始默认值同步给 Java（与旧 session 默认 accept 等价）
    document.getElementById('btn-group').onclick = function () {
        var ids = checkedIds();
        if (ids.length < 2) { window.alert('请至少勾选 2 个元素，再「标记为一组」。'); return; }
        send.apply(null, ['group'].concat(ids));
    };

    // R5-23 / N-22：watchBridge() 与 send() 排队分支均已删除——脚本顶部自己定义 __codegenCmd，
    // 桥异常由 Java 侧状态推送显示，不再靠客户端轮询补发。
    initTabs();
    bootMonaco();
})();
