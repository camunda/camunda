/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.client;

import static io.camunda.it.util.TestHelper.waitForUserTask;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.DeployResourceCommandStep1.DeployResourceCommandStep2;
import io.camunda.client.api.search.response.Incident;
import io.camunda.client.api.search.response.ProcessInstanceCallHierarchyEntryResponse;
import io.camunda.qa.util.multidb.MultiDbTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/**
 * REPRO for issue 73251, the call-tree side: the process instance and incident tree paths hold one
 * {@code PI_<process instance>/FN_<call activity id>/FNI_<call activity instance>} group per call
 * activity. When the path exceeds the limit, the exporter drops middle groups (or cuts the end).
 *
 * <p>The real limit is the RDBMS column size (8191). This class lowers it to 80 characters with the
 * test-only system property {@code camunda.test.treePath.maxLength}, which has to be a JVM argument
 * of the test run, for example {@code -Djvm.test.extra.args=-Dcamunda.test.treePath.maxLength=80}.
 * With 16-digit keys and 1-character element ids, the path of a process instance that is {@code d}
 * calls away from the root is {@code 19 + 46 * d} characters: 65 for 1 call (fits), 111 for 2 calls
 * (cut). An incident path adds 26 characters.
 *
 * <p>Chains are written root to leaf, for example {@code a -> b -> c} = the root {@code a} calls
 * {@code b}, which calls {@code c}.
 */
@MultiDbTest
class CallTreePathLimitIT {

  private static final String MAX_LENGTH_PROPERTY = "camunda.test.treePath.maxLength";

  private static CamundaClient camundaClient;

  // ---------------------------------------------------------------- call-hierarchy

  /**
   * Endpoint: {@code GET /v2/process-instances/{processInstanceKey}/call-hierarchy}
   *
   * <p>Chain a -> b, hierarchy of b: the path of b is {@code PI_a/FN_c/FNI_x/PI_b} (65 characters),
   * it fits and the answer is [a, b].
   */
  @Test
  void callHierarchyReturnsAllParents_succeeds() {
    final var keys = startChain(2, false);

    final var hierarchy = callHierarchyKeys(keys.getLast());

    assertThat(hierarchy).containsExactlyElementsOf(keys);
  }

  /**
   * Endpoint: {@code GET /v2/process-instances/{processInstanceKey}/call-hierarchy}
   *
   * <p>Chain a -> b -> c, hierarchy of c, expected [a, b, c]. The path of c is cut, the middle
   * group {@code PI_b/FN_c/FNI_y} is dropped, so the process instance b is missing from the answer.
   * What happens depends on the store:
   *
   * <ul>
   *   <li>RDBMS (H2): the request succeeds (HTTP 200) but returns [a, c]: b is missing, so the
   *       assertion fails.
   *   <li>Elasticsearch: not affected, the test passes: the answer is [a, b, c] (that store does
   *       not cut this path).
   * </ul>
   */
  @Test
  void callHierarchyReturnsAllParents_fails() {
    assertTreePathLimitIsConfigured();
    final var keys = startChain(3, false);

    final var hierarchy = callHierarchyKeys(keys.getLast());

    assertThat(hierarchy).containsExactlyElementsOf(keys);
  }

  // ---------------------------------------------------------------- process instance incidents

  /**
   * Endpoint: {@code POST /v2/process-instances/{processInstanceKey}/incidents/search}
   *
   * <p>Chain a -> b, incident in b, search by the parent a. The search is "incident path starts
   * with the path of a" ({@code PI_a}), and the cut incident path still starts with it, so the
   * incident is found.
   */
  @Test
  void incidentsOfProcessInstanceIncludeChildIncident_succeeds() {
    final var keys = startChain(2, true);
    final var incident = waitForIncident(keys.getLast());

    final var found = incidentKeysOfProcessInstance(keys.getFirst());

    assertThat(found).contains(incident.getIncidentKey());
  }

