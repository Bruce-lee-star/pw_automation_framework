---
id: DOC-MOD-CLI-0001
title: pw-cli 模块说明
type: module
status: active
owner: team-automation
created: 2026-12-04
updated: 2026-12-04
applies_to: pw-cli
tags: [module, orchestration, cli]
supersedes: []
superseded_by: null
---

# pw-cli

编排层（装配层）。把散在各模块的 `main` 收成**一个入口、一套退出码、一份产物台账**，
本身不实现任何领域能力。

- 坐标：`com.hsbc.cmb.dbb.hk.automation:pw-cli:1.0.1`
- 入口：`com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli`
- 启动：仓库根 `pw.cmd`（Windows）/ `pw`（POSIX），classpath = `~/.pw/lib/*`（`install.cmd` / `install.sh` 安装；`PW_HOME` 可覆盖）
- 运行时依赖：`pw-core`、`pw-agent-analysis`、`pw-mcp-runtime`、`pw-codegen`、`jackson-databind`（版本由根 pom 统一）

## 1. 职责边界

| 做 | 不做 |
|---|---|
| 统一入口与退出码（0/1/2/3/4） | 不重写任何能力：`gen` → `RequirementScriptService`，`run` → `mvn`，`audit` → `AuditReportCli` |
| 预检（`doctor`）与脚本生成（`setup`） | 不改写 IDE 配置文件（路径不在本仓库可控范围） |
| 产物台账（`tmp/pw-run/<runId>/`） | 不做隐式重试、不做用例间依赖编排、不做并行分片 |
| 参数校验（未知选项即报错） | 不提供"宽容解析"：拼错的选项被静默忽略比直接报错危险得多 |

## 2. 子命令

| 命令 | 作用 | 退出码要点 |
|---|---|---|
| `doctor` | 预检 JDK、依赖、浏览器渠道、MCP 白名单、宿主类、治理/审计、WebMCP、桥脚本 | 有阻塞项 → 4；提醒项不阻塞 |
| `setup` | 源码开发模式：生成 `mcp-server.cmd` 并打印 `mcpServers` 片段；`--principal` 写入治理主体 | 目标已存在且内容不同 → 2（需 `--force`） |
| `mcp` | 制品消费模式：`install/use/init/doctor` 管理版本化 MCP Server、IDE 接入与诊断 | 用法错 → 1；输入/冲突 → 2；执行失败 → 3；环境不就绪 → 4 |
| `approve` | 签核 MCP 写动作的审批授权：写入桥读取的审批文件，必须绑定工具名与请求指纹 | 未指定审批文件 → 2；授权已存在 → 3 |
| `init` | 生成最小用例工程骨架（`pom.xml` + feature + Runner/Glue/Steps/Page 四层各一个文件 + `pw.conf` + 需求树说明） | 目标文件已存在且内容不同 → 2（需 `--force`）；根 pom 读不到版本 → 2 |
| `gen` | 需求 → Feature / Glue / Steps。给了 `--function` 就落**用例工程源码树**（目录由 `pw.artifacts.*` 决定）；不给就是草稿落 `tmp/pw-run/<runId>/gen/` | 需求不可读 → 2；落点不可用（包名推不出）→ 2；校验失败 → 3 |
| `run` | 在用例工程上执行 `mvn test`，日志与 surefire 汇总落 `run/` | 缺省只认 `test-automation/`，显式 `--module` 才跑其它目录 |
| `audit` | 审计 JSONL 汇总（只读） | 文件不可读 → 2；含畸形行 → 3 |
| `flow` | `gen → run → audit`，失败即停，写 `run.json` | 继承失败那一步的退出码 |
| `check` | 本地门禁聚合：`mvn verify`、各模块 jacoco 覆盖率、文档相对链接 | 任一项失败 → 3；构建失败时覆盖率记 `skipped` 而不是 0% |

### 2.1 业务仓零源码接入：`pw-mcp-maven-plugin`

`pw setup` 仍服务框架源码开发。业务仓只声明 Maven 插件，不持有框架源码：

```xml
<build>
  <plugins>
    <plugin>
      <groupId>com.hsbc.cmb.dbb.hk.automation</groupId>
      <artifactId>pw-mcp-maven-plugin</artifactId>
      <version>1.0.1</version>
      <configuration>
        <mcpVersion>1.0.1</mcpVersion>
        <!-- 由发布流水线/发布单外部提供，禁止从待安装 zip 自算 -->
        <expectedSha256>sha256:REPLACE_WITH_RELEASE_SHA256</expectedSha256>
      </configuration>
    </plugin>
  </plugins>
</build>
```

