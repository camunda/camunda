/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.writer;

import static io.camunda.optimize.service.db.DatabaseConstants.IGNORE_ABOVE_CHAR_LIMIT;
import static io.camunda.optimize.service.db.DatabaseConstants.JOB_REGISTRY_INDEX_NAME;
import static io.camunda.optimize.service.db.DatabaseConstants.OPTIMIZE_DATE_FORMAT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import co.elastic.clients.elasticsearch._types.mapping.TypeMapping;
import io.camunda.optimize.AbstractBrokerlessZeebeCCSMIT;
import io.camunda.optimize.dto.optimize.query.job.EntityType;
import io.camunda.optimize.dto.optimize.query.job.JobRegistryEntryDto;
import io.camunda.optimize.dto.optimize.query.job.JobType;
import io.camunda.optimize.service.db.es.schema.index.JobRegistryIndexES;
import io.camunda.optimize.service.db.os.schema.index.JobRegistryIndexOS;
import io.camunda.optimize.service.db.schema.DatabaseSchemaManager;
import io.camunda.optimize.service.db.schema.DefaultIndexMappingCreator;
import io.camunda.optimize.service.util.configuration.DatabaseType;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

public class JobRegistryMappingUpgradeIT extends AbstractBrokerlessZeebeCCSMIT {

  @AfterEach
  void restoreCurrentJobRegistryMapping() {
    // the test swaps the index for one with the previous mapping; recreate the current one so a
    // failure part way through cannot leave the old mapping behind for other tests
    databaseIntegrationTestExtension.deleteAllIndicesContainingTerm(JOB_REGISTRY_INDEX_NAME);
    databaseIntegrationTestExtension.initSchema(
        embeddedOptimizeExtension.getBean(DatabaseSchemaManager.class));
  }

  @Test
  void shouldAddRequestedByToJobRegistryIndexCreatedWithPreviousMapping() throws IOException {
    // given
    // a job registry index with the mapping that predates requestedBy, holding an old entry
    final DefaultIndexMappingCreator<?> previousMapping = previousMapping();
    final String versionedIndexName =
        databaseIntegrationTestExtension
            .getIndexNameService()
            .getOptimizeIndexNameWithVersion(previousMapping);
    final String alias =
        databaseIntegrationTestExtension
            .getIndexNameService()
            .getOptimizeIndexAliasForIndex(previousMapping);
    databaseIntegrationTestExtension.deleteAllIndicesContainingTerm(JOB_REGISTRY_INDEX_NAME);
    databaseIntegrationTestExtension.createIndex(versionedIndexName, alias, previousMapping);
    assertThat(databaseIntegrationTestExtension.getMappingFields(versionedIndexName))
        .doesNotContainKey("requestedBy");
    databaseIntegrationTestExtension.addEntryWithRawIndex(
        versionedIndexName,
        "legacy-entry",
        Map.of(
            "id", "legacy-entry",
            "jobType", "DELETE",
            "entityType", "PROCESS_DEFINITION",
            "entityId", "1",
            "status", "QUEUED",
            "createdAt", "2026-01-01T00:00:00.000+0000"));
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();

    // when
    // the schema is initialized against the existing index, as on startup
    databaseIntegrationTestExtension.initSchema(
        embeddedOptimizeExtension.getBean(DatabaseSchemaManager.class));
    embeddedOptimizeExtension
        .getBean(JobRegistryWriter.class)
        .createJobEntry(JobType.DELETE, EntityType.PROCESS_DEFINITION, "2", "client-x");

    // then
    // the property is mapped, the legacy entry has no requester, the new one keeps its own
    assertThat(databaseIntegrationTestExtension.getMappingFields(versionedIndexName))
        .containsKey("requestedBy");
    final List<JobRegistryEntryDto> stored =
        databaseIntegrationTestExtension.getAllDocumentsOfIndexAs(
            JOB_REGISTRY_INDEX_NAME, JobRegistryEntryDto.class);
    assertThat(stored)
        .extracting(JobRegistryEntryDto::getEntityId, JobRegistryEntryDto::getRequestedBy)
        .containsExactlyInAnyOrder(tuple("1", null), tuple("2", "client-x"));
  }

  private DefaultIndexMappingCreator<?> previousMapping() {
    if (databaseIntegrationTestExtension.getDatabaseVendor() == DatabaseType.OPENSEARCH) {
      return new JobRegistryIndexOS() {
        @Override
        public TypeMapping.Builder addProperties(final TypeMapping.Builder builder) {
          return addPropertiesWithoutRequestedBy(builder);
        }
      };
    }
    return new JobRegistryIndexES() {
      @Override
      public TypeMapping.Builder addProperties(final TypeMapping.Builder builder) {
        return addPropertiesWithoutRequestedBy(builder);
      }
    };
  }

  private static TypeMapping.Builder addPropertiesWithoutRequestedBy(
      final TypeMapping.Builder builder) {
    return builder
        .properties("id", p -> p.keyword(k -> k))
        .properties("jobType", p -> p.keyword(k -> k))
        .properties("entityType", p -> p.keyword(k -> k))
        .properties("entityId", p -> p.keyword(k -> k))
        .properties("status", p -> p.keyword(k -> k))
        .properties("errorMessage", p -> p.keyword(k -> k.ignoreAbove(IGNORE_ABOVE_CHAR_LIMIT)))
        .properties("createdAt", p -> p.date(d -> d.format(OPTIMIZE_DATE_FORMAT)))
        .properties("updatedAt", p -> p.date(d -> d.format(OPTIMIZE_DATE_FORMAT)));
  }
}
