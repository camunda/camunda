/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application;

import static io.camunda.application.KeyVaultDockerSupport.REFERENCE_PREFIX;
import static io.camunda.application.KeyVaultDockerSupport.activateOneJob;
import static io.camunda.application.KeyVaultDockerSupport.awaitIncident;
import static io.camunda.application.KeyVaultDockerSupport.createInstance;
import static io.camunda.application.KeyVaultDockerSupport.deployProcess;
import static io.camunda.application.KeyVaultDockerSupport.uniqueJobType;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.search.enums.IncidentErrorType;
import io.camunda.client.api.search.enums.SecretErrorCode;
import io.camunda.client.api.search.response.Incident;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;

/**
 * Runs the Camunda image with two physical tenants, each configured with an Azure Key Vault store
 * of its own over the same vault emulated by {@link LowkeyVaultContainer}, told apart by their path
 * prefix. Both tenants hold a secret of the same name with a different value, and tenant B holds
 * one more that tenant A must never see.
 */
@EnabledIfSystemProperty(named = "camunda.docker.test.enabled", matches = "true")
final class AzureKeyVaultPhysicalTenantDockerIT {

  private static final Logger LOGGER =
      LoggerFactory.getLogger(AzureKeyVaultPhysicalTenantDockerIT.class);

  private static final String TENANT_A = "tenanta";
  private static final String TENANT_B = "tenantb";
  private static final String SHARED = "apikey";
  private static final String ONLY_B = "onlyb";
  private static final String VALUE_A = "tenant-a-" + UUID.randomUUID();
  private static final String VALUE_B = "tenant-b-" + UUID.randomUUID();
  private static final String VALUE_ONLY_B = "only-tenant-b-" + UUID.randomUUID();

  private static Network network;
  private static LowkeyVaultContainer lowkey;
  private static GenericContainer<?> camunda;
  private static CamundaClient tenantAClient;
  private static CamundaClient tenantBClient;

  @BeforeAll
  static void startContainers() throws IOException {
    network = Network.newNetwork();
    lowkey = new LowkeyVaultContainer(network);
    lowkey.start();
    lowkey.putSecret(pathPrefix(TENANT_A) + SHARED, VALUE_A);
    lowkey.putSecret(pathPrefix(TENANT_B) + SHARED, VALUE_B);
    lowkey.putSecret(pathPrefix(TENANT_B) + ONLY_B, VALUE_ONLY_B);

    camunda = lowkey.configure(newCamundaContainer());
    camunda.start();

    tenantAClient = newClient(TENANT_A);
    tenantBClient = newClient(TENANT_B);
  }

  @AfterAll
  static void stopContainers() {
    for (final var client : Arrays.asList(tenantAClient, tenantBClient)) {
      if (client != null) {
        client.close();
      }
    }
    for (final var container : Arrays.asList(camunda, lowkey)) {
      if (container != null) {
        container.stop();
      }
    }
    if (network != null) {
      network.close();
    }
  }

  @Test
  void shouldHandEachTenantTheSecretOfItsOwnStore() {
    // given - the same process, referencing the same secret, in both tenants
    final var jobType = uniqueJobType();
    deployAndCreateInstance(tenantAClient, jobType, SHARED);
    deployAndCreateInstance(tenantBClient, jobType, SHARED);

    // when
    final ActivatedJob jobOfTenantA = activateOneJob(tenantAClient, jobType);
    final ActivatedJob jobOfTenantB = activateOneJob(tenantBClient, jobType);

    // then - the same reference resolves to a different value per tenant
    assertThat(jobOfTenantA.getVariablesAsMap()).containsEntry("token", VALUE_A);
    assertThat(jobOfTenantB.getVariablesAsMap()).containsEntry("token", VALUE_B);
  }

