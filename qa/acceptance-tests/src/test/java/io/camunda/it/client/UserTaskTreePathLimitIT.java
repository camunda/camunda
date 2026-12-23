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
import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.UserTask;
import io.camunda.client.api.search.response.Variable;
import io.camunda.qa.util.multidb.MultiDbTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/**
 * REPRO for issue 73251: the exporters cut the tree path of an element instance when it exceeds a
 * limit, and the user task variable endpoints rebuild the task's scopes from that path.
 *
 * <p>The real limits are 8191 (RDBMS column) and 30000 (Elasticsearch). To keep the processes
 * small, this class lowers both to 80 characters with a test-only system property (hook added on
 * this branch only). With keys of 16 digits, a path holds 4 keys at most:
 *
 * <ul>
 *   <li>2 nested sub-processes: path {@code P/L1/L2/T} = 4 keys, 67 characters, fits.
 *   <li>3 nested sub-processes: path {@code P/L1/L2/L3/T} = 5 keys, 84 characters, is cut.
 * </ul>
 *
 * Each sub-process sets its own local variable ({@code level1}, {@code level2}, ...) and the
 * process starts with {@code rootVar}, so a lost scope shows up as a missing variable. Every
 * endpoint gets two tests that make the same assertion: the shallow one passes, the deep one fails
 * while the bug exists.
 */
@MultiDbTest
class UserTaskTreePathLimitIT {

  private static final String MAX_LENGTH_PROPERTY = "camunda.test.treePath.maxLength";

  private static CamundaClient camundaClient;

  // ---------------------------------------------------------------- variables/search

  /**
   * Endpoint: {@code POST /v2/user-tasks/{userTaskKey}/variables/search}
   *
   * <p>2 nested sub-processes: the path fits, every variable comes back, on both stores.
   */
  @Test
  void variablesSearchReturnsAllScopes_succeeds() {
    final var task = startAndWaitForTask(2);

    final var names = variableSearchNames(task);

    assertThat(names).containsExactlyInAnyOrderElementsOf(expectedVariables(2));
  }

  /**
   * Endpoint: {@code POST /v2/user-tasks/{userTaskKey}/variables/search}
   *
   * <p>Same assertion as the 2-nested test above, but the tree path is cut. What happens depends on
   * the store the test runs on:
   *
   * <ul>
   *   <li>RDBMS (H2): the request itself fails with HTTP 500. The cut path is stored as
   *       "PI_.../FNI_..." and the service fails to parse it (NumberFormatException).
   *   <li>Elasticsearch: the request succeeds (HTTP 200) but the answer is incomplete. It returns
   *       rootVar, level1 and level3: level2 is missing, so the assertion fails.
   * </ul>
   */
  @Test
  void variablesSearchReturnsAllScopes_fails() {
    assertTreePathLimitIsConfigured();

    final var task = startAndWaitForTask(3);

    final var names = variableSearchNames(task);

    assertThat(names).containsExactlyInAnyOrderElementsOf(expectedVariables(3));
  }

  // ---------------------------------------------------------------- effective-variables/search

  /**
   * Endpoint: {@code POST /v2/user-tasks/{userTaskKey}/effective-variables/search}
   *
   * <p>2 nested sub-processes: the path fits, every variable comes back, on both stores.
   */
  @Test
  void effectiveVariablesSearchReturnsAllScopes_succeeds() {
    final var task = startAndWaitForTask(2);

    final var names = effectiveVariableSearchNames(task);

    assertThat(names).containsExactlyInAnyOrderElementsOf(expectedVariables(2));
  }

  /**
   * Endpoint: {@code POST /v2/user-tasks/{userTaskKey}/effective-variables/search}
   *
   * <p>Same assertion as the 2-nested test above, but the tree path is cut. What happens depends on
   * the store the test runs on:
   *
   * <ul>
   *   <li>RDBMS (H2): the request itself fails with HTTP 500. The cut path is stored as
   *       "PI_.../FNI_..." and the service fails to parse it (NumberFormatException).
   *   <li>Elasticsearch: the request succeeds (HTTP 200) but the answer is incomplete. It returns
   *       rootVar, level1 and level3: level2 is missing, so the assertion fails.
   * </ul>
   */
  @Test
  void effectiveVariablesSearchReturnsAllScopes_fails() {
    assertTreePathLimitIsConfigured();

    final var task = startAndWaitForTask(3);

    final var names = effectiveVariableSearchNames(task);

    assertThat(names).containsExactlyInAnyOrderElementsOf(expectedVariables(3));
  }

  // ---------------------------------------------------------------- user task search +
  // includeVariables

  /**
   * Endpoint: {@code POST /v2/user-tasks/search (with includeVariables)}
   *
   * <p>2 nested sub-processes: the path fits, every variable comes back, on both stores.
   */
  @Test
  void includeVariablesReturnsAllScopes_succeeds() {
    final var task = startAndWaitForTask(2);

    final var names = includeVariablesNames(task, 2);

    assertThat(names).containsExactlyInAnyOrderElementsOf(expectedVariables(2));
  }

