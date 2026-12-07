/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.impl.entry;

import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import java.util.HashSet;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;

/**
 * Looks at the properties of the map that a reader is about to read, without moving the reader. An
 * object value keeps a property it does not declare and an entry of a later layout has other
 * properties, so the format checks them before the object reads the map.
 */
final class PropertyScan {

  private PropertyScan() {}

  /** Returns the integer that the map holds under the key, if it holds one. */
  static OptionalLong integer(final MsgPackReader reader, final String key) {
    final var scan = scanOf(reader);
    final int size = scan.readMapHeader();
    for (int i = 0; i < size; i++) {
      if (key.equals(readKey(scan))) {
        return OptionalLong.of(scan.readInteger());
      }
      scan.skipValue();
    }
    return OptionalLong.empty();
  }

  /**
   * Requires the map to hold each declared property exactly once and nothing else. A missing array
   * property would otherwise read as empty, and a repeated one is read by the object as the last
   * value while the format version check above looked at the first.
   *
   * @throws InvalidEntryException if the map has a property that is not declared, one twice, or
   *     lacks one
   */
  static void requireProperties(
      final MsgPackReader reader, final String object, final Set<String> declared) {
    final var scan = scanOf(reader);
    final int size = scan.readMapHeader();
    final var seen = new HashSet<String>();
    for (int i = 0; i < size; i++) {
      final var key = readKey(scan);
      if (!declared.contains(key)) {
        throw new InvalidEntryException(
            "Expected only the properties of format version %d in the %s, but found undeclared property '%s'"
                .formatted(MetaStoreEntry.FORMAT_VERSION, object, key));
      }
      if (!seen.add(key)) {
        throw new InvalidEntryException(
            "Expected each property once in the %s, but '%s' appears again".formatted(object, key));
      }
      scan.skipValue();
    }
    for (final var key : new TreeSet<>(declared)) {
      if (!seen.contains(key)) {
        throw new InvalidEntryException(
            "Expected the %s to have a '%s', but it has none".formatted(object, key));
      }
    }
  }

  private static MsgPackReader scanOf(final MsgPackReader reader) {
    final var buffer = reader.getBuffer();
    return new MsgPackReader()
        .wrap(buffer, reader.getOffset(), buffer.capacity() - reader.getOffset());
  }

  private static String readKey(final MsgPackReader scan) {
    final int length = scan.readStringLength();
    final var key = scan.getBuffer().getStringWithoutLengthUtf8(scan.getOffset(), length);
    scan.skipBytes(length);
    return key;
  }
}
