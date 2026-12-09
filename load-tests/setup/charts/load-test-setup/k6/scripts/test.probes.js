/* Load test of probes (`POST /v2/probes`) against the 2-second target (camunda/camunda#68875).
 *
 * The probes go to the connector runtime of the load test, which answers the probe IDs
 * `validate-configuration/<configuration ID>`: the runtime image must answer probes
 * (camunda/connectors#10996). Disabled by default: enable it with
 * `--set k6.tests.probes.enabled=true` on the load-test-setup chart.
 *
 * The phases run one after the other, from the start of the test (after `setup()`):
 *
 * 1. steady: from PROBE_START_MINUTES on and until the end, PROBE_STEADY_PER_MINUTE probes that a
 *    worker answers, and PROBE_NO_WORKER_PER_MINUTE probes that no worker polls for. With
 *    PROBE_HYBRID_PREFIX, also PROBE_STEADY_PER_MINUTE probes for a second runtime that answers
 *    `<PROBE_HYBRID_PREFIX><configuration ID>`.
 * 2. cold-secret, only with PROBE_SECRET_PREFIX: each probe references a secret no probe used
 *    before, `camunda.secrets.<PROBE_SECRET_PREFIX><n>`, so that the engine resolves it first. The
 *    steady probes then reference `camunda.secrets.<PROBE_SECRET_PREFIX>warm`, which stays cached.
 * 3. burst: diagrams opened in the Desktop Modeler. PROBE_BURST_COUNT times, PROBE_BURST_USERS
 *    users open a diagram within PROBE_BURST_WINDOW_SECONDS, and each sends PROBE_BURST_PROBES
 *    probes, at most PROBE_BURST_IN_FLIGHT at a time. A share PROBE_BURST_NO_WORKER_SHARE of them
 *    has no worker (a template no runtime validates), and holds engine state until its deadline.
 * 4. empty-poll: pollers that long-poll PROBE_EMPTY_POLL_IDS probe IDs nobody creates probes for,
 *    as idle runtimes do. One step of PROBE_EMPTY_POLL_STEP_MINUTES for each count in
 *    PROBE_EMPTY_POLLERS.
 *
 * Every probe tags its requests with `probe`: `worker`, `hybrid`, `no_worker`, `cold_secret`,
 * `burst_worker` or `burst_no_worker`. The p95 latency per kind and status comes from the
 * `k6_http_req_duration_seconds` native histogram.
 */
import { check, sleep } from "k6";
import exec from "k6/execution";

import { Client } from "./lib.camunda.js";

// Module-level code runs once per VU, so each VU has its own client.
const client = new Client();

const env = (name, defaultValue) => {
  const value = __ENV[name];
  return value === undefined || value === "" ? defaultValue : value;
};
const numberEnv = (name, defaultValue) => Number(env(name, defaultValue));

const validatePrefix = env("PROBE_VALIDATE_PREFIX", "validate-configuration/");
const configurationId = env(
  "PROBE_CONFIGURATION_ID",
  "io.camunda.connectors:rest-authentication:1",
);
// The validator calls this URL with the bearer token of the probe: the cluster's own API answers
// 401 quickly, so the answer is a FAILURE without any external system involved.
const validationUrl = env(
  "PROBE_VALIDATION_URL",
  `${__ENV.CAMUNDA_BASE_URL}/v2/topology`,
);
const hybridPrefix = env("PROBE_HYBRID_PREFIX", "");
const secretPrefix = env("PROBE_SECRET_PREFIX", "");
const requestTimeoutMs = numberEnv("PROBE_REQUEST_TIMEOUT_MS", 10000);
// 0 means the cluster's default timeout, which can be up to 30 s (spec, D18). Every client of
// `POST /v2/probes` waits at least that + 1 s (spec, section 10.1).
const maxWaitMs = (requestTimeoutMs > 0 ? requestTimeoutMs : 30000) + 1000;
const httpTimeout = `${maxWaitMs}ms`;

