/* Measures the load of the selected variables in the user task search
 * (`POST /v2/user-tasks/search` with `includeVariables`, camunda/camunda#72356).
 *
 * The search reads the variables from secondary storage, so run it next to the `realistic`
 * scenario, once per secondary storage. Disabled by default: enable it with
 * `--set k6.tests.user-task-search-variables.enabled=true` on the load-test-setup chart.
 *
 * Setup deploys two models, each with one user task that nobody completes, and creates two pools
 * of instances (it only adds what is missing, so a restart reuses the pools):
 *
 * * realistic (`k6-ut-vars-realistic`): REALISTIC_TASKS tasks with 10 short variables
 *   (10 to 200 characters: strings, a number, a date, an object and an array);
 * * limit (`k6-ut-vars-limit`): LIMIT_TASKS tasks with 10 random CJK strings of 8,189 characters,
 *   which the exporters store as exactly the 8,191-character preview (with the JSON quotes).
 *
 * Then the phases run one after the other, in minutes after setup, with the defaults:
 *
 * 1. quiet, 0 to 15: only the probe runs. Baseline for the other phases.
 * 2. single, 15 to 45: 1 client searching without pause, 10 minutes each: 100 tasks without
 *    variables (`single_plain`), 100 realistic tasks x 10 names (`single_realistic`), 100 limit
 *    tasks x 10 names (`single_limit`).
 * 3. clients, 45 to 90: 4, 16, then 64 clients pulling 100 limit tasks x 10 names without pause,
 *    15 minutes each (`clients_4`, `clients_16`, `clients_64`). With CLIENTS_VARIABLES=false they
 *    pull the same pages without `includeVariables` (`plain_clients_4`, ...): the control that
 *    tells what the variables cost, and with more CLIENTS where the plain search starts to break.
 * 4. recovery, from 90 until the load test ends: only the probe runs.
 *
 * The probe (`probe`) is the "other search" of a task list: 50 realistic tasks without variables,
 * PROBE_RATE per second, for the whole test. Each request reads a random page of its pool, so the
 * reads do not all hit the same cached page. Setup logs the start time of each phase.
 *
 * The latency per phase comes from the `k6_http_req_duration_seconds` native histogram, by the
 * `scenario` tag. Responses are not parsed (`responseType: "none"`): a limit page is ~25 MB.
 *
 * Settings, as environment variables (`k6.tests.user-task-search-variables.env.<NAME>`):
 *
 * * REALISTIC_TASKS (default 10000), LIMIT_TASKS (default 2000): pool sizes, at least 100 each.
 * * LIMIT_CHARS (8189): characters of each limit variable, between 1 and 8189. A smaller value gives
 *   smaller pages for the same number of tasks. A pool keeps the size it was created with: use a
 *   fresh namespace, or a new process definition, when changing it.
 * * QUIET (15m), SINGLE (10m), PLATEAU (15m): phase durations, as `<number><s|m|h>`.
 * * CLIENTS (4:16:64): client counts of the clients phase, separated by colons (commas need
 *   escaping in Helm `--set`).
 * * CLIENTS_VARIABLES (true): `false` makes the clients phase search without `includeVariables`.
 * * PROBE_RATE (1): probe requests per second.
 * * SETUP_TIMEOUT (60m): how long setup may take to create the pools and wait for the export.
 */
import { check, sleep } from "k6";

import { Client } from "./lib.camunda.js";
import { loadData } from "./lib.data.js";

// Module-level code runs once per VU, so each VU has its own client.
const client = new Client();

export const REALISTIC = {
  name: "realistic",
  processDefinitionId: "k6-ut-vars-realistic",
  file: "k6-ut-vars-realistic.bpmn",
  seed: 1,
};
export const LIMIT = {
  name: "limit",
  processDefinitionId: "k6-ut-vars-limit",
  file: "k6-ut-vars-limit.bpmn",
  seed: 2,
};
const bpmn = {
  [REALISTIC.file]: loadData(REALISTIC.file),
  [LIMIT.file]: loadData(LIMIT.file),
};

// The largest page the search allows with `includeVariables`.
export const PAGE_SIZE = 100;
export const PROBE_PAGE_SIZE = 50;
// Elasticsearch and OpenSearch reject `from + limit` above their default `max_result_window`.
export const MAX_RESULT_WINDOW = 10000;

