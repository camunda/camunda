/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.physicaltenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.response.Variable;
import io.camunda.qa.util.multidb.MultiDbPhysicalTenants;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.qa.util.multidb.MultiPhysicalTenantClients;
import io.camunda.security.api.model.config.AuthenticationMethod;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.test.util.Strings;
import java.time.Duration;
import java.util.Map;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/**
 * The element instance effective variable search authorizes the element instance, then reads its
 * variables by scope key alone, without the caller's authorization. The same process deployed and
 * started first in two physical tenants gets the same keys in both, so isolation rests on each
 * physical tenant's {@code ElementInstanceServices} getting that tenant's own {@code
 * VariableServices} in {@code CamundaServicesConfiguration}. Both tenants run the same process with
 * a different value for the same variable, so a shared variable service would surface as the other
 * tenant's value.
 */
@MultiDbTest
@MultiDbPhysicalTenants({"tenanta", "tenantb"})
final class ElementInstanceEffectiveVariablesPhysicalTenantIsolationIT {

  @MultiDbTestApplication
  static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          .withBasicAuth()
          .withAuthorizationsEnabled()
          .withAuthenticationMethod(AuthenticationMethod.BASIC);

  static MultiPhysicalTenantClients ptClients;

  private static final String TENANT_A = "tenanta";
  private static final String TENANT_B = "tenantb";
  private static final Duration PROPAGATION_TIMEOUT = Duration.ofSeconds(30);

  /** The same in both tenants, so only the per-tenant services can tell the two apart. */
  private static final String PROCESS_ID = Strings.newRandomValidBpmnId();

  @Test
  void shouldReturnOnlyTheOwnPhysicalTenantsEffectiveVariables() {
    // given
    final CamundaClient tenantA = ptClients.admin(TENANT_A);
    final CamundaClient tenantB = ptClients.admin(TENANT_B);
    startProcessWithOrderId(tenantA, "a-value");
    startProcessWithOrderId(tenantB, "b-value");

    // when / then
    assertOnlyOwnOrderId(tenantA, "\"a-value\"");
    assertOnlyOwnOrderId(tenantB, "\"b-value\"");
  }

  private static void startProcessWithOrderId(final CamundaClient client, final String orderId) {
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(PROCESS_ID)
                .startEvent()
                .userTask("task")
                .zeebeUserTask()
                .endEvent()
                .done(),
            PROCESS_ID + ".bpmn")
        .send()
        .join();
    client
        .newCreateInstanceCommand()
        .bpmnProcessId(PROCESS_ID)
        .latestVersion()
        .variables(Map.of("orderId", orderId))
        .send()
        .join();
  }

  private static void assertOnlyOwnOrderId(final CamundaClient client, final String orderId) {
    Awaitility.await("the effective variable search returns only this physical tenant's orderId")
        .atMost(PROPAGATION_TIMEOUT)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final long elementInstanceKey =
                  client
                      .newElementInstanceSearchRequest()
                      .filter(f -> f.processDefinitionId(PROCESS_ID).elementId("task"))
                      .send()
                      .join()
                      .items()
                      .getFirst()
                      .getElementInstanceKey();
              assertThat(
                      client
                          .newElementInstanceEffectiveVariableSearchRequest(elementInstanceKey)
                          .send()
                          .join()
                          .items())
                  .extracting(Variable::getName, Variable::getValue)
                  .containsExactly(tuple("orderId", orderId));
            });
  }
}
