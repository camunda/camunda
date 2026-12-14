/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals;

/** Helpers to classify storage ordinals. */
public final class StorageOrdinalUtils {

  /** The first storage ordinal of the reserved range. */
  public static final int MIN_RESERVED_STORAGE_ORDINAL = 1;

  /** The last storage ordinal of the reserved range. */
  public static final int MAX_RESERVED_STORAGE_ORDINAL = 1000;

  private StorageOrdinalUtils() {}

  /**
   * Returns true when the storage ordinal is inside the reserved range, from {@link
   * #MIN_RESERVED_STORAGE_ORDINAL} to {@link #MAX_RESERVED_STORAGE_ORDINAL}, both inclusive.
   */
  public static boolean isReservedOrdinal(final int storageOrdinal) {
    return storageOrdinal >= MIN_RESERVED_STORAGE_ORDINAL
        && storageOrdinal <= MAX_RESERVED_STORAGE_ORDINAL;
  }
}
