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
- 响应体默认就采；确实不要体时 `.captureBody(false)`，超大响应用 `captureBodyLimitBytes(n)` 设上限——否则日志与报告会被一整页 JSON 撑爆。
- 监控断言失败不会静默：`CaptureContext.hasAssertionFailures()` 可查，`buildFailureReport()` 出明细。要在步骤边界上判定，先进 `markStepStart()`。

## 常见错误清单

1. pattern 太短 → 命中范围超出预期，把别的用例的流量也拦了。
2. 只 `done()` 没 `start()` → 规则从未生效。
3. 在 `mock()` 上既写 `body(...)` 又写 `interceptResponse()` → 提交阶段直接失败。
4. 断言写成了页面文案的中文，而接口返回的是英文码值 → 断言口径要跟着接口契约，不是跟着 UI。
5. `delay` 当成"超时"用 → 它只延迟放行，不会让请求失败；要演练失败请用 `mock().status(504)`。
6. 用 `dumpCaptured` 做收尾复核 → 记录被消费掉，后面再用就空了。