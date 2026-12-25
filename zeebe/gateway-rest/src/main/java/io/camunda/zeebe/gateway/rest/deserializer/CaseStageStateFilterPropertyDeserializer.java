/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.deserializer;

import io.camunda.gateway.protocol.model.AdvancedCaseStageStateFilter;
import io.camunda.gateway.protocol.model.CaseStageStateEnum;
import io.camunda.gateway.protocol.model.CaseStageStateFilterProperty;

public class CaseStageStateFilterPropertyDeserializer
    extends FilterDeserializer<CaseStageStateFilterProperty, CaseStageStateEnum> {

  @Override
  protected Class<? extends CaseStageStateFilterProperty> getFinalType() {
    return AdvancedCaseStageStateFilter.class;
  }

  @Override
  protected Class<CaseStageStateEnum> getImplicitValueType() {
    return CaseStageStateEnum.class;
  }

  @Override
  protected CaseStageStateFilterProperty createFromImplicitValue(final CaseStageStateEnum value) {
    return AdvancedCaseStageStateFilter.Builder.create().$eq(value).build();
  }
}
