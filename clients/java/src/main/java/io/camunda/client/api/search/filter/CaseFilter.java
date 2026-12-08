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

import io.camunda.client.api.search.enums.CaseState;
import io.camunda.client.api.search.filter.builder.BasicLongProperty;
import io.camunda.client.api.search.filter.builder.CaseStateProperty;
import io.camunda.client.api.search.filter.builder.StringProperty;
import io.camunda.client.api.search.request.TypedFilterableRequest.SearchRequestFilter;
import java.util.List;
import java.util.function.Consumer;

public interface CaseFilter extends SearchRequestFilter {

  /**
   * Filter cases by their unique key.
   *
   * @param value the their unique key to match
   * @return the updated filter
   */
  CaseFilter caseKey(long value);

  /**
   * Filter cases by their unique key using a {@link BasicLongProperty} consumer.
   *
   * @param fn the their unique key filter consumer
   * @return the updated filter
   */
  CaseFilter caseKey(Consumer<BasicLongProperty> fn);

  /**
   * Filter cases by the key of the process instance they run in.
   *
   * @param value the the key of the process instance they run in to match
   * @return the updated filter
   */
  CaseFilter processInstanceKey(long value);

  /**
   * Filter cases by the key of the process instance they run in using a {@link BasicLongProperty}
   * consumer.
   *
   * @param fn the the key of the process instance they run in filter consumer
   * @return the updated filter
   */
  CaseFilter processInstanceKey(Consumer<BasicLongProperty> fn);

  /**
   * Filter cases by the BPMN process id of the process definition they belong to.
   *
   * @param value the the BPMN process id of the process definition they belong to to match
   * @return the updated filter
   */
  CaseFilter processDefinitionId(String value);

  /**
   * Filter cases by the BPMN process id of the process definition they belong to using a {@link
   * StringProperty} consumer.
   *
   * @param fn the the BPMN process id of the process definition they belong to filter consumer
   * @return the updated filter
   */
  CaseFilter processDefinitionId(Consumer<StringProperty> fn);

  /**
   * Filter cases by their tenant id.
   *
   * @param value the their tenant id to match
   * @return the updated filter
   */
  CaseFilter tenantId(String value);

  /**
   * Filter cases by their tenant id using a {@link StringProperty} consumer.
   *
   * @param fn the their tenant id filter consumer
   * @return the updated filter
   */
  CaseFilter tenantId(Consumer<StringProperty> fn);

  /**
   * Filter cases by their business id.
   *
   * @param value the their business id to match
   * @return the updated filter
   */
  CaseFilter businessId(String value);

  /**
   * Filter cases by their business id using a {@link StringProperty} consumer.
   *
   * @param fn the their business id filter consumer
   * @return the updated filter
   */
  CaseFilter businessId(Consumer<StringProperty> fn);

  /**
   * Filter cases by their title.
   *
   * @param value the their title to match
   * @return the updated filter
   */
  CaseFilter title(String value);

  /**
   * Filter cases by their title using a {@link StringProperty} consumer.
   *
   * @param fn the their title filter consumer
   * @return the updated filter
   */
  CaseFilter title(Consumer<StringProperty> fn);

  /**
   * Filter cases by their state.
   *
   * @param value the their state to match
   * @return the updated filter
   */
  CaseFilter state(CaseState value);

  /**
   * Filter cases by their state using a {@link CaseStateProperty} consumer.
   *
   * @param fn the their state filter consumer
   * @return the updated filter
   */
  CaseFilter state(Consumer<CaseStateProperty> fn);

  /**
   * Filter cases by their stages. A case matches an entry when at least one of its stages matches
   * all properties of that entry. The case must match every entry.
   *
   * @param stageFilters the stage filter entries
   * @return the updated filter
   */
  CaseFilter stages(List<Consumer<CaseStageFilter>> stageFilters);
}
