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
package io.camunda.zeebe.protocol.record.value;

import io.camunda.zeebe.protocol.record.ImmutableProtocol;
import io.camunda.zeebe.protocol.record.RecordValue;
import org.immutables.value.Value;

/**
 * Represents the cluster view of a storage ordinal and its lifecycle state. The engine issues
 * storage ordinals and moves each one through the statuses of {@link StorageOrdinalStatus}. The
 * lifecycle data that is common to all views comes from {@link StorageOrdinalLifecycleRelated}.
 */
@Value.Immutable
@ImmutableProtocol(builder = ImmutableStorageOrdinalManagementRecordValue.Builder.class)
public interface StorageOrdinalManagementRecordValue
    extends RecordValue, StorageOrdinalLifecycleRelated {

  /**
   * @return the time the storage ordinal was created, in epoch milliseconds, or {@code -1} if it is
   *     not set
   */
  long getCreatedAt();

  /**
   * @return the short code of the rollover strategy that issued the storage ordinal, or an empty
   *     string if it is not set
   */
  String getIssuedByStrategy();

  /**
   * @return the short code of the strategy that closed the storage ordinal, or an empty string if
   *     it is not closed yet
   */
  String getClosedByStrategy();

  /**
   * @return the storage ordinal that this one replaced as the active storage ordinal of its scope,
   *     or {@code -1} if there was none
   */
  int getReplacedStorageOrdinal();
}