const startMinutes = numberEnv("PROBE_START_MINUTES", 10);
const steadyAloneMinutes = numberEnv("PROBE_STEADY_ALONE_MINUTES", 20);
const steadyPerMinute = numberEnv("PROBE_STEADY_PER_MINUTE", 60);
const noWorkerPerMinute = numberEnv("PROBE_NO_WORKER_PER_MINUTE", 12);
const coldSecretCount = numberEnv("PROBE_COLD_SECRET_COUNT", 120);
const coldSecretPerMinute = numberEnv("PROBE_COLD_SECRET_PER_MINUTE", 12);
const burstCount = numberEnv("PROBE_BURST_COUNT", 4);
const burstIntervalMinutes = numberEnv("PROBE_BURST_INTERVAL_MINUTES", 10);
const burstUsers = numberEnv("PROBE_BURST_USERS", 50);
const burstWindowSeconds = numberEnv("PROBE_BURST_WINDOW_SECONDS", 60);
const burstProbes = numberEnv("PROBE_BURST_PROBES", 10);
const burstInFlight = numberEnv("PROBE_BURST_IN_FLIGHT", 3);
const burstNoWorkerShare = numberEnv("PROBE_BURST_NO_WORKER_SHARE", 0.3);
// Empty turns the phase off, so only an unset variable takes the default.
const emptyPollers = (__ENV.PROBE_EMPTY_POLLERS ?? "20,100")
  .split(",")
  .map(Number)
  .filter((count) => count > 0);
const emptyPollIds = numberEnv("PROBE_EMPTY_POLL_IDS", 100);
const emptyPollStepMinutes = numberEnv("PROBE_EMPTY_POLL_STEP_MINUTES", 15);
const emptyPollTimeoutMs = numberEnv("PROBE_EMPTY_POLL_TIMEOUT_MS", 10000);

const workerProbeId = validatePrefix + configurationId;
const hybridProbeId = hybridPrefix + configurationId;
// Templates no runtime validates, as a diagram with templates of other connectors has.
const noWorkerProbeId = (n) =>
  `${validatePrefix}io.camunda.connectors:k6-no-worker-${n % 5}:1`;

// The minute each phase starts at, from the start of the test. A phase that is turned off has none.
export const timeline = (() => {
  let minute = startMinutes + steadyAloneMinutes;
  const next = (enabled, durationMinutes) => {
    if (!enabled) {
      return undefined;
    }
    const start = minute;
    minute += durationMinutes + 5;
    return start;
  };
  return {
    steady: startMinutes,
    coldSecret: next(
      secretPrefix !== "" && coldSecretCount > 0,
      Math.ceil(coldSecretCount / coldSecretPerMinute),
    ),
    burst: next(burstCount > 0, burstCount * burstIntervalMinutes),
    emptyPoll: next(
      emptyPollers.length > 0,
      emptyPollers.length * emptyPollStepMinutes,
    ),
    end: minute,
  };
})();

// Enough VUs for a rate of probes that each wait up to the HTTP timeout.
const arrivalRate = (perMinute, exec, startMinute, duration = "60d") => {
  const preAllocatedVUs = Math.ceil((perMinute / 60) * (maxWaitMs / 1000)) + 2;
  return {
    exec,
    executor: "constant-arrival-rate",
    rate: perMinute,
    timeUnit: "1m",
    startTime: `${startMinute}m`,
    duration,
    preAllocatedVUs,
    maxVUs: preAllocatedVUs * 4,
  };
};

const scenarios = {
  steady: arrivalRate(steadyPerMinute, "steadyProbe", timeline.steady),
  steadyNoWorker: arrivalRate(
    noWorkerPerMinute,
    "noWorkerProbe",
    timeline.steady,
  ),
};
if (hybridPrefix !== "") {
  scenarios.steadyHybrid = arrivalRate(
    steadyPerMinute,
    "hybridProbe",
    timeline.steady,
  );
}
if (timeline.coldSecret !== undefined) {
  scenarios.coldSecret = arrivalRate(
    coldSecretPerMinute,
    "coldSecretProbe",
    timeline.coldSecret,
    `${Math.ceil(coldSecretCount / coldSecretPerMinute)}m`,
  );
}
if (timeline.burst !== undefined) {
  scenarios.burst = {
    exec: "burst",
    executor: "per-vu-iterations",
    vus: burstUsers,
    iterations: burstCount,
    startTime: `${timeline.burst}m`,
    maxDuration: `${burstCount * burstIntervalMinutes + 5}m`,
  };
}
if (timeline.emptyPoll !== undefined) {
  scenarios.emptyPoll = {
    exec: "emptyPoll",
    executor: "ramping-vus",
    startTime: `${timeline.emptyPoll}m`,
    startVUs: 0,
    stages: [
      ...emptyPollers.flatMap((pollers) => [
        { duration: "10s", target: pollers },
        { duration: `${emptyPollStepMinutes}m`, target: pollers },
      ]),
      { duration: "10s", target: 0 },
    ],
    // Let a held poll end on its own instead of being cut.
    gracefulRampDown: `${Math.ceil(emptyPollTimeoutMs / 1000) + 5}s`,
  };
}

