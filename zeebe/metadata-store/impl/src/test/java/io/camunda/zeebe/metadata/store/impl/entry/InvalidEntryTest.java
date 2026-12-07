/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.impl.entry;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * An entry that breaks the format is rejected with the cause in the message: a replica never skips
 * an entry it cannot read, so an operator has to be able to tell what is wrong with it.
 */
final class InvalidEntryTest {

  @Test
  void shouldRejectAHigherFormatVersion() {
    // given an entry of a later layout, which has other properties than this version declares
    final var bytes =
        document(
            writer -> {
              writer.writeMapHeader(2);
              string(writer, "formatVersion");
              writer.writeInteger(2);
              string(writer, "somethingNew");
              writer.writeInteger(1);
            });

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("format version 1 or lower")
        .hasMessageContaining("got 2");
  }

  @Test
  void shouldRejectAnEntryWithoutAFormatVersion() {
    // given
    final var bytes =
        document(
            writer -> {
              writer.writeMapHeader(1);
              string(writer, "timestamp");
              writer.writeInteger(1);
            });

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("formatVersion");
  }

  @Test
  void shouldRejectAnEntryWithoutAProperty() {
    // given
    final var bytes =
        document(
            writer -> {
              writer.writeMapHeader(1);
              string(writer, "formatVersion");
              writer.writeInteger(1);
            });

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("to have a");
  }

  @ParameterizedTest
  @ValueSource(strings = {"entry", "namespace", "key change"})
  void shouldRejectAnUndeclaredProperty(final String where) {
    // given
    final var bytes =
        document(
            writer -> {
              writer.writeMapHeader("entry".equals(where) ? 5 : 4);
              string(writer, "formatVersion");
              writer.writeInteger(1);
              string(writer, "producerVersion");
              string(writer, "8.11.0");
              string(writer, "timestamp");
              writer.writeInteger(1);
              string(writer, "namespaces");
              writer.writeArrayHeader(1);
              writer.writeMapHeader("namespace".equals(where) ? 5 : 4);
              string(writer, "scope");
              writer.writeInteger(1);
              string(writer, "name");
              string(writer, "config");
              string(writer, "lifecycle");
              writer.writeInteger(0);
              string(writer, "changes");
              writer.writeArrayHeader(1);
              writer.writeMapHeader("key change".equals(where) ? 4 : 3);
              string(writer, "key");
              string(writer, "a");
              string(writer, "operation");
              writer.writeInteger(2);
              string(writer, "value");
              writer.writeBinaryHeader(0);
              if ("key change".equals(where)) {
                string(writer, "extra");
                writer.writeInteger(1);
              }
              if ("namespace".equals(where)) {
                string(writer, "extra");
                writer.writeInteger(1);
              }
              if ("entry".equals(where)) {
                string(writer, "extra");
                writer.writeInteger(1);
              }
            });

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("undeclared property 'extra'")
        .hasMessageContaining(where);
  }

  @Test
  void shouldRejectAnUnknownScopeId() {
    // given
    final var bytes = entry(entry -> namespace(entry, 3, "config", EntryIds.LIFECYCLE_CREATED));

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("scope id")
        .hasMessageContaining("3");
  }

