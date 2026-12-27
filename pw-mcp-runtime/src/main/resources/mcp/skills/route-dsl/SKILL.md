---
name: route-dsl
description: "Use when a test needs network control: mock a backend response, assert a request/response contract, rewrite a request, or make an API slow, without touching the real service."
argument-hint: "Endpoint to control plus the behaviour to fake or assert"
---

# RouteDSL

## 一句话

`RouteDsl` 是**声明式的网络契约层**：一条规则 = 匹配面 + 能力 + 断言，注册后由框架统一接管 Playwright 的 `route`，业务代码不再出现 `context.route(...)` 和手写 handler。

```java
RouteDsl.on(ctx)
        .api("/api/user")
        .mock().status(200).contentType("application/json").body("{\"code\":0,\"name\":\"old\"}")
        .replaceField("$.code", 1)
        .register();
```

## 入口

| 写法 | 用途 |
| --- | --- |
| `RouteDsl.on(page)` / `RouteDsl.on(context)` | 单条规则，链到 `.register()` 立即生效 |
| `RouteDsl.session(context)` | 一段用例多条规则，`start()` 一次性提交、`close()` 一次性注销 |
| `RouteDsl.on(ctx).websocket("/ws/echo").monitor()` | 推荐写法：先绑定 WebSocket 匹配串（直接写路径，不用 `**`），再选 `monitor` / `modify` / `delay` / `mock` |
| `RouteDsl.on(ctx).websocket()`（或 `WebSocketRouteDsl.on(ctx)`） | 不绑定 glob，逐条链到 `.monitor(glob)` / `.modify(glob)` / `.delay(glob)` / `.mock(glob, ...)` |
| `RouteDsl.waitForUiFunction(page, fn, arg, timeoutMs)` | 等页面函数出现（页面未就绪时别硬点） |

`register()` 返回的句柄 `close()` 幂等；即使不持有也不泄漏——`BrowserContext` 关闭时整体回收。

## 匹配面：pattern 是端点，不是正则

`api("profile/list")` 会被归一化成 `**/profile/list**` 的 glob。三个直接后果：

1. **写相对端点就能命中**，不必拼绝对 URL、不必带域名。
2. **pattern 越短越容易过匹配**。`api("list")` 会命中任何 URL 里含 `list` 的请求。
3. 想精确就叠加条件，而不是把 pattern 写得更长：

```java
RouteDsl.on(ctx).api("profile/list")
        .matchMethod("POST")          // GET/POST 精确，忽略大小写
        .matchQuery("type", "vip")    // query 精确，多个 matchQuery 同时满足
        .monitor().expectStatus(200).register();
```

可用条件：`matchMethod` · `resourceType`（`document`/`xhr`/`fetch`/`image`…）· `onlyXhr` / `onlyFetch` / `onlyApi` / `onlyApiCall` · `matchHeader` · `matchQuery` · `matchBodyRegex`（Java 正则）· `matchContentType` · `matchReferrer` · `matchOrigin` · `matchFrameUrl` · `onlyMainFrame` / `allowAllFrames`。

条件不满足的请求**不进入本规则**，落到下一个匹配 pattern——所以有条件时要确认兜底规则没把它捞走。

## 四种能力

| 能力 | 做什么 | 典型用途 |
| --- | --- | --- |
| `monitor()` | 只观察，断言 status / 响应体 / 表单字段 | 验证"点了提交到底发了什么、回了什么" |
| `mock()` | 直接给响应，或用真实响应改写字段 | 造异常分支、造边界数据、断网演练 |
| `modifyRequest()` | 改请求头、方法、body/表单字段 | 造越权请求、造缺字段请求 |
| `delay(n)` | 延迟放行原始请求（不拦截响应，fail-open） | 验证 loading 态、超时兜底 |

### monitor：断言写在规则里

```java
RouteDsl.on(ctx).api("auth/login")
        .monitor()
        .expectStatus(200)
        .expectJsonPath("$.code", 0)
        .expectBodyContains("\"token\"")
        .timeout(10)                 // 秒；0 = 永不超时
        .register();
```

