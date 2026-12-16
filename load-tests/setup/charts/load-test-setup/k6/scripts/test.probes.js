/* Load test of probes (`POST /v2/probes`) against the 2-second target (camunda/camunda#68875).
 *
 * The probes go to the connector runtime of the load test, which answers the probe IDs
 * `validate-configuration/<configuration ID>`: the runtime image must answer probes
 * (camunda/connectors#10996). Disabled by default: enable it with
 * `--set k6.tests.probes.enabled=true` on the load-test-setup chart.
 *
 * The phases, in minutes from the start of the test:
 *
 * 1. steady, from minute 10 until the end: 60 probes per minute that a worker answers, and 12 that
 *    no worker polls for.
 * 2. burst, from minute 30: users opening diagrams in the Desktop Modeler. 4 times, 10 minutes
 *    apart, 500 probes within a minute (50 users, 10 probes each). 30% of them have no worker.
 * 3. empty-poll, from minute 75: pollers that long-poll 100 probe IDs nobody creates probes for, as
 *    idle runtimes do. 20 pollers for 15 minutes, then 100 for 15 minutes.
 *
 * The test ends at minute 110 and the StatefulSet starts it again. For other numbers, change the
 * scenarios below.
 *
 * Every probe tags its requests with `probe`: `worker`, `no_worker`, `burst_worker` or
 * `burst_no_worker`. The p95 latency per kind and status comes from the
 * `k6_http_req_duration_seconds` native histogram.
 */
import { check, sleep } from "k6";
import exec from "k6/execution";

import { Client } from "./lib.camunda.js";

// Module-level code runs once per VU, so each VU has its own client.
const client = new Client();

const WORKER_PROBE_ID =
  "validate-configuration/io.camunda.connectors:rest-authentication:1";
const REQUEST_TIMEOUT_MS = 10000;
// Every client of `POST /v2/probes` waits at least `requestTimeout` + 1 s (spec, section 10.1).
const HTTP_TIMEOUT = "11s";

// Templates no runtime validates, as a diagram with templates of other connectors has.
const noWorkerProbeId = (n) =>
  `validate-configuration/io.camunda.connectors:k6-no-worker-${n % 5}:1`;

// One minute of 500 probes, then 9 quiet minutes.
const oneBurst = [
  { duration: "1s", target: 500 },
  { duration: "1m", target: 500 },
  { duration: "1s", target: 0 },
  { duration: "9m", target: 0 },
];

export const options = {
  // Give enough time for Camunda and the connector runtime to be ready before continuing.
  setupTimeout: "30m",
  scenarios: {
    steady: {
      exec: "steadyProbe",
      executor: "constant-arrival-rate",
      rate: 60,
      timeUnit: "1m",
      startTime: "10m",
      duration: "100m",
      preAllocatedVUs: 5,
      maxVUs: 20,
    },
    steadyNoWorker: {
      exec: "noWorkerProbe",
      executor: "constant-arrival-rate",
      rate: 12,
      timeUnit: "1m",
      startTime: "10m",
      duration: "100m",
      // Each of these probes waits 10 s for its 404.
      preAllocatedVUs: 5,
      maxVUs: 20,
    },
    burst: {
      exec: "burstProbe",
      executor: "ramping-arrival-rate",
      timeUnit: "1m",
      startTime: "30m",
      stages: [...oneBurst, ...oneBurst, ...oneBurst, ...oneBurst],
      preAllocatedVUs: 50,
      maxVUs: 150,
    },
    emptyPoll: {
      exec: "emptyPoll",
      executor: "ramping-vus",
      startTime: "75m",
      stages: [
        { duration: "10s", target: 20 },
        { duration: "15m", target: 20 },
        { duration: "10s", target: 100 },
        { duration: "15m", target: 100 },
        { duration: "10s", target: 0 },
      ],
      // Let a held poll end on its own instead of being cut.
      gracefulRampDown: "15s",
    },
  },
};

/* A probe for the REST authentication validator. It calls `/v2/status`, which needs no
 * credentials, with an API key the cluster ignores: the validation succeeds. */
function validationProbe(probeId) {
  const url = `${__ENV.CAMUNDA_BASE_URL}/v2/status`;
  return {
    probeId,
    input: `={authentication: {type: "apiKey", apiKeyLocation: "headers", name: "X-K6-Probe", value: "k6"}, url: "${url}"}`,
    requestTimeout: REQUEST_TIMEOUT_MS,
  };
}

const isAnswered = (response) => {
  try {
    return response.status === 200 && response.json("outcome") === "OK";
  } catch (e) {
    return false;
  }
};

function sendProbe(probeId, kind) {
  const response = client.createProbe(validationProbe(probeId), {
    timeout: HTTP_TIMEOUT,
    tags: { probe: kind },
  });
  if (kind.endsWith("no_worker")) {
    check(response, { "no worker: 404": (r) => r.status === 404 });
  } else {
    check(response, { "answered: 200 OK": isAnswered });
  }
}

// `setup()` runs again on each pod restart: it only sends probes, which change no cluster state.
export function setup() {
  client.waitUntilReady();
  // The connector runtime may start after Camunda: send a probe until it answers.
  const probe = validationProbe(WORKER_PROBE_ID);
  while (!isAnswered(client.createProbe(probe, { timeout: HTTP_TIMEOUT }))) {
    console.error(`No answer to ${WORKER_PROBE_ID} yet, retrying in 10s.`);
    sleep(10);
  }
  console.log(`A worker answers ${WORKER_PROBE_ID} ✅`);
}

export function steadyProbe() {
  sendProbe(WORKER_PROBE_ID, "worker");
}

export function noWorkerProbe() {
  sendProbe(noWorkerProbeId(exec.scenario.iterationInTest), "no_worker");
}

export function burstProbe() {
  if (Math.random() < 0.3) {
    sendProbe(
      noWorkerProbeId(exec.scenario.iterationInTest),
      "burst_no_worker",
    );
  } else {
    sendProbe(WORKER_PROBE_ID, "burst_worker");
  }
}

/* An idle runtime: a long poll for 100 probe IDs nobody creates probes for. */
export function emptyPoll() {
  // One set of IDs per poller, as each hybrid runtime has its own prefix.
  const probeIds = Array.from(
    { length: 100 },
    (_, n) => `k6-empty-poll/${exec.vu.idInTest}/${n}`,
  );
  const response = client.activateProbes(
    {
      probeIds,
      worker: "k6-empty-poll",
      maxProbesToActivate: 10,
      requestTimeout: 10000,
    },
    { timeout: "15s" },
  );
  check(response, { "poll: 200": (r) => r.status === 200 });
  if (response.status !== 200) {
    // Back off as the Java probe worker does, instead of a tight loop of failing polls.
    sleep(1);
    return;
  }
  // Nobody creates probes for these IDs: answer any as a worker would that cannot handle it.
  for (const probe of response.json("probes") || []) {
    client.answerProbe(probe.probeKey, { outcome: "UNSUPPORTED" });
  }
}
