/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.immutable;

import io.camunda.zeebe.engine.state.storageordinal.PersistedManagementStorageOrdinal;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/** Read access to the storage ordinals and to the storage ordinal that is active for a scope. */
public interface StorageOrdinalManagementState {

  /**
   * @return a copy of the stored storage ordinal, or empty if it is not in the state
   */
  Optional<PersistedManagementStorageOrdinal> getStorageOrdinal(int storageOrdinal);

  /**
   * Returns a copy of the stored storage ordinal that is active for each scope now. An active
   * pointer without a stored storage ordinal is skipped.
   *
   * @return the active storage ordinals, one for each scope
   */
  List<PersistedManagementStorageOrdinal> getActiveStorageOrdinals();

  /**
   * @return the storage ordinal that is active for the strategy scope, or empty if there is none
   */
  OptionalInt maybeActiveStorageOrdinalByStrategyScope(String strategyScope);
}
