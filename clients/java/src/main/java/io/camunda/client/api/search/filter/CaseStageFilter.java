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
package io.camunda.client.api.search.filter;

import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.filter.builder.CaseStageStateProperty;
import io.camunda.client.api.search.filter.builder.StringProperty;
import io.camunda.client.api.search.request.TypedFilterableRequest.SearchRequestFilter;
import java.util.function.Consumer;

public interface CaseStageFilter extends SearchRequestFilter {

  /**
   * Filter by the BPMN element id of the stage.
   *
   * @param value the element id to match
   * @return the updated filter
   */
  CaseStageFilter elementId(String value);

  /**
   * Filter by the BPMN element id of the stage using a {@link StringProperty} consumer.
   *
   * @param fn the element id filter consumer
   * @return the updated filter
   */
  CaseStageFilter elementId(Consumer<StringProperty> fn);

  /**
   * Filter by the state of the stage.
   *
   * @param value the state to match
   * @return the updated filter
   */
  CaseStageFilter state(CaseStageState value);

  /**
   * Filter by the state of the stage using a {@link CaseStageStateProperty} consumer.
   *
   * @param fn the state filter consumer
   * @return the updated filter
   */
  CaseStageFilter state(Consumer<CaseStageStateProperty> fn);
}
