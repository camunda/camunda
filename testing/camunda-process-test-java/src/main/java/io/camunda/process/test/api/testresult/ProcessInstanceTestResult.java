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
package io.camunda.process.test.api.testresult;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.util.List;
import java.util.Map;
import org.immutables.value.Value;

/**
 * The result of a process instance that was created during a test case: its state and what it is
 * waiting for. It contains no client objects and can be serialized to JSON.
 */
@Value.Immutable
@JsonDeserialize(builder = ImmutableProcessInstanceTestResult.Builder.class)
public interface ProcessInstanceTestResult {

  /** Returns the ID of the process definition. */
  String getProcessDefinitionId();

  /** Returns the version of the process definition. */
  int getProcessDefinitionVersion();

  /**
   * Returns the key of the process instance. It is a string, so that clients with a limited number
   * range, such as JavaScript, don't round it.
   */
  String getProcessInstanceKey();

  /**
   * Returns the state of the process instance, for example, {@code ACTIVE} or {@code COMPLETED}.
   */
  String getState();

  /**
   * Returns the variables of the process instance, by name. The values are JSON values. Local
   * variables of element instances are not included.
   */
  Map<String, JsonNode> getVariables();

  /** Returns the element instances of the process instance that are active. */
  List<ElementInstanceResult> getActiveElementInstances();

  /** Returns the incidents of the process instance that are active. */
  List<IncidentResult> getActiveIncidents();

  /** Returns the message subscriptions of the process instance that are active. */
  List<MessageSubscriptionResult> getActiveMessageSubscriptions();
}