  /**
   * Endpoint: {@code POST /v2/process-instances/{processInstanceKey}/incidents/search}
   *
   * <p>Chain a -> b -> c, incident in c, search by the parent b. The search is "incident path
   * starts with the path of b" ({@code PI_a/FN_c/FNI_x/PI_b}), but the stored incident path no
   * longer has the group of b, so the incident of its own child is not found. What happens depends
   * on the store:
   *
   * <ul>
   *   <li>RDBMS (H2): the request succeeds (HTTP 200) but returns an empty list, the incident is
   *       not found, so the assertion fails.
   *   <li>Elasticsearch: not affected, the test passes: the incident is found (that store does not
   *       cut the incident path).
   * </ul>
   */
  @Test
  void incidentsOfProcessInstanceIncludeChildIncident_fails() {
    assertTreePathLimitIsConfigured();
    final var keys = startChain(3, true);
    final var incident = waitForIncident(keys.getLast());

    final var found = incidentKeysOfProcessInstance(keys.get(1));

    assertThat(found).contains(incident.getIncidentKey());
  }

  // ---------------------------------------------------------------- element instance incidents

  /**
   * Endpoint: {@code POST /v2/element-instances/{elementInstanceKey}/incidents/search}
   *
   * <p>Single process, incident on its task, search by the key of that task. The incident path is
   * {@code PI_a/FN_f/FNI_f} (45 characters), it fits, and the search for "path contains FNI_ and
   * the element key" finds it.
   */
  @Test
  void incidentsOfElementInstanceIncludeItsIncident_succeeds() {
    final var keys = startChain(1, true);
    final var incident = waitForIncident(keys.getLast());

    final var found = incidentKeysOfElementInstance(incident.getElementInstanceKey());

    assertThat(found).contains(incident.getIncidentKey());
  }

  /**
   * Endpoint: {@code POST /v2/element-instances/{elementInstanceKey}/incidents/search}
   *
   * <p>Chain a -> b, incident on the task of b, search by the key of that task. The incident path
   * is 91 characters and is cut, and the cut falls inside the last key, so "path contains FNI_ and
   * the task key" does not match. What happens depends on the store:
   *
   * <ul>
   *   <li>RDBMS (H2): the request succeeds (HTTP 200) but returns an empty list, the incident is
   *       not found, so the assertion fails.
   *   <li>Elasticsearch: not affected, the test passes: the incident is found (that store does not
   *       cut the incident path).
   * </ul>
   */
  @Test
  void incidentsOfElementInstanceIncludeItsIncident_fails() {
    assertTreePathLimitIsConfigured();
    final var keys = startChain(2, true);
    final var incident = waitForIncident(keys.getLast());

    final var found = incidentKeysOfElementInstance(incident.getElementInstanceKey());

    assertThat(found).contains(incident.getIncidentKey());
  }

  // ---------------------------------------------------------------- helpers

  /**
   * The exporters read the limit when they start, so setting it inside the test is too late: it has
   * to be a JVM argument of the test run.
   */
  private static void assertTreePathLimitIsConfigured() {
    assertThat(System.getProperty(MAX_LENGTH_PROPERTY))
        .as(
            "%s must be 80 for this repro. Run the test with the JVM argument"
                + " -D%s=80, e.g. -Djvm.test.extra.args=-D%s=80",
            MAX_LENGTH_PROPERTY, MAX_LENGTH_PROPERTY, MAX_LENGTH_PROPERTY)
        .isEqualTo("80");
  }

  private static List<Long> callHierarchyKeys(final long processInstanceKey) {
    return camundaClient
        .newProcessInstanceGetCallHierarchyRequest(processInstanceKey)
        .send()
        .join()
        .stream()
        .map(ProcessInstanceCallHierarchyEntryResponse::getProcessInstanceKey)
        .toList();
  }

  private static List<Long> incidentKeysOfProcessInstance(final long processInstanceKey) {
    return camundaClient
        .newIncidentsByProcessInstanceSearchRequest(processInstanceKey)
        .send()
        .join()
        .items()
        .stream()
        .map(Incident::getIncidentKey)
        .toList();
  }

  private static List<Long> incidentKeysOfElementInstance(final long elementInstanceKey) {
    return camundaClient
        .newIncidentsByElementInstanceSearchRequest(elementInstanceKey)
        .send()
        .join()
        .items()
        .stream()
        .map(Incident::getIncidentKey)
        .toList();
  }

