# Monorepo Release

This page gives the context of the [C8 monorepo](https://github.com/camunda/camunda) release process: its scope, release types, dependencies and artifacts.

The full process documentation is on the internal Engineering Operations site: [https://team-eng-ops.int.camunda.com/monorepo-release/](https://team-eng-ops.int.camunda.com/monorepo-release/). It covers ad-hoc patch releases, the implementation, the minor release checklist, the end-of-life teardown, troubleshooting and the FAQ.

## Quick links

| I want to… | Go to |
|---|---|
| Ask for a patch release (or decide between a patch and a hotfix image) | [Patch release or hotfix image?](https://team-eng-ops.int.camunda.com/monorepo-release/ad-hoc-patch-releases#patch-release-or-customer-specific-hotfix-docker-image) |
| Start an ad-hoc patch release train myself | [Manual: start an ad-hoc patch train yourself](https://team-eng-ops.int.camunda.com/release-train/ad-hoc-patch-releases#manual-start-an-ad-hoc-patch-train-yourself) |
| Release a monorepo patch myself | [Manual: release a monorepo patch yourself](https://team-eng-ops.int.camunda.com/monorepo-release/ad-hoc-patch-releases#manual-release-a-monorepo-patch-yourself-ad-hoc) |
| Know what to enter in the `camunda-release` start form | [Start form](https://team-eng-ops.int.camunda.com/monorepo-release/ad-hoc-patch-releases#start-form) |
| Understand a failed Maven Central step | [The Maven Central step failed](https://team-eng-ops.int.camunda.com/monorepo-release/ad-hoc-patch-releases#the-maven-central-step-failed) |
| Prepare a minor release | [Minor release readiness checklist](https://team-eng-ops.int.camunda.com/monorepo-release/minor-releases#minor-release-readiness-checklist) |
| Tear down a `stable/<minor>` branch at end of life | [End of life (EOL) teardown](https://team-eng-ops.int.camunda.com/monorepo-release/end-of-life) |
| Fix a problem during a release | [Troubleshooting](https://team-eng-ops.int.camunda.com/monorepo-release/troubleshooting) |
| Find who owns the release | [DRIs](https://team-eng-ops.int.camunda.com/monorepo-release#dris) |

## Scope & Goal

The goal of the C8 monorepo release process is to produce artifacts for patch, alpha and minor version releases of Camunda 8 components like Zeebe and (on 8.6+) most C8 webapps for SaaS and Self-Managed usage in a timely fashion. This includes [the ZPT (zeebe-process-test) project](https://github.com/camunda/zeebe-process-test) for 8.7-8.9.  Optimize is released separately for 8.7.

It also involves automated and manual QA activities on release candidate builds to ensure bug-free artifacts on the final artifacts, e.g. certain benchmarks for Zeebe and interactive tests for C8 webapps.

Required inputs:

* version of [camunda-cloud/identity](https://github.com/camunda-cloud/identity) to use for any given C8 monorepo release
* whether a release candidate build and manual QA is necessary for patch releases
* whether to confirm the release to the C8 Release Train before the post-release steps (patch releases only, see [Confirming the release to the train early](https://team-eng-ops.int.camunda.com/monorepo-release/faq#confirming-the-release-to-the-train-early-patch-releases))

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

_Caveat: From 8.8, Optimize is released together with the C8 monorepo. On 8.7 and earlier, Optimize has its own release process, separate from the C8 monorepo release process (which covers Operate, Zeebe, Tasklist on applicable stable lines, and the consolidated Camunda application)._

Component releases that the C8 monorepo releases depend on:

* [camunda-cloud/identity](https://github.com/camunda-cloud/identity)

Components that depend on the C8 monorepo releases:

* C8 SaaS
* [Helm Chart](https://github.com/camunda/camunda-platform-helm)
* C8 Optimize (8.7 and earlier)

### Artifacts

* [Maven Central](https://central.sonatype.com/search?q=camunda&sort=published)
* DockerHub:
  * [Optimize](https://hub.docker.com/r/camunda/optimize/)
  * [Camunda](https://hub.docker.com/r/camunda/camunda/) (future "Single Application" Docker image)
* [GitHub releases](https://github.com/camunda/camunda/releases)
* SBOM information on FOSSA
