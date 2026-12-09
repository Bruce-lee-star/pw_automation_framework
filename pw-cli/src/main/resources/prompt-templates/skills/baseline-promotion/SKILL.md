---
name: baseline-promotion
description: "Use when a reviewed change set must become an immutable baseline; runs only in CI merge-promote, never in an IDE or local agent session."
argument-hint: "Set, version, decision record, and gate evidence"
---

# Baseline Promotion

## Stage contract

- **Stage**: P5 / P7 S9.
- **Used by**: P5 prompt and P7 end-to-end orchestration.
- **Upstream**: P4 execution results, human approval decision, gate evidence, and the previous baseline pointer.
- **Authorized writes**: only the CI `merge-promote` job may write `baselines/**`, `index/catalog`, and manifests. This Skill never writes those paths.
- **Required command**: none locally. `pw mem promote` is not implemented and must not be called or simulated.
- **Downstream handoff to P6**: `promotion-package.yaml` with decision reference, asset hashes, gate evidence, `parentBaselineId`, and CAS value; in CI, the real immutable baseline and pointer change.
- **Blocked conditions**: any IDE/local invocation, missing human approval, non-current referenced baseline, failed gate, CAS mismatch, or unconfigured approval/publish role.

## Purpose and boundaries

Register an already-approved change set as an immutable baseline. This is a promotion gate, not a generator. A passing validator, successful test run, or model suggestion is not approval. Approval roles and Jira service accounts are currently postponed; do not invent them.

Report exactly one status: `ready | needs_clarification | blocked | failed`.

## Inputs

- Change directory: `requirements/<setId>/<version>/`.
- Approval record: `review/decision.yaml`.
- Gate evidence: G1 validate exit code, G2 digest check, sensitive scan result, G6 execution result.
- Previous baseline: `requirements/<setId>/baselines/<PREV>/manifest.yaml` or `null`.
- Current index/catalog pointer and CAS value.

## Preconditions (missing any one means `blocked`)

1. `decision: APPROVED`, and the three YAML digests equal `assetsSha256`.
2. The approval commit is an ancestor of the current CI commit.
3. The latest run is fully passed and contains no `NOT_IMPLEMENTED`.
4. Sensitive-data scanning passed.
5. `parentBaselineId` matches the current index value (CAS), otherwise report a concurrency conflict.
6. Approval and publish roles are configured. If not, list the owner and required configuration, and stop.

## Work allowed

- In an IDE/local session: write only `requirements/<setId>/<version>/workflow/promotion-package.yaml` and return `blocked`.
- In CI `merge-promote`: copy approved assets into a new immutable baseline directory, write `manifest.yaml`, and update only the pointer in `index/catalog`.
- Record every file's sha256 and the exact command/exit-code evidence.

## Forbidden

- Running `pw mem promote` or simulating its output.
- Editing or deleting a historical baseline, `manifest.yaml`, `decision.yaml`, or any hash.
- Replacing a `CURRENT` baseline with an older one to unblock a flow.
- Fabricating an approver, approval time, Jira number, or publish identity.
- Calling Jira APIs, handling Jira credentials, or writing a Jira Test number into a baseline.
- Treating a draft, uncommitted worktree, or `pw cases validate` success as approval.

## Output

Local/IDE:

- `workflow/promotion-package.yaml` with decision reference, asset sha256 map, G1/G2/G6 evidence, `parentBaselineId`, and CAS value.
- `status: blocked` with the exact reason and responsible role.

CI:

- New baseline directory and file list with sha256 values.
- Manifest digest and index pointer change.
- `status` with gate command exit codes.

## Failure handling

- IDE/local invocation: `blocked` before any baseline write.
- Missing or unconfigured approver/publisher: `blocked`; name the required config.
- CAS mismatch: `blocked`; report both pointer values.
- Copy or pointer update failure: `failed`; include the failing path and command.
