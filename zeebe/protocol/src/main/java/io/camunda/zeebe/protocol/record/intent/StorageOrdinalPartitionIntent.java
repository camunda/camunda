/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.zeebe.protocol.record.intent;

/**
 * Intents of the {@code STORAGE_ORDINAL_PARTITION} value type, which holds the storage ordinals
 * that one partition has.
 */
public enum StorageOrdinalPartitionIntent implements Intent {
  /**
   * Command that asks the partition to store a storage ordinal and make it the active one of its
   * scope.
   */
  ACTIVATE((short) 0, false),

  /**
   * Event that says the partition stored the storage ordinal and that it is now the active one of
   * its scope.
   */
  ACTIVATED((short) 1, true),

  /** Command that asks the partition to close a storage ordinal that it has. */
  CLOSE((short) 2, false),

  /** Event that says the partition closed the storage ordinal. */
  CLOSED((short) 3, true);

  private final short value;
  private final boolean isEvent;

  StorageOrdinalPartitionIntent(final short value, final boolean isEvent) {
    this.value = value;
    this.isEvent = isEvent;
  }

  public short getIntent() {
    return value;
  }

  public static Intent from(final short value) {
    switch (value) {
      case 0:
        return ACTIVATE;
      case 1:
        return ACTIVATED;
      case 2:
        return CLOSE;
      case 3:
        return CLOSED;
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
