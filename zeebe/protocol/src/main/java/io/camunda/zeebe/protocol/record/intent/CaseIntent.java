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
 * Events of a case. The engine writes them in the same step as the change that causes them; there
 * are no case commands.
 */
public enum CaseIntent implements Intent {

  /**
   * The case was created for a root process instance. Its stages are created in separate {@link
   * CaseStageIntent#CREATED} events that follow.
   */
  CREATED(0),

  /** The business id of the root process instance of the case was assigned after the creation. */
  BUSINESS_ID_ASSIGNED(1),

  /** The root process instance of the case was suspended. The record carries the full case. */
  SUSPENDED(2),

  /** The root process instance of the case was resumed. The record carries the full case. */
  RESUMED(3),

  /** The process instance of the case completed. */
  COMPLETED(4),

  /** The process instance of the case terminated. */
  TERMINATED(5),

  /** The process instance of the case migrated. */
  MIGRATED(6);

  private final short value;

  CaseIntent(final int value) {
    this.value = (short) value;
  }

  public static Intent from(final short value) {
    switch (value) {
      case 0:
        return CREATED;
      case 1:
        return BUSINESS_ID_ASSIGNED;
      case 2:
        return SUSPENDED;
      case 3:
        return RESUMED;
      case 4:
        return COMPLETED;
      case 5:
        return TERMINATED;
      case 6:
        return MIGRATED;
      default:
        return UNKNOWN;
    }
  }

  @Override
  public short value() {
    return value;
  }

  @Override
  public boolean isEvent() {
    return true;
  }
}
