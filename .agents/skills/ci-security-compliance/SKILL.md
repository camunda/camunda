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

The golden rules for these workflows are in
[Workflows that run an AI agent](../../../docs/monorepo-docs/ci.md#workflows-that-run-an-ai-agent)
(Input, Access, Output, Traces, Ownership). Read that section before you add, change or review
a job that runs an agent (Claude Code, Copilot CLI, gh-aw or similar). Don't work from memory:
the rules change as we learn.

When you apply them:

- Check every job the rules cover: the job that runs the agent, jobs that run code or use files
  the agent produced in the same run, and the reusable workflows they call.
- A called job without its own `permissions:` inherits the caller's. `id-token: write` on a
  caller is only fine when every called job that runs the agent, or what it produced, sets its
  own `permissions:` without `id-token: write`.
- Check the scripts, actions and prompts the workflow uses, and its copies on `stable/*`.
- Treat `REQUEST_CHANGES` in a gh-aw review as allowed but not the default. Before you add or
  keep it, ask the engineer why the review must block the merge. Keep it only when blocking is
  the purpose of the workflow (for example a breaking-change gate), and write that reason in the
  workflow. Otherwise use `allowed-events: [COMMENT]`.
- For any other exception, ask first, and write the reason in the workflow.
- When you review an existing workflow, go rule by rule and ask "does this happen here?".
  Report what you checked, what breaks a rule, and what you left as it is and why.

## Boundaries

- Always: least privilege, SHA pinning, Vault usage, explicit trade-offs
- Ask first: OIDC trust boundaries, new deployment targets, any exception to the AI agent rules
- Never: embedded credentials, broad permissions, untrusted `curl | bash`, an AI agent in a job
  that holds write tokens or `id-token: write`

## Reference

- Allowed action guidance: `references/approved-actions.md`