可选断言：`expectStatus` · `expectJsonPath(path, expected)` · `expectBodyContains` · `expectBodyRegex` · `expectFormField(key, value)`。`record(true)` 留存记录，`times(n)` 要求命中次数。

### mock：静态体、真实体改写、条件改写

```java
// 完全伪造
.api("profile/detail").mock().status(200).body("{\"code\":0,\"level\":\"V1\"}").register();

// 拿真实响应再改一个字段（走 context.request() 取真实响应）
.api("profile/detail").mock().interceptResponse().mockReplaceField("$.level", "V9").register();

// 从 classpath 夹具读，按需覆盖字段
.api("profile/detail").mock().mockBodyFromFile("fixtures/profile.json", Map.of("level", "V9")).register();

// 条件改写：满足条件才改
.api("pay/status").mock().when("$.code", "==", 0).thenSet("$.needOtp", true).done();
```

`body(...)` 接受字符串、`byte[]`、对象（自动序列化）；`mockBodyFromFile` 只认 classpath 资源。`interceptResponse()` 与静态 `body(...)` **互斥**，冲突在 `done()` 阶段就报错，不会带到运行时。

### modifyRequest：改发出去的请求

```java
.api("transfer/submit")
        .modifyRequest()
        .setRequestHeader("x-channel", "MOBILE")
        .modifyRequestBody("$.amount", "0.01")
        .register();
```

请求头：`setRequestHeader(s)` / `removeRequestHeader`；结构与表单：`modifyRequestBody` / `addRequestBodyField` / `removeRequestBodyField` / `modifyFormField` / `addFormField` / `removeFormField`（JSONPath；存在即改，缺失按路径创建）。

### delay：只慢，不改

```java
.api("profile/list").delay(3).done().start();     // 固定 3 秒
.api("profile/list").delay(1).randomDelay(1, 5).done().start();   // 每次在 [1,5] 秒内随机
```

DELAY **不拦截响应**，收到请求后等一会儿再放行原始请求；链式上加 `matchMethod` 等条件同样有效。

## WebSocket 路由：MONITOR / MODIFY / DELAY / MOCK

WebSocket 能力与 HTTP RouteDSL 共享 `BrowserContext` 生命周期与清理（`RouteSession.close()`、`RouteDsl.clearRules/clearRulesAll/resetAll`、`WebSocketLifecycleImpl.clearContext`），但入口是 `websocket()`。String 匹配串默认按 **URL path** 匹配：直接写 `/ws/echo` 即可，不需要 `**`，框架层会忽略 scheme/host/port/query 并补齐缺失的前导 `/`（含 `{ws,wss}/echo` 花括号写法）；含 `://` 的完整 URL glob（scheme 仅允许 `ws`/`wss`）与 `Pattern` 仍按完整 URL 匹配（`Pattern` 为正则查找）。路径模式中若出现 `?key=value` 形式的 query 写法会在注册期被拒绝，query 敏感匹配请使用完整 URL glob 或 `Pattern`。

**单 Dispatcher 架构与固定能力优先级**：同一 `BrowserContext` 只向 Playwright 注册**一个**原生 `routeWebSocket` catch-all handler；所有规则在框架内部统一派发，不再按能力各自注册原生 handler。四种能力固定优先级为 **`MOCK > MODIFY > DELAY > MONITOR`**（不提供用户自定义 priority 参数）：MOCK 作为最上游决定真实上游或 Mock 替身；帧阶段固定为 `MODIFY → DELAY → MONITOR → 出口`，page→server 与 server→page 两个方向顺序一致，MOCK 生成帧同样经过 `MODIFY → DELAY → MONITOR` 再到页面。同能力规则：MOCK / MODIFY / DELAY 重叠 glob 注册阶段 fail-fast 抛 `WebSocketRouteConflictException`（String glob 用 NFA 状态乘积精确判断交集；涉及 `Pattern` 的正则语义交集不可判定，按保守策略同能力注册直接 fail-fast）；MONITOR 只读，支持同 URL 多句柄按注册顺序全部串联观察。String 模式在注册阶段先编译校验（空白或非法 glob 直接抛 `IllegalArgumentException`，且不创建 runtime / 原生 dispatcher），并缓存匹配 Pattern。`on(Page)` 当前规范化为所属 `BrowserContext` 作用域注册（Page 与 Context 同属一个规则池）。

