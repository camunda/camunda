/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.client;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.DeployResourceCommandStep1.DeployResourceCommandStep2;
import io.camunda.qa.util.multidb.MultiDbTest;
import java.time.Duration;
import java.util.ArrayList;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Elasticsearch/OpenSearch only. The call tree paths of the incident and process instance (list
 * view) indices are not cut, so a long enough path is rejected by the secondary storage and the
 * exporter blocks on that record.
 *
 * <p>Reaching the limit with short ids needs about 700 chained calls. The {@code FN_} token of the
 * path is the call activity's element id, so this test gets the same path length with 2 chained
 * calls (3 processes) and ids of 20000 characters (the engine rejects ids above 32768 at
 * deployment). The path of the third process instance is then about 40000 characters, above the
 * 32766 bytes Lucene accepts for one indexed term.
 *
 * <p>Expected result today, on Elasticsearch: the list view document is rejected ("immense term in
 * field treePath"), the exporter retries that record forever, and a process started afterwards
 * never becomes searchable, so the test fails. It passes once the block is fixed. RDBMS is skipped:
 * it has its own limit and does not use this index.
 */
@MultiDbTest
class EsTreePathBlockIT {

  private static final int CHAIN = 3;
  private static final int ID_LENGTH = 20000;

  private static CamundaClient camundaClient;

  @Test
  void exporterKeepsExportingAfterAVeryLongCallTreePath_fails() {
    final var databaseType = System.getProperty("test.integration.camunda.database.type");
    Assumptions.assumeFalse(
        databaseType != null && databaseType.startsWith("RDBMS"), "Elasticsearch/OpenSearch only");

    // given: the exporter works
    final var before = startSimple("ctl-before-" + System.nanoTime());
    awaitVisible(before, 60);

    // when: a chain whose process instance path is longer than 32766 characters is started
    final var chainIds = startChain();

    // then: a process started afterwards is still exported
    final var after = startSimple("ctl-after-" + System.nanoTime());
    final var visibleChain = new ArrayList<Integer>();
    for (int i = 0; i < chainIds.size(); i++) {
      if (isVisible(chainIds.get(i))) {
        visibleChain.add(i);
      }
    }
    System.out.println("RESULT chain instances visible in the search: " + visibleChain);
    awaitVisible(after, 90);
  }

  private static ArrayList<String> startChain() {
    final var longId = "c" + "x".repeat(ID_LENGTH - 1);
    final var prefix = "treepath-block-" + System.nanoTime();
    final var ids = new ArrayList<String>();
    for (int i = 0; i < CHAIN; i++) {
      ids.add(prefix + "-p" + i);
    }
    DeployResourceCommandStep2 deploy = null;
    for (int i = 0; i < CHAIN; i++) {
      final var xml = process(ids.get(i), i < CHAIN - 1 ? ids.get(i + 1) : null, longId);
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
    return ids;
  }

  private static String startSimple(final String processId) {
    final var xml = process(processId, null, "u");
    camundaClient
        .newDeployResourceCommand()
        .addResourceStringUtf8(xml, processId + ".bpmn")
        .send()
        .join();
    camundaClient.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
    return processId;
  }

  private static boolean isVisible(final String processDefinitionId) {
    return !camundaClient
        .newProcessInstanceSearchRequest()
        .filter(f -> f.processDefinitionId(processDefinitionId))
        .send()
        .join()
        .items()
        .isEmpty();
  }

  private static void awaitVisible(final String processDefinitionId, final int seconds) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(seconds))
        .pollInterval(Duration.ofSeconds(2))
        .untilAsserted(() -> assertThat(isVisible(processDefinitionId)).isTrue());
  }

  private static String process(
      final String processId, final String calledProcessId, final String elementId) {
    final var element =
        calledProcessId != null
            ? "<bpmn:callActivity id=\""
                + elementId
                + "\"><bpmn:extensionElements><zeebe:calledElement processId=\""
                + calledProcessId
                + "\" propagateAllChildVariables=\"false\"/></bpmn:extensionElements>"
                + "</bpmn:callActivity>"
            : "<bpmn:userTask id=\"u\"><bpmn:extensionElements><zeebe:userTask/>"
                + "</bpmn:extensionElements></bpmn:userTask>";
    final var target = calledProcessId != null ? elementId : "u";
    return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        + "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
        + " xmlns:zeebe=\"http://camunda.org/schema/zeebe/1.0\" id=\"d\""
        + " targetNamespace=\"http://bpmn.io/schema/bpmn\">"
        + "<bpmn:process id=\""
        + processId
        + "\" isExecutable=\"true\"><bpmn:startEvent id=\"s\"/>"
        + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"s\" targetRef=\""
        + target
        + "\"/>"
        + element
        + "<bpmn:sequenceFlow id=\"f2\" sourceRef=\""
        + target
        + "\" targetRef=\"e\"/><bpmn:endEvent id=\"e\"/></bpmn:process></bpmn:definitions>";
  }
}
