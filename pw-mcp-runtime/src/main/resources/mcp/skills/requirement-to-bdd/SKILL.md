---
name: requirement-to-bdd
description: "Use when a requirement arrives as spoken or written prose and has to become Given/When/Then scenarios that reuse the repository's existing features, step vocabulary and accounts, instead of inventing a parallel set of cases."
argument-hint: "The prose requirement plus the feature/step area to land it in"
---

# 口语需求 → BDD

## 一句话

口语需求是**给人听懂的**，BDD 是**给机器执行的**。中间这一步不是"翻译成英文"，而是三件事：把主观描述换成可观察行为、把新场景挂到已有资产上、把步骤落进已有 step 词汇。跳过任何一件，产出的 feature 都会变成第二套平行用例。

## 一个 Scenario 是一个故事，不是一段操作

判据只有一条：**念给业务听，他能不能听懂；交给机器跑，它需不需要知道页面长什么样。** 两条都得成立，于是：

- 场景里**不出现定位器**：`role=textbox;name=User`、`#submit`、`//div[2]` 一律不行。
- 场景里**不出现地址**：`https://...` 是环境配置，不是需求。
- 场景里**不出现机械步骤**："填第一个输入框""点第二个按钮"没有业务含义，"登录""提交转账"有。

录制工具吐出来的是这样：

```gherkin
Given I navigate to "https://www.example.com/logon"
When I fill "role=textbox;name=User" with "${user}"
When I fill "role=textbox;name=Password" with "${password}"
When I click "role=button;name=Submit"
Then I expect "role=heading;name=Home" to be visible
```

这不是"写得不够漂亮"，是**层次错了**：它把一次操作录像逐帧念了一遍，任何一个控件改名就全红，而且看不出这条用例在验什么规则。同一件事在业务词汇里是一句话：

```gherkin
@web @login @regression
Scenario: 正确凭证登录后进入首页
  Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
  When switch profile to "HKHBAP001008101838PU0000" and close reminder
  Then the home heading is shown
```

定位器没有消失，它被**下沉**进了 `logon DBB ... as user ...` 这个 step 的实现里：改版式只改一处 glue，所有场景跟着好。最后一行若仓库里没有对应 step，按第 4 步新增，别照抄这里的措辞。

录制产物的唯一正确用途是**草稿**：从里面读出"实际点了哪些控件、出现了哪些页面"，再按业务词汇重写一遍。见 `pw gen` 那一行。

## 为什么不能直接写

口语里有四类东西，feature 里一格都待不下：

| 口语里的东西 | 例子 | 处理方式 |
| --- | --- | --- |
| 主观判断 | "响应要快"、"体验要顺" | 换成阈值或直接问清楚（≤2s？首屏出现？） |
| 模糊量词 | "大概几十条"、"少量" | 换区间，或标成待确认问题 |
| 因果混装 | "输入错了就提示，还停在原页面，账号也没登录" | 拆成多个 `Then`，一个断言一行 |
| 复述界面 | "点那个蓝色的下一步按钮" | 换成业务动作 + 可访问名（`Next`），颜色不是契约 |

还有一类更隐蔽的：口语里夹着**实现建议**（"用 mock 返回 500 就行"）。实现手段归 `route-dsl`，feature 里只留业务上看得见的结果。

## 输入：三种起点，走法不同

1. **只有一段口语**（聊天、邮件、会议记录）：先落到 `requirements/<set>/<version>/requirement.md`，把原始表述**原样保留**在 `Source` 段，再往下走。原始句子是后面核对口径的唯一凭证，改写过的版本不能当源头。
2. **已有 `requirement.md` / `requirements.yaml`**：那是上一轮已经结构化的版本，直接对齐它的 `requirementItemId`，不要重新编号。
3. **已有 feature**：这是最重要的一种。**先搜再写**——已经覆盖的意图不要新建场景，只补差异。

