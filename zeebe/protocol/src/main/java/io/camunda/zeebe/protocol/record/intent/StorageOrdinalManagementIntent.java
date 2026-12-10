/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.record.intent;

/** Intents of the {@code STORAGE_ORDINAL} value type, which issues storage ordinals. */
public enum StorageOrdinalManagementIntent implements Intent {
  /** Command that asks the engine to issue a new storage ordinal and make it the active one. */
  ROLLOVER_ORDINAL((short) 0, false),

  /** Event that says the engine issued a storage ordinal and that it is now the active one. */
  ORDINAL_ROLLED_OVER((short) 1, true);

  private final short value;
  private final boolean isEvent;

  StorageOrdinalManagementIntent(final short value, final boolean isEvent) {
    this.value = value;
    this.isEvent = isEvent;
  }

  public short getIntent() {
    return value;
  }

  public static Intent from(final short value) {
    switch (value) {
      case 0:
        return ROLLOVER_ORDINAL;
      case 1:
        return ORDINAL_ROLLED_OVER;
      default:
        return Intent.UNKNOWN;
    }
  }

  @Override
  public short value() {
    return value;
  }

  @Override
  public boolean isEvent() {
    return isEvent;
  }
}
