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
import io.camunda.client.api.search.response.ProcessInstanceCallHierarchyEntryResponse;
import io.camunda.qa.util.multidb.MultiDbTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/**
 * REPRO for issue 73251: a call chain that is built at runtime by recursion.
 *
 * <p>Two processes, {@code ping} and {@code pong}, call each other. Each one checks an exit
 * condition ({@code depth < maxDepth}) before it calls the other one, and passes {@code depth + 1}
 * down. When the condition is false the instance stops at a user task. So the exit condition alone
 * decides how long the call chain becomes: {@code maxDepth + 1} process instances, all of them
 * still open (a call that has not returned yet), which is what makes the call-tree path longer.
 *
 * <p>The real limit is the RDBMS column size (8191). The limit is lowered to 80 characters with the
 * JVM argument {@code -Djvm.test.extra.args=-Dcamunda.test.treePath.maxLength=80}. With 16-digit
 * keys and 1-character element ids, the path of an instance that is {@code d} calls away from the
 * root is {@code 19 + 46 * d} characters: 65 for 1 call (fits), 111 for 2 calls (cut).
 *
 * <p>The last test shows the other side: calls that return before the next one starts (a loop)
 * never make the path longer, however many iterations the exit condition allows.
 */
@MultiDbTest
class RecursiveCallTreePathLimitIT {

  private static final String MAX_LENGTH_PROPERTY = "camunda.test.treePath.maxLength";

  private static CamundaClient camundaClient;

  /**
   * Endpoint: {@code GET /v2/process-instances/{processInstanceKey}/call-hierarchy}
   *
   * <p>Exit condition {@code maxDepth = 1}: ping calls pong, pong stops. The path of the leaf is 65
   * characters, it fits, and the hierarchy is [ping, pong].
   */
  @Test
  void recursionStoppingAtDepth1KeepsTheCallHierarchy_succeeds() {
    final var chain = startRecursion(1);

    final var hierarchy = callHierarchyKeys(chain.leafKey());

    assertThat(hierarchy).hasSize(2).startsWith(chain.rootKey()).endsWith(chain.leafKey());
  }

  /**
   * Endpoint: {@code GET /v2/process-instances/{processInstanceKey}/call-hierarchy}
   *
   * <p>Same two processes, only the exit condition changes: {@code maxDepth = 3}. The chain is
   * ping, pong, ping, pong (3 calls). The path of the leaf is 157 characters and is cut, so the
   * middle instances are missing from the hierarchy. What happens depends on the store:
   *
   * <ul>
   *   <li>RDBMS (H2): the request succeeds (HTTP 200) but returns fewer than 4 instances, so the
   *       assertion fails.
   *   <li>Elasticsearch: not affected, the test passes (that store does not cut this path).
   * </ul>
   */
  @Test
  void recursionStoppingAtDepth3KeepsTheCallHierarchy_fails() {
    assertTreePathLimitIsConfigured();
    final var chain = startRecursion(3);

    final var hierarchy = callHierarchyKeys(chain.leafKey());

    assertThat(hierarchy).hasSize(4).startsWith(chain.rootKey()).endsWith(chain.leafKey());
  }

  /**
   * Endpoint: {@code GET /v2/process-instances/{processInstanceKey}/call-hierarchy}
   *
   * <p>A loop with an exit condition that calls the same child 5 times, one after the other: each
   * call returns before the next starts. Every child is only 1 call away from the parent, so its
   * path is 65 characters and fits, and the hierarchy of each child is [parent, child]. The number
   * of iterations does not matter, only calls that are still open make the path longer.
   */
  @Test
  void sequentialLoopOfCallsNeverGrowsThePath_succeeds() {
    assertTreePathLimitIsConfigured();
    final var prefix = "treepath-loop-" + System.nanoTime();
    final var parentId = prefix + "-parent";
    final var childId = prefix + "-child";
    camundaClient
        .newDeployResourceCommand()
        .addResourceStringUtf8(loopParent(parentId, childId), parentId + ".bpmn")
        .addResourceStringUtf8(emptyChild(childId), childId + ".bpmn")
        .send()
        .join();
    final long parentKey =
        camundaClient
            .newCreateInstanceCommand()
            .bpmnProcessId(parentId)
            .latestVersion()
            .variables(Map.of("count", 0))
            .send()
            .join()
            .getProcessInstanceKey();
    waitForUserTask(camundaClient, f -> f.processInstanceKey(parentKey));

    final var childKeys = new ArrayList<Long>();
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () -> {
              childKeys.clear();
              camundaClient
                  .newProcessInstanceSearchRequest()
                  .filter(f -> f.processDefinitionId(childId))
                  .send()
                  .join()
                  .items()
                  .forEach(p -> childKeys.add(p.getProcessInstanceKey()));
              assertThat(childKeys).hasSize(5);
            });

