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
import io.camunda.zeebe.model.bpmn.ProcessType;
import io.camunda.zeebe.model.bpmn.instance.Process;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeExecutionLimitDefinition;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeJobPriorityDefinition;

/**
 * @author Sebastian Menski
 */
public abstract class AbstractProcessBuilder<B extends AbstractProcessBuilder<B>>
    extends AbstractCallableElementBuilder<B, Process> {

  protected AbstractProcessBuilder(
      final BpmnModelInstance modelInstance, final Process element, final Class<?> selfType) {
    super(modelInstance, element, selfType);
  }

  /**
   * Sets the process type for this.
   *
   * @param processType the process type to set
   * @return the builder object
   */
  public B processType(final ProcessType processType) {
    element.setProcessType(processType);
    return myself;
  }

  /**
   * Sets this closed.
   *
   * @return the builder object
   */
  public B closed() {
    element.setClosed(true);
    return myself;
  }

  /**
   * Sets this executable.
   *
   * @return the builder object
   */
  public B executable() {
    element.setExecutable(true);
    return myself;
  }

  public B zeebeJobPriority(final String priority) {
    final ZeebeJobPriorityDefinition jobPriorityDefinition =
        myself.getCreateSingleExtensionElement(ZeebeJobPriorityDefinition.class);
    jobPriorityDefinition.setPriority(priority);
    return myself;
  }

  public B zeebeJobPriorityExpression(final String expression) {
    return zeebeJobPriority(asZeebeExpression(expression));
  }

  public B zeebeMaxActivations(final int maxActivations) {
    getCreateSingleExtensionElement(ZeebeExecutionLimitDefinition.class)
        .setMaxActivations(Integer.toString(maxActivations));
    return myself;
  }

  public B zeebeRetryActivations(final int retryActivations) {
    getCreateSingleExtensionElement(ZeebeExecutionLimitDefinition.class)
        .setRetryActivations(Integer.toString(retryActivations));
    return myself;
  }
}
