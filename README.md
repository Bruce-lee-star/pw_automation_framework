# Automation WebUI Framework for DBB

企业级 Web UI / API 自动化测试框架：**Playwright** 驱动浏览器、**Cucumber** 组织用例，报告为自建的
Serenity 兼容渲染（**无** `serenity-*` 依赖）。多模块 Maven 工程，内置声明式网络拦截
（monitor / mock / modify）、日志脱敏、并发执行与分层架构守卫。

> 技术栈版本以根 `pom.xml` 的 `<properties>` 为准，本表跟随其更新。仓库**没有** CI，也没有文档漂移检查脚本；
> 两者不一致时以 pom 为准。本地门禁是 `pw.cmd check`（构建 + 覆盖率 + 文档相对链接）。

## 技术栈

| 组件 | 版本 |
|---|---|
| JDK | 21 |
| 构建 | Maven（多模块） |
| Playwright for Java | 1.65.1 |
| Cucumber | 7.34.9 |
| JUnit | 4.13.2 |
| Logback | 1.5.34 |
| Typesafe Config | 1.4.5 |
| Gson | 2.15.0 |
| JsonPath（Jayway） | 2.9.0 |
| Jackson | 2.22.1 |
| json-smart | 2.5.2 |
| FreeMarker | 2.3.34 |
| JaCoCo | 0.8.12 |
| Checkstyle（plugin） | 3.6.0 |
| SpotBugs（plugin / 引擎） | 4.9.8.5 / 4.9.8 |

## 模块

| 模块 | 说明 |
|---|---|
| `pw-core` | 基础层：`framework.common`（配置 / 安全脱敏 / 异步池 / 关闭协调 / route SPI）+ 顶层工具与重试；**被所有模块依赖** |
| `pw-reports` | 报告层：自建 Serenity 兼容渲染（Cucumber 事件 → 线程安全 ReportBus → JSON / HTML），含汇总报告、趋势、trace 索引、ZIP 打包 |
| `pw-api-core` | API / HTTP 测试层：`framework.api`（连接池、幂等重试、JSONPath / JSON Schema 校验、出口脱敏） |
| `pw-web-ui` | Web / UI 层：`framework.web`（PageObject / RoleElement、并发 Context 执行器、浏览器生命周期、截图 / trace）；**不含 `route`** |
| `pw-codegen` | 元素拾取与代码生成：RolePicker、NLS 名称翻译、`RoleElementPageGenerator` |
| `pw-route` | 网络拦截层：`RouteDsl` 声明式 **monitor / mock / modify / delay**，并发安全分发、按目的撤销与响应采集 |
| `pw-mcp-runtime` | MCP stdio 桥、治理/审计、签名分发与 IDE 装配领域逻辑（`framework.bridge.mcp`） |
| `pw-agent-analysis` | 需求 → 脚本的分析流水线与资产校验；不承载 MCP 运行时 |
| `pw-cli` | 编排层：单入口 `pw`（`doctor` / `setup` / `init` / `gen` / `run` / `audit` / `flow` / `check`） |
| `test-automation`（**不在本仓库**） | 业务用例工程：由 `pw init` 生成到仓库根，含 features、step definitions 与 Runner |

依赖方向：`pw-reports` / `pw-api-core` / `pw-route` / `pw-agent-analysis` → `pw-core`；`pw-web-ui` → `pw-core` + `pw-reports`；`pw-codegen` → `pw-web-ui`；`pw-mcp-runtime` → `pw-agent-analysis` + `pw-core`；`pw-cli` 装配全部。
分层与依赖规则由 ArchUnit 守卫（如 `pw-codegen` 的 `ArchitectureTest` / `LocatorRoleMappingArchTest`）。

## 快速开始

前置：JDK 21、Maven 3.9+、Playwright 浏览器。

```bash
# 1) 安装 Playwright 浏览器（首次；Playwright Java CLI，识别 PLAYWRIGHT_BROWSERS_PATH）
mvn exec:java -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install chromium"

# 2) 构建 + 全量校验（含 Checkstyle / SpotBugs / 全部测试 / 覆盖率汇总）
mvn -B verify

# 3) 生成业务用例工程骨架，然后跑它
pw.cmd init                  # test-automation/：pom + feature + Runner/Glue/Steps/Page
pw.cmd run
```

### 单入口 `pw`（推荐）

上面的第 2、3 步可以交给编排层，退出码统一为 `0` 通过 / `1` 用法 / `2` 输入 / `3` 失败 / `4` 环境不就绪：

