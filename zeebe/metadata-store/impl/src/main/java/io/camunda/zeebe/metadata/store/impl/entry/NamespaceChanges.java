/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.impl.entry;

import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.value.ObjectValue;

/** What one entry changes in one namespace. */
final class NamespaceChanges extends ObjectValue {

  /** {@link EntryIds#SCOPE_CLUSTER} or {@link EntryIds#SCOPE_PHYSICAL_TENANT}. */
  final IntegerProperty scope = new IntegerProperty("scope");

  final StringProperty name = new StringProperty("name");

  /** One of the {@code EntryIds.LIFECYCLE_*} ids. */
  final IntegerProperty lifecycle = new IntegerProperty("lifecycle");

  /** Sorted by key, each key once; empty when the namespace is deleted. */
  final ArrayProperty<KeyChange> changes = new ArrayProperty<>("changes", KeyChange::new);

  NamespaceChanges() {
    super(4);
    declareProperty(scope)
        .declareProperty(name)
        .declareProperty(lifecycle)
        .declareProperty(changes);
  }
}
