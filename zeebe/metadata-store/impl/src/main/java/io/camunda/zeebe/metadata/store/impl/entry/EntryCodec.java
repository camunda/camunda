/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.impl.entry;

import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.impl.state.Entry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.NamespaceEntry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.Operation;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Writes an {@link Entry} as the msgpack document of a log entry and reads it back. The same
 * operations always give the same bytes: the namespaces and the keys are written in the order of
 * the format, whatever the order they were given in.
 */
public final class EntryCodec {

  private static final DirectBuffer NO_BYTES = new UnsafeBuffer(new byte[0]);
  private static final Comparator<Namespace> NAMESPACE_ORDER =
      Comparator.comparingInt((Namespace namespace) -> EntryIds.scopeId(namespace.scope()))
          .thenComparing(Namespace::name);

  private EntryCodec() {}

  public static byte[] encode(final Entry entry) {
    final var document = new MetaStoreEntry();
    document.formatVersion.setValue(MetaStoreEntry.FORMAT_VERSION);
    document.producerVersion.setValue(entry.producerVersion());
    document.timestamp.setValue(entry.timestamp());
    entry.namespaces().stream()
        .sorted(Comparator.comparing(NamespaceEntry::namespace, NAMESPACE_ORDER))
        .forEach(namespace -> write(document.namespaces.add(), namespace));

    final var bytes = new byte[document.getLength()];
    document.write(new UnsafeBuffer(bytes), 0);
    return bytes;
  }

  public static Entry decode(final DirectBuffer buffer) {
    final var document = new MetaStoreEntry();
    document.wrap(buffer, 0, buffer.capacity());

    final var namespaces = new ArrayList<NamespaceEntry>();
    for (final var changes : document.namespaces) {
      namespaces.add(read(changes));
    }
    return new Entry(
        asString(document.producerVersion.getValue()), document.timestamp.getValue(), namespaces);
  }

  private static void write(final NamespaceChanges target, final NamespaceEntry source) {
    final var namespace = source.namespace();
    target.scope.setValue(EntryIds.scopeId(namespace.scope()));
    target.name.setValue(namespace.name());
    switch (source) {
      case final NamespaceEntry.Created created -> {
        target.lifecycle.setValue(EntryIds.LIFECYCLE_CREATED);
        writeOperations(target, created.operations());
      }
      case final NamespaceEntry.Deleted ignored -> {
        target.lifecycle.setValue(EntryIds.LIFECYCLE_DELETED);
        writeOperations(target, List.of());
      }
      case final NamespaceEntry.KeysChanged keysChanged -> {
        target.lifecycle.setValue(EntryIds.LIFECYCLE_NONE);
        writeOperations(target, keysChanged.operations());
      }
    }
  }

  private static void writeOperations(
      final NamespaceChanges target, final List<Operation> operations) {
    operations.stream()
        .sorted(Comparator.comparing(Operation::key))
        .forEach(operation -> write(target.changes.add(), operation));
  }

  private static void write(final KeyChange target, final Operation source) {
    target.key.setValue(source.key());
    switch (source) {
      case final Operation.Put put -> {
        target.operation.setValue(EntryIds.OPERATION_PUT);
        target.value.setValue(new UnsafeBuffer(put.value().toByteArray()));
      }
      case final Operation.Delete ignored -> {
        target.operation.setValue(EntryIds.OPERATION_DELETE);
        target.value.setValue(NO_BYTES);
      }
    }
  }

  private static NamespaceEntry read(final NamespaceChanges source) {
    final var namespace =
        new Namespace(EntryIds.scope(source.scope.getValue()), asString(source.name.getValue()));
    final var operations = new ArrayList<Operation>();
    for (final var change : source.changes) {
      operations.add(read(change));
    }
    return switch (source.lifecycle.getValue()) {
      case EntryIds.LIFECYCLE_NONE -> new NamespaceEntry.KeysChanged(namespace, operations);
      case EntryIds.LIFECYCLE_CREATED -> new NamespaceEntry.Created(namespace, operations);
      case EntryIds.LIFECYCLE_DELETED -> new NamespaceEntry.Deleted(namespace);
      default -> throw EntryIds.unknown("lifecycle", source.lifecycle.getValue());
    };
  }

  private static Operation read(final KeyChange source) {
    final var key = asString(source.key.getValue());
    return switch (source.operation.getValue()) {
      case EntryIds.OPERATION_PUT -> new Operation.Put(key, asValue(source.value.getValue()));
      case EntryIds.OPERATION_DELETE -> new Operation.Delete(key);
      default -> throw EntryIds.unknown("operation", source.operation.getValue());
    };
  }

  private static String asString(final DirectBuffer buffer) {
    return buffer.getStringWithoutLengthUtf8(0, buffer.capacity());
  }

  private static StoreValue asValue(final DirectBuffer buffer) {
    final var bytes = new byte[buffer.capacity()];
    buffer.getBytes(0, bytes);
    return StoreValue.of(bytes);
  }
}
