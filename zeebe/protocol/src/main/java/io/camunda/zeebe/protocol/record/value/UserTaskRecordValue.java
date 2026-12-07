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
package io.camunda.zeebe.protocol.record.value;

import io.camunda.zeebe.protocol.record.ImmutableProtocol;
import io.camunda.zeebe.protocol.record.RecordValueWithVariables;
import io.camunda.zeebe.protocol.record.intent.UserTaskIntent;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.immutables.value.Value;

/**
 * Represents a user task related event or command.
 *
 * <p>See {@link UserTaskIntent} for intents.
 */
@Value.Immutable
@ImmutableProtocol(builder = ImmutableUserTaskRecordValue.Builder.class)
public interface UserTaskRecordValue
    extends RecordValueWithVariables,
        ProcessInstanceRelated,
        AuditLogProcessInstanceRelated,
        WaitStateRelated,
        TenantOwned {

  long getUserTaskKey();

  String getAssignee();

  List<String> getCandidateGroupsList();

  List<String> getCandidateUsersList();

  String getDueDate();

  String getFollowUpDate();

  long getFormKey();

  List<String> getChangedAttributes();

  String getAction();

  String getExternalFormReference();

  Map<String, String> getCustomHeaders();

  long getCreationTimestamp();

  /**
   * @return the element id of the corresponding user task
   */
  String getElementId();

  /**
   * @return the element instance key of the corresponding user task
   */
  @Override
  long getElementInstanceKey();

  /**
   * @return the bpmn process id of the corresponding process definition
   */
  @Override
  String getBpmnProcessId();

  /**
   * @return the version of the corresponding process definition
   */
  int getProcessDefinitionVersion();

  /**
   * @return the process key of the corresponding process definition
   */
  @Override
  long getProcessDefinitionKey();

  int getPriority();

  /**
   * @return the tags that were set for this user task.
   */
  Set<String> getTags();

  /**
   * Returns the key of the root process instance in the hierarchy. For user tasks in top-level
   * process instances, this is equal to {@link #getProcessInstanceKey()}. For user tasks in child
   * process instances (created via call activities), this is the key of the topmost parent process
   * instance.
   *
   * @return the key of the root process instance, or {@code -1L} if not set for versions prior to
   *     8.9
   */
  long getRootProcessInstanceKey();

  /**
   * Returns the business ID inherited from the owning process instance, captured when the user task
   * is created. A user task in a child process instance carries whatever business ID that child
   * instance was created with.
   *
   * @return the business ID of the owning process instance, or an empty string if it has none (or
   *     for versions prior to 8.10)
   */
  String getBusinessId();

  /**
   * Returns the display name of the user task, evaluated once when the user task is created. It is
   * never updated afterwards, so it is not one of the {@link #getChangedAttributes() changed
   * attributes}.
   *
   * @return the display name, or an empty string if the process model defines none, if its
   *     evaluation yields an empty value, or for records written before 8.11
   */
  String getDisplayName();
}
