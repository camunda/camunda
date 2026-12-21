/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.incident;

import static io.camunda.exporter.query.QueryExpr.allOf;
import static io.camunda.exporter.query.QueryExpr.anyOf;
import static io.camunda.exporter.query.QueryExpr.exists;
import static io.camunda.exporter.query.QueryExpr.longRange;
import static io.camunda.exporter.query.QueryExpr.not;
import static io.camunda.exporter.query.QueryExpr.term;
import static io.camunda.exporter.query.QueryExpr.termsLong;

import io.camunda.exporter.query.QueryExpr;
import io.camunda.webapps.schema.descriptors.template.PostImporterQueueTemplate;
import io.camunda.webapps.schema.entities.post.PostImporterActionType;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map.Entry;
import org.jspecify.annotations.NullMarked;

@NullMarked
final class IncidentUpdateTaskQueries {
  private IncidentUpdateTaskQueries() {}

  /**
   * Build a query to find all pending incidents for a given partition, based on the queue state and
   * the last exported position.
   *
   * @param partitionId the exporter partition id
   * @param queueState the current queue state
   * @param exportedPosition the last exported position
   * @return a query expression to find all pending incidents for the given partition
   */
  static QueryExpr createPendingIncidentsBatchQuery(
      final int partitionId, final IncidentQueueState queueState, final long exportedPosition) {
    final var positionQs = new ArrayList<QueryExpr>();

    // we track position for each storage ordinal, so this makes the query a bit more complicated

    // first target post importer queue docs that have no ordinal or are explicitly marked as main
    // index
    positionQs.add(
        allOf(
            anyOf(
                not(exists(PostImporterQueueTemplate.STORAGE_ORDINAL)),
                term(PostImporterQueueTemplate.STORAGE_ORDINAL, StorageOrdinalRelated.MAIN_INDEX)),
            positionRangeQuery(queueState.getFromPositionOrStart(), exportedPosition)));

    // then build the clauses for each ordinal that we have seen before
    queueState.storageOrdinalFromPositions().entrySet().stream()
        .sorted(Comparator.comparing(Entry::getKey))
        .forEach(
            entry -> {
              final var ordinal = entry.getKey();
              final var ordinalFromPosition = entry.getValue();
              final var ordinalQ =
                  allOf(
                      term(PostImporterQueueTemplate.STORAGE_ORDINAL, ordinal),
                      positionRangeQuery(ordinalFromPosition, exportedPosition));
              positionQs.add(ordinalQ);
            });

    // then we need a catch-all clause for any ordinals that we have not seen yet
    positionQs.add(
        allOf(
            exists(PostImporterQueueTemplate.STORAGE_ORDINAL),
            not(termsLong(PostImporterQueueTemplate.STORAGE_ORDINAL, knownOrdinals(queueState))),
            positionRangeQuery(-1L, exportedPosition)));

    return allOf(
        anyOf(positionQs),
        term(PostImporterQueueTemplate.ACTION_TYPE, PostImporterActionType.INCIDENT.name()),
        term(PostImporterQueueTemplate.PARTITION_ID, partitionId));
  }

  private static List<Long> knownOrdinals(final IncidentQueueState queueState) {
    final var knownOrdinals =
        new ArrayList<Long>(queueState.storageOrdinalFromPositions().size() + 1);
    knownOrdinals.add((long) StorageOrdinalRelated.MAIN_INDEX);
    for (final var ordinal : queueState.storageOrdinalFromPositions().keySet()) {
      knownOrdinals.add((long) ordinal);
    }
    knownOrdinals.sort(Long::compareTo);
    return knownOrdinals;
  }

  private static QueryExpr positionRangeQuery(
      final long fromPosition, final long exportedPosition) {
    return longRange(PostImporterQueueTemplate.POSITION)
        .gt(fromPosition)
        .lte(exportedPosition)
        .build();
  }
}
