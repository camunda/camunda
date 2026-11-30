/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.dto.optimize.access;

import static io.camunda.optimize.service.db.schema.index.GroupIndex.DESCRIPTION;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.GROUP_ID;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.JOIN;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.JOIN_PARENT;
import static io.camunda.optimize.service.db.schema.index.GroupIndex.NAME;

import java.util.HashMap;
import java.util.Map;

public record GroupDto(String groupId, String name, String description) {

  /** Same id scheme as the Orchestration Cluster, which members use as their join parent. */
  public static String documentId(final String groupId) {
    return JOIN_PARENT + "-" + groupId;
  }

  public Map<String, Object> toDocument() {
    final Map<String, Object> document = new HashMap<>();
    document.put(GROUP_ID, groupId);
    document.put(NAME, name);
    document.put(DESCRIPTION, description);
    document.put(JOIN, Map.of("name", JOIN_PARENT));
    return document;
  }

  public static GroupDto fromDocument(final Map<String, Object> document) {
    return new GroupDto(
        (String) document.get(GROUP_ID),
        (String) document.get(NAME),
        (String) document.get(DESCRIPTION));
  }
}
