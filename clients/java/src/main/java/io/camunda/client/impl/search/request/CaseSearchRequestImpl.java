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

import static io.camunda.client.api.search.request.SearchRequestBuilders.anyPage;
import static io.camunda.client.api.search.request.SearchRequestBuilders.caseFilter;
import static io.camunda.client.api.search.request.SearchRequestBuilders.caseSort;

import io.camunda.client.api.CamundaFuture;
import io.camunda.client.api.JsonMapper;
import io.camunda.client.api.search.filter.CaseFilter;
import io.camunda.client.api.search.page.AnyPage;
import io.camunda.client.api.search.request.CaseSearchRequest;
import io.camunda.client.api.search.request.FinalSearchRequestStep;
import io.camunda.client.api.search.response.Case;
import io.camunda.client.api.search.response.SearchResponse;
import io.camunda.client.api.search.sort.CaseSort;
import io.camunda.client.impl.http.HttpCamundaFuture;
import io.camunda.client.impl.http.HttpClient;
import io.camunda.client.impl.search.response.SearchResponseMapper;
import io.camunda.client.protocol.rest.CaseSearchQuery;
import io.camunda.client.protocol.rest.CaseSearchQueryResult;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.apache.hc.client5.http.config.RequestConfig;

public class CaseSearchRequestImpl extends TypedSearchRequestPropertyProvider<CaseSearchQuery>
    implements CaseSearchRequest {

  private final CaseSearchQuery request;
  private final HttpClient httpClient;
  private final JsonMapper jsonMapper;
  private final RequestConfig.Builder httpRequestConfig;

  public CaseSearchRequestImpl(final HttpClient httpClient, final JsonMapper jsonMapper) {
    this.httpClient = httpClient;
    this.jsonMapper = jsonMapper;
    httpRequestConfig = httpClient.newRequestConfig();
    request = new CaseSearchQuery();
  }

  @Override
  public FinalSearchRequestStep<Case> requestTimeout(final Duration requestTimeout) {
    httpRequestConfig.setResponseTimeout(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
    return this;
  }

  @Override
  public CamundaFuture<SearchResponse<Case>> send() {
    final HttpCamundaFuture<SearchResponse<Case>> result = new HttpCamundaFuture<>();
    httpClient.post(
        "/cases/search",
        jsonMapper.toJson(request),
        httpRequestConfig.build(),
        CaseSearchQueryResult.class,
        SearchResponseMapper::toCaseSearchResponse,
        result);
    return result;
  }

  @Override
  public CaseSearchRequest filter(final CaseFilter value) {
    request.setFilter(provideSearchRequestProperty(value));
    return this;
  }

  @Override
  public CaseSearchRequest filter(final Consumer<CaseFilter> fn) {
    return filter(caseFilter(fn));
  }

  @Override
  public CaseSearchRequest page(final AnyPage value) {
    request.setPage(provideSearchRequestProperty(value));
    return this;
  }

  @Override
  public CaseSearchRequest page(final Consumer<AnyPage> fn) {
    return page(anyPage(fn));
  }

  @Override
  public CaseSearchRequest sort(final CaseSort value) {
    request.setSort(
        SearchRequestSortMapper.toCaseSearchQuerySortRequest(provideSearchRequestProperty(value)));
    return this;
  }

  @Override
  public CaseSearchRequest sort(final Consumer<CaseSort> fn) {
    return sort(caseSort(fn));
  }

  @Override
  protected CaseSearchQuery getSearchRequestProperty() {
    return request;
  }
}
