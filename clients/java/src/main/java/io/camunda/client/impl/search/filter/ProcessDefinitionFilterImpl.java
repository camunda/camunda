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

import io.camunda.client.api.search.enums.ProcessDefinitionState;
import io.camunda.client.api.search.filter.ProcessDefinitionFilter;
import io.camunda.client.api.search.filter.ProcessDefinitionFilterBase;
import io.camunda.client.api.search.filter.builder.StringProperty;
import io.camunda.client.impl.search.filter.builder.StringPropertyImpl;
import io.camunda.client.impl.search.request.TypedSearchRequestPropertyProvider;
import io.camunda.client.impl.util.EnumUtil;
import io.camunda.client.impl.util.ParseUtil;
import io.camunda.client.protocol.rest.ProcessDefinitionFilterFields;
import java.util.List;
import java.util.function.Consumer;

public class ProcessDefinitionFilterImpl
    extends TypedSearchRequestPropertyProvider<
        io.camunda.client.protocol.rest.ProcessDefinitionFilter>
    implements ProcessDefinitionFilter {

  private final io.camunda.client.protocol.rest.ProcessDefinitionFilter filter;

  public ProcessDefinitionFilterImpl() {
    filter = new io.camunda.client.protocol.rest.ProcessDefinitionFilter();
    // the generated model starts $or as an empty list, which gateways that predate $or on this
    // filter reject as an unknown property; only send it once orFilters(...) adds a group
    filter.set$Or(null);
  }

  @Override
  public ProcessDefinitionFilter isLatestVersion(final boolean latestVersion) {
    filter.setIsLatestVersion(latestVersion);
    return this;
  }

  @Override
  public ProcessDefinitionFilter processDefinitionKey(final long processDefinitionKey) {
    filter.setProcessDefinitionKey(ParseUtil.keyToString(processDefinitionKey));
    return this;
  }

  @Override
  public ProcessDefinitionFilter name(final String name) {
    return name(b -> b.eq(name));
  }

  @Override
  public ProcessDefinitionFilter name(final Consumer<StringProperty> fn) {
    final StringProperty property = new StringPropertyImpl();
    fn.accept(property);
    filter.setName(provideSearchRequestProperty(property));
    return this;
  }

  @Override
  public ProcessDefinitionFilter resourceName(final String resourceName) {
    filter.setResourceName(resourceName);
    return this;
  }

  @Override
  public ProcessDefinitionFilter version(final int version) {
    filter.setVersion(version);
    return this;
  }

  @Override
  public ProcessDefinitionFilter versionTag(final String versionTag) {
    filter.setVersionTag(versionTag);
    return this;
  }

  @Override
  public ProcessDefinitionFilter processDefinitionId(final String processDefinitionId) {
    return processDefinitionId(b -> b.eq(processDefinitionId));
  }

  @Override
  public ProcessDefinitionFilter processDefinitionId(final Consumer<StringProperty> fn) {
    final StringProperty property = new StringPropertyImpl();
    fn.accept(property);
    filter.setProcessDefinitionId(provideSearchRequestProperty(property));
    return this;
  }

  @Override
  public ProcessDefinitionFilter tenantId(final String tenantId) {
    filter.setTenantId(tenantId);
    return this;
  }

  @Override
  public ProcessDefinitionFilter hasStartForm(final boolean hasStartForm) {
    filter.hasStartForm(hasStartForm);
    return this;
  }

  @Override
  public ProcessDefinitionFilter state(final ProcessDefinitionState state) {
    filter.setState(
        EnumUtil.convert(
            state, io.camunda.client.protocol.rest.ProcessDefinitionFilter.StateEnum.class));
    return this;
  }

  @Override
  public ProcessDefinitionFilterBase orFilters(
      final List<Consumer<ProcessDefinitionFilterBase>> filters) {
    for (final Consumer<ProcessDefinitionFilterBase> fn : filters) {
      final ProcessDefinitionFilterImpl orFilter = new ProcessDefinitionFilterImpl();
      fn.accept(orFilter);
      filter.add$OrItem(toFilterFields(orFilter.getSearchRequestProperty()));
    }
    return this;
  }

  private static ProcessDefinitionFilterFields toFilterFields(
      final io.camunda.client.protocol.rest.ProcessDefinitionFilter source) {
    return new ProcessDefinitionFilterFields()
        .name(source.getName())
        .resourceName(source.getResourceName())
        .version(source.getVersion())
        .versionTag(source.getVersionTag())
        .processDefinitionId(source.getProcessDefinitionId())
        .tenantId(source.getTenantId())
        .processDefinitionKey(source.getProcessDefinitionKey())
        .hasStartForm(source.getHasStartForm())
        .state(EnumUtil.convert(source.getState(), ProcessDefinitionFilterFields.StateEnum.class));
  }

  @Override
  protected io.camunda.client.protocol.rest.ProcessDefinitionFilter getSearchRequestProperty() {
    return filter;
  }
}