```bash
mvn pw-mcp:setup
mvn pw-mcp:doctor
```

插件从 Maven 仓库解析 `pw-cli:zip:dist`，先用业务仓声明的 `expectedSha256` 验证归档，再安装到 `~/.pw/mcp/versions/`，在 `~/.pw/projects/<repo>-<hash>/` 生成 `config.json` 与客户端定义 `mcp.json`。校验值必须由发布流水线/发布单外部提供；插件不会从待安装 zip 自算校验值。业务仓不写框架源码路径、不写版本化 JAR 路径、不写私钥内容，也不写任何客户端配置文件。

框架维护者仍可使用 CLI 做本地调试：

```bash
mvn -pl pw-cli -am -DskipTests package
pw mcp install 1.0.1 --from pw-cli/target/pw-mcp-1.0.1-dist.zip \
  --expected-sha256 sha256:REPLACE_WITH_RELEASE_SHA256 --set-current
pw mcp init --ide none --repo <business-repo>
pw mcp doctor --repo <business-repo>
```

- `~/.pw/projects/<repo>-<hash>/mcp.json` 是客户端定义，内容为 `pw-mcp serve --config <状态目录>/config.json`，直接导入客户端；
- `~/.pw/projects/<repo>-<hash>/config.json` 锁定版本、归档 checksum、来源白名单与审计/审批目录；
- 多版本安装在 `~/.pw/mcp/versions/`，`pw mcp use <version>` 可回滚；
- `pw mcp doctor` 与 `mvn pw-mcp:doctor` 只做 `initialize` / `tools/list` 握手，不调用 tool、不访问 Jira、不执行测试。

## 3. 产物布局

**源码类产物**（用例与 Glue/Steps/Page）落**用例工程源码树**，路径由工程内 `pw.conf` 决定：

```
<feature.base>/<function>.<version>.feature
<glue.base>/<function>/glue/<Function>Glue.java      包名由目录推导（与目录同构）
<steps.base>/<function>/steps/<Function>Steps.java
<pages.base>/<function>/page/<Function>Page.java
```

需求按功能与版本组织：`<requirements.root>/<function>/<version>/requirement.md`，
接口需求放在同一功能下的 `api/`（字段值 → 期望结果用表格写，一行一个案例，
**对应一条独立 Scenario，不合成 Scenario Outline**——Outline 的多行在报告里会折叠成一个父 outcome，
排查时哪个案例失败要下钻才看得到）。

生成的 feature **只有 UI 行为**（正文动作 + 案例表那一行的字段取值），**没有 api 校验步骤**：
接口的 monitor / 断言 / mock / modify / delay 由使用者在运行时动态编排。
表格里的期望（status / code）落在生成的 Steps 类 `API_EXPECTATIONS` 清单里（场景名 → 期望规格），
生成物不引入路由 DSL 依赖。

**证据类产物**留在工程根的 `tmp/` 下（已 gitignore，不污染仓库 diff）：

```
tmp/pw-run/<runId>/
├─ gen/features/*.feature   gen/glue/*.java   gen/gen.json
├─ run/mvn.log              run/summary.json
├─ audit/summary.json
└─ run.json                 # 每步 ok / failed / skipped + 原因
```

`runId` = 时间 + 4 位随机后缀（可排序、并发不撞）；`--run-dir` 可复用同一轮目录。
`skipped` 永远带原因，不会伪装成 `ok`。

## 4. 为什么这些约束是硬的

- **退出码是契约**：CI 与脚本只看一个数，改它就是破坏性变更。
- **未知选项报错**：`--tags` 写成 `--tag` 时若静默按全量跑完，报告会显示"全部通过"而根本没筛。
- **白名单而非转义**：写进 `.cmd` 的值会进批处理命令行，转义规则随 cmd.exe 解析细节变化，白名单不变。
- **每次一套目录**：覆盖式输出会让旧证据消失，事故复盘最缺的就是"这次失败用的是哪份脚本"。

## 5. 开发与测试

```bash
mvn -o -B -pl pw-cli -am test          # 契约测试（doctor/setup/init/gen/run/audit/flow/check）
mvn -o -B -pl pw-cli -am -DskipTests package   # 构建产物；install.cmd / install.sh 会把它装到 ~/.pw/lib
```

`mvn verify` 额外跑 Checkstyle（含 D7-3 禁止空 catch 与仅注释 catch）与 SpotBugs（Max/Medium，含测试代码）。
