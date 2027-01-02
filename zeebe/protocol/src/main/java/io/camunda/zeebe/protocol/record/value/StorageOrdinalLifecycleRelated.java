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

/**
 * Marks a record value that describes one storage ordinal and its lifecycle. It holds the data that
 * is common to the cluster view of a storage ordinal ({@link StorageOrdinalManagementRecordValue})
 * and to the view of one partition ({@link StorageOrdinalPartitionRecordValue}).
 *
 * <p>This is different from {@link StorageOrdinalRelated}. There, the storage ordinal says where
 * the record is stored. Here, the storage ordinal is the subject of the record, and the record is
 * always stored in the main index.
 */
public interface StorageOrdinalLifecycleRelated {

  /**
   * @return the storage ordinal that the record describes. It is the identifier of the storage
   *     ordinal, and it does not say where the record is stored.
   */
  int getStorageOrdinal();

  /**
   * @return the current lifecycle status of the storage ordinal
   */
  StorageOrdinalStatus getStatus();

  /**
   * @return the time when the status last changed, in epoch milliseconds, or {@code -1} if it is
   *     not set. Each change of {@link #getStatus()} sets this time again.
   */
  long getTransitionedAt();

  /**
   * @return the scope id of the strategy that issued the storage ordinal, for example {@code
   *     global}, {@code partition:<partitionId>}, {@code key:<processDefinitionKey>} or {@code
   *     processId:<bpmnProcessId>}, or an empty string if it is not set
   */
  String getIssuedByStrategyScope();

  /**
   * @return the storage ordinal that this one replaced as the active storage ordinal of its scope,
   *     or {@code -1} if there was none
   */
  int getReplacedStorageOrdinal();
}
