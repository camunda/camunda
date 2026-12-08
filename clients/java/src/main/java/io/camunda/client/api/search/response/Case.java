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
package io.camunda.client.api.search.response;

import io.camunda.client.api.search.enums.CaseState;
import java.util.List;

public interface Case {

  /** Returns the unique key of the case. */
  long getCaseKey();

  /** Returns the key of the process instance the case relates to. */
  long getProcessInstanceKey();

  /** Returns the BPMN process id of the process definition the case belongs to. */
  String getProcessDefinitionId();

  /** Returns the tenant id of the case. */
  String getTenantId();

  /** Returns the business id of the case, or {@code null} if none was provided. */
  String getBusinessId();

  /** Returns the title of the case, or {@code null} if it has none. */
  String getTitle();

  /** Returns the state of the case. */
  CaseState getState();

  /** Returns the stages of the case with their state and the stage graph. */
  List<CaseStage> getStages();
}
