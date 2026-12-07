/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.impl.entry;

import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.LongProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;

/**
 * One committed write: the operations that change the store, as the one msgpack document that a log
 * entry holds. The properties below are the schema of format version {@value #FORMAT_VERSION}; a
 * change of any of them is a new version.
 */
final class MetaStoreEntry extends UnpackedObject {

  static final int FORMAT_VERSION = 1;

  /** Shared with the snapshot file. */
  final IntegerProperty formatVersion = new IntegerProperty("formatVersion");

  /** The Camunda version of the leader; followers store it as the version of the namespaces. */
  final StringProperty producerVersion = new StringProperty("producerVersion");

  /** The leader's clock when it wrote the entry, in milliseconds since the epoch. */
  final LongProperty timestamp = new LongProperty("timestamp");

  /** Sorted by scope id, then name; each namespace once. */
  final ArrayProperty<NamespaceChanges> namespaces =
      new ArrayProperty<>("namespaces", NamespaceChanges::new);

  MetaStoreEntry() {
    super(4);
    declareProperty(formatVersion)
        .declareProperty(producerVersion)
        .declareProperty(timestamp)
        .declareProperty(namespaces);
  }
}
