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
package io.camunda.client.api.search.request;

import io.camunda.client.api.search.filter.UserTaskFilter;
import io.camunda.client.api.search.page.AnyPage;
import io.camunda.client.api.search.response.UserTask;
import io.camunda.client.api.search.sort.UserTaskSort;
import java.util.List;

public interface UserTaskSearchRequest
    extends TypedSearchRequest<UserTaskFilter, UserTaskSort, AnyPage, UserTaskSearchRequest>,
        FinalSearchRequestStep<UserTask> {

  /**
   * Sets the names of the variables to return with each user task, read with {@link
   * UserTask#getVariables()}.
   *
   * <p>The names never filter the user tasks. Unlike {@code fetchVariables} on the lookup user task
   * command, an empty list returns no variables. The request is rejected with a 400 if it names
   * more than 10 variables or if the page limit is greater than 100.
   *
   * <p>Keep the values of the named variables small. The cost of a request grows with the size of
   * its page: user tasks × variables × characters per value. Naming short, known variables (ids,
   * statuses, amounts) keeps the search fast and does not affect other requests served by the
   * cluster; long values make each request heavier, and many of them at the same time slow down
   * every other search.
   *
   * @param includeVariables the names of the variables to return
   * @return the builder for this search request
   */
  UserTaskSearchRequest includeVariables(List<String> includeVariables);

  /**
   * Sets the names of the variables to return with each user task. See {@link
   * #includeVariables(List)} for the semantics and limits.
   */
  UserTaskSearchRequest includeVariables(String... includeVariables);
}
