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
   * Sets the names of the variables to return with each user task. Unlike {@code fetchVariables} on
   * the lookup user task command, an empty list returns no variables: every user task then has an
   * empty {@link UserTask#getVariables()}. If not called, no variables are returned either.
   *
   * <p>The names never filter the user tasks: every user task that matches the filter is returned,
   * with the named variables it has. A name without a matching variable is left out. A name
   * repeated in the list counts toward the limit, and its variable is returned once. Calling it
   * again replaces the names set before.
   *
   * <p>When set, the request is rejected with a 400 if it names more than 10 variables or if the
   * page limit is greater than 100.
   *
   * <p>The values are previews: when {@link
   * io.camunda.client.api.search.response.Variable#isTruncated()} is true, fetch the full value
   * with the get variable command, using the variable key.
   *
   * @param includeVariables the names of the variables to return
   * @return the builder for this search request
   */
  UserTaskSearchRequest includeVariables(List<String> includeVariables);

  /**
   * Sets the names of the variables to return with each user task. Unlike {@code fetchVariables} on
   * the lookup user task command, calling it without names returns no variables. See {@link
   * #includeVariables(List)} for the semantics and limits.
   *
   * @param includeVariables the names of the variables to return
   * @return the builder for this search request
   */
  UserTaskSearchRequest includeVariables(String... includeVariables);
}
