/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.physicaltenant;

import static io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper.DEFAULT_TENANT_ID;

import io.camunda.configuration.data.SecondaryStorage;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper.Storage;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import java.util.List;
import org.opensearch.testcontainers.OpenSearchContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
final class OpenSearchExporterThreadGroupIT extends AbstractExporterThreadGroupIT {

  @Container
  private static final OpenSearchContainer<?> OPENSEARCH =
      TestSearchContainers.createDefaultOpensearchContainer();

  @Override
  Storage storageFor(final String tenantId) {
    return (broker, id) -> {
      if (DEFAULT_TENANT_ID.equals(id)) {
        broker.withDataConfig(data -> configure(data.getSecondaryStorage(), id));
      } else {
        broker.withPtConfig(id, camunda -> configure(camunda.getData().getSecondaryStorage(), id));
      }
    };
  }

  @Override
  List<String> configureSearchExporters(final TestStandaloneBroker broker) {
    return configureLegacySearchExporter(
        broker,
        "io.camunda.zeebe.exporter.opensearch.OpensearchExporter",
        OPENSEARCH.getHttpHostAddress());
  }

  @Override
  List<String> workerPrefixes(final String tenantId) {
    return List.of("httpclient-main-", "httpclient-dispatch-");
  }

  private static void configure(final SecondaryStorage storage, final String tenantId) {
    storage.setType(SecondaryStorageType.opensearch);
    storage.getOpensearch().setUrl(OPENSEARCH.getHttpHostAddress());
    storage.getOpensearch().setIndexPrefix(tenantId);
  }
}
