/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.sort;

import static io.camunda.webapps.schema.descriptors.ProcessInstanceDependant.PROCESS_INSTANCE_KEY;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.BUSINESS_ID;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.CASE_KEY;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.PROCESS_DEFINITION_ID;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.STATE;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.TENANT_ID;
import static io.camunda.webapps.schema.descriptors.template.CaseTemplate.TITLE;

public class CaseFieldSortingTransformer implements FieldSortingTransformer {

  @Override
  public String apply(final String domainField) {
    return switch (domainField) {
      case "caseKey" -> CASE_KEY;
      case "processInstanceKey" -> PROCESS_INSTANCE_KEY;
      case "processDefinitionId" -> PROCESS_DEFINITION_ID;
      case "businessId" -> BUSINESS_ID;
      case "title" -> TITLE;
      case "state" -> STATE;
      case "tenantId" -> TENANT_ID;
      default -> throw new IllegalArgumentException("Unknown field: " + domainField);
    };
  }

  @Override
  public String defaultSortField() {
    return CASE_KEY;
  }
}
