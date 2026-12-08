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
package io.camunda.client.impl.search.filter;

import io.camunda.client.api.search.enums.CaseState;
import io.camunda.client.api.search.filter.CaseFilter;
import io.camunda.client.api.search.filter.CaseStageFilter;
import io.camunda.client.api.search.filter.builder.BasicLongProperty;
import io.camunda.client.api.search.filter.builder.CaseStateProperty;
import io.camunda.client.api.search.filter.builder.StringProperty;
import io.camunda.client.api.search.request.SearchRequestBuilders;
import io.camunda.client.impl.search.filter.builder.BasicLongPropertyImpl;
import io.camunda.client.impl.search.filter.builder.CaseStatePropertyImpl;
import io.camunda.client.impl.search.filter.builder.StringPropertyImpl;
import io.camunda.client.impl.search.request.TypedSearchRequestPropertyProvider;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public class CaseFilterImpl
    extends TypedSearchRequestPropertyProvider<io.camunda.client.protocol.rest.CaseFilter>
    implements CaseFilter {

  private final io.camunda.client.protocol.rest.CaseFilter filter;

  public CaseFilterImpl() {
    filter = new io.camunda.client.protocol.rest.CaseFilter();
  }

  @Override
  protected io.camunda.client.protocol.rest.CaseFilter getSearchRequestProperty() {
    return filter;
  }

  @Override
  public CaseFilter caseKey(final long value) {
    return caseKey(f -> f.eq(value));
  }

  @Override
  public CaseFilter caseKey(final Consumer<BasicLongProperty> fn) {
    final BasicLongProperty property = new BasicLongPropertyImpl();
    fn.accept(property);
    filter.setCaseKey(provideSearchRequestProperty(property));
    return this;
  }

  @Override
  public CaseFilter processInstanceKey(final long value) {
    return processInstanceKey(f -> f.eq(value));
  }

  @Override
  public CaseFilter processInstanceKey(final Consumer<BasicLongProperty> fn) {
    final BasicLongProperty property = new BasicLongPropertyImpl();
    fn.accept(property);
    filter.setProcessInstanceKey(provideSearchRequestProperty(property));
    return this;
  }

  @Override
  public CaseFilter processDefinitionId(final String value) {
    return processDefinitionId(f -> f.eq(value));
  }

  @Override
  public CaseFilter processDefinitionId(final Consumer<StringProperty> fn) {
    final StringProperty property = new StringPropertyImpl();
    fn.accept(property);
    filter.setProcessDefinitionId(provideSearchRequestProperty(property));
    return this;
  }

  @Override
  public CaseFilter tenantId(final String value) {
    return tenantId(f -> f.eq(value));
  }

  @Override
  public CaseFilter tenantId(final Consumer<StringProperty> fn) {
    final StringProperty property = new StringPropertyImpl();
    fn.accept(property);
    filter.setTenantId(provideSearchRequestProperty(property));
    return this;
  }

  @Override
  public CaseFilter businessId(final String value) {
    return businessId(f -> f.eq(value));
  }

  @Override
  public CaseFilter businessId(final Consumer<StringProperty> fn) {
    final StringProperty property = new StringPropertyImpl();
    fn.accept(property);
    filter.setBusinessId(provideSearchRequestProperty(property));
    return this;
  }

  @Override
  public CaseFilter title(final String value) {
    return title(f -> f.eq(value));
  }

  @Override
  public CaseFilter title(final Consumer<StringProperty> fn) {
    final StringProperty property = new StringPropertyImpl();
    fn.accept(property);
    filter.setTitle(provideSearchRequestProperty(property));
    return this;
  }

  @Override
  public CaseFilter state(final CaseState value) {
    return state(f -> f.eq(value));
  }

  @Override
  public CaseFilter state(final Consumer<CaseStateProperty> fn) {
    final CaseStateProperty property = new CaseStatePropertyImpl();
    fn.accept(property);
    filter.setState(provideSearchRequestProperty(property));
    return this;
  }

  @Override
  public CaseFilter stages(final List<Consumer<CaseStageFilter>> stageFilters) {
    filter.setStages(
        stageFilters.stream()
            .map(SearchRequestBuilders::caseStageFilter)
            .map(
                TypedSearchRequestPropertyProvider
                    ::<io.camunda.client.protocol.rest.CaseStageFilter>provideSearchRequestProperty)
            .collect(Collectors.toList()));
    return this;
  }
}
