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
 * Represents the view that one partition has of a storage ordinal and its lifecycle state. The
 * status and the times are those of the partition. They can differ from the cluster view of the
 * same storage ordinal in {@link StorageOrdinalManagementRecordValue}. The lifecycle data that is
 * common to all views comes from {@link StorageOrdinalLifecycleRelated}.
 */
@Value.Immutable
@ImmutableProtocol(builder = ImmutableStorageOrdinalPartitionRecordValue.Builder.class)
public interface StorageOrdinalPartitionRecordValue
    extends RecordValue, StorageOrdinalLifecycleRelated {

  /**
   * @return the id of the partition that this view belongs to
   */
  int getPartitionId();
}
