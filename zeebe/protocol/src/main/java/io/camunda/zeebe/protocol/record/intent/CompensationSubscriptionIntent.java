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

public enum CompensationSubscriptionIntent implements Intent {
  CREATED((short) 0),
  TRIGGERED((short) 1),
  COMPLETED((short) 2),
  DELETED((short) 3),
  MIGRATED((short) 4),
  HANDLER_ASSIGNED((short) 5);

  private final short value;

  CompensationSubscriptionIntent(final short value) {
    this.value = value;
  }

  public static Intent from(final short value) {
    switch (value) {
      case 0:
        return CREATED;
      case 1:
        return TRIGGERED;
      case 2:
        return COMPLETED;
      case 3:
        return DELETED;
      case 4:
        return MIGRATED;
      case 5:
        return HANDLER_ASSIGNED;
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
