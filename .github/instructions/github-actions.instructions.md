---
applyTo: ".github/workflows/**,.github/actions/**"
---

# GitHub Actions Workflow Guidelines

## Pin actions to commit SHAs

- Pin every `uses:` ref to a full 40-character commit SHA, with the full version as a comment:
  `actions/checkout@<sha> # v4.4.0`. Not `@v4`, and not `# v4`. Renovate
  (`helpers:pinGitHubActionDigests`) keeps the SHA and the comment current.
- This also applies to `actions/*`, `github/*` and `camunda/*`. `.github/zizmor.yml` still
  accepts tags for these owners, but the org setting "require full-length commit SHA" will block
  them.
- Pin to the commit that the tag points to now: `gh api repos/<owner>/<repo>/commits/<tag> --jq .sha`.
  Do not change the version. Prefer signed commits (`.commit.verification.verified`); if the
  commit is not signed, tell the engineer.
- Do not add an action that has no version tag (for example `@main`). Ask the engineer first.

## Exceptions

- Local refs (`uses: ./...`) need no pin.
- Same-repo reusable workflows (`camunda/camunda/.github/workflows/*@main` or `@stable/*`) follow
  the branch. Never pin them to a SHA.
- `camunda/infra-global-github-actions/*` sub-actions use `@<sha> # <family>-X.Y.Z`, so Renovate
  can track them.

## Workflows that run an AI agent

- Before adding or changing a job that runs an AI agent (Claude Code, Copilot CLI, gh-aw or
  similar), read and follow "Workflows that Run an AI Agent" in
  `.agents/skills/ci-security-compliance/SKILL.md`.

## Checks

- Run `actionlint` on changed workflows first.
- The `check-action-pins` job runs zizmor on the workflow and action files a PR adds or changes.
  Run it locally with `zizmor --config .github/zizmor.yml <files>`.
- On stable branches, keep the pins when you backport. Renovate does not update GitHub Actions
  on every stable branch.
