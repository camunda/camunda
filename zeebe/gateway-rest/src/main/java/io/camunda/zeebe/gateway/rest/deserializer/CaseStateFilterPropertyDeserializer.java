/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.deserializer;

import io.camunda.gateway.protocol.model.AdvancedCaseStateFilter;
import io.camunda.gateway.protocol.model.CaseStateEnum;
import io.camunda.gateway.protocol.model.CaseStateFilterProperty;

public class CaseStateFilterPropertyDeserializer
    extends FilterDeserializer<CaseStateFilterProperty, CaseStateEnum> {

  @Override
  protected Class<? extends CaseStateFilterProperty> getFinalType() {
    return AdvancedCaseStateFilter.class;
  }

  @Override
  protected Class<CaseStateEnum> getImplicitValueType() {
    return CaseStateEnum.class;
  }

  @Override
  protected CaseStateFilterProperty createFromImplicitValue(final CaseStateEnum value) {
    return AdvancedCaseStateFilter.Builder.create().$eq(value).build();
  }
}
