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
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import java.util.Set;

/**
 * One committed write: the operations that change the store, as the one msgpack document that a log
 * entry holds. The properties below are the schema of format version {@value #FORMAT_VERSION}; a
 * change of any of them is a new version.
 */
final class MetaStoreEntry extends UnpackedObject {

  static final int FORMAT_VERSION = 1;

  private static final String FORMAT_VERSION_KEY = "formatVersion";
  private static final String PRODUCER_VERSION = "producerVersion";
  private static final String TIMESTAMP = "timestamp";
  private static final String NAMESPACES = "namespaces";

  /** Shared with the snapshot file. */
  final IntegerProperty formatVersion = new IntegerProperty(FORMAT_VERSION_KEY);

  /** The Camunda version of the leader; followers store it as the version of the namespaces. */
  final StringProperty producerVersion = new StringProperty(PRODUCER_VERSION);

  /** The leader's clock when it wrote the entry, in milliseconds since the epoch. */
  final LongProperty timestamp = new LongProperty(TIMESTAMP);

  /** Sorted by scope id, then name; each namespace once. */
  final ArrayProperty<NamespaceChanges> namespaces =
      new ArrayProperty<>(NAMESPACES, NamespaceChanges::new);

  MetaStoreEntry() {
    super(4);
    declareProperty(formatVersion)
        .declareProperty(producerVersion)
        .declareProperty(timestamp)
        .declareProperty(namespaces);
  }

  /**
   * Reads the entry, after two checks that only the raw properties can answer. The version comes
   * first, because an entry of a later layout has other properties than this version declares and
   * would otherwise be reported as one of them.
   */
  @Override
  public void read(final MsgPackReader reader) {
    final var version = PropertyScan.integer(reader, FORMAT_VERSION_KEY);
    if (version.isEmpty()) {
      throw new InvalidEntryException(
          "Expected the entry to have a '%s', but it has none".formatted(FORMAT_VERSION_KEY));
    }
    if (version.getAsLong() > FORMAT_VERSION) {
      throw new InvalidEntryException(
          "Expected an entry of format version %d or lower, but got %d; this version cannot read it"
              .formatted(FORMAT_VERSION, version.getAsLong()));
    }
    if (version.getAsLong() < 1) {
      throw new InvalidEntryException(
          "Expected an entry of format version 1 or higher, but got %d"
              .formatted(version.getAsLong()));
    }
    PropertyScan.requireProperties(
        reader, "entry", Set.of(FORMAT_VERSION_KEY, PRODUCER_VERSION, TIMESTAMP, NAMESPACES));
    super.read(reader);
  }
}