export const options = {
  // Give enough time for Camunda and the connector runtime to be ready before continuing.
  setupTimeout: "30m",
  scenarios,
};

const literal = (value) => JSON.stringify(value);

/* A probe for the REST authentication validator, with a bearer token taken from `tokenExpression`. */
export function validationProbe(probeId, tokenExpression) {
  return {
    probeId,
    input: `={authentication: {type: "bearer", token: ${tokenExpression}}, url: ${literal(validationUrl)}}`,
    requestTimeout: requestTimeoutMs,
  };
}

const steadyToken = () =>
  secretPrefix === ""
    ? literal("k6-probe-load-test")
    : `camunda.secrets.${secretPrefix}warm`;

const params = (kind) => ({ timeout: httpTimeout, tags: { probe: kind } });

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

/* Sends a probe until a worker answers it: the connector runtime may start after Camunda. */
function waitForAnswer(probeId) {
  const waitSeconds = 10;
  while (true) {
    const response = client.createProbe(
      validationProbe(probeId, steadyToken()),
      params("setup"),
    );
    if (isAnswered(response)) {
      console.log(`A worker answers ${probeId} ✅`);
      return;
    }
    console.error(
      `No answer to ${probeId} yet (status ${response.status}), retrying in ${waitSeconds}s.`,
    );
    sleep(waitSeconds);
  }
}

// `setup()` runs again on each pod restart: it only sends probes, which change no cluster state.
export function setup() {
  console.log(
    `Probes: worker ${workerProbeId}, hybrid ${hybridPrefix === "" ? "none" : hybridProbeId}, ` +
      `secrets ${secretPrefix === "" ? "none" : secretPrefix}, requestTimeout ${requestTimeoutMs} ms, ` +
      `phases (minutes from the start of the test) ${JSON.stringify(timeline)}`,
  );
  client.waitUntilReady();
  waitForAnswer(workerProbeId);
  if (hybridPrefix !== "") {
    waitForAnswer(hybridProbeId);
  }
}

export function steadyProbe() {
  sendProbe(validationProbe(workerProbeId, steadyToken()), "worker");
}

export function hybridProbe() {
  sendProbe(validationProbe(hybridProbeId, steadyToken()), "hybrid");
}

export function noWorkerProbe() {
  sendProbe(
    validationProbe(
      noWorkerProbeId(exec.scenario.iterationInTest),
      steadyToken(),
    ),
    "no_worker",
  );
}

export function coldSecretProbe() {
  const n = exec.scenario.iterationInTest;
  if (n >= coldSecretCount) {
    return;
  }
  sendProbe(
    validationProbe(workerProbeId, `camunda.secrets.${secretPrefix}${n}`),
    "cold_secret",
  );
}

/* One user opening one diagram: one iteration per burst, each VU is a user. */
export async function burst() {
  const due =
    exec.scenario.startTime +
    exec.vu.iterationInScenario * burstIntervalMinutes * 60000 +
    Math.random() * burstWindowSeconds * 1000;
  const waitMs = due - Date.now();
  if (waitMs > 0) {
    sleep(waitMs / 1000);
  }

  let sent = 0;
  const lane = async () => {
    while (sent < burstProbes) {
      const n = sent++;
      const noWorker = Math.random() < burstNoWorkerShare;
      const kind = noWorker ? "burst_no_worker" : "burst_worker";
      const probeId = noWorker ? noWorkerProbeId(n) : workerProbeId;
      const response = await client.createProbeAsync(
        validationProbe(probeId, steadyToken()),
        params(kind),
      );
      checkProbe(response, kind);
    }
  };
  await Promise.all(Array.from({ length: burstInFlight }, lane));
}

let emptyPollProbeIds;

/* An idle runtime: a long poll for probe IDs nobody creates probes for. */
export function emptyPoll() {
  if (emptyPollProbeIds === undefined) {
    // One set of IDs per poller, as each hybrid runtime has its own prefix.
    emptyPollProbeIds = Array.from(
      { length: emptyPollIds },
      (_, n) => `k6-empty-poll/${exec.vu.idInTest}/${n}`,
    );
  }
  const response = client.activateProbes(
    {
      probeIds: emptyPollProbeIds,
      worker: "k6-empty-poll",
      maxProbesToActivate: 10,
      requestTimeout: emptyPollTimeoutMs,
    },
    { timeout: `${emptyPollTimeoutMs + 5000}ms` },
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
