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

package io.camunda.zeebe.model.bpmn.builder;

import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.instance.SubProcess;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeStage;

/**
 * @author Sebastian Menski
 */
public class AbstractSubProcessBuilder<B extends AbstractSubProcessBuilder<B>>
    extends AbstractActivityBuilder<B, SubProcess> {

  protected AbstractSubProcessBuilder(
      final BpmnModelInstance modelInstance, final SubProcess element, final Class<?> selfType) {
    super(modelInstance, element, selfType);
  }

  public EmbeddedSubProcessBuilder embeddedSubProcess() {
    return new EmbeddedSubProcessBuilder(this);
  }

  /**
   * Sets the sub process to be triggered by an event.
   *
   * @return the builder object
   */
  public B triggerByEvent() {
    element.setTriggeredByEvent(true);
    return myself;
  }

  /** camunda extensions */

  /**
   * Marks the sub process as a stage of a case. The marker is only valid on a top-level sub process
   * of a process that is marked as a case.
   *
   * @return the builder object
   */
  public B zeebeStage() {
    return addExtensionElement(ZeebeStage.class, stage -> {});
  }

  /**
   * Marks the sub process as a stage of a case, with the given {@code alternative} flag.
   *
   * @param alternative whether the stage is off the main path of the case
   * @return the builder object
   */
  public B zeebeStage(final boolean alternative) {
    return addExtensionElement(ZeebeStage.class, stage -> stage.setAlternative(alternative));
  }
}