  private static Incident waitForIncident(final long processInstanceKey) {
    final var found = new ArrayList<Incident>();
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () -> {
              found.clear();
              found.addAll(
                  camundaClient
                      .newIncidentSearchRequest()
                      .filter(f -> f.processInstanceKey(processInstanceKey))
                      .send()
                      .join()
                      .items());
              assertThat(found).isNotEmpty();
            });
    return found.getFirst();
  }

  /**
   * Deploys and starts a chain of {@code length} processes where each one calls the next, and
   * returns the process instance keys from the root to the leaf. The leaf has a gateway that fails
   * on purpose when {@code failingLeaf} is set (an incident), otherwise it waits at a user task. A
   * chain of 1 is a single process.
   */
  private static List<Long> startChain(final int length, final boolean failingLeaf) {
    final var prefix = "treepath-call-" + System.nanoTime();
    final var ids = new ArrayList<String>();
    for (int i = 0; i < length; i++) {
      ids.add(prefix + "-p" + i);
    }

    DeployResourceCommandStep2 deploy = null;
    for (int i = 0; i < length; i++) {
      final var called = i < length - 1 ? ids.get(i + 1) : null;
      final var xml = process(ids.get(i), called, failingLeaf);
      deploy =
          deploy == null
              ? camundaClient
                  .newDeployResourceCommand()
                  .addResourceStringUtf8(xml, ids.get(i) + ".bpmn")
              : deploy.addResourceStringUtf8(xml, ids.get(i) + ".bpmn");
    }
    deploy.send().join();

    camundaClient
        .newCreateInstanceCommand()
        .bpmnProcessId(ids.get(0))
        .latestVersion()
        .send()
        .join();

    final var keys = new ArrayList<Long>();
    for (final var id : ids) {
      final var key = new ArrayList<Long>();
      Awaitility.await()
          .atMost(Duration.ofSeconds(60))
          .untilAsserted(
              () -> {
                key.clear();
                camundaClient
                    .newProcessInstanceSearchRequest()
                    .filter(f -> f.processDefinitionId(id))
                    .send()
                    .join()
                    .items()
                    .forEach(p -> key.add(p.getProcessInstanceKey()));
                assertThat(key).hasSize(1);
              });
      keys.add(key.getFirst());
    }
    if (!failingLeaf) {
      // the leaf waits at a user task: wait until it is there, so the chain is fully exported
      waitForUserTask(camundaClient, f -> f.processInstanceKey(keys.getLast()));
    }
    return keys;
  }

  /**
   * One process: start, then a call activity {@code c}, a failing gateway {@code f} or a user task.
   */
  private static String process(
      final String processId, final String calledProcessId, final boolean failingLeaf) {
    final String element;
    final String elementId;
    if (calledProcessId != null) {
      elementId = "c";
      element =
          "<bpmn:callActivity id=\"c\"><bpmn:extensionElements>"
              + "<zeebe:calledElement processId=\""
              + calledProcessId
              + "\" propagateAllChildVariables=\"false\"/>"
              + "</bpmn:extensionElements></bpmn:callActivity>";
    } else if (failingLeaf) {
      // an exclusive gateway whose only outgoing flow has a false condition and there is no
      // default flow: the engine raises an incident on the gateway
      elementId = "f";
      element = "<bpmn:exclusiveGateway id=\"f\"/>";
    } else {
      elementId = "u";
      element =
          "<bpmn:userTask id=\"u\"><bpmn:extensionElements><zeebe:userTask/>"
              + "</bpmn:extensionElements></bpmn:userTask>";
    }
    return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        + "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
        + " xmlns:zeebe=\"http://camunda.org/schema/zeebe/1.0\""
        + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" id=\"d\""
        + " targetNamespace=\"http://bpmn.io/schema/bpmn\">"
        + "<bpmn:process id=\""
        + processId
        + "\" isExecutable=\"true\"><bpmn:startEvent id=\"s\"/>"
        + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\""
        + elementId
        + "\"/>"
        + element
        + "<bpmn:sequenceFlow id=\"f2\" sourceRef=\""
        + elementId
        + "\" targetRef=\"e\">"
        + (calledProcessId == null && failingLeaf
            ? "<bpmn:conditionExpression xsi:type=\"bpmn:tFormalExpression\">=false"
                + "</bpmn:conditionExpression>"
            : "")
        + "</bpmn:sequenceFlow><bpmn:endEvent id=\"e\"/></bpmn:process></bpmn:definitions>";
  }
}
