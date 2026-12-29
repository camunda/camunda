# Reliability testing

We define reliability testing as a type of software testing and practice that validates system performance and reliability. It can thus be done over time and with injection failure scenarios (injecting chaos).

The aim of such testing practices is to ensure that [2]

* Issues are identified before customers see them (proactively finding bugs)
* The system can run fault-free / reliably over a longer / specific period of time for its intended purpose and specific environment
  * to ensure that the system will be able to meet the needs of its users over the long term
* Failures are handled gracefully, validating reliability even after error cases
* Performance stays within its bounds, even over long periods of time.

The last points are especially interesting, as they allow for identifying issues that are with normal unit or integration tests not discoverable. For example, memory leaks or problems in distribution systems, etc.

Reliability testing consists of several sub-testing practices (depending on the context/area, company, this might vary).

**Reliability testing is non-functional testing:** it validates *how well* the system behaves (reliability, performance) rather than *whether* it behaves correctly, and therefore runs after functional correctness has already been established elsewhere. While several resources ([1], [2]) cover feature or regression testing as one part of reliability testing, we treat that as a separate, prior practice: our automated acceptance testing done by Engineers and/or QA. See also related documentation about this [here](https://github.com/camunda/camunda/blob/main/docs/testing/acceptance.md).

We focus as part of the reliability testing on topics like load testing (stress and endurance testing), and recovery testing (done by chaos experiments)

[1]: https://www.gremlin.com/blog/reliability-testing-definition-history-methods-and-examples
[2]: https://testsigma.com/guides/reliability-testing/
[3]: https://www.geeksforgeeks.org/software-testing-reliability-testing/

## Load testing

Load testing, or previously called "benchmarks" is a practice that was introduced in early 2019 (in the former `zeebe-io/zeebe-benchmark` repository, which is no longer publicly available). As of today, we run load tests on a regular basis; see [`load-tests/`](../../load-tests/README.md).

### General Goals

With our load test, we pursue the following goals

* Build up confidence in the system's reliability
* Discover failures when running over longer periods of time
  * Memory leaks
  * Performance degradation
  * Business logic errors
  * Distributed system failures
* Discover configuration/set up issues in different environments, SM/SaaS

### Variations

There exist various variations of load tests in the wild to answer different questions. The approaches to achieve them are pretty similar and can be covered under the category of load tests, which is to answer the question “What is the load we can handle? And how does the system behave?”.

The table below gives a quick overview; each variant is described in more detail afterward, along
with whether it is implemented as a scenario in [`load-tests/`](../../load-tests):

|                Test type                |                           Question answered                            |                                                          Status                                                           |
|-----------------------------------------|------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------|
| [Average load test](#average-load-test) | How does the system behave under normal/average workload?              | Implemented (`typical`, `realistic`); weekly endurance rotation runs the `realistic` variants                             |
| [Stress test](#stress-test)             | How does the system perform under stress, up to the maximum load?      | Implemented (`stress`), run as a bounded ~45-minute test (15 min warmup, 30 min measured window) via the daily load tests |
| [Endurance test](#endurance-test)       | Can the system sustain load reliably over a long time?                 | Implemented by the average-load scenarios (see above)                                                                     |
| [Spike test](#spike-test)               | How does the system handle a sudden, short burst, and does it recover? | Defined below; not run as a dedicated scenario                                                                            |
| [Smoke test](#smoke-test)               | Does the workload behave correctly at minimal, negligible load?        | Covered continuously via completion-rate SLOs/alerting on every scenario (see note below)                                 |
| [Breakpoint test](#breakpoint-test)     | Where exactly does the system's capacity limit lie?                    | Defined below; not run as a dedicated scenario                                                                            |

#### Average load test

* [Definition](https://en.wikipedia.org/wiki/Load_testing)
* _Question: How does the system behave under normal/average workload?_
* This is to understand, in general, how the system behaves, providing a base for comparison.
* Resources:
  * [Wiki: Load testing](https://en.wikipedia.org/wiki/Load_testing)
  * [Geeks4Geeks: Load testing](https://www.geeksforgeeks.org/software-testing/software-testing-load-testing/)
  * [k6: Load testing (average-load)](https://grafana.com/docs/k6/latest/testing-guides/test-types/load-testing/)

#### Stress test

* [Definition](https://en.wikipedia.org/wiki/Stress_testing)
* _Question: How does the system perform under stress? Can it handle high load, and what is the maximum?_
* Here we put the system under high load up to maximum load. We want to find out what the limit is and where it starts to break.
* These tests are commonly not long-running.
* Resources:
  * [Wiki: Stress testing](https://en.wikipedia.org/wiki/Stress_testing)
  * [Geeks4Geeks: Load testing](https://www.geeksforgeeks.org/software-testing/software-testing-load-testing/)
  * [k6: Stress testing](https://grafana.com/docs/k6/latest/testing-guides/test-types/stress-testing/)

#### Spike test

* _Question: How does the system handle spikes? Can it recover? What is max etc._
* Here we put the system also under high load up to maximum load, but only for a short period of time. We want to understand how the system behaves and recovers afterwards.
* These tests are commonly not long-running.
* We do not run this as a dedicated scenario; our `stress` scenario applies sustained high load rather than a short burst-and-recover shape.
* Resources:
  * [Geeks4Geeks: Load testing](https://www.geeksforgeeks.org/software-testing/software-testing-load-testing/)
  * [k6: Spike testing](https://grafana.com/docs/k6/latest/testing-guides/test-types/spike-testing/)

#### Smoke test

* _Question: Does the workload behave correctly at minimal, negligible load?_
* A quick run of the workload at very low load, meant to catch functional issues before scaling up to a full load test.
* **We fold this into every load test rather than running it separately:** every scenario we run
  continuously tracks process and flow-node completion rates (PI/s, FNI/s) against SLO targets
  (see [docs/metrics.md](../../load-tests/docs/metrics.md)), surfaced on Grafana dashboards (e.g.
  the [Zeebe Medic Dashboard](https://dashboard.benchmark.camunda.cloud/d/zeebe-medic-benchmark/zeebe-medic-benchmarks?orgId=1&refresh=1m)),
  the PR metrics-comparison comment's per-metric verdicts, and Slack notifications on scheduled
  runs (`#reliability-testing-alerts`). A workload that stops making progress or fails to meet
  its throughput SLO is caught during the run itself, not just at start-up. Combined with
  functional correctness already being validated elsewhere (acceptance testing) before a load
  test starts, this covers what a dedicated, separate minimal-load smoke pass would check, so we
  do not run one.
* **Naming note:** we already use "smoke test" for a different, unrelated concept: our
  [`camunda-load-test-smoke.yml`](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-load-test-smoke.yml)
  CI workflow and the [scheduled smoke tests](../../load-tests/README.md#scheduled-smoke-tests)
  validate that the load-test *infrastructure* installs/upgrades correctly (pods become ready,
  the gateway is reachable), regardless of which scenario is deployed, not workload correctness.
* Resources:
  * [k6: Smoke testing](https://grafana.com/docs/k6/latest/testing-guides/test-types/smoke-testing/)

#### Breakpoint test

* _Question: Where exactly does the system's capacity limit lie?_
* Incrementally increases load until the system fails or an SLO is breached, to discover the ceiling rather than assume one. Our `stress` scenario instead targets a fixed, pre-determined load (650 PI/s, 700 PI/s without secondary storage, 550 PI/s for secondary storages other than Elasticsearch).
* We do not run this as a dedicated scenario.
* Resources:
  * [k6: Breakpoint testing](https://grafana.com/docs/k6/latest/testing-guides/test-types/breakpoint-testing/)

#### Endurance test

* [Definition](https://en.wikipedia.org/wiki/Soak_testing)
* _Question: Can it handle high load (not maximum) over a long time? Reliable?_
* Discovery of memory or thread leaks and performance and stability issues over time
* Resources:
  * [Geeks4Geeks: Load testing](https://www.geeksforgeeks.org/software-testing/software-testing-load-testing/)
  * [Geeks4Geeks:  Endurance testing](https://www.geeksforgeeks.org/software-testing/software-testing-endurance-testing/)
  * [k6: Soak testing](https://grafana.com/docs/k6/latest/testing-guides/test-types/soak-testing/)

### How do we implement these tests?

Our average-load scenarios (`typical`, `realistic`) run as endurance tests: the [weekly load tests](../../load-tests/README.md#weekly-load-tests) keep them running for up to four weeks. Our `stress` scenario runs as a bounded stress test: the [daily load tests](../../load-tests/README.md#daily-load-tests) deploy it for a ~45-minute measured run (15 min warmup, 30 min measured window), profile it, and then tear it down.

### Endurance test variants

We conduct our endurance tests in various variants and with different workloads to cover a broader scope, with the primary goal of identifying instabilities such as memory or thread leaks, as well as performance and stability issues over time.

#### Typical load

After discussing with different stakeholders, we defined a so-called "typical" load. Using a typical or commonly used process model, which is often also called the straight-through process model, and [data set](../../load-tests/load-tester/src/main/resources/bpmn/typical_payload.json) that is typical as well (~0.5KB). We defined a load that we want to be able to sustain reliably.

![typical](assets/typical_process.png)

The straight-trough process contains ten tasks, two timers, and one exclusive gateway. Covering a typical use case, where a process instance is started, undergoes several automated tasks, waits for a specified period (using timers), and then concludes.

**The expected load is:**

* 50 process instances per second (PI/s) completed.
* 500 task instances per second (TI/s) completed

_Intrinsic SLO to always be able to satisfy such a load, and perform reliably._

#### Realistic load

In the past year (2024), we designed a new load test, where we ran a [more complex and more realistic process](https://github.com/camunda/camunda/blob/main/load-tests/load-tester/src/main/resources/bpmn/realistic/bankCustomerComplaintDisputeHandling.bpmn) and [data set](https://github.com/camunda/camunda/blob/main/zeebe/load-tests/project/src/main/resources/bpmn/realistic/realisticPayload.json).

As part of this test, we cover a wide variety of BPMN elements, including Call Activities, Multi-Instance, Sub-Processes, and DMN.

![realisticCase](assets/realisticCase.png)
![realisticCase-DMN](assets/realisticCase-DMN.png)
![refundingProcess2](assets/refundingProcess2.png)

The test is based on [a blueprint we provide in our Marketplace](https://marketplace.camunda.com/en-US/apps/449510/credit-card-fraud-dispute-handling), which was enhanced in partnership with Pre-Sales/Consulting.

**The expected load is:**

* 50 process instances per second (PI/s) completed.
* 100 task instances per second (TI/s) completed
* **To note here:** We create one process instance per second, but due to the realistic payload, the multi-instance and call activity will create 50 sub-process instances, and further flow elements.

*Intrinsic SLO to always be able to satisfy such a load, and perform reliably.*

### Stress load test

A load test where we run some artificial load, ensuring that the system behaves reliably under stress. It serves two purposes: a regression test at the SLO load, and a maximum test at a load above the capacity (see below).

![normal](assets/normal.png)

It contains only a start event, one service task, and an end event. Covering a straight-through processing use case and using the same payload as for our typical load test (~0.5KB).

This type of process is helpful for stress tests, as it gives us a good sense of the maximum load.
This is one of the smallest processes (including a service task) that we can model.

Reducing the used feature set to a small amount allows easy comparison between tests, as fewer variations and outside factors can influence test results. Still, this is not very realistic and useful for our long-running tests.

**The expected load is:**

* 650 process instances per second (PI/s) completed with Elasticsearch, 700 PI/s without secondary storage, 550 PI/s with any other secondary storage.
* 650 task instances per second (TI/s) completed with Elasticsearch, 700 TI/s without secondary storage, 550 TI/s with any other secondary storage

_SLO: the system sustains this load and performs reliably. On main, the load is deliberately a little below the capacity of the setup, so that the result is stable (see below). The stable branch 8.8 does not hold 650 PI/s yet._

#### Regression test vs maximum test

The stress workload serves two different questions, and they need a different load:

|          |                 Regression test                 |                        Maximum test                        |
|----------|-------------------------------------------------|------------------------------------------------------------|
| Question | Did we get slower?                              | How much can the setup sustain, did a change improve it?   |
| Load     | The SLO load above, a little below the capacity | Well above the capacity                                    |
| Result   | Completed PI/s hold the load, no backpressure   | Completed PI/s equal the capacity, the surplus is rejected |
| Shows    | A regression larger than the headroom           | Regressions and improvements                               |
| Runs     | Daily and on PRs                                | From time to time, or to judge a specific change           |

**Why the regression test runs below the maximum:** the test runs a little below the capacity of the setup, with a headroom of roughly 7%. A test at the limit is unstable, because the result then depends on small differences between clusters (identical clusters differ by about 5% around the median). The rate is below the lowest capacity measured on identical clusters, so each of them sustains it. The result is stable, and a regression larger than the headroom shows as lower PI/s or as backpressure. We prioritize detecting such regressions over finding the actual maximum, so a faster build is not a finding and this test cannot show an improvement. The current rates per setup are listed in the [load-tests README](../../load-tests/README.md).

**Finding the maximum:** run a test with a rate well above the capacity. Run several clusters, because identical clusters differ, and compare medians. Repeat this now and then, and raise the regression rate if the limit moved up.

### Latency load test

Similar to the stress test from above, we ran the artificial (normal) process model to run some latency-related tests. To validate the latency, we reduce the load to **one** PI/s, to reduce the blast radius, and make sure we have clear values for the latency of process instance completion.

*As of now, there is no clear SLO/SLA defined for such.*

For how to run load tests and monitor them, see the [load-tests README](../../load-tests/README.md).

## Chaos engineering

*Chaos Engineering is the discipline of experimenting on a system in order to build confidence in the system’s capability to withstand turbulent conditions in production.*
[*https://principlesofchaos.org/*](https://principlesofchaos.org/)

Chaos engineering and with this the experimenting part was introduced at Camunda in late 2019 with the first [ChaosToolkit](https://chaostoolkit.org/) experiment. At this time we had no Helm charts to deploy load tests or our Platform/Zeebe, everything was done by Kubernetes manifests.

The first experiments (in the former `zeebe-io/zeebe-benchmark` repository) used different shell/bash or Kubernetes commands to inject chaos. All of them were written in so-called [experiment definitions](https://chaostoolkit.org/reference/api/experiment/) (JSON files compatible with ChaosToolKit). This allowed us to automate them later on CI, with Jenkins and ChaosToolkit.

At some point, we started to eat more of our own dog food or drink our champagne, and started with an initiative called [Zeebe Cluster TestBench](https://github.com/camunda/zeebe-cluster-testbench). That allows us to automatically set up SaaS clusters and run tests against them.

To improve our automation (improve maintainability) and increase manual experimentation possibilities we created a new tool called **zbchaos**. The [code](https://github.com/camunda/zeebe-chaos/tree/main/go-chaos) is hosted in the **zeebe-chaos** repository, and details about the tool have been published as [a blog post](https://camunda.com/blog/2022/09/zbchaos-a-new-fault-injection-tool-for-zeebe/%20).

### General Goals

With our chaos experiments, we pursue the following goals

* Build up confidence in the system's reliability
  * Continuous validation of failure-tolerance
  * Continuous validation of failure handling
* Explorative and proactive, identifying new challenges with new features or environments

### Chaos days (manual chaos experiments)

At the beginning of 2020, a practice called Chaos Days was formed, and the [first blog post](https://camunda.github.io/zeebe-chaos/2020/06/04/first-chaos-day) was posted.

Chaos days are an event where we run manual chaos experiments, by defining a hypothesis and executing experiments to validate such. For such experiments, we use available tools like the [camunda-load-tests](https://github.com/camunda/camunda-load-tests-helm) Helm Chart to set up a general load test, and the [zbchaos](https://github.com/camunda/zeebe-chaos/tree/main/go-chaos) CLI to inject failures. At the end, we normally write a blog post about the experiment and results on our [zeebe chaos blog](https://camunda.github.io/zeebe-chaos/).

The zbchaos CLI and blog resources are hosted in the [Zeebe chaos](https://github.com/camunda/zeebe-chaos) repository.

### Chaos experiment automation

We have automated the execution of defined chaos experiments fully with Camunda 8 (SaaS) and BPMN.

![chaosexperiment](assets/chaosexperiment.png)

The [defined chaos experiments](https://github.com/camunda/zeebe-chaos/blob/main/go-chaos/internal/chaos-experiments/camunda-cloud/manifest.yml) can be found in the  [Zeebe chaos](https://github.com/camunda/zeebe-chaos) repository. New experiments can be published in the repository and defined in the respective manifest file. If necessary, a specific minVersion or maxVersion can be set, to make sure we run experiments only for versions where such feature exist. As of today (17 Jun 2025) 16 experiments exist, which are executed against a [**Production \- S** Cluster plan](https://accounts.cloud.ultrawombat.com/consoleadmin/clusterplans/a5716fd8-66f6-4447-9964-5602abe5d864) (three Brokers, three partitions, lower resource assignment).

Every day, our defined chaos experiments are executed against all supported versions by the [Zeebe QA Testbench GitHub Workflow](https://github.com/camunda/camunda/actions/workflows/zeebe-qa-testbench.yaml) in the mono repository. Their result is posted as a message in the [#zeebe-ci](https://app.slack.com/client/T0PM0P1SA/C013MEVQ4M9) slack channel.

![qa-fail](assets/qa-fail.png)

With the [Zeebe QA Testbench GitHub Workflow](https://github.com/camunda/camunda/actions/workflows/zeebe-qa-testbench.yaml) it is possible to run so-called “QA runs” ad-hoc for a specific branch. This can be used to validate certain changes, reducing the feedback loop.

The mentioned workflow will create a new instance on our [Camunda 8 Testbench cluster on PROD](https://console.cloud.camunda.io/org/9061128c-7381-4caa-abbe-e97057e0e1eb/cluster/eeef5734-cfd6-47a5-a2ed-5fe13269e589). This will orchestrate the creation of clusters and chaos experiments.

![testbench](assets/testbench.png)

New target test clusters are created on INT (by Testbench) in a specific [Testbench Organization](https://console.cloud.ultrawombat.com/org/f1155314-5031-4a84-9e29-58f69f8ab242). The clusters exist until the tests are either successful or an investigation of failures is done.

As we can see in the above diagram, **zbchaos** can not only run as a CLI, but it is also an essential part of the chaos experiment orchestration, as it runs as a worker and executes the chaos injecting and validation steps.

If you want to know more about the details and interactions, we have some **useful resources**:

* [Tech talk: Testbench and running Chaos Experiments](https://camunda.zoom.us/rec/share/uhASC0hhe1kZd98Qcytt0gtHX3fPqaRP7OcJk9u2cYdsbxl-A2-4if86aDOs0CCC.BVl0niSPUMJ_RsuB)
* [Camunda Con 2020.2: Chaos Engineering Meets Zeebe](https://page.camunda.com/recording-chaos-engineering-meets-zeebe)
* [Blog post: Drinking Our Champagne: Chaos Experiments with Zeebe against Zeebe](https://camunda.com/blog/2023/08/automate-chaos-experiments/)
* [Camunda Con 2024: Drinking our own Champagne: Chaos Experiments with Zeebe against Zeebe](https://vimeo.com/947050323/ce692173b3)

## Mixin (E2E tests)

We combine the load tests and part of our chaos experiments with additional validation in so-called [Zeebe E2E tests](https://github.com/camunda/zeebe-e2e-test).

![e2e-test](assets/e2eArchitecture.png)

In our Zeebe E2E tests, we reuse the Camunda 8 Testbench cluster to orchestrate our E2E tests. Testbench takes care of creating a SaaS Cluster, the E2E test workers are making sure to create a continuous load on the test target cluster and validate the execution/completion of such process instances. Additionally, failures are injected into these target clusters to validate resilience.
