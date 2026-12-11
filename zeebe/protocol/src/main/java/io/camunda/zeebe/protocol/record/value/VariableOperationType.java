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

/**
 * Defines what wrote the value of a variable. There is one type per write path, so a reader can
 * tell apart, for example, a job completion from an output mapping.
 *
 * <p>The types fall into two groups. A requester type names the request that sent the value, such
 * as {@link #JOB_COMPLETION}. An engine type names the model element or property that produced the
 * value, such as {@link #OUTPUT_MAPPING} or {@link #MULTI_INSTANCE_LOOP_COUNTER}. {@link #UNKNOWN}
 * is used for records written before the source was tracked and for anything not covered by another
 * type.
 *
 * <p>The element that caused the write is on the variable source, see {@link
 * VariableSourceValue#getElementInstanceKey()} and {@link VariableSourceValue#getElementId()}.
 */
public enum VariableOperationType {

  /** A set variables request. */
  API,

  /**
   * The values that the user sends when completing a native user task. The engine writes them with
   * this type when the task has no output mappings. With output mappings, it sets them on the task
   * as {@link #USER_TASK_COMPLETION_LOCAL} and writes the mapped results as {@link
   * #USER_TASK_COMPLETION_OUTPUT_MAPPING}.
   */
  USER_TASK_COMPLETION,

  /**
   * The values that the user sends when completing a native user task, set on the task itself. The
   * engine writes them only when the task has output mappings, so that the mappings can read them.
   * The audit log does not record them, and the variable history stores them as {@link
   * #USER_TASK_COMPLETION}.
   */
  USER_TASK_COMPLETION_LOCAL,

  /**
   * The results of the output mappings of a native user task, written by the engine. The audit log
   * records these writes with the identity on the record. The variable history stores them as
   * {@link #OUTPUT_MAPPING}, with the engine as the actor.
   */
  USER_TASK_COMPLETION_OUTPUT_MAPPING,

  /** A create process instance request with variables. */
  PROCESS_INSTANCE_CREATION,

  /** The variable instructions of a process instance modification. */
  PROCESS_INSTANCE_MODIFICATION,

  /**
   * A job completion. This includes job-based script and business rule tasks, and the job result of
   * an ad-hoc sub-process.
   *
   * <p>For an ad-hoc sub-process job, the causing element is the ad-hoc sub-process. This holds for
   * the job variables and for the variables of the activities that the job result activates.
   */
  JOB_COMPLETION,

  /**
   * A fail job request with variables. The causing element is the element of the job. For a
   * listener job, that is the element that owns the listener.
   */
  JOB_FAILURE,

  /**
   * A throw error request from a job with variables. The causing element is the error catch event.
   *
   * <p>If catching the error waits for listener jobs that run on termination, such as cancel
   * execution listeners of a called process or canceling task listeners of a user task, the
   * variables carry the identity of the worker that completed the last of these jobs.
   */
  JOB_ERROR,

  /**
   * The completion of an execution listener job, for a {@code beforeAll}, start, end or cancel
   * listener. The causing element is the element that owns the listener. For a {@code beforeAll}
   * listener, that is the multi-instance body.
   *
   * <p>If a suspension of the process instance delays the completion, the variables carry no
   * identity, because the engine writes the buffered command without one.
   */
  EXECUTION_LISTENER_COMPLETION,

  /**
   * A set variables request on a user task with {@code updating} task listeners, applied when the
   * last listener job completes. The request sets the values, and the worker that completes that
   * job is credited with the change. A user task completion with {@code completing} listeners keeps
   * its own types, for example {@link #USER_TASK_COMPLETION}.
   */
  TASK_LISTENER_COMPLETION,

  /**
   * The payload of a message. The causing element is the element that caught the message. The
   * identity on the record is not always the publisher's.
   */
  MESSAGE_CORRELATION,

  /**
   * The payload of a signal, sent by a broadcast signal request or by a process that throws the
   * signal.
   */
  SIGNAL_BROADCAST,

  /**
   * An evaluate conditional request with variables. The causing element is the conditional start
   * event that started the process instance.
   *
   * <p>If the process has start execution listeners, the variables carry the identity of the worker
   * that completed the last of these jobs.
   */
  CONDITIONAL_EVALUATION,

