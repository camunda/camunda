// Unit tests for `scripts/test.probes.js`. The k6 modules are mocked, the Camunda client is real.
import { afterEach, describe, it, mock } from "node:test";
import assert from "node:assert/strict";
import {
  assertScenariosExecExportedFunctions,
  loadK6Module,
} from "./helpers.js";

const { script, http, sleep, check, execution, respondWith } =
  await loadK6Module("../scripts/test.probes.js");

const answered = { status: 200, json: (key) => ({ outcome: "OK" })[key] };
const noWorker = { status: 404, json: () => undefined };

const sentRequests = (fn = http.request) =>
  fn.mock.calls.map(({ arguments: [method, url, body, params] }) => ({
    method,
    url,
    body: JSON.parse(body),
    params,
  }));

const checkResults = () =>
  check.mock.calls.flatMap(({ arguments: [response, checks] }) =>
    Object.entries(checks).map(([name, fn]) => [name, fn(response)]),
  );

afterEach(() => {
  mock.restoreAll();
});

describe("test.probes.js k6 test script", () => {
  it("should reference an exported function in every scenario", () => {
    assertScenariosExecExportedFunctions(script);
  });

  it("should run the steady probes, then the bursts, then the empty polls", () => {
    // then
    assert.deepEqual(script.timeline, {
      steady: 10,
      burst: 30,
      emptyPoll: 75,
      end: 110,
    });
    assert.deepEqual(Object.keys(script.options.scenarios), [
      "steady",
      "steadyNoWorker",
      "burst",
      "emptyPoll",
    ]);
    assert.deepEqual(script.options.scenarios.burst, {
      exec: "burst",
      executor: "per-vu-iterations",
      vus: 50,
      iterations: 4,
      startTime: "30m",
      maxDuration: "45m",
    });
    assert.equal(script.options.scenarios.steady.startTime, "10m");
    assert.equal(script.options.scenarios.emptyPoll.startTime, "75m");
    assert.deepEqual(
      script.options.scenarios.emptyPoll.stages.map((s) => s.target),
      [20, 20, 100, 100, 0],
    );
  });

  it("should send a probe that the connector runtime validates and wait past its deadline", () => {
    // given
    respondWith(answered, { status: 504, json: () => undefined });

    // when
    script.steadyProbe();
    script.steadyProbe();

    // then
    const [request] = sentRequests();
    assert.equal(request.method, "POST");
    assert.equal(request.url, "http://camunda:8080/v2/probes");
    assert.deepEqual(request.body, {
      probeId:
        "validate-configuration/io.camunda.connectors:rest-authentication:1",
      input:
        '={authentication: {type: "bearer", token: "k6-probe-load-test"}, url: "http://camunda:8080/v2/topology"}',
      requestTimeout: 10000,
    });
    assert.equal(request.params.timeout, "11000ms");
    assert.deepEqual(request.params.tags, {
      name: "/v2/probes",
      probe: "worker",
    });
    assert.deepEqual(checkResults(), [
      ["answered: 200 OK", true],
      ["answered: 200 OK", false],
    ]);
  });

  it("should expect 404 for a probe without worker", () => {
    // given
    respondWith(noWorker, { status: 504, json: () => undefined });

    // when
    script.noWorkerProbe();
    script.noWorkerProbe();

    // then
    const [request] = sentRequests();
    assert.equal(
      request.body.probeId,
      "validate-configuration/io.camunda.connectors:k6-no-worker-0:1",
    );
    assert.equal(request.params.tags.probe, "no_worker");
    assert.deepEqual(checkResults(), [
      ["no worker: 404", true],
      ["no worker: 404", false],
    ]);
  });

  it("should wait in setup until the connector runtime answers", () => {
    // given
    respondWith({ status: 200 }, noWorker, answered);

    // when
    script.setup();

    // then
    assert.deepEqual(
      http.request.mock.calls.map((c) => c.arguments[1]),
      [
        "http://camunda:8080/v2/topology",
        "http://camunda:8080/v2/probes",
        "http://camunda:8080/v2/probes",
      ],
    );
    assert.deepEqual(
      sleep.mock.calls.map((c) => c.arguments[0]),
      [10],
    );
  });

  it("should start a user's burst within the window of its iteration", async () => {
    // given
    execution.scenario.startTime = 1_000_000;
    execution.vu.iterationInScenario = 2;
    mock.method(Date, "now", () => 1_000_000);
    mock.method(Math, "random", () => 0.5);

    // when
    await script.burst();

    // then: second 1200 of the scenario (two 10-minute intervals) plus half of the 60 s window
    assert.deepEqual(sleep.mock.calls[0].arguments, [1230]);
  });

  it("should send the probes of a burst with at most three in flight", async () => {
    // given
    let inFlight = 0;
    let maxInFlight = 0;
    http.asyncRequest.mock.mockImplementation(async () => {
      inFlight++;
      maxInFlight = Math.max(maxInFlight, inFlight);
      await new Promise((resolve) => setImmediate(resolve));
      inFlight--;
      return answered;
    });
    let n = 0;
    // No worker for the first and fourth probes (below the 0.3 share).
    mock.method(Math, "random", () => [0.99, 0.1, 0.9, 0.9, 0.2][n++ % 5]);

    // when
    await script.burst();

    // then
    const requests = sentRequests(http.asyncRequest);
    assert.equal(requests.length, 10);
    assert.equal(maxInFlight, 3);
    assert.deepEqual(
      requests.slice(0, 4).map((r) => r.params.tags.probe),
      ["burst_no_worker", "burst_worker", "burst_worker", "burst_no_worker"],
    );
    assert.equal(
      requests[0].body.probeId,
      "validate-configuration/io.camunda.connectors:k6-no-worker-0:1",
    );
  });

  it("should long-poll its own probe IDs and answer any probe it gets", () => {
    // given
    execution.vu.idInTest = 7;
    respondWith(
      {
        status: 200,
        json: (key) => ({ probes: [{ probeKey: "42" }] })[key],
      },
      { status: 204 },
    );

    // when
    script.emptyPoll();

    // then
    const [poll, answer] = sentRequests();
    assert.equal(poll.url, "http://camunda:8080/v2/probes/activation");
    assert.equal(poll.body.probeIds.length, 100);
    assert.equal(poll.body.probeIds[99], "k6-empty-poll/7/99");
    assert.equal(poll.body.requestTimeout, 10000);
    assert.equal(poll.params.timeout, "15000ms");
    assert.equal(answer.url, "http://camunda:8080/v2/probes/42/answer");
    assert.deepEqual(answer.body, { outcome: "UNSUPPORTED" });
    assert.equal(answer.params.tags.name, "/v2/probes/{probeKey}/answer");
  });

  it("should back off after a failed poll", () => {
    // given
    respondWith({ status: 503 });

    // when
    script.emptyPoll();

    // then
    assert.deepEqual(checkResults(), [["poll: 200", false]]);
    assert.deepEqual(sleep.mock.calls[0].arguments, [1]);
  });
});