## 先读本仓自己的技能，再读代码

框架只随包分发**通用**的四份能力 Skill；**哪个 step 已经存在、哪个页面有哪些入口**是业务知识，只能由业务仓自己维护，不能塞进框架底座（塞了就会变成"框架知道某个仓的类名"，一换仓就错）。

所以本仓通常会自带一份**仓库级 Skill**（名字各异，特征是 `description` 里写着"本仓已有的步骤/页面入口"）。位置按客户端不同，可能在：

- 状态根：`<状态根>\skills\<repo-skill>\SKILL.md`（`pw mcp setup`、`3-install.ps1` 落盘的地方）
- 仓内：`.github\skills\<repo-skill>\SKILL.md`（客户端自动发现的位置）

**写第一个 step 之前先找它，有就先读。**它一般由本仓的生成脚本从 `src/test/java` 扫出来，包含两块：

| 它给什么 | 你怎么用 |
| --- | --- |
| 步骤词汇表（关键字 + 句式 + 文件:行） | 命中就直接写那一句；句式一致比"更顺口"重要 |
| 页面入口表（`*Page` 的元素与公开动作：pre-logon 链接、语言切换、profile 切换器、菜单项） | 判断"这个页面能不能到那个屏幕"；要写进场景仍然得有对应 step，没有就是缺口 |

三条纪律：

