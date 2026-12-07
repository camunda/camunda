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
import io.camunda.zeebe.protocol.record.intent.ClusterBehaviorIntent;
import java.util.List;
import org.immutables.value.Value;

/**
 * The behavior version commit: the cluster behavior, which is the set of enabled capabilities and
 * the behavior version, that a partition commits. The command and the event carry the same value.
 *
 * <p>See {@link ClusterBehaviorIntent} for intents.
 */
@Value.Immutable
@ImmutableProtocol(builder = ImmutableClusterBehaviorRecordValue.Builder.class)
public interface ClusterBehaviorRecordValue extends RecordValue {

  /**
   * @return the cluster behavior of the commit, in the form in which it is stored
   */
  EncodedClusterBehaviorValue getClusterBehavior();

  /**
   * A cluster behavior in the form in which it is stored. A capability is identified by its
   * ordinal: every ordinal below {@link #getFirstUnsupportedCapability()} is enabled, and the
   * others are the set bits of {@link #getCapabilityBitmask()}. Only the behavior version is read
   * rather than passed on as stored, see {@link #getBehaviorVersion()}.
   */
  @Value.Immutable
  @ImmutableProtocol(builder = ImmutableEncodedClusterBehaviorValue.Builder.class)
  interface EncodedClusterBehaviorValue {

    /**
     * @return the lowest ordinal that is not enabled; every lower ordinal is enabled
     */
    int getFirstUnsupportedCapability();

    /**
     * @return the enabled ordinals as 64-bit words, starting at the word that contains {@link
     *     #getFirstUnsupportedCapability()}: word {@code i} holds the ordinals {@code 64 * (w + i)}
     *     to {@code 64 * (w + i) + 63}, where {@code w} is {@code getFirstUnsupportedCapability() /
     *     64}. The bits of the ordinals below the first unsupported one are set, and trailing words
     *     without a set bit are left out. The words are signed: a word whose bit 63 is set is
     *     negative.
     */
    List<Long> getCapabilityBitmask();

    /**
     * @return the behavior version, for display and never used to decide which capabilities are
     *     enabled: the stored semantic version without pre-release and build metadata, or an empty
     *     string if it is not known or the stored value is not a semantic version
     */
    String getBehaviorVersion();
  }
}
