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
package io.camunda.client.api.search.response;

import io.camunda.client.api.response.BaseUserTask;
import java.time.OffsetDateTime;
import java.util.List;

public interface UserTask extends BaseUserTask {

  /** Name of the task */
  String getName();

  /** Name of the process definition */
  String getProcessName();

  /** Completion date of the task */
  OffsetDateTime getCompletionDate();

  /** Whether the task is suspended */
  Boolean isSuspended();

  /**
   * The variables of this user task named in {@link
   * io.camunda.client.api.search.request.UserTaskSearchRequest#includeVariables(List)}, one per
   * name the user task has. If a name exists in several scopes, the value from the scope closest to
   * the user task is used, for example one local to the task before one of the process instance.
   *
   * <p>The values are previews: when {@link Variable#isTruncated()} is true, fetch the full value
   * with the get variable command, using {@link Variable#getVariableKey()}.
   *
   * <p>Empty when no names were requested, or when the user task has none of them. It is always
   * empty for a user task returned by the get user task command, as in the REST API.
   */
  List<Variable> getVariables();
}
