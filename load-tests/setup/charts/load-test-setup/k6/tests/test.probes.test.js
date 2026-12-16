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

const sentRequests = () =>
  http.request.mock.calls.map(({ arguments: [method, url, body, params] }) => ({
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

  it("should send 4 bursts of 500 probes a minute, 10 minutes apart", () => {
    // then
    const { stages } = script.options.scenarios.burst;
    assert.equal(stages.length, 16);
    assert.deepEqual(
      stages.slice(0, 4).map((s) => [s.duration, s.target]),
      [
        ["1s", 500],
        ["1m", 500],
        ["1s", 0],
        ["9m", 0],
      ],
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
        '={authentication: {type: "apiKey", apiKeyLocation: "headers", name: "X-K6-Probe", value: "k6"}, url: "http://camunda:8080/v2/status"}',
      requestTimeout: 10000,
    });
    assert.equal(request.params.timeout, "11s");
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

  it("should send 30% of the burst probes to no worker", () => {
    // given
    const random = [0.1, 0.5];
    mock.method(Math, "random", () => random.shift());

    // when
    script.burstProbe();
    script.burstProbe();

    // then
    assert.deepEqual(
      sentRequests().map((r) => r.params.tags.probe),
      ["burst_no_worker", "burst_worker"],
    );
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
    assert.deepEqual(checkResults(), []);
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
    assert.equal(poll.params.timeout, "15s");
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
