# 规则与数据分解契约

这份契约解决“看到需求就直接写 case”导致的七类问题：规则不明确、操作方法不明确、页面元素联动不清楚、API response 字段与显示条件未映射、后端校验或一次性数据遗漏、数据一致性没验证、同一页面多种输入/journey 被混在一起。它不改变 `pw cases validate` 的 schema；规则、联动、响应映射和数据契约记录在 `analysis.yaml`，用例通过 `designBasis.conditionOrPartition` 中的 `[RULE-ID]` 标记与之对账。

## 1. 规则抽取

每个 `ACTIVE` requirement item 必须先拆成规则，再写用例。规则写入 `analysis.yaml.rules`，ID 形如 `RULE-<requirementItemId>-NN`。

规则类型必须显式标注：

| 类型 | 适用场景 |
|---|---|
| `input_validation` | 必填、类型、长度/范围、格式、枚举、跨字段依赖 |
| `state_transition` | 状态、按钮可用性、流程进入/退出条件 |
| `permission` | 角色、权限、可见性与可操作性 |
| `element_dependency` | 元素之间的可见、可编辑、必填、互斥、级联与联动 |
| `response_driven_display` | API response 字段决定页面显示、文案、状态或跳转 |
| `backend_validation` | 后端校验结果、错误码、提示映射与失败后状态 |
| `one_time_data` | 一次性 token、OTP、nonce、幂等键、一次性链接及其刷新/清理 |
| `data_consistency` | 同一数据在不同页面/接口/存储中的一致性 |
| `format_locale` | 日期、货币、时区、语言、数字精度 |
| `error_handling` | 错误提示、焦点、保留输入、是否落库 |
| `idempotency` | 重复提交、撤销、重放、并发冲突 |

每条规则必须写清：触发条件、操作方法、可观察结果、数据依赖、适用 journey、来源证据。不要把多个期望塞进一条规则；一个规则只描述一个可判定行为。

`test-cases.yaml` 中每个 `designBasis.conditionOrPartition` 必须以 `[RULE-ID]` 开头，例如：

```yaml
designBasis:
  - requirementRef: REQ-001
    technique: boundary_value_analysis
    conditionOrPartition: "[RULE-REQ-001-02] 用户名长度超出上限"
    rationale: "上限来自验收条件第二段，选边界外一个字符验证拒绝行为。"
```

## 2. 操作方法

规则必须说明“怎么触发”，否则 case 只是口号。操作方法记录在 `analysis.yaml.rules[].operation`，至少包含：

- `method`：`UI` / `API` / `UI+API` / `DATA_SETUP` / `NAVIGATION`。
- `steps`：业务动作序列，不写 selector、NLS key 或接口字段猜测。
- `dataRefs`：只写 `testDataRef` / `secretRef`，不写真实值、凭据或客户数据。
- `observationPoints`：验证发生在哪个页面元素、接口响应、列表、详情、存储状态或一次性数据消费状态。
- `preconditions`：角色、状态、数据、语言、环境。

页面真实行为需要确认时，使用 `framework-browser-testing` Skill 采集可访问性证据；证据不足时把规则标为 `unknown` 并提出问题，不得编造 selector、字段名、response 字段或期望文案。

## 3. 页面元素关联性

页面元素不是孤立字段。凡是一个元素的可见性、可编辑性、必填性、选项、值或状态受另一个元素/条件影响，必须写入 `analysis.yaml.elementRelationships`，并让相关 case 通过 `[RULE-ID]` 追溯到它。

```yaml
elementRelationships:
  - relationshipId: ER-REQ-001-01
    ruleIds: [RULE-REQ-001-03]
    triggerElement: "country.select"
    dependentElements: ["state.select", "postcode.input"]
    relation: conditional_visibility
    condition: "country=US"
    expected: "state.select 可见且必填，postcode.input 显示格式随 country 变化"
    sourceEvidence: "验收条件第 4 段"
```

必须区分：

- **可见/隐藏**与**可编辑/禁用**；
- **必填/选填**随条件变化；
- **级联选项**与**联动回显**；
- **互斥/联动赋值**；
- **单个字段校验**与**跨字段依赖校验**。

只要联动条件或期望结果不同，就拆成独立 case 或显式 journey 分支；不得把“全部联动都正常”写成一个不可判定的期望。

## 4. API response 字段与显示映射

API response 字段可能直接控制页面显示。凡是 response 字段影响可见性、文案、状态、按钮、跳转或提示，必须写入 `analysis.yaml.responseEffects`，不能只看接口是否返回 200。

```yaml
responseEffects:
  - effectId: RE-REQ-001-01
    ruleIds: [RULE-REQ-001-04]
    responseField: "account.status"
    conditions:
      - when: "status=LOCKED"
        result: "显示账户锁定提示，编辑按钮禁用"
      - when: "status=ACTIVE"
        result: "显示编辑入口"
    backendValidation:
      codeField: "errors[0].code"
      mapping:
        AUTH_EXPIRED: "显示会话过期提示并保留已输入内容"
    sourceEvidence: "接口契约第 2 节与验收条件第 6 段"
```

要求：

- 每个条件分支都要有明确的 `when → result`；没有来源支持时写入 `questions`，不得编造 response 字段或枚举值。
- 前端显示与后端校验必须分别记录；后端返回错误码时，要写清提示文案、焦点位置、输入是否保留、是否落库。
- 同一 response 字段在不同角色、语言、状态或入口下产生不同结果时，按第 8 节拆分 case 或 journey。
- 不要把“接口成功”当作业务成功；业务成功必须由 response 字段、页面显示和持久化状态共同判定。

