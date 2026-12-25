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
package io.camunda.zeebe.model.bpmn.instance.zeebe;

import io.camunda.zeebe.model.bpmn.instance.BpmnModelElementInstance;

/** Defines optional activation limits for a BPMN flow node or defaults for the process. */
public interface ZeebeExecutionLimitDefinition extends BpmnModelElementInstance {

  /** Returns the activation cap as written in the model, or {@code null} if omitted. */
  String getMaxActivations();

  void setMaxActivations(String maxActivations);

  /**
   * Returns the allowance after incident resolution, including the resumed activation, or {@code
   * null} if omitted.
   */
  String getRetryActivations();

  void setRetryActivations(String retryActivations);
}
