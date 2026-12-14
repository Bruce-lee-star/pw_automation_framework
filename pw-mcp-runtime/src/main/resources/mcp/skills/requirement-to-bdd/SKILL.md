---
name: requirement-to-bdd
description: "Use when a requirement arrives as spoken or written prose and has to become Given/When/Then scenarios that reuse the repository's existing features, step vocabulary and accounts, instead of inventing a parallel set of cases."
argument-hint: "The prose requirement plus the feature/step area to land it in"
---

# 口语需求 → BDD

## 一句话

口语需求是**给人听懂的**，BDD 是**给机器执行的**。中间这一步不是"翻译成英文"，而是三件事：把主观描述换成可观察行为、把新场景挂到已有资产上、把步骤落进已有 step 词汇。跳过任何一件，产出的 feature 都会变成第二套平行用例。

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

## 复用与去重

- **同意图不同数据 → `Scenario Outline` + `Examples`**，不要复制场景改值。username 三个代表性输入（含空格、中文、`!`）就是一表三行的事。
- **同意图不同结果 → 两个场景**，因为期望值不同就是不同契约。
- 已有场景只差一个前置时，优先加 `Background` 或参数化，而不是复制粘贴。
- 口语需求里"再验一次"的诉求，先查是不是已有场景覆盖；重复场景会让失败信号变成噪音。

## 和工具的分工

| 环节 | 用什么 | 注意 |
| --- | --- | --- |
| 口语 → 断言清单 | `analyze_requirement` | 只吃文本，产出可验证断言；这一步不要开浏览器 |
| 断言 → 步骤草稿 | `plan_requirement` / `verify_plan` | 草稿要再用第 4 步的 step 词汇对齐 |
| 门禁 | `check` | 通过才拿它的 `plan`；不通过是改建议，不是改门禁 |
| 试跑 | `run_plan` | 不落源码先把流程跑通 |
| 落骨架 | `pw gen` | 产物是**低层词汇**（`I fill role=textbox;name=User`）且**不带接口断言**，必须人工改成业务词汇才算交付 |
| 接口契约 | `route-dsl` / `api-capture` | 接口的 mock/断言留在运行时编排，不写进 feature |

录制生成的低层步骤和手写业务步骤是**两套词汇**：`agent-cases/` 下那种 `I navigate to` / `I fill "role=..."` 是录制产物，适合快速复现；业务 feature 用业务词汇。两者可以共存，但不要混进同一个 feature 文件。

## 交付前自检

1. 每个 `Then` 都能独立判真伪，且失败时能指出是哪个字段。
2. 一个场景只有一个 `When`。
3. 场景名讲业务结果，不讲点击顺序。
4. 复用了已有步骤；新增步骤的句式与现有动词风格一致。
5. 同意图的多组数据用了 `Examples`，没有复制场景。
6. 账号 / environment / profile 走了预扫描认得的句式。
7. tag 两级都有，能整组跑也能单条跑。
8. 口语里的模糊词（快、正常、成功、大概）都已经换成可判定的表述或标成待确认。
9. 没有把实现手段（mock 状态码、脚本注入）写进 feature。
10. 需求的原始表述还在 `requirement.md` 的 `Source` 段，没有被改写覆盖。

## 常见错误

1. 口语原句直接当场景名 → 三个月后没人知道这条用例在验什么。
2. 为一条规则新开 feature 文件 → 同类用例散落，选不中、跑不全。
3. 自造同义 step → 两套词汇，glue 越写越多。
4. 把"校验提示文案"写成"提示正确" → 断言不可失败，等于没断言。
5. 在 `Given` 里点按钮 → 失败归因错位。
6. 复制场景只改数据 → 数据一变全要改；该用 `Examples`。
7. 断言写中文文案，而页面取的是 NLS → 中英环境必红；期望值取业务 NLS，比较用框架的文本工具。