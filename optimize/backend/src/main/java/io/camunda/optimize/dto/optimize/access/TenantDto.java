/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.dto.optimize.access;

import static io.camunda.optimize.service.db.schema.index.TenantIndex.DESCRIPTION;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.JOIN;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.JOIN_PARENT;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.NAME;
import static io.camunda.optimize.service.db.schema.index.TenantIndex.TENANT_ID;

import java.util.HashMap;
import java.util.Map;

public record TenantDto(String tenantId, String name, String description) {

  public static String documentId(final String tenantId) {
    return JOIN_PARENT + "-" + tenantId;
  }

  public Map<String, Object> toDocument() {
    final Map<String, Object> document = new HashMap<>();
    document.put(TENANT_ID, tenantId);
    document.put(NAME, name);
    document.put(DESCRIPTION, description);
    document.put(JOIN, Map.of("name", JOIN_PARENT));
    return document;
  }

  public static TenantDto fromDocument(final Map<String, Object> document) {
    return new TenantDto(
        (String) document.get(TENANT_ID),
        (String) document.get(NAME),
        (String) document.get(DESCRIPTION));
  }
}
