---
name: test-script-generation
description: "Use when approved test cases must be implemented as Cucumber Feature/Glue/Steps/Page assets with stable caseId traceability; refuses to run without an approved baseline."
argument-hint: "Set, version, and target feature scope"
---

# Approved Cases to Automation

## Stage contract

- **Stage**: P3 / P7 S6.
- **Used by**: P3 prompt and P7 end-to-end orchestration.
- **Upstream**: human-approved baseline, `review/decision.yaml`, `automation-links.yaml`, and the Jira-number ledger after the Jira publish gate.
- **Authorized writes**: configured Cucumber Feature/Glue/Steps/Page roots and `automation-links.yaml`; plus the P7 stage entry in `workflow/orchestration-state.yaml`.
- **Required command**: `mvn -q test-compile`; report the real exit code.
- **Downstream handoff to P4**: case → scenario mapping, `automation-links.yaml`, written file list, and `NOT_IMPLEMENTED` list.
- **Blocked conditions**: no `APPROVED` decision, baseline not `CURRENT`, `CONFLICT`/`STALE` state, missing selector or expected-value evidence, or compile failure.

## Purpose and boundaries

Generate automation only from approved test cases. `requirement.md` is never the design source for scripts. Approval roles are currently postponed; if no approved baseline and decision record exist, return `blocked`.

Report exactly one status: `ready | needs_clarification | blocked | failed`. Every pass must cite the command and exit code.

## Triggers

- An approved baseline exists and the team asks to implement or update scripts.
- `automation-links.yaml` is missing or stale for an approved case set.
- A case was re-approved after a change and its scenario must be updated.

## Preconditions (assert before writing)

1. `review/decision.yaml` exists with `decision: APPROVED`, and its `assetsSha256` equals the current files.
2. The referenced baseline exists and is `CURRENT`; cite it as `mem:<setId>/<baselineId>/test-cases.yaml@sha256:<hash>` when memory resolution is available.
3. No `CONFLICT` or `STALE` state for this set.
4. Artifact paths come from `pw.artifacts.*` configuration; never hand-build paths.
5. `jiraNumber` fields may be `null`; never invent a Jira number, and never use Jira as the design source.

If any precondition fails, stop with `blocked` and name the gate (G2, G4, or G5). Do not generate scripts from `requirement.md`.

## Inputs

- Baseline `test-cases.yaml`, `coverage.yaml`, `automation-links.yaml`
- `review/decision.yaml`, `integrations/jira-test-links.yaml`
- Existing Feature/Glue/Steps/Page assets and their tags
- `set.yaml`, `src/test/resources/pw.properties`

## Work allowed

- Create or update `*.feature`, Glue, Steps, Page classes inside configured artifact roots.
- Write `automation-links.yaml` in the working change directory.
- Reuse existing step definitions; add new steps in the domain package.
- Run `mvn -q test-compile` and report the real result.

## Forbidden

- Reading the requirement as the design source, or inventing cases not in the baseline.
- Writing `baselines/**`, `integrations/**`, `releases/**`, `decision.yaml`, or any manifest.
- Inventing selectors, URLs, NLS keys, API fields, or expected values.
- Mapping one scenario to multiple `caseId` values without an explicit, recorded exception.
- Deleting or weakening checks to make compilation or execution pass.
- Calling Jira APIs, asking for Jira credentials, or writing a Jira Test number yourself.
- Mapping design steps/checks into Jira fields; the custom test-management tool has no such mapping.

## Mapping rules

- One ACTIVE case maps to one scenario tagged `@CASE-<caseId>`.
- Feature tags carry function and version; case tags carry identity.
- A design step may become several Gherkin steps; a check may become several assertions. Granularity may differ, but no check may disappear.
- Use framework-wrapped element waits and assertions (BasePage / PageElement / PageLifecycleCoordinator / PlaywrightChannel / BrowserCommandChannel), backed by Playwright under the hood; never replace them with custom JavaScript polling. Timeouts must be real and propagated.
- `automation-links.yaml` records `caseId`, `featurePath`, `scenarioTag`, `implementationCommit`, and optional `jiraNumber` mirrored from the ledger.

## Output

- Files written, with paths.
- Case → scenario mapping table.
- Reused vs new step definitions.
- `NOT_IMPLEMENTED` list with reasons (missing evidence, environment, or blocked decision).
- Compile command and exit code.
- `status`: `ready` only when every ACTIVE case is implemented and compilation succeeds.

## Failure handling

- Missing evidence for a selector or expected value: `blocked`; list exactly what must be supplied.
- Compilation failure: `failed`; include the first error and affected files.
- No approved baseline/decision: `blocked` at G2/G3; do not stub a key or approval.
