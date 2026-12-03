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
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.intent.CommentIntent;
import org.immutables.value.Value;

/**
 * A comment on a process instance, for example a note a case worker leaves on a case. The record
 * key is the key of the comment.
 *
 * <p>See {@link CommentIntent} for intents.
 */
@Value.Immutable
@ImmutableProtocol(builder = ImmutableCommentRecordValue.Builder.class)
public interface CommentRecordValue extends RecordValue, ProcessInstanceRelated, TenantOwned {

  /**
   * @return the key of the root process instance of the process instance, which is the process
   *     instance itself unless a call activity started it
   */
  long getRootProcessInstanceKey();

  /**
   * @return the BPMN process id of the process definition of the process instance
   */
  String getBpmnProcessId();

  /**
   * @return the text of the comment
   */
  String getContent();

  /**
   * @return the username or client id that created the comment, or an empty string if unknown
   */
  String getCreatorId();

  /**
   * @return the kind of the creator: {@code USER}, {@code CLIENT}, or an empty string if unknown
   */
  String getCreatorType();
}
