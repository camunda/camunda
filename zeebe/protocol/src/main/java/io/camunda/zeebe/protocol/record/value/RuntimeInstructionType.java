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

/** Defines the types of runtime instructions that can be used in process instance creation. */
public enum RuntimeInstructionType {
  /** Instruction to terminate a process instance. */
  TERMINATE_PROCESS_INSTANCE,
  /**
   * Instruction to stub the call activities that call the listed process ids, for the lifetime of
   * the created process instance. The ids are carried in {@link
   * ProcessInstanceCreationRecordValue.ProcessInstanceCreationRuntimeInstructionValue#getBpmnProcessIds()}.
   *
   * @since 8.11
   */
  STUB_CALL_ACTIVITIES
}
