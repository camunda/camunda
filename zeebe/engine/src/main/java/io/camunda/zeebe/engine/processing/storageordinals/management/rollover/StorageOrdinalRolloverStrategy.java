/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import java.time.Duration;

/**
 * Decides which storage ordinal to issue next and when to check for the next rollover. Each
 * strategy serves one scope and one scope id.
 */
public interface StorageOrdinalRolloverStrategy {

  /**
   * Returns the short stable code that identifies the strategy. It is stored on each storage
   * ordinal that the strategy issues.
   */
  String getShortCode();

  /** Returns the kind of target that the strategy serves, for example {@code global}. */
  String getScope();

  /**
   * Returns the identifier of the target inside the scope, for example {@code global}, or {@code 4}
   * for partition 4.
   */
  String getScopeId();

  /**
   * Returns the storage ordinal to issue next.
   *
   * @param ordinal the storage ordinal that is replaced, or {@code null} when there is none
   */
  int getNextStorageOrdinal(StorageOrdinalRecord ordinal);

  /**
   * Returns how long to wait before the next rollover check for the given storage ordinal.
   *
   * @param ordinal the storage ordinal that was issued last
   */
  Duration getNextRolloverDelay(StorageOrdinalRecord ordinal);
}
