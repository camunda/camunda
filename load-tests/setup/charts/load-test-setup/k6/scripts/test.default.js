import { check, sleep } from "k6";

import { Client } from "./lib.camunda.js";
import { loadData } from "./lib.data.js";

// Module-level code runs once per VU, so each VU has its own client.
const client = new Client();

const FILENAME = "micro.bpmn";
const bpmn = loadData(FILENAME);

const DMN_RESOURCE_NAME = "small_decision";
const DMN_FILENAME = `${DMN_RESOURCE_NAME}.dmn`;
const dmn = loadData(DMN_FILENAME);

export const options = {
  // Give enough time for Camunda to be ready before continuing with the test.
  setupTimeout: "15m",
  scenarios: {
    /* Poll the topology endpoint to check whether the cluster is alive.
     * This is very basic, but should also work almost all the time. */
    topology: {
      exec: "checkTopology",
      executor: "constant-arrival-rate",
      duration: "60d",
      rate: 10,
      timeUnit: "1s",
      preAllocatedVUs: 10,
      maxVUs: 100,
    },
    deploy: {
      exec: "deploy",
      executor: "constant-arrival-rate",
      duration: "60d",
      rate: 1,
      timeUnit: "1s",
      preAllocatedVUs: 1,
      maxVUs: 20,
    },
    evaluateDMN: {
      exec: "evaluateDMN",
      executor: "constant-arrival-rate",
      duration: "60d",
      rate: 5,
      timeUnit: "1s",
      preAllocatedVUs: 5,
      maxVUs: 50,
    },
  },
};

// `setup()` runs again on each pod restart, and concurrently in every replica:
// deploying the same unchanged resource is deduplicated by Zeebe, which keeps it safe.
export function setup() {
  client.waitUntilReady();

  const retryInterval = 5; // seconds
  let setupDone = false;

  // Deploy the DMN file and wait for the decision definition evaluation to be ready.
  while (!setupDone) {
    try {
      let response = client.deploy(DMN_FILENAME, dmn);
      if (response.status !== 200) {
        throw new Error(
          `Deploy DMN file ${DMN_FILENAME} failed. Status: ${response.status}, Body: ${response.body}`,
        );
      }

      response = client.decisionDefinitionEvaluation(DMN_RESOURCE_NAME);
      if (response.status !== 200) {
        throw new Error(
          `Decision definition evaluation ${DMN_RESOURCE_NAME} failed. Status: ${response.status}, Body: ${response.body}`,
        );
      }

      setupDone = true;
    } catch (e) {
      console.error(
        `Failed to setup test. Retrying in ${retryInterval}s...`,
        e,
      );
      sleep(retryInterval);
    }
  }
}

export function checkTopology() {
  const response = client.topology();
  check(response, { "status is 200": (r) => r.status === 200 });
}

export function deploy() {
  /* Sanity check of the `/v2/deployments` API, not a load test: the same
   * unchanged resource is deployed on purpose, so Zeebe deduplicates it. */
  const response = client.deploy(FILENAME, bpmn);
  check(response, { "status is 200": (r) => r.status === 200 });
}

export function evaluateDMN() {
  const response = client.decisionDefinitionEvaluation(DMN_RESOURCE_NAME);
  check(response, { "status is 200": (r) => r.status === 200 });
}
