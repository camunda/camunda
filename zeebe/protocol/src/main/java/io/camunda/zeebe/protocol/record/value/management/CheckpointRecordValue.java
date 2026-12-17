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
package io.camunda.zeebe.protocol.record.value.management;

import io.camunda.zeebe.protocol.record.ImmutableProtocol;
import io.camunda.zeebe.protocol.record.RecordValue;
import org.immutables.value.Value;

/** Represents a checkpoint related command or event. */
@Value.Immutable
@ImmutableProtocol(builder = ImmutableCheckpointRecordValue.Builder.class)
public interface CheckpointRecordValue extends RecordValue {

  /**
   * @return id of the checkpoint
   */
  long getCheckpointId();

  /**
   * @return the position of the checkpoint
   */
  long getCheckpointPosition();

  /**
   * @return the type of the checkpoint
   */
  CheckpointType getCheckpointType();

  long getFirstLogPosition();

  /**
   * @return the id of the snapshot reserved for the backup of this checkpoint before the checkpoint
   *     was written, or an empty string if none was reserved
   */
  String getSnapshotId();

  /**
   * @return the checkpoint position of the previous confirmed backup that this backup's uploaded
   *     log was verified to continue without a gap, even when {@link #getFirstLogPosition()}
   *     reflects a newer snapshot boundary; {@code 0} when the log was verified not to continue the
   *     previous backup; {@code -1} for legacy records or when continuity was not verified
   */
  @Value.Default
  default long getContiguousWithBackupPosition() {
    return -1L;
  }

  /**
   * @return the number of partitions the partition group had when the checkpoint was created;
   *     {@code 0} if it was created while scaling, or for legacy records
   */
  @Value.Default
  default int getNumberOfPartitions() {
    return 0;
  }

  /**
   * @return the checkpoint creation time in epoch milliseconds, or {@code -1} if not recorded
   */
  @Value.Default
  default long getCheckpointTimestamp() {
    return -1L;
  }
}
