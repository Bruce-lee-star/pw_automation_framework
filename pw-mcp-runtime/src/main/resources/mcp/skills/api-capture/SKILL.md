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

## 方法与语义

| 方法 | 返回 | 说明 |
| --- | --- | --- |
| `getAllApiCalls()` | 全部记录 | 按采集顺序 |
| `getAllLastApiCalls()` | 每个 endpoint 的最近一条 | 做"最终态"断言用 |
| `getLastApiCall(endpoint)` | 单条 / `null` | endpoint 口径：pattern 精确匹配**或** URL 前缀 |
| `getStoredResponse(endpoint)` | 响应体文本 / `null` | 等价 `getLastApiCall(endpoint).responseBody()` |
| `getCallsByUrl(url)` | 列表 | 精确 URL |
| `getCallsByChannel("MOCK")` | 列表 | `MOCK` / `MODIFY` / `MONITOR` / `DELAY`，大小写不敏感 |
| `getCallsByOwner(pageId)` | 列表 | popup / 多标签场景排除别页流量 |
| `waitForApi(endpoint, action, timeoutMs)` | 快照 / `null` | 先执行 `action`，事件等待真实响应并返回 `CapturedApiCallView`（不依赖采集历史轮询） |
| `waitForApiResponse(endpoint, action, timeoutMs)` | 响应体文本 / `null` | 同上，只返回响应体文本 |

```java
String body = ApiCaptureContext.getCurrent().waitForApiResponse(
        "/api/transfer/submit",
        () -> submitButton.click(),
        15_000);
```

`waitForApiResponse` 的 endpoint 支持完整 URL、URL 前缀或路径（`/api/login` 可匹配任意域名下的该路径）。

## 三个必须知道的语义

**1. 查询只返回"已物化"的记录。** 请求刚命中规则（`MATCHED`）或响应刚到但 body 尚未在业务线程物化（`ARRIVED`）时，只读查询看不到它。所以"刚点完立刻查"经常是 `null`——这不是采集坏了，是查早了。需要等待某个动作的响应时用 `waitForApiResponse`。

**2. 默认只采 MONITOR 渠道。** MOCK / MODIFY / DELAY 的记录要靠 `RouteDSL` 上显式 `.capture()`，或全局 `route.capture.all.type=true`。查 `getCallsByChannel("MOCK")` 空，先确认是不是压根没采。

**3. 会缺记录的几种情况**（记录停在未物化阶段，不进入只读查询）：3xx 重定向、SSE 流式、句柄回收、读取失败、超时；另外 `.captureBody(false)` 的记录存在但 `responseBody()` 是 `null`。

## popup / 多标签

`waitForApiResponse` 等待的是当前线程当前 Page 上的真实响应；如果动作发生在 popup，请直接使用 popup 的 Page 调用 Playwright `waitForResponse`。事后按归属查采集记录用 `getCallsByOwner(pageId)`；`ownerPageId` 取自 `CapturedApiCallView.origin()`，**只在本次 JVM 运行内稳定**，不要写进用例数据、不要跨进程传。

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

1. 用 `Thread.sleep` 等接口 → 换 `waitForApiResponse(endpoint, action, timeoutMs)`，否则并行下必然不稳。
2. 循环 `getLastApiCall` / `getStoredResponse` 轮询 → 同上，换 `waitForApiResponse`。
3. 拿 `getLastApiCall` / `getStoredResponse` 当"等到了" → 它们是即时查询，不看时序。
4. `getAllApiCalls()` 里捞"最近一次" → 用 `getAllLastApiCalls()` 或 `getLastApiCall`，别自己按时间排序。
5. 把 `origin().ownerPageId()` 存进用例数据 → 跨运行即失效。
6. 收尾复核时先 `RouteDSL.dumpCaptured` → 记录被消费，后面的断言全空；复核用 `peekCaptured`。
7. 查不到就怀疑采集坏了 → 先看渠道是否采集、body 是否被关、`bodyUnavailableReason` 说了什么。