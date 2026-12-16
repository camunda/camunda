---

name: ci-security-compliance
description: Enforces GitHub Actions security and compliance for this monorepo. Use when adding third-party actions, handling secrets, defining permissions, adding or changing a job that runs an AI agent, and reviewing CI security trade-offs.
---

# CI Security and Compliance Skill

Consult `docs/monorepo-docs/ci.md` before decisions.

## Third-Party Action Review Flow

1. Verify necessity and alternatives.
2. Check allowlist in `docs/monorepo-docs/ci.md` (CI Security section).
3. Present both options:
   - Option A: approved actions only
   - Option B: unapproved candidate with security assessment
4. If unapproved action is accepted:
   - Add to allowlist in alphabetical order
   - Pin commit SHA in workflow
   - Request DRI review if trustworthiness is unclear

Never silently drop unapproved but relevant options.

## Permissions Rules

Start with:

```yaml
permissions: {}
```

Add only required scopes.

## Secret Management

Vault is mandatory. GitHub Secrets are only for Vault bootstrap values:
- `VAULT_ADDR`
- `VAULT_JWT_ROLE`, `VAULT_JWT_PATH`, `VAULT_JWT_AUDIENCE`

Log in with JWT (`method: jwt`) and grant `id-token: write` to the job that logs in. AppRole (`VAULT_ROLE_ID` / `VAULT_SECRET_ID`) is deprecated: never add it to new or changed steps. A job that runs an AI agent never gets `id-token: write`; a separate job wraps its secrets with `vault-wrapped-secrets`. See the [CI Secret Management](../../../docs/monorepo-docs/ci.md#vault-authentication) section.

## Workflows that Run an AI Agent

An agent acts on the text it reads. PR titles and bodies, issues, comments, branch names and
CI logs can steer it, and anyone with a GitHub account can write some of them. Assume the agent
can do anything its job allows, so keep that small. Apply these rules to every job that runs an
agent (Claude Code, Copilot CLI, gh-aw or similar):

Input:

- Accept only the triggers and inputs the workflow needs. Check PR numbers, branches, refs and
  run IDs (state, base, name pattern) before any code from them runs. Take extra care with
  `pull_request_target`, `issue_comment`, `issues` and `workflow_run`.
- Pass event and input text (titles, bodies, comments, branch names) through `env:`. Never put
  it in `run:` or agent settings with `${{ }}`.

Access:

- The agent job holds only the model key. Push, GitHub App and Slack tokens belong in a
  separate job.
- No `id-token: write` in the agent job: with it, any process in the job, the agent included,
  can log in to Vault (see Secret Management above).
- No personal access tokens: the camunda org does not allow them. Use a GitHub App token.
- Set `persist-credentials: false` on `actions/checkout`; by default it keeps the token for
  later steps. Keep tokens out of git config (`git config --global`, `~/.gitconfig`) while
  branch code or the agent runs.
- No permission bypass (`--dangerously-skip-permissions`, unrestricted Bash) in a job that
  holds secrets.
- Limit outbound network to an allowlist.
- Set `permissions:` on every job: the repository default token can write.
- Pin tools the job installs to a version: no `@latest`, `npx <pkg>@latest` or `curl | sh`.

Output:

- The agent does not push, comment, label or post. It writes its output to files, and a
  separate job checks them and does the writes.
- Later steps treat files the agent wrote (verdicts, scores, labels) as untrusted input.
- gh-aw: limit `safe-outputs` to what the workflow needs (reviews: `allowed-events: [COMMENT]`)
  and set `threat-detection: continue-on-error: false`. With the default, a failed or missing
  scan only warns and the writes go ahead.

Traces and ownership:

- Logs show what an agent did, so keep them when the data is public anyway. Upload agent logs,
  transcripts or the workspace as artifacts or step summaries only when the agent reads nothing
  beyond public data such as public PR and issue text: this repository is public, so anyone
  signed in to GitHub can download its artifacts. If the agent can read anything restricted
  (Vault secrets, internal Slack, private repositories, customer data), remove from the job what
  it doesn't need, and keep its logs out of public artifacts or, where the tool doesn't allow
  that, on a short retention.
- Give the workflow an owner (see the `ci-workflow-authoring` skill) and a code owners entry
  that covers the workflow, its scripts and its prompts.

## Boundaries

- Always: least privilege, SHA pinning, Vault usage, explicit trade-offs
- Ask first: OIDC trust boundaries, new deployment targets, any exception to the AI agent rules
- Never: embedded credentials, broad permissions, untrusted `curl | bash`, an AI agent in a job
  that holds write tokens or `id-token: write`

## Reference

- Allowed action guidance: `references/approved-actions.md`

