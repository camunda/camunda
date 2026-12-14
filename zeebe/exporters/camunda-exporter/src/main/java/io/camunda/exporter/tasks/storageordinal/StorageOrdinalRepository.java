/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.storageordinal;

import io.camunda.webapps.schema.entities.StorageOrdinalState;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.CompletionStage;

/** Reads the lifecycle state of storage ordinals from the storage ordinal index. */
public interface StorageOrdinalRepository extends AutoCloseable {

  /**
   * Looks up the current state of the given storage ordinals by id.
   *
   * <p>The lookup reads the latest acknowledged state of each document, without waiting for a
   * refresh. An ordinal that has no document is left out of the result, so callers can tell an
   * unknown ordinal apart from one in any state.
   *
   * @param storageOrdinals the ordinals to look up
   * @return the state of each ordinal that has a document; fails if any lookup fails, rather than
   *     reporting that ordinal as unknown
   */
  CompletionStage<Map<Integer, StorageOrdinalState>> getStates(Collection<Integer> storageOrdinals);
}
