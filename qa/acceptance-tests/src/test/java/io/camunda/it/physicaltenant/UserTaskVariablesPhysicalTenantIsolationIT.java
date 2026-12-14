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
import io.camunda.client.api.search.response.UserTask;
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
import java.util.List;
import java.util.Map;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/**
 * A user task search with {@code includeVariables} reads the variables of the page in a second
 * query that matches on scope keys alone, without the caller's authorization. Keys encode only a
 * partition number and a sequence position, and partition ids restart at 1 in every physical
 * tenant, so the same process deployed and started first in two physical tenants gets the same
 * process instance and element instance keys in both.
 *
 * <p>Isolation therefore rests on how the services are built: {@code CamundaServicesConfiguration}
 * gives each physical tenant's {@code UserTaskServices} that tenant's own {@code VariableServices},
 * on that tenant's search client. A refactor that shared one variable service between tenants would
 * pass every single-tenant test while returning another tenant's values for a matching scope key.
 * This test is the guard against that: both tenants run the same process with a different value for
 * the same variable, so a leak surfaces as the other tenant's value, not as a missing one.
 */
@MultiDbTest
@MultiDbPhysicalTenants({"tenanta", "tenantb"})
final class UserTaskVariablesPhysicalTenantIsolationIT {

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
  void shouldReturnOnlyTheOwnPhysicalTenantsVariablesWithUserTaskSearch() {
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
    Awaitility.await("the user task search returns only this physical tenant's orderId")
        .atMost(PROPAGATION_TIMEOUT)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final List<UserTask> tasks =
                  client
                      .newUserTaskSearchRequest()
                      .filter(f -> f.bpmnProcessId(PROCESS_ID))
                      .includeVariables("orderId")
                      .send()
                      .join()
                      .items();
              assertThat(tasks).hasSize(1);
              assertThat(tasks.getFirst().getVariables())
                  .extracting(Variable::getName, Variable::getValue)
                  .containsExactly(tuple("orderId", orderId));
            });
  }
}
