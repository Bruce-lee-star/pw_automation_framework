# Test-design asset contract

The deterministic validator currently requires three YAML files in the change directory. `analysis.yaml` is a companion design record, not currently read by the validator. Keep it in sync with the generated draft, but do not imply that it has been structurally validated.

## Requirements

`requirements.yaml`:

```yaml
schemaVersion: 1
requirements:
  - requirementItemId: REQ-001
    jiraNumber: null
    jiraNumberHistory: []
    story:
      jiraNumber: null
      jiraNumberHistory: []
    text: "The page displays the configured title and help text."
    status: ACTIVE
```

`status` must be `ACTIVE`, `WITHDRAWN`, or `SUPERSEDED`. Keep each independently verifiable acceptance condition as a separate item where the source allows it. Do not silently turn an assumption into requirement text.

## Cases and checks

`test-cases.yaml`:

```yaml
schemaVersion: 1
cases:
  - caseId: CASE-001
    jiraNumber: null
    jiraNumberHistory: []
    caseRevision: 1
    name: "Display localized page content"
    lifecycle: ACTIVE
    type: functional
    priority: high
    requirementRefs: [REQ-001]
    designBasis:
      - requirementRef: REQ-001
        technique: scenario_decomposition
        conditionOrPartition: "The configured page content is rendered"
        rationale: "Verify the single user-visible outcome stated by the requirement."
    steps:
      - stepId: STEP-001
        step: "Open the page in the configured locale."
        expectedResult: "The page renders the configured localized content."
        checks:
          - checkId: CHECK-001
            target: page.title
            expected: "Configured localized title"
            contentSource: nls
            sourceEvidence: "Verified NLS resource path/key"
          - checkId: CHECK-002
            target: page.help
            expected: "Configured localized help text"
            contentSource: nls
            sourceEvidence: "Verified NLS resource path/key"
```

`jiraNumber` and `jiraNumberHistory` are mirror fields on requirement, story, and case items. They may be `null` before manual Jira creation. Never invent, infer, or fill them from names or paths; record only the number confirmed after manual upload.

`caseId`, `stepId`, and `checkId` values must be unique within the change. `lifecycle` must be `ACTIVE`, `RETIRED`, or `SUPERSEDED`; `ACTIVE` is not an approval state. `priority` must be `critical`, `high`, `medium`, or `low`. Each case needs at least one valid requirement reference and one `designBasis` item with `requirementRef`, `technique`, `conditionOrPartition`, and `rationale`.

A step may have multiple independent checks. Keep them as separate check rows under the same step; do not create duplicate steps to match spreadsheet rows. For content assertions, use `contentSource` only from `initial_html`, `nls`, `locale_api`, `runtime_api`, or `unknown`. A known source requires evidence; never copy this illustrative evidence unless it was verified for the actual requirement.

Optional case fields supported by workbook export include `preconditions` and `testDataRef`. Put references to test data in `testDataRef`, never real secrets or customer data. Do not add approval/status fields to this schema.

## Generated case template (workbook `Cases` sheet)

`pw cases export-xlsx` generates a review/delivery preview, not an approved workbook. The `Cases` sheet is the manual case-creation template for the custom test-management tool. It contains exactly these columns, in this order:

| Column | Source | Rule |
|---|---|---|
| `case_id` | `cases[].caseId` | Stable local identity; repeated for every step of the same case. |
| `case_name` | `cases[].name` | Business-visible case name; repeated for every step. |
| `step_id` | `cases[].steps[].stepId` | Stable step identity. |
| `step_no` | step index | 1-based order within the case. |
| `step` | `cases[].steps[].step` | One test-design step per row. |
| `expect_result` | `cases[].steps[].expectedResult` | Observable expectation for that step. |

Do not add `case_revision`, `case_type`, `priority`, `precondition`, `test_data_ref`, `lifecycle`, approval status, or Jira number to this sheet. Those fields remain in YAML for local governance and traceability but are not part of the manual case-creation template.

If a case has no steps, keep one row with empty `step_id`, `step_no`, `step`, and `expect_result` so the case is still visible in review. Keep the separate `Steps` and `Checks` sheets for detailed traceability. Excel rows and Gherkin steps are not one-to-one.

## Coverage

`coverage.yaml`:

```yaml
schemaVersion: 1
coverage:
  - requirementItemId: REQ-001
    status: COVERED
    caseIds: [CASE-001]
```

Each active requirement needs exactly one coverage row. `status` must be `COVERED`, `PARTIAL`, `NOT_COVERED`, or `BLOCKED`. `COVERED` requires at least one existing case ID. The other statuses require a clear `reason`; active requirements marked `NOT_COVERED` or `BLOCKED` fail validation. Do not label a requirement `COVERED` if its expected behavior is still ambiguous.

## Analysis record

`analysis.yaml` is for human/AI design discussion and is not part of the current validator contract. Keep its structure concise and explicit, for example:

```yaml
status: DRAFT
assumptions: []
questions: []
risks: []
rules:
  - ruleId: RULE-REQ-001-01
    requirementRef: REQ-001
    type: data_consistency
    trigger: "保存后返回列表并再次打开详情"
    operation:
      method: UI+API
      steps: ["提交表单", "读取列表项", "读取详情与接口响应"]
      dataRefs: ["testDataRef: user.profile"]
      observationPoints: ["page.list", "page.detail", "api.response"]
    expected: "三处字段值与格式一致"
    appliesWhen: "用户拥有查看权限"
    sourceEvidence: "需求第 3 段与接口字段说明"
journeys:
  - journeyId: JOURNEY-REQ-001-HAPPY
    entry: "从列表进入编辑页"
    exit: "保存成功并返回列表"
    dataSideEffects: ["profile.updatedAt 更新"]
    ruleIds: [RULE-REQ-001-01]
dataContracts:
  - dataContractId: DC-USER-PROFILE
    canonicalSource: "api.response"
    fields: ["displayName:string", "locale:enum"]
    invariants: ["list.displayName = detail.displayName = api.displayName"]
    derivedFields: []
    persistence: "落库并回显"
    oneTime:
      consumable: false
elementRelationships:
  - relationshipId: ER-REQ-001-01
    ruleIds: [RULE-REQ-001-02]
    triggerElement: "country.select"
    dependentElements: ["state.select", "postcode.input"]
    relation: conditional_visibility
    condition: "country=US"
    expected: "state.select 可见且必填"
    sourceEvidence: "验收条件第 4 段"
responseEffects:
  - effectId: RE-REQ-001-01
    ruleIds: [RULE-REQ-001-04]
    responseField: "account.status"
    conditions:
      - when: "status=LOCKED"
        result: "显示锁定提示，编辑按钮禁用"
    backendValidation:
      codeField: "errors[0].code"
      mapping:
        AUTH_EXPIRED: "显示会话过期提示并保留输入"
    sourceEvidence: "接口契约第 2 节"
designDecisions:
  - requirementRef: REQ-001
    technique: scenario_decomposition
    rationale: "One stated display outcome; no supported boundary or decision dimensions."
```

Never put approval claims in `analysis.yaml`. A successful `pw cases validate` covers only the three required YAML files and their structural/reference rules; it does not validate this analysis record or establish that business expectations are correct.
