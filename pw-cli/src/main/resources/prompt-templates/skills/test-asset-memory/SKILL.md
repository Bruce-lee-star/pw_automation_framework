---
name: test-asset-memory
description: "Use when reading, citing, or writing any governed test asset under requirements/; resolves memory references, reports provenance, and enforces gates. Never edits baselines, ledgers, or release records."
argument-hint: "setId, memory reference, or question"
---

# Test Asset Memory

## Stage contract

- **Stage**: cross-cutting policy Skill; P6 / P7 S10, plus P7 S0, S4, S5, and S9 gates.
- **Used by**: P6 prompt and every P7 stage that reads or cites governed assets.
- **Upstream**: `mem:` references, current pointers, ledgers, manifests, and decision records.
- **Authorized writes**: `requirements/<setId>/<version>/` and the P7 stage entry in `workflow/orchestration-state.yaml`. Append to `integrations/` only when a human explicitly runs `pw cases record-jira-links`.
- **Required commands**: use only implemented `pw cases validate/export-xlsx/record-jira-links` commands; report `未验证` for unimplemented `pw mem` verbs.
- **Downstream handoff to P7**: provenance card, state (`CURRENT`/`SUPERSEDED`/`STALE`/`CONFLICT`/`MISSING`), and exact blocked reason when a gate is hit.
- **Blocked conditions**: `CONFLICT`, `STALE`, `MISSING`, unconfigured approver/publisher, or any request to call `pw mem promote` or Jira APIs.

## Purpose and boundaries

Provide an auditable way to read and cite test assets and constrain writes to the working area. This Skill is an access and policy layer, not a security boundary. Git protection, CI checks, and read-only permissions are the enforcement.

Report exactly one status: `ready | needs_clarification | blocked | failed`.

## Triggers

- Any request to write under `requirements/**`, `baselines/**`, `integrations/**`, `releases/**`.
- Any question of the form “which version”, “who approved it”, “can I still use this case”.
- Before script generation, manual Excel publication, or review.
- When stale, conflicting, or missing assets are suspected.
- First contact between a new agent and a set.

## Available commands

Currently implemented:

| Verb | Purpose |
|---|---|
| `pw cases validate --change-dir <dir> [--policy <file>]` | Run G1 and sensitive policy scan |
| `pw cases export-xlsx --change-dir <dir> --output <file> [--force] [--policy <file>]` | Produce review preview |
| `pw cases record-jira-links --change-dir <dir> --mapping <csv> --workbook <xlsx> --baseline-id <id> --operator <name>` | Append human-confirmed Jira number mapping |

Planned, not yet implemented: `pw mem resolve/show/history/status/query/propose/project`. If one is unavailable, report `未验证` or `blocked`; never simulate its output.

`pw mem promote` and any Jira publish API are not available to this Skill. On such a request, return `blocked` with the gate and the exact command or human responsibility.

## Read rules

1. Explicit `mem:` reference → verify `sha256`; mismatch is `CONFLICT` and stops the task.
2. No reference → read the current pointer, then restate it as a full `mem:` reference. Never use implicit “latest”.
3. Uncommitted working tree → label as `DRAFT`, never as memory.

| State | Allowed | Required |
|---|---|---|
| `CURRENT` | read, cite, feed downstream | report provenance |
| `SUPERSEDED` | read-only | label non-current; never use as design basis |
| `RETIRED` / `WITHDRAWN` | read-only | exclude from coverage denominator and script generation |
| `STALE` | read-only | stop producing new assets; open a change proposal |
| `CONFLICT` | no writes | report both sides; hand to a human |
| `MISSING` | none | stop; never guess a path |

Old versions may explain history and reproduce defects. They must never generate scripts, publish Excel, or count toward current coverage.

## Write rules

- Allowed: `requirements/<setId>/<version>/` only.
- Read-only: `baselines/**`, `integrations/**`, `releases/**`, `results/**`, every `manifest.yaml`, every `decision.yaml`.
- Append-only records are written by the publish job or CI, never by this Skill.
- Correction means a new version, never an in-place edit.
- `jiraNumber` is a manually registered external mirror field. It may be `null`; never infer it from a file name, case name, or requirement text.

## Forbidden

- Editing or deleting a baseline, manifest, ledger entry, or release record.
- Writing or recomputing hashes; fabricating `APPROVED`.
- Calling Jira write APIs or handling Jira credentials.
- Replacing a `CURRENT` baseline with an older one to unblock a flow.
- Reporting a draft as approved.
- Treating a passing `pw cases validate` as business approval.

## Provenance card (mandatory in every answer)

```yaml
memoryRef: mem:portal_logon_user/B0001/test-cases.yaml@sha256:<hash>
state: CURRENT
baselineId: B0001
commit: <sha>
approvedBy: <reviewer>
approvedAt: <ISO-8601>
sourceIssueKeys: []
supersedes: null
freshness: {checkedAt: "<ISO-8601>", requirementDrift: UNKNOWN, jiraTestDrift: UNKNOWN}
caveats: []
verifiedBy: "pw cases validate … (exit 0)"
```

If the freshness cache is missing or older than policy, write `freshness: UNKNOWN` and say so explicitly.

## Failure handling

- `CONFLICT`: stop all writes; show both references and differing fields.
- `STALE`: stop producing assets; propose a change; do not silently rebase.
- `MISSING`: stop; ask for a valid reference.
- Command unavailable: `blocked`; do not substitute an informal check.