| 能力 | 作用 | 是否改变帧 |
| --- | --- | --- |
| `monitor(glob)` | 连接真实服务端，双向帧原样透传，按文本/二进制/方向匹配并断言，可 `awaitMatch()` / `awaitConnection()`；同 URL 多个 MONITOR 按注册顺序全部串联观察 | 否 |
| `modify(glob)` | 按方向声明式替换/丢弃/透传帧，同句柄首条命中规则生效；同 URL 重叠注册 fail-fast；优先级高于 DELAY / MONITOR | 是（未命中透传） |
| `delay(glob)` | 按方向延迟转发匹配帧，未命中立即透传，队列超限 fail-open；同 URL 重叠注册 fail-fast；优先级高于 MONITOR | 否（只慢） |
| `mock(glob, options/handler)` | 直接接管 WebSocket 会话并按静态帧或 handler 回帧；重叠 MOCK glob 注册 fail-fast；优先级最高，Mock 生成帧继续经过 MODIFY / DELAY / MONITOR | 是（完全伪造） |

```java
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDirection;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketRouteHandle;

// 推荐入口：先绑定 glob，再选能力（与 HTTP api(pattern).monitor() 对齐）
WebSocketRouteHandle handle = RouteDsl.on(ctx).websocket("/ws/echo")
        .monitor()
        .expectTextContains("hello")
        .direction(WebSocketDirection.SERVER_TO_PAGE)   // ANY / PAGE_TO_SERVER / SERVER_TO_PAGE
        .timeoutMs(4000)                               // 毫秒
        .minMatches(1)
        .autoStopOnMatch(false)
        .register();
// handle.close(); 或 try-with-resources 自动关闭

// MONITOR：观察真实回显并等待断言命中
try (var monitor = RouteDsl.on(ctx).websocket("/ws/echo")
        .monitor()
        .expectTextContains("hello")
        .register()) {
    // ... 触发真实 WebSocket 往返 ...
    monitor.awaitMatch();          // 返回命中的 WebSocketFrameView；超时或提前关闭抛 AssertionError
    monitor.awaitConnection();
    monitor.assertNoFailures();
}

// MODIFY：首条命中规则生效；支持 replaceText(String|Function)、replaceBinary(byte[]|Function)、drop()、forward()
try (var modify = RouteDsl.on(ctx).websocket()
        .modify("/ws/echo")
        .pageToServer()
            .whenTextContains("ping")
            .replaceText("pong")
        .serverToPage()
            .whenTextRegex("pong")
            .replaceText(frame -> frame.text().toUpperCase())
        .register()) {
    modify.assertNoFailures();
}

// DELAY：按方向延迟，默认 maxPendingFrames=256；逻辑关闭/连接关闭会取消待发送帧
try (var delay = RouteDsl.on(ctx).websocket()
        .delay("/ws/echo")
        .pageToServer()
            .whenTextContains("slow")
            .delayMs(350)              // 毫秒
        .maxPendingFrames(16)
        .register()) {
    delay.assertNoFailures();
}
```

WS 帧匹配条件：`whenAny()` / `whenFrame(Predicate<WebSocketFrameView>)` / `whenTextEquals` / `whenTextContains` / `whenTextRegex` / `whenBinaryEquals`。可观测计数：MONITOR 的 `connectionCount()` / `closedConnectionCount()` / `frameCount()` / `matchedCount()` / `lastMatch()` / `frames()`；MODIFY 的 `modifiedCount()` / `droppedCount()` / `ruleCount()`；DELAY 的 `delayedCount()` / `pendingDelayedFrames()` / `ruleCount()`。

**统一句柄**：四类句柄都实现 `WebSocketRouteHandle`（`isActive()` / `failureCount()` / `failures()` / `assertNoFailures()` / `close()`），可统一收集、统一关闭。`close()` 幂等，失败计数在关闭后仍保留，适合 try-with-resources 收尾后断言。