```bash
install.cmd                   # 构建并把运行时安装到 ~/.pw/lib（不在 target 下）
pw.cmd doctor                 # 预检：JDK / 依赖 / 浏览器渠道 / 审计 / IDE 桥脚本
pw.cmd setup --origin codegen --principal alice  # 生成 mcp-server.cmd + 打印 mcpServers 片段
pw.cmd init                   # 生成最小用例工程（已有用例工程则跳过）
pw.cmd flow --text-file requirement.txt --module test-automation
```

非 Windows 用仓库根的 `./pw`（同一套子命令与退出码，`install.cmd` 换成 `install.sh`；
桥脚本用 `pw setup --shell sh` 生成 `mcp-server.sh`）。

稳定入口启动前会校验分发清单签名，公钥是安装侧的外部信任锚，必须随发布渠道单独投放。
默认位置是 `~/.pw/mcp-trust/pw-mcp-dist-public.key`（Base64 X.509）；换机或 CI 首次启动时先放好它：

```bash
mkdir -p ~/.pw/mcp-trust
cp <发布包附带的 pw-mcp-dist-public.key> ~/.pw/mcp-trust/pw-mcp-dist-public.key
```

Windows 对应 `%USERPROFILE%\.pw\mcp-trust\pw-mcp-dist-public.key`。若走集中托管，可用
`-Dpw.mcp.dist.publicKeyFile=<path>` 或 `PW_MCP_DIST_PUBLIC_KEY_FILE` 指向只读挂载；公钥缺失时启动 fail-closed，
不会退化为“不验签也能跑”。