    for (final var childKey : childKeys) {
      assertThat(callHierarchyKeys(childKey)).containsExactly(parentKey, childKey);
    }
  }

  // ---------------------------------------------------------------- helpers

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

  private record Recursion(long rootKey, long leafKey) {}

  /**
   * Deploys ping and pong, starts ping with {@code depth = 0} and the given exit depth, and waits
   * for the user task of the instance where the recursion stopped (the leaf).
   */
  private static Recursion startRecursion(final int maxDepth) {
    final var prefix = "treepath-rec-" + System.nanoTime();
    final var ping = prefix + "-ping";
    final var pong = prefix + "-pong";
    DeployResourceCommandStep2 deploy =
        camundaClient
            .newDeployResourceCommand()
            .addResourceStringUtf8(recursiveProcess(ping, pong), ping + ".bpmn");
    deploy = deploy.addResourceStringUtf8(recursiveProcess(pong, ping), pong + ".bpmn");
    deploy.send().join();

    final long rootKey =
        camundaClient
            .newCreateInstanceCommand()
            .bpmnProcessId(ping)
            .latestVersion()
            .variables(Map.of("depth", 0, "maxDepth", maxDepth))
            .send()
            .join()
            .getProcessInstanceKey();

    // depth 0 is ping, depth 1 is pong, depth 2 is ping again, ...
    final var leafProcessId = maxDepth % 2 == 0 ? ping : pong;
    final var leafTask = waitForUserTask(camundaClient, f -> f.bpmnProcessId(leafProcessId));
    return new Recursion(rootKey, leafTask.getProcessInstanceKey());
  }

  private static String header(final String body) {
    return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        + "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
        + " xmlns:zeebe=\"http://camunda.org/schema/zeebe/1.0\""
        + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" id=\"d\""
        + " targetNamespace=\"http://bpmn.io/schema/bpmn\">"
        + body
        + "</bpmn:definitions>";
  }

  /**
   * start, then a gateway: while {@code depth < maxDepth} call the other process (with depth + 1),
   * otherwise stop at a user task.
   */
  private static String recursiveProcess(final String processId, final String calledProcessId) {
    return header(
        "<bpmn:process id=\""
            + processId
            + "\" isExecutable=\"true\"><bpmn:startEvent id=\"s\"/>"
            + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"g\"/>"
            + "<bpmn:exclusiveGateway id=\"g\" default=\"fDone\"/>"
            + "<bpmn:sequenceFlow id=\"fCall\" sourceRef=\"g\" targetRef=\"c\">"
            + "<bpmn:conditionExpression xsi:type=\"bpmn:tFormalExpression\">"
            + "=depth &lt; maxDepth</bpmn:conditionExpression></bpmn:sequenceFlow>"
            + "<bpmn:sequenceFlow id=\"fDone\" sourceRef=\"g\" targetRef=\"u\"/>"
            + "<bpmn:callActivity id=\"c\"><bpmn:extensionElements>"
            + "<zeebe:calledElement processId=\""
            + calledProcessId
            + "\" propagateAllChildVariables=\"false\"/>"
            + "<zeebe:ioMapping><zeebe:input source=\"=depth + 1\" target=\"depth\"/>"
            + "</zeebe:ioMapping></bpmn:extensionElements></bpmn:callActivity>"
            + "<bpmn:userTask id=\"u\"><bpmn:extensionElements><zeebe:userTask/>"
            + "</bpmn:extensionElements></bpmn:userTask>"
            + "<bpmn:sequenceFlow id=\"f2\" sourceRef=\"c\" targetRef=\"e\"/>"
            + "<bpmn:sequenceFlow id=\"f3\" sourceRef=\"u\" targetRef=\"e\"/>"
            + "<bpmn:endEvent id=\"e\"/></bpmn:process>");
  }

  /**
   * start, a call activity {@code c} that calls the child, then a gateway: while {@code count < 5}
   * go back to {@code c}, otherwise stop at a user task. The call activity counts every return.
   */
  private static String loopParent(final String processId, final String childId) {
    return header(
        "<bpmn:process id=\""
            + processId
            + "\" isExecutable=\"true\"><bpmn:startEvent id=\"s\"/>"
            + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"c\"/>"
            + "<bpmn:callActivity id=\"c\"><bpmn:extensionElements>"
            + "<zeebe:calledElement processId=\""
            + childId
            + "\" propagateAllChildVariables=\"false\"/>"
            + "<zeebe:ioMapping><zeebe:output source=\"=count + 1\" target=\"count\"/>"
            + "</zeebe:ioMapping></bpmn:extensionElements></bpmn:callActivity>"
            + "<bpmn:sequenceFlow id=\"f2\" sourceRef=\"c\" targetRef=\"g\"/>"
            + "<bpmn:exclusiveGateway id=\"g\" default=\"fDone\"/>"
            + "<bpmn:sequenceFlow id=\"fAgain\" sourceRef=\"g\" targetRef=\"c\">"
            + "<bpmn:conditionExpression xsi:type=\"bpmn:tFormalExpression\">"
            + "=count &lt; 5</bpmn:conditionExpression></bpmn:sequenceFlow>"
            + "<bpmn:sequenceFlow id=\"fDone\" sourceRef=\"g\" targetRef=\"u\"/>"
            + "<bpmn:userTask id=\"u\"><bpmn:extensionElements><zeebe:userTask/>"
            + "</bpmn:extensionElements></bpmn:userTask>"
            + "<bpmn:sequenceFlow id=\"f3\" sourceRef=\"u\" targetRef=\"e\"/>"
            + "<bpmn:endEvent id=\"e\"/></bpmn:process>");
  }

  private static String emptyChild(final String processId) {
    return header(
        "<bpmn:process id=\""
            + processId
            + "\" isExecutable=\"true\"><bpmn:startEvent id=\"s\"/>"
            + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\"e\"/>"
            + "<bpmn:endEvent id=\"e\"/></bpmn:process>");
  }
}
