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
 * The lifecycle status of a storage ordinal. A storage ordinal moves through the statuses in the
 * order they are declared here.
 */
public enum StorageOrdinalStatus {
  /** The storage ordinal is created, but it is not yet assigned to new entities. */
  PENDING,

  /** The storage ordinal is the current one, new entities are assigned to it. */
  ACTIVE,

  /**
   * The storage ordinal was rolled over. No new entities are assigned to it, but entities that
   * already have it can still be in progress.
   */
  CLOSED,

  /** All entities of the storage ordinal are finished, so its data does not change anymore. */
  COMPLETED,

  /** The deletion of the data of the storage ordinal is in progress. */
  DELETING,

  /** The data of the storage ordinal is purged from all systems. */
  PURGED
}
