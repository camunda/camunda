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

public enum ProcessIntent implements Intent {
  CREATED((short) 0),
  DELETING((short) 1),
  DELETED((short) 2),
  DRAINING((short) 3),

  DELETE_COMPLETE((short) 4),
  DELETE_COMPLETED((short) 5),
  FULLY_DELETED((short) 6),

  SUSPENDED((short) 7),
  RESUMED((short) 8),

  FULLY_DELETE((short) 9);

  private final short value;

  ProcessIntent(final short value) {
    this.value = value;
  }

  public short getIntent() {
    return value;
  }

  public static Intent from(final short value) {
    switch (value) {
      case 0:
        return CREATED;
      case 1:
        return DELETING;
      case 2:
        return DELETED;
      case 3:
        return DRAINING;
      case 4:
        return DELETE_COMPLETE;
      case 5:
        return DELETE_COMPLETED;
      case 6:
        return FULLY_DELETED;
      case 7:
        return SUSPENDED;
      case 8:
        return RESUMED;
      case 9:
        return FULLY_DELETE;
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
    return this != DELETE_COMPLETE && this != FULLY_DELETE;
  }
}
