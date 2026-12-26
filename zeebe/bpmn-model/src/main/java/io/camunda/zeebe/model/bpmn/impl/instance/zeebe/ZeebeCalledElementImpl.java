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
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeBindingType;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeCalledElement;
import org.camunda.bpm.model.xml.ModelBuilder;
import org.camunda.bpm.model.xml.impl.instance.ModelTypeInstanceContext;
import org.camunda.bpm.model.xml.type.ModelElementTypeBuilder;
import org.camunda.bpm.model.xml.type.attribute.Attribute;

public class ZeebeCalledElementImpl extends BpmnModelElementInstanceImpl
    implements ZeebeCalledElement {

  private static Attribute<String> processIdAttribute;
  private static Attribute<String> businessIdAttribute;
  private static Attribute<String> tenantIdAttribute;
  private static Attribute<Boolean> propagateAllChildVariablesAttribute;
  private static Attribute<Boolean> propagateAllParentVariablesAttribute;
  private static Attribute<ZeebeBindingType> bindingTypeAttribute;
  private static Attribute<String> versionTagAttribute;

  public ZeebeCalledElementImpl(final ModelTypeInstanceContext instanceContext) {
    super(instanceContext);
  }

  @Override
  public String getProcessId() {
    return processIdAttribute.getValue(this);
  }

  @Override
  public void setProcessId(final String processId) {
    processIdAttribute.setValue(this, processId);
  }

  @Override
  public String getBusinessId() {
    return businessIdAttribute.getValue(this);
  }

  @Override
  public void setBusinessId(final String businessId) {
    businessIdAttribute.setValue(this, businessId);
  }

  @Override
  public boolean hasBusinessId() {
    // The attribute is registered in the Zeebe namespace, but because the calledElement itself is
    // in that namespace the attribute is serialized unprefixed (i.e. stored under the null/local
    // namespace).
    // Check both so presence detection is robust regardless of how it was written.
    return getDomElement().hasAttribute(ZeebeConstants.ATTRIBUTE_BUSINESS_ID)
        || getDomElement()
            .hasAttribute(BpmnModelConstants.ZEEBE_NS, ZeebeConstants.ATTRIBUTE_BUSINESS_ID);
  }

  @Override
  public String getTenantId() {
    return tenantIdAttribute.getValue(this);
  }

  @Override
  public void setTenantId(final String tenantId) {
    tenantIdAttribute.setValue(this, tenantId);
  }

  @Override
  public boolean isPropagateAllChildVariablesEnabled() {
    return propagateAllChildVariablesAttribute.getValue(this);
  }

  @Override
  public void setPropagateAllChildVariablesEnabled(
      final boolean propagateAllChildVariablesEnabled) {
    propagateAllChildVariablesAttribute.setValue(this, propagateAllChildVariablesEnabled);
  }

  @Override
  public boolean isPropagateAllParentVariablesEnabled() {
    return propagateAllParentVariablesAttribute.getValue(this);
  }

  @Override
  public void setPropagateAllParentVariablesEnabled(
      final boolean propagateAllParentVariablesEnabled) {
    propagateAllParentVariablesAttribute.setValue(this, propagateAllParentVariablesEnabled);
  }

  @Override
  public ZeebeBindingType getBindingType() {
    return bindingTypeAttribute.getValue(this);
  }

  @Override
  public void setBindingType(final ZeebeBindingType bindingType) {
    bindingTypeAttribute.setValue(this, bindingType);
  }

  @Override
  public String getVersionTag() {
    return versionTagAttribute.getValue(this);
  }

  @Override
  public void setVersionTag(final String versionTag) {
    versionTagAttribute.setValue(this, versionTag);
  }

  public static void registerType(final ModelBuilder modelBuilder) {
    final ModelElementTypeBuilder typeBuilder =
        modelBuilder
            .defineType(ZeebeCalledElement.class, ZeebeConstants.ELEMENT_CALLED_ELEMENT)
            .namespaceUri(BpmnModelConstants.ZEEBE_NS)
            .instanceProvider(ZeebeCalledElementImpl::new);

    processIdAttribute =
        typeBuilder
            .stringAttribute(ZeebeConstants.ATTRIBUTE_PROCESS_ID)
            .namespace(BpmnModelConstants.ZEEBE_NS)
            .build();

    businessIdAttribute =
        typeBuilder
            .stringAttribute(ZeebeConstants.ATTRIBUTE_BUSINESS_ID)
            .namespace(BpmnModelConstants.ZEEBE_NS)
            .build();

    tenantIdAttribute =
        typeBuilder
            .stringAttribute(ZeebeConstants.ATTRIBUTE_TENANT_ID)
            .namespace(BpmnModelConstants.ZEEBE_NS)
            .build();

    propagateAllChildVariablesAttribute =
        typeBuilder
            .booleanAttribute(ZeebeConstants.ATTRIBUTE_PROPAGATE_ALL_CHILD_VARIABLES)
            .namespace(BpmnModelConstants.ZEEBE_NS)
            .defaultValue(true)
            .build();

    propagateAllParentVariablesAttribute =
        typeBuilder
            .booleanAttribute(ZeebeConstants.ATTRIBUTE_PROPAGATE_ALL_PARENT_VARIABLES)
            .namespace(BpmnModelConstants.ZEEBE_NS)
            .defaultValue(true)
            .build();

    bindingTypeAttribute =
        typeBuilder
            .enumAttribute(ZeebeConstants.ATTRIBUTE_BINDING_TYPE, ZeebeBindingType.class)
            .namespace(BpmnModelConstants.ZEEBE_NS)
            .defaultValue(ZeebeBindingType.latest)
            .build();

    versionTagAttribute =
        typeBuilder
            .stringAttribute(ZeebeConstants.ATTRIBUTE_VERSION_TAG)
            .namespace(BpmnModelConstants.ZEEBE_NS)
            .build();

    typeBuilder.build();
  }
}