1. **索引是生成物，不许手改**；加完 step 要重跑本仓的生成脚本（通常在 `tools\`，`3-install` 之后跑一次），否则下一个人读到的还是旧词汇。
2. **索引可能过期，源码不会**：拿不准时 `grep -rn "@Given(\|@When(\|@Then(" src/test/java --include=*.java` 复核；两者冲突以源码为准，并提醒重跑生成脚本。
3. 索引与场景是两层：场景**只调 step**，不直接引用页面字段。看到"语言切换只有元素、没有 step"，正确动作是新增一个 `When switch language to {string}` 并实现它，而不是在场景里写 `languageLink.click()`。

## 五步转换

### 1. 先搜，别先写

```bash
# 业务步骤词汇（glue 的 step 正则）
grep -rn "@Given(\|@When(\|@Then(" src/test/java --include=*.java
# 现有场景与账号
grep -rn "Scenario:" src/test/resources/features/web/
grep -rn "logon DBB" src/test/resources/features/web/
```

搜完再决定：命中现成场景 → 补差异；命中现成步骤 → 直接复用；都没有 → 才新增。**同一句业务动作写第二个变体，是最常见的债**：`switch profile to "X"` 和 `switch to profile "X"` 会让维护者永远不确定该用哪个。

### 2. 抽取可观察行为

把口语切成"前置 / 触发 / 可观察结果"三堆，只保留能在页面上看到、在接口里查到、在数据库里验到的东西。切完的每一条都要能回答：**谁看得到？看到什么？看不到算什么结果？**

答案里有"取决于环境"时，那不是断言，是待确认问题。

### 3. 挂到已有 Feature 上

- 同一业务能力 → 同一个 feature 文件，用 tag 区分（`@regression @login`），不要为一条新规则开新文件。
- 跨能力的流程 → 才新建 feature，并在注释里写清运行命令（仓库里的 `route_capability_e2e.feature` 就是这么做的）。
- 场景名讲业务结果（"登录期采集真实接口"），不讲操作（"点击登录按钮"）。

### 4. 落进 step 词汇

本仓已有的业务句式（照抄即可，不要自造同义句）：

```gherkin
Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
When switch profile to "HKHBAP001008101838PU0000" and close reminder
```

接口断言也已有成套句式：`When I send GET request`、`Then I should get response status code {int}`、`Then response field {string} should be {string}`。

确实没有对应步骤时，新增步骤要守三条：

1. **动词开头、小写、业务词**：`When submit transfer with amount {string}`，不是 `When I click the submit button`。
2. **参数用 `{string}` / `{int}`，值加引号**，不要在 step 文本里写死数据。
3. **一个步骤一个业务动作**，不要在一个 step 里塞"填表并提交并校验"。

### 5. 标好运行所需的资产

- tag：文件级（整组能选）+ 场景级（单条能选），两级都要有。
- 账号 / environment / profile：**沿用预扫描能识别的句式**（`logon DBB "..." environment as user "..."`、`switch profile to "..."`）。`ProfilePreScanHook`、`FeatureAccountScanner` 是按固定句式抓的，自造句式会让它们静默抓不到，等到运行期才炸。
- 需要界面证据才能定的断言，先用浏览器工具确认（见 `mcp-tool-usage`），把确认到的**原文**写进 `Then`，不要写"提示信息正确"。

## 把不确定项标出来，而不是自己替业务补

口语里拿不准的地方（哪个环境、哪个角色、错误码到底几位、超时算不算失败）**不要**用"需要确认""视情况"这类自由文本糊过去，也不要用一个看起来合理的值把它填平——填平的口径会在评审时被当成需求。

统一写成一行标记，后跟一个能被人直接回答的问题：

```
needs_clarification: 超时阈值是 2s 还是 5s？需求只写了"响应要快"。
needs_clarification: 这个场景用 O63_SIT1 还是 UAT 账号？现有用例里两种都有。
```

好处很直接：`grep -n needs_clarification` 能列出本次全部开口项，交付时一眼看出还有几个没答；会话里也能区分"我还没问"和"我问了没得到答复"。

## Given / When / Then 的判定

| 位置 | 只放什么 | 判定问句 |
| --- | --- | --- |
| `Given` | 已经成立的状态与数据 | 这一行是不是"在场景开始前就该为真"？ |
| `When` | **唯一的**触发动作 | 这是用户/系统做的第几个动作？ |
| `Then` | 可观察、可失败的结果 | 这行如果为假，测试该红吗？ |
| `And` | 跟随上一行的类型 | 它属于 Given 还是 Then？ |

三条硬规则：

1. **一个场景一个 When**。出现第二个 `When`，通常是两个场景被粘在一起——拆开，不要让场景名去圆。
2. **`Then` 不许出现"并且顺便"**。多字段一起验是允许的，但每个字段都要能独立判真伪；口语里的"顺便看看"多半不是断言，是好奇心。
3. **`Given` 不写动作**。`Given 用户点击登录` 不是前置，是触发；触发进了 Given，失败定位就永远指向错的阶段。

## 一行数据一条 Scenario，不写 `Scenario Outline`

同一个页面、同一套动作，输入不同会走到不同结局，这是 BDD 里最容易写歪的地方。但在本仓，**`Scenario Outline` + `Examples` 不是可选项，是不许用**。

原因是重跑与计数口径。所有 runner 都挂了 `rerun:target/rerun.txt`，surefire 侧 `rerunFailingTestsCount` 由 CI 按需打开（默认 0）。重跑粒度本身没问题——Outline 也只重跑失败的那一行；坏在**报告口径**：Outline 的多行被折叠成**一个**父 outcome、一组尝试计数，`rerunFailingCounts` 数到的是"这一个数据驱动场景"，不是"这一行数据"；哪行红、哪行绿要下钻才看得到，而独立 Scenario 各算各的 outcome，一眼可见、计数也对得上数据行。排查现场时这个差别比少写几行更值钱。

所以多组数据只有两种写法：

| 情况 | 怎么写 | 形状 |
| --- | --- | --- |
| 同一流程，多组输入，**期望同类** | **每组数据一条独立 `Scenario`**，用数据特征命名，同一 tag 分组 | 场景名带数据特征：`非法登录名：含空格` / `：中文` / `：特殊字符` |
| 一条流程里某一步要**吃掉一整张表**（多字段表单、要断言的字段清单） | 一条 `Scenario` + `DataTable` | 表挂在那个步骤下面，一行一个键值组 |
| **期望不同**（成功 vs 报错、账号锁定 vs 密码错） | 两个独立场景 | 不同契约分开写 |
| 只有前置不同 | `Background` 或参数化前置 | 不复制场景 |

判据一句话：**跨场景共享的是一句业务规则，不是一串数据行。** 数据多到手工写不完，就让生成器按"一行一场景"吐（`pw gen` 就是这口径），别回头去用 Outline。

```gherkin
# 换一组值：每条一条场景，名字能区分数据
@regression @web @login
Scenario: 非法登录名被拦下 - 含空格
  Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
  When sign on with user " O63 UAT2 "
  Then the page shows the logon failure message