  @Test
  void shouldRejectAnUnknownLifecycleId() {
    // given
    final var bytes = entry(entry -> namespace(entry, 1, "config", 7));

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("lifecycle id")
        .hasMessageContaining("7");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 3})
  void shouldRejectAnUnknownOperationId(final int operation) {
    // given
    final var bytes =
        entry(
            entry ->
                change(namespace(entry, 1, "config", EntryIds.LIFECYCLE_NONE), "a", operation, 1));

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("operation id")
        .hasMessageContaining(String.valueOf(operation));
  }

  @Test
  void shouldRejectNamespacesThatAreNotSorted() {
    // given the tenant scope before the cluster scope
    final var bytes =
        entry(
            entry -> {
              change(
                  namespace(entry, 2, "tenant-a", EntryIds.LIFECYCLE_NONE),
                  "a",
                  EntryIds.OPERATION_DELETE);
              change(
                  namespace(entry, 1, "config", EntryIds.LIFECYCLE_NONE),
                  "a",
                  EntryIds.OPERATION_DELETE);
            });

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("sorted")
        .hasMessageContaining("CLUSTER/config");
  }

  @Test
  void shouldRejectANamespaceThatAppearsTwice() {
    // given
    final var bytes =
        entry(
            entry -> {
              namespace(entry, 1, "config", EntryIds.LIFECYCLE_CREATED);
              namespace(entry, 1, "config", EntryIds.LIFECYCLE_CREATED);
            });

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("once")
        .hasMessageContaining("CLUSTER/config");
  }

  @Test
  void shouldRejectKeysThatAreNotSorted() {
    // given
    final var bytes =
        entry(
            entry -> {
              final var namespace = namespace(entry, 1, "config", EntryIds.LIFECYCLE_NONE);
              change(namespace, "b", EntryIds.OPERATION_DELETE);
              change(namespace, "a", EntryIds.OPERATION_DELETE);
            });

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("sorted")
        .hasMessageContaining("'a'");
  }

  @Test
  void shouldRejectAKeyThatAppearsTwice() {
    // given
    final var bytes =
        entry(
            entry -> {
              final var namespace = namespace(entry, 1, "config", EntryIds.LIFECYCLE_NONE);
              change(namespace, "a", EntryIds.OPERATION_DELETE);
              change(namespace, "a", EntryIds.OPERATION_DELETE);
            });

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("once")
        .hasMessageContaining("'a'");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "Upper", "with space", "a.b"})
  void shouldRejectANamespaceNameThatBreaksTheNameRules(final String name) {
    // given
    final var bytes = entry(entry -> namespace(entry, 1, name, EntryIds.LIFECYCLE_CREATED));

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("namespace name");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "Upper", "a..b", "a.", ".a", "with space"})
  void shouldRejectAKeyThatBreaksTheKeyRules(final String key) {
    // given
    final var bytes =
        entry(
            entry ->
                change(
                    namespace(entry, 1, "config", EntryIds.LIFECYCLE_NONE),
                    key,
                    EntryIds.OPERATION_DELETE));

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("key");
  }

  @Test
  void shouldRejectADeletedNamespaceWithChanges() {
    // given
    final var bytes =
        entry(
            entry ->
                change(
                    namespace(entry, 1, "config", EntryIds.LIFECYCLE_DELETED),
                    "a",
                    EntryIds.OPERATION_DELETE));

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("deleted")
        .hasMessageContaining("no changes");
  }

  @Test
  void shouldRejectADeleteWithAValue() {
    // given
    final var bytes =
        entry(
            entry ->
                change(
                    namespace(entry, 1, "config", EntryIds.LIFECYCLE_NONE),
                    "a",
                    EntryIds.OPERATION_DELETE,
                    1));

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("delete")
        .hasMessageContaining("empty value");
  }

  @Test
  void shouldRejectTwoDocumentsInOneEntry() {
    // given
    final var valid = entry(entry -> namespace(entry, 1, "config", EntryIds.LIFECYCLE_NONE));
    final var bytes = new byte[valid.length * 2];
    System.arraycopy(valid, 0, bytes, 0, valid.length);
    System.arraycopy(valid, 0, bytes, valid.length, valid.length);

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("one document")
        .hasMessageContaining("%d bytes follow".formatted(valid.length));
  }

  @Test
  void shouldRejectTrailingBytes() {
    // given
    final var valid = entry(entry -> namespace(entry, 1, "config", EntryIds.LIFECYCLE_NONE));
    final var bytes = java.util.Arrays.copyOf(valid, valid.length + 1);

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("1 bytes follow");
  }

  @Test
  void shouldRejectAnEntryWithoutTheNamespaces() {
    // given
    final var bytes =
        document(
            writer -> {
              writer.writeMapHeader(3);
              string(writer, "formatVersion");
              writer.writeInteger(1);
              string(writer, "producerVersion");
              string(writer, "8.11.0");
              string(writer, "timestamp");
              writer.writeInteger(1);
            });

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("'namespaces'");
  }

  @Test
  void shouldRejectARepeatedPropertyWithAConflictingFormatVersion() {
    // given the first format version is readable, the last one is the one that an object keeps
    final var bytes =
        document(
            writer -> {
              writer.writeMapHeader(5);
              string(writer, "formatVersion");
              writer.writeInteger(1);
              string(writer, "formatVersion");
              writer.writeInteger(2);
              string(writer, "producerVersion");
              string(writer, "8.11.0");
              string(writer, "timestamp");
              writer.writeInteger(1);
              string(writer, "namespaces");
              writer.writeArrayHeader(0);
            });

    // when - then
    assertThatThrownBy(() -> decode(bytes))
        .isInstanceOf(InvalidEntryException.class)
        .hasMessageContaining("'formatVersion' appears again");
  }

  private static void decode(final byte[] bytes) {
    EntryCodec.decode(new UnsafeBuffer(bytes));
  }

  /** A valid header with the given namespaces, written through the model without any check. */
  private static byte[] entry(final Consumer<MetaStoreEntry> namespaces) {
    final var entry = new MetaStoreEntry();
    entry.formatVersion.setValue(MetaStoreEntry.FORMAT_VERSION);
    entry.producerVersion.setValue("8.11.0");
    entry.timestamp.setValue(1L);
    namespaces.accept(entry);
    final var bytes = new byte[entry.getLength()];
    entry.write(new UnsafeBuffer(bytes), 0);
    return bytes;
  }

  private static NamespaceChanges namespace(
      final MetaStoreEntry entry, final int scope, final String name, final int lifecycle) {
    final var namespace = entry.namespaces.add();
    namespace.scope.setValue(scope);
    namespace.name.setValue(name);
    namespace.lifecycle.setValue(lifecycle);
    return namespace;
  }

  private static void change(
      final NamespaceChanges namespace, final String key, final int operation, final int... value) {
    final var change = namespace.changes.add();
    change.key.setValue(key);
    change.operation.setValue(operation);
    final var bytes = new byte[value.length];
    for (int i = 0; i < value.length; i++) {
      bytes[i] = (byte) value[i];
    }
    change.value.setValue(new UnsafeBuffer(bytes));
  }

  private static byte[] document(final Consumer<MsgPackWriter> content) {
    final var buffer = new ExpandableArrayBuffer();
    final var writer = new MsgPackWriter().wrap(buffer, 0);
    content.accept(writer);
    final var bytes = new byte[writer.getOffset()];
    buffer.getBytes(0, bytes);
    return bytes;
  }

  private static void string(final MsgPackWriter writer, final String value) {
    writer.writeString(new UnsafeBuffer(value.getBytes(StandardCharsets.UTF_8)));
  }
}
