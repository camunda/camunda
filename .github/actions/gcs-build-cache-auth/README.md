# GCS Build-Cache Auth Action

## Intro

Authenticates `gcloud` against a GCS bucket via Vault-fetched service account
credentials and Workload Identity Federation. Defaults to the run-scoped GCS
build-cache bucket (`camunda-monorepo-ci-artifacts`) used to share the Zeebe
distball and the locally-installed `m2` SNAPSHOT tarball across jobs (see issue
52693). Pass `secret-path` to authenticate against a different bucket's
service account instead (e.g. the load-test-results bucket).

It bundles the four steps every consumer would otherwise repeat verbatim:

1. Detect fork PRs (via [`is-fork`](../is-fork)) and skip Vault/WIF auth entirely
   when running on one, since secrets aren't available there.
2. Fetch the service account at `secret-path` from Vault (WIF provider +
   service account, no long-lived key) via
   [`vault-action-with-retry`](../vault-action-with-retry), up to three attempts.
3. Authenticate via `google-github-actions/auth` using Workload Identity Federation,
   up to three attempts. An attempt only counts as successful once its credentials
   file exists ([`check-credentials.sh`](check-credentials.sh)): the auth step can
   exit successfully without writing one, which would silently leave `gcloud` on
   the runner's own identity.
4. Install the gcloud CLI via `google-github-actions/setup-gcloud`.

After this action runs, the caller issues its own `gcloud storage` command
(`cp` upload/download, or `rm` cleanup) — the storage operation stays at the call
site so upload/download/delete intent is visible where it happens.

Call this action directly as its own job step, right alongside (not nested inside)
`setup-build` when the build stack is also needed. It is **not** wired into
`setup-build` itself: composite actions can't set `timeout-minutes` on their own
steps (only a workflow step calling a `uses:` action can), so this action must stay
a direct, top-level step in the workflow for its caller to bound a Vault/WIF hang
with `timeout-minutes` — see INC-6820, where a silent WIF hang inside a nested
call consumed an entire job's timeout budget before GitHub killed the job.
Always set `timeout-minutes` (e.g. `3`) on the call site.

## Prerequisites

- The repository must be checked out first (e.g. `actions/checkout`), since this
  action is referenced by local path.
- The calling job needs `permissions: id-token: write` so `google-github-actions/auth`
  can mint the OIDC token for WIF.
- The calling *step* should set `timeout-minutes` (e.g. `3`) so a Vault/WIF hang
  fails fast instead of silently consuming the job's whole timeout budget.

## Usage

### Inputs

|       Input        |                                                       Description                                                        | Required |                                Default                                |
|--------------------|--------------------------------------------------------------------------------------------------------------------------|----------|-----------------------------------------------------------------------|
| vault-addr         | Vault address (`secrets.VAULT_ADDR`)                                                                                     | true     |                                                                       |
| vault-role-id      | Deprecated Vault AppRole role id (`secrets.VAULT_ROLE_ID`)                                                               | false    |                                                                       |
| vault-secret-id    | Deprecated Vault AppRole secret id (`secrets.VAULT_SECRET_ID`)                                                           | false    |                                                                       |
| vault-jwt-role     | Vault JWT role (`secrets.VAULT_JWT_ROLE`); when set, the action logs in via JWT/OIDC and the job needs `id-token: write` | false    |                                                                       |
| vault-jwt-path     | Vault JWT auth backend path (`secrets.VAULT_JWT_PATH`)                                                                   | false    |                                                                       |
| vault-jwt-audience | GitHub OIDC audience for the Vault JWT login (`secrets.VAULT_JWT_AUDIENCE`)                                              | false    |                                                                       |
| secret-path        | Vault path to the SERVICE_ACCOUNT/WORKLOAD_IDENTITY_PROVIDER pair                                                        | false    | `secret/data/products/camunda/ci/build-cache/monorepo-build-cache-sa` |

### Outputs

None. Authentication state is applied to the runner environment; downstream
`gcloud` / `gcloud storage` steps in the same job pick it up automatically.

## Example

```yaml
jobs:
  consume-distball:
    permissions:
      contents: read
      id-token: write  # required for WIF auth and the Vault JWT login
    steps:
      - uses: actions/checkout@v6
      - name: Authenticate to GCS build-cache
        timeout-minutes: 3  # fail fast on a Vault/WIF hang -- see INC-6820
        uses: ./.github/actions/gcs-build-cache-auth
        with:
          vault-addr: ${{ secrets.VAULT_ADDR }}
          vault-jwt-role: ${{ secrets.VAULT_JWT_ROLE }}
          vault-jwt-path: ${{ secrets.VAULT_JWT_PATH }}
          vault-jwt-audience: ${{ secrets.VAULT_JWT_AUDIENCE }}
      - name: Download distball from GCS
        shell: bash
        run: |
          set -euo pipefail
          gcloud storage cp \
            "gs://${GCS_BUILD_CACHE_BUCKET}/${GITHUB_RUN_ID}/m2-installed.tar" \
            "${RUNNER_TEMP}/m2-installed.tar"
```

Non-default bucket, via `secret-path`:

```yaml
- name: Authenticate to GCS load-test-results
  timeout-minutes: 3
  uses: ./.github/actions/gcs-build-cache-auth
  with:
    vault-addr: ${{ secrets.VAULT_ADDR }}
    vault-jwt-role: ${{ secrets.VAULT_JWT_ROLE }}
    vault-jwt-path: ${{ secrets.VAULT_JWT_PATH }}
    vault-jwt-audience: ${{ secrets.VAULT_JWT_AUDIENCE }}
    secret-path: secret/data/products/camunda/ci/load-test-results/load-test-results-sa
```