Scenario: 非法登录名被拦下 - 中文
  Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
  When sign on with user "欧阳测试"
  Then the page shows the logon failure message
```

```gherkin
# 同一步要吃一张表：DataTable（需要吃表的 step）
Scenario: 转账表单按字段校验
  Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
  When submit transfer with:
    | field     | value      |
    | amount    | 10000      |
    | currency  | HKD        |
    | payee     | 012-345678 |
  Then the page shows the amount-exceeds-limit message
```

三条落地注意：

1. **`DataTable` 现在没有现成 glue**（`grep -rn "DataTable" src/test/java` 是空的）。第一次用要新增吃表的 step：参数收 `io.cucumber.datatable.DataTable`，自己 `asMaps()` 折成业务对象。表头就是契约，加一列要改 glue——一个吃表的 step 比三张表难维护，只为省几行复制不值得。
2. **独立 Scenario 的名字必须带数据特征**（含空格 / 中文 / 超长），十条一样的名字等于没有报告。
3. 表里和场景里的值都不许写死环境相关的（账号、地址、profile），走参数或账号表，否则一换环境整张表失效。

## 接口能 mock 的，就别靠环境碰运气

只要页面表现由后端返回决定（额度不足、账户冻结、超时、500、空列表），而真实环境造不出这些状态、或者造出来会污染别人数据，**就必须 mock**，不要为了凑一条用例去真实环境找账户。

mock 属于运行时编排，**不进 feature**：能力在 `route-dsl`（monitor / mock / modifyRequest / delay），真实流量用 `api-capture` 抓。落到场景里只留业务事实：

```gherkin
Scenario: 可用额度不足时不允许提交
  Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
  And the transfer service answers "insufficient limit"
  When submit transfer with amount "10000"
  Then the page shows the insufficient-limit message