## 5. 后端校验与一次性数据

后端校验必须单独成规则，不能默认与前端校验一致。需要记录：触发条件、请求字段、错误码字段、提示映射、失败后状态、是否保留输入、是否产生副作用。前端与后端校验不一致时，分别写规则并说明差异来源。

一次性数据包括 token、OTP、nonce、幂等键、一次性链接、短时效验证码等。必须在 `analysis.yaml.dataContracts[].oneTime` 中说明：

```yaml
oneTime:
  consumable: true
  reuseExpectation: REJECTED
  refreshStrategy: "每次尝试前重新获取"
  cleanup: "尝试后由 setup 清理"
  isolation: "每个 case 使用独立数据"
```

要求：

- 不得把已消费的一次性值设计成可重复成功的输入；
- 重试前必须明确刷新策略，否则输出 `needs_clarification`；
- 一次性数据的准备、清理和隔离方式缺失时，相关 case 不得写 `ready`；
- 一次性值只能以 `testDataRef` / `secretRef` 引用，不得写入 YAML、Excel、日志或 prompt 正文。

## 6. 数据一致性

对每条涉及数据的规则，必须定义 `dataContracts`，再设计 check。数据契约至少包含：

- `dataContractId`；
- `canonicalSource`：权威来源（页面表单、接口响应、数据库事实、NLS 资源等）；
- `fields`：字段、类型、格式、精度、时区、货币、空值语义；
- `invariants`：必须保持一致的关系，例如“列表值 = 详情值 = 表单回显值 = 接口返回值”；
- `derivedFields`：派生字段的计算规则；
- `persistence`：是否落库、是否回显、失败时是否保留输入；
- `oneTime`：一次性数据的消费、刷新、清理与隔离策略；非一次性数据可省略。

每个 check 必须能回答：验证的是哪个 invariant？拿什么作为期望值？数据来自哪个 ref？如果期望值来源不可验证，使用 `contentSource: unknown` 并提问；不要把猜测写成期望。

## 7. 输入域与校验规则

对每个输入字段，逐项确认：

1. 是否必填；
2. 类型、长度、数值范围、日期范围；
3. 格式与枚举；
4. 与其他字段、页面元素或 response 条件的依赖关系；
5. 唯一性、重复提交、并发修改；
6. 权限或状态是否限制可编辑性；
7. 前端错误提示来源、焦点位置、已有输入是否保留；
8. 后端校验错误码、提示映射与失败后状态；
9. 校验通过后数据是否落库、回显、同步到其它页面。

没有来源支持的边界、错误码或错误提示必须进 `questions`，不能进 `expectedResult`。

## 8. 多输入 / 多 journey 的共性与差异

同一页面可以先识别共性，再拆分差异。判断标准：

**共性**：触发条件、操作方法、可观察结果、数据来源、元素联动、response 条件、后端校验行为和副作用全部相同的规则，抽成一条公共规则与一个公共 case。

**差异**：只要以下任一项不同，就必须拆成独立 case 或显式 journey 分支：

- 输入域或边界；
- 角色、权限或状态；
- 语言、地区、时区或货币；
- 元素联动条件或期望结果；
- API response 字段值、错误码或显示映射；
- 一次性数据的消费、刷新或隔离方式；
- 数据夹具或前置数据；
- 入口路径或跳转目标；
- 期望结果、错误提示或落库行为；
- 移动端/桌面端、渠道或浏览器差异。

`analysis.yaml.journeys` 记录 `journeyId`、入口条件、步骤摘要、退出状态、数据副作用和适用规则 ID。不要为了“复用”把不同期望合并到一个巨型 case；也不要把完全相同的步骤复制到多个 case 而不解释差异。

## 9. 数据问题处置

以下情况必须提问或阻塞，不得自行补齐：

- 数据定义缺失、口径冲突或来源不可验证；
- 错误文案、NLS key、接口字段、response 枚举、错误码或数据库字段只能靠猜；
- 页面元素联动条件、必填性变化或级联规则不清楚；
- 一次性数据的刷新、清理、隔离或重复消费预期不清楚；
- 真实客户数据、凭据或敏感值被写进需求；
- 同一字段在不同页面/接口的含义或格式不一致；
- 缺少测试数据的准备、清理或隔离方式。

把问题写入 `analysis.yaml.questions`，并通过交互式提问让用户确认；用户答复前，相关 case 标 `needs_clarification` 或 `blocked`，不得写 `ready`。

## 10. 交付前检查清单

- 每个 ACTIVE requirement 至少有一条规则；
- 每个 case 的 `designBasis.conditionOrPartition` 带 `[RULE-ID]`；
- 每条规则有操作方法、数据来源和适用 journey；
- 页面元素联动已写入 `analysis.yaml.elementRelationships` 并有对应 case；
- API response 到页面显示的每个条件分支已写入 `analysis.yaml.responseEffects`；
- 后端校验错误码、提示映射与失败后状态已明确；
- 一次性数据有刷新、清理、隔离和重复消费预期；
- 每条数据相关规则有 `dataContracts` 与可验证 invariant；
- 共性与差异已按第 8 节拆分或显式说明；
- 所有未知数据都进入 `questions`，没有猜测值；
- `coverage.yaml` 不把仍有数据问题的要求标成 `COVERED`。
