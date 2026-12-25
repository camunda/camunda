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
 * Events of a stage of a case. The engine writes them in the same step as the change that causes
 * them; there are no case stage commands.
 */
public enum CaseStageIntent implements Intent {

  /** The stage was created with its case, NOT_STARTED. */
  CREATED(0),

  /** The stage started and is not finished yet. */
  ACTIVATED(1),

  /** The stage finished successfully. */
  COMPLETED(2),

  /** The stage was terminated before it finished. */
  TERMINATED(3),

  /** The stage migrated with the process instance of its case. */
  MIGRATED(4),

  /** The stage was removed from its case. */
  DELETED(5);

  private final short value;

  CaseStageIntent(final int value) {
    this.value = (short) value;
  }

  public static Intent from(final short value) {
    switch (value) {
      case 0:
        return CREATED;
      case 1:
        return ACTIVATED;
      case 2:
        return COMPLETED;
      case 3:
        return TERMINATED;
      case 4:
        return MIGRATED;
      case 5:
        return DELETED;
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
