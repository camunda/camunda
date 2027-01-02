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

/** Intents of the {@code STORAGE_ORDINAL_MANAGEMENT} value type, which issues storage ordinals. */
public enum StorageOrdinalManagementIntent implements Intent {
  /** Command that asks the engine to issue a new storage ordinal and make it the active one. */
  ROLLOVER((short) 0, false),

  /** Event that says the engine issued a storage ordinal and that it is now the active one. */
  ROLLED_OVER((short) 1, true),

  /** Command that asks the engine to close the current active storage ordinal. */
  CLOSE((short) 2, false),

  /** Event that says the engine closed the current active storage ordinal. */
  CLOSED((short) 3, true);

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
        return ROLLOVER;
      case 1:
        return ROLLED_OVER;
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