  /**
   * Endpoint: {@code POST /v2/user-tasks/search (with includeVariables)}
   *
   * <p>Same assertion as the 2-nested test above, but the tree path is cut. What happens depends on
   * the store the test runs on:
   *
   * <ul>
   *   <li>RDBMS (H2): the request itself fails with HTTP 500. It is the only one of the three that
   *       does NOT throw: the service catches the parse error and falls back to the process
   *       instance and task scopes only, so the response is HTTP 200 with just rootVar (level1 to
   *       level3 missing) and the assertion fails. This was done by design which flagged the 73251
   *       issue current
   *   <li>Elasticsearch: the request succeeds (HTTP 200) but the answer is incomplete. It returns
   *       rootVar, level1 and level3: level2 is missing, so the assertion fails.
   * </ul>
   */
  @Test
  void includeVariablesReturnsAllScopes_fails() {
    assertTreePathLimitIsConfigured();

    final var task = startAndWaitForTask(3);

    final var names = includeVariablesNames(task, 3);

    assertThat(names).containsExactlyInAnyOrderElementsOf(expectedVariables(3));
  }

  // ---------------------------------------------------------------- wrong value, not just missing

  /**
   * Endpoint: {@code POST /v2/user-tasks/{userTaskKey}/effective-variables/search}
   *
   * <p>The variable {@code shared} is set to "root" on the process and overridden to "level2" in
   * the second sub-process. The effective value for the task is the innermost one: "level2". With 2
   * nested sub-processes the path fits and that is what comes back, on both stores.
   */
  @Test
  void effectiveVariablesInnermostScopeWins_succeeds() {
    final var task = startAndWaitForTask(2, true);

    final var value = effectiveVariableValue(task, "shared");

    assertThat(value).isEqualTo("\"level2\"");
  }

  /**
   * Endpoint: {@code POST /v2/user-tasks/{userTaskKey}/effective-variables/search}
   *
   * <p>Same assertion as above, but with 3 nested sub-processes the tree path is cut, and the scope
   * that holds the override ("level2") is the one that is lost. What happens depends on the store:
   *
   * <ul>
   *   <li>RDBMS (H2): the request itself fails with HTTP 500 (NumberFormatException on "PI_...").
   *   <li>Elasticsearch: the request succeeds (HTTP 200) and the variable is there, but with the
   *       WRONG value: the outer value "root" comes back instead of "level2". Unlike a missing
   *       variable, nothing in the response shows that anything is off.
   * </ul>
   */
  @Test
  void effectiveVariablesInnermostScopeWins_fails() {
    assertTreePathLimitIsConfigured();

    final var task = startAndWaitForTask(3, true);

    final var value = effectiveVariableValue(task, "shared");

    assertThat(value).isEqualTo("\"level2\"");
  }

  // ---------------------------------------------------------------- element instance search

  /**
   * Endpoint: {@code POST /v2/element-instances/search} with the filter {@code
   * elementInstanceScopeKey} (the immediate children of an element instance).
   *
   * <p>Searches the children of the innermost sub-process, which contain the user task. With 2
   * nested sub-processes the path fits and the task is returned, on both stores.
   */
  @Test
  void elementInstanceScopeSearchReturnsChildren_succeeds() {
    final var task = startAndWaitForTask(2);

    final var children = childElementIds(task, "level2");

    assertThat(children).contains("task");
  }

