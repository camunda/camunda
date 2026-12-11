/* Load test of probes (`POST /v2/probes`) against the 2-second target (camunda/camunda#68875).
 *
 * The probes go to the connector runtime of the load test, which answers the probe IDs
 * `validate-configuration/<configuration ID>`: the runtime image must answer probes
 * (camunda/connectors#10996). Disabled by default: enable it with
 * `--set k6.tests.probes.enabled=true` on the load-test-setup chart.
 *
 * The phases, in minutes from the start of the test (after `setup()`):
 *
 * 1. steady, from minute 10 until the end: 60 probes per minute that a worker answers, and 12 that
 *    no worker polls for.
 * 2. burst, from minute 30: diagrams opened in the Desktop Modeler. 4 times, 10 minutes apart, 50
 *    users open a diagram within a minute, and each sends 10 probes, at most 3 at a time. 30% of
 *    them have no worker (a template no runtime validates), and hold engine state until their
 *    deadline.
 * 3. empty-poll, from minute 75: pollers that long-poll 100 probe IDs nobody creates probes for, as
 *    idle runtimes do. 20 pollers for 15 minutes, then 100 for 15 minutes.
 *
 * The test ends at minute 110 and the StatefulSet starts it again. For other numbers, change the
 * constants below.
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
// The validator calls this URL with the bearer token of the probe: the cluster's own API answers
// 401 quickly, so the answer is a FAILURE without any external system involved.
const VALIDATION_URL = `${__ENV.CAMUNDA_BASE_URL}/v2/topology`;
const REQUEST_TIMEOUT_MS = 10000;
// Every client of `POST /v2/probes` waits at least `requestTimeout` + 1 s (spec, section 10.1).
const HTTP_TIMEOUT = `${REQUEST_TIMEOUT_MS + 1000}ms`;

const STEADY_PER_MINUTE = 60;
const NO_WORKER_PER_MINUTE = 12;
const BURST_COUNT = 4;
const BURST_INTERVAL_MINUTES = 10;
const BURST_USERS = 50;
const BURST_WINDOW_SECONDS = 60;
const BURST_PROBES = 10;
const BURST_IN_FLIGHT = 3;
const BURST_NO_WORKER_SHARE = 0.3;
const EMPTY_POLLERS = [20, 100];
const EMPTY_POLL_IDS = 100;
const EMPTY_POLL_STEP_MINUTES = 15;
const EMPTY_POLL_TIMEOUT_MS = 10000;

// The minute each phase starts at, from the start of the test.
export const timeline = { steady: 10, burst: 30, emptyPoll: 75, end: 110 };

// Templates no runtime validates, as a diagram with templates of other connectors has.
const noWorkerProbeId = (n) =>
  `validate-configuration/io.camunda.connectors:k6-no-worker-${n % 5}:1`;

// Enough VUs for a rate of probes that each wait up to the HTTP timeout.
const arrivalRate = (perMinute, exec) => {
  const preAllocatedVUs =
    Math.ceil((perMinute / 60) * ((REQUEST_TIMEOUT_MS + 1000) / 1000)) + 2;
  return {
    exec,
    executor: "constant-arrival-rate",
    rate: perMinute,
    timeUnit: "1m",
    startTime: `${timeline.steady}m`,
    duration: "60d",
    preAllocatedVUs,
    maxVUs: preAllocatedVUs * 4,
  };
};

export const options = {
  // Give enough time for Camunda and the connector runtime to be ready before continuing.
  setupTimeout: "30m",
  scenarios: {
    steady: arrivalRate(STEADY_PER_MINUTE, "steadyProbe"),
    steadyNoWorker: arrivalRate(NO_WORKER_PER_MINUTE, "noWorkerProbe"),
    burst: {
      exec: "burst",
      executor: "per-vu-iterations",
      vus: BURST_USERS,
      iterations: BURST_COUNT,
      startTime: `${timeline.burst}m`,
      maxDuration: `${BURST_COUNT * BURST_INTERVAL_MINUTES + 5}m`,
    },
    emptyPoll: {
      exec: "emptyPoll",
      executor: "ramping-vus",
      startTime: `${timeline.emptyPoll}m`,
      startVUs: 0,
      stages: [
        ...EMPTY_POLLERS.flatMap((pollers) => [
          { duration: "10s", target: pollers },
          { duration: `${EMPTY_POLL_STEP_MINUTES}m`, target: pollers },
        ]),
        { duration: "10s", target: 0 },
      ],
      // Let a held poll end on its own instead of being cut.
      gracefulRampDown: `${Math.ceil(EMPTY_POLL_TIMEOUT_MS / 1000) + 5}s`,
    },
  },
};

/* A probe for the REST authentication validator. */
export function validationProbe(probeId) {
  return {
    probeId,
    input: `={authentication: {type: "bearer", token: "k6-probe-load-test"}, url: ${JSON.stringify(VALIDATION_URL)}}`,
    requestTimeout: REQUEST_TIMEOUT_MS,
  };
}

