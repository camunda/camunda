# Monorepo Release

This document will become a knowledge base around the [C8 monorepo](https://github.com/camunda/camunda) release process and help Camundi to maintain the process. It primarily focuses on the release process of Zeebe and the C8 webapps after they included with the monorepo merger (Camunda 8.6+).

## Manual: release a monorepo patch yourself (ad-hoc)

Use this when your team must release a monorepo **patch** and nobody from Engineering Operations is available to help. Teams outside Engineering Operations only do **ad-hoc patch** releases. Alphas and minors stay with the monorepo release manager (MRM).

### Rules

1. **Start the release train first, then the monorepo.** Always. The train posts the exact monorepo and Identity Management versions to use in its Slack thread. See [Release train manual](https://team-eng-ops.int.camunda.com/release-train/ad-hoc-patch-releases#manual-start-an-ad-hoc-patch-train-yourself).
2. **One train per minor line.** Before you start, check that no train runs for the same minor (for example `8.9`) in [#top-c8-release-train](https://camunda.slack.com/archives/C03NFMH4KC6). If one runs, wait until it finishes. Different minors can run in parallel.
3. **Do not release the monorepo without a train**, except in extreme cases. The only reason is that a user needs a Docker image or a Maven package now. If the fix also needs SaaS or the Helm chart, you need the train anyway. Releasing first and attaching a train later is an unusual flow with a high risk of errors: assess it before you do it.

### Before you start

- [ ] Your name is in the **Release Manager** list of the start form. If not, open a PR to [camunda/team-eng-ops](https://github.com/camunda/team-eng-ops) that adds you to both files below. The name in the form must match your row in the DMN, because the follow-up tasks go to that email. A merge to `main` deploys the change automatically.
  - `monorepo-release/src/main/resources/release/forms/collect_release_data.form` (the **Release Manager** list)
  - `monorepo-release/src/main/resources/release/get_slack_id.dmn` (your Slack ID and email)
- [ ] The fix is merged to `stable/<minor>`, and CI on that branch is green.

### How to start

**With a train (normal case).** Follow the train's thread in #top-c8-release-train. When the train reaches the monorepo step, it posts a message like this:

> :rocket: Start camunda-release with:
> • `release_version`: `8.10.16`
> • `identity_release_version`: `8.10.9`
> _Suggested from the latest published monorepo version `8.10.15`._

Click **Start camunda-release** and fill in the form with these values.

**Without a train (extreme case only).** Find the versions yourself:

1. Open [`release-history/prod`](https://github.com/camunda/team-eng-ops/tree/main/release-history/prod) and the file of your minor (for example `8.10.json`).
2. Find the latest entry (the highest patch).
3. `release_version`: the `orchestration_cluster` version + 1 (for example `8.10.15` → `8.10.16`).
4. `identity_release_version`: the `identity_management` version of the same entry.
5. Open the [`camunda-release` start form](https://bru-2.api.camunda.io/a5d45cd5-3aad-48a4-9fe1-2d25d8e0b5a6/tasklist/processes?search=camunda-release) ("Zeebe release") in Tasklist.

### Start form

| Field | Value | Note |
|---|---|---|
| Release version | `8.x.y` | From the train message, or from the release history (see above). |
| Identity release version | `8.x.z` | From the train message, or from the release history. 8.11+: leave empty to keep the version on the release branch. |
| The release is | Patch | |
| Is it ad-hoc release? | **Yes** | Always yes for this flow. |
| Custom ad-hoc delay (minutes) | `1` to start now | The process posts a notice and waits before it starts. If you leave it empty, it waits 120 minutes. |
| Skip Release Candidate generation and QA process | Yes (default) | RCs are for alphas, not for ad-hoc patches. |
| Confirm release to the release train before post-release steps | Yes (default) | The train can continue before the merge-back and benchmark steps finish. |
| Release Date / Code Freeze Date | Now | Not used for patches. |
| Release Manager | You | |
| **Dry run** | ⚠️ **UNTICK IT for a real release** | **The default is `true`.** If you leave it ticked, nothing is released, but the process still creates a `dryrun-release-*` branch, commits and a Maven Central upload that can need clean-up. |

### After the release

1. Do the user tasks of the monorepo process. Tasklist assigns them to you, because you are the **Release Manager** in the start form. Examples are the Maven Central fallback, the merge-back and the benchmark update. If you are stuck, ask in [#top-monorepo-release](https://camunda.slack.com/archives/C06UWQNCU7M).
2. **Confirm the release to the train.** The train form is not assigned to anyone, so you must open it from Slack. In the train's thread, find the message "@monorepo-release-manager please perform **Mono Repo** release and confirm successful release afterwards via this form". Open the form, enter your version and submit.
3. **Watch the threads.** The train and the monorepo process ping `@monorepo-release-manager`, not you. You are probably not in that group, so Slack does not notify you. Keep an eye on the threads in #top-c8-release-train and #top-monorepo-release.

**Released without a train (extreme case)?** On the next business day, start a train for that line. In **What is included in this ad-hoc release?**, untick **Monorepo**. The train then uses the latest published monorepo version, which is yours. If **Monorepo** stays ticked, ignore the suggested version, and enter your version in the **Perform Mono-Repo Release** form. See the [release train manual](https://team-eng-ops.int.camunda.com/release-train/ad-hoc-patch-releases#manual-start-an-ad-hoc-patch-train-yourself).

### The Maven Central step failed

A known cause is that Camunda reached its monthly Maven Central publishing quota. If you can, investigate with the internal [Maven Central publishing limits](https://team-eng-ops.int.camunda.com/maven-central-limits) playbook. If you cannot, open a `C8 Release incident` and make Engineering Operations the incident lead.

## Scope & Goal

The goal of the C8 monorepo release process is to produce artifacts for patch, alpha and minor version releases of Camunda 8 components like Zeebe and (on 8.6+) most C8 webapps for SaaS and Self-Managed usage in a timely fashion. This includes [the ZPT (zeebe-process-test) project](https://github.com/camunda/zeebe-process-test) for 8.7-8.9.  Optimize is released separately for 8.7.

It also involves automated and manual QA activities on release candidate builds to ensure bug-free artifacts on the final artifacts, e.g. certain benchmarks for Zeebe and interactive tests for C8 webapps.

Required inputs:

* version of [camunda-cloud/identity](https://github.com/camunda-cloud/identity) to use for any given C8 monorepo release
* whether a release candidate build and manual QA is necessary for patch releases
* whether to confirm the release to the C8 Release Train before the post-release steps (patch releases only, see [Confirming the release to the train early](#confirming-the-release-to-the-train-early-patch-releases))

Produced artifacts include Maven artifacts on Maven Central, Docker images on DockerHub, GitHub releases with release notes and announcements.

There must not be 2 concurrent releases ongoing with the same major and minor version (e.g. no 8.99.1 and 8.99.2 patch releases at the same time).

_Caveat: Many places still refer to this process as “Zeebe release process” although with 8.6+ it is the monorepo release process also involving other components like C8 webapps._

Not in scope of this process are [SNAPSHOT releases](../ci.md#available-snapshot-artifacts).

### Release Types

* [Minor](https://lamppost.camunda-it.rocks/handbook/#1392a98e/product-releases) (version format is 8.x.0):
  * includes new features, for production use
  * usually released every 6 months
  * supported for certain time with new patch releases after the minor release
  * code freeze before the release, to allow QA on a release candidate build
  * source branch is `stable/${minor_version}`
* [Alpha](https://lamppost.camunda-it.rocks/handbook/#23f4cddf/alpha-releases) (version format 8.x.0-alphaN)
  * includes new features to get early customer feedback, not for production use
  * usually released every 1 month
  * code freeze before the release, to allow QA on a release candidate build
  * source branch is `main`
* Patch (version format 8.x.y):
  * includes security updates and bug fixes, for production use
  * usually released every 1 month (or on demand, e.g. if critical CVE needs to be fixed sooner)
  * no code freeze and no release candidate build
  * source branch is `stable/${minor_version}`

See [this self-updating release timeline page](pathname:///release-timeline/).

### Release Dependencies

_Caveat: While Optimize is part of the C8 monorepo, it has its own release process separate from the C8 monorepo release process (covers Operate, Zeebe, Tasklist on applicable stable lines, and the consolidated Camunda application)._

Component releases that the C8 monorepo releases depend on:

* [camunda-cloud/identity](https://github.com/camunda-cloud/identity)

Components that depend on the C8 monorepo releases:

* C8 SaaS
* [Helm Chart](https://github.com/camunda/camunda-platform-helm)
* C8 Optimize

### Artifacts

* [Maven Central](https://central.sonatype.com/search?q=camunda&sort=published)
* DockerHub:
  * [Optimize](https://hub.docker.com/r/camunda/optimize/)
  * [Camunda](https://hub.docker.com/r/camunda/camunda/) (future "Single Application" Docker image)
* [GitHub releases](https://github.com/camunda/camunda/releases)
* SBOM information on FOSSA

## Implementation

The C8 monorepo release process is implemented using [BPMN](https://en.wikipedia.org/wiki/BPMN) models orchestrated by Camunda 8 SaaS, GitHub Action workflows and manual tasks (called "User tasks"). The GitHub Action workflows listen on [webhook events](https://docs.github.com/en/actions/writing-workflows/choosing-when-your-workflow-runs/events-that-trigger-workflows#repository_dispatch) via the `repository_dispatch` mechanism. Those events are generated by C8 via the GitHub API.

### BPMN models

The BPMN models are developed, versioned and tested in [this (internal) repository](https://github.com/camunda/zeebe-engineering-processes/tree/main?tab=readme-ov-file#release-process). BPMN models for noteworthy processes are:

* [Camunda Patch Release](https://github.com/camunda/zeebe-engineering-processes/blob/main/src/main/resources/release/patch_release.bpmn): is run for performing patch releases for versions 8.6+. Gathers the required inputs from the [release manager](#dris) and then starts “Camunda Release” process
* [Camunda Release](https://github.com/camunda/zeebe-engineering-processes/blob/main/src/main/resources/release/camunda_release.bpmn): Implements a unified release process for all release type since version 8.6:
  - is started by the [release manager](#dris) with all the required inputs.
  - for non-patch releases waits for code freeze time.
  - performs the release process including artifact generation, uploads and QA, for a specific version

_Caveat: Some places still refer to those BPMN models as “Zeebe Release” although with 8.6+ the processes are responsible for multiple components including Zeebe and C8 webapps._

Resources:

* [Free BPMN course](https://academy.camunda.com/page/bpmn) on Camunda Academy
* (Internal) [Recording on the release process implementation](https://camunda.slack.com/archives/C06UWQNCU7M/p1739978722627379)

### Runtime

Those BPMN models are [tested and deployed from `main` via GitHub Actions](https://github.com/camunda/zeebe-engineering-processes/actions) into an (internal) [Camunda 8 SaaS cluster](https://console.camunda.io/org/9061128c-7381-4caa-abbe-e97057e0e1eb/cluster/a5d45cd5-3aad-48a4-9fe1-2d25d8e0b5a6). Resources:

* [Camunda Release process in Operate](https://bru-2.operate.camunda.io/a5d45cd5-3aad-48a4-9fe1-2d25d8e0b5a6/operate)
* [User tasks in Tasklist](https://bru-2.tasklist.camunda.io/a5d45cd5-3aad-48a4-9fe1-2d25d8e0b5a6/tasklist)

[Secrets are configured](https://console.camunda.io/org/9061128c-7381-4caa-abbe-e97057e0e1eb/cluster/a5d45cd5-3aad-48a4-9fe1-2d25d8e0b5a6/secrets) as part of the C8 SaaS cluster and available ones are for APIs of e.g. GitHub, Slack, Opsgenie, Testrail. Used C8 connectors:

* GitHub Webhook
* HTTP (for other APIs)
* Slack (mainly for notifications)

### GitHub Action workflows

Centerpiece for the `camunda/camunda` monorepo is a [reusable workflow](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-platform-release.yml) on `main` and each `stable/*` branch. This workflow handles the full release pipeline: building, scanning, publishing artifacts and Docker images, and notifying teams via Slack.

**🔧 How It's Triggered**

Releases are triggered in two ways:

1. For dry runs, by using `on: schedule` triggers defined in the workflow itself (no Slack noise here).
2. For real releases, by calling the GitHub Actions REST API directly with a `workflow_dispatch` request:

   ```bash
   curl -X POST https://api.github.com/repos/camunda/camunda/actions/workflows/camunda-platform-release.yml/dispatches \
     -H "Authorization: token $TOKEN" \
     -d '{"ref": "stable/8.7", "inputs": {"releaseVersion": "8.7.x", "nextDevelopmentVersion": "8.7.y-SNAPSHOT", ...}}'
   ```

📝 This replaces the older `dispatch-release-*` workflows, which have now been removed.

For [the ZPT (zeebe-process-test) project](https://github.com/camunda/zeebe-process-test) there is automation to create the release branch, build and upload the Maven artifacts, only merging a release branch is manual.

### Benchmark Tests

**:thinking:  What are the benchmarks**

* There’s a GKE Kubernetes cluster to run the benchmarks:
  * Cluster name: `camunda-benchmark-prod`
  * Maintained by the infra team
* This Kubernetes cluster has a monitoring stack installed (Prometheus, Grafana)
  * There's a [dashboard](https://dashboard.benchmark.camunda.cloud/d/zeebe-medic-benchmark/zeebe-medic-benchmarks?orgId=1&refresh=1m&from=now-24h&to=now&timezone=browser&var-DS_PROMETHEUS=prometheus&var-cluster=$__all&var-namespace=$__all&var-pod=$__all&var-partition=$__all) to observe the status of the benchmarks
* Every created benchmark has a dedicated namespace in the Kubernetes cluster (e.g. `c8-release-8-7-x`)
* There's a benchmark for every currently supported ([maintained](https://docs.camunda.io/docs/next/reference/announcements-release-notes/overview/#announcements--release-notes)) version + previously released alpha version.
* A benchmark is installed/upgraded by this [GHA workflow](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-load-test.yml)
  * Under the hood, it's running a `helm install --upgrade` command for a benchmark creation/update
  * installs a special [Helm chart](https://github.com/camunda/camunda-load-tests-helm) containing the load test applications
  * installs the standard Camunda 8 [Helm chart](https://github.com/camunda/camunda-platform-helm)

**:leaves: Benchmark flow**

* A benchmark is automatically created via GitHub Action call after a release candidate (RC) is triggered ([GHA workflow](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-load-test.yml))
  * Benchmark creation applies only to alpha, minor, and major releases.
  * Patches don't require a new benchmark creation. What is required is to re-use the same namespace + the recently released patch version, and update the the applicable benchmark with the newest patch version.
* If during the release, new commits are merged into the release branch (major, minor, alpha), the corresponding benchmark needs to be updated to run the code from latest commit of the release branch.
* At end end of the release process:
  * For the alpha/minor/major release, a benchmark for this version is to be updated to its latest image (i.e. no RC running in the benchmark)
    * E.g. if a version 8.8.0 is released, the benchmark should be running 8.8.0 not 8.8.0-RC1
    * Additionally, for alpha releases, previous alpha for the current version is to be removed
      * E.g. if 8.8.0-alpha6 is released, a benchmark for 8.8.0-alpha5 is be removed, for 8.8.0-alpha6 running
  * For the patch releases, a benchmark for this minor version is to be update to this version)
    * E.g. if a version 8.7.10 is released, the benchmark for 8.7 (`c8-release-8-7-x`) will be updated to use this version as a part of the 8.7.10 patch release.

**:file_folder: Example**

| Release Version | Benchmark Namespace in Kubernetes |                                                 Patch Release                                                 |                                                                                                                       Alpha Release                                                                                                                       |
|-----------------|-----------------------------------|---------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 8.5.x           | c8-release-8-5-x                  | • Update benchmark to use newly released image version via GHA workflow<br />• Other benchmarks are untouched | (does not happen)                                                                                                                                                                                                                                         |
| 8.6.x           | c8-release-8-6-x                  | • Update benchmark to use newly released image version via GHA workflow<br />• Other benchmarks are untouched | (does not happen)                                                                                                                                                                                                                                         |
| 8.7.x           | c8-release-8-7-x                  | • Update benchmark to use newly released image version via GHA workflow<br />• Other benchmarks are untouched | (does not happen)                                                                                                                                                                                                                                         |
| 8.8.0-alphaN    | c8-release-8-8-0-alphaN           | (does not happen)                                                                                             | • `c8-release-8.8.0-alphaN` and `c8-release-8.8.0-alpha(N+1)` benchmarks coexist during the release of `c8-release-8.8.0-alpha(N+1)`<br />• after `8.8.0-alpha(N+1)` release → `c8-release-8-8-0-alphaN` is deleted<br />• Other benchmarks are untouched |

More details on how benchmark tests work can be found in our [reliability testing documentation](https://github.com/camunda/camunda/blob/main/docs/testing/reliability-testing.md).

**👨‍🔧 Release Manager Ownership for Benchmark Issues**

Owner during releases: The zeebe-release-manager owns benchmark/load-test issues for the release (for as long as this role exists).

When a release benchmark fails, the release manager (RM) must:
- Include: failing CI job link, version/RC + release line, and Grafana dashboard link.
- If it's deploy/infra/Helm/cluster health, ping Reliability/Testing (and reference medics).
- If it's an application-level regression, escalate to the owning product team (usually Core Features first), CC Reliability/Testing if infra may be involved.
- Make sure medics are aware, since they watch daily/weekly/release load tests until alerts are in place.

### Camunda 8 Testing Clusters

Camunda 8 testing clusters provide isolated environments for validating release builds, executing targeted test flows, and verifying features and bug fixes across all core components. The cluster creation and management processes can be manual or automated depending on the test type and the stage of the monorepo release process.

:satellite: **Cluster Usage Scenarios**

* Component Coverage: Identity, Operate, Optimize, and Tasklist.
* Pre-release Validation: Isolate new release builds before broad deployment and confirm fixes or features behave as expected.
* Test Isolation: Support E2E, chaos, benchmark, reliability, andload test types.

:steam_locomotive: **Monorepo Release Process Mapping**

**Manual Clusters**

* Clusters are provisioned manually for manual testing flows. They are used to enable Webapp testing across the four main apps (Identity, Operate, Optimize, and Tasklist).
* Manual creation is carried out by QA engineers via UI - soon to be automated by [CAMUNDA-32765](https://github.com/camunda/camunda/issues/32765).
  * The process follows qa_manual_create_cluster.md.
* For each Release Candidate, a new manual test cluster generation is created with the current RC version.

**Automated Clusters**

* Automated flows use GitHub workflows like: [zeebe-qa-testbench.yaml](https://github.com/camunda/camunda/blob/main/.github/workflows/zeebe-qa-testbench.yaml) and [zeebe-testbench.yaml](https://github.com/camunda/camunda/blob/main/.github/workflows/zeebe-testbench.yaml) to orchestrate the creation of clusters for benchmark, reliability, E2E, and chaos tests.
* The clusters for automated tests are created for every Release Candidate, mirroring the manual flow but managed programmatically.
* Additional details about test setup can be found in our [reliability testing documentation](https://github.com/camunda/camunda/blob/main/docs/testing/reliability-testing.md).

:busts_in_silhouette: **Ownership and Terminology**

* Manual Test Clusters and Manual Tests: Owned by QA engineers.
* Automated Test Clusters and Automated Tests: Development & Maintainability owned by the Zeebe team, Release monitoring owned by Monorepo Release Manager, orchestrated via GitHub Actions.
* Post-release QA: Historically managed by the Monorepo Release Manager.
* Terminology Note: The label “QA” is a catch-all for testing steps in the release process, not a strict indicator of team ownership. Consider replacing “QA” with more precise terms such as “Test Validation” or “Release Testing” for documentation clarity. ([CAMUNDA-35223](https://github.com/camunda/camunda/issues/35223))

### Best Practices

For BPMN User Tasks:

* [**Assign on creation** automatically](https://docs.camunda.io/docs/components/modeler/bpmn/user-tasks/#assignments) to the correct person for better UX and ownership

For BPMN activities using REST connector:

* Configure **retries** with appropriate interval for idempotent requests, to workaround network problems/short service interruption
  * e.g. use 3 retries with 10 seconds interval on `GET` requests
* HTTP **error handling** of the remote API via [escalation events](https://docs.camunda.io/docs/components/modeler/bpmn/escalation-events/)
  * Also consider using retries for transient errors
  * e.g. send a notification via Slack in #top-monorepo-release
* Use **authentication** to avoid API ratelimits of [GitHub](https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api) and [DockerHub](https://docs.docker.com/docker-hub/usage/) for increased reliability

Calling and integrating with GitHub Actions workflows:

* Use [C8 REST connector](https://docs.camunda.io/docs/components/connectors/protocol/rest/) to [call GitHub REST API to dispatch workflows](https://docs.github.com/en/rest/actions/workflows?apiVersion=2022-11-28#create-a-workflow-dispatch-event)
* Use GHA `workflow_dispatch` inputs to give custom data as parameters like release branch names or versions
* Avoid release managers polling for GHA workflow completion either by:
  * Create 2nd BPMN activity that queries completion in a loop and makes the process wait for GHA
  * Send a Slack notification from GHA workflow in #top-monorepo-release to notify the release manager

Scheduling releases:

* When releases are in a rush (e.g. several patch releases in a row), aim to start the release builds in the
**morning, UTC** (roughly 06:00–09:00 UTC). GitHub experiences fewer outages during that time, which reduces the chance of failed or retried release workflows.

## Change Management & Testing

Changes to the release process are done in these steps:

* Implementation:
  * Check out [this (internal) repository](https://github.com/camunda/zeebe-engineering-processes/tree/main?tab=readme-ov-file#release-process) locally
  * Use the [Desktop Modeler](https://camunda.com/download/modeler/) locally to modify the BPMN models
  * Adjust/extend the Java/Kotlin unit tests covering the relevant BPMN models
  * Create a Pull Request against `main` including screenshots + description to explain the change
* Testing:
  * If testable in isolation/with dry run: demonstrate that change works
  * If not testable with dry run: wait for next release
* Review:
  * Get a peer review from a Engineering Operations team member or C8 engineer familiar with the process
* Rollout:
  * Merge the Pull Request
  * If necessary, migrate currently running process instances in [Operate](#runtime) to new version of the process

## Issue Tracking

All problems, bugs and feature requests regarding the C8 release process are tracked using [GitHub Issues](https://github.com/camunda/camunda/issues).

For visibility and prioritization there is the (internal) [Monorepo Release project board](https://github.com/orgs/camunda/projects/115/views/4) that tracks high-level issues.

For CI-related issues in the release process, also see our [CI & Automation documentation](../ci.md#issue-tracking).

## DRIs

### Release Manager

There is one DRI called the “monorepo release manager” who oversees all running and newly launched release process instances end-to-end and is responsible for successfully finishing the releases (8.6+) according to their timelines. This DRI rotates every month (Slack groups etc. are manually updated) at the start of the month. Handover notes are [documented in tabs here](https://docs.google.com/document/d/1PYOMGEW5vcIhgDBY_BIe62s4sE26C2EbDqjgSM30URE/edit?tab=t.7bl3xug6y4a3).

Some tasks during the release process are also taking care of other DRIs. The release manager can also rely on help from medics.

The release manager is currently selected manually for each release.

The acting subject for release-process tasks and checklist items is the Monorepo Release Manager currently on shift when the step becomes due. For minor releases that span multiple monthly rotations, responsibility is handed over as part of the regular shift change together with the current checklist state and any open follow-up items.

The checklist itself is maintained collectively. Every MRM is expected to update it when a gap, obsolete step, or missing safeguard is discovered during their shift so the next handover starts from the latest known process.

_Caveat: Some places still refer to this as “Zeebe release manager” although with 8.6+ the release manager is responsible for multiple components including Zeebe and C8 webapps._

### Others

QA Release Manager: can help with questions around steps the QA team performs.

_Caveat: Not all steps with "QA" in the name mean that the QA team is actually involved, so check twice_

Zeebe Medic: can help with Zeebe-specific questions and tasks.

Core Features Medic: can help with questions and tasks related to Operate, Tasklist, and other core features. It also owns Camunda Process Test (CPT, formerly Zeebe Process Test / ZPT) incidents and release issues. Call the Core Features Medic when any of these or similar issues arise:

- CPT/ZPT CI workflows fail after a Zeebe version bump (patch or minor).
- The CPT/ZPT release or `deploy-artifact` job fails with a compilation error.
- CPT/ZPT Maven Central publishing is blocked by missing metadata.
- A CPT/ZPT PR needs review to unblock an RC or release step.
- The CPT/ZPT merge-back PR after a release has failing CI due to API incompatibility.

Reliability/Testing Medic: can help with questions and tasks related to reliability and load testing.

## Backporting Guidelines

We want the release process for all supported versions 8.6+ to be as similar as possible, to reduce maintenance effort, surprises and mental load. Improvements and fixes to the release process should always apply to all supported versions, if possible.

For CI-related changes, refer to our [CI & Automation documentation](../ci.md) and the [backporting guidelines](../ci.md#backporting-guidelines).

import PersistentTaskListEnabler from '@site/src/components/PersistentTaskListEnabler';

## Minor Release Considerations

Use the following checklist as the operational source of truth for every minor release. Sections are ordered by execution — work top to bottom.

Ownership model:

- The checklist is owned collectively by the MRMs and evolves through updates from each shift.
- The acting subject for each checklist item is the MRM on shift when that item becomes relevant, not necessarily the MRM who started preparing the minor.
- The MRM who cuts `stable/<minor>` is the one driving the release of the first version that ships from it (the upcoming minor — its last alpha, RC, then final). The cut and the release it feeds belong to the same owner; if a rotation falls between, hand both over together so one person carries them.
- Open checklist items and context should be explicitly handed over at monthly MRM rotation.

### Minor Release Readiness Checklist

<PersistentTaskListEnabler
  storageKey="minor-release-readiness-checklist"
  version="4"
  startHeadingId="minor-release-readiness-checklist"
  endHeadingId="minor-release-references"
/>

#### 0. Prerequisites — dates and ownership

- [ ] Confirm the minor release, feature freeze, and code freeze dates from the [C8 Release Train](https://lamppost.camunda-it.rocks/handbook/#73405cf7/c8-release-train) handbook — **not just `timeline.json`**. They can legitimately disagree: the Monorepo Release and the full-platform Release are different milestones, ~1 week apart. See [Feature Freeze vs Code Freeze](#feature-freeze-vs-code-freeze-minor-releases).
- [ ] Confirm the MRM is available for feature freeze week, the cut / code freeze, and the final RC window. Check for holidays in those weeks — if any, align stakeholders on adjusted ETAs and document it.
- [ ] Confirm the acting MRM (whoever pushes the branch) is in the `monorepo-release-manager` GitHub team — the bypass actor for creating `stable/**/*` under the `no-persistent-branch-creations-deletions` ruleset. Without it the `git push` is rejected.

> **Tip:** Default release ETAs to **12:00 Central European time** unless another time is agreed.

#### 1. Feature freeze / last alpha

- [ ] Before the last alpha, send the feature-freeze comms ([template](#feature-freeze-vs-code-freeze-minor-releases)); state that only bug fixes and stabilization follow.
- [ ] [DEPRECATED for +8.10] Mirror the early-stable strategy in [zeebe-process-test](https://github.com/camunda/zeebe-process-test).

#### 2. Version-bump probe (ahead of the cut)

- [ ] In the weeks before the deadline, run the bump command `./mvnw release:update-versions -DdevelopmentVersion=8.(x+1).0-SNAPSHOT` against `main` and let Unified CI run on the result as a short-lived check (not a long-lived PR). Catches version-skip regressions early, with no time pressure.

#### 3. Merge the ruleset-protection PR (before the cut)

- [ ] Add `stable/<minor>` to the `unified-ci-merges-stable-branches` ruleset `include` list (one-line Terraform PR in `camunda/infra-core`). Rulesets match ref *patterns*, so merge it **before** the branch exists to close the unprotected-branch window.
- [ ] Add whoever pushes the branch to that ruleset's `bypass_actors` list, and **remove them after the cut** — a temporary grant, separate from the section 0 team membership. Missing it caused a `GH013` rejection on the 8.10 cut.

#### 4. Announce the cut

- [ ] Post to engineering channels: the cut is imminent, merge to `main` first and backport via label, and future branches source from `stable/<minor>` not `main`.

#### 5. Cut the branch + label

- [ ] The MRM cutting the branch must be the one who will drive the last alpha release before the minor. If a rotation falls before then, hand the cut and that release over together.
- [ ] Confirm the merge queue is empty (or acceptable) and record the exact `main` HEAD SHA — auditable, avoids cutting mid-drain.
- [ ] Cut `stable/<minor>` from `main` before the last alpha (early-stable strategy: branch all later alpha/RC/final branches from `stable/<minor>`, not `main`). Cut **before** the version bump merges, or the branch inherits the wrong `-SNAPSHOT`.
- [ ] Create the `backport stable/<minor>` label immediately, and announce the branch + backport procedure (label / `/backport`) in the engineering channels.
- [ ] [DEPRECATED for +8.10] Create `stable/<minor>` and the backport label in ZPT.

#### 6. Merge the version-bump PR (promptly)

- [ ] Open the real version-bump PR (`./mvnw release:update-versions -DdevelopmentVersion=8.(x+1).0-SNAPSHOT`) and merge it promptly — until it lands, `main` and `stable/<minor>` publish colliding SNAPSHOTs. Clear the likely blockers ahead: human review (a bot comment does not count) and the vulnerability gate's `502`-outage override label.
- [ ] [DEPRECATED for +8.10] Bump ZPT `main` to the next minor snapshot line.
- [ ] Confirm artifacts: `stable/<minor>` → `<minor>.0-SNAPSHOT`, `main` → `<next-minor>.0-SNAPSHOT` (or generic `SNAPSHOT`).
- [ ] Update upgrade/migration test config so the previous minor upgrades to the new line.

#### 7. Triage probe CI failures

- [ ] Resolve the failures surfaced by the probe (step 2) by the **2-day rule**: more than ~2 days before the cut, fix it; within ~2 days, `@Disabled` + a tracked follow-up/incident.

#### 8. Wire release workflows (branch must exist)

- [ ] Merge the dry-run and preview/smoke-test PRs (drafted earlier). Every job resolves `uses: ...@stable/<minor>` and checks out the branch, so they only pass once it exists. **Quote every version literal** — unquoted, `8.10` parses as `8.1`.
- [ ] ⚠️ **Preview-env smoke test:** wait until this minor is released and its smoke tests exist in `camunda/c8-cross-component-e2e-tests` before turning on its `deploy-<minor>` job in [`preview-env-smoke-test.yml`](../../../.github/workflows/preview-env-smoke-test.yml). Until then, keep the job set to run by hand only (its `if:` should match just its own version, not `all` or `""`). If you turn it on too early, the Monday run fails with `No tests found` and pages `monorepo-ci-medic`. See the [Preview Environment Smoke Test Failure runbook](../ci-runbooks.md#preview-environment-smoke-test-failure).
- [ ] Verify the release BPMN uses `stable/<minor>` as the source branch, and that the code freeze date and start date are correct when starting the minor instance.
- [ ] Confirm the scheduled `stable/<minor>` release dry-run is green before starting the minor.

#### 9. Optimize and Docker images

- [ ] Verify Optimize is included (`includeOptimize=true`, 8.9+ strategy) and that stable branches build/publish Optimize Docker images for `<minor>-SNAPSHOT` and release tags.

#### 10. Docs and SNAPSHOT artifacts

- [ ] Update the "Available SNAPSHOT Artifacts" section: bump `main`'s version reference and add the `stable/<minor>` bullet (no ordering dependency).
- [ ] Keep this file current for branch strategy, backport rules, and freeze definitions.

#### 11. SLO dashboard (manual GUI edit)

- [ ] Add `stable/<minor>` to the `var-branch` template variable's preselected list on the [SLO dashboard](https://dashboard.int.camunda.com/d/5cd87b35-/ci-health-c8-monorepo) and save. The branch is queryable automatically, but preselection is GUI-only — not managed as code, required every minor.

#### 12. Notify downstream teams

- [ ] Tell `@camunda/test-automation-team` the branch exists — they own the per-branch nightly QA workflows that need a new-minor equivalent.
- [ ] Kick off the Helm-chart-split / `SM-<next-minor>` chain early with the Helm team and `@camunda/test-automation-team`: `main` is now `<next-minor>.0-SNAPSHOT` and needs a chart split (unblocks the next `SM-<next-minor>` folder). This chain has taken ~3 weeks — the value is the lead time.
- [ ] Grep the repo for the previous minor's branch/version string and route hardcoded-branch workflow hits to their owners.

#### 13. Backports, RCs, and merge-backs (ongoing)

- [ ] After the cut, enforce the backport rule: fixes merged to `main` must be backported to `stable/<minor>` to ship in the minor. For critical fixes, backport to both `stable/<minor>` and the active release branch and trigger a new RC if needed. Track via labels/board.
- [ ] Simulate the merge-back to `stable/<minor>` early; the [Release Merge-back Conflict Check](#merge-back-divergence-handling) automates this in the release window — confirm it is green before the final merge-back.

#### 14. Watch-outs and sanity checks

- [ ] Verify no outdated temporary branch overrides remain from previous minors before starting the new minor instance.
- [ ] Verify preview/smoke-test workflows target `stable/<minor>` with existing `<minor>-SNAPSHOT` images.

#### 15. Post learnings and handover

- [ ] Write up process learnings and open follow-ups; hand over open checklist items and context at the monthly MRM rotation.

### Minor Release References

- [Release process documentation](./index.md)
- [C8 Release Train](https://lamppost.camunda-it.rocks/handbook/#73405cf7/c8-release-train)
- [Minor Release Feature Freeze](https://lamppost.camunda-it.rocks/handbook/#552a38af/minor-release-feature-freeze)
- [Issue #46249](https://github.com/camunda/camunda/issues/46249)
- [Issue #40009](https://github.com/camunda/camunda/issues/40009)
- [Issue #37374](https://github.com/camunda/camunda/issues/37374)
- [Issue #38074](https://github.com/camunda/camunda/issues/38074)

### Merge-back Divergence Handling

The **[Release Merge-back Conflict Check](https://github.com/camunda/camunda/blob/main/.github/workflows/release-mergeback-conflict-check.yml)** (`release-mergeback-conflict-check.yml`) is a read-only, scheduled early-warning for release→target merge-back conflicts. It never mutates a branch, opens a PR, or merges — it only surfaces what a human should look at before the final merge-back.

**What it does.** It checks every currently-active release branch: a `release-X.Y.Z` (including pre-branch alphas named `release-X.Y.Z-alphaN`) whose version is not yet tagged on its line, **or** that was tagged within the last 7 days and is not yet merged back into its target. The merge-back happens after the tag, and late backports plus the release version bump can add conflicts on release day, so the check keeps watching until the merge-back lands. Older, never-merged release branches stay quiet. For each branch it does the following:

1. **Resolve the target.** `stable/X.Y` if it exists, otherwise `main` (a pre-branch alpha of the next minor merges back to `main`).
2. **Detect** whether merging the release tip forward into the target would conflict (`git merge-tree`, read-only).
3. **Triage** each conflicting path into one bucket:
   - **version/build** (`pom.xml`, lockfiles) — mechanical version bumps. Silent; "theirs for versions" on merge-back.
    - **source — text drift** — no actionable missing commit was identified after patch-id and automation-noise filtering. Resolve at PR time; no mid-release action was identified.
    - **source / build change missing on target** (`missing_on: target`) — the FORWARD alarm: a non-noise commit is on the release branch but NOT on the target. A human confirms whether it must reach the target or is intentional release-only work.
    - **source missing on release** (`missing_on: release`) — the REVERSE fallback: when no forward commit is found, check whether a commit on the **target** (main/stable), but not the release, authored the lines that clash. This is the INC-6953 shape. It is deliberately scoped to the conflicting lines so unrelated target progress does not trigger it.
   - **needs review (cause not identified)** — merge-tree reported a real conflict, but the check could not name the commit behind it. Typical shapes: the target **deleted** lines the release still edits (modify/delete), or both sides **inserted** at the same spot (add/add). A commit may still explain it — for example, a target-only fix that added lines next to the release's — but the check does not attribute these. It is NOT a "missing commit" claim, but it is also NOT benign drift, so it is surfaced for the release manager to resolve at merge-back.
4. **Notify** the configured Slack channel **only** when the actionable bucket is non-empty. A clean or mechanical-only result is a quiet success. An in-flight release always conflicts on version bumps, so the gate is the actionable count, not the raw conflict.

The alert is not the full merge-back picture, and it says so in a closing note: it counts the conflicting paths it does not list (version bumps, text drift), and reminds that late backports and the release version bump can add conflicts after the run. Conflicts without a clear action are left to the release manager to resolve at merge-back.

Commit attribution is investigation guidance, not an exhaustive explanation. Once a path is actionable, inspect both branches: act now on a required missing change, record an intentional resolution for the final merge-back, or escalate to the owning team. No alert means the check found no textual conflict currently classified as needing human review; it does not prove the release is risk-free.

**A/B classification is a human judgment, not something the check computes.** Every residual alarm is one of two kinds, with opposite safe treatment:

- **(A) accidental drift** (a silently-failed backport, an independent Renovate bump) — the missing change should be forward-ported.
- **(B) intentional asymmetry** (a release-only workaround deliberately reverted on the target) — re-applying it onto the target would be **harmful**.

The check only strips mechanical noise (automation-author / patch-id filter) and surfaces the residual alarm. Deciding A vs B — and acting on it — is the release manager's call; see the escalation path below.

#### Escalation path

When an alert fires and the MRM cannot safely resolve the missing change:

1. **Open a high-severity incident** for the merge-back conflict.
2. **Assign the team(s) owning the conflicting files** (the alert includes CODEOWNERS-derived owners where available).
3. Confirmed **A** gap: forward-port the missing commit (cherry-pick / focused backport), then re-run the merge-back.
4. Confirmed **B** gap: take the target's side and **do not** re-apply the release-only change — record why in the merge-back PR.
5. **Semantic / CI-red** breakage: escalate to the owning medic (e.g. Core Features Medic for CPT/ZPT) rather than treating it as a textual conflict.

#### Running it manually

Dispatch the workflow with `workflow_dispatch`:

- Leave `release_ref`/`target_ref` empty to auto-discover active release branches, or set `release_ref` (e.g. `release-8.9.0`) to check one pair (the target is auto-derived).
- Set `dry_run: true` to render the alert into the run summary instead of posting to Slack — useful for previewing the exact message.

Scripts live in [`.github/scripts/mergeback/`](https://github.com/camunda/camunda/tree/main/.github/scripts/mergeback) (detector, triage, resolver, Slack renderer) with a `mergeback.bats` regression suite run in CI.

### Possible Issues When Cutting The Stable Branch

#### Zeebe update tests failing

- Symptom: `IllegalStateException: Snapshot is not compatible with current version: SkippedMinorVersion[from=8.8.0, to=8.10.0]`
- Context: recurring issue around the stable-branch cut and version-line switch. See Christian's note: "Hi folks, every 6 months the same question..."
- Known workaround: disable the affected tests with an explicit follow-up and re-enable them after the final minor release is published.

#### CPT integration tests failing

- Symptom: `Can't get Docker image: RemoteDockerImage(imageName=camunda/camunda:8.9-SNAPSHOT)`
- Context: this happened due to wrong test naming during the stable-branch transition. See Remco's note: `@monorepo-ci-medic Backports to stable/8.9...`
- Known workaround: there is no generic workaround beyond fixing the incorrect test name or image reference.

#### Stable branch push rejected with `GH013`

- Symptom: `git push -u origin stable/<minor>` fails with a `GH013` / ruleset-violation error.
- Context: the pusher is not in the `bypass_actors` list of the `unified-ci-merges-stable-branches` ruleset. This is **separate** from `monorepo-release-manager` team membership (which covers the `no-persistent-branch-creations-deletions` branch-creation ruleset). This exact rejection hit the 8.10 cut.
- Fix: add the pusher to that ruleset's bypass list before cutting, and remove them again afterward (see section 3).

### Feature Freeze vs Code Freeze (Minor Releases)

Terminology:

* **Release date**: (in scope of the Monorepo) The day on which final Monorepo artifacts should be tested and available for a release
* **Code freeze date**: The day on which the release branch will be forked from the base branch
* **Press release date**: (out of scope of the Monorepo) The day on which the whole C8 release train should be finished

For C8 monorepo minor releases, we enforce two distinct stages to ensure quality and predictable delivery:

**🔒 Feature Freeze (Minor Releases)**
- **Purpose**: Lock in the feature scope for the upcoming minor release
- **Timing**: Occurs with the **last alpha** before the minor release (e.g., for `8.9.0`, this would be `8.9.0-alpha5`), on the day of the code freeze of the last alpha
- **What Changes**:
  - ✅ All cross-component features targeted for the minor must be fully implemented, documented, and working end-to-end
  - ❌ No new features, scope extensions, or risky changes after this point
  - ✅ Bug fixes, stabilization work, and E2E testing continue
- **Notification Process**: Send calendar invite to engineering teams (Core Features, Orchestration, QA, DevOps/Release, and other relevant teams) with:
  - **Subject**: `Camunda repo (Zeebe/Operate/Tasklist/Identity/Optimize) Release Minor <version> - Feature Freeze`
  - **Body**:

    ```
    Hey all,

    This appointment marks the feature freeze for the camunda/camunda repository: <minor_version> (minor).
    <last_alpha_version> is the last alpha before the minor and defines the scope of what will ship in <minor_version>. Any new features or scope changes must be merged before this point to make it into the minor.

    After this date, we focus on bug fixing, stabilization, and end-to-end testing for <minor_version>. New features should target future alphas/minors instead.

    Overall release manager is <release_manager_name>

    Have a nice week!
    ```

**🚫 Code Freeze (Minor Releases)**
- **Purpose**: Minimize code changes to ensure release stability
- **Timing**: Three weeks before the press release (e.g., release branch creation and thus code freeze for `8.9.0` is on March 24th since press release is on April 14th)
- **What Changes**:
  - ✅ Only **critical** changes allowed (release blockers, severe regressions, security issues)
  - ❌ Non-critical changes deferred to future alphas or patch releases
- **Coordination**: Scheduled via dedicated calendar invite managed by respective teams

**📅 Important References**
- **Release Dates**: All upcoming alpha, minor, and feature freeze dates are maintained on the [C8 Release Train](https://lamppost.camunda-it.rocks/handbook/#73405cf7/c8-release-train) page
- **Detailed Policy**: See [Minor Release Feature Freeze](https://lamppost.camunda-it.rocks/handbook/#552a38af/minor-release-feature-freeze) for comprehensive guidelines

## End of life (EOL) teardown

A `stable/<minor>` branch on Extended Support (ESUP) reaches end of life (EOL) on the `end_of_life` date recorded in team-eng-ops [`esup/esup-minors.yml`](https://github.com/camunda/team-eng-ops/blob/main/esup/esup-minors.yml) ([how the date is picked](https://github.com/camunda/team-eng-ops/blob/main/esup/README.md#end-of-life)). The ESUP automation pings `@monorepo-release-manager` in `#top-monorepo-release` 14 days before that date and on it. The MRM on shift then works through this list by hand. With an AI agent, run the [`esup-eol-teardown`](https://github.com/camunda/team-eng-ops/blob/main/.claude/skills/esup-eol-teardown/SKILL.md) skill from an up-to-date team-eng-ops checkout: it follows this list and asks before every change.

The branch, its tags and its workflows are never deleted or renamed, so a branch can come back: [Reviving an EOL branch](https://github.com/camunda/company-handbook/blob/main/departments/products/engineering/processes-technical-processes-and-standards/standard-and-extended-support-periods/esup-playbook-for-engineers/index.md#reviving-an-eol-branch). Renovate stays off and the base-branch CI alert exclusion stays as it is.

- [ ] **0. Before you start.** Re-read the [ESUP Case Registry](https://github.com/camunda/company-handbook/blob/main/departments/products/engineering/processes-technical-processes-and-standards/standard-and-extended-support-periods/esup-case-registry/index.md) for a case confirmed or extended since the reminder. If there is one, stop and update `end_of_life` by PR instead. Then check for work in progress on the branch (a running release, open `backport stable/<minor>` PRs, a requested CVE fix) and finish it first.
- [ ] **1. Nightly dry-run.** Open a PR removing the minor from [`zeebe-release-stable-dry-run.yml`](https://github.com/camunda/camunda/blob/main/.github/workflows/zeebe-release-stable-dry-run.yml). Search the file for `<minor>` and `dryrun-<NN>` / `dry-run-release-<NN>` (e.g. `8.7`, `dryrun-87`, `dry-run-release-87`): it appears in the branch and tag loops, the tag map, its `Release from stable/<minor>` job and that job's cleanup step, and in the `needs` lists of `cleanup-dry-run-branches` and `notify-camunda` and in `notify-camunda`'s failure condition. A `needs` entry left for the deleted job makes the workflow invalid.
- [ ] **2. CI ruleset.** Open a `camunda/infra-core` PR removing `refs/heads/stable/<minor>` from the `unified_ci_merges_stable_branches` ruleset in `terraform/github/prod/rulesets-camunda-camunda.tf` ([example for 8.6](https://github.com/camunda/infra-core/pull/12288)). The no-deletion and no-force-push rules stay.
- [ ] **3. Snyk.** In the `team-zeebe` Snyk organization, delete every project whose name starts with `zeebe(<minor>):` (release scans) or `zeebe(stable/<minor>):` (CI scans of the branch), for example `zeebe(<minor>):bom/pom.xml` and `zeebe(<minor>):camunda.Dockerfile`. Deleted projects can't be restored: the next release on the branch recreates the `zeebe(<minor>):` family, and any push to `stable/<minor>` recreates the `zeebe(stable/<minor>):` one.
- [ ] **4. Backport label.** In [camunda/camunda labels](https://github.com/camunda/camunda/labels), set the description of `backport stable/<minor>` to `OUTDATED, DON'T USE (Backport a pull request to <minor>)`.
- [ ] **5. Announce.** Post the message below to `#top-monorepo-release`, `#top-c8-release-train` and `#team-orchestration-cluster`.
- [ ] **6. Ad-hoc release workflow.** Remove the minor's option from the ad-hoc release Slack workflow in `#top-c8-release-train`.

Announcement template:

> `stable/<minor>` reached end of life (EOL) on `<end_of_life>`. It gets no more releases; its nightly dry-run, CI ruleset and Snyk projects are removed. The branch stays, so it can be revived if needed ([Reviving an EOL branch](https://github.com/camunda/company-handbook/blob/main/departments/products/engineering/processes-technical-processes-and-standards/standard-and-extended-support-periods/esup-playbook-for-engineers/index.md#reviving-an-eol-branch)).
>
> - @qa-automated-release-manager @qa-release-manager: please check what this means for your testing and automation for `<minor>`.
> - @reliability-testing-medic: please check your load tests and benchmarks for `<minor>`.
> - @docs-release-manager: please check whether any documentation follow-up is needed.
> - Teams with their own `<minor>` branches or jobs (Optimize, Connectors, Identity, Web Modeler, Helm): please decide what to do with yours.

## Troubleshooting

### How to correlate [Git commits](https://github.com/camunda/zeebe-engineering-processes/commits) with deployed process version in C8 Operate?

There is currently no way to see metadata (e.g. deploy timestamp) in or [download BPMN XML for a certain version](https://github.com/camunda/camunda/issues/22005) from Operate UI.

Workaround: Open a process instance in the Operate UI and use network tab of browser and look at `/xml` endpoint response after a page refresh.

### I lack permissions in the (internal) [Camunda 8 SaaS cluster](https://console.cloud.camunda.io/org/9061128c-7381-4caa-abbe-e97057e0e1eb/cluster/689a796f-7efa-487f-9e44-76ca3a98c77b)?

Reach out via Slack to ask for the permissions.

### How to retry a [camunda-platform-release.yml](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-platform-release.yml) job that failed mid-build?

The [camunda-platform-release.yml](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-platform-release.yml) GHA workflow uploads artifacts (Maven, Docker) to certain 3rd party services. If it fails unexpectedly after having already uploaded some, but not all artifacts, there is some cleanup needed. Only after the cleanup you can retry safely:

Procedure:

* remove new info on GitHub (reset branch to before new Git commits, delete new Git tag)
* drop staged Maven artifacts from Maven Central
* do _nothing_ re Artifactory (artifacts will be overwritten)
* do _nothing_ re DockerHub (artifacts will be overwritten)
* retrigger the failing [camunda-platform-release.yml](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-platform-release.yml) job

### I want/need to retry/skip certain parts of a BPMN process?

In C8 Operate, you can use [process instance modification](https://docs.camunda.io/docs/components/operate/userguide/process-instance-modification/) to change variables of the process or move to a different activity. If that activity is earlier in the process, it will be retried. If it is later, it will skip intermediate steps.

All of the above operations can be dangerous and lead to unexpected behavior or inconsistencies (outdated/lacking variables, lacking preconditions for later steps, duplicate effects that are visible externally). Proceed with caution and ask another engineer to review beforehand!

### How to remove accidentially published artifacts from [Artifactory](https://artifacts.camunda.com)?

As a first step, you need to find out how to best identify the artifacts to be deleted:

1. Do all affected artifacts (and only those) have a specific version (e.g. 8.99.0-dryrun)?
2. Do you have a log of GitHub Actions workflow run uploading the files to identify them?

If you know a specific version (and ideally have the the log of a GHA workflow run), [you can use this script](https://github.com/camunda/infra-core/blob/stage/cmd/artifactory/delete_artifacts.py). The script source code has detailed usage instructions. The Tasklist repository applies only to release lines that still publish standalone Tasklist artifacts.

```bash
REPOSITORY=zeebe-io ARTIFACTORY_PATH="io/camunda*" VERSION=8.99.0-dryrun python delete_artifacts.py

REPOSITORY=camunda-operate ARTIFACTORY_PATH="io/camunda*" VERSION=8.99.0-dryrun python delete_artifacts.py

REPOSITORY=camunda-zeebe-tasklist ARTIFACTORY_PATH="io/camunda*" VERSION=<applicable-stable-version> python delete_artifacts.py

```

If you have a log of a GHA workflow run called `log.txt`, you can use `grep` to identify exact URLs of all uploaded files to [Artifactory](https://artifacts.camunda.com):

```bash
cat log.txt | grep "Uploaded to camunda-nexus" | grep -oP "https://artifacts.camunda.com/[^\s]+"
```

You can identify affected repositories of Artifactory from a `log.txt`, you can use the previous command and "group" by repository name:

```bash
cat log.txt | grep "Uploaded to camunda-nexus" | grep -oP "https://artifacts.camunda.com/[^\s]+" | cut -d'/' -f5 | sort | uniq
```

### I have another problem?

There is a document with [known problems](https://docs.google.com/document/d/1PYOMGEW5vcIhgDBY_BIe62s4sE26C2EbDqjgSM30URE/edit?tab=t.0) and workarounds (if available) that should be consulted first, alongside with open issues from [Issue Tracking](#issue-tracking). The user tasks of the release process have documentation attached that gives guidance.

If there is still questions, reach out via Slack.

Consider opening an incident for serious issues (see below).

# Incident Process

If you discover serious issues during the Monorepo Release process (while working on any of its subtasks), you can start the incident (per usual process with `/inc` command in Slack).
The incident type is shared among the C8 Release Train (not just Monorepo) and can be used for any blocker encountered during it.

Please select incident type: `C8 Release incident`.

Who can start the incident:
- Anyone participating in the current release process (Release Manager, QA Engineers, etc.)
- Anyone from the Orchestration cluster teams

# FAQ

## 1. Should I request a patch release or a customer-specific (hotfix) Docker image?

**🔧 Request a customer-specific Docker image (hotfix) when:**

- The fix has **not yet been merged** into main or a stable branch
- You want to **test the fix early** with a specific customer or in an internal environment (e.g., Camunda SaaS dev)
- You are not yet sure if the fix is correct or complete

➡️ How to: [follow these instructions](https://confluence.camunda.com/x/dwMNE).

Note: Hotfixes are **not part of the official release process** and **should not be used as a substitute for patch releases**. Hotfixes should be used by teams to validate a solution without impacting the general release flow.

**📦 Request a general patch release when:**

- The fix has been merged and verified
- It’s relevant to all users or addresses a broad issue, not just one customer
- You’re ready to make the change available in an **official release**

➡️ How to: use the `Request Monorepo Patch release` Slack workflow in [this channel](https://camunda.slack.com/archives/C06UWQNCU7M) and fill the form.

## 2. What's the git commit mechanics of the maven-release-plugin?

Release process roughly looks like this:
- release branch is created (forked from `main` or `stable/x.y`)
- on the release branch, as a part of the release process, maven-release-plugin creates 2 commits sequentially:
  - commit 1 ([example](https://github.com/camunda/camunda/commit/472b0d32a15e25c6f494169b10ca4f799b55766c)): bumping pom.xml files to the version we want to release (e.g. `8.8.0-SNAPSHOT` -> `8.8.0-alpha6`)
    - A git tag for the release (e.g. `8.8.0-alpha6`) is created from this commit
    - The release is built from this commit.
  - commit 2 ([example](https://github.com/camunda/camunda/commit/d8cd12a8fd73c3bf5237c33a9c5fb1ed0c4f9bab)): bumping pom.xml files for the next development version (e.g. `8.8.0-alpha6` -> `8.8.0-SNAPSHOT`)

If one needs to retry the failed release (assuming no need to clear the released artifacts), need to do:
- delete these two commits from the git history
- delete the GitHub release and git tag from GitHub

## 3. Where does the Monorepo release fit in the C8 Release Train?

The Monorepo release is a step within the C8 Release Train. It produces the core backend artifacts that the train depends on before it can continue with downstream services, UI components, SaaS generation, and rollout. The train can only proceed once those Monorepo artifacts are confirmed as released.

While Monorepo (camunda/camunda) releases artifacts for:
* [Camunda](https://hub.docker.com/r/camunda/camunda/)

The big release train releases:
* Identity Management Component (camunda-cloud/identity)
* Connectors (camunda/connectors)
* Web Modeler (camunda/web-modeler)
* Monorepo ⭐ ← _can only be done once monorepo artifacts are released (information gathered by `confirm-success-release-train` form)_
* Optimize (camunda/camunda)
* Console (camunda/camunda-cloud-management-apps)

### Confirming the release to the train early (patch releases)

In the past, the release manager confirmed the release in the train's form (`confirm-success-release-train`) only after all post-release steps are done: merge-back to stable, benchmark update, backward compatibility version bump and so on. Those steps block the next monorepo release of the same minor (see [Scope & Goal](#scope--goal)), but not the train, which only needs the published artifacts.

Now, the start form has the option *Confirm release to the release train before post-release steps* (`confirm_train_early`). For patch releases, this option is enabled by default. When it is checked, the train can continue earlier without having to wait for the post-release tasks. We want to test this new behavior first on patch releases, which sometimes are time critical. Alpha and minor releases always confirm at the end.
