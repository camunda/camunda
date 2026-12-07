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

import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.filter.CaseStageFilter;
import io.camunda.client.api.search.filter.builder.CaseStageStateProperty;
import io.camunda.client.api.search.filter.builder.StringProperty;
import io.camunda.client.impl.search.filter.builder.CaseStageStatePropertyImpl;
import io.camunda.client.impl.search.filter.builder.StringPropertyImpl;
import io.camunda.client.impl.search.request.TypedSearchRequestPropertyProvider;
import java.util.function.Consumer;

public class CaseStageFilterImpl
    extends TypedSearchRequestPropertyProvider<io.camunda.client.protocol.rest.CaseStageFilter>
    implements CaseStageFilter {

  private final io.camunda.client.protocol.rest.CaseStageFilter filter;

  public CaseStageFilterImpl() {
    filter = new io.camunda.client.protocol.rest.CaseStageFilter();
  }

  @Override
  protected io.camunda.client.protocol.rest.CaseStageFilter getSearchRequestProperty() {
    return filter;
  }

  @Override
  public CaseStageFilter elementId(final String value) {
    return elementId(f -> f.eq(value));
  }

  @Override
  public CaseStageFilter elementId(final Consumer<StringProperty> fn) {
    final StringProperty property = new StringPropertyImpl();
    fn.accept(property);
    filter.setElementId(provideSearchRequestProperty(property));
    return this;
  }

  @Override
  public CaseStageFilter state(final CaseStageState value) {
    return state(f -> f.eq(value));
  }

  @Override
  public CaseStageFilter state(final Consumer<CaseStageStateProperty> fn) {
    final CaseStageStateProperty property = new CaseStageStatePropertyImpl();
    fn.accept(property);
    filter.setState(provideSearchRequestProperty(property));
    return this;
  }
}
