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
package io.camunda.client.api.worker;

import io.camunda.client.api.ExperimentalApi;

/**
 * Job types of the jobs that stand in for call activities stubbed with {@link
 * io.camunda.client.api.command.CreateProcessInstanceCommandStep1.CreateProcessInstanceCommandStep3#stubCallActivities(String...)}.
 * Open a job worker for {@link #jobType(String)} to complete them.
 */
@ExperimentalApi("https://github.com/camunda/camunda/issues/72018")
public final class CallActivityStubs {

  /** Prefix of the stub job type; the BPMN process id of the called process follows it. */
  public static final String JOB_TYPE_PREFIX = "io.camunda.zeebe:callActivityStub:";

  private CallActivityStubs() {}

  /**
   * @param processDefinitionId the BPMN process id of the called process
   * @return the job type of the stub jobs for call activities that call the given process
   */
  public static String jobType(final String processDefinitionId) {
    return JOB_TYPE_PREFIX + processDefinitionId;
  }
}
