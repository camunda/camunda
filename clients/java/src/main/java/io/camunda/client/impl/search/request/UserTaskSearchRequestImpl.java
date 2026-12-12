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
import static io.camunda.client.api.search.request.SearchRequestBuilders.userTaskFilter;
import static io.camunda.client.api.search.request.SearchRequestBuilders.userTaskSort;

import io.camunda.client.api.JsonMapper;
import io.camunda.client.api.search.filter.UserTaskFilter;
import io.camunda.client.api.search.page.AnyPage;
import io.camunda.client.api.search.request.FinalSearchRequestStep;
import io.camunda.client.api.search.request.UserTaskSearchRequest;
import io.camunda.client.api.search.response.SearchResponse;
import io.camunda.client.api.search.response.UserTask;
import io.camunda.client.api.search.sort.UserTaskSort;
import io.camunda.client.impl.http.HttpCamundaFuture;
import io.camunda.client.impl.http.HttpClient;
import io.camunda.client.impl.search.response.SearchResponseMapper;
import io.camunda.client.protocol.rest.UserTaskSearchQuery;
import io.camunda.client.protocol.rest.UserTaskSearchQueryResult;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.apache.hc.client5.http.config.RequestConfig;

public class UserTaskSearchRequestImpl
    extends TypedSearchRequestPropertyProvider<UserTaskSearchQuery>
    implements UserTaskSearchRequest {

  private final UserTaskSearchQuery request;
  private final JsonMapper jsonMapper;
  private final HttpClient httpClient;
  private final RequestConfig.Builder httpRequestConfig;

  public UserTaskSearchRequestImpl(final HttpClient httpClient, final JsonMapper jsonMapper) {
    request = new UserTaskSearchQuery();
    // the generated default is an empty list, which would be sent and counts as set by the API
    request.setIncludeVariables(null);
    this.jsonMapper = jsonMapper;
    this.httpClient = httpClient;
    httpRequestConfig = httpClient.newRequestConfig();
  }

  @Override
  public FinalSearchRequestStep<UserTask> requestTimeout(final Duration requestTimeout) {
    httpRequestConfig.setResponseTimeout(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
    return this;
  }

  @Override
  public HttpCamundaFuture<SearchResponse<UserTask>> send() {
    final HttpCamundaFuture<SearchResponse<UserTask>> result = new HttpCamundaFuture<>();
    httpClient.post(
        "/user-tasks/search",
        jsonMapper.toJson(request),
        httpRequestConfig.build(),
        UserTaskSearchQueryResult.class,
        response -> SearchResponseMapper.toUserTaskSearchResponse(response, jsonMapper),
        result);
    return result;
  }

  @Override
  public UserTaskSearchRequest filter(final UserTaskFilter value) {
    request.setFilter(provideSearchRequestProperty(value));
    return this;
  }

  @Override
  public UserTaskSearchRequest filter(final Consumer<UserTaskFilter> fn) {
    return filter(userTaskFilter(fn));
  }

  @Override
  public UserTaskSearchRequest sort(final UserTaskSort value) {
    request.setSort(
        SearchRequestSortMapper.toUserTaskSearchQuerySortRequest(
            provideSearchRequestProperty(value)));
    return this;
  }

  @Override
  public UserTaskSearchRequest sort(final Consumer<UserTaskSort> fn) {
    return sort(userTaskSort(fn));
  }

  @Override
  public UserTaskSearchRequest page(final AnyPage value) {
    request.setPage(provideSearchRequestProperty(value));
    return this;
  }

  @Override
  public UserTaskSearchRequest page(final Consumer<AnyPage> fn) {
    return page(anyPage(fn));
  }

  @Override
  public UserTaskSearchRequest includeVariables(final List<String> includeVariables) {
    request.setIncludeVariables(includeVariables);
    return this;
  }

  @Override
  public UserTaskSearchRequest includeVariables(final String... includeVariables) {
    return includeVariables(Arrays.asList(includeVariables));
  }

  @Override
  protected UserTaskSearchQuery getSearchRequestProperty() {
    return request;
  }
}