  @Test
  void shouldRaiseAnIncidentWhenAJobReferencesAnotherTenantsSecret() {
    // given - the same process in both tenants, referencing a secret only tenant B holds
    final var jobType = uniqueJobType();
    final long instanceOfTenantA = deployAndCreateInstance(tenantAClient, jobType, ONLY_B);
    deployAndCreateInstance(tenantBClient, jobType, ONLY_B);

    // when - workers poll, which is what makes each engine resolve the reference
    final ActivatedJob jobOfTenantB = activateOneJob(tenantBClient, jobType);
    final Incident incidentOfTenantA = awaitIncident(tenantAClient, jobType, instanceOfTenantA);

    // then - tenant B resolves its secret, tenant A's store does not hold it
    assertThat(jobOfTenantB.getVariablesAsMap()).containsEntry("token", VALUE_ONLY_B);
    assertThat(incidentOfTenantA.getErrorType())
        .isEqualTo(IncidentErrorType.SECRET_RESOLUTION_ERROR);
    assertThat(incidentOfTenantA.getErrorMessage()).contains(ONLY_B);
  }

  @Test
  void shouldListOnlyTheSecretsOfTheTenantsOwnStore() {
    // when
    final var referencesOfTenantA =
        tenantAClient.newListSecretsCommand().send().join().getReferences();
    final var referencesOfTenantB =
        tenantBClient.newListSecretsCommand().send().join().getReferences();

    // then
    assertThat(referencesOfTenantA).containsExactly(REFERENCE_PREFIX + SHARED);
    assertThat(referencesOfTenantB)
        .containsExactlyInAnyOrder(REFERENCE_PREFIX + SHARED, REFERENCE_PREFIX + ONLY_B);
  }

  @Test
  void shouldNotResolveAnotherTenantsSecret() {
    // when
    final var response =
        tenantAClient
            .newResolveSecretsCommand()
            .references(List.of(REFERENCE_PREFIX + ONLY_B))
            .send()
            .join();
    final var responseOfTenantB =
        tenantBClient
            .newResolveSecretsCommand()
            .references(List.of(REFERENCE_PREFIX + ONLY_B))
            .send()
            .join();

    // then - tenant B's secret is unknown to tenant A, though both live in the same vault
    assertThat(response.getResolved()).isEmpty();
    assertThat(response.getErrors())
        .singleElement()
        .satisfies(error -> assertThat(error.getCode()).isEqualTo(SecretErrorCode.NOT_FOUND));
    assertThat(responseOfTenantB.getValue(REFERENCE_PREFIX + ONLY_B)).hasValue(VALUE_ONLY_B);
    assertThat(responseOfTenantB.getErrors()).isEmpty();
  }

  private static String pathPrefix(final String tenantId) {
    return tenantId + "-";
  }

  private static CamundaClient newClient(final String tenantId) {
    return KeyVaultDockerSupport.newClientBuilder(camunda).physicalTenantId(tenantId).build();
  }

  private static long deployAndCreateInstance(
      final CamundaClient client, final String processId, final String secretName) {
    deployProcess(client, processId, secretName);
    return createInstance(client, processId, Map.of());
  }

  private static GenericContainer<?> newCamundaContainer() throws IOException {
    final Map<String, Object> config = new HashMap<>();
    // incidents are searched through secondary storage, so each tenant gets an in-memory H2 of its
    // own
    putH2SecondaryStorage(config, "camunda.", "default");
    for (final var tenantId : List.of(TENANT_A, TENANT_B)) {
      final var tenant = "camunda.physical-tenants." + tenantId + ".";
      putH2SecondaryStorage(config, tenant, tenantId);
      config.put(
          tenant + "secrets.stores.azure.default.vault-url", LowkeyVaultContainer.vaultUrl());
      config.put(tenant + "secrets.stores.azure.default.path-prefix", pathPrefix(tenantId));
      config.put(tenant + "processing.engine.secrets.interval", "200ms");
    }
    return KeyVaultDockerSupport.newCamundaContainer(network, LOGGER, config);
  }

  private static void putH2SecondaryStorage(
      final Map<String, Object> config, final String prefix, final String database) {
    final var storage = prefix + "data.secondary-storage.";
    config.put(storage + "type", "rdbms");
    config.put(
        storage + "rdbms.url", "jdbc:h2:mem:" + database + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
    config.put(storage + "rdbms.username", "sa");
    config.put(storage + "rdbms.password", "");
  }
}
