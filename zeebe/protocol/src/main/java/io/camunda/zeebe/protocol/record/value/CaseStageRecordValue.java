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
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import java.util.List;
import org.immutables.value.Value;

/**
 * A stage of a case, modeled by a BPMN element of the process of the case.
 *
 * <p>See {@link CaseStageIntent} for intents.
 */
@Value.Immutable
@ImmutableProtocol(builder = ImmutableCaseStageRecordValue.Builder.class)
public interface CaseStageRecordValue extends RecordValue, ProcessInstanceRelated, TenantOwned {

  /**
   * @return the key of the case this stage belongs to
   */
  long getCaseKey();

  /**
   * @return the id of the BPMN element that models the stage, which identifies the stage within its
   *     case
   */
  String getElementId();

  /**
   * @return the name of the stage, or an empty string if it has none
   */
  String getName();

  /**
   * @return the state of the stage
   */
  CaseStageState getState();

  /**
   * @return {@code true} if the case can start with this stage
   */
  boolean isStart();

  /**
   * @return {@code true} if the stage is marked as alternative
   */
  boolean isAlternative();

  /**
   * @return the element ids of the stages the case can enter directly after this stage, or an empty
   *     list if none
   */
  List<String> getNextStageIds();

  /**
   * @return the key of the root process instance of the case this stage belongs to
   */
  long getProcessInstanceKey();

  /**
   * @return the BPMN process id of the process definition of the root process instance
   */
  String getBpmnProcessId();
}
