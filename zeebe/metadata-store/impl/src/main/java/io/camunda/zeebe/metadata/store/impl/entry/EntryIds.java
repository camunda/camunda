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

  private EntryIds() {}

  private static InvalidEntryException unknown(final String kind, final int id) {
    return new InvalidEntryException("Expected a known %s id, but got %d".formatted(kind, id));
  }

  /** The scope of a namespace. */
  enum ScopeId {
    CLUSTER(1, NamespaceScope.CLUSTER),
    PHYSICAL_TENANT(2, NamespaceScope.PHYSICAL_TENANT);

    final int id;
    final NamespaceScope scope;

    ScopeId(final int id, final NamespaceScope scope) {
      this.id = id;
      this.scope = scope;
    }

    static ScopeId of(final NamespaceScope scope) {
      return switch (scope) {
        case CLUSTER -> CLUSTER;
        case PHYSICAL_TENANT -> PHYSICAL_TENANT;
      };
    }

    static ScopeId fromId(final int id) {
      for (final var value : values()) {
        if (value.id == id) {
          return value;
        }
      }
      throw unknown("scope", id);
    }
  }

  /** What happens to a namespace in an entry, besides the changes of its keys. */
  enum LifecycleId {
    NONE(0),
    CREATED(1),
    DELETED(2);

    final int id;

    LifecycleId(final int id) {
      this.id = id;
    }

    static LifecycleId fromId(final int id) {
      for (final var value : values()) {
        if (value.id == id) {
          return value;
        }
      }
      throw unknown("lifecycle", id);
    }
  }

  /** The change of a key; 0 is never used. */
  enum OperationId {
    PUT(1),
    DELETE(2);

    final int id;

    OperationId(final int id) {
      this.id = id;
    }

    static OperationId fromId(final int id) {
      for (final var value : values()) {
        if (value.id == id) {
          return value;
        }
      }
      throw unknown("operation", id);
    }
  }
}