```

`And the transfer service answers "..."` 这一行是前置业务事实，它的实现里挂 route 规则（见 `route-dsl`）；如果仓库没有这个 step，就新增一个，**别在 feature 里写状态码或 URL**。四条口径：

1. `Given` 写业务语义（"额度不足"），不写协议细节（`code=E1234`、`return 500`）。
2. `Then` 断言**页面看到的结果**，不要断言"mock 被调用过"——那是实现细节，改实现就红，也证明不了业务对。
3. 需要真实契约（字段名、状态码）时，先用 `api-capture` 抓一次真实响应，按它的形状造 mock；接口层断言用现成句式：`Then I should get response status code {int}`、`Then response field {string} should be {string}`。
4. 一条场景里既能验页面也能验接口：页面验业务结果，接口验契约，两层都写；但接口断言不能替代页面断言。

## 和工具的分工

| 环节 | 用什么 | 注意 |
| --- | --- | --- |
| 口语 → 断言清单 | `analyze_requirement` | 只吃文本，产出可验证断言；这一步不要开浏览器 |
| 断言 → 步骤草稿 | `plan_requirement` / `verify_plan` | 草稿要再用第 4 步的 step 词汇对齐 |
| 门禁 | `check` | 通过才拿它的 `plan`；不通过是改建议，不是改门禁 |
| 试跑 | `run_plan` | 不落源码先把流程跑通 |
| 落骨架 | `pw gen` | 产物是**录制词汇**（`I fill "role=textbox;name=User"`）、带定位器、不带接口断言，**只能当草稿**，逐行改写成业务词汇才算交付 |
| 接口契约 / 造状态 | `route-dsl` / `api-capture` | mock 与断言留在运行时编排，feature 里只写业务事实 |

录制生成的低层步骤和手写业务步骤是**两套词汇**：`agent-cases/` 下那种 `I navigate to` / `I fill "role=..."` 是录制产物，适合快速复现某个具体缺陷；业务 feature 用业务词汇。两者可以共存，但**不要混进同一个 feature 文件**——`agent-cases/` 的文件头写着 `GENERATED BY ...`，它不是交付物，也不会被人维护。从录制稿转业务稿的动作固定为三步：删掉地址与定位器 → 把连续动作合成一个业务 step → 补上"业务上看得到的结果"这一行 `Then`。

## 把故事交给工具：`pw gen --plan`

写完故事后不要让它停在聊天里。按业务计划 JSON 落一份文件，交给 `pw gen` 落地：

```json
{
  "version": 1,
  "featureName": "Logon",
  "scenarios": [{
    "name": "Maker logs on with valid credentials",
    "steps": [
      {"keyword": "Given", "phrase": "logon DBB \"O63_SIT1\" environment as user \"WP7UAT2_2\"", "delegate": "logon"},
      {"keyword": "When", "phrase": "sign on with user {string}", "delegate": "signOn",
       "params": [{"name": "user", "type": "string"}], "args": ["alice"]},
      {"keyword": "Then", "phrase": "the home heading is shown", "delegate": "homeHeading"}
    ]
  }]
}
```

```bash
pw gen --function login --version v1 --plan work\login.plan.json
```

先导上下文，不要靠猜本仓已有什么：

```bash
pw gen --function login --version v1 --brief
# → <状态根>\projects\<repo>-<hash>\briefs\login.v1.brief.json
```

brief 里有：本仓已注册的 step 句式（`steps`）、该功能已有场景（`existingScenarios`，含 `stale` 标记）、页面对象的 `@RoleElement` 字段（`pageFields`）、仓里其它功能的既有场景（`repoFeatures`）、计划模板（`planTemplate`）与硬规则（`rules`）。按它挑句式，再写计划。

仓里已有用例散在旧位置（`features/web/`、`features/` 根、`agent-cases/`）时，先盘点，否则你会为同一业务再写一套平行的：

```bash
pw gen --module . --inventory
# → <状态根>\projects\<repo>-<hash>\inventory\features.md
# → <状态根>\projects\<repo>-<hash>\inventory\assets.md
```

报告逐文件给 `managed` / `legacy` / `draft`，以及可直接抄的 `pw gen --function <name>` 建议命令；`problems` 列的是文件自身写歪了（没有 `Then`、定位符进了故事）。**旧文件不搬、先别删**：在标准落点重新生成，生成器按场景比对，同名场景不会追加第二份。

一个功能的资产不止 `.feature`：`feature` / `glue` / `steps` / `pageObject` 的**路径本身就是资产**——站错目录就没人看得见。`assets.md` 按三类 base 判定 `in place` / `legacy location`，报重复注册的步骤短语（注册期直接 `DuplicateStepDefinition`）与 feature↔steps 对不上的地方。`--brief` 里的 `assetPaths` 给出四类文件的确切落点，`existingAssets` 列出仓里已有的 glue/steps/page，照着放，不要自己另起一套目录。

一个功能在本轮需求里的四类资产，结局可能是新增、保持，也可能是**删除**——判定不看文件新旧，看引用关系。每次 `pw gen` 都会出一份影响报告：

```
pw gen --function login --module .
# → <状态根>\projects\<repo>-<hash>\changes\login.v1.impact.md
# 带分区时报告名与归档目录都带分区：logon.login.v1.impact.md
```

`new` 是本轮要补的代码，`keep` 不动，`delete` 是没有任何 feature 再引用的定义 / 没人引用的页面字段——判定范围是本功能目录下的全部文件。报告只是报告；删代码要显式 `--prune-orphans`，且原文件先整份归档到 `changes\previous\`。

删除不会"假装成功"：句式重复不唯一、找不到字段声明、文件已不在盘上都会列成 `skipped` 并写原因，本次生成以**退出码 3** 结束——看到 code 3 就去读 `## Pruned` 段，别当成删完了。删除只摘目标方法与字段的行，CRLF 文件仍是 CRLF，diff 只落在被删块上，可以放心在代码评审里展示。