`pw flow` 依次执行 `gen → run → audit`，产物与台账在 `tmp/pw-run/<runId>/`（`run.json` 区分 `ok` / `failed` / `skipped`）。完整说明见 [使用指南 §16](docs/usage/index.html#pw-cli)。

### 需求 → 用例：按功能与版本编排

`pw gen --function <功能>` 的产物落**用例工程源码树**（不是草稿目录 `tmp/pw-run/<runId>/gen`——
那里的脚本不在任何编译路径上），
需求按功能与版本组织，接口需求是该功能的一部分：

```
requirements/login/v1/requirement.md     该版本的需求正文（完整、自包含）
requirements/login/api/login-submit.md   该功能的接口需求：字段值 → 期望结果用表格，一行一个案例（一条独立 Scenario）

src/test/resources/features/function/login.v1.feature
src/test/java/<pkg>/function/login/{glue,steps,page}/…
```

落点由用例工程内的 `pw.conf` 决定（`pw init` 生成的骨架里已带一份），具体路径 = base + 功能 + 角色；
包名由目录推导，保证「目录与包名同构」，否则拒绝生成。版本既进文件名也进标签，
`pw run --tags "@login and @v1"` 只跑那一版。详见 [使用指南 §15.9](docs/usage/index.html#gen-by-function)。

接口案例表的**一行 = 一条独立 Scenario**（不合成 Scenario Outline）：生成的 feature **只有 UI 行为**
（正文动作 + 该行字段取值），**没有 api 校验步骤**——接口的 monitor / 断言 / mock / modify / delay
由使用者在运行时动态编排；表格里的期望（status / code）落在生成的 Steps 类 `API_EXPECTATIONS` 清单里。

> 端到端的目标流程还包括 Jira 需求快照、结构化测试用例设计与评审、Excel 交付、批准后 Jira 同步及版本历史；这些能力不属于当前 `pw gen/flow` 的已实现范围。数据事实来源、业务仓库 `requirements/` 布局、Excel 列契约、Jira adapter 和未来平台路线见[需求到测试设计与 Jira 同步方案](docs/architecture/需求到测试设计及Jira同步平台化方案.md)。

### 常用开关

| 场景 | 用法 |
|---|---|
| 引擎级并行（默认串行） | `-Dframework.playwright.concurrent.parallelism=4 -Dframework.playwright.concurrent.max=8`（**没有** Maven profile；并发度由这两个配置键驱动，实际并发取 `min(任务数, parallelism, max)`） |
| 环境选择 | 由 Gherkin 步骤 `logon DBB "<env>"` 经 `resolveEnv` 运行时解析（旧 `-Psit1/2/3` Maven profile 已移除） |
| 标签过滤 | `-Dtags="not @skip"`（默认即 `not @skip`，按需收窄为 `@smoke` / `@regression` 等） |
| 依赖漏洞门禁 | `-Psca`（OSV CVE 门禁所需） |

## 配置体系

取值优先级：**系统属性 > 环境变量 > `-P` profile 的 `environment-*.conf` > `pw.conf` / `pw.properties` > 代码默认值**。

> 例外：route 采集三键（`route.capture.all.type` / `route.capture.inline.max.bytes` / `route.capture.gzip.max.bytes`）
> 为 **环境变量 > 系统属性 > 配置文件 > 默认值**，经 `ConfigRegistry` 的**声明式层序**
> （`ConfigReader.ENV_FIRST_PRECEDENCE`）声明；其余键仍为系统属性优先，语义不变。

配置键的**唯一事实来源**是 `core` 的
`com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry`（当前 **218** 个键）：
Web / API / Monitor 三侧配置类（`WebFrameworkConfig` / `ApiFrameworkConfig` / `MonitorConfig`）均为
**引用它的门面**，不再各自持有 key / 默认值字面量。新增配置键必须在此登记，并由三重守卫把关：

- **重复键**：类加载期 fail-fast（`ConfigRegistry.validateUniqueKeys()`）；
- **默认值不漂移**：golden 快照以迁移前基线逐键逐字比对；
- **门面不得私藏定义**：`ConfigUnificationTest#facadesMustDelegateToRegistry`。

## 安全基线

- **凭据一律环境变量注入**（如 `DBB_TEST_PASSWORD`、`DBB_OTP_URL_*`、`CONFIG_MASTER_KEY`），禁止入库；
- 日志出口强制脱敏（`SanitizingPrintStream` / `SanitizingThrowableConverter`）；**API 请求 / 响应日志默认关闭**；
- 日志按天/大小压缩滚动（`logs/framework.log`，保留 7 天、总量上限 1 GB），并通过 MDC 关联场景；
- 截图默认「**仅失败步、非全页**」；报告推送前有凭据扫描门禁。

日志级别由 `logging.root.level` 唯一控制，支持 `TRACE`、`DEBUG`、`INFO`、`WARN`、`ERROR` 和 `OFF`。
例如设置 `-Dlogging.root.level=DEBUG`、环境变量 `LOGGING_ROOT_LEVEL=DEBUG`，或在框架配置文件中设置
`logging.root.level = DEBUG`，可开启 DEBUG 及以上级别的框架诊断日志；TRACE 同理。级别在框架启动时生效。
DEBUG 启动时会打印注册表中的框架配置生效值及其来源；密码、令牌等敏感值会脱敏。
报告中的浏览器动作录制使用独立开关 `framework.recording.enabled`（默认开启），只由该键决定，与日志级别互不影响。
日志阈值请统一使用 `logging.root.level`。

> 说明：框架自身不依赖 Spring；Spring Boot 仅用于 `route-demo-service` 演示后端。

MCP stdio 契约：每行一个 JSON-RPC 对象，**不支持 batch 数组帧**；`initialize` 只声明 `tools.listChanged`，`tools/list` 不分页、不返回 cursor；进度通知只有 start/end（`0/1`）两个节点。收到 `cancelled=true` 后请忽略同一 `requestId` 的迟到结果；浏览器工具置毒时会发 `notifications/tools/list_changed`。出站 URL 默认仅 http/https；桥侧校验入口参数，并在导航/切页后复核 `currentUrl` 最终落点，命中即收口会话。真实浏览器宿主还在 `BrowserContext` 层逐请求复验重定向、子资源与 WebSocket，并默认以 STRICT 模式 fail-closed，不要改为 WARN；WARN 或自定义宿主下桥只能事后发现，不能撤回已发出的跳转请求。清单签名、版本化分发与 `pw mcp doctor` 验签实现见 `pw-mcp-runtime` 的 `bridge.mcp.distribution` 包；业务仓如何接入与使用见业务仓的 MCP 使用指南。

## 文档

| 位置 | 内容 |
|---|---|
| [文档总索引](docs/README.md) | **文档总索引** —— 全仓库文档的唯一入口 |
| [使用指南](docs/usage/index.html) | 目录约定、写用例、页面对象、Route 配方、配置、报告、安全基线 |
| [架构与设计](docs/architecture/Java-Playwright-1.62-网络API分层指南.md) | 总体分层与依赖治理、各模块评审、并发与会话隔离、报告方案。**注**：编号 01~13 的完整评审集不在本仓库（自 CT2-22 起未随代码落盘），如需追溯请查 git 历史 |

> **文档门禁**：`pw check` 的文档阶段只做一件事——`docs` 与根 README 里的相对链接是否可达。
> 仓库**没有** CI，也没有版本漂移 / 元数据规范检查脚本；版本以根 `pom.xml` 为准。
> 文档改动与实现改动请在**同一次提交**里完成。
