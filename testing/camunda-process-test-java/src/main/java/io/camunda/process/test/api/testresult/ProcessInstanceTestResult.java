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

import io.camunda.client.api.search.response.ElementInstance;
import io.camunda.client.api.search.response.Incident;
import io.camunda.client.api.search.response.MessageSubscription;
import io.camunda.client.api.search.response.ProcessInstance;
import java.util.List;
import java.util.Map;

/** The state of a process instance at the time the test result was collected. */
public interface ProcessInstanceTestResult {

  /** Returns the process instance. */
  ProcessInstance getProcessInstance();

  /**
   * Returns the variables of the process instance, by name. The values are JSON-encoded. Local
   * variables of element instances are not included.
   */
  Map<String, String> getVariables();

  /** Returns the incidents of the process instance that are active. */
  List<Incident> getActiveIncidents();

  /** Returns the element instances of the process instance that are active. */
  List<ElementInstance> getActiveElementInstances();

  /** Returns the message subscriptions of the process instance that are active. */
  List<MessageSubscription> getActiveMessageSubscriptions();
}
