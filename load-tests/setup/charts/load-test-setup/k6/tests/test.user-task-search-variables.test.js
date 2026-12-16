// Unit tests for `scripts/test.user-task-search-variables.js`. The k6 modules are mocked, the
// Camunda client is real.
import { afterEach, describe, it, mock } from "node:test";
import assert from "node:assert/strict";
import {
  assertScenariosExecExportedFunctions,
  loadK6Module,
} from "./helpers.js";

const { script, http, sleep, respondWith, checkResults } = await loadK6Module(
  "../scripts/test.user-task-search-variables.js",
  { data: (name) => `<bpmn ${name}>` },
);

const count = (totalItems) => ({
  status: 200,
  json: () => ({ items: [], page: { totalItems } }),
});
const withVariables = (n) => ({
  status: 200,
  json: () => ({
    items: [{ variables: Array.from({ length: n }, () => ({})) }],
  }),
});

const sentRequests = () =>
  http.request.mock.calls.map(({ arguments: [method, url, body, params] }) => ({
    method,
    url,
    body: typeof body === "string" ? JSON.parse(body) : body,
    params,
  }));

const seconds = (duration) => script.parseDuration(duration);

afterEach(() => {
  mock.restoreAll();
});

describe("test.user-task-search-variables.js k6 test script", () => {
  it("should reference an exported function in every scenario", () => {
    assertScenariosExecExportedFunctions(script);
  });

  it("should run the phases one after the other with the default settings", () => {
    // given
    const settings = script.readSettings({});

    // when
    const scenarios = script.buildScenarios(settings);

    // then: quiet 15m, 3 single phases of 10m, then 15m per client level.
    const phases = Object.entries(scenarios)
      .filter(([name]) => name !== "probe")
      .map(([name, s]) => [name, s.vus, seconds(s.startTime) / 60]);
    assert.deepEqual(phases, [
      ["single_plain", 1, 15],
      ["single_realistic", 1, 25],
      ["single_limit", 1, 35],
      ["clients_4", 4, 45],
      ["clients_16", 16, 60],
      ["clients_64", 64, 75],
    ]);
    assert.equal(scenarios.clients_64.duration, "900s");
    assert.equal(scenarios.probe.startTime, undefined);
    assert.equal(scenarios.probe.rate, 1);
  });

  it("should take the durations, client levels and pool sizes from the environment", () => {
    // given
    const env = {
      QUIET: "1m",
      SINGLE: "30s",
      PLATEAU: "2m",
      CLIENTS: "2:8",
      REALISTIC_TASKS: "300",
      LIMIT_TASKS: "100",
    };

    // when
    const settings = script.readSettings(env);
    const scenarios = script.buildScenarios(settings);

    // then
    assert.equal(settings.realisticTasks, 300);
    assert.equal(settings.limitTasks, 100);
    assert.deepEqual(
      Object.keys(scenarios).filter((name) => name.startsWith("clients_")),
      ["clients_2", "clients_8"],
    );
    assert.equal(seconds(scenarios.clients_2.startTime), 60 + 3 * 30);
    assert.equal(seconds(scenarios.clients_8.startTime), 60 + 3 * 30 + 120);
  });

  it("should run the clients phase without variables, under other names, when CLIENTS_VARIABLES is false", () => {
    // given
    const env = { CLIENTS: "4:256", CLIENTS_VARIABLES: "false" };

    // when
    const scenarios = script.buildScenarios(script.readSettings(env));

    // then: the single phases are unchanged, the clients phases search the limit pool plainly.
    assert.equal(scenarios.single_limit.exec, "searchLimit");
    assert.deepEqual(
      Object.entries(scenarios)
        .filter(([name]) => name.startsWith("plain_clients_"))
        .map(([name, s]) => [name, s.exec, s.vus]),
      [
        ["plain_clients_4", "searchLimitPlain", 4],
        ["plain_clients_256", "searchLimitPlain", 256],
      ],
    );
    assert.equal(scenarios.clients_4, undefined);
  });

  it("should reject invalid settings", () => {
    assert.throws(
      () => script.readSettings({ CLIENTS_VARIABLES: "no" }),
      /Invalid CLIENTS_VARIABLES/,
    );
    assert.throws(() => script.parseClientLevels("4,16"), /Invalid CLIENTS/);
    assert.throws(() => script.parseClientLevels("0:4"), /Invalid CLIENTS/);
    assert.throws(() => script.parseDuration("15"), /Invalid duration/);
    assert.throws(
      () => script.readSettings({ LIMIT_TASKS: "50" }),
      /Invalid LIMIT_TASKS/,
    );
  });

  it("should generate limit values of 8,189 CJK characters, the same for the same seed", () => {
    // when
    const first = script.limitVariables(script.randomGenerator(7));
    const again = script.limitVariables(script.randomGenerator(7));
    const other = script.limitVariables(script.randomGenerator(8));

    // then
    assert.deepEqual(Object.keys(first), script.LIMIT_NAMES);
    for (const value of Object.values(first)) {
      assert.equal(value.length, script.LIMIT_CHARS);
      assert.match(value, /^[一-鿿]+$/);
    }
    assert.deepEqual(first, again);
    assert.notEqual(first.limit0, other.limit0);
    // 8,189 characters plus the JSON quotes are exactly the 8,191-character preview.
    assert.equal(JSON.stringify(first.limit0).length, 8191);
  });

  it("should generate limit values of the requested size and reject sizes above the preview", () => {
    // when
    const small = script.limitVariables(script.randomGenerator(7), 1000);

    // then
    for (const value of Object.values(small)) {
      assert.equal(value.length, 1000);
    }
    assert.equal(script.readSettings({}).limitChars, script.LIMIT_CHARS);
    assert.equal(script.readSettings({ LIMIT_CHARS: "1000" }).limitChars, 1000);
    for (const invalid of ["0", "8190", "abc", "10.5"]) {
      assert.throws(
        () => script.readSettings({ LIMIT_CHARS: invalid }),
        /Invalid LIMIT_CHARS/,
      );
    }
  });

  it("should generate realistic values of 10 to 200 characters with the expected types", () => {
    // when
    const variables = script.realisticVariables(script.randomGenerator(3));

    // then
    assert.deepEqual(Object.keys(variables), script.REALISTIC_NAMES);
    assert.equal(typeof variables.amount, "number");
    assert.equal(typeof variables.address, "object");
    assert.ok(Array.isArray(variables.tags));
    for (const value of Object.values(variables)) {
      const length = JSON.stringify(value).length;
      assert.ok(length >= 5 && length <= 202, `${length}: ${value}`);
    }
  });

  it("should create only the missing instances and wait until the pools are searchable", () => {
    // given: 98 of 100 realistic tasks exist, all 100 limit tasks exist.
    globalThis.__ENV.REALISTIC_TASKS = "100";
    globalThis.__ENV.LIMIT_TASKS = "100";
    respondWith(
      { status: 200 }, // topology
      { status: 200 }, // deploy realistic
      count(98),
      { status: 200 }, // create
      { status: 503 }, // create, retried
      { status: 200 }, // create
      count(99), // the last one is not exported yet
      count(100),
      { status: 200 }, // deploy limit
      count(100),
      withVariables(10),
      withVariables(10),
    );

    // when
    const data = script.setup();

    // then
    assert.deepEqual(data, { realisticTasks: 100, limitTasks: 100 });
    const creates = sentRequests().filter((r) =>
      r.url.endsWith("/v2/process-instances"),
    );
    assert.equal(creates.length, 3);
    assert.equal(creates[0].body.processDefinitionId, "k6-ut-vars-realistic");
    assert.deepEqual(
      Object.keys(creates[0].body.variables),
      script.REALISTIC_NAMES,
    );
    assert.deepEqual(
      sleep.mock.calls.map((c) => c.arguments[0]),
      [1, 10],
    );
  });

  it("should fail the setup if the search does not return the variables", () => {
    // given
    globalThis.__ENV.REALISTIC_TASKS = "100";
    globalThis.__ENV.LIMIT_TASKS = "100";
    respondWith(
      { status: 200 },
      { status: 200 },
      count(100),
      { status: 200 },
      count(100),
      withVariables(0),
    );

    // when / then
    assert.throws(
      () => script.setup(),
      /realistic search did not return 10 variables/,
    );
  });

  it("should search a random page of the pool with the named variables, without reading the body", () => {
    // given
    // Just below 1: the last page of the pool.
    mock.method(Math, "random", () => 0.9999999);
    respondWith({ status: 200 }, { status: 500 });

    // when
    script.searchLimit({ realisticTasks: 10000, limitTasks: 2000 });
    script.searchRealistic({ realisticTasks: 20000, limitTasks: 2000 });

    // then
    const [limit, realistic] = sentRequests();
    assert.equal(limit.url, "http://camunda:8080/v2/user-tasks/search");
    assert.deepEqual(limit.body.filter, {
      processDefinitionId: "k6-ut-vars-limit",
      state: "CREATED",
    });
    assert.deepEqual(limit.body.page, { from: 1900, limit: 100 });
    assert.deepEqual(limit.body.includeVariables, script.LIMIT_NAMES);
    assert.equal(limit.params.responseType, "none");
    // The offset stays within the Elasticsearch result window of 10,000.
    assert.deepEqual(realistic.body.page, { from: 9900, limit: 100 });
    assert.deepEqual(checkResults(), [true, false]);
  });

  it("should search without variables in the plain search and the probe", () => {
    // given
    mock.method(Math, "random", () => 0);

    // when
    script.searchPlain({ realisticTasks: 10000, limitTasks: 2000 });
    script.probe({ realisticTasks: 10000, limitTasks: 2000 });

    // then
    const [plain, probe] = sentRequests();
    assert.equal(plain.body.includeVariables, undefined);
    assert.deepEqual(plain.body.page, { from: 0, limit: 100 });
    assert.equal(probe.body.includeVariables, undefined);
    assert.equal(probe.body.page.limit, 50);
    assert.equal(probe.body.filter.processDefinitionId, "k6-ut-vars-realistic");
  });

  it("should search the same limit pages without variables in the plain clients search", () => {
    // given
    mock.method(Math, "random", () => 0);

    // when
    script.searchLimitPlain({ realisticTasks: 10000, limitTasks: 2000 });

    // then
    const [plain] = sentRequests();
    assert.equal(plain.body.filter.processDefinitionId, "k6-ut-vars-limit");
    assert.equal(plain.body.includeVariables, undefined);
    assert.deepEqual(plain.body.page, { from: 0, limit: 100 });
  });
});
