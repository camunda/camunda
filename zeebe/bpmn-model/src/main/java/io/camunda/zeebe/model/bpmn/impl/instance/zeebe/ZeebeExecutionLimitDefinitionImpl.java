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
package io.camunda.zeebe.model.bpmn.impl.instance.zeebe;

import io.camunda.zeebe.model.bpmn.impl.BpmnModelConstants;
import io.camunda.zeebe.model.bpmn.impl.ZeebeConstants;
import io.camunda.zeebe.model.bpmn.impl.instance.BpmnModelElementInstanceImpl;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeExecutionLimitDefinition;
import org.camunda.bpm.model.xml.ModelBuilder;
import org.camunda.bpm.model.xml.impl.instance.ModelTypeInstanceContext;
import org.camunda.bpm.model.xml.type.ModelElementTypeBuilder;
import org.camunda.bpm.model.xml.type.attribute.Attribute;

public class ZeebeExecutionLimitDefinitionImpl extends BpmnModelElementInstanceImpl
    implements ZeebeExecutionLimitDefinition {

  private static Attribute<String> maxActivationsAttribute;
  private static Attribute<String> retryActivationsAttribute;

  public ZeebeExecutionLimitDefinitionImpl(final ModelTypeInstanceContext context) {
    super(context);
  }

  public static void registerType(final ModelBuilder modelBuilder) {
    final ModelElementTypeBuilder typeBuilder =
        modelBuilder
            .defineType(
                ZeebeExecutionLimitDefinition.class,
                ZeebeConstants.ELEMENT_EXECUTION_LIMIT_DEFINITION)
            .namespaceUri(BpmnModelConstants.ZEEBE_NS)
            .instanceProvider(ZeebeExecutionLimitDefinitionImpl::new);

    maxActivationsAttribute =
        typeBuilder
            .stringAttribute(ZeebeConstants.ATTRIBUTE_MAX_ACTIVATIONS)
            .namespace(BpmnModelConstants.ZEEBE_NS)
            .build();
    retryActivationsAttribute =
        typeBuilder
            .stringAttribute(ZeebeConstants.ATTRIBUTE_RETRY_ACTIVATIONS)
            .namespace(BpmnModelConstants.ZEEBE_NS)
            .build();
    typeBuilder.build();
  }

  @Override
  public String getMaxActivations() {
    return getLiteral(maxActivationsAttribute, ZeebeConstants.ATTRIBUTE_MAX_ACTIVATIONS);
  }

  @Override
  public void setMaxActivations(final String maxActivations) {
    maxActivationsAttribute.setValue(this, maxActivations);
  }

  @Override
  public String getRetryActivations() {
    return getLiteral(retryActivationsAttribute, ZeebeConstants.ATTRIBUTE_RETRY_ACTIVATIONS);
  }

  @Override
  public void setRetryActivations(final String retryActivations) {
    retryActivationsAttribute.setValue(this, retryActivations);
  }

  private String getLiteral(final Attribute<String> attribute, final String name) {
    final String value = attribute.getValue(this);
    if (value != null) {
      return value;
    }
    // The XML model returns null for both absent and explicitly empty attributes.
    return getDomElement().hasAttribute(name)
            || getDomElement().hasAttribute(BpmnModelConstants.ZEEBE_NS, name)
        ? ""
        : null;
  }
}