  /**
   * A request that activates ad-hoc sub-process activities with variables. The causing element is
   * the ad-hoc sub-process. The variables of the elements that a job result activates use {@link
   * #JOB_COMPLETION}.
   */
  AD_HOC_SUB_PROCESS_ACTIVATION,

  /** The result of an input mapping, written by the engine. */
  INPUT_MAPPING,

  /**
   * The result of an output mapping, written by the engine. A native user task uses {@link
   * #USER_TASK_COMPLETION_OUTPUT_MAPPING} instead.
   */
  OUTPUT_MAPPING,

  /** The result variable of a FEEL script task, written by the engine. */
  SCRIPT_RESULT,

  /** The result variable of a business rule task with a called decision, written by the engine. */
  DECISION_RESULT,

  /**
   * The copy from the parent into the child process instance of a call activity, by the engine. It
   * holds the variables visible from the call activity, or only its local variables, such as the
   * input mapping results, when parent variables do not propagate.
   *
   * <p>The causing element is the call activity. It belongs to the parent process instance, not to
   * the process instance of the variable.
   */
  CALL_ACTIVITY_INPUT,

  /**
   * The copy from the child into the parent process instance when a call activity completes, by the
   * engine. It holds the variables that reach the parent, and the local copy on the call activity
   * that is made when output mappings exist or when child variables do not propagate.
   *
   * <p>The causing element is the call activity.
   */
  CALL_ACTIVITY_OUTPUT,

  /**
   * The input element variable of a multi-instance inner instance, written by the engine. The
   * causing element is the multi-instance body, which has the same element id as the activity.
   */
  MULTI_INSTANCE_INPUT_ELEMENT,

  /**
   * The loop counter variable of a multi-instance inner instance, written by the engine. The
   * causing element is the multi-instance body, which has the same element id as the activity.
   */
  MULTI_INSTANCE_LOOP_COUNTER,

  /**
   * The output element variable of a multi-instance inner instance, created with a nil value by the
   * engine. The causing element is the multi-instance body, which has the same element id as the
   * activity. If the output element has the same name as the input element or as {@code
   * loopCounter}, the engine writes no separate output element variable, and the one variable
   * carries {@link #MULTI_INSTANCE_INPUT_ELEMENT} or {@link #MULTI_INSTANCE_LOOP_COUNTER}.
   */
  MULTI_INSTANCE_OUTPUT_ELEMENT,

  /**
   * The output collection of a multi-instance activity, written by the engine when it creates the
   * collection, when an inner instance completes and fills an item, and when the multi-instance
   * body propagates the final collection to the nearest enclosing scope that has it, or else to the
   * process instance. The causing element is the multi-instance body, which has the same element id
   * as the activity. The item that an inner instance fills is given by {@link
   * VariableSourceValue#getItemIndex()}.
   */
  MULTI_INSTANCE_OUTPUT_COLLECTION,

  /**
   * The {@code adHocSubProcessElements} variable of an ad-hoc sub-process, which holds metadata
   * about its available activities, written by the engine. A process instance migration also uses
   * this type when it rewrites the variable for the target process definition.
   *
   * <p>The causing element is the ad-hoc sub-process. After a migration, its element id is the one
   * in the target process definition.
   */
  AD_HOC_SUB_PROCESS_METADATA,

  /**
   * The output element variable of an ad-hoc sub-process inner instance, created with a nil value
   * by the engine. The causing element is the ad-hoc sub-process, not the inner instance.
   */
  AD_HOC_SUB_PROCESS_OUTPUT_ELEMENT,

  /**
   * The output collection of an ad-hoc sub-process, written by the engine when it creates the
   * collection, when an inner instance completes and appends its output element, and when the
   * ad-hoc sub-process propagates the final collection to the nearest enclosing scope that has it,
   * or else to the process instance. The causing element is the ad-hoc sub-process. The item that
   * an append adds is given by {@link VariableSourceValue#getItemIndex()}.
   */
  AD_HOC_SUB_PROCESS_OUTPUT_COLLECTION,

  /** A write that is not tracked, such as a record written before the source was tracked. */
  UNKNOWN
}
