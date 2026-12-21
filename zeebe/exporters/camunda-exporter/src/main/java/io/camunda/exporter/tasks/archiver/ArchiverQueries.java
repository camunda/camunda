/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.archiver;

import static io.camunda.exporter.query.QueryExpr.allOf;
import static io.camunda.exporter.query.QueryExpr.dateRange;
import static io.camunda.exporter.query.QueryExpr.term;

import io.camunda.exporter.query.QueryExpr;
import io.camunda.webapps.schema.descriptors.template.DecisionInstanceTemplate;
import org.jspecify.annotations.NullMarked;

/** Archiver queries shared by the Elasticsearch and OpenSearch archiver repositories. */
@NullMarked
final class ArchiverQueries {

  private ArchiverQueries() {}

  static QueryExpr standaloneDecisionInstances(
      final String archivingTimePoint, final int partitionId) {
    return allOf(
        dateRange(DecisionInstanceTemplate.EVALUATION_DATE).lte(archivingTimePoint).build(),
        term(DecisionInstanceTemplate.PARTITION_ID, partitionId),
        // standalone decision instances have processInstanceKey = -1
        term(DecisionInstanceTemplate.PROCESS_INSTANCE_KEY, -1));
  }
}
