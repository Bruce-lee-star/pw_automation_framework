---
name: test-verification-reconciliation
description: "Use when scripts have been generated and execution results must be reconciled with approved cases and local coverage; classifies failures without editing tests or writing results back to Jira."
argument-hint: "Set, version, and run scope"
---

# Execution Verification and Traceability Reconciliation

## Stage contract

- **Stage**: P4 / P7 S7–S8.
- **Used by**: P4 prompt and P7 end-to-end orchestration S7/S8.
- **Upstream**: P3 automation assets, current baseline, `automation-links.yaml`, and Jira-number ledger.
- **Authorized writes**: `results/<runId>/coverage-report.yaml`, `results/<runId>/findings.yaml`, and the P7 stage entry in `workflow/orchestration-state.yaml`.
- **Required commands**: `pw run --module . --tags <expr>` and `pw audit --file <jsonl>` when an audit file is configured; report real exit codes.
- **Downstream handoff to P5/P7 S8**: run evidence, three-way reconciliation totals, per-case statuses, failure signatures, and `writeback-plan.yaml` when local-ledger mode is selected.
- **Blocked conditions**: no fresh run directory, baseline not `CURRENT`, `CONFLICT` on the set, or ledger mismatch.

## Purpose and boundaries

Run tests and reconcile three sets: designed cases, implemented scenarios, and executed results. Never edit tests, assertions, or test data to make a run pass. Never write results back to Jira.

Report exactly one status: `ready | needs_clarification | blocked | failed`. Every pass must cite the command and exit code.

## Triggers

- After script generation, before reporting status or promoting a baseline.
- A nightly job detects drift, stale mappings, or coverage loss.
- A failure needs classification (product, test asset, environment).

## Inputs

- Baseline `test-cases.yaml`, `coverage.yaml`, `automation-links.yaml`
- `integrations/jira-test-links.yaml`
- Run outputs: `results/<runId>/run.json`, surefire reports, `target/report`
- `set.yaml` retention policy
- `requirements/schemas/sensitive-fields.yaml`

## Preconditions

- The baseline referenced by the scripts is `CURRENT`.
- The run was produced by the current commit, not a previous run directory.
- No `CONFLICT` on the set.

## Work allowed

- Run `pw run --module . --tags <expr>` and `pw audit --file <jsonl>` when present.
- Write `results/<runId>/coverage-report.yaml` and `findings.yaml` in the local repository.
- Propose defect classifications and signatures; never create Jira issues directly.
- Record missing case-level execution evidence as `not_run` with a reason; do not invent per-case results.

## Reconciliation

Compute and report every discrepancy:

1. **Designed**: ACTIVE `caseId` values in the baseline.
2. **Implemented**: case IDs with a `@CASE` tag in Feature files and a matching `automation-links.yaml` entry.
3. **Executed**: case IDs with a real result in this run.

Rules:

- Designed but not implemented → G5 error (`NOT_IMPLEMENTED`).
- Implemented but not designed → orphan tag, G5 error.
- Designed and implemented but not executed → `not_run` with reason, never `passed`.
- Executed but not designed → orphan result, G5 error.

## Result classification

| Result | Meaning | Counts as |
|---|---|---|
| `passed` | fresh execution with expected observable | pass |
| `failed` | executed, assertion or product behavior wrong | failure, classified below |
| `blocked` | environment or dependency unavailable | neither pass nor product defect |
| `not_run` | not executed in this run | neither pass; reason required |

Failure classification:

| Classification | Meaning | Responsibility |
|---|---|---|
| `PRODUCT` | product behavior does not match the approved requirement | Dev |
| `TEST_ASSET` | script, assertion, or test data error | DESIGNER / script owner |
| `ENVIRONMENT` | environment, data, or dependency unavailable | PLATFORM |

Deduplicate by `failureSignature = hash(requirementItemId | failingCheck | errorClass)`. One signature produces at most one proposed defect per batch.

## Forbidden

- Editing tests, assertions, or test data to make a run pass.
- Treating `skipped` / `not_run` as `passed`.
- Using JaCoCo line coverage as requirement coverage.
- Creating, closing, or transitioning Jira defects.
- Reporting a pass without a real runId and command exit code.
- Calling Jira APIs or asking for Jira credentials.

## Output

`results/<runId>/coverage-report.yaml`:

```yaml
schemaVersion: 1
baselineId: B0001
runId: "<runId>"
summary:
  designed: 3
  implemented: 3
  executed: 3
  passed: 3
  failed: 0
  blocked: 0
  notRun: 0
cases:
  - caseId: CASE-USERNAME-INVALID-FORMAT
    status: passed          # passed | failed | blocked | not_run
    scenarioTag: "@CASE-USERNAME-INVALID-FORMAT"
    jiraNumber: null
    evidence: results/<runId>/evidence/...
findings: []
```

Report totals, failed cases with failing step and evidence, orphans, G5/G6 gate results, and status.

## Failure handling

- Run failed to start: `blocked`; environment cause; no coverage numbers.
- Missing run directory: `failed`; do not read a previous run as this run.
- Ledger mismatch: `blocked` at G4/G5; report both sides.
