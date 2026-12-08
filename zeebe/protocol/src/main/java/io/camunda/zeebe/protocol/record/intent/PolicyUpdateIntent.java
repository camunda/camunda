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

public enum PolicyUpdateIntent implements Intent {
  APPEND_CHUNK(0),
  CHUNK_APPENDED(1),
  APPLY_CHUNK(2),
  CHUNK_APPLIED(3),
  COMMIT_VERSION(4),
  VERSION_COMMITTED(5),
  CANCEL(6),
  CANCELED(7),
  FAILED(8),
  REJECT(9),
  REJECTED(10);

  private final short value;

  PolicyUpdateIntent(final int value) {
    this.value = (short) value;
  }

  @Override
  public short value() {
    return value;
  }

  @Override
  public boolean isEvent() {
    switch (this) {
      case CHUNK_APPENDED:
      case CHUNK_APPLIED:
      case VERSION_COMMITTED:
      case CANCELED:
      case FAILED:
      case REJECTED:
        return true;
      default:
        return false;
    }
  }

  public static Intent from(final short value) {
    switch (value) {
      case 0:
        return APPEND_CHUNK;
      case 1:
        return CHUNK_APPENDED;
      case 2:
        return APPLY_CHUNK;
      case 3:
        return CHUNK_APPLIED;
      case 4:
        return COMMIT_VERSION;
      case 5:
        return VERSION_COMMITTED;
      case 6:
        return CANCEL;
      case 7:
        return CANCELED;
      case 8:
        return FAILED;
      case 9:
        return REJECT;
      case 10:
        return REJECTED;
      default:
        return Intent.UNKNOWN;
    }
  }
}
