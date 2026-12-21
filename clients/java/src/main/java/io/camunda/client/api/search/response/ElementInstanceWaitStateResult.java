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

import io.camunda.client.api.search.enums.WaitStateElementType;
import io.camunda.client.api.search.enums.WaitStateType;
import java.time.OffsetDateTime;

public interface ElementInstanceWaitStateResult {

  WaitStateType getWaitStateType();

  String getRootProcessInstanceKey();

  String getProcessInstanceKey();

  String getElementInstanceKey();

  String getElementId();

  WaitStateElementType getElementType();

  String getTenantId();

  String getBpmnProcessId();

  /**
   * Returns the wait-state-specific details, or {@code null} if absent. Resolves to {@link
   * JobWaitStateDetails} or {@link MessageWaitStateDetails}.
   */
  WaitStateDetails getDetails();

  /**
   * Returns the date when the element instance entered this wait state, or {@code null} if the wait
   * state was recorded before this information was available.
   */
  OffsetDateTime getStartDate();
}
