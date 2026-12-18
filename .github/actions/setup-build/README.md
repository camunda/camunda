# Setup Build Action

## Intro

Sets up the standard stack needed to build, install, and run monorepo projects, so
individual jobs don't repeat the same bootstrap. In one step it:

- detects fork PRs (via [`is-fork`](../is-fork)) and disables all credential-dependent
  features when secrets aren't available;
- imports only the credentials for enabled features in one Vault step, including
  `GRADLE_ENCRYPTION_KEY` when `build-tool` is `gradle`. With no credential-dependent
  features enabled, it skips the Vault login;
- installs the JDK (`actions/setup-java`);
- registers the Maven problem matcher and configures the Maven cache
  (via [`setup-maven-cache`](../setup-maven-cache));
- when `build-tool` is `gradle`, sets up Gradle (`gradle/actions/setup-gradle`) instead of the
  Maven cache; uses `GRADLE_ENCRYPTION_KEY` to persist the Gradle configuration cache. Fork PRs
  run without configuration-cache persistence. Only pushes to `main` and `stable/*` write the
  Gradle cache; other runs read it;
- merges Camunda Nexus + Google Central mirrors with any extra mirrors/servers and
  writes `settings.xml`;
- optionally adds the Artifactory publish server (`artifactory-publish`) for jobs that deploy;
- optionally sets the build time zone;
- optionally logs into DockerHub, Harbor, and Minimus.

All credential features are **automatically disabled for fork PRs**, since Vault
secrets can't be retrieved there.

GCS build-cache auth (WIF) is a separate, self-contained action —
[`gcs-build-cache-auth`](../gcs-build-cache-auth) — called directly by the job
rather than nested inside this one, so its own `timeout-minutes` can bound a
Vault/WIF hang (see that action's README).

## Prerequisites

- The repository must be checked out first (e.g. `actions/checkout`), since this
  action and its nested actions are referenced by local path.
- To use any Vault-backed feature (Nexus mirror, DockerHub/Harbor/Minimus login, Gradle
  configuration-cache persistence), pass `vault-address` / `vault-jwt-role` / `vault-jwt-path` /
  `vault-jwt-audience` and grant the job `id-token: write`.
- Before running CI with `build-tool: gradle` on a non-fork, provision `GRADLE_ENCRYPTION_KEY`
  at `secret/data/products/camunda/ci/github-actions` as a base64-encoded 128-bit AES key
  (`openssl rand -base64 16`). The import fails if the key is missing.

## Usage

### Inputs

|               Input               |                                 Description                                 | Required |  Default  |
|-----------------------------------|-----------------------------------------------------------------------------|----------|-----------|
| camunda-nexus                     | Use Camunda Nexus as a read-only Maven mirror (disabled for fork PRs)       | false    | `"true"`  |
| artifactory-publish               | Add the `camunda-nexus` publish server; deploy/release jobs only (no forks) | false    | `"false"` |
| dockerhub                         | Log into DockerHub with a CI account (disabled for fork PRs)                | false    | `"false"` |
| dockerhub-readonly                | Log into DockerHub with a read-only account to avoid rate limits            | false    | `"false"` |
| harbor                            | Log into Harbor with a Harbor robot account (disabled for fork PRs)         | false    | `"false"` |
| minimus                           | Log into Minimus with a CI account (disabled for fork PRs)                  | false    | `"false"` |
| java-distribution                 | Java distribution to install                                                | false    | `temurin` |
| java-version                      | JDK version to install                                                      | false    | `"21"`    |
| build-tool                        | `maven` or `gradle`; `gradle` sets up Gradle and skips the Maven cache      | false    | `maven`   |
| maven-cache-key-modifier          | Modifier for the Maven cache key                                            | false    | `shared`  |
| maven-cache-download-timeout-mins | Minutes the Maven cache restore may spend on one segment before aborting    | false    | `"3"`     |
| maven-mirrors                     | JSON list of extra Maven mirrors (merged with Nexus, extras win)            | false    | `'[]'`    |
| maven-servers                     | JSON list of extra Maven servers (merged with Nexus, extras win)            | false    | `'[]'`    |
| time-zone                         | TZ identifier for the build env, e.g. `Europe/Berlin` (Linux only)          | false    |           |
| vault-address                     | Vault URL to retrieve secrets from                                          | false    |           |
| vault-jwt-role                    | Vault JWT role (`secrets.VAULT_JWT_ROLE`); the job needs `id-token: write`  | false    |           |
| vault-jwt-path                    | Vault JWT auth backend path (`secrets.VAULT_JWT_PATH`)                      | false    |           |
| vault-jwt-audience                | GitHub OIDC audience for the Vault JWT login (`secrets.VAULT_JWT_AUDIENCE`) | false    |           |

### Outputs

None.

## Notes

- The Nexus mirror uses the monorepo's read-only account (`secret/data/products/camunda/ci/nexus`).
  With `vault-jwt-role: smx-gha-c8run`, it uses the C8Run account
  (`secret/data/products/smx/ci/nexus-c8run`) instead. The C8Run distribution build does not
  enable registry logins.
- The project's deploy repositories (`distributionManagement`, from `camunda-release-parent`)
  use the id `camunda-nexus`, and Maven picks server credentials by id. The Nexus mirror and
  its server therefore use the id `nexus-mirror`, and this action only adds
  a `camunda-nexus` server when `artifactory-publish: true` is set, holding the monorepo's
  scoped Artifactory token (`secret/data/products/camunda/ci/artifactory`). Without it, a
  deploy from a job set up by this action fails for lack of credentials. Mirrors only affect
  dependency resolution, never deploys.
  An extra mirror or server passed with the id `nexus-mirror` or `camunda-nexus` is merged
  into these entries, its values winning.
- `dockerhub` and `dockerhub-readonly` are mutually exclusive — enabling both fails
  the action.
- The Vault path for the DockerHub account is inferred from the calling workflow's
  file name (`operate-*`, `optimize-*`, `zeebe-*`), defaulting to
  `camunda`.
- `maven-cache-download-timeout-mins` bounds how long a degraded GHA cache backend can
  stall the restore. `actions/cache` aborts the download with a warning rather than a
  failure and hands the job a cold Maven repository, so an unbounded stall surfaces as a
  job timeout during the build instead of as a cache error (INC-7899). Raise it only for
  a job whose cache is legitimately large enough to need more than the default.

## Example

```yaml
jobs:
  build:
    permissions:
      contents: read
      id-token: write # Vault JWT login
    steps:
      - uses: actions/checkout@v6
      - uses: ./.github/actions/setup-build
        with:
          dockerhub-readonly: true
          maven-cache-key-modifier: build-shared
          vault-address: ${{ secrets.VAULT_ADDR }}
          vault-jwt-role: ${{ secrets.VAULT_JWT_ROLE }}
          vault-jwt-path: ${{ secrets.VAULT_JWT_PATH }}
          vault-jwt-audience: ${{ secrets.VAULT_JWT_AUDIENCE }}
```

To also share the run-scoped distball / m2 tarball via the GCS build-cache, call
[`gcs-build-cache-auth`](../gcs-build-cache-auth) directly alongside this action —
see its README.