export const REALISTIC_NAMES = [
  "customerName",
  "orderId",
  "amount",
  "currency",
  "priority",
  "dueDate",
  "region",
  "description",
  "address",
  "tags",
];
export const LIMIT_NAMES = Array.from({ length: 10 }, (_, i) => `limit${i}`);
// 8,189 characters plus the two JSON quotes are the 8,191-character preview: the exporters store
// the whole value as the preview, with no full value.
export const LIMIT_CHARS = 8189;

const WAIT_SECONDS = 10;

/* Parse a duration such as `90s`, `15m` or `2h` into seconds. */
export function parseDuration(text) {
  const match = /^(\d+)([smh])$/.exec(text);
  if (!match) {
    throw new Error(
      `Invalid duration "${text}": expected a number and s, m or h, e.g. 15m`,
    );
  }
  return Number(match[1]) * { s: 1, m: 60, h: 3600 }[match[2]];
}

/* Parse colon-separated client counts, e.g. `4:16:64`. */
export function parseClientLevels(text) {
  const levels = text.split(":");
  if (!levels.every((level) => /^[1-9]\d*$/.test(level))) {
    throw new Error(
      `Invalid CLIENTS "${text}": expected positive integers separated by colons, e.g. 4:16:64`,
    );
  }
  return levels.map(Number);
}

function parsePoolSize(env, name, fallback) {
  const size = Number(env[name] || fallback);
  if (!Number.isInteger(size) || size < PAGE_SIZE) {
    throw new Error(`Invalid ${name} "${env[name]}": at least ${PAGE_SIZE}`);
  }
  return size;
}

function parseLimitChars(env) {
  const chars = Number(env.LIMIT_CHARS || LIMIT_CHARS);
  if (!Number.isInteger(chars) || chars < 1 || chars > LIMIT_CHARS) {
    throw new Error(
      `Invalid LIMIT_CHARS "${env.LIMIT_CHARS}": expected an integer from 1 to ${LIMIT_CHARS}`,
    );
  }
  return chars;
}

/* Parse a `true` or `false` setting. */
function parseBoolean(env, name, fallback) {
  const text = env[name] || fallback;
  if (text !== "true" && text !== "false") {
    throw new Error(`Invalid ${name} "${text}": expected true or false`);
  }
  return text === "true";
}

export function readSettings(env) {
  return {
    realisticTasks: parsePoolSize(env, "REALISTIC_TASKS", "10000"),
    limitTasks: parsePoolSize(env, "LIMIT_TASKS", "2000"),
    limitChars: parseLimitChars(env),
    quiet: parseDuration(env.QUIET || "15m"),
    single: parseDuration(env.SINGLE || "10m"),
    plateau: parseDuration(env.PLATEAU || "15m"),
    clients: parseClientLevels(env.CLIENTS || "4:16:64"),
    clientsVariables: parseBoolean(env, "CLIENTS_VARIABLES", "true"),
    probeRate: Number(env.PROBE_RATE || "1"),
    setupTimeout: env.SETUP_TIMEOUT || "60m",
  };
}

/* The scenarios of the phases, and when each starts in seconds after setup. */
export function buildScenarios(settings) {
  const scenarios = {
    probe: {
      exec: "probe",
      executor: "constant-arrival-rate",
      // As long as the longest benchmark we run: the probe also covers the recovery.
      duration: "60d",
      rate: settings.probeRate,
      timeUnit: "1s",
      preAllocatedVUs: 2,
      maxVUs: 20,
    },
  };
  const phases = [
    ["single_plain", "searchPlain", 1, settings.single],
    ["single_realistic", "searchRealistic", 1, settings.single],
    ["single_limit", "searchLimit", 1, settings.single],
    ...settings.clients.map((vus) => [
      `${settings.clientsVariables ? "clients" : "plain_clients"}_${vus}`,
      settings.clientsVariables ? "searchLimit" : "searchLimitPlain",
      vus,
      settings.plateau,
    ]),
  ];
  let start = settings.quiet;
  for (const [name, exec, vus, duration] of phases) {
    scenarios[name] = {
      exec,
      executor: "constant-vus",
      vus,
      duration: `${duration}s`,
      startTime: `${start}s`,
    };
    start += duration;
  }
  return scenarios;
}

