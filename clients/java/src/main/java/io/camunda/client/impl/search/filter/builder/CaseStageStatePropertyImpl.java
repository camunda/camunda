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
package io.camunda.client.impl.search.filter.builder;

import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.filter.builder.CaseStageStateProperty;
import io.camunda.client.impl.search.request.TypedSearchRequestPropertyProvider;
import io.camunda.client.impl.util.CollectionUtil;
import io.camunda.client.impl.util.EnumUtil;
import io.camunda.client.protocol.rest.CaseStageStateEnum;
import io.camunda.client.protocol.rest.CaseStageStateFilterProperty;
import java.util.List;
import java.util.stream.Collectors;

public class CaseStageStatePropertyImpl
    extends TypedSearchRequestPropertyProvider<CaseStageStateFilterProperty>
    implements CaseStageStateProperty {

  private final CaseStageStateFilterProperty filterProperty = new CaseStageStateFilterProperty();

  @Override
  public CaseStageStateProperty eq(final CaseStageState value) {
    filterProperty.set$Eq(EnumUtil.convert(value, CaseStageStateEnum.class));
    return this;
  }

  @Override
  public CaseStageStateProperty neq(final CaseStageState value) {
    filterProperty.set$Neq(EnumUtil.convert(value, CaseStageStateEnum.class));
    return this;
  }

  @Override
  public CaseStageStateProperty exists(final boolean value) {
    filterProperty.set$Exists(value);
    return this;
  }

  @Override
  public CaseStageStateProperty in(final List<CaseStageState> values) {
    filterProperty.set$In(
        values.stream()
            .map(value -> EnumUtil.convert(value, CaseStageStateEnum.class))
            .collect(Collectors.toList()));
    return this;
  }

  @Override
  public CaseStageStateProperty in(final CaseStageState... values) {
    return in(CollectionUtil.toList(values));
  }

  @Override
  protected CaseStageStateFilterProperty getSearchRequestProperty() {
    return filterProperty;
  }
}