**注销口径**：句柄 `close()` 一律**逻辑注销**——不 `unroute`、不关真实连接；关闭后规则立即从运行时摘除：MONITOR 停止观察/匹配，MODIFY 停止改写，DELAY 取消待发送帧并立即透传，MOCK 规则不再拦截新连接。运行时保留那唯一一个原生 handler 以复用；全部规则清空后，新连接退化为「连接真实服务端 + 双向透传」，不累积、不重复注册原生 handler。已建立连接上的能力句柄关闭后，按该句柄既有语义转为透传。直接调用 `context.close()` 会通过 Context `onClose` 钩子自动清理 runtime、句柄注册表与证据；MOCK 连接真实服务端时，服务端主动关闭会通知 handler `onClose` 并幂等传播到页面。Context 关闭清理后迟到注册会被 `WebSocketContextGuard` 拒绝（`IllegalStateException`）；`clearRules` 不标记关闭，允许同 Context 重新注册。

**只清 WebSocket（不影响 HTTP Route）**：`RouteDsl.on(ctx).websocket().clearRules()`、`WebSocketRouteDsl.clearRules(ctx)`、`WebSocketRouteDsl.clearRulesAll()`，返回本次实际关闭的句柄数；重复调用返回 0。动作或谓词异常均 fail-open 透传并计入 `failureCount()`，用 `assertNoFailures()` 暴露。

本地真实 E2E 靶场：`ws://127.0.0.1:8900/ws/echo`（`RouteTestBedServer 8899` 自动启动，或 `WebSocketEchoServer 8900`）；参考用例 `WebSocketRouteCapabilityE2ETest`。

## 提交：`register()` 还是 `done().start()`

- `register()`：一段立即提交，返回可注销句柄，适合"一条规则一句话"。
- `done()`：只把这段累积到 pending，回到根构建器；最后 `start()` 一起提交。适合 mock + modify + monitor 组合成一组再统一生效。`pendingCount()` 能看到还没提交几条。

不要让规则只 `done()` 而没有 `start()`——那是**配置了但从未生效**，看起来一切正常，断言永远不会触发。

## 收尾与清理

```java
try (var session = RouteDsl.session(ctx)) {
    session.api("a/b").mock().body("{}").register();
    // 用例体
}   // 退出即精准注销本批
```

- `RouteDsl.clearRules(ctx)` / `clearRulesAll()`：清规则；`resetAll()`：连采集一起清。
- `stopMock(ctx, pattern)` / `stopMonitor` / `stopModify` / `stopDelay` / `stopApi`：**只停某个 pattern 的某个能力**，路由仍注册；在途请求按进入时快照走完；重新 `register` 即恢复。返回 `false` 表示本来就没注册或已停。
- `dumpCaptured(ctx)`：**取走**已采集记录（消费式，第二次返回空）；`peekCaptured(ctx)`：**只看不动**。场景收尾复核用 `peek`，跨步骤传递数据用 `dump`。

## 采集与断言的落地口径

- 默认只有 `MONITOR` 渠道会被采集。MOCK / MODIFY / DELAY 的记录要显式 `.capture()`，或全局打开 `route.capture.all.type=true`。
- 响应体默认就采且**整份保留、不截断**（供"取整响应改节点后当 mock 回放"）；不要体时 `.captureBody(false)`。`captureBodyLimitBytes(n)` 仅保留配置位，不参与截断。
- 监控断言失败不会静默：`CaptureContext.hasAssertionFailures()` 可查，`buildFailureReport()` 出明细。要在步骤边界上判定，先进 `markStepStart()`。

## 常见错误清单

1. pattern 太短 → 命中范围超出预期，把别的用例的流量也拦了。
2. 只 `done()` 没 `start()` → 规则从未生效。
3. 在 `mock()` 上既写 `body(...)` 又写 `interceptResponse()` → 提交阶段直接失败。
4. 断言写成了页面文案的中文，而接口返回的是英文码值 → 断言口径要跟着接口契约，不是跟着 UI。
5. `delay` 当成"超时"用 → 它只延迟放行，不会让请求失败；要演练失败请用 `mock().status(504)`。
6. 用 `dumpCaptured` 做收尾复核 → 记录被消费掉，后面再用就空了。