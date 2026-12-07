// Unit tests for `scripts/test.probes.js` with a hybrid runtime and secrets. The script reads its
// configuration when it is imported, so this configuration needs its own test file.
import { describe, it } from "node:test";
import assert from "node:assert/strict";
import {
  assertScenariosExecExportedFunctions,
  loadK6Module,
} from "./helpers.js";

const { script, http, execution, respondWith } = await loadK6Module(
  "../scripts/test.probes.js",
  {
    env: {
      PROBE_HYBRID_PREFIX: "hybrid/validate-configuration/",
      PROBE_SECRET_PREFIX: "PROBE_",
      PROBE_COLD_SECRET_COUNT: "2",
      PROBE_EMPTY_POLLERS: "",
    },
  },
);

const answered = { status: 200, json: (key) => ({ outcome: "OK" })[key] };

const sentBodies = () =>
  http.request.mock.calls
    .filter((c) => c.arguments[0] === "POST")
    .map((c) => JSON.parse(c.arguments[2]));

describe("test.probes.js k6 test script with a hybrid runtime and secrets", () => {
  it("should reference an exported function in every scenario", () => {
    assertScenariosExecExportedFunctions(script);
  });

  it("should add the hybrid and cold secret phases, and leave out the empty polls", () => {
    // then
    assert.deepEqual(script.timeline, {
      steady: 10,
      coldSecret: 30,
      burst: 36,
      emptyPoll: undefined,
      end: 81,
    });
    assert.deepEqual(Object.keys(script.options.scenarios), [
      "steady",
      "steadyNoWorker",
      "steadyHybrid",
      "coldSecret",
      "burst",
    ]);
  });

  it("should wait in setup until both runtimes answer", () => {
    // given
    respondWith({ status: 200 }, answered, answered);

    // when
    script.setup();

    // then
    assert.deepEqual(
      sentBodies().map((b) => b.probeId),
      [
        "validate-configuration/io.camunda.connectors:rest-authentication:1",
        "hybrid/validate-configuration/io.camunda.connectors:rest-authentication:1",
      ],
    );
  });

  it("should send the steady probes with a cached secret", () => {
    // given
    respondWith(answered, answered);

    // when
    script.steadyProbe();
    script.hybridProbe();

    // then
    const [steady, hybrid] = sentBodies();
    assert.match(steady.input, /token: camunda\.secrets\.PROBE_warm\}/);
    assert.equal(
      hybrid.probeId,
      "hybrid/validate-configuration/io.camunda.connectors:rest-authentication:1",
    );
  });

  it("should reference a new secret in each cold probe, up to the secret count", () => {
    // when
    for (const n of [0, 1, 2]) {
      execution.scenario.iterationInTest = n;
      script.coldSecretProbe();
    }

    // then
    assert.deepEqual(
      sentBodies().map((b) => b.input.match(/camunda\.secrets\.\w+/)[0]),
      ["camunda.secrets.PROBE_0", "camunda.secrets.PROBE_1"],
    );
  });
});
