/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.physicaltenant;

import io.camunda.zeebe.exporter.ElasticsearchExporter;
import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper.Storage;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import java.util.List;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
final class ElasticsearchExporterThreadGroupIT extends AbstractExporterThreadGroupIT {

  @Container
  private static final ElasticsearchContainer ELASTICSEARCH =
      TestSearchContainers.createDefaultElasticsearchContainer();

  @Override
  Storage storageFor(final String tenantId) {
    return Storage.elasticsearch(elasticsearchUrl(), tenantId);
  }

  @Override
  List<String> configureSearchExporters(final TestStandaloneBroker broker) {
    return configureLegacySearchExporter(
        broker, ElasticsearchExporter.class.getName(), elasticsearchUrl());
  }

  private static String elasticsearchUrl() {
    return "http://" + ELASTICSEARCH.getHttpHostAddress();
  }

  @Override
  List<String> workerPrefixes(final String tenantId) {
    // The REST client names threads by client and worker number, not by physical tenant.
    return List.of("elasticsearch-rest-client-");
  }
}