const params = (kind) => ({ timeout: HTTP_TIMEOUT, tags: { probe: kind } });

const isAnswered = (response) => {
  try {
    return response.status === 200 && response.json("outcome") === "OK";
  } catch (e) {
    return false;
  }
};

const checkProbe = (response, kind) => {
  if (kind.endsWith("no_worker")) {
    check(response, { "no worker: 404": (r) => r.status === 404 });
  } else {
    check(response, { "answered: 200 OK": isAnswered });
  }
};

const sendProbe = (probe, kind) => {
  const response = client.createProbe(probe, params(kind));
  checkProbe(response, kind);
  return response;
};

// `setup()` runs again on each pod restart: it only sends probes, which change no cluster state.
export function setup() {
  client.waitUntilReady();
  // The connector runtime may start after Camunda: send a probe until it answers.
  const waitSeconds = 10;
  while (true) {
    const response = client.createProbe(
      validationProbe(WORKER_PROBE_ID),
      params("setup"),
    );
    if (isAnswered(response)) {
      console.log(`A worker answers ${WORKER_PROBE_ID} ✅`);
      return;
    }
    console.error(
      `No answer to ${WORKER_PROBE_ID} yet (status ${response.status}), retrying in ${waitSeconds}s.`,
    );
    sleep(waitSeconds);
  }
}

export function steadyProbe() {
  sendProbe(validationProbe(WORKER_PROBE_ID), "worker");
}

export function noWorkerProbe() {
  sendProbe(
    validationProbe(noWorkerProbeId(exec.scenario.iterationInTest)),
    "no_worker",
  );
}

/* One user opening one diagram: one iteration per burst, each VU is a user. */
export async function burst() {
  const due =
    exec.scenario.startTime +
    exec.vu.iterationInScenario * BURST_INTERVAL_MINUTES * 60000 +
    Math.random() * BURST_WINDOW_SECONDS * 1000;
  const waitMs = due - Date.now();
  if (waitMs > 0) {
    sleep(waitMs / 1000);
  }

  let sent = 0;
  const lane = async () => {
    while (sent < BURST_PROBES) {
      const n = sent++;
      const noWorker = Math.random() < BURST_NO_WORKER_SHARE;
      const kind = noWorker ? "burst_no_worker" : "burst_worker";
      const probeId = noWorker ? noWorkerProbeId(n) : WORKER_PROBE_ID;
      const response = await client.createProbeAsync(
        validationProbe(probeId),
        params(kind),
      );
      checkProbe(response, kind);
    }
  };
  await Promise.all(Array.from({ length: BURST_IN_FLIGHT }, lane));
}

let emptyPollProbeIds;

/* An idle runtime: a long poll for probe IDs nobody creates probes for. */
export function emptyPoll() {
  if (emptyPollProbeIds === undefined) {
    // One set of IDs per poller, as each hybrid runtime has its own prefix.
    emptyPollProbeIds = Array.from(
      { length: EMPTY_POLL_IDS },
      (_, n) => `k6-empty-poll/${exec.vu.idInTest}/${n}`,
    );
  }
  const response = client.activateProbes(
    {
      probeIds: emptyPollProbeIds,
      worker: "k6-empty-poll",
      maxProbesToActivate: 10,
      requestTimeout: EMPTY_POLL_TIMEOUT_MS,
    },
    { timeout: `${EMPTY_POLL_TIMEOUT_MS + 5000}ms` },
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
