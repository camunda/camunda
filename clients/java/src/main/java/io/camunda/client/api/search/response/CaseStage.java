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

import io.camunda.client.api.search.enums.CaseStageState;
import java.util.List;

public interface CaseStage {

  /** Returns the BPMN element id of the stage. */
  String getElementId();

  /** Returns the name of the stage, or an empty string if it has none. */
  String getName();

  /** Returns whether the case can start with this stage. */
  boolean isStart();

  /** Returns whether the stage is marked as alternative, that is, off the main path of the case. */
  boolean isAlternative();

  /** Returns the state of the stage. */
  CaseStageState getState();

  /**
   * Returns the element ids of the stages the case can enter directly after this stage. Together
   * with {@link #isStart()} this forms the stage graph.
   */
  List<String> getNextStageIds();
}