  /**
   * Endpoint: {@code POST /v2/element-instances/search} with the filter {@code
   * elementInstanceScopeKey}.
   *
   * <p>Same assertion as above with 3 nested sub-processes. The search finds the parent, then looks
   * for children whose stored tree path starts with the parent's path. The path of the user task is
   * cut, so it no longer starts with the parent's path:
   *
   * <ul>
   *   <li>Elasticsearch: HTTP 200, but the user task is missing from the children (assertion
   *       fails).
   *   <li>RDBMS (H2): not affected, this fallback exists only in the Elasticsearch/OpenSearch
   *       reader, so the test passes.
   * </ul>
   */
  @Test
  void elementInstanceScopeSearchReturnsChildren_fails() {
    assertTreePathLimitIsConfigured();

    final var task = startAndWaitForTask(3);

    final var children = childElementIds(task, "level3");

    assertThat(children).contains("task");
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

  private static List<String> expectedVariables(final int depth) {
    final var names = new ArrayList<String>();
    names.add("rootVar");
    for (int i = 1; i <= depth; i++) {
      names.add("level" + i);
    }
    return names;
  }

  private static UserTask startAndWaitForTask(final int depth) {
    return startAndWaitForTask(depth, false);
  }

  /**
   * With {@code shadow}, the process starts with {@code shared="root"} and the second sub-process
   * overrides it with {@code "level2"}.
   */
  private static UserTask startAndWaitForTask(final int depth, final boolean shadow) {
    final var processId = "treepath-limit-" + depth + "-" + System.nanoTime();
    camundaClient
        .newDeployResourceCommand()
        .addResourceStringUtf8(bpmn(processId, depth, shadow), processId + ".bpmn")
        .send()
        .join();
    final long processInstanceKey =
        camundaClient
            .newCreateInstanceCommand()
            .bpmnProcessId(processId)
            .latestVersion()
            .variables(shadow ? Map.of("rootVar", "r", "shared", "root") : Map.of("rootVar", "r"))
            .send()
            .join()
            .getProcessInstanceKey();
    final var task = waitForUserTask(camundaClient, f -> f.processInstanceKey(processInstanceKey));
    // On Elasticsearch/OpenSearch the indices refresh independently, so the task can be visible
    // before its element instance (the second situation in issue 73251). Wait for it, so the
    // tests below show only the truncation.
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .untilAsserted(
            () ->
                camundaClient
                    .newElementInstanceGetRequest(task.getElementInstanceKey())
                    .send()
                    .join());
    return task;
  }

  private static List<String> variableSearchNames(final UserTask task) {
    return camundaClient
        .newUserTaskVariableSearchRequest(task.getUserTaskKey())
        .send()
        .join()
        .items()
        .stream()
        .map(Variable::getName)
        .toList();
  }

  private static List<String> effectiveVariableSearchNames(final UserTask task) {
    return camundaClient
        .newUserTaskEffectiveVariableSearchRequest(task.getUserTaskKey())
        .send()
        .join()
        .items()
        .stream()
        .map(Variable::getName)
        .toList();
  }

  private static String effectiveVariableValue(final UserTask task, final String name) {
    return camundaClient
        .newUserTaskEffectiveVariableSearchRequest(task.getUserTaskKey())
        .send()
        .join()
        .items()
        .stream()
        .filter(v -> v.getName().equals(name))
        .map(Variable::getValue)
        .collect(Collectors.joining(","));
  }

  /** Element ids of the immediate children of the element instance with the given element id. */
  private static List<String> childElementIds(final UserTask task, final String scopeElementId) {
    final long scopeKey =
        camundaClient
            .newElementInstanceSearchRequest()
            .filter(
                f -> f.processInstanceKey(task.getProcessInstanceKey()).elementId(scopeElementId))
            .send()
            .join()
            .singleItem()
            .getElementInstanceKey();
    return camundaClient
        .newElementInstanceSearchRequest()
        .filter(f -> f.elementInstanceScopeKey(scopeKey))
        .send()
        .join()
        .items()
        .stream()
        .map(ElementInstance::getElementId)
        .toList();
  }

  private static List<String> includeVariablesNames(final UserTask task, final int depth) {
    return camundaClient
        .newUserTaskSearchRequest()
        .filter(f -> f.userTaskKey(task.getUserTaskKey()))
        .includeVariables(expectedVariables(depth))
        .send()
        .join()
        .singleItem()
        .getVariables()
        .stream()
        .map(Variable::getName)
        .toList();
  }

  /** {@code depth} nested embedded sub-processes, the user task in the innermost one. */
  private static String bpmn(final String processId, final int depth, final boolean shadow) {
    final var firstSubProcess = subProcess(1, depth, shadow);
    return """
    <?xml version="1.0" encoding="UTF-8"?>
    <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
        xmlns:zeebe="http://camunda.org/schema/zeebe/1.0" id="d"
        targetNamespace="http://bpmn.io/schema/bpmn">
      <bpmn:process id="%s" isExecutable="true">
        <bpmn:startEvent id="start"/>
        <bpmn:sequenceFlow id="f0" sourceRef="start" targetRef="level1"/>
        %s
        <bpmn:sequenceFlow id="f1" sourceRef="level1" targetRef="end"/>
        <bpmn:endEvent id="end"/>
      </bpmn:process>
    </bpmn:definitions>
    """
        .formatted(processId, firstSubProcess);
  }

  private static String subProcess(final int level, final int depth, final boolean shadow) {
    final var innermost = level == depth;
    final var next = innermost ? "task" : "level" + (level + 1);
    final var content =
        innermost
            ? """
            <bpmn:userTask id="task">
              <bpmn:extensionElements><zeebe:userTask/></bpmn:extensionElements>
            </bpmn:userTask>
            """
            : subProcess(level + 1, depth, shadow);
    return """
    <bpmn:subProcess id="level%1$d">
      <bpmn:extensionElements>
        <zeebe:ioMapping>
          <zeebe:input source="=&quot;v&quot;" target="level%1$d"/>
          %4$s
        </zeebe:ioMapping>
      </bpmn:extensionElements>
      <bpmn:startEvent id="s%1$d"/>
      <bpmn:sequenceFlow id="in%1$d" sourceRef="s%1$d" targetRef="%2$s"/>
      %3$s
      <bpmn:sequenceFlow id="out%1$d" sourceRef="%2$s" targetRef="e%1$d"/>
      <bpmn:endEvent id="e%1$d"/>
    </bpmn:subProcess>
    """
        .formatted(
            level,
            next,
            content,
            shadow && level == 2
                ? "<zeebe:input source=\"=&quot;level2&quot;\" target=\"shared\"/>"
                : "");
  }
}
