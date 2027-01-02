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
package io.camunda.client.impl.search.request;

import static io.camunda.client.api.search.request.SearchRequestBuilders.elementInstanceVariableFilter;
import static io.camunda.client.api.search.request.SearchRequestBuilders.offsetPage;
import static io.camunda.client.api.search.request.SearchRequestBuilders.variableSort;

import io.camunda.client.api.CamundaFuture;
import io.camunda.client.api.JsonMapper;
import io.camunda.client.api.search.filter.ElementInstanceVariableFilter;
import io.camunda.client.api.search.page.OffsetPage;
import io.camunda.client.api.search.request.ElementInstanceEffectiveVariableSearchRequest;
import io.camunda.client.api.search.request.FinalSearchRequestStep;
import io.camunda.client.api.search.response.SearchResponse;
import io.camunda.client.api.search.response.Variable;
import io.camunda.client.api.search.sort.VariableSort;
import io.camunda.client.impl.http.HttpCamundaFuture;
import io.camunda.client.impl.http.HttpClient;
import io.camunda.client.impl.search.response.SearchResponseMapper;
import io.camunda.client.protocol.rest.ElementInstanceEffectiveVariableSearchQueryRequest;
import io.camunda.client.protocol.rest.VariableSearchQueryResult;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.apache.hc.client5.http.config.RequestConfig;

public class ElementInstanceEffectiveVariableSearchRequestImpl
    extends TypedSearchRequestPropertyProvider<ElementInstanceEffectiveVariableSearchQueryRequest>
    implements ElementInstanceEffectiveVariableSearchRequest {

  private final ElementInstanceEffectiveVariableSearchQueryRequest request;
  private final HttpClient httpClient;
  private final RequestConfig.Builder httpRequestConfig;
  private final JsonMapper jsonMapper;
  private final long elementInstanceKey;
  private boolean withFullValues = false;

  public ElementInstanceEffectiveVariableSearchRequestImpl(
      final HttpClient httpClient, final JsonMapper jsonMapper, final long elementInstanceKey) {
    this.httpClient = httpClient;
    this.jsonMapper = jsonMapper;
    this.elementInstanceKey = elementInstanceKey;
    httpRequestConfig = httpClient.newRequestConfig();
    request = new ElementInstanceEffectiveVariableSearchQueryRequest();
  }

  @Override
  public FinalSearchRequestStep<Variable> requestTimeout(final Duration requestTimeout) {
    httpRequestConfig.setResponseTimeout(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
    return this;
  }

  @Override
  public CamundaFuture<SearchResponse<Variable>> send() {
    final HttpCamundaFuture<SearchResponse<Variable>> result = new HttpCamundaFuture<>();

    final Map<String, String> queryParams = new HashMap<>();
    if (withFullValues) {
      queryParams.put("truncateValues", String.valueOf(false));
    }
    httpClient.post(
        String.format("/element-instances/%d/effective-variables/search", elementInstanceKey),
        queryParams,
        jsonMapper.toJson(request),
        httpRequestConfig.build(),
        VariableSearchQueryResult.class,
        r -> SearchResponseMapper.toVariableSearchResponse(r, jsonMapper),
        result);
    return result;
  }

  @Override
  public ElementInstanceEffectiveVariableSearchRequest filter(
      final ElementInstanceVariableFilter value) {
    request.setFilter(provideSearchRequestProperty(value));
    return this;
  }

  @Override
  public ElementInstanceEffectiveVariableSearchRequest filter(
      final Consumer<ElementInstanceVariableFilter> fn) {
    return filter(elementInstanceVariableFilter(fn));
  }

  @Override
  public ElementInstanceEffectiveVariableSearchRequest sort(final VariableSort value) {
    request.setSort(
        SearchRequestSortMapper.toElementInstanceVariableSearchQuerySortRequest(
            provideSearchRequestProperty(value)));
    return this;
  }

  @Override
  public ElementInstanceEffectiveVariableSearchRequest sort(final Consumer<VariableSort> fn) {
    return sort(variableSort(fn));
  }

  @Override
  public ElementInstanceEffectiveVariableSearchRequest page(final OffsetPage value) {
    request.setPage(provideSearchRequestProperty(value));
    return this;
  }

  @Override
  public ElementInstanceEffectiveVariableSearchRequest page(final Consumer<OffsetPage> fn) {
    return page(offsetPage(fn));
  }

  @Override
  public ElementInstanceEffectiveVariableSearchRequest withFullValues() {
    withFullValues = true;
    return this;
  }

  @Override
  protected ElementInstanceEffectiveVariableSearchQueryRequest getSearchRequestProperty() {
    return request;
  }
}