const settings = readSettings(__ENV);

export const options = {
  setupTimeout: settings.setupTimeout,
  scenarios: buildScenarios(settings),
};

/* A pseudo-random generator from a seed (mulberry32), so that the values are the same on every
 * run, but differ between tasks: store compression can't shrink repeated values. */
export function randomGenerator(seed) {
  let state = seed >>> 0;
  return () => {
    state = (state + 0x6d2b79f5) >>> 0;
    let t = state;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function randomInt(random, min, max) {
  return min + Math.floor(random() * (max - min + 1));
}

const WORDS =
  "order invoice payment refund customer delivery delayed urgent review contract approval claim damage replacement warranty address".split(
    " ",
  );

function words(random, minLength, maxLength) {
  const length = randomInt(random, minLength, maxLength);
  let text = "";
  while (text.length < length) {
    text += (text ? " " : "") + WORDS[randomInt(random, 0, WORDS.length - 1)];
  }
  return text.slice(0, length);
}

/* 10 short variables, as a task list would show them. */
export function realisticVariables(random) {
  return {
    customerName: words(random, 10, 40),
    orderId: `ORD-${randomInt(random, 100000, 999999)}`,
    amount: randomInt(random, 100, 1000000) / 100,
    currency: ["EUR", "USD", "GBP"][randomInt(random, 0, 2)],
    priority: ["low", "medium", "high"][randomInt(random, 0, 2)],
    dueDate: new Date(
      Date.UTC(2027, randomInt(random, 0, 11), randomInt(random, 1, 28)),
    ).toISOString(),
    region: words(random, 10, 20),
    description: words(random, 100, 200),
    address: {
      street: words(random, 10, 30),
      city: words(random, 5, 15),
      zip: String(randomInt(random, 10000, 99999)),
    },
    tags: [words(random, 4, 10), words(random, 4, 10), words(random, 4, 10)],
  };
}

/* A string of random CJK characters (U+4E00 to U+9FFF), 3 bytes each in UTF-8. */
export function cjkString(random, length) {
  const parts = [];
  // `String.fromCharCode` with too many arguments can overflow the stack: build it in chunks.
  for (let offset = 0; offset < length; offset += 1024) {
    const codes = [];
    for (let i = offset; i < Math.min(length, offset + 1024); i++) {
      codes.push(0x4e00 + Math.floor(random() * (0x9fff - 0x4e00 + 1)));
    }
    parts.push(String.fromCharCode(...codes));
  }
  return parts.join("");
}

/* 10 variables at the preview limit, or of `chars` characters. */
export function limitVariables(random, chars = LIMIT_CHARS) {
  return Object.fromEntries(
    LIMIT_NAMES.map((name) => [name, cjkString(random, chars)]),
  );
}

const variablesOf = {
  [REALISTIC.name]: realisticVariables,
  [LIMIT.name]: limitVariables,
};

function openTasksQuery(pool) {
  return { processDefinitionId: pool.processDefinitionId, state: "CREATED" };
}

/* The number of open user tasks of the pool that the search returns. */
function countOpenTasks(pool) {
  while (true) {
    const response = client.searchUserTasks({
      filter: openTasksQuery(pool),
      page: { limit: 1 },
    });
    if (response.status === 200) {
      return response.json().page.totalItems;
    }
    console.error(
      `Unable to count the ${pool.name} user tasks (will retry in ${WAIT_SECONDS}s), got HTTP status=${response.status}`,
    );
    sleep(WAIT_SECONDS);
  }
}

function deploy(pool) {
  // Zeebe deduplicates the deployment when the model is unchanged.
  while (true) {
    const response = client.deploy(pool.file, bpmn[pool.file]);
    if (response.status === 200) {
      return;
    }
    console.error(
      `Unable to deploy ${pool.file} (will retry in ${WAIT_SECONDS}s), got HTTP status=${response.status}`,
    );
    sleep(WAIT_SECONDS);
  }
}

/* Create the missing instances of the pool, then wait until all its tasks are searchable. A task
 * created just before a restart may not be searchable yet: the pool can end up slightly larger. */
function fillPool(pool, size, limitChars) {
  deploy(pool);
  const existing = countOpenTasks(pool);
  const missing = size - existing;
  console.log(
    `Pool ${pool.name}: found ${existing} open user tasks, will create ${Math.max(missing, 0)} instances to reach ${size}.`,
  );

  // A new seed per start, so that a restart does not create the same values again.
  const random = randomGenerator(pool.seed * 1000003 + existing);
  for (let created = 0; created < missing;) {
    const response = client.createProcessInstance(
      pool.processDefinitionId,
      variablesOf[pool.name](random, limitChars),
    );
    if (response.status !== 200) {
      console.error(
        `Unable to create a ${pool.name} instance (will retry in 1s), got HTTP status=${response.status}`,
      );
      sleep(1);
      continue;
    }
    created++;
    if (created % 1000 === 0) {
      console.log(`Pool ${pool.name}: created ${created}/${missing}.`);
    }
  }

  let searchable = missing > 0 ? countOpenTasks(pool) : existing;
  while (searchable < size) {
    console.log(
      `Pool ${pool.name}: ${searchable}/${size} user tasks searchable (will retry in ${WAIT_SECONDS}s).`,
    );
    sleep(WAIT_SECONDS);
    searchable = countOpenTasks(pool);
  }
  console.log(`Pool ${pool.name}: ${searchable} user tasks searchable.`);
  return searchable;
}

/* Fail early if the search doesn't return the variables, e.g. on a version without
 * `includeVariables`: every phase would measure the wrong thing. */
function assertVariablesReturned(pool, names) {
  const response = client.searchUserTasks({
    filter: openTasksQuery(pool),
    page: { limit: 1 },
    includeVariables: names,
  });
  const variables =
    response.status === 200 ? response.json().items[0].variables : undefined;
  if (!variables || variables.length !== names.length) {
    throw new Error(
      `The ${pool.name} search did not return ${names.length} variables: HTTP status=${response.status}, variables=${variables && variables.length}`,
    );
  }
}

function logPhases(scenarios) {
  const now = Date.now();
  const lines = Object.entries(scenarios)
    .filter(([, scenario]) => scenario.startTime)
    .map(([name, scenario]) => {
      const start = now + parseDuration(scenario.startTime) * 1000;
      const end = start + parseDuration(scenario.duration) * 1000;
      return `${name}: ${new Date(start).toISOString()} to ${new Date(end).toISOString()}`;
    });
  console.log(`Phases (UTC), the probe runs throughout:\n${lines.join("\n")}`);
}

// `setup()` runs again on each pod restart: it only creates what is missing. Run 1 replica.
export function setup() {
  // Read again: unit tests set the environment after the module is loaded.
  const current = readSettings(__ENV);
  client.waitUntilReady();

  const data = {
    realisticTasks: fillPool(REALISTIC, current.realisticTasks),
    limitTasks: fillPool(LIMIT, current.limitTasks, current.limitChars),
  };
  assertVariablesReturned(REALISTIC, REALISTIC_NAMES);
  assertVariablesReturned(LIMIT, LIMIT_NAMES);

  logPhases(buildScenarios(current));
  return data;
}

function search(pool, poolSize, pageSize, names) {
  const query = {
    filter: openTasksQuery(pool),
    sort: [{ field: "creationDate", order: "ASC" }],
    page: {
      from: Math.floor(
        Math.random() * (Math.min(poolSize, MAX_RESULT_WINDOW) - pageSize + 1),
      ),
      limit: pageSize,
    },
  };
  if (names) {
    query.includeVariables = names;
  }
  // The body is not read: a page of limit tasks is ~25 MB, which k6 would hold in memory per VU.
  const response = client.searchUserTasks(query, { responseType: "none" });
  check(response, { "status is 200": (r) => r.status === 200 });
}

export function searchPlain(data) {
  search(REALISTIC, data.realisticTasks, PAGE_SIZE);
}

export function searchRealistic(data) {
  search(REALISTIC, data.realisticTasks, PAGE_SIZE, REALISTIC_NAMES);
}

export function searchLimit(data) {
  search(LIMIT, data.limitTasks, PAGE_SIZE, LIMIT_NAMES);
}

export function searchLimitPlain(data) {
  search(LIMIT, data.limitTasks, PAGE_SIZE);
}

export function probe(data) {
  search(REALISTIC, data.realisticTasks, PROBE_PAGE_SIZE);
}