`--plan` 只写 **feature + glue**，Steps 与页面对象不动——计划里只允许调用已有步骤，新步骤是你自己（或人）的代码任务，工具不会替你伪造方法体。落点、类名、tag 仍由 `--function` / `--version` / `--area` 决定，计划里的文件名与包名只作参考。

工具会先做**故事级校验**，任一条不满足就整份拒绝并一次列出全部问题：

1. 短语里不许出现定位器（`role=` / `testid=` / `css=` / `xpath=` / `#id` / `//`）；
2. 不许 `Scenario Outline`（重跑计数按场景，多组数据写成多条独立场景）；
3. 每个场景至少一条 `Given` 与一条 `Then`；场景名不许重复；
4. 每个步骤必须给 `delegate`（或标记为 `external`，表示本仓已有实现、不再生成 glue）。

被改写的旧场景块会归档到状态根 `changes\previous\`，报告逐行列出删了什么、加了什么——覆盖不等于丢失。

## 交付前自检

1. 每个 `Then` 都能独立判真伪，且失败时能指出是哪个字段。
2. 一个场景只有一个 `When`。
3. 场景名讲业务结果，不讲点击顺序。
4. 复用了已有步骤；新增步骤的句式与现有动词风格一致。
5. 多组数据写成的是一组**带数据特征的独立 Scenario**，不是 `Scenario Outline`；同一步要吃一张表时才用 `DataTable`。
6. 账号 / environment / profile 走了预扫描认得的句式。
7. tag 两级都有，能整组跑也能单条跑。
8. 口语里的模糊词（快、正常、成功、大概）都已经换成可判定的表述或标成待确认。
9. 没有把实现手段（mock 状态码、脚本注入）写进 feature。
10. 需求的原始表述还在 `requirement.md` 的 `Source` 段，没有被改写覆盖。
11. 场景里没有定位器、没有 URL、没有"填第几个框"这类操作叙述。
12. 环境造不出的状态（额度不足、冻结、超时）用 mock 造，`Given` 写业务语义而不是状态码。

## 常见错误

1. 口语原句直接当场景名 → 三个月后没人知道这条用例在验什么。
2. 为一条规则新开 feature 文件 → 同类用例散落，选不中、跑不全。
3. 自造同义 step → 两套词汇，glue 越写越多。
4. 把"校验提示文案"写成"提示正确" → 断言不可失败，等于没断言。
5. 在 `Given` 里点按钮 → 失败归因错位。
6. 复制场景只改数据、名字还不带数据特征 → 报告里十条一个名，红了也不知道是哪条；名字要能区分。
7. 断言写中文文案，而页面取的是 NLS → 中英环境必红；期望值取业务 NLS，比较用框架的文本工具。
8. 把录制稿当 feature 交上来 → 定位器进了契约层，控件一改全红，业务上什么也没说清。
9. 用 `Scenario Outline` 图省事 → 报告把多行折成一个 outcome，`rerunFailingCounts` 数的是场景不是数据行，排查要下钻；多拖一遍数据不值这个代价。
10. 为了凑一条"额度不足"去真实环境找账户 → 造不出、造出来还污染别人数据；该 mock。