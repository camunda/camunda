/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.impl.entry;

import io.camunda.zeebe.metadata.store.api.NamespaceScope;

/**
 * The numeric ids that an entry holds instead of enum names, so that renaming a constant does not
 * break an old entry and an unknown id is rejected with a message that names it. An id is never
 * changed or reused; a new value takes the next free one.
 */
final class EntryIds {

  static final int SCOPE_CLUSTER = 1;
  static final int SCOPE_PHYSICAL_TENANT = 2;

  static final int LIFECYCLE_NONE = 0;
  static final int LIFECYCLE_CREATED = 1;
  static final int LIFECYCLE_DELETED = 2;

  static final int OPERATION_PUT = 1;
  static final int OPERATION_DELETE = 2;

  private EntryIds() {}

  static int scopeId(final NamespaceScope scope) {
    return switch (scope) {
      case CLUSTER -> SCOPE_CLUSTER;
      case PHYSICAL_TENANT -> SCOPE_PHYSICAL_TENANT;
    };
  }

  static NamespaceScope scope(final int id) {
    return switch (id) {
      case SCOPE_CLUSTER -> NamespaceScope.CLUSTER;
      case SCOPE_PHYSICAL_TENANT -> NamespaceScope.PHYSICAL_TENANT;
      default -> throw unknown("scope", id);
    };
  }

  static InvalidEntryException unknown(final String kind, final int id) {
    return new InvalidEntryException("Expected a known %s id, but got %d".formatted(kind, id));
  }
}
