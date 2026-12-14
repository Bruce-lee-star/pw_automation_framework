---
name: api-capture
description: "Use when a test has to read what the page actually sent or received: wait for a specific API after an action, inspect a captured response body, or fail a step on a mismatched response."
argument-hint: "Endpoint or page action plus what to verify"
---

# ApiCaptureContext

## 一句话

`ApiCaptureContext.getCurrent()` 是**读采集数据的门面**：页面发了什么请求、回了什么体、走的哪个渠道、属于哪个页面，全从这里查。它不负责拦截——拦截与契约在 `RouteDSL`，这里只读。

## 隔离维度是 BrowserContext

`getCurrent()` 返回的是无状态门面（单例），**数据按当前线程的 `BrowserContext` 解析**。所以：

- 并行用例天然隔离，不需要自己 new，也不该把它当静态仓库往里塞东西。
- 没建上下文时各方法安全返回空；`pw-route` 不在 classpath 时同样降级为空 `null`，不抛异常。

## 查询方法

| 方法 | 返回 | 说明 |
| --- | --- | --- |
| `getAllApiCalls()` | 全部记录 | 按采集顺序 |
| `getAllLastApiCalls()` | 每个 endpoint 的最近一条 | 做"最终态"断言用 |
| `getLastApiCall(endpoint)` | 单条 / `null` | endpoint 口径：pattern 精确匹配**或** URL 前缀 |
| `getStoredResponse(endpoint)` | 响应体文本 / `null` | 等价 `getLastApiCall(endpoint).responseBody()` |
| `getCallsByUrl(url)` | 列表 | 精确 URL |
| `getCallsByChannel("MOCK")` | 列表 | `MOCK` / `MODIFY` / `MONITOR` / `DELAY`，大小写不敏感 |
| `getCallsByOwner(pageId)` | 列表 | popup / 多标签场景排除别页流量 |
| `waitForApi(pred, timeoutMs)` | 单条 / `null` | 轮询等待，非消费式 |
| `waitForApiSince(minSeq, pred, timeoutMs)` | 单条 / `null` | 只认序号 ≥ minSeq 的记录 |
| `waitForApiFromOwner(pageId, minSeq, pred, timeoutMs)` | 单条 / `null` | 归属 + 序号双重隔离 |
| `capturedApiSequence()` | long | 已分配序号；无实现时 `-1` |

## 三个必须知道的语义

**1. 只返回"已物化"的记录。** 请求刚命中规则（`MATCHED`）或响应刚到但 body 尚未在业务线程物化（`ARRIVED`）时，只读查询看不到它。所以"刚点完立刻查"经常是 `null`——这不是采集坏了，是查早了。

```java
CapturedApiCallView call = ApiCaptureContext.getCurrent()
        .waitForApi(v -> v.url().contains("auth/login"), 10_000);
```

**2. 默认只采 MONITOR 渠道。** MOCK / MODIFY / DELAY 的记录要靠 `RouteDSL` 上显式 `.capture()`，或全局 `route.capture.all.type=true`。查 `getCallsByChannel("MOCK")` 空，先确认是不是压根没采。

**3. 会缺记录的几种情况**（记录停在未物化阶段，不进入只读查询）：3xx 重定向、SSE 流式、句柄回收、读取失败、超时；另外 `.captureBody(false)` 的记录存在但 `responseBody()` 是 `null`。

## 消除"过期命中"

只增队列不区分导航代次时，上一轮迟到的响应会让这一轮的等待"通过"——测试绿了，但根本没验证本轮流量。标准写法是**先取序号，再触发，再按序号等**：

```java
var capture = ApiCaptureContext.getCurrent();
long before = capture.capturedApiSequence();        // 动作之前

clickSubmit();

CapturedApiCallView call = capture.waitForApiSince(
        before + 1,                                  // 只认本次动作之后的记录
        v -> v.method().equals("POST") && v.url().contains("transfer/submit"),
        15_000);
```

popup 场景再叠一层归属：

```java
long before = capture.capturedApiSequence();
clickOpenPopup();
String owner = capture.waitForApi(v -> v.url().contains("popup/home"), 10_000).origin().ownerPageId();
CapturedApiCallView call = capture.waitForApiFromOwner(owner, before + 1,
        v -> v.url().contains("popup/init"), 10_000);
```

`origin()` 里的 page / frame id **只在本次 JVM 运行内稳定**，不要写进用例数据、不要跨进程传。

## 一条记录里有什么

`CapturedApiCallView`：`pattern` · `method` · `url` · `requestHeaders` · `requestBodyPreview`（可能截断）· `responseStatus`（响应未到为 `null`）· `responseHeaders` · `responseBody` · `responseBodyTruncated` · `durationMs` · `timedOut` · `recordedAtMillis` · `channels` · `contentType` · `responseBodyBytes` · `origin` · `stage` · `bodyUnavailableReason`。

`bodyUnavailableReason` 是固定英文文案，`null` 表示没有异常——排查"为什么 body 是空的"先看它。

## 断言与失败报告

步骤内的断言失败不该靠 `assert` 硬抛，框架提供统一出口（`CaptureContext` SPI，web 侧注入）：

- `markStepStart()`：标步骤边界，之后采集的记录归这一步。
- `hasAssertionFailures()`：本步骤是否有断言失败。
- `buildFailureReport()` / `buildFailureDetails()`：明细报告。
- `getActiveRequests()` / `awaitCompletion(timeoutMs)`：还有多少请求在飞、等它们收尾。

报告正文里的 URL 与 body 走统一脱敏；**自己也不要把原始 body 抄进报告或日志**。

## 常见错误清单

1. 用 `Thread.sleep` 等接口 → 换 `waitForApi` / `waitForApiSince`，否则并行下必然不稳。
2. 循环 `getStoredResponse` 轮询 → 同上，等待语义已经封装好了。
3. 拿 `getLastApiCall` 当"等到了" → 它是即时查询，不看时序。
4. `getAllApiCalls()` 里捞"最近一次" → 用 `getAllLastApiCalls()` 或 `getLastApiCall`，别自己按时间排序。
5. 把 `origin().ownerPageId()` 存进用例数据 → 跨运行即失效。
6. 收尾复核时先 `RouteDSL.dumpCaptured` → 记录被消费，后面的断言全空；复核用 `peekCaptured`。
7. 查不到就怀疑采集坏了 → 先看渠道是否采集、body 是否被关、`bodyUnavailableReason` 说了什么。