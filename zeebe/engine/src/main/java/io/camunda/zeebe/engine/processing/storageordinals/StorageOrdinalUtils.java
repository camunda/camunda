/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals;

import org.jspecify.annotations.NullMarked;

/** Helpers to classify and describe storage ordinals. */
@NullMarked
public final class StorageOrdinalUtils {

  /**
   * The value of a storage ordinal field that names no storage ordinal, for example the replaced
   * storage ordinal of the first storage ordinal of a scope.
   */
  public static final int NO_STORAGE_ORDINAL = -1;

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

  /**
   * Returns true when the storage ordinal is inside the dynamic range, thus above {@link
   * #MAX_RESERVED_STORAGE_ORDINAL}. A value below {@link #MIN_RESERVED_STORAGE_ORDINAL} is not a
   * reserved storage ordinal and not a dynamic one.
   */
  public static boolean isDynamicOrdinal(final int storageOrdinal) {
    return storageOrdinal > MAX_RESERVED_STORAGE_ORDINAL;
  }

  /**
   * Returns the storage ordinal as text for a message, and {@code none} for {@link
   * #NO_STORAGE_ORDINAL}.
   */
  public static String describeStorageOrdinal(final int storageOrdinal) {
    return storageOrdinal == NO_STORAGE_ORDINAL ? "none" : String.valueOf(storageOrdinal);
  }
}
